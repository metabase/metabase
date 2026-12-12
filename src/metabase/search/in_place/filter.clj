(ns metabase.search.in-place.filter
  "Namespace that defines the filters that are applied to the search results.

  There are required filters and optional filters.
  Archived is an required filters and is always applied, the reason because by default we want to hide archived/inactive entities.

  But there are OPTIONAL FILTERS like :created-by, :created-at, when these filters are provided, the results will return only
  results of models that have these filters.

  The multi method for optional filters should have the default implementation to throw for unsupported models, and then each model
  that supports the filter should define its own method for the filter."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [honey.sql.helpers :as sql.helpers]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.parameters.dates :as params.dates]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.search.config :as search.config :refer [SearchableModel SearchContext]]
   [metabase.search.filter :as search.filter]
   [metabase.search.in-place.search-model :as search-model]
   [metabase.search.in-place.util :as search.util]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.spec :as search.spec]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2])
  (:import
   (java.time LocalDate)))

(def ^:private true-clause [:= [:inline 1] [:inline 1]])
(def ^:private false-clause [:= [:inline 0] [:inline 1]])

(def ^:private HoneySQLQuery
  "A partially-built Honey SQL query map for the legacy (index-free) search query. Mirrors
  `metabase.search.in-place.legacy/HoneySQLQuery` (duplicated here to avoid a circular require)."
  [:schema
   {:registry
    {::expr  [:or :keyword :string number? :boolean nil?
              [:sequential [:ref ::expr]]
              [:set [:ref ::expr]]
              [:ref ::query]]
     ::query [:map {:closed true}
              [:select    {:optional true} [:sequential [:ref ::expr]]]
              [:from      {:optional true} [:sequential [:ref ::expr]]]
              [:where     {:optional true} [:ref ::expr]]
              [:with      {:optional true} [:sequential [:ref ::expr]]]
              [:join      {:optional true} [:sequential [:ref ::expr]]]
              [:left-join {:optional true} [:sequential [:ref ::expr]]]
              [:union-all {:optional true} [:sequential [:ref ::expr]]]
              [:order-by  {:optional true} [:sequential [:ref ::expr]]]
              [:limit     {:optional true} [:ref ::expr]]]}}
   [:ref ::query]])

(def ^:private max-document-search-length
  "Cap the number of characters of a document's prose-mirror body that the legacy engine LIKE-scans.
  A leading-wildcard LIKE can't use an index, so this bounds the worst case for pathologically large
  documents. Mirrors the appdb engine's `metabase.search.ingestion.query/max-searchable-value-length`."
  500000)

;; ------------------------------------------------------------------------------------------------;;
;;                                         Required Filters                                         ;
;; ------------------------------------------------------------------------------------------------;;

