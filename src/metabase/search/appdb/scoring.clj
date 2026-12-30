(ns metabase.search.appdb.scoring
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as search.config]
   [metabase.search.scoring :as search.scoring]))

(defn all-scores
  "Return a lazy sequence of score contributions for an AppDB result."
  [weights scorers index-row]
  ;; Avoid retaining the serialized document alongside the decoded result.
  (let [scores (dissoc index-row :legacy_input)]
    (lazy-seq (search.scoring/all-scores weights scorers scores))))

(defn- view-count-expr [view-count-percentiles]
  (let [cases (for [[sm v] view-count-percentiles]
                [[:= :search_index.model (name sm)] (max (or v 0) 1)])]
    (search.scoring/size :view_count (if (seq cases)
                                       (into (into [:case] cat cases) [:else 1])
                                       1))))

;; MySQL's `name` column has the table's accent-insensitive `utf8mb4_unicode_ci` collation, while its text match is
;; accent-sensitive. A binary collation on the lower-cased title makes the title scorers ignore case but not accents.
;; MySQL's `LOWER` turns a final sigma into `σ`, unlike the JVM, so a Greek title ending in `Σ` misses these scores.
(defn- normalized-title-expr [column]
  (let [title (search.scoring/normalize-text-expr column)]
    (if (= :mysql (mdb/db-type))
      [:collate title "utf8mb4_bin"]
      title)))

(defn- title-score [scorer term]
  ;; The physical and display names are both searchable. Award the boost only once when both match.
  (let [raw (scorer (normalized-title-expr :search_index.name) term)]
    [:case [:= :search_index.display_name nil] raw
     :else [:greatest raw (scorer (normalized-title-expr :search_index.display_name) term)]]))

(defn- scored-at
  "The time that the recency scores of `search-ctx` count from: its `:scored-at`, else the database's current time."
  [search-ctx]
  (if-let [t (:scored-at search-ctx)]
    ;; H2 can't tell a parameter's type from its use. MySQL has no type of this name, and needs none.
    (if (= :mysql (mdb/db-type)) t [:cast t :timestamp-with-time-zone])
    [:now]))

(defn base-scorers
  "The default constituents of the search ranking scores. `view-count-percentiles` maps each model to its view-count
  percentile (see `metabase.search.db/view-count-percentile-rows`)."
  [{:keys [search-string] :as search-ctx} view-count-percentiles]
  (if (search.scoring/no-scoring-required? search-ctx)
    {:model       [:inline 1]}
    ;; NOTE: we calculate scores even if the weight is zero, so that it's easy to consider how we could affect any
    ;; given set of results. At some point, we should optimize away the irrelevant scores for any given context.
    {:text         (specialization/text-score search-ctx)
     :view-count   (view-count-expr view-count-percentiles)
     :pinned       (search.scoring/truthy :pinned)
     :bookmarked   (search.scoring/bookmark-membership-expr search-ctx)
     :recency      (search.scoring/inverse-duration [:coalesce :last_viewed_at :model_updated_at]
                                                    (scored-at search-ctx)
                                                    search.config/stale-time-in-days)
     :user-recency (search.scoring/inverse-duration
                    (search.scoring/user-recency-expr search-ctx search.scoring/joined-recency-timestamp)
                    (scored-at search-ctx) search.config/stale-time-in-days)
     :dashboard    (search.scoring/size :dashboardcard_count search.config/dashboard-count-ceiling)
     :model        (search.scoring/model-rank-expr search-ctx)
     :mine         (search.scoring/equal :search_index.creator_id (:current-user-id search-ctx))
     :exact        (if search-string
                     ;; normalize both sides in the database, in case it behaves differently to our helper
                     (title-score search.scoring/equal (search.scoring/normalize-text-expr search-string))
                     [:inline 0])
     :prefix       (if search-string
                     ;; in this case, we need to transform the string into a pattern in code, so forced to use helper
                     (title-score search.scoring/prefix (search.scoring/normalize-text search-string))
                     [:inline 0])
     :official-collection (search.scoring/official-collection-score-expr
                           search-ctx
                           (mapv #(keyword (str "search_index." (name %))) (search.scoring/official-collection-columns)))
     :data-layer   (search.scoring/data-layer-score-expr search-ctx)}))

(defenterprise scorers
  "Return the select-item expressions used to calculate the score for each search result."
  metabase-enterprise.search.scoring
  [search-ctx view-count-percentiles]
  (base-scorers search-ctx view-count-percentiles))

(defn with-scores
  "Add score columns and order by descending total score, then ascending model and textual model ID."
  [{:keys [current-user-id] :as search-ctx} scorers qry]
  (-> (search.scoring/with-scores search-ctx scorers qry)
      (cond-> (:user-recency scorers) (search.scoring/join-user-recency current-user-id))
      search.scoring/order-by-score))
