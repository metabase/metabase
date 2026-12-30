(ns metabase.search.impl
  (:require
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.config :as search.config :refer [SearchContext]]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.filter :as search.filter]
   ;; the in-place engine's model filter, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.filter :as search.in-place.filter]
   ;; `top-results` ranks every engine's results; it moves out of here when in-place is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.scoring :as scoring]
   [metabase.search.instrumentation :as search.instrumentation]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.worktree :as search.worktree]
   [metabase.transforms.feature-gating :as transforms.gating]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]
   [toucan2.instance :as t2.instance]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(defmacro ^:private with-search-user
  "Runs `body` with the user of `search-ctx` as the current user, whom `mi/can-read?` and `mi/can-write?` answer for."
  {:style/indent 1}
  [search-ctx & body]
  `(binding [api/*current-user-id* (:current-user-id ~search-ctx)
             api/*is-superuser?*   (boolean (:is-superuser? ~search-ctx))]
     ~@body))

(defn- can-write? [search-ctx instance]
  (with-search-user search-ctx (mi/can-write? (t2/hydrate instance :can_write))))

(defn- can-read? [search-ctx instance]
  (with-search-user search-ctx (mi/can-read? (t2/hydrate instance :can_read))))

(defn- can-query? [search-ctx instance]
  (with-search-user search-ctx (mi/can-query? (t2/hydrate instance :can_query))))

(defn- indexed-entity-queryable? [instance]
  ;; Hydration records this answer once per batch. Missing metadata denies the result.
  (let [answer (::queryable-database? (meta instance))]
    (when (nil? answer)
      (log/warn "Denying an indexed entity search result that was not tagged by hydrate-checks"))
    (boolean answer)))

(defn- check-permissions-for-model
  "Whether the search user may see this result, including model-specific checks and archived write access."
  [search-ctx instance]
  (let [model-type (keyword (:model instance))]
    (case model-type
      :table          (can-query? search-ctx (assoc instance :db_id (:database_id instance)))
      :indexed-entity (indexed-entity-queryable? instance)
      (if (= :write (search.permissions/permission-level search-ctx))
        (can-write? search-ctx instance)
        (case model-type
          (:metric :segment :measure) (can-read? search-ctx instance)
          :database                   (mi/can-read? instance)
          ;; Collection-backed read permissions are checked in the search query.
          true)))))

(defn- hydrate-user-metadata
  "Hydrate common-name for last_edited_by and created_by for each result."
  [results]
  (let [user-ids             (into #{} (comp (mapcat (juxt :last_editor_id :creator_id)) (remove nil?)) results)
        user-id->common-name (if (seq user-ids)
                               (search.db/user-common-names user-ids)
                               {})]
    (mapv (fn [{:keys [creator_id last_editor_id] :as result}]
            (assoc result
                   :creator_common_name (get user-id->common-name creator_id)
                   :last_editor_common_name (get user-id->common-name last_editor_id)))
          results)))

(defn- add-collection-effective-location
  "Batch-hydrates `:effective_location` and `:effective_parent` on collection search results.
  Keeps search results in order."
  [search-results]
  (let [collections    (filter #(mi/instance-of? :model/Collection %) search-results)
        hydrated-colls (t2/hydrate collections :effective_parent)
        idx->coll      (u/index-by :id hydrated-colls)]
    (map (fn [search-result]
           (if (mi/instance-of? :model/Collection search-result)
             (idx->coll (:id search-result))
             (assoc search-result :effective_location nil)))
         search-results)))

(def ^:private ^:const displayed-columns
  "All the result components that by default are displayed by the frontend."
  #{:name :display_name :collection_name :description})

;;; TODO OMG mix of kebab-case and snake_case here going to make me throw up, we should use all kebab-case in Clojure
;;; land and then convert the stuff that actually gets sent over the wire in the REST API to snake_case in the API
;;; endpoint itself, not in the search impl.
(defn serialize
  "Massage the raw result from the DB and match data into something more useful for the client"
  [{:as result :keys [all-scores relevant-scores name display_name collection_id collection_name
                      collection_authority_level collection_type effective_parent
                      archived_directly model]}]
  (let [matching-columns    (into #{} (keep :column relevant-scores))
        match-context-thunk (some :match-context-thunk relevant-scores)
        remove-thunks       (partial mapv #(dissoc % :match-context-thunk))
        use-display-name?   (and display_name
                                 ;; This collection will be empty unless we used in-place matching.
                                 ;; For now, for simplicity and performance reasons, we are not bothering to check
                                 ;; *where* the matches in the tsvector came from.
                                 (or (empty? matching-columns)
                                     (contains? matching-columns :display_name)))]
    (-> result
        (assoc
         :name           (if use-display-name? display_name name)
         :context        (when (and match-context-thunk
                                    (empty?
                                     (remove matching-columns displayed-columns)))
                           (match-context-thunk))
         :collection     (if (and archived_directly (not= "collection" model))
                           (select-keys (collection/trash-collection)
                                        [:id :name :authority_level :type])
                           (merge {:id              (if (and (nil? collection_id) (some? collection_name))
                                                      "root"
                                                      collection_id)
                                   :name            collection_name
                                   :authority_level collection_authority_level
                                   :type            collection_type}
                                  ;; for non-root collections, override :collection with the values for its effective parent
                                  effective_parent))
         :scores          (remove-thunks all-scores))
        (dissoc
         :all-scores
         :dataset_query
         :document
         :document_id
         :relevant-scores
         :collection_id
         :collection_is_remote_synced
         :collection_location
         :collection_name
         :collection_type
         :root_collection_type
         :archived_directly
         :display_name
         :effective_parent
         :slug)
        (cond-> (= model "transform")
          (dissoc :source :target)))))

(defn- bit->boolean
  "Coerce a bit returned by some MySQL/MariaDB versions in some situations to Boolean."
  [v]
  (if (number? v)
    (not (zero? v))
    v))

(defn- worktree-engine
  "The engine that serves a search asking for `engine` in a remote sync worktree other than the default one: in-place
  when asked for, else one that serves the worktree from an index of it.
  Without one, requests the index's build and throws, as a search with no index does in the default worktree. Requests
  no build in tests, where it would outlive the test's worktree."
  [engine]
  (cond
    (= :search.engine/in-place engine)
    engine

    :else
    (or (u/seek search.engine/serves-worktree? (cons engine (search.engine/active-engines)))
        ;; Don't serve the worktree from the default worktree's index until its own is built: that index holds the
        ;; default worktree's rows. A worktree's copy of an entity has an id of its own, so a hit there names a row this
        ;; worktree cannot read or link to, shows the default worktree's version of anything the worktree changed, and
        ;; misses what only the worktree has. A worktree has no index only until its first build after its creation, an
        ;; upgrade or a change to a new site locale. A rebuild keeps the old index serving until the new one is ready.
        (do (when-not config/is-test?
              (search.worktree/request-index-build!))
            (throw (search.worktree/index-not-found-exception))))))

(defn- requested-engine
  "The engine a search asks for with `value`: `value` when it names a supported engine, else the default one."
  [value]
  (or (when-not (str/blank? value)
        (let [engine (search.engine/canonical-engine value)]
          (cond
            (not (search.engine/known-engine? engine))
            (log/warnf "Search-engine is unknown: %s" value)

            (not (search.engine/supported-engine? engine))
            (log/warnf "Search-engine is not supported: %s" value)

            (= :search.engine/in-place engine)
            (u/prog1 engine
              (search.engine/warn-in-place-requested!))

            :else
            engine)))
      (search.engine/default-engine)))

(defn- parse-engine
  "The engine that serves a search asking for `value`: the [[requested-engine]], or in a remote sync worktree other than
  the default one, its [[worktree-engine]]."
  [value]
  (cond-> (requested-engine value)
    (mdb/non-default-worktree?) worktree-engine))

;; This forwarding is here for tests, we should clean those up.

(defn- apply-default-engine [{:keys [search-engine] :as search-ctx}]
  (let [default (search.engine/default-engine)]
    (when (= default search-engine)
      (throw (ex-info "Missing implementation for default search-engine" {:search-engine search-engine})))
    (log/debugf "Missing implementation for %s so instead using %s" search-engine default)
    (assoc search-ctx :search-engine default)))

(defmethod search.engine/results :default [search-ctx]
  (search.engine/results (apply-default-engine search-ctx)))

(defmethod search.engine/model-set :default [search-ctx]
  (search.engine/model-set (apply-default-engine search-ctx)))

(defmethod search.engine/diagnose :default [search-ctx expected-model expected-id]
  (search.engine/diagnose (apply-default-engine search-ctx) expected-model expected-id))

(mr/def ::search-context.input
  (into [:map {:closed true}]
        (for [[k & entry] (drop 2 SearchContext)
              :let [props (if (map? (first entry)) (first entry) {})
                    schema (last entry)
                    required? (contains? #{:current-user-id    :is-superuser? :is-impersonated-user?
                                           :is-sandboxed-user? :is-routed-user?} k)
                    schema (case k
                             :filters ::search.config/filters.input
                             :search-engine [:or :keyword :string]
                             :search-native-query :boolean
                             schema)]]
          [k (assoc props :optional (not required?)) (if required? schema [:maybe schema])])))

(defn- nonempty-options [options]
  (into {} (remove (fn [[_ v]] (or (nil? v) (and (coll? v) (empty? v))))) options))

(mu/defn search-context :- SearchContext
  "Normalize search options, apply defaults, and restrict models to those that support the requested filters."
  [{:keys [current-user-id is-impersonated-user? is-sandboxed-user? is-routed-user?
           context models search-engine filters vector-search]
    :as   options} :- ::search-context.input]
  {:pre [(pos-int? current-user-id)
         (every? boolean? [is-impersonated-user? is-sandboxed-user? is-routed-user?])]}
  (when (:verified filters)
    (premium-features/assert-has-feature :content-verification (deferred-tru "Content verification")))
  (let [context (some-> context search.config/normalized-context)
        engine  (parse-engine (some-> search-engine u/qualified-name))
        models  (if (seq models) models search.config/all-models)
        filters (nonempty-options filters)
        ctx     (merge (nonempty-options
                        (assoc options
                               :vector-search (nonempty-options vector-search)
                               :search-native-query (when (true? (:search-native-query options)) true)))
                       {:archived?
                        (boolean (or (:archived? options) (search.config/filter-default engine context :archived)))
                        :context                             (or context :unknown)
                        :search-engine                       engine
                        :models                              models
                        :filters                             filters
                        :calculate-available-models?         (boolean (:calculate-available-models? options))
                        :enabled-transform-source-types      (transforms.gating/enabled-source-types)
                        :filter-items-in-personal-collection
                        (or (:filter-items-in-personal-collection options)
                            (search.config/filter-default engine context :filter-items-in-personal-collection))})]
    (when (and (seq (:id filters)) (not= (count models) 1))
      (throw (ex-info (tru "Filtering by ids work only when you ask for a single model") {:status-code 400})))
    (assoc ctx :models
           (if (= :search.engine/in-place engine)
             (search.in-place.filter/search-context->applicable-models ctx)
             (search.filter/search-context->applicable-models ctx)))))

(defn- to-toucan-instance [row]
  (let [model (-> row :model search.config/model-to-db-model :db-model)]
    (t2.instance/instance model row)))

(defn- map-collection [collection]
  (cond-> collection
    :always
    (assoc :type (:collection_type collection))
    :always
    collection/maybe-localize-system-collection-name
    :always
    collection/maybe-localize-tenant-collection-name))

(defn- normalize-result [result]
  (let [instance (to-toucan-instance (t2.realize/realize result))]
    (-> instance
        ;; MySQL returns booleans as `1` or `0` so convert those to boolean as needed
        (update :bookmark bit->boolean)
        (update :archived bit->boolean)
        (update :archived_directly bit->boolean)
        ;; Collections require some transformation before being scored and returned by search.
        (cond-> (t2/instance-of? :model/Collection instance) map-collection)
        ;; The Card search spec filters `[:= :this.document_id nil]`, so nothing Document-scoped is
        ;; ever indexed and every Card result is known not to belong to one. Say so on the instance:
        ;; the permission checks below consult `document_id` (a Document-scoped Card is gated by its
        ;; Document), and an instance that merely *omits* it makes that resolve one from the primary
        ;; key instead — one extra query per result row.
        (cond-> (t2/instance-of? :model/Card instance) (assoc :document_id nil)))))

(def ^:private hydrated-checks
  "The checks to hydrate on the search results of each model, which the permission checks and `:can_write` read."
  {:model/Card        [:can_read :can_write]
   :model/Dashboard   [:can_write]
   :model/Document    [:can_write]
   :model/Table       [:can_query :can_write]
   :model/Segment     [:can_read :can_write]
   :model/Measure     [:can_read :can_write]
   :model/Database    [:can_read]})

(def ^:private page-checks
  "The checks to hydrate on the page of search results: the `:can_write` that [[add-can-write]] keeps in the response."
  {:model/Card      [:can_write]
   :model/Dashboard [:can_write]
   :model/Table     [:can_write]})

(def ^:private archived-checks
  "Archived Cards require only write access, including metrics.
  Actions, Transforms, Explorations and Data Apps need a check only when archived."
  (assoc hydrated-checks
         :model/Card        [:can_write]
         :model/Action      [:can_write]
         :model/Transform   [:can_write]
         :model/Exploration [:can_write]
         :model/DataApp     [:can_write]))

(defn- collection-check-answers
  "The `:can_write` answer of each Collection with `collection-ids`, keyed by model and id, from the columns the check
  reads, which a search result lacks."
  [collection-ids]
  (into {}
        (map (fn [collection]
               [[:model/Collection (:id collection)] {:can_write (boolean (mi/can-write? collection))}]))
        (when (seq collection-ids)
          (t2/hydrate (search.db/collection-permission-rows collection-ids) :can_write))))

(defn- with-exploration-ids
  "Each of `documents` with its `:exploration_id`, looked up for all of them in one query when it is missing."
  [documents]
  ;; A Document's content gate reads `:exploration_id`, and looks it up per Document when it is missing. A search
  ;; result does not carry it, and the semantic engine does not filter out the Documents of Explorations, so it
  ;; cannot be assumed nil.
  (let [lacking (into [] (comp (remove #(contains? % :exploration_id)) (map :id) (distinct)) documents)
        lookup  (when (seq lacking) (search.db/document-exploration-ids lacking))]
    (map #(cond-> % (contains? lookup (:id %)) (assoc :exploration_id (get lookup (:id %))))
         documents)))

(defn- model-check-answers
  "Permission answers for `results`, keyed by model and id.
  The read phase excludes write checks and only checks metrics among Cards.
  The page and archived phases use [[page-checks]] and [[archived-checks]], respectively."
  [phase results]
  (into {}
        (mapcat (fn [[model rows]]
                  (when-let [checks (not-empty (case phase
                                                 :read     (remove #{:can_write} (get hydrated-checks model))
                                                 :page     (get page-checks model)
                                                 :archived (get archived-checks model)))]
                    (for [row (apply t2/hydrate
                                     (cond->> rows
                                       (and (= phase :read) (= model :model/Card))
                                       (filter #(= "metric" (:model %)))

                                       (= model :model/Table)    (map #(assoc % :db_id (:database_id %)))
                                       (= model :model/Document) with-exploration-ids)
                                     checks)]
                      [[model (:id row)] (merge (select-keys (meta row) checks) (select-keys row checks))]))))
        (group-by t2/model results)))

(defn- indexed-entity-queryable-db-ids
  "The ids of the Databases of the indexed-entity `results` that the user of `search-ctx` can query natively, with
  unrestricted data access to every Table. Empty, not nil, when no result has a Database."
  [search-ctx results]
  (let [db-ids (into [] (comp (filter #(= "indexed-entity" (:model %))) (keep :database_id) (distinct)) results)]
    (if (seq db-ids)
      (let [user   (perms/user-info (:current-user-id search-ctx))
            create (perms/every-table-in-database-permissions-for-user user :perms/create-queries db-ids)
            view   (perms/every-table-in-database-permissions-for-user user :perms/view-data db-ids)]
        (into #{} (filter #(and (= :query-builder-and-native (create %)) (= :unrestricted (view %)))) db-ids))
      #{})))

(defn- hydrate-checks
  "Hydrates the checks of `results` that their permission checks read, answered together for the user of `search-ctx`:
  per model the checks of `phase` (see [[model-check-answers]]), and `:can_write` on Collections unless it is `:read`.
  Outside `:page`, tags the metadata of each indexed entity with `::queryable-database?`, whether its Database is
  queryable, for its permission check."
  [search-ctx phase results]
  (let [results          (vec results)
        collection-ids   (when (not= phase :read)
                           (into []
                                 (comp (filter #(t2/instance-of? :model/Collection %)) (map :id) (distinct))
                                 results))
        answers          (with-search-user search-ctx
                           (merge (collection-check-answers collection-ids) (model-check-answers phase results)))
        queryable-db-ids (when (not= phase :page) (indexed-entity-queryable-db-ids search-ctx results))]
    (for [result results
          :let   [answer (get answers [(t2/model result) (:id result)])]]
      (-> (merge result (dissoc answer :can_read))
          (vary-meta merge (select-keys answer [:can_read]))
          (cond-> (and queryable-db-ids (= "indexed-entity" (:model result)))
            (vary-meta assoc ::queryable-database? (contains? queryable-db-ids (:database_id result))))))))

(defn check-result-permissions
  "Run the post-query permission check on a single raw engine result map (the rehydrated shape an engine's
  `results` produces). Returns a boolean. Public for the search debug API."
  [search-ctx result]
  (let [phase (if (:archived? search-ctx) :archived :read)]
    (check-permissions-for-model search-ctx (first (hydrate-checks search-ctx phase [(normalize-result result)])))))

(defn- hydrate-json-access
  "Hydrates what the JSON encoding of the Database results of `results` reads, once for all of them."
  [results]
  (let [results  (vec results)
        indexes  (into [] (keep-indexed (fn [i result] (when (t2/instance-of? :model/Database result) i))) results)
        hydrated (when (seq indexes) (t2/hydrate (mapv results indexes) :json_access))]
    (reduce (fn [acc [i row]] (assoc acc i row))
            results
            (map vector indexes hydrated))))

(defn- add-can-write
  "Leaves `:can_write` on the results that carry it in the response, and takes the hydrated checks off the others."
  [search-ctx row]
  (cond
    (some #(mi/instance-of? % row) [:model/Dashboard :model/Card :model/Collection])
    (-> (assoc row :can_write (can-write? search-ctx row))
        (dissoc :can_query))

    (mi/instance-of? :model/Table row)
    (-> (assoc row :can_write (can-write? search-ctx (assoc row :db_id (:database_id row))))
        (dissoc :can_query))

    :else
    (dissoc row :can_write :can_query)))

(defn- normalize-result-more
  "Additional normalization that is done after we've filtered by permissions."
  [_search-ctx result]
  (update result :pk_ref json/decode))

(defn- hydrate-dashboards [results]
  (->> (t2/hydrate results [:dashboard :moderation_status])
       (map #(u/update-some % :dashboard select-keys [:id :name :moderation_status]))
       (map #(dissoc % :dashboard_id))))

(defn- add-metadata [search-results]
  (let [card-ids (into #{}
                       (comp
                        (filter #(contains? #{"card" "metric" "dataset"} (:model %)))
                        (map :id))
                       search-results)
        card-metadata (search.db/card-result-metadata card-ids)]
    (map (fn [{:keys [model id] :as item}]
           (if (contains? #{"card" "metric" "dataset"} model)
             (assoc item :result_metadata (card-metadata id))
             item))
         search-results)))

(defn paginate-results
  "Select the requested page from the ranked search results."
  [search-ctx ranked]
  (cond->> ranked
    (some? (:offset-int search-ctx)) (drop (:offset-int search-ctx))
    (some? (:limit-int search-ctx)) (take (:limit-int search-ctx))))

(defn- result-table-id
  [{:keys [model id table_id]}]
  (case model
    "table" id
    ("measure" "segment") table_id
    nil))

(defn- result-collection-id
  [{:keys [model id collection_id] :as result} published-collections]
  (case model
    ("table" "measure" "segment") (when-let [table-id (result-table-id result)]
                                    (or (get published-collections table-id) :no-collection))
    "collection" id
    ("action" "card" "dataset" "metric" "dashboard" "document") (when (contains? result :collection_id)
                                                                  (or collection_id :no-collection))
    nil))

(defn- add-library-membership
  "Attach known Library ancestry to a page before collections are rewritten for display."
  [results]
  (let [results               (vec results)
        without-root-type     (remove :root_collection_type results)
        table-ids             (into #{} (filter pos-int?) (keep result-table-id without-root-type))
        published-collections (when (seq table-ids)
                                (collections/published-table-collection-ids table-ids))
        collection-ids        (mapv #(when-not (:root_collection_type %)
                                       (result-collection-id % published-collections))
                                    results)
        collections-by-id     (u/index-by :id (search.db/collection-permission-rows
                                               (vec (into #{} (filter pos-int?) collection-ids))))
        root-ids-by-id        (u/for-map [[id {:keys [location]}] collections-by-id
                                          :when location
                                          :let [root-id (if (= location "/")
                                                          id
                                                          (first (collection/location-path->ids location)))]
                                          :when root-id]
                                [id root-id])
        known-root-types      (u/for-map [[id {:keys [location type]}] collections-by-id
                                          :when (= "/" location)]
                                [id type])
        missing-root-ids      (into #{} (remove #(contains? known-root-types %)) (vals root-ids-by-id))
        root-types            (into known-root-types (collections/root-collection-types-by-ids missing-root-ids))]
    (mapv (fn [{:keys [root_collection_type] :as result} collection-id]
            (let [root (find root-types (root-ids-by-id collection-id))]
              (cond
                root_collection_type
                (assoc result :in_library (contains? collection/library-collection-types root_collection_type))

                (= collection-id :no-collection)
                (assoc result :in_library false)

                root
                (assoc result :in_library (contains? collection/library-collection-types (val root)))

                :else
                result)))
          results
          collection-ids)))

(defn- result-counts [ctx model-set-fn ranked capped? types-only?]
  (let [counts  (when (:model-counts? ctx) (frequencies (map :model ranked)))
        models  (cond
                  (and types-only? counts (not capped?))
                  (set (keys counts))

                  (or types-only? (:calculate-available-models? ctx) (and capped? counts))
                  (search.instrumentation/with-stage ctx :model-set
                    (fn []
                      ;; Semantic model-set drops the query text. At the keyword cap, keep the text
                      ;; for the fallback lookup and retain semantic hits already in the ranking.
                      (let [lookup (cond-> ctx
                                     (and capped? counts (= :search.engine/semantic (:search-engine ctx)))
                                     (update :search-engine search.engine/fallback-engine))]
                        (into (set (keys counts)) (model-set-fn lookup))))))]
    (cond-> {}
      capped?              (assoc :total_capped true)
      counts               (assoc :model_counts counts)
      (and counts capped?) (assoc :model_counts_capped true)
      models               (assoc :available_models models))))

(defn- response [ctx ranked data]
  {:data        data
   :limit       (:limit-int ctx)
   :models      (:models ctx)
   :offset      (:offset-int ctx)
   :table_db_id (get-in ctx [:filters :database-id])
   :engine      (:search-engine ctx)
   :total       (count ranked)})

(defn search-results
  "Paginate `ranked` per `search-ctx`, hydrate and serialize that page, and wrap it in the search
  API response shape. `ranked` is any ranked seq of normalized index records — the output of
  [[ranked-results]] for a single search, or a combination of several. `:total` reports the size of
  the ranked set it was handed, so a caller that fuses rankings gets the total for the fused set.

  Pass `:capped? true` when a cap left rows out of `ranked`.
  The response then has `:total_capped`, and its counts are lower bounds.
  When `search-ctx` asks for counts, a capped response also lists the matching types the cap may have left out.
  It lists the matching types whenever `search-ctx` asks for them."
  ([search-ctx model-set-fn ranked]
   (search-results search-ctx model-set-fn ranked nil))
  ([search-ctx model-set-fn ranked {:keys [capped?]}]
   ;; Slice the ranked window down to the requested page *before* hydration/serialization so
   ;; display-only work (including the expensive per-row `:can_write` permission check) only runs
   ;; on the rows we actually return. The pagination of search is for UI improvement, not for
   ;; performance — the ranked set is already capped by `max-filtered-results` — but doing the
   ;; slice here lets downstream steps amortize their batch hydrations over ~limit rows instead
   ;; of the full cap.
   (let [page (search.instrumentation/with-stage search-ctx :page
                (fn []
                  (cond->> (paginate-results search-ctx ranked)
                    (:include-library-membership? search-ctx) add-library-membership
                    true hydrate-dashboards
                    true hydrate-user-metadata
                    (:include-metadata? search-ctx) (add-metadata)
                    true (add-collection-effective-location)
                    true (hydrate-checks search-ctx :page)
                    true (hydrate-json-access)
                    true (map (partial add-can-write search-ctx))
                    true (map serialize)
                    true vec)))]
     (merge (response search-ctx ranked page)
            (result-counts search-ctx model-set-fn ranked capped? false)))))

(mu/defn- ranked-results* :- [:map [:ranked sequential?] [:capped? :boolean]]
  "The rows of [[ranked-results]] as `:ranked`, and as `:capped?` whether a cap left matching rows out of them.
  The cap is [[search.config/*db-max-results*]], an engine's own limit (see [[search.engine/results]]), or
  [[search.config/max-filtered-results]]."
  [search-ctx :- SearchContext]
  (let [max-raw   search.config/*db-max-results*
        max-kept  search.config/max-filtered-results
        raw-count (volatile! 0)
        capped?   (volatile! false)
        phase     (if (:archived? search-ctx) :archived :read)
        ranked    (search.instrumentation/with-stage search-ctx :rank
                    (fn []
                      (let [reducible-results (search.engine/results search-ctx)
                            scoring-ctx       (select-keys search-ctx
                                                           [:search-engine :search-string :search-native-query])
                            xf                (comp
                                               ;; The engines fetch one row past the cap, which shows whether the
                                               ;; cap cut the result short. That row is counted but not ranked.
                                               (take (inc max-raw))
                                               (filter (fn [_] (<= (vswap! raw-count inc) max-raw)))
                                               (map normalize-result)
                                               ;; One batch for all the rows, because each batch repeats the permission
                                               ;; queries of every model in it.
                                               (partition-all max-raw)
                                               (mapcat (partial hydrate-checks search-ctx phase))
                                               (filter (partial check-permissions-for-model search-ctx))
                                               (map (partial normalize-result-more search-ctx))
                                               (keep #(search.engine/score scoring-ctx %)))
                            top               (scoring/top-results reducible-results (inc max-kept) xf)]
                        (vreset! capped? (or (::search.engine/truncated? (meta reducible-results))
                                             (> @raw-count max-raw)
                                             (> (count top) max-kept)))
                        (take max-kept top))))]
    {:ranked ranked, :capped? @capped?}))

(mu/defn ranked-results
  "The scored, permission-filtered result set for `search-ctx`, ordered best-first and capped at
  [[search.config/max-filtered-results]]. Rows are normalized index records — not yet paginated,
  hydrated or serialized — each carrying at least `:id` and `:model`.

  Exposed as its own step so a caller holding several ranked sets can combine them (e.g. fusing
  the rankings of several queries) and paginate the combination *before* anything is hydrated.
  Hydration is the expensive part, so it should only ever run on the rows actually returned.
  Pass the result to [[search-results]] for the API response shape; [[search]] composes the two.
  It does not say whether a cap left rows out, so the response of such a caller has no `:total_capped`."
  [search-ctx :- SearchContext]
  (:ranked (ranked-results* search-ctx)))

(mu/defn search
  "Builds a search query that includes all the searchable entities, and runs it."
  [search-ctx :- SearchContext]
  (search.instrumentation/with-stage search-ctx :request
    (fn []
      (let [{:keys [ranked capped?]} (ranked-results* search-ctx)]
        (search-results search-ctx search.engine/model-set ranked {:capped? capped?})))))

(mu/defn available-models
  "Return matching types without hydrating a page. In-place search can list types without ranking results."
  [search-ctx :- SearchContext]
  (search.instrumentation/with-stage search-ctx :request
    (fn []
      (let [rank?                    (not= :search.engine/in-place (:search-engine search-ctx))
            ctx                      (-> search-ctx (dissoc :limit-int :offset-int) (assoc :model-counts? rank?))
            {:keys [ranked capped?]} (if rank? (ranked-results* ctx) {:ranked [], :capped? false})]
        (merge (response (assoc ctx :limit-int 0) ranked [])
               (result-counts ctx search.engine/model-set ranked capped? true))))))
