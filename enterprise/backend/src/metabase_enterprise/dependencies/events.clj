(ns metabase-enterprise.dependencies.events
  "Handlers of the lifecycle events that mark the statuses their writes make stale, once per event inside its
  transaction, and trigger the background jobs once it commits."
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.models.analysis-finding-status :as models.analysis-finding-status]
   [metabase-enterprise.dependencies.models.dependency :as models.dependency]
   [metabase-enterprise.dependencies.models.dependency-status :as models.dependency-status]
   [metabase-enterprise.dependencies.models.result-metadata-status :as models.result-metadata-status]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.dependencies.result-metadata :as deps.result-metadata]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase-enterprise.dependencies.task.analysis-finding :as task.analysis-finding]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase.app-db.core :as mdb]
   [metabase.batch-processing.core :as grouper]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.core :as events]
   [metabase.premium-features.core :as premium-features]
   [metabase.util.events :as u.events]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]))

(set! *warn-on-reflection* true)

(def ^:private job-triggers
  "The functions that trigger the jobs: the dependency job, the analysis finding job, the result metadata job, and the
  remote sync object job."
  [#'task.dependency/trigger-dependency-job!
   #'task.analysis-finding/trigger-analysis-finding-job!
   #'task.result-metadata/trigger-result-metadata-job!
   #'task.remote-sync-object/trigger-remote-sync-object-job!])

(mu/defn- trigger-jobs-now!
  "Trigger every job, logging rather than throwing a failure."
  []
  (doseq [trigger! job-triggers]
    (try
      (trigger!)
      (catch Throwable e
        (log/warnf "Failed to trigger %s: %s" (name (symbol trigger!)) (ex-message e))))))

(def ^:private writes-queue
  (delay (grouper/start! (fn [_writes] (trigger-jobs-now!)) :capacity 500 :interval 1000)))

(mu/defn- trigger-jobs!
  "Have every job triggered once the current transaction commits."
  []
  (mdb/do-after-commit #(grouper/submit! @writes-queue {:dependency-jobs true})))

(def ^:private Marks
  "An atom of what the writes of a batch mark when it ends: `:dependency` and `:analysis`, the entities whose own
  statuses go stale, as `{entity-type #{entity-id}}`; `:transitive`, the measures and snippets whose every transitive
  dependent goes stale, as `{entity-type [entity]}`; `:dependents`, the entities whose direct dependents go stale;
  `:data-app-collections`, the resource collections of the data apps whose dependencies go stale; `:http-actions?`,
  whether the dependencies of every HTTP action go stale; `:http-services`, the entity ids of the services whose
  dependencies go stale;
  `:dependents-of-changes`, as `{dependent-type {entity-type #{entity-id}}}`, the entities whose dependents of
  `dependent-type` have their dependencies computed again; `:analysis-dependents-of-changes`, in the same shape, those
  whose dependents of `dependent-type` are analyzed again; `:dependents-via-changes`, as
  `{[dependent-type via-type] {entity-type #{entity-id}}}`, the entities whose dependents of `dependent-type` through
  an entity of `via-type` have their dependencies computed again; `:analysis-upstream-changes`, in the shape of
  `:dependents-of-changes`, the entities whose dependents of `dependent-type`, direct or transitive, are analyzed
  again; `:analysis-databases`, as `{entity-type #{database-id}}`, the Databases whose entities of `entity-type` are
  analyzed again; `:default-schema-databases`, the ids of the Databases whose default schema changed; `:named`, as
  `{model [row]}`, the created rows of the models with `:named-by`; `:named-deleted`, as `{entity-type #{entity-id}}`, the deleted entities of those models; `:remapped-tables` and
  `:remap-targets`."
  [:fn {:error/message "an atom"} #(instance? clojure.lang.IAtom %)])

(def ^:private Lookups
  "What the rows of a batch need, loaded together before they are marked: `:via`, the column values of the rows that
  parts lead to, by model, column and id; `:field-tables`, the Table id of each Field; `:internal-remaps`, the ids of
  the Fields with an internal remap; `:dependency-columns-of`, `:analysis-columns-of` and `:analysis-columns-upstream`,
  those keys of the specs, as `{entity-type {dependent-type columns}}`; `:dependency-columns-via`, the
  `:dependency-columns-via` of the specs, as `{entity-type {[dependent-type via-type] columns}}`; and
  `:analysis-database-columns`, that key of the specs, as `{entity-type columns}`."
  [:map {:closed true}
   [:via                    [:map-of :keyword [:map-of :keyword [:map-of ms/PositiveInt [:maybe ms/PositiveInt]]]]]
   [:field-tables           [:map-of ms/PositiveInt [:maybe ms/PositiveInt]]]
   [:internal-remaps        [:set ms/PositiveInt]]
   [:dependency-columns-of  [:map-of :keyword [:map-of :keyword [:set :keyword]]]]
   [:analysis-columns-of    [:map-of :keyword [:map-of :keyword [:set :keyword]]]]
   [:analysis-columns-upstream [:map-of :keyword [:map-of :keyword [:set :keyword]]]]
   [:dependency-columns-via [:map-of :keyword [:map-of [:tuple :keyword :keyword] [:set :keyword]]]]
   [:analysis-database-columns [:map-of :keyword [:set :keyword]]]])

(def ^:private Columns
  "The columns a write of a model has to change."
  [:maybe [:set :keyword]])

(def ^:private Node
  "An entity as `[entity-type entity-id]`, the ID nil when unknown."
  [:maybe [:tuple ::deps.dependency-types/dependency-types [:maybe ms/PositiveInt]]])

(def ^:private dimension-columns
  "The columns of a Dimension whose update changes the remap it describes."
  #{:field_id :human_readable_field_id :name :type})

(mu/defn- output-columns :- Columns
  "The `:output-columns` of the spec of `model`, with the name of a metric `row`, which the cards aggregating it show."
  [model :- :keyword
   row   :- [:map]]
  (cond-> (:output-columns (dependencies/spec model))
    (and (= :model/Card model) (= :metric (keyword (:type row)))) (conj :name)))

(defn- rows-of
  "The rows before and after the write of the row `event`, without a missing one."
  [{:keys [object previous-object]}]
  (remove nil? [previous-object object]))

(defn- dependency-columns
  "The columns under `spec-key` of every entity spec, as `{entity-type {key columns}}`. Where the spec of an entity
  type `d` maps, under `spec-key`, an entity type `t` to a value `v`, the result holds `(columns-of v)` at
  `[t (key-of d v)]`."
  [spec-key key-of columns-of]
  (reduce (fn [acc dependent-type]
            (reduce-kv (fn [acc entity-type value]
                         (assoc-in acc [entity-type (key-of dependent-type value)] (columns-of value)))
                       acc
                       (spec-key (dependencies/entity-spec dependent-type))))
          {}
          (dependencies/entity-types)))

(mu/defn- load-lookups :- Lookups
  "Load what marking the row `events` needs, with a number of queries that does not grow with the events."
  [events :- [:sequential [:map]]]
  (let [via-ids   (reduce (fn [acc {:keys [model] :as event}]
                            (let [{column :key, [via-model via-column] :via} (:part-of (dependencies/spec model))]
                              (cond-> acc
                                via-model (update-in [via-model via-column] (fnil into #{}) (keep column (rows-of event))))))
                          {}
                          events)
        field-ids (into #{}
                        (comp (filter (comp #{:model/Dimension :model/FieldValues} :model))
                              (mapcat rows-of)
                              (keep :field_id))
                        events)
        via       (into {}
                        (for [[via-model columns] via-ids]
                          [via-model (into {}
                                           (for [[via-column ids] columns
                                                 :when (seq ids)]
                                             [via-column
                                              (dependencies.db/column-values via-model via-column (vec ids))]))]))]
    {:via                    via
     :field-tables           (if (seq field-ids) (dependencies.db/field-table-ids (vec field-ids)) {})
     :internal-remaps        (if (seq field-ids) (dependencies.db/internal-remap-field-ids (vec field-ids)) #{})
     :dependency-columns-of  (dependency-columns :dependency-columns-of (fn [dependent-type _] dependent-type) identity)
     :analysis-columns-of    (dependency-columns :analysis-columns-of (fn [dependent-type _] dependent-type) identity)
     :analysis-columns-upstream (dependency-columns :analysis-columns-upstream
                                                    (fn [dependent-type _] dependent-type)
                                                    identity)
     :analysis-database-columns (into {}
                                      (keep (fn [entity-type]
                                              (when-let [columns (:analysis-database-columns
                                                                  (dependencies/entity-spec entity-type))]
                                                [entity-type columns])))
                                      (dependencies/entity-types))
     :dependency-columns-via (dependency-columns :dependency-columns-via
                                                 (fn [dependent-type {:keys [via]}] [dependent-type via])
                                                 :columns)}))

(mu/defn- part-owner :- Node
  "The entity, as `[entity-type entity-id]`, that `row` of `model` is a part of, as the `:part-of` of its spec says,
  or nil."
  [lookups :- Lookups
   model   :- :keyword
   row     :- [:maybe [:map]]]
  (when-let [{entity-type :type, column :key, [via-model via-column] :via} (:part-of (dependencies/spec model))]
    [entity-type (if via-model
                   (some->> (get row column) (get (get-in lookups [:via via-model via-column])))
                   (get row column))]))

(mu/defn- mark-own!
  "Add the entities `type->ids` to those whose statuses in `kind`, `:dependency` or `:analysis`, `batched` marks stale."
  [batched   :- Marks
   kind      :- [:enum :dependency :analysis]
   type->ids :- ::dependencies.schema/type->ids]
  (swap! batched update kind #(merge-with into % type->ids)))

(mu/defn- mark-dependents!
  "Add the entity `entity-type` `entity-id` to what `batched`, an atom of the marks of a batch, marks when it ends: the
  `:dependents` of `{entity-type #{entity-id}}`, the `:remapped-tables` and the `:remap-targets` fields, the only way
  the writes of a batch can mark each of them once."
  [batched     :- Marks
   entity-type :- ::deps.dependency-types/dependency-types
   entity-id   :- ms/PositiveInt]
  (swap! batched update-in [:dependents entity-type] (fnil conj #{}) entity-id))

(mu/defn- mark-remapped-tables!
  "Add the Tables with `table-ids` to what `batched` marks: every entity transitively depending on them, whose
  remapped columns their stored metadata carries down."
  [batched   :- Marks
   table-ids :- [:set ms/PositiveInt]]
  (when (seq table-ids)
    (swap! batched update :remapped-tables (fnil into #{}) table-ids)))

(mu/defn- mark-remap-targets!
  "Add the Fields with `field-ids` to what `batched` marks: what reads the remaps whose human-readable field is one of
  them, a change of which the remapped columns show."
  [batched   :- Marks
   field-ids :- [:set ms/PositiveInt]]
  (when (seq field-ids)
    (swap! batched update :remap-targets (fnil into #{}) field-ids)))

(mu/defn- mark-dimension!
  "Mark what reads the remap of the Dimension `row`, whose Field's Table's entities show it."
  [batched :- Marks
   lookups :- Lookups
   row     :- [:maybe [:map]]]
  (when-let [table-id (some->> (:field_id row) (get (:field-tables lookups)))]
    (mark-remapped-tables! batched #{table-id})))

(mu/defn- mark-field-values! :- :boolean
  "Mark what reads the internal remap of the Field of the FieldValues, which shows only while they have human-readable
  values, when a write of them as `before` and `after` adds or removes those."
  [batched :- Marks
   lookups :- Lookups
   before  :- [:maybe [:map]]
   after   :- [:maybe [:map]]]
  (let [row      (or after before)
        readable (comp boolean seq :human_readable_values)]
    (boolean
     (when (and (= :full (keyword (:type row)))
                (not= (readable before) (readable after))
                (contains? (:internal-remaps lookups) (:field_id row)))
       (mark-dimension! batched lookups row)
       true))))

(mu/defn- mark-output-changed!
  "Mark what reads the output of the entity `entity-type` `entity` stale: the direct dependents, or every transitive
  dependent of a measure or a snippet, which their dependents expand and nothing between them stores."
  [batched     :- Marks
   entity-type :- ::deps.dependency-types/dependency-types
   entity      :- [:map]]
  (if (#{:measure :snippet} entity-type)
    (swap! batched update-in [:transitive entity-type] (fnil conj []) entity)
    (mark-dependents! batched entity-type (:id entity))))

(mu/defn- mark-part-owner!
  "Mark what a write of a part of the `[owner-type owner-id]` entity changes: the dependencies of a dashboard or an
  action, or what the entities depending on a table read."
  [batched               :- Marks
   [owner-type owner-id] :- Node]
  (when owner-id
    (if (= :table owner-type)
      (mark-dependents! batched :table owner-id)
      (mark-own! batched :dependency {owner-type #{owner-id}}))))

(mu/defn- dependencies-changed? :- :boolean
  "Whether the `event` changes a `:dependency-columns` column of `spec`, as its `:dependency-column-values` read it."
  [{:keys [object previous-object] :as event} :- [:map]
   {:keys [dependency-columns dependency-column-values]} :- [:maybe :map]]
  (boolean
   (some (fn [column]
           (and (u.events/changed? event column)
                (if-let [read-value (get dependency-column-values column)]
                  (not= (read-value (get previous-object column)) (read-value (get object column)))
                  true)))
         dependency-columns)))

(mu/defn- output-changed? :- :boolean
  "Whether the `event`, the update of a row of a model, changes what the entities directly depending on it read,
  ignoring a card's result metadata changes they don't see, such as a run's new fingerprints."
  [{:keys [model object previous-object] :as event} :- [:map]]
  (let [columns (output-columns model object)]
    (and (u.events/changed-any? event columns)
         (or (not= :model/Card model)
             (u.events/changed-any? event (disj columns :result_metadata))
             (not (deps.result-metadata/same-output? (:result_metadata previous-object) (:result_metadata object)))))))

(mu/defn- data-apps-changed? :- :boolean
  "Whether the `event`, the update of a row of a model, moves a Card or an Action to another collection, which changes
  what the data apps whose resource collection it leaves or enters depend on."
  [{:keys [model] :as event} :- [:map]]
  (and (contains? #{:model/Action :model/Card} model)
       (u.events/changed-any? event #{:collection_id})))

(mu/defn- mark-data-apps!
  "Add the resource collections among `collection-ids` to those whose data apps `batched` marks stale."
  [batched        :- Marks
   collection-ids :- [:sequential [:maybe ms/PositiveInt]]]
  (swap! batched update :data-app-collections (fnil into #{}) (remove nil?) collection-ids))

(mu/defn- mark-dependents-of-change! :- :boolean
  "Mark the entities whose dependencies, or whose analysis, the update `event` changes, by the specs of those
  entities: their `:dependency-columns-of` and `:analysis-columns-of` name the columns of a direct dependency that an
  update must change to mark them, their `:analysis-columns-upstream` those of any entity upstream, and their
  `:dependency-columns-via` the columns of a dependency of a dependency.
  Any update of an entity written with its parts marks its direct dependents of every type whose
  `:dependency-columns-of` or `:analysis-columns-of` names its type. `spec` is the spec of the updated entity. Returns
  whether it marked any entity."
  [batched                      :- Marks
   lookups                      :- Lookups
   {entity-type :type :as spec} :- [:maybe :map]
   {:keys [object] :as event}   :- [:map]]
  (let [marked   (for [[lookup mark] [[:dependency-columns-of :dependents-of-changes]
                                      [:analysis-columns-of :analysis-dependents-of-changes]
                                      [:analysis-columns-upstream :analysis-upstream-changes]]
                       [dependent-type columns] (get-in lookups [lookup entity-type])
                       :when (or (:written-with-parts? spec) (u.events/changed-any? event columns))]
                   [mark dependent-type])
        via-types (for [[dependent-via columns] (get-in lookups [:dependency-columns-via entity-type])
                        :when (u.events/changed-any? event columns)]
                    dependent-via)]
    (doseq [[mark dependent-type] marked]
      (swap! batched update-in [mark dependent-type entity-type] (fnil conj #{}) (:id object)))
    (doseq [dependent-via via-types]
      (swap! batched update-in [:dependents-via-changes dependent-via entity-type] (fnil conj #{}) (:id object)))
    (boolean (or (seq marked) (seq via-types)))))

(defn- mark-named!
  "Add `row`, a created row of `model`, to what `batched` marks when the spec of `model` has `:named-by`."
  [batched model row]
  (when (:named-by (dependencies/spec model))
    (swap! batched update-in [:named model] (fnil conj []) row)))

(defn- mark-named-deleted!
  "Add `row`, a deleted row of `model`, to what `batched` marks when the spec of `model` has `:named-by`: the entities
  whose edges end at it."
  [batched model row]
  (when (:named-by (dependencies/spec model))
    (swap! batched update-in [:named-deleted (dependencies/model-type model)] (fnil conj #{}) (:id row))))

(mu/defn- mark-analysis-databases! :- :boolean
  "Mark the analysis of the entities of each type on the Database of the update `event` whose analysis reads a column
  that changes, and return whether it marked any."
  [batched :- Marks
   lookups :- Lookups
   {:keys [model object] :as event} :- [:map]]
  (let [types (when (= :model/Database model)
                (for [[analyzed-type columns] (:analysis-database-columns lookups)
                      :when                   (u.events/changed-any? event columns)]
                  analyzed-type))]
    (doseq [analyzed-type types]
      (swap! batched update-in [:analysis-databases analyzed-type] (fnil conj #{}) (:id object)))
    (boolean (seq types))))

(mu/defn- mark-http-request-row!
  "Have `batched` mark what creating or deleting `row` of `model` changes of the HTTP actions and services: of a
  service, every HTTP action, as they find their service by entity id; of a secret or variable, the service it is
  stored under."
  [batched :- Marks
   model   :- :keyword
   row     :- [:map]]
  (case model
    :model/HttpService
    (swap! batched assoc :http-actions? true)

    (:model/HttpRequestSecret :model/HttpRequestVariable)
    (swap! batched update :http-services (fnil conj #{}) (:service_entity_id row))

    nil))

(mu/defn- mark-update! :- :boolean
  "Mark the statuses that the update `event` makes stale, and return whether it marked any:
  - the entity's own, when a column that the dependency or analysis job reads changes, or on any update of an entity
    written with its parts;
  - what reads the entity's output, when the output changes;
  - its part owners before and after the update, and what reads a Field's remaps, when a part column changes;
  - the data apps of the collections that a Card or an Action leaves and enters;
  - its direct dependents whose specs name the updated entity's type with a changed column, or with any column when
    the entity is written with its parts; and its dependents through an entity of a third type, when their specs name
    a changed column;
  - the analysis of its dependents at any depth whose specs name a changed column as one their analysis compiles
    through;
  - what reads a Database's default schema, when the default schema changes, and the entities on a Database whose
    analysis reads a column that changes;
  - what reads the remap of a Dimension or of the Field of FieldValues, when the remap changes."
  [batched :- Marks
   lookups :- Lookups
   {:keys [model object previous-object] :as event} :- [:map]]
  (let [spec        (dependencies/spec model)
        entity-type (:type spec)
        own         {entity-type #{(:id object)}}
        dependency? (dependencies-changed? event spec)
        analysis?   (u.events/changed-any? event (:analysis-columns spec))
        output?     (output-changed? event)
        part?       (u.events/changed-any? event (:part-columns spec))
        parts?      (boolean (:written-with-parts? spec))
        data-apps?  (data-apps-changed? event)
        schema?     (u.events/changed-any? event (:default-schema-columns spec))
        dependents? (mark-dependents-of-change! batched lookups spec event)
        databases?  (mark-analysis-databases! batched lookups event)]
    (when (or dependency? parts?)
      (mark-own! batched :dependency own))
    (when analysis?
      (mark-own! batched :analysis own))
    (when output?
      (mark-output-changed! batched entity-type object))
    (when part?
      (run! #(mark-part-owner! batched %) (distinct [(part-owner lookups model previous-object)
                                                     (part-owner lookups model object)])))
    (when part?
      (case model
        :model/Field             (mark-remap-targets! batched #{(:id object)})
        :model/FieldUserSettings (mark-remap-targets! batched #{(:field_id object)})
        nil))
    (when data-apps?
      (mark-data-apps! batched [(:collection_id previous-object) (:collection_id object)]))
    (when schema?
      (swap! batched update :default-schema-databases (fnil conj #{}) (:id object)))
    (or dependency? parts? analysis? output? part? data-apps? dependents? schema? databases?
        (case model
          :model/Dimension   (boolean (when (u.events/changed-any? event dimension-columns)
                                        (run! #(mark-dimension! batched lookups %) (distinct [previous-object object]))
                                        true))
          :model/FieldValues (mark-field-values! batched lookups previous-object object)
          false))))

(mu/defn- mark-upstream-analysis-stale!
  "Mark stale the analysis of the transitive dependents of each type in `changes`, `{dependent-type {entity-type
  #{entity-id}}}`, of the entities it names, with one walk of the graph, for the types of which some entity has a
  status. Whether the analysis of a type is on in this process does not matter: the statuses are in the app DB, which
  other processes share, and while the analysis of a type is off the type has no statuses."
  [changes :- [:maybe [:map-of :keyword [:map-of :keyword [:set ms/PositiveInt]]]]]
  (when-let [changes (some->> (not-empty (vec (keys changes)))
                              dependencies.db/types-with-analysis-finding-statuses
                              (select-keys changes)
                              not-empty)]
    (let [starts     (apply merge-with into (vals changes))
          dependents (models.dependency/transitive-dependents
                      (update-vals starts (fn [ids] (mapv #(hash-map :id %) ids))))
          marked     (into {}
                           (keep (fn [dependent-type]
                                   (when-let [ids (not-empty (get dependents dependent-type))]
                                     [dependent-type (set ids)])))
                           (keys changes))]
      (when (seq marked)
        (models.analysis-finding-status/mark-analysis-finding-statuses-stale! marked)))))

(defn- flush-marks!
  "Mark, with a number of statements that does not grow with the writes of the batch, the statuses that `marks` hold:
  the entities' own, the transitive dependents of the measures and snippets, the dependents, the data apps of the
  resource collections, the HTTP actions, the services, the dependents of changes, directly or through another entity, for their dependencies, and
  directly or transitively for their analysis, the entities on Databases whose change they analyze, the entities that
  read default schemas, the entities that name the created rows, the entities whose edges end at the deleted rows of
  models with `:named-by`, the remapped Tables and the remap targets."
  [{:keys [dependency analysis transitive dependents data-app-collections http-actions? http-services dependents-of-changes
           dependents-via-changes
           analysis-dependents-of-changes analysis-upstream-changes analysis-databases default-schema-databases named
           named-deleted remapped-tables remap-targets]}]
  (when (seq dependency)
    (models.dependency-status/mark-dependency-statuses-stale! dependency))
  (when (seq analysis)
    (models.analysis-finding-status/mark-analysis-finding-statuses-stale! analysis))
  (when-let [measures (seq (:measure transitive))]
    (let [dependents (models.dependency/transitive-dependents {:measure (vec measures)})]
      (models.result-metadata-status/mark-result-metadata-statuses-stale! dependents)
      (models.analysis-finding-status/mark-analysis-finding-statuses-stale! dependents)))
  (when-let [snippets (seq (:snippet transitive))]
    (let [dependents (models.dependency/transitive-dependents {:snippet (vec snippets)})]
      (models.dependency-status/mark-dependency-statuses-stale! dependents)
      (models.analysis-finding-status/mark-analysis-finding-statuses-stale! dependents)))
  (when (seq data-app-collections)
    (models.dependency-status/mark-data-app-dependency-statuses-stale! (vec data-app-collections)))
  (when http-actions?
    (models.dependency-status/mark-http-action-dependency-statuses-stale!))
  (when (seq http-services)
    (models.dependency-status/mark-http-service-dependency-statuses-stale! (vec http-services)))
  (doseq [[dependent-type type->ids] dependents-of-changes
          [entity-type entity-ids]   type->ids]
    (models.dependency-status/mark-dependents-dependency-statuses-stale! dependent-type entity-type entity-ids nil))
  (doseq [[[dependent-type via-type] type->ids] dependents-via-changes
          [entity-type entity-ids]             type->ids]
    (models.dependency-status/mark-dependents-dependency-statuses-stale!
     dependent-type entity-type entity-ids via-type))
  (doseq [[dependent-type type->ids] analysis-dependents-of-changes
          [entity-type entity-ids]   type->ids]
    (models.analysis-finding-status/mark-dependents-of-type-analysis-finding-statuses-stale!
     dependent-type entity-type entity-ids))
  (mark-upstream-analysis-stale! analysis-upstream-changes)
  (doseq [[entity-type database-ids] (some->> (not-empty (vec (keys analysis-databases)))
                                              dependencies.db/types-with-analysis-finding-statuses
                                              (select-keys analysis-databases))
          :let                       [ids (get ((:reads-default-schema-of (dependencies/entity-spec entity-type))
                                                (vec database-ids))
                                               entity-type)]
          :when                      (seq ids)]
    (models.analysis-finding-status/mark-analysis-finding-statuses-stale! {entity-type ids}))
  (when (seq default-schema-databases)
    (doseq [entity-type (dependencies/entity-types)
            :let        [reads-default-schema-of (:reads-default-schema-of (dependencies/entity-spec entity-type))]
            :when       reads-default-schema-of
            :let        [type->ids (reads-default-schema-of (vec default-schema-databases))]
            :when       (seq type->ids)]
      (models.dependency-status/mark-dependency-statuses-stale! type->ids)))
  (doseq [[model rows] named
          :let         [type->ids ((:named-by (dependencies/spec model)) rows)]
          :when        (seq type->ids)]
    (models.dependency-status/mark-dependency-statuses-stale! type->ids))
  ;; the edges to a deleted row are still stored: they are deleted after the row is
  (doseq [[entity-type entity-ids] named-deleted]
    (models.dependency-status/mark-dependents-dependency-statuses-stale! nil entity-type entity-ids nil))
  (doseq [[entity-type entity-ids] dependents]
    (models.result-metadata-status/mark-dependents-result-metadata-statuses-stale! entity-type entity-ids)
    (models.analysis-finding-status/mark-dependents-analysis-finding-statuses-stale! entity-type entity-ids))
  (let [remapped (into (set remapped-tables)
                       (when (seq remap-targets)
                         (dependencies.db/remapped-table-ids remap-targets)))]
    (when (seq remapped)
      (let [dependents (models.dependency/transitive-dependents {:table (mapv #(hash-map :id %) remapped)})]
        (models.result-metadata-status/mark-result-metadata-statuses-stale! dependents)
        (models.analysis-finding-status/mark-analysis-finding-statuses-stale! dependents)))))

(mu/defn- mark-insert!
  "Mark what inserting `row` of `model` changes; a new entity has no status, which has the jobs process it."
  [batched :- Marks
   lookups :- Lookups
   model   :- :keyword
   row     :- [:map]]
  (when (:part-of (dependencies/spec model))
    (mark-part-owner! batched (part-owner lookups model row)))
  (mark-named! batched model row)
  (mark-http-request-row! batched model row)
  (case model
    (:model/Action :model/Card) (mark-data-apps! batched [(:collection_id row)])
    :model/Dimension            (mark-dimension! batched lookups row)
    :model/FieldValues          (mark-field-values! batched lookups nil row)
    :model/FieldUserSettings    (mark-remap-targets! batched #{(:field_id row)})
    nil))

(mu/defn- mark-delete!
  "Mark what deleting `row` of `model` changes: the entity it is a part of, what reads a deleted entity, and the
  analysis of the dependents, at any depth, whose specs name its type in `:analysis-columns-upstream`."
  [batched :- Marks
   lookups :- Lookups
   model   :- :keyword
   row     :- [:map]]
  (when (:part-of (dependencies/spec model))
    (mark-part-owner! batched (part-owner lookups model row)))
  (mark-named-deleted! batched model row)
  (mark-http-request-row! batched model row)
  (case model
    (:model/Action :model/Card) (mark-data-apps! batched [(:collection_id row)])
    :model/Dimension            (mark-dimension! batched lookups row)
    :model/FieldValues          (mark-field-values! batched lookups row nil)
    :model/Field                (mark-remap-targets! batched #{(:id row)})
    :model/FieldUserSettings    (mark-remap-targets! batched #{(:field_id row)})
    nil)
  (when-let [entity-type (dependencies/model-type model)]
    (mark-output-changed! batched entity-type row)
    (doseq [[dependent-type _columns] (get-in lookups [:analysis-columns-upstream entity-type])]
      (swap! batched update-in [:analysis-upstream-changes dependent-type entity-type] (fnil conj #{}) (:id row)))))

(def ^:private spec-less-models
  "The models without a dependencies spec whose writes the jobs read all the same: the remaps of Dimensions and
  FieldValues, which the marking above handles."
  #{:model/Dimension :model/FieldValues})

(defn- jobs-read?
  "Whether the jobs read the writes of the model of `event`: those with a dependencies spec and the
  [[spec-less-models]]."
  [{:keys [model]}]
  (boolean (or (contains? spec-less-models model) (dependencies/spec model))))

(defn- mark-event!
  "Mark what the `event` makes stale, returning whether it marked anything the jobs read."
  [batched lookups {:keys [model operation object previous-object] :as event}]
  (case operation
    :create (do (mark-insert! batched lookups model object) true)
    :update (mark-update! batched lookups event)
    :delete (do (mark-delete! batched lookups model previous-object) true)))

(defn- mark-batch!
  "Mark what the row `events`, one batch of a lifecycle event, make stale, once per entity, with a number of statements
  that does not grow with the events, and return whether any marked something the jobs read."
  [events]
  (let [lookups (load-lookups events)
        batched (atom {})
        marked? (some true? (doall (map #(mark-event! batched lookups %) events)))]
    (flush-marks! @batched)
    (boolean marked?)))

(defn- mark-events!
  "Mark what the row `events` of one lifecycle event make stale, in batches of `delete-partition-size` events, the size
  of a read keyed by ids, and trigger the jobs once the transaction commits."
  [events]
  (when (premium-features/has-feature? :dependencies)
    (when (some true? (doall (map mark-batch! (partition-all mdb/delete-partition-size events))))
      (trigger-jobs!))))

(events/derive! :metabase/lifecycle-event ::dependencies)

(methodical/defmethod events/publish-event! ::dependencies
  [topic event]
  (when-let [events (not-empty (filterv jobs-read? (u.events/row-events topic event)))]
    (mark-events! events)))

;;; ------------------------------------------- Remote sync objects -------------------------------------------

(events/derive! :metabase/lifecycle-event ::remote-sync-objects)

(methodical/defmethod events/publish-event! ::remote-sync-objects
  "Mark what the writes change of the YAML of the rows remote sync syncs, whether or not remote sync is on, so the
  YAML is current whenever it is turned on again."
  [topic event]
  (when-let [events (not-empty (deps.remote-sync-object/marked-events (u.events/row-events topic event)))]
    (run! deps.remote-sync-object/mark-events! (partition-all mdb/delete-partition-size events))
    (when (premium-features/has-feature? :remote-sync)
      (trigger-jobs!))))

(events/derive! ::transform-run :metabase/event)
(events/derive! :event/transform-run-complete ::transform-run)

(methodical/defmethod events/publish-event! ::transform-run
  "Make the output Table of a transform run depend on the transform."
  [_topic {{:keys [transform-id table-id]} :object}]
  (when (premium-features/has-feature? :dependencies)
    (when table-id
      (models.dependency/replace-dependencies! :table table-id {:transform #{transform-id}}))
    (trigger-jobs!)))

(events/derive! ::premium-token :metabase/event)
(events/derive! :event/premium-token-update ::premium-token)

(methodical/defmethod events/publish-event! ::premium-token
  "Restart every job, since they stop while the dependencies feature is disabled."
  [_topic _event]
  (when (premium-features/has-feature? :dependencies)
    (trigger-jobs-now!)))
