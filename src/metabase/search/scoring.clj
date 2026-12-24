(ns metabase.search.scoring
  (:require
   [clojure.string :as str]
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.collections.curation :as collections.curation]
   [metabase.collections.models.collection :as collection]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.config :as search.config]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(def ^:private seconds-in-a-day 86400)

(defn truthy
  "An SQL expression that scores a nullable boolean column as 0 or 1.
  The optional database type selects the integer cast."
  ([column] (truthy (mdb/db-type) column))
  ([db-type column]
   [:coalesce [:cast column (if (= :mysql db-type) :signed :integer)] [:inline 0]]))

(defn equal
  "Prefer it when it matches a specific (non-null) value"
  [column value]
  [:coalesce [:case [:= column value] [:inline 1] :else [:inline 0]] [:inline 0]])

(defn prefix
  "Prefer it when the given value is a completion of a specific (non-null) value"
  [column value]
  [:coalesce [:case [:like column (funnysql.util/like-prefix value)] [:inline 1] :else [:inline 0]] [:inline 0]])

(defn normalize-text-expr
  "Wrap a string column/value SQL expr with the normalization the text scorers compare on:
  lower-case, replace commas with spaces, collapse whitespace runs to one space, trim.
  The database type selects the regexp_replace dialect.
  PostgreSQL requires the 'g' flag; H2 and MySQL replace all by default."
  ([expr] (normalize-text-expr (mdb/db-type) expr))
  ([db-type expr]
   ;; Replace commas with a space, not nothing, so `a,b` doesn't collapse into `ab`.
   (let [stripped [:replace [:lower expr] "," " "]
         collapsed (case db-type
                     :postgres [:regexp_replace stripped "\\s+" " " "g"]
                     (:h2 :mysql) [:regexp_replace stripped "\\s+" " "])]
     [:trim collapsed])))

