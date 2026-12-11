(ns metabase-enterprise.search.semantic.scoring
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.set :as set]
   [honey.sql :as sql]
   [honey.sql.helpers :as sql.helpers]
   [medley.core :as m]
   [metabase-enterprise.search.semantic.db :as semantic-search.db]
   [metabase-enterprise.search.semantic.db.datasource :as semantic.db.datasource]
   [metabase.activity-feed.core :as activity-feed]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.config :as search.config]
   [metabase.search.scoring :as search.scoring]
   [metabase.util :as u]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]))

;;
;; index-based scorers: these scorers only rely on columns in the search index in the pgvector db
;;

(defn- view-count-percentile-query
  [index-table p-value]
  (let [expr [:raw "percentile_cont(" [:lift p-value] ") WITHIN GROUP (ORDER BY view_count)"]]
    {:select   [:search_index.model [expr :vcp]]
     :from     [[(keyword index-table) :search_index]]
     :group-by [:search_index.model]
     :having   [:is-not expr nil]}))

(defn- view-count-percentiles*
  [index-table p-value]
  (into {} (for [{:keys [model vcp]}
                 ;; Get the db data-source directly rather than passing it in as an argument to this function to
                 ;; side-step potential issues with using the db as a cache key for the memoized version.
                 ;; https://github.com/metabase/metabase/pull/62086#discussion_r2272790618
                 (jdbc/execute! (semantic.db.datasource/ensure-initialized-data-source!)
                                (-> (view-count-percentile-query
                                     index-table
                                     p-value)
                                    (sql/format {:quoted true}))
                                {:builder-fn jdbc.rs/as-unqualified-lower-maps})]
             [(keyword model) vcp])))

