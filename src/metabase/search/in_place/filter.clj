(ns ^{:deprecated "0.67.0"} metabase.search.in-place.filter
  "Build in-place search predicates for each searchable model.
  Every search applies the archive predicate.
  Optional filters restrict results to models that implement them."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [honey.sql.helpers :as sql.helpers]
   [metabase.audit-app.core :as audit]
   [metabase.collections.curation :as collections.curation]
   [metabase.collections.models.collection :as collection]
   [metabase.premium-features.core :as premium-features]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.search.config :as search.config :refer [SearchableModel SearchContext]]
   [metabase.search.filter :as search.filter]
   [metabase.search.in-place.search-model :as search-model]
   [metabase.search.in-place.util :as search.util]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.spec :as search.spec]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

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
(defn- creator-filter-clause
  [model creator-ids]
  (if (= 1 (count creator-ids))
    [:= (search.config/column-with-model-alias model :creator_id) (first creator-ids)]
    [:in (search.config/column-with-model-alias model :creator_id) creator-ids]))

(doseq [model ["card" "dataset" "metric" "dashboard" "action" "document" "measure" "segment" "exploration"]]
  (defmethod build-optional-filter-query [:creator-id model]
    [_filter model query creator-ids]
    (sql.helpers/where query (creator-filter-clause model creator-ids))))

(doseq [model ["card" "dataset" "metric" "dashboard" "action" "data-app"]]
  (defmethod build-optional-filter-query [:id model]
    [_filter model query ids]
    (sql.helpers/where query [:in (search.config/column-with-model-alias model :id) ids])))

;; Verified filters

(defn- verified-filter-applies?
  "Whether the verified filter selects verified items: with the content verification feature, while verification is
  one of the official signals that count."
  []
  (and (premium-features/has-feature? :content-verification)
       (contains? (collections.curation/official-signals) :verified)))