(defn normalize-text
  "Clojure analogue of `normalize-text-expr`, for callers that must normalize a search string in code (the
  :prefix scorer builds a LIKE pattern). Keep in lock-step with the SQL version."
  [s]
  (-> (u/lower-case-en s) (str/replace "," " ") (str/replace #"\s+" " ") str/trim))

(defn size
  "Prefer items whose value is larger, up to some saturation point. Items beyond that point are equivalent."
  [column ceiling]
  [:least
   [:inline 1]
   [:/
    [:coalesce column [:inline 0]]
    ;; protect against div / 0
    [:greatest
     [:inline 1]
     (if (number? ceiling)
       [:inline (double ceiling)]
       [:cast ceiling :float])]]])

(defn inverse-duration
  "Score an item based on the duration between two dates, where less is better."
  ([from-column to-column ceiling-in-days]
   (inverse-duration (mdb/db-type) from-column to-column ceiling-in-days))
  ([db-type from-column to-column ceiling-in-days]
   (let [ceiling [:inline ceiling-in-days]]
     [:/
      [:greatest
       [:- ceiling
        [:/
         ;; Use seconds for granularity in the fraction.
         (if (= :mysql db-type)
           [:coalesce
            [[:timestampdiff :second from-column to-column]]
            [:* ceiling (double seconds-in-a-day)]]
           [[:extract :epoch [:- to-column from-column]]])
         [:inline (double seconds-in-a-day)]]]
       [:inline 0]]
      ceiling])))

(defn- cast-to-text
  [column]
  (if (= :mysql (mdb/db-type))
    ;; A cast takes the connection's collation, which the server's defaults can set to something other than the
    ;; `utf8mb4_unicode_ci` of the index columns it is compared with, such as MariaDB's `utf8mb4_general_ci`.
    [:collate [:cast column :char] "utf8mb4_unicode_ci"]
    [:cast column :text]))

(def ^:private recent-view-model
  [:case
   [:= :search_index.model "dataset"] "card"
   [:= :search_index.model "metric"] "card"
   :else :search_index.model])

(defn- last-viewed-at [timestamp-expr]
  ;; Transforms have no recent views. Score them as if viewed yesterday.
  [:case
   [:= :search_index.model "transform"] [:date-add [:now] -1 :day]
   :else timestamp-expr])

(def ^:private recent-view-join :user_recency)
(def ^:private recent-view-column :viewed_at)

(def joined-recency-timestamp
  "The latest-view column supplied by [[join-user-recency]]."
  (u/qualified-key recent-view-join recent-view-column))

(defn user-recency-expr
  "Expression for the current user's latest view, or yesterday for transforms.
  Supply [[joined-recency-timestamp]] instead of the correlated lookup when the query uses [[join-user-recency]]."
  ([{:keys [current-user-id]}]
   (let [views (t2/table-name :model/RecentViews)]
     ^:allow-subquery
     {:select [[(last-viewed-at [:max (u/qualified-key views :timestamp)]) :last_viewed_at]]
      :from   [views]
      :where  [:and
               [:= (u/qualified-key views :user_id) current-user-id]
               [:= (cast-to-text (u/qualified-key views :model_id)) :search_index.model_id]
               [:= (u/qualified-key views :model) recent-view-model]]}))
  ([_search-ctx timestamp-expr]
   (last-viewed-at timestamp-expr)))

(defn join-user-recency
  "Join each candidate to its latest view by `user-id`, across view contexts.
  Read the timestamp with [[joined-recency-timestamp]]."
  [query user-id]
  (sql.helpers/left-join
   query
   [^:allow-subquery
    {:select   [:model [(cast-to-text :model_id) :model_id] [[:max :timestamp] recent-view-column]]
     :from     [(t2/table-name :model/RecentViews)]
     :where    [:= :user_id user-id]
     :group-by [:model :model_id]}
    recent-view-join]
   [:and
    [:= (u/qualified-key recent-view-join :model_id) :search_index.model_id]
    [:= (u/qualified-key recent-view-join :model) recent-view-model]]))

(defn official-collection-columns
  "The index columns that rank a result higher for its collection: `official_collection` with the official collections
  feature, and `is_remote_synced` with the remote sync feature, each while it is one of the official signals that
  count."
  []
  (let [counted (collections.curation/official-signals)]
    (cond-> []
      (and (counted :official_collection) (premium-features/has-feature? :official-collections))
      (conj :official_collection)

      (and (counted :is_remote_synced) (premium-features/has-feature? :remote-sync))
      (conj :is_remote_synced))))

(mu/defn verified-counts? :- :boolean
  "Whether verification is one of the official signals that count."
  []
  (contains? (collections.curation/official-signals) :verified))

(defn library-collection-type?
  "Whether `collection-type`, the `type` of a Collection, puts it in the Library."
  [collection-type]
  (contains? collection/library-collection-types collection-type))

(defn- in-library-expr
  "Whether an index row is in the Library, by the `:root_collection_type` that ingestion sets from its path."
  []
  (into [:or]
        (for [t (sort collection/library-collection-types)]
          [:= :root_collection_type t])))

(defn official-collection-score-expr
  "Score expression for `search-ctx`: the `:official-collection/library` weight (0 when unset) in the Library, else the
  `:official-collection/official` weight (1 when unset) when any of `columns` is true, else 0."
  [search-ctx columns]
  (let [tier-weight (fn [tier unset] (or (search.config/scorer-param search-ctx :official-collection tier) unset))]
    (-> [:case (in-library-expr) [:inline (tier-weight :library 0)]]
        (cond-> (seq columns) (conj (into [:or] columns) [:inline (tier-weight :official 1)]))
        (conj :else [:inline 0]))))

(defn data-layer-score-expr
  "Score expression: per-tier weight when `:data_layer` is `final`/`internal`/`hidden`, else 0.
  Per-tier weights are read from `:data-layer/*` keys via [[search.config/scorer-param]]."
  [search-ctx]
  (let [tier-weight #(or (search.config/scorer-param search-ctx :data-layer %) 0)]
    [:case
     [:= :data_layer "final"]    [:inline (tier-weight :final)]
     [:= :data_layer "internal"] [:inline (tier-weight :internal)]
     [:= :data_layer "hidden"]   [:inline (tier-weight :hidden)]
     :else                                 [:inline 0]]))

(defn model-rank-expr
  "Score an item based on its :model type."
  [search-ctx]
  (let [search-order search.config/models-search-order
        n            (double (count search-order))
        cases        (map-indexed (fn [i sm]
                                    [[:= :search_index.model sm]
                                     (or (search.config/scorer-param search-ctx :model sm)
                                         [:inline (/ (- n i) n)])])
                                  search-order)]
    (-> (into [:case] cat (concat cases))
        ;; if you're not listed, get a very poor score
        (into [:else [:inline 0.01]]))))

;; TODO move these to the spec definitions
(def ^:private bookmark-models
  {:card        :model/CardBookmark
   :collection  :model/CollectionBookmark
   :dashboard   :model/DashboardBookmark
   :document    :model/DocumentBookmark
   :exploration :model/ExplorationBookmark})

(def ^:private bookmarked-models (sort (keys bookmark-models)))

(def ^:private bookmarked-sub-models {:card [:card :metric :dataset]})

(def bookmarked-models-and-sub-models
  "Set that is the union of all bookmarked-models and bookmarked-sub-models"
  (into (set bookmarked-models) cat (vals bookmarked-sub-models)))

(def bookmark-score-expr
  "Score an item based on whether it has been bookmarked."
  (let [match-clause (fn [model]
                       (let [m (name model)]
                         [[:and
                           (if-let [sms (bookmarked-sub-models model)]
                             [:in :search_index.model (mapv name sms)]
                             [:= :search_index.model m])
                           [:!= nil (keyword (str m "_bookmark." m "_id"))]]
                          [:inline 1]]))]
    (into [:case] (concat (mapcat match-clause bookmarked-models) [:else [:inline 0]]))))

(defn bookmark-membership-expr
  "Score membership in the current user's bookmarks, restricted to the requested models."
  [{:keys [current-user-id models]}]
  (let [requested-models (some-> models seq set)
        cases            (for [model bookmarked-models
                               :let  [model-names (mapv name (get bookmarked-sub-models model [model]))
                                      table       (t2/table-name (bookmark-models model))]
                               :when (or (nil? requested-models) (some requested-models model-names))]
                           [[:and
                             [:in :search_index.model model-names]
                             [:in :search_index.model_id
                              ^:allow-subquery
                              {:select [[(cast-to-text (u/qualified-key table (str (name model) "_id"))) :model_id]]
                               :from   [table]
                               :where  [:= (u/qualified-key table :user_id) current-user-id]}]]
                            [:inline 1]])]
    (if (seq cases)
      (into (into [:case] cat cases) [:else [:inline 0]])
      [:inline 0])))

(defn- bookmark-join [model user-id]
  (let [model-name (name model)
        alias      (keyword (str model-name "_bookmark"))]
    [[(t2/table-name (bookmark-models model)) alias]
     [:and
      (if-let [sms (bookmarked-sub-models model)]
        [:in :search_index.model (mapv name sms)]
        [:= :search_index.model model-name])
      [:= (u/qualified-key alias :user_id) user-id]
      [:= :search_index.model_id (cast-to-text (u/qualified-key alias (str model-name "_id")))]]]))

(defn join-bookmarks
  "Add join clause to bookmark tables for :bookmarked scorer."
  [qry user-id]
  (apply sql.helpers/left-join qry (mapcat #(bookmark-join % user-id) bookmarked-models)))

(defn sum-columns
  "Sum the columns in `column-names`."
  [column-names]
  (if (seq column-names)
    (reduce (fn [expr col] [:+ expr col])
            (first column-names)
            (rest column-names))
    [:inline 1]))

(defn weighted-score
  "Multiply a score by its weight."
  [search-ctx [column-alias expr]]
  [:* [:inline (search.config/weight search-ctx column-alias)] expr])

(defn select-items
  "Select expressions for each scorer, plus a :total_score that is the weighted sum of the `scorers`."
  [search-ctx scorers]
  (concat
   (for [[column-alias expr] scorers]
     [expr column-alias])
   [[(sum-columns (map (partial weighted-score search-ctx) scorers))
     :total_score]]))

(defn with-scores
  "Add a bunch of SELECT columns for the individual and total scores."
  [search-ctx scorers qry]
  (apply sql.helpers/select qry (select-items search-ctx scorers)))

(defn order-by-score
  "Order `qry` by descending `:total_score`, then ascending model and model ID. `(model, model_id)` is unique in the
  index, so a limit cuts a tie the same way every time. The columns are qualified with `search_index` because the
  `:model` scorer is also an output column named `model`."
  [qry]
  (sql.helpers/order-by qry [:total_score :desc] [:search_index.model :asc] [:search_index.model_id :asc]))

(defn all-scores
  "Scoring stats for each `index-row`."
  [weights scorers index-row]
  (mapv (fn [k]
          (let [score  (or (get index-row k) 0)
                weight (or (weights k) 0)]
            {:score        score
             :name         k
             :weight       weight
             :contribution (* weight score)}))
        scorers))

(defn no-scoring-required?
  "Scoring is unnecessary when we are not returning any results, e.g. counting potential results"
  [{:keys [limit-int]}]
  (and limit-int (zero? limit-int)))