(def ^{:private true
       :arglists '([index-table p-value])}
  view-count-percentiles
  (if config/is-prod?
    (memoize/ttl view-count-percentiles*
                 :ttl/threshold (u/hours->ms 1))
    view-count-percentiles*))

(defn- view-count-expr [index-table percentile]
  (let [views (view-count-percentiles index-table percentile)
        cases (for [[sm v] views]
                [[:= :model (name sm)] (max (or v 0) 1)])]
    (search.scoring/size :view_count (if (seq cases)
                                       (into [:case] cat cases)
                                       1))))

(def ^:private rrf-rank-exp
  (let [k 60
        keyword-weight 0.51
        semantic-weight 0.49]
    [:+
     [:* [:cast semantic-weight :float]
      [:coalesce [:/ 1.0 [:+ k :semantic_rank]] 0]]
     [:* [:cast keyword-weight :float]
      [:coalesce [:/ 1.0 [:+ k :keyword_rank]] 0]]]))

(def ^:private cosine-distance-ceiling
  "Largest possible pgvector cosine distance (`<=>`): `1 - cos(theta)` tops out at 2 for opposed vectors."
  2.0)

(defn- semantic-distance-score-expr
  "Map a cosine `distance` (pgvector `<=>`, range [0, 2]) to a [0, 1] score.
  Linear for now: distance 0 scores 1, the maximum distance of 2 scores 0."
  [distance]
  ;; TODO (Chris 2026-06-22) -- a non-linear curve might rank better than this straight-line map. Keeping it
  ;; linear for now so the score stays as transparent as possible.
  [:- [:inline 1] [:/ distance [:inline cosine-distance-ceiling]]])

(defn base-scorers
  "The default constituents of the search ranking scores."
  [index-table {:keys [search-string] :as search-ctx}]
  (if (search.scoring/no-scoring-required? search-ctx)
    {:model [:inline 1]}
    ;; NOTE: we calculate scores even if the weight is zero, so that it's easy to consider how we could affect any
    ;; given set of results. At some point, we should optimize away the irrelevant scores for any given context.
    {:rrf               rrf-rank-exp
     ;; Keyword-only hits have no vector distance; score them 0 directly rather than feeding the ceiling
     ;; distance through the linear map.
     :semantic-distance [:coalesce (semantic-distance-score-expr :semantic_distance) [:inline 0]]
     :view-count        (view-count-expr index-table search.config/view-count-scaling-percentile)
     :pinned            (search.scoring/truthy :postgres :pinned)
     :recency           (search.scoring/inverse-duration
                         :postgres
                         [:coalesce :last_viewed_at :model_updated_at]
                         [:now]
                         search.config/stale-time-in-days)
     :dashboard         (search.scoring/size :dashboardcard_count search.config/dashboard-count-ceiling)
     :model             (search.scoring/model-rank-expr search-ctx)
     :mine              (search.scoring/equal :creator_id (:current-user-id search-ctx))
     :exact             (if search-string
                          ;; normalize both sides in the database, in case it behaves differently to our helper
                          (search.scoring/equal (search.scoring/normalize-text-expr :postgres :name)
                                                (search.scoring/normalize-text-expr :postgres search-string))
                          [:inline 0])
     :prefix            (if search-string
                          ;; The prefix scorer needs a LIKE pattern built from normalized text.
                          (search.scoring/prefix (search.scoring/normalize-text-expr :postgres :name)
                                                 (search.scoring/normalize-text search-string))
                          [:inline 0])
     :library           (search.scoring/library-score-expr)
     :data-layer        (search.scoring/data-layer-score-expr search-ctx)}))

(def ^:private enterprise-scorers
  {:official-collection {:expr (search.scoring/truthy :postgres :official_collection)
                         :pred #(premium-features/has-feature? :official-collections)}
   :verified            {:expr (search.scoring/truthy :postgres :verified)
                         :pred #(premium-features/has-feature? :content-verification)}})

(defn- additional-scorers
  "Which additional scorers are active?"
  []
  (into {}
        (keep (fn [[k {:keys [expr pred]}]]
                (when (pred)
                  [k expr])))
        enterprise-scorers))

(defn semantic-scorers
  "Return the select-item expressions used to calculate the score for semantic search results."
  [index-table search-ctx]
  (merge (base-scorers index-table search-ctx)
         (additional-scorers)))

(defn with-scores
  "Add a bunch of SELECT columns for the individual and total scores, and a corresponding ORDER BY.
  Equal scores are ordered by `(model, model_id)`, which is unique in the index, so a limit cuts a tie the same
  way every time. `qry` reads the index as `search_index`, and the columns are qualified with it because the
  `:model` scorer is also an output column named `model`."
  [search-ctx scorers qry]
  (-> (search.scoring/with-scores search-ctx scorers qry)
      (sql.helpers/order-by [:total_score :desc] [:search_index.model :asc] [:search_index.model_id :asc])))

(defn all-scores
  "Score stats for each scorer"
  [weights scorers index-row]
  (search.scoring/all-scores weights scorers index-row))

(comment
  (def embedding-model ((requiring-resolve 'metabase-enterprise.search.semantic.embedding/get-configured-model)))
  (def index ((requiring-resolve 'metabase-enterprise.search.semantic.index/default-index) embedding-model))
  (def index-table (:table-name index)))

;;
;; appdb-based scorers: these scorers rely on tables in the appdb
;;

(defn- update-with-appdb-score
  [weights scorers grouped-appdb-results search-result]
  (let [id-model-key ((juxt :id :model) search-result)
        appdb-row (get grouped-appdb-results id-model-key)
        appdb-score (:total_score appdb-row 0)]
    (-> search-result
        (update :score + appdb-score)
        (update :all-scores concat (all-scores weights scorers appdb-row)))))

(defn- update-with-appdb-scores
  [weights scorers search-results appdb-scorer-results]
  (if-not (seq appdb-scorer-results)
    search-results
    (map (let [grouped-recency-results (m/index-by (juxt :id :model) appdb-scorer-results)]
           (partial update-with-appdb-score weights scorers grouped-recency-results))
         search-results)))

(def ^:private recent-views-models
  (into #{} (map name activity-feed/rv-models)))

(def ^:private appdb-scorer-models
  (-> recent-views-models
      ;; Add "transform" here because it's not a recent-views model, but should still be scored
      (conj "transform")
      (into (map name) search.scoring/bookmarked-models-and-sub-models)))

(comment
  (require '[metabase.search.spec :as search.spec])
  ;; #{"segment" "database" "action" "indexed-entity"}
  (set/difference (set search.spec/search-models) appdb-scorer-models))

(defn with-appdb-scores
  "Add app database scores to `search-results` and sort by their combined scores."
  [search-ctx appdb-scorers weights search-results]
  ;; search-results-to-score are the search-results that have models that are relevant to the appdb-scorers.
  (let [search-results-to-score (filter (comp appdb-scorer-models :model) search-results)]
    (if-not (and (seq search-results-to-score)
                 (seq appdb-scorers))
      search-results
      (->> (semantic-search.db/appdb-scored-rows (mapv #(select-keys % [:id :model]) search-results-to-score)
                                                 (select-keys search-ctx [:current-user-id :context :weights :limit-int]))
           (update-with-appdb-scores weights (keys appdb-scorers) search-results)
           (sort-by :score >)
           vec))))

(comment
  (def search-ctx {:current-user-id 3
                   :context :default})
  (def search-docs (-> (map-indexed
                        (fn [idx doc]
                          (assoc doc :score idx :all-scores []))
                        [{:id 1 :model "dataset"}
                         {:id 1 :model "dashboard"}
                         {:id 2 :model "table"}
                         {:id 2 :model "card"}
                         {:id 4 :model "indexed-entity"}
                         {:id 7 :model "card"}])
                       vec))
  (def weights (search.config/weights search-ctx))
  (def app-db-scorers (appdb-scorers search-ctx))
  (with-appdb-scores search-ctx (appdb-scorers search-ctx) weights search-docs))
