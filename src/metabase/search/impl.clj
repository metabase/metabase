(ns metabase.search.impl
  (:require
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.config :as search.config :refer [SearchableModel SearchContext]]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.filter :as search.filter]
   [metabase.search.in-place.filter :as search.in-place.filter]
   [metabase.search.in-place.scoring :as scoring]
   [metabase.tracing.core :as tracing]
   [metabase.transforms.feature-gating :as transforms.gating]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]
   [toucan2.instance :as t2.instance]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(defmulti ^:private check-permissions-for-model
  "Whether the current user (per `search-ctx`) may see `search-result`, applying the per-model post-query
  permission rules. The query already filters most rows out in SQL; this catches the archived-write check and the
  table / indexed-entity special cases. Used in the [[search]] pipeline and, via [[check-result-permissions]], by
  the search debug API."
  {:arglists '([search-ctx search-result])}
  (fn [_search-ctx search-result] ((comp keyword :model) search-result)))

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

(defmethod check-permissions-for-model :default
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    ;; We filter what we can (i.e., everything in a collection) out already when querying
    true))

(defmethod check-permissions-for-model :document
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    true))

;; TODO: remove this implementation now that we check permissions in the SQL, leaving it in for now to guard against
;; issue with new pure sql implementation
(defmethod check-permissions-for-model :table
  [search-ctx instance]
  (can-query? search-ctx (assoc instance :db_id (:database_id instance))))

;; Reads the `::queryable-database?` metadata that `hydrate-checks` sets, so the answer comes once per batch.
;; An instance without it is denied and logged, since some path skipped `hydrate-checks`.
(defmethod check-permissions-for-model :indexed-entity
  [_search-ctx instance]
  (let [answer (::queryable-database? (meta instance))]
    (when (nil? answer)
      (log/warn "Denying an indexed entity search result that was not tagged by hydrate-checks"))
    (boolean answer)))

(defmethod check-permissions-for-model :metric
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    (can-read? search-ctx instance)))

(defmethod check-permissions-for-model :segment
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    (can-read? search-ctx instance)))

(defmethod check-permissions-for-model :measure
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    (can-read? search-ctx instance)))

(defmethod check-permissions-for-model :database
  [search-ctx instance]
  (if (:archived? search-ctx)
    (can-write? search-ctx instance)
    (mi/can-read? instance)))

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

