(ns metabase.search.appdb.specializations.mysql-test
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.scoring :as appdb.scoring]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.appdb.specialization.mysql :as search.mysql]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.scoring :as search.scoring]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection)
   (org.mariadb.jdbc MariaDbConnection)
   (org.mariadb.jdbc.util Options)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))
(use-fixtures :each (fn [thunk] (when (= :mysql (mdb/db-type)) (thunk))))

(defn- index-documents! [documents]
  (specialization/batch-upsert! (search.index/active-table)
                                (map (comp #'search.index/document->entry #'search.ingestion/->document)
                                     documents)))

(deftest mysql-index-lifecycle-test
  (is (search.engine/supported-engine? :search.engine/appdb))
  (search.index/with-temp-index-table
    (let [table     (search.index/active-table)
          long-text (apply str (repeat 20000 "🦉"))]
      (index-documents! [{:model       "card"
                          :id          1
                          :name        "Orders"
                          :description long-text}
                         {:model "card", :id 2, :name "Revenue"}])
      (is (= 2 (search.db/index-entry-count table)))
      (is (str/includes? (:search_terms (search.db/index-row table "card" "1")) long-text))
      (index-documents! [{:model "card", :id 1, :name "Renamed orders"}])
      (is (= 2 (search.db/index-entry-count table)))
      (is (= "Renamed orders" (:name (search.db/index-row table "card" "1"))))
      (specialization/delete-rows! table "card" ["1"])
      (is (= 1 (search.db/index-entry-count table))))))

(deftest delete-during-index-creation-test
  (search.index/with-temp-index-table
    (let [table (search.index/active-table)]
      (index-documents! [{:model "card", :id 1, :name "Orders"}
                         {:model "card", :id 2, :name "Revenue"}])
      ;; Another node can discover the table between CREATE TABLE and CREATE UNIQUE INDEX.
      (t2/query [(format "DROP INDEX %1$s_identity_idx ON %1$s" (name table))])
      (mt/with-partition-size 1
        (t2/with-call-count [call-count]
          (is (= 2 (specialization/delete-rows! table "card" [1 2])))
          (is (= 4 (call-count)) "Each batch tries the identity index and retries once without the hint"))))))

(deftest delete-concurrent-insert-test
  (search.index/with-temp-index-table
    (let [table     (search.index/active-table)
          inserted  (promise)
          unrelated (promise)
          commit    (promise)
          writer    (future
                      (t2/with-transaction [_]
                        (index-documents! [{:model "card", :id 1, :name "Orders"}])
                        (deliver inserted true)
                        (deref commit 15000 ::timeout)))]
      (try
        (is (true? (deref inserted 5000 false)))
        (let [deletion (future
                         (deliver unrelated (specialization/delete-rows! table "card" [2]))
                         (specialization/delete-rows! table "card" [1]))]
          (is (= 0 (deref unrelated 5000 ::timeout)))
          (is (= ::blocked (deref deletion 200 ::blocked)))
          (deliver commit true)
          (is (= 1 (deref deletion 5000 ::timeout))))
        (finally
          (deliver commit true)
          (is (true? (deref writer 5000 false))))))))

(deftest view-count-percentiles-test
  (search.index/with-temp-index-table
    (index-documents! [{:model      "card"
                        :id         1
                        :name       "A"
                        :view_count 0}
                       {:model      "card"
                        :id         2
                        :name       "B"
                        :view_count 10}
                       {:model      "card"
                        :id         3
                        :name       "C"
                        :view_count 30}
                       {:model "card", :id 4, :name "D"}
                       {:model      "dashboard"
                        :id         1
                        :name       "E"
                        :view_count 8}])
    (doseq [[percentile expected] [[0 0] [0.25 5] [0.5 10] [0.75 20] [1 30]]]
      (is (= {"card" (double expected), "dashboard" 8.0}
             (into {} (map (juxt :model (comp double :vcp)))
                   (search.db/view-count-percentile-rows (search.index/active-table) percentile)))))))

(defn- matching-ids
  ([query] (matching-ids query false))
  ([query native?]
   (into #{} (map (comp parse-long :model_id))
         (search.db/search-index-rows (search.index/active-table) query native? [:model_id]))))

(deftest boolean-query-semantics-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Revenue by region"}
                       {:model       "card"
                        :id          2
                        :name        "Revenue forecast"
                        :description "Regional breakdown"}
                       {:model "card", :id 3, :name "Customer refunds"}
                       {:model "card", :id 4, :name "Test revenue by region"}])
    (doseq [[query expected] [[nil #{1
                                     2
                                     3
                                     4}]
                              ["" #{1
                                    2
                                    3
                                    4}]
                              ["revenue region" #{1 2 4}]
                              ["revenue and region" #{1 2 4}]
                              ["revenue -test" #{1 2}]
                              ["-test" #{1 2 3}]
                              ["refunds OR revenue region" #{1
                                                             2
                                                             3
                                                             4}]
                              ["\"revenue forecast\"" #{2}]
                              ;; Both engines concatenate the title and searchable text, which includes the title.
                              ["\"forecast revenue\"" #{2}]
                              ["\"revenue fore" #{2}]
                              ["rev region" #{}]
                              ["venue" #{}]
                              ["+revenue" #{1 2 4}]
                              ["revenue*" #{1 2 4}]
                              ["\"" #{}]]]
      (testing (pr-str query)
        (is (= expected (matching-ids query)))))))

(deftest native-query-matching-test
  (search.index/with-temp-index-table
    (index-documents! [{:model        "card"
                        :id           1
                        :name         "Orders"
                        :native_query "SELECT secret_column FROM orders"}
                       {:model       "card"
                        :id          2
                        :name        "Orders"
                        :description "secret_column"}])
    (is (= #{2} (matching-ids "orders secret_column")))
    (is (= #{1 2} (matching-ids "orders secret_column" true)))))

(deftest title-weight-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Revenue forecast"}
                       {:model       "card"
                        :id          2
                        :name        "Overview"
                        :description "Revenue forecast"}
                       {:model "card", :id 3, :name "Unrelated"}])
    (let [query {:search-string "revenue"}
          rows  (t2/query (assoc (specialization/base-query (search.index/active-table) "revenue" query
                                                            [:model_id [(specialization/text-score query) :score]])
                                 :order-by [[:score :desc]]))]
      (is (= ["1" "2"] (mapv :model_id rows)))
      (is (pos? (:score (first rows)))))))

(deftest text-score-range-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Monthly revenue by region summary"}
                       {:model "card", :id 2, :name "Report", :description "monthly revenue by region"}])
    (doseq [search-string ["revenue" "monthly revenue region" "monthly revenue reg"]]
      (testing search-string
        (let [query  {:search-string search-string}
              scores (into {} (map (juxt :model_id (comp double :score)))
                           (t2/query (specialization/base-query (search.index/active-table) search-string query
                                                                [:model_id [(specialization/text-score query) :score]])))]
          (is (== 1 (scores "1")))
          (is (< 0 (scores "2") 1)))))))

(deftest literal-stopwords-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "The Office"}
                       {:model "card", :id 2, :name "Office supplies"}])
    (is (= #{1} (matching-ids "the office")))))

(deftest accent-sensitive-matching-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Café sales"}
                       {:model "card", :id 2, :name "CAFE sales"}])
    (is (= #{2} (matching-ids "cafe")))
    (is (= #{1} (matching-ids "CAFÉ")))))

(deftest underscore-word-separator-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "User ID"}])
    (is (= #{1} (matching-ids "user_id")))
    (is (= #{1} (matching-ids "\"user id\"")))))

(deftest punctuation-term-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Profit and Loss 2024"}
                       {:model "card", :id 2, :name "Revenue"}])
    (doseq [[query expected] [["profit & loss" #{1}]
                              ["\"profit & loss\"" #{}]
                              ["-_" #{}]
                              ["&" #{}]
                              ["reven -" #{2}]
                              ["& or revenue" #{2}]]]
      (testing (pr-str query)
        (is (= expected (matching-ids query)))))))

(deftest devanagari-matching-test
  ;; Combining marks, such as vowel signs and the virama, belong to the word on both the indexed and regex paths.
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "मासिक हिन्दी रिपोर्ट"}
                       {:model "card", :id 2, :name "Revenue"}])
    (doseq [in-transaction? [false true]
            [query expected] [["हिन्दी" #{1}]
                              ["हिन" #{1}]
                              ["\"हिन्दी रिपोर्ट\"" #{1}]
                              ["हि रिपोर्ट" #{}]
                              ["रिपोर्ट हि" #{1}]
                              ["-हिन्दी" #{2}]]]
      (testing (str (pr-str query) (when in-transaction? " in a transaction"))
        (is (= expected (if in-transaction?
                          (t2/with-transaction [_conn] (matching-ids query))
                          (matching-ids query))))))))

(deftest reads-own-index-writes-test
  (search.index/with-temp-index-table
    (t2/with-transaction [_conn]
      (index-documents! [{:model "card", :id 1, :name "Revenue forecast"}])
      (is (= #{1} (matching-ids "revenue")))
      (index-documents! [{:model "card", :id 1, :name "Updated forecast"}])
      (is (= #{} (matching-ids "revenue")))
      (is (= #{1} (matching-ids "updated"))))))

(deftest user-recency-score-test
  (search.index/with-temp-index-table
    (mt/with-temp [:model/User {user-id :id} {}
                   :model/RecentViews _ {:model "card", :model_id 123, :user_id user-id}]
      (index-documents! [{:model "card", :id 123, :name "Recent card"}])
      (let [context {:current-user-id user-id}
            rows    (t2/query {:select [:search_index.model_id
                                        [(search.scoring/user-recency-expr context) :viewed_at]
                                        [(search.scoring/inverse-duration
                                          (search.scoring/user-recency-expr context) [:now] 30)
                                         :score]]
                               :from   [[(search.index/active-table) :search_index]]})]
        (is (some? (:viewed_at (first rows))))
        (is (< 0.99 (:score (first rows))))))))

(deftest long-word-prefix-test
  (search.index/with-temp-index-table
    (let [long-word (apply str (repeat 100 "a"))]
      (index-documents! [{:model "card", :id 1, :name long-word}
                         {:model "card", :id 2, :name "aaaashort"}
                         {:model       "card"
                          :id          3
                          :name        "Overview"
                          :description long-word}
                         {:model        "card"
                          :id           4
                          :name         "Overview"
                          :native_query long-word}])
      (doseq [prefix-length [3 4 83 84 85]]
        (let [prefix   (subs long-word 0 prefix-length)
              expected (cond-> #{1 3} (= prefix-length 3) (conj 2) (= prefix-length 4) (conj 2))]
          (testing (str "prefix length " prefix-length)
            (is (= expected (matching-ids prefix)))
            (is (= (conj expected 4) (matching-ids prefix true))))))
      (testing "completion does not broaden a non-final exact word"
        (is (empty? (matching-ids "aaaa overview"))))
      (testing "exclusions also see prefixes of long words"
        (is (= #{4} (matching-ids "overview -aaaa")))))))

(deftest all-null-view-counts-test
  (search.index/with-temp-index-table
    (index-documents! [{:model "card", :id 1, :name "Unviewed"}])
    (is (empty? (search.db/view-count-percentile-rows (search.index/active-table) 0.99)))))

(deftest upserted-documents-stay-searchable-test
  (doseq [rewrite? [false true]]
    (testing (str "with the driver option rewriteBatchedStatements " rewrite?)
      (search.index/with-temp-index-table
        (t2/with-connection [^Connection conn]
          (let [documents         (fn [title ids]
                                    (for [id ids] {:model "card", :id id, :name (str title " " id)}))
                ^Options options  (.get (doto (.getDeclaredField MariaDbConnection "options") (.setAccessible true))
                                        (.unwrap conn MariaDbConnection))
                original-rewrite? (.-rewriteBatchedStatements options)]
            (index-documents! (documents "Before" [2 4]))
            (try
              (set! (.-rewriteBatchedStatements options) (boolean rewrite?))
              (index-documents! (documents "After" [1 2 3 4 5]))
              (finally
                (set! (.-rewriteBatchedStatements options) original-rewrite?)))
            (is (= #{1 2 3 4 5} (matching-ids "After")))
            (is (= #{} (matching-ids "Before")))))))))

(deftest concurrent-upserts-test
  (testing "a writer waiting for a document's row does not stop the writer that holds it from adding documents"
    (search.index/with-temp-index-table
      (let [locked  (promise)
            proceed (promise)
            holder  (future
                      (t2/with-transaction [_]
                        (index-documents! [{:model "card", :id 1, :name "Holder"}])
                        (deliver locked true)
                        (deref proceed 15000 ::timeout)
                        (index-documents! [{:model "card", :id 2, :name "Holder"}])))]
        (try
          (is (true? (deref locked 5000 false)))
          (let [waiter (future (index-documents! [{:model "card", :id 1, :name "Waiter"}]))]
            (is (= ::blocked (deref waiter 200 ::blocked)))
            (deliver proceed true)
            (is (nil? (deref holder 5000 ::timeout)))
            (is (nil? (deref waiter 5000 ::timeout))))
          (is (= #{1} (matching-ids "Waiter")))
          (is (= #{2} (matching-ids "Holder")))
          (finally
            (deliver proceed true)))))))

(deftest upsert-batch-size-test
  (testing "a JDBC batch is no larger than the group of statements the driver sends at a time"
    (let [batch-size (atom nil)]
      (mt/with-dynamic-fn-redefs [next.jdbc/execute-batch! (fn [_conn _sql _params opts]
                                                             (reset! batch-size (:batch-size opts)))]
        (search.index/with-temp-index-table
          (index-documents! [{:model "card", :id 1, :name "Orders"}])))
      (is (<= 1 @batch-size (.-useBatchMultiSendNumber (Options.)))))))

(deftest upsert-clears-columns-other-documents-set-test
  (search.index/with-temp-index-table
    (let [table (search.index/active-table)
          entry (fn [id] (#'search.index/document->entry
                          (#'search.ingestion/->document {:model "card", :id id, :name "Orders"})))]
      (specialization/batch-upsert! table [(assoc (entry 1) :view_count 7) (assoc (entry 2) :view_count 7)])
      (specialization/batch-upsert! table [(assoc (entry 1) :view_count 8) (dissoc (entry 2) :view_count)])
      (is (= [8 nil] (map #(:view_count (search.db/index-row table "card" %)) ["1" "2"]))))))

(deftest failed-upsert-leaves-nothing-written-test
  (search.index/with-temp-index-table
    (is (thrown? Exception (index-documents! [{:model "card", :id 1, :name "Orders"}
                                              {:model "card", :id (apply str (repeat 65 "2")), :name "Longer than the column"}])))
    (is (= 0 (search.db/index-entry-count (search.index/active-table))))))

(deftest write-order-test
  (testing "documents are written in key order, across batches too"
    (let [entries      (for [model ["card" "dashboard"], id ["1" "10" "2"]]
                         {:model model, :model_id id})
          written      (atom [])
          ;; Other tests cache the server's own limit, and must not be left with this one.
          clear-limit! #(memoize/memo-clear! @#'search.mysql/max-allowed-packet)]
      (clear-limit!)
      (try
        ;; A budget of 20 bytes splits these entries into several batches.
        (mt/with-dynamic-fn-redefs [search.db/mysql-max-allowed-packet (constantly 80)
                                    search.db/mysql-batch-upsert!      (fn [_table batch]
                                                                         (swap! written conj batch))]
          (specialization/batch-upsert! :unused (reverse entries))
          (is (< 1 (count @written)))
          (is (= entries (apply concat @written))))
        (finally
          (clear-limit!))))))

(deftest empty-upsert-test
  (mt/with-dynamic-fn-redefs [t2/query (fn [& _] (throw (ex-info "Unexpected query" {})))]
    (is (nil? (specialization/batch-upsert! :unused [])))))

(deftest fulltext-stopwords-restored-after-failure-test
  (doseq [initial [0 1]]
    (let [enabled? (atom (pos? initial))]
      (mt/with-dynamic-fn-redefs
        [search.db/mysql-fulltext-options (constantly {:stopwords initial})
         search.db/set-mysql-fulltext-stopwords! #(reset! enabled? %)
         search.db/create-search-index-table! (fn [_]
                                                (is (false? @enabled?))
                                                (throw (ex-info "Index creation failed" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Index creation failed"
                              (search.index/create-table! :unused))))
      (is (= (pos? initial) @enabled?)))))

(deftest fulltext-stopwords-restored-after-success-test
  (doseq [initial [0 1]]
    (let [enabled? (atom (pos? initial))]
      (mt/with-dynamic-fn-redefs
        [search.db/mysql-fulltext-options (constantly {:stopwords initial})
         search.db/set-mysql-fulltext-stopwords! #(reset! enabled? %)
         search.db/create-search-index-table! (fn [_] (is (false? @enabled?)))]
        (search.index/create-table! :unused))
      (is (= (pos? initial) @enabled?)))))

(deftest missing-model-percentile-test
  (search.index/with-temp-index-table
    (index-documents! [{:model      "card"
                        :id         1
                        :name       "Viewed"
                        :view_count 5}])
    (is (== 1 (:score (t2/query-one
                       {:select [[(#'appdb.scoring/view-count-expr {:dashboard 10}) :score]]
                        :from   [[(search.index/active-table) :search_index]]}))))))

(deftest explicit-innodb-engine-test
  (t2/with-connection [_conn]
    (let [original (:engine (t2/query-one {:select [[[:system-variable :default_storage_engine] :engine]]}))
          table    (keyword (str "fts_probe_" (str/replace (str (random-uuid)) "-" "")))]
      (try
        (t2/query ["SET SESSION default_storage_engine = MyISAM"])
        (search.db/create-search-index-table! table)
        (is (= "InnoDB" (:engine (search.db/mysql-table-statistics (name table)))))
        (finally
          (try
            (search.db/drop-search-index-table-if-exists! table)
            (finally
              (t2/query ["SET SESSION default_storage_engine = ?" original]))))))))

(deftest index-size-uses-statistics-test
  (search.index/with-temp-index-table
    (index-documents! (for [id (range 1 11)] {:model "card", :id id, :name "Orders"}))
    (specialization/analyze-table! (search.index/active-table))
    (mt/with-dynamic-fn-redefs [search.db/index-entry-count (fn [& _] (throw (ex-info "Unexpected count" {})))]
      (is (= 10 (specialization/index-size-estimate (search.index/active-table)))))))

(deftest analyze-preserves-caller-transaction-test
  (t2/with-transaction [_conn]
    (mt/with-dynamic-fn-redefs
      [search.db/analyze-mysql-search-index-table! (fn [& _] (throw (ex-info "Unexpected implicit commit" {})))]
      (is (nil? (specialization/analyze-table! :unused))))))

(deftest missing-table-statistics-test
  (is (nil? (specialization/index-size-estimate :search_index_missing_statistics_probe))))

(deftest boolean-columns-use-bit-test
  (search.index/with-temp-index-table
    (let [columns ["archived" "curated" "is_published" "official_collection" "pinned" "verified"]
          rows    (t2/query {:select [:column_name :data_type]
                             :from   [:information_schema.columns]
                             :where  [:and
                                      [:= :table_schema [:database]]
                                      [:= :table_name (name (search.index/active-table))]
                                      [:in :column_name columns]]})]
      (is (= (zipmap columns (repeat "bit")) (into {} (map (juxt :column_name :data_type)) rows))))))

(deftest default-collation-matches-app-db-test
  (search.index/with-temp-index-table
    (is (= "utf8mb4_unicode_ci"
           (:table_collation (search.db/mysql-table-statistics (name (search.index/active-table))))))))
