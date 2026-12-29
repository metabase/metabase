(ns metabase.search.appdb.specialization.h2
  (:require
   [clojure.math :as math]
   [clojure.string :as str]
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.db :as search.db]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defmethod specialization/table-schema :h2 [base-schema]
  (into [[:id :bigint :auto-increment :primary-key]
         [:search_terms :text]
         [:native_search_terms :text]]
        base-schema))

(defmethod specialization/post-create-statements :h2 [prefix table-name]
  (mapv
   (fn [template] (format template prefix table-name))
   ["CREATE UNIQUE INDEX %s_identity_idx ON %s (model, model_id)"]))

(defmethod specialization/batch-delete! :h2
  [conn table model ids where]
  (search.db/delete-index-batch! conn table model ids where))

(def ^:private upsert-lock (Object.))

(defmethod specialization/batch-upsert! :h2
  ([table entries] (specialization/batch-upsert! nil table entries))
  ([conn table entries]
   ;; it's in memory, let's just do it quick and dirty (HoneySQL can't speak MERGE WITH)
   ;; TODO just generate raw SQL
   (locking upsert-lock
     (when (seq entries)
       (doseq [[model model-entries] (group-by :model entries)]
         (specialization/delete-rows! conn table model (map :model_id model-entries)))
       (search.db/insert-rows! conn table entries)))))

(defn- insert-absent!
  "Insert those of `entries` whose document has no row in `table`."
  [conn table entries]
  (loop [attempts-left 3]
    (let [kept    (search.db/index-keys conn table entries nil)
          absent  (remove #(kept [(:model %) (str (:model_id %))]) entries)
          raced?  (when (seq absent)
                    (try
                      (search.db/insert-rows! conn table absent)
                      false
                      (catch Exception e
                        ;; An incremental write whose transaction held one of these keys committed after the read.
                        ;; Its row is visible now, so read again and leave it.
                        (if (and (pos? attempts-left) (sql-errors/duplicate-key? e))
                          true
                          (throw e)))))]
      (when raced?
        (recur (dec attempts-left))))))

(defmethod specialization/batch-upsert-unless-newer! :h2
  [conn table entries since]
  ;; H2 makes the conditional delete wait for a row that an uncommitted incremental write holds, then re-checks it
  ;; once committed, so a newer row survives. Every row left for these keys is newer, or arrived after the delete.
  ;; The lock keeps an autocommitted incremental write from landing between the read and the insert.
  (locking upsert-lock
    (doseq [[model model-entries] (group-by :model entries)]
      (specialization/delete-rows! conn table model (map :model_id model-entries) [:<= :updated_at since]))
    (insert-absent! conn table entries)))

(defn- wildcard-tokens [search-term]
  (->> (str/split search-term #"\s+")
       (map #(u/lower-case-en (str/trim %)))
       (remove str/blank?)
       (map funnysql.util/like-substring)))

(defmethod specialization/base-query :h2
  [active-table search-term search-ctx select-items]
  (let [search-column (if (:search-native-query search-ctx)
                        :search_index.native_search_terms
                        :search_index.search_terms)]
    (cond-> {:select select-items
             :from   [[active-table :search_index]]}
      (not (str/blank? search-term))
      (sql.helpers/where (into [:and] (for [pattern (wildcard-tokens search-term)]
                                        [:like [:lower search-column] pattern]))))))

(defmethod specialization/extra-entry-fields :h2 [entity]
  {:search_terms        (:searchable_text entity)
   :native_search_terms (str/join " " (keep entity [:searchable_text :native_query]))})

(defmethod specialization/text-score :h2 [_search-ctx]
  [:inline 1])

(defmethod specialization/view-count-percentile-query :h2
  [index-table p-value]
  ;; Since H2 doesn't support calculating percentiles, we just scale the max >_<
  ;; We take the power of the p-value to simulate a one-sided, long-tailed distribution
  {:select   [:search_index.model [[:* [:inline (math/pow p-value 10)] [:max :view_count]] :vcp]]
   :from     [[index-table :search_index]]
   :group-by [:search_index.model]})

(defmethod specialization/index-size-estimate :h2
  [table-name]
  (search.db/index-entry-count table-name))