(defmethod build-optional-filter-query [:verified "card"]
  [_filter model query verified]
  (assert (true? verified) "filter for non-verified cards is not supported")
  (if (verified-filter-applies?)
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
  (if (verified-filter-applies?)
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
;; In-place search reads curation signals directly from the app DB.

(defn- library-root-filter
  "Matches an item whose collection is a Library root or is under one."
  []
  [:exists
   ^:allow-subquery {:select [1]
                     :from   [[(t2/table-name :model/Collection) :library_root]]
                     :where  [:and
                              [:= :library_root.location "/"]
                              [:in :library_root.type (sort collection/library-collection-types)]
                              [:or
                               [:= :collection.id :library_root.id]
                               [:like :collection.location [:concat "/" :library_root.id "/%"]]]]}])

(defn- curated-card-like-query
  "Build the curated OR clause for a card-like `model` (`item-type` is the moderation_review type)."
  [model item-type query]
  (let [counted         (collections.curation/official-signals)
        verified?       (and (counted :verified) (premium-features/has-feature? :content-verification))
        official?       (and (counted :official_collection) (premium-features/has-feature? :official-collections))
        remote-synced?  (and (counted :is_remote_synced) (premium-features/has-feature? :remote-sync))
        library?        (premium-features/has-feature? :library)
        ;; The card and dashboard query builders join the containing collection as `:collection`.
        or-clauses      (cond-> []
                          verified?
                          (conj [:= :cur_mr.status "verified"])
                          official?
                          (conj [:= :collection.authority_level "official"])
                          remote-synced?
                          (conj [:= :collection.is_remote_synced true])
                          library?
                          (conj (library-root-filter)))]
    (-> query
        (cond-> verified?
          (sql.helpers/left-join [(t2/table-name :model/ModerationReview) :cur_mr]
                                 [:and
                                  [:= :cur_mr.moderated_item_id (search.config/column-with-model-alias model :id)]
                                  [:= :cur_mr.moderated_item_type item-type]
                                  [:= :cur_mr.most_recent true]]))
        (sql.helpers/where (if (seq or-clauses) (into [:or] or-clauses) false-clause))
        ;; Indexed search excludes cards saved inside a Document.
        (cond-> (#{"card" "dataset" "metric"} model)
          (sql.helpers/where [:= (search.config/column-with-model-alias model :document_id) nil])))))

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

(doseq [model ["measure" "segment"]]
  (defmethod build-optional-filter-query [:curated model]
    [_filter _model query curated?]
    (assert (true? curated?) "filter for non-curated content is not supported")
    ;; The parent table's publication must be under an actual Library root, as in indexed search.
    (sql.helpers/where query (if (premium-features/has-feature? :library)
                               [:and
                                [:= :table_settings.is_published true]
                                [:exists
                                 ^:allow-subquery {:select [1]
                                                   :from   [[(t2/table-name :model/Collection) :collection]]
                                                   :where  [:and
                                                            [:= :collection.id :table_settings.collection_id]
                                                            (library-root-filter)]}]]
                               false-clause))))

;; Created at filters

(doseq [model ["collection" "database" "table" "dashboard" "card" "dataset" "metric" "action" "document"
               "transform" "measure" "exploration" "data-app"]]
  (defmethod build-optional-filter-query [:created-at model]
    [_filter model query created-at]
    (sql.helpers/where query (search.filter/date-range-filter-clause
                              (search.config/column-with-model-alias model :created_at)
                              created-at))))

;; Last edited by filter

(defn- joined-with-table?
  "Whether `query` has a `join-type` join with `table`, compared as the join clause is written."
  [query join-type table]
  (->> (get query join-type) (partition 2) (map first) (some #(= % table)) boolean))

;; We won't need this post-legacy as it defines the joins à la carte.
(doseq [model ["dashboard" "card" "dataset" "metric"]]
  (defmethod build-optional-filter-query [:last-editor-id model]
    [_filter model query editor-ids]
    (cond-> query
      ;; both last-editor-id and last-edited-at join with revision, so we should be careful not to join twice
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
      ;; both last-editor-id and last-edited-at join with revision, so we should be careful not to join twice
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
      (sql.helpers/where (search.filter/date-range-filter-clause :rev.timestamp last-edited-at)))))

;; TODO: once we record revision for actions, we should update this to use the same approach with dashboard/card
(defmethod build-optional-filter-query [:last-edited-at "action"]
  [_filter model query last-edited-at]
  (sql.helpers/where query (search.filter/date-range-filter-clause
                            (search.config/column-with-model-alias model :updated_at)
                            last-edited-at)))

;; Display types filter
(doseq [model ["card" "dataset" "metric"]]
  (defmethod build-optional-filter-query [:display-type model]
    [_filter model query display-types]
    (sql.helpers/where query [:in (search.config/column-with-model-alias model :display) display-types])))

;; Collection filter - filters by collection and all descendants
(doseq [model ["card" "dataset" "metric" "dashboard" "collection" "document" "exploration"]]
  (defmethod build-optional-filter-query [:collection-id model]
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

(defmethod build-optional-filter-query [:collection-id "table"]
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
  (defmethod build-optional-filter-query [:collection-id model]
    [_filter _model query _collection-id]
    ;; These models don't have collection_id, so they never match
    (sql.helpers/where query false-clause)))

(defn- supported-filter-models
  "The in-place models that implement each optional filter."
  []
  (-> (merge
       ;; models support search-native-query if there are additional columns to search when the `search-native-query`
       ;; argument is true
       {:native-query (->> (dissoc (methods search-model/searchable-columns) :default)
                           (filter (fn [[model f]]
                                     (seq (set/difference (set (f model true)) (set (f model false))))))
                           (map first)
                           set)}
       (->> (dissoc (methods build-optional-filter-query) :default)
            keys
            (reduce (fn [acc [filter model]]
                      (update acc filter set/union #{model}))
                    {})))
      (update :collection-id disj "database" "measure" "segment")
      (update :collection-id conj "indexed-entity")))

;; ------------------------------------------------------------------------------------------------;;
;;                                        Public functions                                         ;;
;; ------------------------------------------------------------------------------------------------;;

(defn search-context->applicable-models
  "Restrict in-place models to those supporting the requested registry filters."
  [search-context]
  (let [supported (supported-filter-models)
        values    (dissoc (search.filter/filter-values search-context) :archived :database-id)
        models    (into #{} (filter #(search.filter/visible-to? search-context (search.spec/search-model-spec %)))
                        (:models search-context))
        models    (if (and (:is-superuser? search-context) (seq (:enabled-transform-source-types search-context)))
                    models
                    (disj models "transform"))]
    (reduce (fn [models k] (set/intersection models (get supported k #{}))) models (keys values))))

(mu/defn build-filters :- :map
  "Build the search filters for a model."
  [honeysql-query :- HoneySQLQuery
   model :- SearchableModel
   search-context :- SearchContext]
  (let [{:keys [archived? search-string search-native-query]} search-context
        query (cond-> honeysql-query
                (= model "transform")
                (sql.helpers/where (search.filter/transform-source-type-where-clause
                                    search-context (search.config/column-with-model-alias model :source_type)))
                (not (str/blank? search-string))
                (sql.helpers/where (search-string-clause-for-model model search-context search-native-query))
                (some? archived?)
                (sql.helpers/where (archived-clause model archived?))
                (= "table" model)
                (sql.helpers/where
                 [:not [:= (search.config/column-with-model-alias "table" :db_id)
                        audit/audit-db-id]]))]
    (reduce-kv (fn [query k value] (build-optional-filter-query k model query value))
               query
               (dissoc (:filters search-context) :database-id))))
