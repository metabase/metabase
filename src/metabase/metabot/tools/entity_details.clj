(ns metabase.metabot.tools.entity-details
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.api.common :as api]
   [metabase.collections.curation :as collections.curation]
   [metabase.collections.models.collection :as collection]
   [metabase.documents.core :as documents]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.models.interface :as mi]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.revisions.core :as revisions]
   [metabase.util :as u]
   [metabase.util.humanization :as u.humanization]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- entity-id-for-measure-or-segment
  "Look up the portable `entity_id` for a measure or segment by numeric id. The lib metadata
  view of measures and segments doesn't carry `:entity-id`, so we hit the app DB directly.
  `model-key` is `:model/Measure` or `:model/Segment`."
  [model-key id]
  (when id
    (case model-key
      :model/Measure (metabot.db/measure-entity-id id)
      :model/Segment (metabot.db/segment-entity-id id))))

(defn- convert-measure-or-segment
  "Convert a measure or segment metadata object to the format expected by the API.
   `definition-key` is `:aggregation` for measures and `:filters` for segments.

   `:definition` on the result is the portable representations form of the relevant inner
   clause array (a vector of one aggregation clause for measures, a vector of one or more
   filter clauses for segments). `:portable-entity-id` is the 21-char NanoID the agent can
   paste verbatim into a `[measure, {}, <pid>]` / `[segment, {}, <pid>]` clause — this is
   the preferred form when the agent wants to use the measure/segment as-is. The
   `:definition` array remains useful when the agent wants to compose on top of it (e.g.
   add an extra filter that the segment doesn't include). See
   `resources/metabot/prompts/tools/construct_notebook_query.md`."
  [metadata definition-key]
  (let [definition  (:definition metadata)
        model-key   (case definition-key
                      :aggregation :model/Measure
                      :filters     :model/Segment)
        ;; Lib-metadata maps reject snake_case lookups (snake-hating-map). Try kebab first;
        ;; fall back to a direct t2 lookup since the lib metadata view doesn't include
        ;; `:entity-id` for measures/segments (verified via REPL — only cards include it).
        entity-id   (or (:entity-id metadata)
                        (entity-id-for-measure-or-segment model-key (:id metadata)))]
    (-> (select-keys metadata [:id :name :display-name :description])
        (assoc :portable-entity-id entity-id)
        (assoc :definition-description
               (when definition
                 (try
                   (lib/describe-top-level-key definition definition-key)
                   (catch Exception _ nil))))
        (assoc :definition
               (when definition
                 (try
                   (let [mp       (lib-be/application-database-metadata-provider (:database definition))
                         exported (repr.resolve/export-query mp definition shared.content-store/default-store)]
                     (get-in exported ["stages" 0 (name definition-key)]))
                   (catch Exception e
                     (log/warn "Failed to export measure/segment definition to portable form"
                               {:id (:id metadata) :key definition-key :error (ex-message e)})
                     nil)))))))

(defn verified-review?
  "Return true if verification is one of the official signals that count and the most recent ModerationReview for the
  given item id/type is verified."
  [id item-type]
  (and (contains? (collections.curation/official-signals) :verified)
       (= "verified" (:status (metabot.db/latest-review-status-row id item-type)))))

(defn- verified-review-ids
  "The ids of those of the items with `ids` of `item-type` for which [[verified-review?]] is true, read at once."
  [ids item-type]
  (if (contains? (collections.curation/official-signals) :verified)
    (into #{}
          (keep (fn [[id reviews]]
                  (when (= "verified" (:status (apply max-key :id reviews)))
                    id)))
          (group-by :moderated_item_id (metabot.db/latest-review-status-rows (vec ids) item-type)))
    #{}))

(def ^:private max-glossary-items
  "Maximal number of items from glossary to include in Metabot's context."
  100)

(def ^:private glossary-order-column
  "Column to order by when selecting glossary items for Metabot's context injection."
  :updated_at)

(defn- glossary-for-context
  []
  ;; Rather small glossary sizes are anticipated. Additional count is bearable.
  (let [glossary-size (metabot.db/glossary-count)]
    (when (> glossary-size max-glossary-items)
      ;; If we are notified about the following warning we should reconsider current,
      ;; context injection, approach to glossary integration into Metabot.
      (log/warnf "Glossary size is larger than limit for context injection (%d > %d)."
                 glossary-size max-glossary-items)))
  (not-empty (metabot.db/glossary-definitions glossary-order-column max-glossary-items)))

(defn get-current-user
  "Get information about the current user."
  [_args]
  (if-let [{:keys [id email first_name last_name]}
           (or (some-> api/*current-user* deref)
               (metabot.db/user-summary api/*current-user-id*))]
    {:structured-output (merge {:id id
                                :type :user
                                :name (str first_name " " last_name)
                                :email-address email}
                               (when-some [glossary (glossary-for-context)]
                                 {:glossary glossary}))}
    {:output "current user not found"}))

(defn- person-name
  "The name of `user`, a map with `:first_name`, `:last_name` and `:email`, or nil when it has none of them.
  A user without a first or last name goes by their email, as `:common_name` does."
  [{:keys [first_name last_name email]}]
  (or (not-empty (str/trim (str first_name " " last_name))) (not-empty email)))

(defn- dashboard-collection
  "The collection with `collection-id`, nil for the root collection, with its authority level, whether it is in the
  trash, and the path to it the current user can see. A collection trashed directly has its path through the Trash;
  one trashed with its parent keeps its own location, as core's breadcrumbs do, so only `:archived` says it is in the
  trash."
  [collection-id]
  (if-not collection-id
    (let [root-name (:name (collection/root-collection-with-ui-details nil))]
      {:id nil, :name root-name, :path root-name})
    (when-let [collection (metabot.db/collection-with-ancestors collection-id)]
      ;; As the Agent API's `collection-path` does, a personal subtree starts at the personal collection rather than the
      ;; root, and a personal collection shows the name the current user sees it by.
      (let [ancestors (cond->> (:effective_ancestors collection)
                        (collection/is-personal-collection-or-descendant-of-one? collection)
                        (remove #(= "root" (:id %))))
            chain     (collection/personal-collections-with-ui-details
                       (conj (vec ancestors) (dissoc collection :effective_ancestors)))]
        {:id              collection-id
         :name            (:name (last chain))
         :path            (str/join " / " (map :name chain))
         :authority_level (:authority_level collection)
         :archived        (boolean (:archived collection))}))))

(defn visible-dashcards
  "The dashcards of the dashboard with `dashboard-id` that the current user can see: text, headings, links and actions,
  and charts whose question they can read.
  When the session may only reach curated content, charts also need a curated card, or a metric whose definition
  passes [[curation/usable-metric-ids]], as in the dashboard's items."
  [dashboard-id]
  (let [dashcards (metabot.db/dashcards dashboard-id)
        card-ids  (into #{} (keep #(when-not (:action_id %) (:card_id %))) dashcards)
        readable  (if (seq card-ids)
                    (into #{} (map :id) (mi/readable (metabot.db/cards-for-read-check card-ids)))
                    #{})
        visible   (if (shared/curated-only?)
                    (curation/usable-metric-ids readable)
                    readable)]
    (filter #(or (:action_id %) (nil? (:card_id %)) (contains? visible (:card_id %))) dashcards)))

(defn with-filter-connections
  "Each of the dashboard filters `parameters` with the ids of the `dashcards` it filters, as `:connected_dashcards`."
  [parameters dashcards]
  (for [{parameter-id :id :as parameter} parameters]
    (assoc parameter :connected_dashcards (for [{:keys [id parameter_mappings]} dashcards
                                                :when (some #(= parameter-id (:parameter_id %)) parameter_mappings)]
                                            id))))

(defn get-dashboard-details
  "Get information about the dashboard with ID `dashboard-id`: its details, who created and last edited it, its
  collection, and its filters with the dashcards each one filters."
  [{:keys [dashboard-id]}]
  (when-not (int? dashboard-id)
    (throw (ex-info "Invalid dashboard_id format"
                    {:agent-error? true :status-code 400})))
  (if-let [dashboard (metabot.db/dashboard-summary dashboard-id)]
    (do (api/read-check dashboard)
        (let [last-edit (get-in (revisions/fetch-last-edited-info {:dashboard-ids [dashboard-id]})
                                [:dashboard dashboard-id])]
          {:structured-output
           (-> dashboard
               (dissoc :collection_id :creator_id)
               (assoc :type           :dashboard
                      :verified       (verified-review? dashboard-id "dashboard")
                      :created_by     (person-name (metabot.db/user-summary (:creator_id dashboard)))
                      :last_edited_by (person-name last-edit)
                      :last_edited_at (:timestamp last-edit)
                      :collection     (dashboard-collection (:collection_id dashboard)))
               (cond-> (seq (:parameters dashboard))
                 (update :parameters with-filter-connections (visible-dashcards dashboard-id))))}))
    {:output "dashboard not found"}))

(defn- get-field-values
  [id->values id]
  (:values (get id->values id)))

(defn- add-field-values
  [cols]
  (if-let [field-ids (seq (keep :id cols))]
    (let [id->values (params.field-values/get-or-create-field-values-by-field-id!
                      (mi/readable (t2/hydrate (metabot.db/fields (set field-ids)) :table)))]
      (map #(m/assoc-some % :field-values (some->> % :id (get-field-values id->values))) cols))
    cols))

(defn- column-table-id
  "The table `column` belongs to: the canonical owner of its real Field ID (looked up in
   `field-id->table-id`), or its own claimed `:table-id` for a virtual column with no Field ID."
  [field-id->table-id column]
  (let [field-id (u/id column)]
    (if (pos-int? field-id)
      (get field-id->table-id field-id)
      (:table-id column))))

(defn- field-visible?
  [sandbox-restricted-ids visible-table-ids table-id field-id]
  (and (contains? visible-table-ids table-id)
       (if-let [allowed-field-ids (get sandbox-restricted-ids table-id)]
         (contains? allowed-field-ids field-id)
         true)))

(defn- caller-joined?
  [explicit-joins-caller-performed? column]
  (or (= :source/implicitly-joinable (:lib/source column))
      (and explicit-joins-caller-performed?
           (= :source/joins (:lib/source column)))))

(defn- referenced-field-visible?
  [{:keys [field-id->table-id sandbox-restricted-ids]} visible-table-ids field-id]
  (when-let [table-id (get field-id->table-id field-id)]
    (field-visible? sandbox-restricted-ids visible-table-ids table-id field-id)))

(defn- column-visible?
  [{:keys [field-id->table-id sandbox-restricted-ids queryable-table-ids accessible-table-ids
           explicit-joins-caller-performed?] :as ctx}
   {:keys [fk-field-id] :as column}]
  (let [field-id (u/id column)
        table-id (column-table-id field-id->table-id column)]
    (and (or (and (not (pos-int? field-id)) (not (pos-int? table-id)))
             (and (pos-int? table-id)
                  (field-visible? sandbox-restricted-ids
                                  (if (caller-joined? explicit-joins-caller-performed? column)
                                    queryable-table-ids
                                    accessible-table-ids)
                                  table-id
                                  field-id)))
         (or (nil? fk-field-id)
             (referenced-field-visible? ctx accessible-table-ids fk-field-id)))))

(defn- column-permission-context
  "What [[permitted-columns]] needs to know about the fields and tables of `columns`, read once for all of them."
  [columns {:keys [explicit-joins-caller-performed?]}]
  (let [column-field-ids     (into #{} (comp (map u/id) (filter pos-int?)) columns)
        referenced-field-ids (into #{}
                                   (comp (mapcat (juxt :fk-field-id :fk-target-field-id))
                                         (filter some?))
                                   columns)
        field-ids            (into column-field-ids referenced-field-ids)
        field-id->table-id   (when (seq field-ids)
                               (metabot.perms/field-id->table-id field-ids))
        table-ids            (into #{}
                                   (filter pos-int?)
                                   (concat (map (partial column-table-id field-id->table-id) columns)
                                           (vals field-id->table-id)))]
    {:field-ids                         field-ids
     :table-ids                         table-ids
     :field-id->table-id                field-id->table-id
     :sandbox-restricted-ids            (metabot.perms/sandbox-restricted-fields table-ids)
     :queryable-table-ids               (metabot.perms/queryable-table-ids table-ids)
     :accessible-table-ids              (metabot.perms/data-accessible-table-ids table-ids)
     :explicit-joins-caller-performed?  explicit-joins-caller-performed?}))

(defn- permitted-columns
  "`columns` without those hidden by `ctx`, a [[column-permission-context]] of them or more, with inaccessible FK
  targets hidden on the rest."
  [{:keys [field-id->table-id queryable-table-ids] :as ctx} columns]
  (->> columns
       (filter (partial column-visible? ctx))
       (mapv (fn [{:keys [fk-target-field-id] :as column}]
               (cond-> (if-let [table-id (get field-id->table-id (u/id column))]
                         (assoc column :table-id table-id)
                         column)
                 (and fk-target-field-id
                      (not (referenced-field-visible? ctx queryable-table-ids fk-target-field-id)))
                 (dissoc :fk-target-field-id))))))

(defn permission-filter-columns
  "Remove columns hidden by Table or sandbox permissions and hide inaccessible FK targets on retained columns."
  ([columns] (permission-filter-columns columns nil))
  ([columns opts]
   (let [columns (vec columns)]
     (permitted-columns (column-permission-context columns opts) columns))))

(defn- context-covers?
  "Whether `ctx`, a [[column-permission-context]], was read for every field and table of `columns`."
  [{:keys [field-ids table-ids field-id->table-id]} columns]
  (every? (fn [column]
            (and (every? #(or (not (pos-int? %)) (contains? field-ids %))
                         [(u/id column) (:fk-field-id column) (:fk-target-field-id column)])
                 (let [table-id (column-table-id field-id->table-id column)]
                   (or (not (pos-int? table-id)) (contains? table-ids table-id)))))
          columns))

(defn- context-permission-filter-columns
  "[[permission-filter-columns]] of `columns` with `opts`, answered from `ctx`, a [[column-permission-context]] read for
  these columns and others, when it covers them all."
  [ctx columns opts]
  (if (and ctx (context-covers? ctx columns))
    (permitted-columns (merge ctx (select-keys opts [:explicit-joins-caller-performed?])) columns)
    (permission-filter-columns columns opts)))

(defn- strip-lib-uuids
  "Recursively drop volatile `\"lib/uuid\"` keys from a portable clause so the LLM copies a clean,
  re-pasteable join; the repair pass regenerates fresh uuids at resolve time."
  [x]
  (cond
    (map? x)        (into {} (keep (fn [[k v]] (when-not (= k "lib/uuid") [k (strip-lib-uuids v)]))) x)
    (sequential? x) (mapv strip-lib-uuids x)
    :else           x))

(defn- clause-field-ids
  "Set of numeric field ids referenced by any `[:field opts id]` clause anywhere inside `x` (e.g. a
  join's `:conditions`). Used to drop the join-key columns from the surfaced dimension list."
  [x]
  (into #{}
        (comp (filter #(and (vector? %) (= :field (first %)) (int? (nth % 2 nil))))
              (map #(nth % 2)))
        (tree-seq coll? seq x)))

(defn- metric-join-required-columns
  "The accessible dimensions grouped by the exportable explicit joins needed to use them, without join keys and
  columns reachable without the join, with column permissions from `column-context`, a [[column-permission-context]],
  when it covers the columns."
  [metadata-provider defq base-reachable-ids column-context]
  (when defq
    (let [explicit-joins (filter #(nil? (:fk-field-id %)) (lib/joins defq -1))]
      (when (seq explicit-joins)
        (let [;; These columns come from a table the CONSUMER query cannot reach, so they were never
              ;; vetted by the caller's `permission-filter-columns` pass. Reading the metric Card is
              ;; collection-based and says nothing about the join target's Table/sandbox permissions,
              ;; so filter here too or we would leak columns the user cannot read. A wholly
              ;; unreadable target table yields no dims, which drops the join entry (fail closed).
              def-cols          (context-permission-filter-columns column-context
                                                                   (lib/filterable-columns defq)
                                                                   {:explicit-joins-caller-performed? true})
              ;; Both `explicit-joins` and the export are keyed off the aggregation stage: `lib/joins`
              ;; reads stage -1 and we read the exported LAST stage's joins, so their aliases line up
              ;; for multi-stage definitions too (a stage whose join fails to export drops, closed).
              portable-by-alias (into {}
                                      (map (juxt #(get % "alias") strip-lib-uuids))
                                      (-> (repr.resolve/try-export-query metadata-provider defq shared.content-store/default-store)
                                          (get "stages") last (get "joins")))]
          (not-empty
           (into []
                 (keep (fn [{:keys [alias] :as jn}]
                         (let [target-tid (get-in jn [:stages 0 :source-table])
                               portable   (get portable-by-alias alias)
                               key-ids    (clause-field-ids (:conditions jn))
                               dims       (when target-tid
                                            (into []
                                                  (filter #(and (= target-tid (:table-id %))
                                                                (not (base-reachable-ids (:id %)))
                                                                (not (key-ids (:id %)))))
                                                  def-cols))]
                           (when (and portable target-tid (seq dims))
                             {:join_alias   alias
                              :target_table (:name (lib.metadata/table metadata-provider target-tid))
                              :join         portable
                              :dimensions   dims}))))
                 explicit-joins)))))))

(defn- metric-join-required-dimensions
  [metadata-provider defq base-reachable-ids column-context]
  (not-empty
   (mapv (fn [{join-alias :join_alias :as join}]
           (update join :dimensions
                   (partial mapv (fn [column]
                                   (let [rc (metabot.tools.u/->result-column defq column)]
                                     (cond-> rc
                                       (vector? (:portable_fk rc))
                                       (assoc :reference ["field" {"join-alias" join-alias} (:portable_fk rc)])))))))
         (metric-join-required-columns metadata-provider defq base-reachable-ids column-context))))

(defn- metric-columns
  "The columns [[metric-details]] may filter by permission for the metric `card`, so that one
  [[column-permission-context]] answers for many metrics, or none when its queries cannot be built."
  [metadata-provider card]
  (try
    (let [metric-card (lib.metadata/card metadata-provider (:id card))
          base-query  (lib/remove-all-breakouts
                       (metabot.tools.u/metric-dimension-query metadata-provider
                                                               metric-card
                                                               (metabot.tools.u/metric-required-source metadata-provider card)))]
      (concat (lib/filterable-columns base-query)
              (lib/visible-columns base-query)
              (some->> (:dataset-query metric-card) (lib/query metadata-provider) lib/filterable-columns)))
    (catch Exception _
      nil)))

(defn- card-read-verdicts-for-metrics
  "Return read permissions for the source cards required by `metric-cards`, or nil when none are required.

  The result is `{card-id -> boolean}`, including false for missing or unreadable cards. Read the requirements
  through [[metabase.metabot.tools.util/metric-required-source]], since a multi-stage card metric requires its
  base table, not the card named by its first stage."
  [metadata-provider metric-cards]
  (let [source-card-ids (into #{}
                              (keep #(let [r (metabot.tools.u/metric-required-source metadata-provider %)]
                                       (when (= :card (:kind r)) (:card-id r))))
                              metric-cards)]
    (when (seq source-card-ids)
      (let [readable (metabot.tools.u/readable-source-cards source-card-ids)]
        (into {} (map (juxt identity #(contains? readable %))) source-card-ids)))))

(defn- table-query-verdicts-for-metrics
  "Return `{table-id -> {:queryable? boolean, :model model-or-nil}}` for the source tables required by
  `metric-cards`. `:queryable?` is false for missing tables. `:model` is the model of
  [[metabot.tools.u/table-metric-models]] for a table the current user cannot query."
  [metadata-provider metric-cards]
  (let [table-ids (into #{}
                        (keep #(let [r (metabot.tools.u/metric-required-source metadata-provider %)]
                                 (when (= :table (:kind r)) (:table-id r))))
                        metric-cards)
        queryable (into #{}
                        (comp (filter mi/can-query?) (map :id))
                        (t2/hydrate (metabot.db/tables-with-ids (vec table-ids)) :can_query))
        models    (metabot.tools.u/table-metric-models (remove queryable table-ids))]
    (into {}
          (map (fn [table-id]
                 [table-id {:queryable? (contains? queryable table-id)
                            :model      (get models table-id)}]))
          table-ids)))

(defn- table-queryable?
  "Return whether the current user can query the table with `table-id`; false for a missing table."
  [table-id]
  (boolean (some-> (metabot.db/table table-id) (t2/hydrate :can_query) mi/can-query?)))

(defn- table-query-verdict
  "Return the verdict of [[table-query-verdicts-for-metrics]] for the table with `table-id`, from the trusted
  `table-query-verdicts` map when it holds the table and by row otherwise."
  [table-query-verdicts table-id]
  (if (contains? table-query-verdicts table-id)
    (get table-query-verdicts table-id)
    (let [queryable? (table-queryable? table-id)]
      {:queryable? queryable?
       :model      (when-not queryable?
                     (get (metabot.tools.u/table-metric-models [table-id]) table-id))})))

(defn- card-readable?
  "Return whether the current user may read the card with `card-id`.

  `card-read-verdicts` is a trusted `{card-id -> boolean}` map of checks already made by the caller. It includes
  false results for missing cards. Pass it separately from tool options, since those contain untrusted model input.
  Cards absent from the map are checked by row; a deleted card returns false."
  [card-read-verdicts card-id]
  (if (contains? card-read-verdicts card-id)
    (get card-read-verdicts card-id)
    (contains? (metabot.tools.u/readable-source-cards #{card-id}) card-id)))

(defn- metric-source-available?
  "Return whether the current user can query the table, or read the card, that the metric `card` requires.

    (metric-source-available? mp venues-count-metric) ;=> false for a user who cannot query VENUES

  [[metric-details]] lists dimensions only for such a metric. A readable model on the table does not count: the
  dimensions are the table's columns, and the model's own fields are what the user may read."
  [metadata-provider card]
  (let [{:keys [kind table-id card-id]} (metabot.tools.u/metric-required-source metadata-provider card)]
    (case kind
      :table (boolean (and table-id (table-queryable? table-id)))
      :card  (card-readable? nil card-id)
      false)))

(defn metric-dimension-columns
  "Return the accessible columns listed as a metric's dimensions, including dimensions requiring explicit joins.

  Return none when [[metric-source-available?]] does not hold, as [[metric-details]] lists none then."
  [query metric-id]
  (let [mp (lib.metadata/->metadata-provider query)]
    (when (metric-source-available? mp (lib.metadata/card mp metric-id))
      (let [base-columns (permission-filter-columns (lib/filterable-columns query))]
        (concat base-columns
                (lazy-seq
                 (let [definition (some->> (lib.metadata/card mp metric-id) :dataset-query (lib/query mp))]
                   (mapcat :dimensions
                           (metric-join-required-columns mp definition (set (keep :id base-columns)) nil)))))))))

(defn metric-details
  "Get metric details as returned by tools, with column permissions from `column-context`, a
  [[column-permission-context]] read for these columns and others (see [[metric-columns]]), when given."
  ([id] (metric-details id nil))
  ([id options]
   (when-let [card (metabot.tools.u/get-card id :metric)]
     (metric-details card (lib-be/application-database-metadata-provider (:database_id card)) options)))
  ([card metadata-provider options]
   (metric-details card metadata-provider options nil nil))
  ([card metadata-provider options card-read-verdicts table-query-verdicts]
   (metric-details card metadata-provider options card-read-verdicts table-query-verdicts nil nil))
  ;; `card-read-verdicts`: see [[card-readable?]]; `table-query-verdicts`: see [[table-query-verdict]].
  ([card metadata-provider {:keys [field-values-fn with-default-temporal-breakout? with-queryable-dimensions?
                                   with-segments?]
                            :or   {field-values-fn                 add-field-values
                                   with-default-temporal-breakout? true
                                   with-queryable-dimensions?      true
                                   with-segments?                  false}}
    card-read-verdicts table-query-verdicts verified-ids column-context]
   (metabot.tools.u/check-card-type card :metric)
   (let [id (:id card)
         ;; Database metadata so the LLM can build portable FKs — metrics are always
         ;; referenced from a query targeting a specific database, and the LLM needs the
         ;; human-readable database name for `source-table:` / field FKs in the same stage.
         database (lib.metadata/database metadata-provider)
         database-id (:id database)
         database-name (:name database)
         ;; A metric's required source can differ from the first stage of its definition or its base table.
         ;; See [[metabase.metabot.tools.util/metric-required-source]].
         required (metabot.tools.u/metric-required-source metadata-provider card)
         source-table-id (when (= :table (:kind required)) (:table-id required))
         source-card-id (when (= :card (:kind required)) (:card-id required))
         table-verdict (when source-table-id
                         (table-query-verdict table-query-verdicts source-table-id))
         source-table (when (:queryable? table-verdict)
                        (lib.metadata/table metadata-provider source-table-id))
         ;; A single-stage metric also runs on a readable model on its table, unless its own query reads a table that
         ;; the user cannot query. The dimensions stay unshown: they are the table's columns, and the model's own
         ;; fields are what the user may read.
         source-model (when-let [model (when-not (:bare-table-only? required)
                                         (:model table-verdict))]
                        (when (metabot.tools.u/metric-runnable-on-model? metadata-provider id (:id model))
                          model))
         source-card (when (and source-card-id
                                ;; Reading the metric is collection-based and does not imply permission to read
                                ;; its source card.
                                (card-readable? card-read-verdicts source-card-id))
                       (lib.metadata/card metadata-provider source-card-id))
         ;; Without a usable source, dimensions would suggest that the metric can still be queried.
         ;; [[metric-source-available?]] states the same rule for the lookup of one dimension.
         source-unavailable? (and (nil? source-table) (nil? source-card))
         ;; A card metric can have a usable source even when it has no base table.
         ;; Its dimensions come from the metric query, with column permissions checked below.
         query-needed? (and (not source-unavailable?)
                            (or with-default-temporal-breakout? with-queryable-dimensions? with-segments?))
         metric-card (when query-needed?
                       (lib.metadata/card metadata-provider id))
         metric-query (when query-needed?
                        (metabot.tools.u/metric-dimension-query metadata-provider metric-card required))
         breakouts (when query-needed?
                     (lib/breakouts metric-query))
         base-query (when query-needed?
                      (lib/remove-all-breakouts metric-query))
         ;; Consumer-framed filterable columns (base table + FK-reachable), before the permission filter.
         all-filterable-cols  (when (and query-needed? with-queryable-dimensions?)
                                (lib/filterable-columns base-query))
         ;; The same columns, permission-filtered.
         ;; Computed once and shared by `:queryable-dimensions` and the join-required-dims
         ;; reachability filter below — which needs the FILTERED set, so that a column the user
         ;; cannot read is never treated as "already reachable" nor re-surfaced under a join.
         base-filterable-cols (when all-filterable-cols
                                (context-permission-filter-columns column-context all-filterable-cols nil))
         ;; Definition query (WITH the metric's own joins) — surfaces FK-less join dimensions that
         ;; the consumer-framed `base-query` drops. Built from the card's `:dataset-query`, not from
         ;; `metric-query`, which frames the metric as a source and hides its definition joins.
         join-required-dims (when (and query-needed? with-queryable-dimensions?)
                              (metric-join-required-dimensions
                               metadata-provider
                               (some->> (:dataset-query metric-card) (lib/query metadata-provider))
                               (set (keep :id base-filterable-cols))
                               column-context))
         visible-cols (when query-needed?
                        (context-permission-filter-columns column-context (lib/visible-columns base-query) nil))
         default-temporal-breakout (when (and query-needed? with-default-temporal-breakout?)
                                     (->> breakouts
                                          (map #(lib/find-matching-column % visible-cols))
                                          (m/find-first lib.types.isa/temporal?)))
         queryable-columns (when (and query-needed? with-queryable-dimensions?)
                             (field-values-fn base-filterable-cols))]
     (cond-> {:id id
              :type :metric
              :name (:name card)
              :description (:description card)
              ;; Database identity — same shape as in `table-details` / `card-details`.
              :database_id database-id
              :database_name database-name
              ;; Portable entity id — the string the LLM must copy verbatim into a
              ;; `[metric, {}, <entity_id>]` aggregation clause to reference this metric.
              :portable_entity_id (metabot.tools.u/metric-card-shape-get card :entity-id :entity_id)
              :verified (if verified-ids
                          (contains? verified-ids id)
                          (verified-review? id "card"))}
       true
       (merge (metabot.tools.u/metric-source-fields
               {:source-card   (if source-card
                                 {:id        (:id source-card)
                                  :name      (:name source-card)
                                  :entity_id (:entity-id source-card)}
                                 source-model)
                :source-table  source-table
                :database-name database-name}))

       ;; Keep the breakout name here because callers can request it without requesting dimensions.
       (and query-needed? with-default-temporal-breakout?)
       (merge (when-let [col (some->> default-temporal-breakout
                                      (metabot.tools.u/->result-column metric-query))]
                {:default_time_dimension_field_id   (:field_id col)
                 :default_time_dimension_field_name (:name col)}))

       (and query-needed? with-queryable-dimensions?)
       (assoc :queryable-dimensions
              (metabot.tools.u/metric-dimensions metric-query queryable-columns all-filterable-cols))

       (seq join-required-dims)
       (assoc :join-required-dimensions join-required-dims)

       (and query-needed? with-segments?)
       (assoc :segments (if-let [segments (lib/available-segments metric-query)]
                          (mapv #(convert-measure-or-segment % :filters) segments)
                          []))))))

(defn- convert-metric
  "Return metric metadata for the LLM, using trusted read permissions from `card-read-verdicts`.

  See [[card-readable?]] for the requirements on that argument."
  [db-metric metadata-provider options card-read-verdicts table-query-verdicts]
  (-> db-metric
      (metric-details metadata-provider (assoc options :with-queryable-dimensions? false)
                      card-read-verdicts table-query-verdicts)
      (select-keys [:id :type :name :description
                    :default_time_dimension_field_id :default_time_dimension_field_name
                    :database_id :database_name :portable_entity_id
                    :base_table_id :base_table_name :base_table_portable_fk
                    :source_card_id :source_card_name :source_card_portable_entity_id
                    :source_unavailable])))

(declare ^:private related-tables)

(def ^:private max-related-tables-with-fields
  "Maximum number of related-tables to expand with their full column set.

  Each expanded table fetches and formats all of its columns. On a highly-connected schema with wide tables, this can
  exhaust the heap (metabase#76493). We fetch only this many related tables with column metadata; the rest (up
  to [[max-related-tables]]) are surfaced without columns."
  10)

(def ^:private max-related-tables
  "Maximum number of related-tables to surface at all.

  The first [[max-related-tables-with-fields]] of these carry their columns; the remainder are surfaced by identity
  only (id/name/description/FK/FQN, no column fetch) so the LLM still knows they exist and can look them up
  individually. Any related-tables beyond this are dropped with a note presented to the LLM in rendering."
  50)

(defn- table-visible-columns
  "The visible columns of `table-query`, without the implicitly joinable ones."
  [table-query]
  (lib/visible-columns table-query -1 {:include-implicitly-joinable? false}))

(defn- table-details
  ([id] (table-details id nil))
  ([id options] (table-details id options nil))
  ([id {:keys [metadata-provider field-values-fn with-fields? with-related-tables? with-metrics?
               with-measures? with-segments?]
        :or   {field-values-fn      add-field-values
               with-fields?         true
               with-related-tables? true
               with-metrics?        true
               with-measures?       false
               with-segments?       false}
        :as   options}
    column-context]
   (when-not (int? id)
     (throw (ex-info "Invalid table id format"
                     {:agent-error? true :status-code 400})))
   (when-let [base (if metadata-provider
                     (lib.metadata/table metadata-provider id)
                     (metabot.tools.u/get-table id :db_id :description :name :schema))]
     (let [query-needed? (or with-fields? with-related-tables? with-metrics? with-measures? with-segments?)
           db-id (if metadata-provider (:db-id base) (:db_id base))
           ;; Database metadata including :name so LLM can build portable FK paths
           ;; [db-name, schema, table] / [db-name, schema, table, field] that the
           ;; representations-format construct_notebook_query expects.
           db (if metadata-provider
                (lib.metadata/database metadata-provider)
                (metabot.tools.u/get-database db-id :engine :name))
           db-engine (some-> db :engine name)
           db-name (:name db)
           mp (when query-needed?
                (or metadata-provider
                    (lib-be/application-database-metadata-provider db-id)))
           table-query (when query-needed?
                         (lib/query mp (lib.metadata/table mp id)))
           cols (when with-fields?
                  (let [columns (table-visible-columns table-query)]
                    (field-values-fn (if column-context
                                       (permitted-columns column-context columns)
                                       (permission-filter-columns columns)))))
           related (when with-related-tables?
                     (related-tables table-query with-fields? field-values-fn))]
       (-> {:id id
            :type :table
            :fields (mapv #(metabot.tools.u/->result-column table-query %) cols)
            :name (:name base)
            ;; :display_name should be (lib/display-name table-query), but we want to avoid creating the query if possible
            :display_name (some->> (:name base)
                                   (u.humanization/name->human-readable-name :simple))
            :database_id db-id
            :database_name db-name
            :database_engine db-engine
            :database_schema (:schema base)
            ;; Portable table FK path matching the representations-format expectation:
            ;; [db-name, schema-or-null, table-name]. LLM uses this as `source-table`.
            :portable_fk (when db-name [db-name (:schema base) (:name base)])}
           (m/assoc-some :description (:description base)
                         ;; Table queries can list card metrics through their base table; batch the source-card read checks.
                         :metrics (when with-metrics?
                                    (let [metrics        (lib/available-metrics table-query)
                                          verdicts       (card-read-verdicts-for-metrics mp metrics)
                                          table-verdicts (table-query-verdicts-for-metrics mp metrics)]
                                      (when-let [ids (seq (keep (fn [[id readable?]] (when readable? id)) verdicts))]
                                        (lib.metadata/bulk-metadata mp :metadata/card ids))
                                      (not-empty (mapv #(convert-metric % mp options verdicts table-verdicts) metrics))))
                         :measures (when with-measures?
                                     (not-empty (mapv #(convert-measure-or-segment % :aggregation)
                                                      (lib/available-measures table-query))))
                         :segments (when with-segments?
                                     (not-empty (mapv #(convert-measure-or-segment % :filters)
                                                      (lib/available-segments table-query)))))
           (merge related))))))

(defn- fk-related-table-groups
  "Sorted `[target-table-id fk-field-id fk-field-name]` tuples for every direct FK from `query`'s source table.

  The FK paths that become [[related-tables]]. Each tuple means \"`fk-field-id` (named `fk-field-name`) points at
  `target-table-id`\", so a table reachable through several FKs appears once per FK.

  This deliberately does NOT `:include-implicitly-joinable?` when calling `lib/visible-columns` to find related
  tables: that fetches and caches the full column set of every FK-target table, even though we only
  expand [[max-related-tables]] of them (metabase#76493). Instead we read the source table's own FK columns and do a
  single bulk lookup of just the target fields (not their sibling columns) to map each FK to its table."
  [query]
  (let [all-cols           (lib/visible-columns query -1 {:include-implicitly-joinable? false})
        existing-table-ids (into #{} (keep :table-id) all-cols)
        fk-cols            (filter (every-pred :fk-target-field-id (comp number? :id))
                                   (permission-filter-columns all-cols))
        id->target-field   (m/index-by :id (lib.metadata/bulk-metadata
                                            query :metadata/column (into #{} (map :fk-target-field-id) fk-cols)))]
    (->> fk-cols
         (keep (fn [{fk-field-id :id, fk-field-name :name, :keys [fk-target-field-id]}]
                 ;; the target field might not exist; skip self/already-joined tables
                 (when-let [target (id->target-field fk-target-field-id)]
                   (when-not (contains? existing-table-ids (:table-id target))
                     [(:table-id target) fk-field-id fk-field-name]))))
         distinct
         ;; sort for a deterministic selection when we cap, so the same tables are kept
         sort)))

(defn- related-tables
  "Constructs a list of tables, optionally including their fields, that are related to the given query via foreign key.
  Creates separate entries for each FK path when the same table is reachable through multiple foreign keys. We surface
  up to [[max-related-tables]] FK paths; only the first [[max-related-tables-with-fields]] carry their column set to
  keep memory usage bounded (metabase#76493), even when `with-fields?` is true. Returns nil when the query has no
  FK-related tables, otherwise a map:

    :related_tables                vector of related-table maps, one per FK path. When `with-fields?` is true they
                                   carry their column set and the list is capped at [[max-related-tables-with-fields]];
                                   when `with-fields?` is false they carry no columns and the list holds the whole
                                   surfaced set (capped at [[max-related-tables]]).
    :related_tables_without_fields (optional) the remaining surfaced FK paths, built the same way but without
                                   columns. Present only when `with-fields?` is true and there are more FK paths
                                   than [[max-related-tables-with-fields]], capped so the two lists together hold at
                                   most [[max-related-tables]]. Omitted entirely when `with-fields?` is false, since
                                   without columns there is no distinction between the two lists.
    :related_tables_total          (optional) total number of related-tables before capping. Present only when
                                   that total exceeds [[max-related-tables]] (i.e. some were dropped entirely), so
                                   the LLM knows the surfaced set is truncated."
  [query with-fields? field-values-fn]
  (let [fk-groups (fk-related-table-groups query)
        total     (count fk-groups)]
    (when (pos? total)
      (when (and with-fields? (> total max-related-tables-with-fields))
        (log/infof "Capping related-tables column expansion to %d of %d." max-related-tables-with-fields total))
      (when (> total max-related-tables)
        (log/infof "Capping related-tables to %d of %d." max-related-tables total))
      (let [capped (take max-related-tables fk-groups)
            ;; Only split into a with-fields/without-fields pair when the caller actually asked for columns.
            [with-groups without-groups] (if with-fields?
                                           (split-at max-related-tables-with-fields capped)
                                           [capped nil])
            build (fn [include-fields? [table-id fk-field-id fk-field-name]]
                    (-> (table-details table-id
                                       {:metadata-provider    query
                                        :field-values-fn      field-values-fn
                                        :with-fields?         include-fields?
                                        :with-related-tables? false
                                        :with-metrics?        false})
                        (assoc :related_by {:id fk-field-id :name fk-field-name})))
            maybe-with-fields (mapv #(build (boolean with-fields?) %) with-groups)
            without-fields    (mapv #(build false %) without-groups)]
        (cond-> {:related_tables maybe-with-fields}
          (seq without-fields)         (assoc :related_tables_without_fields without-fields)
          (> total max-related-tables) (assoc :related_tables_total total))))))

(defn- card-details
  "Get details for a card."
  ([id] (card-details id nil))
  ([id options]
   (when-not (int? id)
     (throw (ex-info "Invalid card id format"
                     {:agent-error? true :status-code 400})))
   (when-let [card (metabot.tools.u/get-card id (:expected-type options))]
     (card-details card (lib-be/application-database-metadata-provider (:database_id card)) options)))
  ([base metadata-provider {:keys [field-values-fn with-fields? with-related-tables? with-metrics?
                                   with-measures? with-segments?]
                            :or   {field-values-fn      add-field-values
                                   with-fields?         true
                                   with-related-tables? true
                                   with-metrics?        true
                                   with-measures?       false
                                   with-segments?       false}
                            :as   options}]
   (let [id (:id base)
         database-id (:database_id base)
         database (lib.metadata/database metadata-provider)
         database-engine (some-> database :engine name)
         database-name (:name database)
         card-metadata (lib.metadata/card metadata-provider id)
         dataset-query (get card-metadata :dataset-query)
         query-needed? (or with-fields? with-related-tables? with-metrics? with-measures? with-segments?)
         card-type (:type base)
         card-query (when query-needed?
                      (lib/query metadata-provider (metabot.tools.u/card-query-metadata base card-metadata)))
         returned-fields (when with-fields?
                           (->> (lib/returned-columns card-query)
                                permission-filter-columns
                                field-values-fn))
         related (when with-related-tables?
                   (related-tables card-query with-fields? field-values-fn))]
     (-> {:id id
          :type card-type
          :fields (metabot.tools.u/->result-columns card-query returned-fields)
          :name (:name base)
          :display_name (some->> (:name base)
                                 (u.humanization/name->human-readable-name :simple))
          :database_id database-id
          :database_name database-name
          :database_engine database-engine
          ;; Portable entity id matching the representations-format expectation: LLM uses this
          ;; string as the value of `source-card:` in a representations query stage.
          :portable_entity_id (:entity_id base)
          :verified (verified-review? id "card")}
         (m/assoc-some
          :description (:description base)
          ;; Portable representations JSON for the card's **own** saved query body.
          ;;
          ;; We deliberately export `dataset-query` (the real, normalised MBQL/legacy body
          ;; of the card) rather than `card-query`. `lib/query metadata-provider
          ;; card-metadata` wraps the card as `{source-card: <eid>}` for downstream
          ;; querying, which is the right thing for column resolution / metrics, but the
          ;; wrong thing for showing the LLM what the card *actually does*: it would just
          ;; round-trip back to a one-stage `source-card:` reference.
          ;;
          ;; Surfaces the **same** form the LLM writes into `construct_notebook_query`
          ;; (and gets back in that tool's result), so existing-card payloads and
          ;; freshly-built-query payloads share one shape. Works for both structured
          ;; (`mbql.stage/mbql`) and native (`mbql.stage/native`) cards - the latter
          ;; preserves portable `card-id` / `snippet-id` references inside
          ;; `template-tags`.
          ;;
          ;; Returns `nil` (so `m/assoc-some` drops the key) for cards whose
          ;; `dataset_query` can't be exported, e.g. unusual / partially-broken legacy
          ;; queries; the rest of the payload is still useful.
          ;; Keep `lib/query` inside the guard. A stored `dataset_query` with no stages fails the query output
          ;; schema; one such Card must not break an entire response containing multiple Cards.
          :query_json (when-let [query (when dataset-query
                                         (try
                                           (lib/query metadata-provider (lib-be/normalize-query dataset-query))
                                           (catch Exception e
                                             ;; A Card whose query fails to build for another reason is
                                             ;; otherwise indistinguishable from one that has no query.
                                             (log/warnf "Could not build the stored query for Card %s; omitting it from the LLM payload: %s"
                                                        id (ex-message e))
                                             nil)))]
                        (repr.resolve/try-export-query
                         metadata-provider
                         query
                         shared.content-store/default-store))
          ;; These metrics require the source card already returned by `card-details`, so its read check is sufficient.
          :metrics (when with-metrics?
                     (not-empty (let [metrics        (lib/available-metrics card-query)
                                      table-verdicts (table-query-verdicts-for-metrics metadata-provider metrics)]
                                  (mapv #(convert-metric % metadata-provider options {id true} table-verdicts) metrics))))
          :measures (when with-measures?
                      (not-empty (mapv #(convert-measure-or-segment % :aggregation)
                                       (lib/available-measures card-query))))
          :segments (when with-segments?
                      (not-empty (mapv #(convert-measure-or-segment % :filters)
                                       (lib/available-segments card-query)))))
         (merge related)))))

(defn cards-details
  "Get the details of metrics, models, or questions as specified by `card-type` and `cards`
  from the database with ID `database-id` respecting `options`."
  [card-type database-id cards options]
  (metabot.perms/with-cache
    (let [mp (lib-be/application-database-metadata-provider database-id)
          ;; Only metrics need these source-card permissions. A question or model's own source is not used downstream.
          card-read-verdicts (when (= card-type :metric)
                               (card-read-verdicts-for-metrics mp cards))
          table-query-verdicts (when (= card-type :metric)
                                 (table-query-verdicts-for-metrics mp cards))
          readable-source-card-ids (into #{} (keep (fn [[id readable?]] (when readable? id))) card-read-verdicts)
          verified-ids (when (= card-type :metric)
                         (verified-review-ids (map :id cards) "card"))
          _ (lib.metadata/bulk-metadata mp :metadata/card (into (set (map :id cards)) readable-source-card-ids))
          column-context (when (= card-type :metric)
                           (column-permission-context (into [] (mapcat #(metric-columns mp %)) cards) nil))
          detail-fn (case card-type
                      :metric #(metric-details %1 %2 %3 card-read-verdicts table-query-verdicts verified-ids column-context)
                      :model card-details
                      :question card-details)]
      ;; Realized eagerly (not `map`) so every detail-fn call -- and the metabot.perms lookups it
      ;; triggers -- runs inside this with-cache binding. A lazy seq would only be walked by the
      ;; caller, after the binding above has already unwound, defeating the cache.
      (mapv #(-> (detail-fn % mp (u/assoc-default options :field-values-fn identity))
                 (assoc :type card-type))
            cards))))

(defn answer-sources
  "Get the details of metrics and models in the scope of a Metabot row.
  Accepts a map with `:metabot` and optional options for field values."
  [{:keys [metabot] :as options}]
  (if-let [metabot-id (:id metabot)]
    (lib-be/with-metadata-provider-cache
      (let [metrics-and-models (metabot.tools.u/get-metrics-and-models metabot-id)
            {metrics :metric, models :model}
            (->> (for [[[card-type database-id] cards] (group-by (juxt :type :database_id) metrics-and-models)
                       detail (cards-details card-type database-id cards options)]
                   detail)
                 (group-by :type))
            ;; A model whose table the user has no view-data permission on has already had its
            ;; :fields permission-filtered down to nothing -- list it as unavailable rather than
            ;; as a data source with no columns to query.
            models (remove (comp empty? :fields) models)]
        {:structured-output {:result-type :answer-sources
                             :metrics (vec metrics)
                             :models  (vec models)}}))
    (throw (ex-info (i18n/tru "Unknown Metabot.")
                    {:status-code 400}))))

(defn- arguments->options
  "The detail-fn options for a tool call's `arguments` map."
  [arguments]
  (cond-> arguments
    (= (:with-field-values? arguments) false) (assoc :field-values-fn identity)))

(defn- entity-details-response
  "The tool response for the entity details `thunk` returns, or for the error it throws."
  [thunk]
  (try
    {:structured-output (assoc (thunk) :result-type :entity)}
    (catch Exception e
      (if (= (:status-code (ex-data e)) 404)
        {:output (ex-message e) :status-code 404}
        (metabot.tools.u/handle-agent-error e)))))

(defn get-table-details
  "Get information about the table, question or model with .
  `table-id` is string either encoding an integer that is the ID of a table
  or a string containing the prefix card__ and the ID of a model (card) as suffix.
  Alternatively, `table-id` can be an integer ID of a table.
  `model-id` is an integer ID of a model (card). Exactly one of `table-id` or `model-id`
  should be supplied.

  Does NOT check whether `entity-id`'s backing database is a routing destination -- callers taking a
  bare id from outside the trusted resource-navigation path (`metabase.metabot.tools.resources`) must
  call `check-table-resource-database` / `check-card-resource-database` there first, or a destination
  database becomes reachable as if it were an ordinary resource."
  [{:keys [entity-type entity-id] :as arguments}]
  (entity-details-response
   (fn []
     (lib-be/with-metadata-provider-cache
       (metabot.perms/with-cache
         (let [options (arguments->options arguments)
               details (cond
                         (#{:model :question} entity-type)
                         (card-details entity-id (assoc options :expected-type entity-type))

                         (and (= :table entity-type)
                              (int? entity-id))
                         (table-details entity-id options)

                         (and (= :table entity-type)
                              (string? entity-id))
                         (if-let [[_ card-id] (re-matches #"card__(\d+)" entity-id)]
                           (card-details (parse-long card-id) options)
                           (if (re-matches #"\d+" entity-id)
                             (table-details (parse-long entity-id) options)
                             (throw (ex-info "Invalid table_id format"
                                             {:agent-error? true :status-code 400}))))

                         :else
                         (throw (ex-info "Invalid arguments: must provide valid entity-type and entity-id"
                                         {:agent-error? true :status-code 400})))]
           details))))))

(defn get-tables-details
  "[[get-table-details]] of each of the Tables with `table-ids`, in order, all of the Database `metadata-provider`
  reads: the tables and the Database read-checked with one hydration each, their fields, segments and measures loaded
  at once and their column permissions read once."
  [metadata-provider table-ids arguments]
  (let [table-ids      (vec table-ids)
        id->table      (u/index-by :id (t2/hydrate (filterv :active (metabot.db/tables-with-ids table-ids)) :can_read))
        database       (t2/hydrate (metabot.db/database-with-columns [:model/Database :id :engine :name]
                                                                     (:id (lib.metadata/database metadata-provider)))
                                   :can_read)
        readable-ids   (into [] (filter #(some-> (id->table %) mi/can-read?)) table-ids)]
    (lib.metadata/bulk-metadata metadata-provider :metadata/table readable-ids)
    (when (seq readable-ids)
      (doseq [metadata-type [:metadata/column :metadata/segment :metadata/measure]]
        (lib.metadata/metadatas metadata-provider {:lib/type metadata-type :table-ids (set readable-ids)})))
    (let [options        (assoc (arguments->options arguments) :metadata-provider metadata-provider)
          columns        (into []
                               (mapcat #(some->> (lib.metadata/table metadata-provider %)
                                                 (lib/query metadata-provider)
                                                 table-visible-columns))
                               readable-ids)
          column-context (column-permission-context columns nil)]
      (mapv (fn [table-id]
              (entity-details-response
               (fn []
                 (api/read-check (id->table table-id))
                 (api/read-check database)
                 (table-details table-id options column-context))))
            table-ids))))

(defn get-metrics-details
  "[[get-metric-details]] of each of the metric `cards`, in order, all of the Database with `database-id`: the cards
  read-checked with one hydration and detailed together by [[cards-details]]."
  [database-id cards arguments]
  (let [cards    (t2/hydrate (vec cards) :can_read)
        metrics  (filterv #(and (mi/can-read? %) (= :metric (:type %))) cards)
        details  (when (seq metrics)
                   (try
                     (u/index-by :id (cards-details :metric
                                                    database-id
                                                    metrics
                                                    (u/assoc-default (arguments->options arguments)
                                                                     :field-values-fn add-field-values)))
                     (catch Exception e
                       e)))]
    (mapv (fn [card]
            (entity-details-response
             (fn []
               (metabot.tools.u/check-card-type (api/read-check card) :metric)
               (if (instance? Exception details)
                 (throw details)
                 (get details (:id card))))))
          cards)))

(defn get-metric-details
  "Get information about the metric with ID `metric-id`.

  Does NOT check whether the metric's backing database is a routing destination -- see the same note
  on [[get-table-details]]; callers must call `check-card-resource-database` first."
  [{:keys [metric-id] :as arguments}]
  (try
    (lib-be/with-metadata-provider-cache
      (metabot.perms/with-cache
        (let [options (arguments->options arguments)
              details (if (int? metric-id)
                        (metric-details metric-id options)
                        (throw (ex-info "Invalid metric_id format"
                                        {:agent-error? true :status-code 400})))]
          {:structured-output (assoc details :result-type :entity)})))
    (catch Exception e
      (if (= (:status-code (ex-data e)) 404)
        {:output (ex-message e) :status-code 404}
        (metabot.tools.u/handle-agent-error e)))))

(def ^:private measure-or-segment-dispatch
  "Per-`kind` config for `measure-or-segment-details`: the lib-metadata fetcher and the
  `convert-measure-or-segment` definition key."
  {:measure {:lookup-fn lib.metadata/measure, :definition-key :aggregation}
   :segment {:lookup-fn lib.metadata/segment, :definition-key :filters}})

(mu/defn- measure-or-segment-details
  "Build drill-in detail for a single measure or segment by numeric `id`.
  Layers parent-table context onto the `convert-measure-or-segment` payload — `database_id` /
  `database_name`, the base table id/name/schema, and the portable `[db-name schema table]` FK — so the
  shape matches the nested measures/segments `table-details` already emits."
  [kind :- [:enum :measure :segment]
   id   :- :int]
  (let [{:keys [lookup-fn definition-key]} (measure-or-segment-dispatch kind)
        table-id (case kind
                   :measure (metabot.db/measure-table-id id)
                   :segment (metabot.db/segment-table-id id))]
    (when-not table-id
      (throw (ex-info (format "%s %s not found" (name kind) id)
                      {:agent-error? true :status-code 404})))
    ;; Measure/segment perms delegate to the parent Table, so read-checking it gates access.
    (let [table     (api/read-check :model/Table table-id)
          db-id     (:db_id table)
          mp        (lib-be/application-database-metadata-provider db-id)
          database  (lib.metadata/database mp)
          metadata  (lookup-fn mp id)
          db-name   (:name database)
          schema    (:schema table)
          tbl-name  (:name table)]
      (-> (convert-measure-or-segment metadata definition-key)
          (assoc :type kind
                 :database_id db-id
                 :database_name db-name
                 :base_table_id (:id table)
                 :base_table_name tbl-name
                 :base_table_schema schema
                 ;; The portable FK the agent puts in `source-table:` to query against the base table —
                 ;; same `[db-name schema table]` shape metrics carry as `:base_table_portable_fk`.
                 :base_table_portable_fk (when db-name [db-name schema tbl-name]))))))

(defn get-measure-details
  "Get information about the measure with ID `measure-id`."
  [{:keys [measure-id]}]
  (try
    (lib-be/with-metadata-provider-cache
      (when-not (int? measure-id)
        (throw (ex-info "Invalid measure_id format" {:agent-error? true :status-code 400})))
      {:structured-output (assoc (measure-or-segment-details :measure measure-id) :result-type :entity)})
    (catch Exception e
      (let [{:keys [status-code agent-error?]} (ex-data e)]
        ;; Agent-facing errors (bad input, not-found) are expected; only log genuine failures.
        (when-not agent-error?
          (log/errorf "Failed to fetch measure details: %s" (ex-message e)))
        (if (= status-code 404)
          {:output (ex-message e) :status-code 404}
          (metabot.tools.u/handle-agent-error e))))))

(defn get-segment-details
  "Get information about the segment with ID `segment-id`."
  [{:keys [segment-id]}]
  (try
    (lib-be/with-metadata-provider-cache
      (when-not (int? segment-id)
        (throw (ex-info "Invalid segment_id format" {:agent-error? true :status-code 400})))
      {:structured-output (assoc (measure-or-segment-details :segment segment-id) :result-type :entity)})
    (catch Exception e
      (let [{:keys [status-code agent-error?]} (ex-data e)]
        ;; Agent-facing errors (bad input, not-found) are expected; only log genuine failures.
        (when-not agent-error?
          (log/errorf "Failed to fetch segment details: %s" (ex-message e)))
        (if (= status-code 404)
          {:output (ex-message e) :status-code 404}
          (metabot.tools.u/handle-agent-error e))))))

(defn get-report-details
  "Get information about the report (card) with ID `report-id`.

  Does NOT check whether the report's backing database is a routing destination -- see the same note
  on [[get-table-details]]; callers must call `check-card-resource-database` first."
  [{:keys [report-id] :as arguments}]
  (try
    (lib-be/with-metadata-provider-cache
      (metabot.perms/with-cache
        (let [options (arguments->options arguments)
              details (if (int? report-id)
                        (let [card    (t2/hydrate (metabot.tools.u/get-card report-id) :average_query_time)
                              mp      (lib-be/application-database-metadata-provider (:database_id card))
                              ;; The select-keys below drops :related_tables and :metrics, so don't compute them. On
                              ;; wide-FK source tables the related-tables cost can be substantial (metabase#76493).
                              details (card-details card mp (assoc options
                                                                   :with-related-tables? false
                                                                   :with-metrics? false))]
                          (-> details
                              ;; `:query_json` is intentionally part of the slim payload here:
                              ;; it's what `question->xml` renders inside `<metabase_question>`
                              ;; so the LLM sees the saved card's body in the same portable
                              ;; representations JSON form `construct_notebook_query` consumes.
                              (select-keys [:id :type :description :name :verified :query_json])
                              (assoc :result-columns (:fields details))
                              (m/assoc-some :average_query_time (:average_query_time card)
                                            :display (:display card))))
                        (throw (ex-info "Invalid report_id format"
                                        {:agent-error? true :status-code 400})))]
          {:structured-output (assoc details :result-type :entity)})))
    (catch Exception e
      (if (= (:status-code (ex-data e)) 404)
        {:output (ex-message e) :status-code 404}
        (metabot.tools.u/handle-agent-error e)))))

(defn get-document-details
  "Get information about the document with ID `document-id`."
  [{:keys [document-id]}]
  (if (int? document-id)
    (try
      (if-let [doc (documents/get-document document-id)]
        {:structured-output {:result-type :entity
                             :id (:id doc)
                             :name (:name doc)
                             :document (:document doc)}}
        {:output "document not found"})
      (catch Exception e
        {:output (str "error fetching document: " (.getMessage e))}))
    {:output "invalid document_id"}))

(defn- execute-query
  [query-id query-input]
  (let [normalized-query (lib-be/normalize-query query-input)
        database-id (:database normalized-query)
        _ (api/read-check :model/Database database-id)
        mp (lib-be/application-database-metadata-provider database-id)
        query (lib/query mp normalized-query)
        returned-cols (lib/returned-columns query)]
    {:type :query
     :query-id query-id
     :query normalized-query
     :result-columns (metabot.tools.u/->result-columns query returned-cols)}))

(defn get-query-details
  "Get the details of a query (supports both MBQL v4 and v5)."
  [{:keys [query]}]
  (lib-be/with-metadata-provider-cache
    {:structured-output (assoc (execute-query (u/generate-nano-id) query)
                               :result-type :query)}))