(defn add-dataset-collection-hierarchy
  "Adds `collection_effective_ancestors` to *datasets* in the search results."
  [search-results]
  (let [dataset?     #(= (:model %) "dataset")
        datasets     (filter dataset? search-results)
        ancestors    (->> (t2/hydrate (mapv #(if (nil? (:collection_id %))
                                               collection/root-collection
                                               {:location (:collection_location %)})
                                            datasets)
                                      :effective_ancestors)
                          (map (fn [collection]
                                 (->> (:effective_ancestors collection)
                                      ;; two pieces for backwards compatibility:
                                      ;; - remove the root collection
                                      ;; - remove the `personal_owner_id` and the `can_write` hydrated with the ancestors
                                      (remove collection.root/is-root-collection?)
                                      (map #(dissoc % :personal_owner_id :can_write)))))
                          vec)]
    (first (reduce (fn [[results i] result]
                     (if (dataset? result)
                       [(conj results (assoc result :collection_effective_ancestors (nth ancestors i))) (inc i)]
                       [(conj results result) i]))
                   [[] 0]
                   search-results))))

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
                      collection_authority_level collection_type collection_effective_ancestors effective_parent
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
                                  effective_parent
                                  (when collection_effective_ancestors
                                    {:effective_ancestors collection_effective_ancestors})))
         :scores          (remove-thunks all-scores))
        (dissoc
         :all-scores
         :dataset_query
         :document
         :document_id
         :relevant-scores
         :collection_effective_ancestors
         :collection_id
         :collection_is_remote_synced
         :collection_location
         :collection_name
         :collection_type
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

(defn- parse-engine
  "The engine that serves a search asking for `value`: in-place in a worktree, whose rows no index holds, else `value`
  when it names a supported engine, else the default one."
  [value]
  (or (when (mdb/non-default-worktree?)
        :search.engine/in-place)
      (when-not (str/blank? value)
        (let [engine (keyword "search.engine" value)]
          (cond
            (not (search.engine/known-engine? engine))
            (log/warnf "Search-engine is unknown: %s" value)

            (not (search.engine/supported-engine? engine))
            (log/warnf "Search-engine is not supported: %s" value)

            :else
            engine)))
      (search.engine/default-engine)))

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
  [:map {:closed true}
   [:search-string                                        [:maybe ms/NonBlankString]]
   [:context                             {:optional true} [:maybe :keyword]]
   [:models                                               [:maybe [:set SearchableModel]]]
   [:current-user-id                                      pos-int?]
   [:is-impersonated-user?                                :boolean]
   [:is-sandboxed-user?                                   :boolean]
   [:is-routed-user?                                      :boolean]
   [:is-superuser?                                        :boolean]
   [:is-data-analyst?                    {:optional true} :boolean]
   [:archived                            {:optional true} [:maybe :boolean]]
   [:created-at                          {:optional true} [:maybe ms/NonBlankString]]
   [:created-by                          {:optional true} [:maybe [:set ms/PositiveInt]]]
   [:filter-items-in-personal-collection {:optional true} [:maybe [:enum "all" "only" "only-mine" "exclude" "exclude-others"]]]
   [:collection                          {:optional true} [:maybe ms/PositiveInt]]
   [:last-edited-at                      {:optional true} [:maybe ms/NonBlankString]]
   [:last-edited-by                      {:optional true} [:maybe [:set ms/PositiveInt]]]
   [:limit                               {:optional true} [:maybe ms/Int]]
   [:offset                              {:optional true} [:maybe ms/Int]]
   [:table-db-id                         {:optional true} [:maybe ms/PositiveInt]]
   [:search-engine                       {:optional true} [:maybe string?]]
   [:vector-search-strategy              {:optional true} [:maybe string?]]
   [:vector-search-ef-search             {:optional true} [:maybe ms/PositiveInt]]
   [:vector-search-max-scan-tuples       {:optional true} [:maybe ms/PositiveInt]]
   [:vector-search-explain?              {:optional true} [:maybe boolean?]]
   [:vector-search-force-index?          {:optional true} [:maybe boolean?]]
   ;; semantic engine: which vector hits to keep, and how many the `:floor` rule tops a search up to
   [:vector-selection                    {:optional true} [:maybe [:enum :cutoff :floor]]]
   [:vector-k                            {:optional true} [:maybe ms/PositiveInt]]
   [:search-native-query                 {:optional true} [:maybe boolean?]]
   [:model-ancestors?                    {:optional true} [:maybe boolean?]]
   [:verified                            {:optional true} [:maybe true?]]
   [:curated                             {:optional true} [:maybe true?]]
   [:ids                                 {:optional true} [:maybe [:set ms/PositiveInt]]]
   [:calculate-available-models?         {:optional true} [:maybe :boolean]]
   [:model-counts?                       {:optional true} [:maybe :boolean]]
   [:include-dashboard-questions?        {:optional true} [:maybe boolean?]]
   [:include-metadata?                   {:optional true} [:maybe boolean?]]
   [:display-type                        {:optional true} [:maybe [:set ms/NonBlankString]]]
   [:weights                             {:optional true} [:maybe ::search.config/weights]]])

