(ns metabase.parameters.params
  "Utility functions for dealing with parameters for Dashboards and Cards.

  Parameter are objects that exists on Dashboard/Card. In FE terms, we call it \"Widget\".
  The values of a parameter is provided so the Widget can show a list of options to the user.


  There are 3 mains ways to provide values to a parameter:
  - chain-filter: see [metabase.parameters.chain-filter]
  - field-values: see [metabase.parameters.field-values]
  - custom-values: see [metabase.parameters.custom-values]"
  (:require
   [clojure.set :as set]
   [malli.error :as me]
   [medley.core :as m]
   [metabase.dashboards.schema]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.expression :as lib.expression]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.parameters.db :as parameters.db]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                     SHARED                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn param-type->op
  "The MBQL filter operator a chain-filter constraint should use for a parameter of `param-type`."
  [param-type]
  (if (get-in lib.schema.parameter/types [param-type :operator])
    (keyword (name param-type))
    :=))

(defn param-type->default-options
  "Default chain-filter constraint options based on parameter type."
  [param-type]
  (when (#{:string/contains :string/does-not-contain :string/starts-with :string/ends-with} param-type)
    {:case-sensitive false}))

(defn assert-valid-parameters
  "Receive a Parameterized Object and check if its parameters is valid."
  [{:keys [parameters]}]
  (let [schema [:maybe ::parameters.schema/parameters]]
    (when-let [error (mr/explain schema parameters)]
      (throw (ex-info (str ":parameters must be a sequence of maps with :id and :type keys; "
                           (pr-str (me/humanize error)))
                      {:parameters parameters
                       :errors     (me/humanize error)})))))

(defn assert-valid-parameter-mappings
  "Receive a Parameterized Object and check if its parameters is valid."
  [{parameter-mappings :parameter_mappings}]
  (let [schema [:maybe [:sequential ::parameters.schema/parameter-mapping]]]
    (when-not (mr/validate schema parameter-mappings)
      (throw (ex-info ":parameter_mappings must be a sequence of maps with :parameter_id and :type keys"
                      {:parameter_mappings parameter-mappings
                       :errors             (me/humanize (mr/explain schema parameter-mappings))})))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *ignore-current-user-perms-and-return-all-field-values*
  "Whether to ignore permissions for the current User and return *all* FieldValues for the Fields being parameterized by
  Cards and Dashboards. This determines how `:param_values` gets hydrated for Card and Dashboard. Normally, this is
  `false`, but the public and embed versions of the API endpoints can bind this to `true` to bypass normal perms
  checks (since there is no current User) and get *all* values."
  false)

(mu/defn- template-tag-name->field-id :- [:maybe ::lib.schema.id/field]
  "Fetch the Field ID of the template tag named `template-tag-name` in `card`."
  [template-tag-name :- :string
   card              :- :metabase.queries.schema/card]
  (or (some-> card
              :dataset_query
              not-empty
              lib-be/normalize-query
              lib/all-template-tags-map
              (get template-tag-name)
              :field-id)
      (do
        (log/trace "Could not find matching Field ID for target template tag")
        nil)))

(mu/defn param-target->field-id :- [:maybe ::lib.schema.id/field]
  "Parse a Card parameter `target` form, which looks something like `[:dimension [:field-id 100]]`, and return the Field
  ID it references (if any)."
  [target :- ::lib.schema.common/possibly-unnormalized-clause
   ;; TODO (Cam 9/25/25) -- `card` should actually be required but I don't have all day to fix broken tests from
   ;; before I schematized this.
   card   :- [:maybe :metabase.queries.schema/card]]
  (let [target (lib/normalize ::lib.schema.parameter/target target)]
    (or
     (when card
       (when-let [template-tag-name (lib/parameter-target-template-tag-name target)]
         (template-tag-name->field-id template-tag-name card)))
     (lib/parameter-target-field-id target))))

(defn- pk-fields
  "Return the `fields` that are PK Fields."
  [fields]
  (filter #(isa? (:semantic_type %) :type/PK) fields))

(def param-field-columns
  "The only Field columns appropriate for returning in public/embedded API endpoints, which make heavy use of the
  functions in this namespace. Used to narrow the Fields selected here, and by the public/embed endpoints to strip
  every other column from the Fields (and their hydrated `:target`/`:name_field`) in `:param_fields`.

  A parameter widget reads all of these. `:effective_type` decides which widget a coerced Field gets, and
  `:settings` formats the values it shows."
  [:id :table_id :display_name :base_type :effective_type :name :semantic_type :has_field_values
   :fk_target_field_id :settings])

(defn- fields->table-id->name-field
  "Given a sequence of `fields,` return a map of Table ID -> to a `:type/Name` Field in that Table, if one exists. In
  cases where more than one name Field exists for a Table, this just adds the first one it finds."
  [fields]
  (when-let [table-ids (seq (map :table_id fields))]
    (m/index-by :table_id (-> (parameters.db/active-name-fields-for-tables param-field-columns table-ids)
                              ;; run [[metabase.lib.field/infer-has-field-values]] on these Fields so their values of
                              ;; `has_field_values` will be consistent with what the FE expects. (e.g. we'll return
                              ;; `:list` instead of `:auto-list`.)
                              (t2/hydrate :has_field_values)))))

(methodical/defmethod t2/simple-hydrate [nil :name_field]
  "Not really 100% sure why this is even needed but when we do recursive hydration of `[:target :name_field]` it tries
  to hydrate for `nil`... I guess we have to explicitly tell it to do nothing."
  [_model _k _nil]
  nil)

(methodical/defmethod t2/batched-hydrate [:model/Field :name_field]
  "For all `fields` that are `:type/PK` Fields, look for a `:type/Name` Field belonging to the same Table. For each
  Field, if a matching name Field exists, add it under the `:name_field` key. This is so the Fields can be used in
  public/embedded field values search widgets. This only includes the information needed to power those widgets, and
  no more."
  [_model _k fields]
  (let [table-id->name-field (fields->table-id->name-field (pk-fields fields))]
    (for [field fields]
      ;; add matching `:name_field` if it's a PK
      (when field
        (assoc field :name_field (when (isa? (:semantic_type field) :type/PK)
                                   (table-id->name-field (:table_id field))))))))

;; We hydrate the `:human_readable_field` for each Dimension using the usual hydration logic, so it contains columns we
;; don't want to return. The two functions below work to remove the unneeded ones.

(defn- remove-dimension-nonpublic-columns
  "Strip nonpublic columns from a `dimension` and from its hydrated human-readable Field."
  [dimension]
  (some-> dimension
          ;; nil when the app DB sandbox hides the human-readable Field
          (u/update-some :human_readable_field #(select-keys % param-field-columns))
          ;; these aren't exactly secret but you the frontend doesn't need them either so while we're at it let's go
          ;; ahead and strip them out
          (dissoc :created_at :updated_at)))

(defn- remove-dimensions-nonpublic-columns
  "Strip nonpublic columns from the hydrated human-readable Field in the hydrated Dimensions in `fields`."
  [fields]
  (for [field fields]
    (update field :dimensions (partial map remove-dimension-nonpublic-columns))))

(defn- remove-param-field-non-public-columns
  "Strip every column but [[param-field-columns]] from a `:param_fields` Field, recursing into the nested Fields it
  carries: its `:name_field`, its FK `:target` (and that target's `:name_field`), and the `:human_readable_field` of
  its `:dimensions`; `nil` nested Fields are dropped. The frontend depends on the nested Fields to decide whether to
  call the remapping endpoints, but when the request carries a session, `:target` hydrates as a full Field row, so
  without this it carries columns like `:fingerprint` and `:description`."
  [field]
  (-> (select-keys field (conj param-field-columns :name_field :target :dimensions))
      (u/update-some :name_field remove-param-field-non-public-columns)
      (u/update-some :target remove-param-field-non-public-columns)
      (u/update-some :dimensions (partial mapv #(u/update-some % :human_readable_field
                                                               remove-param-field-non-public-columns)))))

(defn remove-param-fields-non-public-columns
  "Strip non-public columns from every Field in the hydrated `:param_fields` of a Card or Dashboard. Used by the
  public/embed endpoints; see [[remove-param-field-non-public-columns]]."
  [card-or-dashboard]
  (m/update-existing card-or-dashboard :param_fields update-vals #(mapv remove-param-field-non-public-columns %)))

(defn- hydrate-param-field-targets
  "Attach each FK Field's `:target`, with the `:name_field` that labels the target's
  values. The usual `:target` hydration reads the target Field through permissions,
  which an anonymous public or embedded request does not have, so it is selected
  directly here. Without the target a public parameter widget cannot label an FK's
  values."
  [fields]
  (let [target-ids (into #{} (keep :fk_target_field_id) fields)
        id->target (when (seq target-ids)
                     (m/index-by :id (-> (parameters.db/fields-with-columns param-field-columns target-ids)
                                         (t2/hydrate :has_field_values :name_field))))]
    (for [field fields]
      (assoc field :target (some-> (:fk_target_field_id field) id->target)))))

(defn- param-fields-by-id
  "The Fields with `field-ids` as hydrated `:param_fields` return them, by id, with only the information needed to power
  public or embedded parameter widgets."
  [field-ids]
  (when (seq field-ids)
    (m/index-by :id (-> (parameters.db/fields-with-columns param-field-columns field-ids)
                        (t2/hydrate :has_field_values :name_field [:dimensions [:human_readable_field :has_field_values]])
                        hydrate-param-field-targets
                        remove-dimensions-nonpublic-columns))))

(defn- param-id->fields
  "The map of parameter id -> Fields of `param-id->field-ids`, the Fields taken from `field-id->field`."
  [param-id->field-ids field-id->field]
  (m/map-vals #(into [] (keep field-id->field) %) param-id->field-ids))

(mu/defn- param-field-ids->fields
  "Get the Fields (as a map of Parameter ID -> Fields) that should be returned for hydrated `:param_fields` for a Card
  or Dashboard. These only contain the minimal amount of information necessary needed to power public or embedded
  parameter widgets."
  [param-id->field-ids :- [:maybe [:map-of ::lib.schema.parameter/id [:set ::lib.schema.id/field]]]]
  (param-id->fields param-id->field-ids (param-fields-by-id (into #{} cat (vals param-id->field-ids)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               DASHBOARD-SPECIFIC                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(mr/def ::param-dashcard-info
  "Internal bookkeeping for one parameter `mapping` on a hydrated `dashcard`: the dashcard, the mapping, and the
  parameter target's Field ID when the target is already field-id-based (nil when it must be resolved from filterable
  columns)."
  [:map {:closed true}
   [:dashcard              :metabase.dashboards.schema/dashboard-card]
   [:param-mapping         ::parameters.schema/parameter-mapping-with-dashcard]
   [:param-target-field-id [:maybe ::lib.schema.id/field]]])

(mr/def ::field-id-context
  "Accumulator threaded through [[field-id-into-context-rf]]."
  [:map {:closed true}
   [:card-id->filterable-columns [:map-of ::lib.schema.id/card [:map-of :int [:sequential ::lib.schema.metadata/column]]]]
   [:param-id->field-ids        [:map-of ::lib.schema.parameter/id [:set ::lib.schema.id/field]]]])

(mu/defn- card->filterable-columns-query :- [:maybe ::lib.schema/query]
  "Build the lib query whose filterable columns we want for `card` at `stage-number`, or nil when `card` has no query."
  [card         :- :metabase.queries.schema/card
   stage-number :- :int]
  (when (and (seq (:dataset_query card)) (pos-int? (:database_id card)))
    (let [metadata-provider (lib-be/application-database-metadata-provider (:database_id card))
          ;; Regular questions are used directly. If a model or metric has been used directly in this card, wrap it
          ;; into a query against that model or metric.
          query (lib/query metadata-provider (if (= :question (:type card))
                                               (:dataset_query card)
                                               (lib.metadata/card metadata-provider (:id card))))]
      ;; for backward compatibility, append a filter stage only with explicit stage numbers
      (cond-> query (>= stage-number 0) lib/ensure-filter-stage))))

(mu/defn filterable-columns-for-query :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Get the filterable columns of `card`'s query at `stage-number`."
  [card         :- :metabase.queries.schema/card
   stage-number :- :int]
  (when-let [query (card->filterable-columns-query card stage-number)]
    (when (and (>= stage-number -1) (< stage-number (lib/stage-count query)))
      (lib/filterable-columns query stage-number))))

(defn- ensure-filterable-columns-for-card
  [ctx
   {database-id   :database_id
    dataset-query :dataset_query
    card-id       :id
    :as           card}
   stage-number]
  (cond-> ctx
    (and (not (get-in ctx [:card-id->filterable-columns card-id stage-number]))
         (seq dataset-query)
         (pos-int? database-id))
    (assoc-in [:card-id->filterable-columns card-id stage-number]
              (or (filterable-columns-for-query card stage-number) []))))

(defn- field-id-from-dashcards-filterable-columns
  "Update the `ctx` with `field-id`. This function is supposed to be used on params where target is a name field, in
  reducing step of [[field-id-into-context-rf]], when it is certain that param target is no integer id field."
  [ctx param-dashcard-info stage-number]
  (let [param-id           (get-in param-dashcard-info [:param-mapping :parameter_id])
        param-target       (get-in param-dashcard-info [:param-mapping :target])
        card-id            (or (get-in param-dashcard-info [:param-mapping :card_id])
                               (get-in param-dashcard-info [:dashcard :card :id]))
        filterable-columns (get-in ctx [:card-id->filterable-columns card-id stage-number])
        param-target       (lib/normalize ::lib.schema.parameter/target param-target)]
    (if-some [field-id (when (seq filterable-columns)
                         (when (lib/parameter-target-field-name param-target)
                           ;; TODO it's basically a workaround for ignoring non-dimension parameter targets such as SQL variables
                           ;; TODO code is misleading; let's check for :dimension and drop the match call here
                           (->> filterable-columns
                                (lib/find-matching-column (lib/parameter-target-field-ref param-target))
                                :id)))]
      (-> ctx
          (update :param-id->field-ids #(merge {param-id #{}} %))
          (update-in [:param-id->field-ids param-id] conj field-id))
      ctx)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *field-id-context*
  "Context for effective computation of field ids for parameters. Bound in
  the [[metabase.dashboards-rest.api/hydrate-dashboard-details]]. Meant to be used in the [[field-id-into-context-rf]], to
  re-use values of previous `filterable-columns` computations (during the reduction itself and hydration of
  `:param_fields` and `:param_values` at the time of writing)."
  nil)

(def empty-field-id-context
  "Context for effective field id computation. See the [[field-id-into-context-rf]]'s docstring."
  {:card-id->filterable-columns {}
   :param-id->field-ids         {}})

(mu/defn- param-dashcard-info->card :- [:maybe :metabase.queries.schema/card]
  "The Card on `param-dashcard-info`'s dashcard that its parameter mapping targets: matched by the mapping's `:card_id`
  against the dashcard's main Card and series Cards, falling back to the main Card when the mapping has no `:card_id`."
  [{:keys [param-mapping dashcard] :as _param-dashcard-info} :- ::param-dashcard-info]
  (if-let [card-id (:card_id param-mapping)]
    (m/find-first #(= (:id %) card-id)
                  (cons (:card dashcard) (:series dashcard)))
    (:card dashcard)))

(mu/defn- param-dashcard-info->stage-number :- :int
  "The query stage of `param-dashcard-info`'s parameter target whose filterable columns we need, or -1 when the target
  doesn't pin a stage."
  [{:keys [param-mapping] :as _param-dashcard-info} :- ::param-dashcard-info]
  (get-in param-mapping [:target 2 :stage-number] -1))

(mu/defn- field-id-into-context-rf
  "Reducing function that generates _field id_ corresponding to `:parameter` of `param-dashcard-info` if possible,
  and returns new _context_ (`ctx`) with the _field id_ added.

  When used in `transduce`:
    - 0-arity ensures re-use of existing [[*field-id-context*]] if available,
    - 1-arity is used to return set of _field ids_ accumulated by transucing process instead of a _context_.

  Then, 2-arity gets the _field id_ either from (1) target, (2) card's `:results_metadata`, or (3) filterable columns.
  If computed, filterable columns are added to the context for re-use either in next reduction steps, or in next call
  to this function by means of [[*field-id-context*]]."
  ([]
   (or
    (some-> *field-id-context* deref)
    empty-field-id-context))
  ([ctx :- ::field-id-context]
   (when (some-> *field-id-context* deref)
     (swap! *field-id-context* update :card-id->filterable-columns
            merge (:card-id->filterable-columns ctx)))
   (:param-id->field-ids ctx))
  ([ctx :- ::field-id-context
    {:keys [param-mapping param-target-field-id] :as param-dashcard-info} :- ::param-dashcard-info]
   (let [param-id (:parameter_id param-mapping)]
     ;; Get the field id from the field-clause if it contains it. This is the common case
     ;; for mbql queries.
     (if param-target-field-id
       (update-in ctx [:param-id->field-ids param-id] (fnil conj #{}) param-target-field-id)
       ;; In case the card doesn't have the same result_metadata columns as filterable columns (a question that
       ;; aggregates a native query model with a field that was mapped to a db field), we need to load metadata in
       ;; [[ensure-filterable-columns-for-card]] to find the originating field. (#42829)
       (let [card         (param-dashcard-info->card param-dashcard-info)
             stage-number (param-dashcard-info->stage-number param-dashcard-info)]
         (-> ctx
             (ensure-filterable-columns-for-card card stage-number)
             (field-id-from-dashcards-filterable-columns param-dashcard-info stage-number)))))))

(defn- find-card-for-mapping
  "Find the card that a parameter mapping refers to. Looks up the card by `:card_id` from both
  the primary card and series cards on the dashcard, falling back to the primary card."
  [dashcard mapping]
  (let [card (if-let [card-id (:card_id mapping)]
               (or (m/find-first #(= (:id %) card-id)
                                 (cons (:card dashcard) (:series dashcard)))
                   (:card dashcard))
               (:card dashcard))]
    (cond-> card
      (string? (:type card))          (update :type keyword)
      (seq (:dataset_query card))     (update :dataset_query lib-be/normalize-query))))

(mu/defn- mapping->param-dashcard-info :- ::param-dashcard-info
  "Build the `param-dashcard-info` for a parameter `mapping` on `dashcard`, resolving `:param-target-field-id` when the
  target is already field-id-based. `card` is the Card that the mapping filters, as [[find-card-for-mapping]] gives it."
  ([dashcard :- :metabase.dashboards.schema/dashboard-card
    mapping  :- ::parameters.schema/parameter-mapping-with-dashcard]
   (mapping->param-dashcard-info dashcard mapping (find-card-for-mapping dashcard mapping)))
  ([dashcard :- :metabase.dashboards.schema/dashboard-card
    mapping  :- ::parameters.schema/parameter-mapping-with-dashcard
    card     :- [:maybe :metabase.queries.schema/card]]
   {:dashcard              dashcard
    :param-mapping         mapping
    :param-target-field-id (when (:target mapping)
                             (param-target->field-id (:target mapping) card))}))

(mu/defn- preload-param-filterable-columns! :- :nil
  "Bulk-load up front the metadata that the per-Card [[filterable-columns-for-query]] computations (run lazily by
  [[field-id-into-context-rf]]) will need, so those computations hit the metadata-provider cache instead of fetching
  objects one at a time. Only Cards whose parameter target is not field-id-based need filterable columns; we build
  their queries here (the same way [[ensure-filterable-columns-for-card]] does, via [[card->filterable-columns-query]]),
  gather the entities they reference, and bulk-load them per Database. Requires a metadata-provider cache scope (asserted
  by [[card->filterable-columns-query]]), since there'd otherwise be no shared cache to warm."
  [param-dashcard-infos :- [:sequential ::param-dashcard-info]]
  (doseq [[database-id infos] (->> param-dashcard-infos
                                   ;; field-id-based targets are resolved without filterable columns, so nothing to preload
                                   (remove :param-target-field-id)
                                   (group-by (comp :database_id param-dashcard-info->card))
                                   (filter (fn [[database-id _infos]] (pos-int? database-id))))]
    (when-let [queries (not-empty (into [] (keep (fn [info]
                                                   (card->filterable-columns-query
                                                    (param-dashcard-info->card info)
                                                    (param-dashcard-info->stage-number info))))
                                        infos))]
      (lib-be/bulk-load-query-metadata! (lib-be/application-database-metadata-provider database-id)
                                        (lib/all-referenced-entity-ids queries {:include-implicitly-joinable? true})))))

(mu/defn dashcards->param-id->field-ids* :- [:map-of ::lib.schema.parameter/id [:set ::lib.schema.id/field]]
  "Return map of parameter ids to mapped field ids."
  [dashcards :- [:sequential :metabase.dashboards.schema/dashboard-card]]
  (let [param-dashcard-infos (into []
                                   (mapcat (fn [dashcard]
                                             (for [mapping (:parameter_mappings dashcard)]
                                               (mapping->param-dashcard-info dashcard mapping))))
                                   dashcards)]
    (preload-param-filterable-columns! param-dashcard-infos)
    (transduce identity field-id-into-context-rf param-dashcard-infos)))

(declare card->template-tag-id->field-ids)

(mu/defn- dashcards->param-id->field-ids :- [:map-of ::lib.schema.parameter/id [:set ::lib.schema.id/field]]
  "Return a map of Parameter ID to the set of Field IDs referenced by parameters in the Cards on the given `dashcards`,
  or `nil` if none are referenced. `dashcards` must be hydrated with :card."
  [dashcards :- [:sequential :metabase.dashboards.schema/dashboard-card]]
  (transduce (comp (map :card)
                   (map card->template-tag-id->field-ids))
             (partial merge-with set/union)
             (dashcards->param-id->field-ids* dashcards)
             dashcards))

(mu/defn dashcards->param-field-ids :- [:set ::lib.schema.id/field]
  "Return a set of Field IDs referenced by parameters in Cards in the given `dashcards`, or `nil` if
  none are referenced. `dashcards` must be hydrated with :card."
  [dashcards :- [:sequential :metabase.dashboards.schema/dashboard-card]]
  (into #{} cat (vals (dashcards->param-id->field-ids dashcards))))

(mr/def ::mapping-target-kind
  [:enum :column :expression :field-filter :sql-variable :unknown])

(defn- normalize-target [target]
  (try (lib/normalize ::lib.schema.parameter/target target) (catch Exception _ nil)))

(defn- normalized-target-kind
  "The [[mapping-target-kind]] of the normalized `target`, or `:unknown` when it is nil."
  [target]
  (cond
    (nil? target)                                    :unknown
    (lib/parameter-target-template-tag-name target) (if (= :variable (first target)) :sql-variable :field-filter)
    (lib/parameter-target-expression-name target)   :expression
    (= :dimension (first target))                    :column
    :else                                            :unknown))

(mu/defn mapping-target-kind :- ::mapping-target-kind
  "What the parameter `target` of a dashcard mapping points at: `:column` (a column of the query), `:expression` (a
  custom column of the query), `:field-filter` or `:sql-variable` (a field filter or a basic variable of a SQL
  question), or `:unknown`."
  [target :- [:maybe ::lib.schema.parameter/target]]
  (normalized-target-kind (normalize-target target)))

(defn- normalized-target-column-name
  "The name of the custom column, or of the column by name, that the normalized `target` names, or nil."
  [target]
  (when target
    (or (lib/parameter-target-expression-name target)
        (lib/parameter-target-field-name target))))

(mu/defn- card-has-expression? :- :boolean
  "Whether a filter of `card` on the custom column that the normalized `target` names finds the custom column."
  [{:keys [dataset_query], card-type :type} :- [:maybe :metabase.queries.schema/card]
   target                                   :- ::lib.schema.parameter/target]
  (let [explicit-stage (:stage-number (lib/parameter-target-dimension-options target))
        stage-number   (or explicit-stage 0)]
    (and (boolean (seq dataset_query))
         (< -1 stage-number (lib/stage-count dataset_query))
         ;; an explicit stage of a model or a metric filters its results, in a stage that has no custom columns
         (or (nil? explicit-stage) (= :question card-type))
         ;; only the stage of the target counts: a filter on a custom column of an earlier stage or of the source
         ;; question fails, or gives no rows
         (some? (lib.expression/maybe-resolve-expression dataset_query stage-number
                                                         (lib/parameter-target-expression-name target))))))

(mu/defn dashcard-mapping-targets :- [:sequential [:map {:closed true}
                                                   [:kind        ::mapping-target-kind]
                                                   [:field-id    [:maybe ::lib.schema.id/field]]
                                                   [:column-name [:maybe :string]]
                                                   [:card        [:maybe :metabase.queries.schema/card]]]]
  "For each `[dashcard mapping]` pair of `dashcard-mappings`, in the same order, the `:kind` of the mapping's target,
  the `:card` that it filters (the dashcard's Card or one of its series), the `:field-id` of the Field that it
  filters, or nil when it filters no Field or the Field is not found, and the `:column-name` of the custom column or
  of the column by name that the target names, or nil. A custom column that the Card does not have in the stage of the
  target is a `:column` with no Field. A target that names a column by name (of a model or of a question on a SQL
  question) resolves with the filterable columns of the Card, as for the values of a dashboard filter. Each dashcard
  must be hydrated with `:card` and `:series`."
  [dashcard-mappings :- [:sequential [:tuple :metabase.dashboards.schema/dashboard-card
                                      ::parameters.schema/parameter-mapping-with-dashcard]]]
  (lib-be/with-metadata-provider-cache
    (let [cards (mapv (fn [[dashcard mapping]] (find-card-for-mapping dashcard mapping)) dashcard-mappings)
          infos (mapv (fn [[dashcard mapping] card] (mapping->param-dashcard-info dashcard mapping card))
                      dashcard-mappings cards)]
      (preload-param-filterable-columns! infos)
      (first
       (reduce (fn [[targets ctx] [{:keys [param-mapping] :as info} card]]
                 (let [ctx      (field-id-into-context-rf (assoc ctx :param-id->field-ids {}) info)
                       field-id (first (get-in ctx [:param-id->field-ids (:parameter_id param-mapping)]))
                       target   (normalize-target (:target param-mapping))
                       kind     (normalized-target-kind target)]
                   [(conj targets {:kind        (if (and (= :expression kind) (not (card-has-expression? card target)))
                                                  :column
                                                  kind)
                                   :field-id    field-id
                                   :column-name (normalized-target-column-name target)
                                   :card        card})
                    ctx]))
               [[] empty-field-id-context]
               (map vector infos cards))))))

(mu/defn dashboard-param->field-ids :- [:set ::lib.schema.id/field]
  "Return field ids mapped to the parameter. `dashcard` and `card` must be present for each mapping."
  [{:keys [mappings]} :- ::parameters.schema/resolved-parameter]
  (let [param-dashcard-infos (mapv (fn [mapping]
                                     (mapping->param-dashcard-info (:dashcard mapping) mapping))
                                   mappings)]
    (preload-param-filterable-columns! param-dashcard-infos)
    (into #{} cat (vals (transduce identity field-id-into-context-rf param-dashcard-infos)))))

(methodical/defmethod t2/batched-hydrate [:model/Dashboard :param_fields]
  "Add a `:param_fields` map (parameter or template-tag ID -> vector of Fields) for all of the Fields referenced by
  the parameters of a Dashboard."
  [_model k dashboards]
  (let [dashboards          (t2/hydrate dashboards [:dashcards :card :series])
        param-id->field-ids (mapv (comp dashcards->param-id->field-ids :dashcards) dashboards)
        field-id->field     (param-fields-by-id (into #{} (comp (mapcat vals) cat) param-id->field-ids))]
    (mapv (fn [dashboard ids]
            (assoc dashboard k (param-id->fields ids field-id->field)))
          dashboards
          param-id->field-ids)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 CARD-SPECIFIC                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(mu/defn- card->template-tag-id->field-ids :- [:maybe [:map-of
                                                       ::lib.schema.template-tag/id
                                                       [:set ::lib.schema.id/field]]]
  "Return a map of Param IDs to sets of Field IDs referenced by each template tag parameter in this `card`.

  Mostly used for determining Fields referenced by Cards for purposes other than processing queries. Filters out
  `:field` clauses which use names."
  [card :- [:maybe :metabase.queries.schema/card]]
  (some-> card :dataset_query not-empty lib-be/normalize-query lib/all-template-tags-id->field-ids))

(methodical/defmethod t2/simple-hydrate [:model/Card :param_fields]
  "Add a `:param_fields` map (template-tag ID -> vector of Fields) for all of the Fields referenced by the parameters
  of a Card."
  [_model k card]
  (let [param-fields (or (some-> card card->template-tag-id->field-ids param-field-ids->fields)
                         {})]
    (assoc card k param-fields)))

(mu/defn card->template-tag-field-ids :- [:maybe [:set {:min 1} ::lib.schema.id/field]]
  "Returns a set of all Field IDs referenced by template tags on this card.

  To get these IDs broken out by the Param ID that references them, use [[card->template-tag-param-id->field-ids]]."
  [card :- [:maybe :metabase.queries.schema/card]]
  (some-> card :dataset_query not-empty lib-be/normalize-query lib/all-template-tag-field-ids not-empty))

(def ^:private ParamWithMapping
  [:map
   [:id ms/NonBlankString]
   [:name ms/NonBlankString]
   [:mappings [:maybe [:set ::parameters.schema/parameter-mapping-with-dashcard]]]])

;; Kept out of [[metabase.dashboards.models.dashboard]] so the query processor can use it without
;; depending on the Dashboard model.
(mu/defn dashboard->resolved-params :- [:map-of ms/NonBlankString ParamWithMapping]
  "Return map of Dashboard parameter key -> param with resolved `:mappings` (see the `:resolved-params` hydration
  in [[metabase.dashboards.models.dashboard]] for an example). Callers that only need the mappings (e.g. the QP) can
  pass slim dashcards instead of paying for the full hydration."
  [dashboard :- :metabase.dashboards.schema/dashboard]
  (let [param-key->mappings (apply
                             merge-with set/union
                             (for [dashcard (:dashcards dashboard)
                                   param    (:parameter_mappings dashcard)]
                               {(:parameter_id param) #{(assoc param :dashcard dashcard)}}))]
    (into {} (for [{param-key :id, :as param} (:parameters dashboard)]
               [(u/qualified-name param-key) (assoc param :mappings (get param-key->mappings param-key))]))))