(defmulti ^:private archived-clause
  "Clause to filter by the archived status of the entity."
  {:arglists '([model archived?])}
  (fn [model _] model))

(defmethod archived-clause :default
  [model archived?]
  [:= (search.config/column-with-model-alias model :archived) archived?])

;; Databases, transforms, indexed-entities, and data apps can't be archived
(doseq [model ["database" "transform" "indexed-entity" "data-app"]]
  (defmethod archived-clause model
    [_model archived?]
    (if archived?
      false-clause
      true-clause)))

;; Table has an `:active` flag, but no `:archived` flag; never return inactive Tables
(defmethod archived-clause "table"
  [model archived?]
  (if archived?
    false-clause ; No tables should appear in archive searches
    [:and
     [:= (search.config/column-with-model-alias model :active) true]
     [:not= (search.config/column-with-model-alias model :data_layer) "hidden"]]))

(mu/defn- search-string-clause-for-model
  [model                :- SearchableModel
   search-context       :- SearchContext
   search-native-query  :- [:maybe :boolean]]
  (when-let [query (:search-string search-context)]
    (into
     [:or]
     (for [column           (->> (search-model/searchable-columns model search-native-query)
                                 (map #(search.config/column-with-model-alias model %)))
           wildcarded-token (->> (search.util/normalize query)
                                 search.util/tokenize
                                 (map search.util/wildcard-match))]
       (cond
         (and (= model "indexed-entity") (search.permissions/sandboxed-impersonated-or-routed-user? search-context))
         [:= 0 1]

         (and (#{"card" "dataset"} model) (= column (search.config/column-with-model-alias model :dataset_query)))
         [:and
          [:= (search.config/column-with-model-alias model :query_type) "native"]
          [:like [:lower column] wildcarded-token]]

         (and (#{"action"} model)
              (= column (search.config/column-with-model-alias model :dataset_query)))
         [:like [:lower :query_action.dataset_query] wildcarded-token]

         (and (= model "document")
              (= column (search.config/column-with-model-alias "document" :document)))
         [:like [:lower [:left column [:inline max-document-search-length]]] wildcarded-token]

         :else
         [:like [:lower column] wildcarded-token])))))

;; ------------------------------------------------------------------------------------------------;;
;;                                         Optional filters                                        ;;
;; ------------------------------------------------------------------------------------------------;;

(defmulti ^:private build-optional-filter-query
  "Build the query to filter by `filter`.
  Dispatch with an array of [filter model-name]."
  {:arglists '([model filter query filter-value])}
  (fn [filter model _query _filter-value]
    [filter model]))

(defmethod build-optional-filter-query :default
  [filter model _query _filter-value]
  (throw (ex-info (format "%s filter for %s is not supported" filter model) {:filter filter :model model})))

;; Created by filters
(defn- default-created-by-filter-clause
  [model creator-ids]
  (if (= 1 (count creator-ids))
    [:= (search.config/column-with-model-alias model :creator_id) (first creator-ids)]
    [:in (search.config/column-with-model-alias model :creator_id) creator-ids]))

(doseq [model ["card" "dataset" "metric" "dashboard" "action" "document" "measure" "segment" "exploration"]]
  (defmethod build-optional-filter-query [:created-by model]
    [_filter model query creator-ids]
    (sql.helpers/where query (default-created-by-filter-clause model creator-ids))))

(doseq [model ["card" "dataset" "metric" "dashboard" "action" "data-app"]]
  (defmethod build-optional-filter-query [:id model]
    [_filter model query ids]
    (sql.helpers/where query [:in (search.config/column-with-model-alias model :id) ids])))

;; Verified filters

(defmethod build-optional-filter-query [:verified "card"]
  [_filter model query verified]
  (assert (true? verified) "filter for non-verified cards is not supported")
  (if (premium-features/has-feature? :content-verification)
    (-> query
        (sql.helpers/join [(t2/table-name :model/ModerationReview) :vmr]
                          [:= :vmr.moderated_item_id
                           (search.config/column-with-model-alias model :id)])
        (sql.helpers/where [:= :vmr.status "verified"]
                           [:= :vmr.moderated_item_type "card"]
                           [:= :vmr.most_recent true]))
    (sql.helpers/where query false-clause)))

(defmethod build-optional-filter-query [:verified "dataset"]
  [filter _model query verified]
  (build-optional-filter-query filter "card" query verified))

(defmethod build-optional-filter-query [:verified "metric"]
  [filter _model query verified]
  (build-optional-filter-query filter "card" query verified))

(defmethod build-optional-filter-query [:verified "dashboard"]
  [_filter model query verified]
  (assert (true? verified) "filter for non-verified dashboards is not supported")
  (if (premium-features/has-feature? :content-verification)
    (-> query
        (sql.helpers/join [(t2/table-name :model/ModerationReview) :vmr]
                          [:= :vmr.moderated_item_id
                           (search.config/column-with-model-alias model :id)])
        (sql.helpers/where [:= :vmr.status "verified"]
                           [:= :vmr.moderated_item_type "dashboard"]
                           [:= :vmr.most_recent true]))
    (sql.helpers/where query false-clause)))

;; Curated filters — the browse and search curated filters and Metabot's "verified or curated content" setting.
;; The canonical rule is [[metabase.collections.curation/curated?]], which the appdb/semantic engines apply via
;; a precomputed `curated` index column.
;; The legacy in-place engine has no such column, so it approximates the rule in SQL over the signals that are
;; tractable here: verified + official or remote-synced collection for card-like models, and published-at-final-layer
;; for tables.
;; Library-membership-by-root-collection-type is not enforced here for cards, dashboards and tables; the legacy
;; engine is being retired. Documents have no verification or published state, so their rule (official collection,
;; remote-synced collection, Library tree) is applied in full.
;; Keep in sync with [[curated?]].

(defn- curated-card-like-query
  "Build the curated OR clause for a card-like `model` (`item-type` is the moderation_review type)."
  [model item-type query]
  (let [official?       (premium-features/has-feature? :official-collections)
        remote-synced?  (premium-features/has-feature? :remote-sync)
        or-clauses      (cond-> []
                          (premium-features/has-feature? :content-verification)
                          (conj [:= :cur_mr.status "verified"])
                          official?
                          (conj [:= :cur_coll.authority_level "official"])
                          remote-synced?
                          (conj [:= :cur_coll.is_remote_synced true]))]
    (-> query
        (cond-> (premium-features/has-feature? :content-verification)
          (sql.helpers/left-join [(t2/table-name :model/ModerationReview) :cur_mr]
                                 [:and
                                  [:= :cur_mr.moderated_item_id (search.config/column-with-model-alias model :id)]
                                  [:= :cur_mr.moderated_item_type item-type]
                                  [:= :cur_mr.most_recent true]]))
        (cond-> (or official? remote-synced?)
          (sql.helpers/left-join [(t2/table-name :model/Collection) :cur_coll]
                                 [:= :cur_coll.id (search.config/column-with-model-alias model :collection_id)]))
        (sql.helpers/where (if (seq or-clauses) (into [:or] or-clauses) false-clause)))))

(doseq [[model item-type] [["card" "card"] ["dataset" "card"] ["metric" "card"] ["dashboard" "dashboard"]]]
  (defmethod build-optional-filter-query [:curated model]
    [_filter model query curated?]
    (assert (true? curated?) "filter for non-curated content is not supported")
    (curated-card-like-query model item-type query)))

(defmethod build-optional-filter-query [:curated "table"]
  [_filter model query curated?]
  (assert (true? curated?) "filter for non-curated content is not supported")
  ;; Approximate collections.curation/curated? for tables: published tables count only at the `final` layer.
  ;; Unlike the precomputed `curated` column, which keeps its signals after a feature is gone, this live in-place
  ;; filter requires the current :library feature, as the card-like filters above do.
  (sql.helpers/where query (if (premium-features/has-feature? :library)
                             [:and
                              [:= :table_settings.is_published true]
                              [:= (search.config/column-with-model-alias model :data_layer) "final"]]
                             false-clause)))

;; Documents have no verification, so they are curated by their collection: in an official collection, in a remote-synced
;; collection, or in a Library collection tree, the same collection signals the appdb and semantic engines index.
(defmethod build-optional-filter-query [:curated "document"]
  [_filter _model query curated?]
  (assert (true? curated?) "filter for non-curated content is not supported")
  ;; The document query joins its collection as `collection` (see add-collection-join-and-where-clauses). A Library
  ;; collection is the root itself (it has the type) or sits below one: an untyped child has the root's id in its
  ;; location, so look the root up from there, as `collection/root-collection-types` does for the index.
  ;; Like the card-like filters above, each signal needs its feature.
  (let [library-types (mapv name collection/library-collection-types)
        or-clauses    (cond-> []
                        (premium-features/has-feature? :library)
                        (conj [:in :collection.type library-types]
                              [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                                         :from   [[(t2/table-name :model/Collection) :cur_root]]
                                                         :where  [:and
                                                                  [:in :cur_root.type library-types]
                                                                  [:like :collection.location
                                                                   [:concat [:literal "/"] :cur_root.id [:literal "/%"]]]]}])
                        (premium-features/has-feature? :official-collections)
                        (conj [:= :collection.authority_level "official"])
                        (premium-features/has-feature? :remote-sync)
                        (conj [:= :collection.is_remote_synced true]))]
    (sql.helpers/where query (if (seq or-clauses) (into [:or] or-clauses) false-clause))))

(doseq [model ["measure" "segment"]]
  (defmethod build-optional-filter-query [:curated model]
    [_filter _model query curated?]
    (assert (true? curated?) "filter for non-curated content is not supported")
    ;; A measure or segment is curated when its parent table is published into the Library.
    ;; This engine has no index row to read the table's root collection type from, so it only checks that the
    ;; parent table is published, and only with the :library feature, like the table filter above.
    ;; The legacy query joins the settings of the parent table as `table_settings`; see
    ;; metabase.search.in-place.legacy/search-query-for-model.
    (sql.helpers/where query (if (premium-features/has-feature? :library)
                               [:= :table_settings.is_published true]
                               false-clause))))

;; Created at filters

(defn- date-range-filter-clause
  [dt-col dt-val]
  (let [date-range (try
                     (params.dates/date-string->range dt-val {:inclusive-end? false})
                     (catch Exception _e
                       (throw (ex-info (tru "Failed to parse datetime value: {0}" dt-val) {:status-code 400}))))
        start      (some-> (:start date-range) u.date/parse)
        end        (some-> (:end date-range) u.date/parse)
        dt-col     (if (some #(instance? LocalDate %) [start end])
                     [:cast dt-col :date]
                     dt-col)]
    (cond
      (= start end)
      [:= dt-col start]

      (nil? start)
      [:< dt-col end]

      (nil? end)
      [:> dt-col start]

      :else
      [:and [:>= dt-col start] [:< dt-col end]])))

(doseq [model ["collection" "database" "table" "dashboard" "card" "dataset" "metric" "action" "document"
               "transform" "measure" "exploration" "data-app"]]
  (defmethod build-optional-filter-query [:created-at model]
    [_filter model query created-at]
    (sql.helpers/where query (date-range-filter-clause
                              (search.config/column-with-model-alias model :created_at)
                              created-at))))

;; Last edited by filter

(defn- joined-with-table?
  "Whether `query` has a `join-type` join with `table`, compared as the join clause is written."
  [query join-type table]
  (->> (get query join-type) (partition 2) (map first) (some #(= % table)) boolean))

;; We won't need this post-legacy as it defines the joins à la carte.
(doseq [model ["dashboard" "card" "dataset" "metric"]]
  (defmethod build-optional-filter-query [:last-edited-by model]
    [_filter model query editor-ids]
    (cond-> query
      ;; both last-edited-by and last-edited-at join with revision, so we should be careful not to join twice
      (not (joined-with-table? query :join [(t2/table-name :model/Revision) :rev]))
      (-> (sql.helpers/join [(t2/table-name :model/Revision) :rev] [:= :rev.model_id (search.config/column-with-model-alias model :id)])
          (sql.helpers/where [:= :rev.model (search-model/search-model->revision-model model)]
                             (revisions.sql/newest-revision-clause :rev
                                                                   (search-model/search-model->revision-model model)
                                                                   (search.config/column-with-model-alias model :id))))
      (= 1 (count editor-ids))
      (sql.helpers/where [:= :rev.user_id (first editor-ids)])

      (> (count editor-ids) 1)
      (sql.helpers/where [:in :rev.user_id editor-ids]))))

(doseq [model ["dashboard" "card" "dataset" "metric"]]
  (defmethod build-optional-filter-query [:last-edited-at model]
    [_filter model query last-edited-at]
    (cond-> query
      ;; both last-edited-by and last-edited-at join with revision, so we should be careful not to join twice
      (not (joined-with-table? query :join [(t2/table-name :model/Revision) :rev]))
      (-> (sql.helpers/join [(t2/table-name :model/Revision) :rev] [:= :rev.model_id (search.config/column-with-model-alias model :id)])
          (sql.helpers/where [:= :rev.model (search-model/search-model->revision-model model)]
                             (revisions.sql/newest-revision-clause :rev
                                                                   (search-model/search-model->revision-model model)
                                                                   (search.config/column-with-model-alias model :id))))
      true
      ;; on UI we showed the the last edit info from revision.timestamp
      ;; not the model.updated_at column
      ;; to be consistent we use revision.timestamp to do the filtering
      (sql.helpers/where (date-range-filter-clause :rev.timestamp last-edited-at)))))

;; TODO: once we record revision for actions, we should update this to use the same approach with dashboard/card
(defmethod build-optional-filter-query [:last-edited-at "action"]
  [_filter model query last-edited-at]
  (sql.helpers/where query (date-range-filter-clause
                            (search.config/column-with-model-alias model :updated_at)
                            last-edited-at)))

;; Display types filter
(doseq [model ["card" "dataset" "metric"]]
  (defmethod build-optional-filter-query [:display-type model]
    [_filter model query display-types]
    (sql.helpers/where query [:in (search.config/column-with-model-alias model :display) display-types])))

;; Collection filter - filters by collection and all descendants
(doseq [model ["card" "dataset" "metric" "dashboard" "collection" "document" "exploration"]]
  (defmethod build-optional-filter-query [:collection model]
    [_filter model query collection-id]
    (let [collection-col (search.config/column-with-model-alias model :collection_id)]
      ;; Join with collection table if not already joined to get location for descendant filtering
      ;; Filter by direct match (collection_id = ?) OR descendants (collection.location LIKE '/collection_id/%')
      (cond-> query
        (not= "collection" model)
        (sql.helpers/where [:or
                            [:= collection-col collection-id]
                            [:like :collection.location (str "%" (collection/location-path collection-id) "%")]])

        (= "collection" model)
        (sql.helpers/where [:or
                            [:= :collection.id collection-id]
                            [:like :collection.location (str "%" (collection/location-path collection-id) "%")]])))))

(defmethod build-optional-filter-query [:collection "table"]
  [_filter _model query collection-id]
  ;; Tables in collections are an EE feature (library)
  (if (premium-features/has-feature? :library)
    (sql.helpers/where query [:and
                              [:= :table_settings.is_published true]
                              [:or
                               [:= :table_settings.collection_id collection-id]
                               [:like :collection.location (str "%" (collection/location-path collection-id) "%")]]])
    ;; OSS: tables don't belong to collections
    (sql.helpers/where query false-clause)))

;; Things that don't belong to collections
(doseq [model ["database" "action" "indexed-entity" "measure" "segment"]]
  (defmethod build-optional-filter-query [:collection model]
    [_filter _model query _collection-id]
    ;; These models don't have collection_id, so they never match
    (sql.helpers/where query false-clause)))

(defn- feature->supported-models
  "Return A map of filter to its support models.

  E.g: {:created-by #{\"card\" \"dataset\" \"dashboard\" \"action\"}}

  This is function instead of a def so that optional-filter-clause can be defined anywhere in the codebase."
  []
  (-> (merge
       ;; models support search-native-query if there are additional columns to search when the `search-native-query`
       ;; argument is true
       {:search-native-query (->> (dissoc (methods search-model/searchable-columns) :default)
                                  (filter (fn [[model f]]
                                            (seq (set/difference (set (f model true)) (set (f model false))))))
                                  (map first)
                                  set)}
       (->> (dissoc (methods build-optional-filter-query) :default)
            keys
            (reduce (fn [acc [filter model]]
                      (update acc filter set/union #{model}))
                    {})))
      (update :collection disj "database" "measure" "segment")
      (update :collection conj "indexed-entity")))

;; ------------------------------------------------------------------------------------------------;;
;;                                        Public functions                                         ;;
;; ------------------------------------------------------------------------------------------------;;

(defn search-context->applicable-models
  "Returns a set of models that are applicable given the search context.

  If the context has optional filters, the models will be restricted for the set of supported models only."
  [search-context]
  (let [{:keys [collection
                created-at
                created-by
                last-edited-at
                last-edited-by
                models
                search-native-query
                verified
                curated?
                display-type
                is-superuser?]} search-context
        enabled-types (:enabled-transform-source-types search-context)
        feature->supported-models (feature->supported-models)
        hidden-by-visibility (into #{}
                                   (remove #(search.filter/visible-to? search-context (search.spec/search-model-spec %)))
                                   models)]
    (cond-> models
      (seq hidden-by-visibility)   (set/difference hidden-by-visibility)
      (not   is-superuser?)        (disj "transform")
      (empty? enabled-types)       (disj "transform")
      (some? collection)           (set/intersection (:collection feature->supported-models))
      (some? created-at)           (set/intersection (:created-at feature->supported-models))
      (some? created-by)           (set/intersection (:created-by feature->supported-models))
      (some? last-edited-at)       (set/intersection (:last-edited-at feature->supported-models))
      (some? last-edited-by)       (set/intersection (:last-edited-by feature->supported-models))
      (true? search-native-query)  (set/intersection (:search-native-query feature->supported-models))
      (true? verified)             (set/intersection (:verified feature->supported-models))
      (true? curated?)             (set/intersection (:curated feature->supported-models))
      (seq   display-type)         (set/intersection (:display-type feature->supported-models)))))

(mu/defn build-filters :- :map
  "Build the search filters for a model."
  [honeysql-query :- HoneySQLQuery
   model          :- SearchableModel
   search-context :- SearchContext]
  (let [{:keys [models
                archived?
                collection
                created-at
                created-by
                last-edited-at
                last-edited-by
                search-string
                search-native-query
                verified
                curated?
                ids
                display-type]} search-context]
    (cond-> honeysql-query
      (= model "transform")
      (sql.helpers/where (search.filter/transform-source-type-where-clause
                          search-context
                          (search.config/column-with-model-alias "transform" :source_type)))

      (not (str/blank? search-string))
      (sql.helpers/where (search-string-clause-for-model model search-context search-native-query))

      (some? archived?)
      (sql.helpers/where (archived-clause model archived?))

      ;; build optional filters
      (some? created-at)
      (#(build-optional-filter-query :created-at model % created-at))

      (some? created-by)
      (#(build-optional-filter-query :created-by model % created-by))

      (some? last-edited-at)
      (#(build-optional-filter-query :last-edited-at model % last-edited-at))

      (some? last-edited-by)
      (#(build-optional-filter-query :last-edited-by model % last-edited-by))

      (some? verified)
      (#(build-optional-filter-query :verified model % verified))

      (true? curated?)
      (#(build-optional-filter-query :curated model % curated?))

      (and (some? ids)
           (contains? models model))
      (#(build-optional-filter-query :id model % ids))

      (seq display-type)
      (#(build-optional-filter-query :display-type model % display-type))

      (some? collection)
      (#(build-optional-filter-query :collection model % collection))

      (= "table" model)
      (sql.helpers/where
       [:not [:= (search.config/column-with-model-alias "table" :db_id) audit/audit-db-id]]))))