(mu/defn search-context :- SearchContext
  "Create a new search context that you can pass to other functions like [[search]]."
  [{:keys [archived
           collection
           context
           calculate-available-models?
           created-at
           created-by
           current-user-id
           display-type
           filter-items-in-personal-collection
           ids
           is-impersonated-user?
           is-sandboxed-user?
           is-routed-user?
           include-dashboard-questions?
           include-metadata?
           is-superuser?
           is-data-analyst?
           last-edited-at
           last-edited-by
           limit
           model-ancestors?
           model-counts?
           models
           offset
           search-engine
           vector-search-strategy
           vector-search-ef-search
           vector-search-max-scan-tuples
           vector-search-explain?
           vector-search-force-index?
           vector-selection
           vector-k
           search-native-query
           search-string
           table-db-id
           verified
           curated
           weights]} :- ::search-context.input]
  ;; for prod where Malli is disabled
  {:pre [(pos-int? current-user-id)]}
  (when (some? verified)
    (premium-features/assert-has-feature :content-verification (deferred-tru "Content verification")))
  (let [context (some-> context search.config/normalized-context)
        models (if (seq models) models search.config/all-models)
        engine (parse-engine search-engine)
        fvalue (fn [filter-key] (search.config/filter-default engine context filter-key))
        ctx    (cond-> {:archived?                           (boolean (or archived (fvalue :archived)))
                        :context                             (or context :unknown)
                        :calculate-available-models?         (boolean calculate-available-models?)
                        :current-user-id                     current-user-id
                        :enabled-transform-source-types      (transforms.gating/enabled-source-types)
                        :filter-items-in-personal-collection (or filter-items-in-personal-collection
                                                                 (fvalue :filter-items-in-personal-collection))
                        :is-impersonated-user?               is-impersonated-user?
                        :is-sandboxed-user?                  is-sandboxed-user?
                        :is-routed-user?                     is-routed-user?
                        :is-superuser?                       is-superuser?
                        :is-data-analyst?                    (boolean is-data-analyst?)
                        :models                              models
                        :model-ancestors?                    (boolean model-ancestors?)
                        :model-counts?                       (boolean model-counts?)
                        :search-engine                       engine
                        :search-string                       search-string
                        :weights                             weights}
                 (some? collection)                          (assoc :collection collection)
                 (some? created-at)                          (assoc :created-at created-at)
                 (seq created-by)                            (assoc :created-by created-by)
                 (some? filter-items-in-personal-collection) (assoc :filter-items-in-personal-collection filter-items-in-personal-collection)
                 (some? last-edited-at)                      (assoc :last-edited-at last-edited-at)
                 (seq last-edited-by)                        (assoc :last-edited-by last-edited-by)
                 (some? table-db-id)                         (assoc :table-db-id table-db-id)
                 (some? limit)                               (assoc :limit-int limit)
                 (some? offset)                              (assoc :offset-int offset)
                 (not (str/blank? vector-search-strategy))    (assoc :vector-search-strategy (keyword vector-search-strategy))
                 (some? vector-search-ef-search)             (assoc :vector-search-ef-search vector-search-ef-search)
                 (some? vector-search-max-scan-tuples)       (assoc :vector-search-max-scan-tuples vector-search-max-scan-tuples)
                 (some? vector-search-explain?)              (assoc :vector-search-explain? vector-search-explain?)
                 (some? vector-search-force-index?)          (assoc :vector-search-force-index? vector-search-force-index?)
                 (some? vector-selection)                    (assoc :vector-selection vector-selection)
                 (some? vector-k)                            (assoc :vector-k vector-k)
                 (some? search-native-query)                 (assoc :search-native-query search-native-query)
                 (some? verified)                            (assoc :verified verified)
                 (some? curated)                             (assoc :curated? curated)
                 (some? include-dashboard-questions?)        (assoc :include-dashboard-questions? include-dashboard-questions?)
                 (some? include-metadata?)                   (assoc :include-metadata? include-metadata?)
                 (seq ids)                                   (assoc :ids ids)
                 (seq display-type)                          (assoc :display-type display-type))]
    (when (and (seq ids)
               (not= (count models) 1))
      (throw (ex-info (tru "Filtering by ids work only when you ask for a single model") {:status-code 400})))
    ;; TODO this is rather hidden, perhaps better to do it further down the stack
    (assoc ctx :models
           ;; We are not working to keep the legacy engine logic in sync with the new modular approach.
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
  "The checks to hydrate on archived search results of the models [[hydrated-checks]] leaves out, which only the
  archived permission check reads."
  {:model/Action      [:can_write]
   :model/Transform   [:can_write]
   :model/Exploration [:can_write]
   :model/DataApp     [:can_write]})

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
  "The check answers of `results`, keyed by model and id, for `phase`: `:read` takes the [[hydrated-checks]] without
  `:can_write`, `:page` takes the [[page-checks]], and `:archived` takes the [[hydrated-checks]] and the
  [[archived-checks]]."
  [phase results]
  (into {}
        (mapcat (fn [[model rows]]
                  (when-let [checks (not-empty (case phase
                                                 :read     (remove #{:can_write} (get hydrated-checks model))
                                                 :page     (get page-checks model)
                                                 :archived (or (get hydrated-checks model)
                                                               (get archived-checks model))))]
                    (for [row (apply t2/hydrate
                                     (cond->> rows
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

(defn- model-counts
  "The `:model_counts` part of the [[search-results]] response for `ranked`.
  The types the cap left out come from the types query, whose permission filters are the ones written in SQL.
  It can list a type whose matches all fail a check that only runs in Clojure (metrics, segments, measures, databases,
  indexed records), as `:available_models` always could."
  [search-ctx model-set-fn ranked]
  (let [counts (frequencies (map :model ranked))]
    (if (and (::capped? (meta ranked))
             (not= :search.engine/semantic (:search-engine search-ctx)))
      {:model_counts        counts
       :model_counts_capped true
       :available_models    (into (set (keys counts)) (model-set-fn search-ctx))}
      {:model_counts counts})))

(defn search-results
  "Paginate `ranked` per `search-ctx`, hydrate and serialize that page, and wrap it in the search
  API response shape. `ranked` is any ranked seq of normalized index records — the output of
  [[ranked-results]] for a single search, or a combination of several. `:total` reports the size of
  the ranked set it was handed, so a caller that fuses rankings gets the total for the fused set.

  `model-set-fn` computes `:available_models` from the context, and is only called when the context
  asks for them. When the context asks for `:model-counts?`, `:model_counts` maps each model to its number of results
  in `ranked`. When `ranked` stopped at the result cap, `:model_counts_capped` says the counts are lower bounds, and
  `:available_models` from `model-set-fn` adds the types the cap left out. The semantic engine is the exception: its
  result list is short by design, and its types query ignores the search text."
  [search-ctx model-set-fn ranked]
  ;; Slice the ranked window down to the requested page *before* hydration/serialization so
  ;; display-only work (including the expensive per-row `:can_write` permission check) only runs
  ;; on the rows we actually return. The pagination of search is for UI improvement, not for
  ;; performance — the ranked set is already capped by `max-filtered-results` — but doing the
  ;; slice here lets downstream steps amortize their batch hydrations over ~limit rows instead
  ;; of the full cap.
  (let [paginated-results (cond->> (paginate-results search-ctx ranked)
                            true hydrate-dashboards
                            true hydrate-user-metadata
                            (:include-metadata? search-ctx) (add-metadata)
                            (:model-ancestors? search-ctx) (add-dataset-collection-hierarchy)
                            true (add-collection-effective-location)
                            true (hydrate-checks search-ctx :page)
                            true (hydrate-json-access)
                            true (map (partial add-can-write search-ctx))
                            true (map serialize)
                            ;; Realize within the enclosing tracing span so hydration and
                            ;; serialization time is attributed here rather than deferred to
                            ;; JSON encoding after the span closes.
                            true vec)
        ;; A capped count runs the types query, so its answer serves `:calculate-available-models?` too.
        counts            (when (:model-counts? search-ctx)
                            (model-counts search-ctx model-set-fn ranked))]
    (cond-> (merge {:data        paginated-results
                    :limit       (:limit-int search-ctx)
                    :models      (:models search-ctx)
                    :offset      (:offset-int search-ctx)
                    :table_db_id (:table-db-id search-ctx)
                    :engine      (:search-engine search-ctx)
                    :total       (count ranked)}
                   counts)
      (and (:calculate-available-models? search-ctx)
           (not (contains? counts :available_models)))
      (assoc :available_models (model-set-fn search-ctx)))))

(mu/defn ranked-results
  "The scored, permission-filtered result set for `search-ctx`, ordered best-first and capped at
  [[search.config/max-filtered-results]]. Rows are normalized index records — not yet paginated,
  hydrated or serialized — each carrying at least `:id` and `:model`.

  Exposed as its own step so a caller holding several ranked sets can combine them (e.g. fusing
  the rankings of several queries) and paginate the combination *before* anything is hydrated.
  Hydration is the expensive part, so it should only ever run on the rows actually returned.
  Pass the result to [[search-results]] for the API response shape; [[search]] composes the two.

  The metadata key `::capped?` is true when the set may have left results out: the engine returned
  [[search.config/*db-max-results*]] rows, or the set holds [[search.config/max-filtered-results]]."
  [search-ctx :- SearchContext]
  (let [reducible-results (search.engine/results search-ctx)
        scoring-ctx       (select-keys search-ctx [:search-engine :search-string :search-native-query])
        raw-count         (volatile! 0)
        xf                (comp
                           (take search.config/*db-max-results*)
                           (map #(do (vswap! raw-count inc) %))
                           (map normalize-result)
                           (partition-all 500)
                           (mapcat (partial hydrate-checks search-ctx (if (:archived? search-ctx) :archived :read)))
                           (filter (partial check-permissions-for-model search-ctx))
                           (map (partial normalize-result-more search-ctx))
                           (keep #(search.engine/score scoring-ctx %)))
        ranked            (scoring/top-results reducible-results search.config/max-filtered-results xf)]
    (vary-meta ranked assoc ::capped? (or (>= @raw-count search.config/*db-max-results*)
                                          (>= (count ranked) search.config/max-filtered-results)))))

(mu/defn search
  "Builds a search query that includes all the searchable entities, and runs it."
  [search-ctx :- SearchContext]
  (tracing/with-span :search "search.execute" {:search/engine       (name (:search-engine search-ctx))
                                               :search/query-length (count (:search-string search-ctx))
                                               :search/model-count  (count (:models search-ctx))}
    (search-results search-ctx search.engine/model-set (ranked-results search-ctx))))

(mu/defn available-models
  "The search API response for the type filter: `:available_models`, the models with at least one result for
  `search-ctx` whatever its `:models`, and `:model_counts`, the number of results of each. `:data` is empty.

  The counts come from the ranked results, so they respect the semantic engine's selection and every permission
  check, and they add up to `:total`. Past the result cap they are lower bounds, as [[search-results]] describes.
  The in-place engine skips the ranked search and gives no counts."
  [search-ctx :- SearchContext]
  (tracing/with-span :search "search.available-models" {:search/engine       (name (:search-engine search-ctx))
                                                        :search/query-length (count (:search-string search-ctx))}
    (if (= :search.engine/in-place (:search-engine search-ctx))
      (search-results (assoc search-ctx :calculate-available-models? true :model-counts? false)
                      search.engine/model-set
                      [])
      ;; Paging does not apply, and a zero limit would skip scoring, which changes which results the cap keeps.
      (let [search-ctx (-> search-ctx
                           (dissoc :limit-int :offset-int)
                           (assoc :models (set (search.filter/search-context->applicable-models
                                                (assoc search-ctx :models search.config/all-models)))))
            ranked     (ranked-results search-ctx)]
        ;; The types come from the ranked results, not the types query, which on the semantic engine ignores the
        ;; search text.
        (as-> (search-results (assoc search-ctx :limit-int 0 :model-counts? true :calculate-available-models? false)
                              search.engine/model-set
                              ranked)
              response
          (update response :available_models #(or % (set (keys (:model_counts response))))))))))
