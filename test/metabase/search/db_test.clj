(ns metabase.search.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.search.db :as search.db]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.connection :as t2.connection]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- metric-query
  "A metric-style query over `venues`: one aggregation, no breakouts."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(deftest card-result-metadata-query-count-test
  (testing "reading result metadata for metrics costs the same number of queries for 2 metrics and for 6"
    (mt/with-model-cleanup [:model/Card]
      (let [metric  (dissoc (mt/card-with-metadata
                             {:type          :metric
                              :database_id   (mt/id)
                              :table_id      (mt/id :venues)
                              :dataset_query (metric-query)})
                            :entity_id)
            counted (fn [n]
                      (let [card-ids (set (t2/insert-returning-pks!
                                           :model/Card
                                           (repeatedly n #(merge (mt/with-temp-defaults :model/Card) metric))))]
                        (t2/with-call-count [call-count]
                          (let [metadata (search.db/card-result-metadata card-ids)]
                            (is (= (zipmap card-ids (repeat ["count"]))
                                   (update-vals metadata #(mapv :name %))))
                            (call-count)))))]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

(deftest ^:parallel card-result-metadata-no-cards-test
  (testing "no card ids means no query, and no `IN ()` for the app DB to choke on"
    (is (= {}
           (t2/with-call-count [call-count]
             (let [result (search.db/card-result-metadata #{})]
               (is (zero? (call-count)))
               result))))))

(def ^:private hour-millis (* 60 60 1000))

(defn- insert-index-metadata!
  "Insert a metadata row last updated `age-millis` ago by the database clock."
  [conn engine version lang-code status age-millis]
  (t2/insert! :conn conn :search_index_metadata
              {:engine     (name engine)
               :version    version
               :lang_code  lang-code
               :status     status
               :index_name (str "search_index__" (u/generate-nano-id))
               :created_at [:current-timestamp-plus-ms (- age-millis)]
               :updated_at [:current-timestamp-plus-ms (- age-millis)]}))

(defn- insert-lease!
  "Insert a rebuild lease that expires `expires-in-millis` from now by the database clock."
  [conn engine version lang-code expires-in-millis]
  (t2/insert! :conn conn :search_index_lease
              {:engine          (name engine)
               :version         version
               :lang_code       lang-code
               :owner           "node"
               :acquired_at     [:clock-timestamp :utc]
               :last_renewed_at [:clock-timestamp :utc]
               :expires_at      [:current-timestamp-plus-ms expires-in-millis :utc]}))

(defn- index-coordinates
  "The `[version lang-code]` pairs that `engine` has metadata for."
  [conn engine]
  (t2/select-fn-set (juxt :version :lang_code) :conn conn :search_index_metadata :engine (name engine)))

(deftest delete-unused-index-metadata-by-age-test
  (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine       :mutation-test
          other-engine :mutation-test-other
          coordinate   {:engine engine :version "ours" :lang-code "en"}
          old          (* 2 hour-millis)]
      (testing "nothing to delete"
        (is (= 0 (search.db/delete-unused-index-metadata! conn coordinate hour-millis))))
      (insert-index-metadata! conn engine "ours" "en" "active" old)
      (insert-index-metadata! conn engine "ours" "fr" "active" old)
      (insert-index-metadata! conn engine "stale" "en" "active" old)
      (insert-index-metadata! conn engine "stale" "en" "retired" old)
      (insert-index-metadata! conn engine "fresh" "en" "active" 0)
      ;; One recent row keeps the whole coordinate in use.
      (insert-index-metadata! conn engine "rebuilding" "en" "active" old)
      (insert-index-metadata! conn engine "rebuilding" "en" "pending" 0)
      (insert-index-metadata! conn other-engine "stale" "en" "active" old)
      (testing "every row of an unused coordinate is deleted and counted"
        (is (= 3 (search.db/delete-unused-index-metadata! conn coordinate hour-millis))))
      (testing "the given coordinate, and those used within the grace, are kept"
        (is (= #{["ours" "en"] ["fresh" "en"] ["rebuilding" "en"]}
               (index-coordinates conn engine)))
        (is (= 2 (t2/count :conn conn :search_index_metadata :engine (name engine) :version "rebuilding"))))
      (testing "another engine's rows are kept"
        (is (= #{["stale" "en"]} (index-coordinates conn other-engine)))))))

(deftest delete-unused-index-metadata-lease-test
  (testing "only an unexpired lease on the same coordinate protects unused metadata"
    (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
      (let [engine :mutation-test]
        (doseq [[version lang-code] [["leased" "en"] ["leased" "fr"] ["expired" "en"]]]
          (insert-index-metadata! conn engine version lang-code "active" (* 2 hour-millis)))
        (insert-lease! conn engine "leased" "en" 60000)
        (insert-lease! conn engine "expired" "en" -60000)
        (is (= 2 (search.db/delete-unused-index-metadata!
                  conn {:engine engine :version "ours" :lang-code "en"} hour-millis)))
        (is (= #{["leased" "en"]} (index-coordinates conn engine)))))))

(deftest delete-unused-index-metadata-uses-given-connection-test
  (testing "the rows are found and deleted on `conn`, not on the thread's current connection"
    (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
      (insert-index-metadata! conn :mutation-test "stale" "en" "active" (* 2 hour-millis))
      ;; Without the transaction as the current connection, only `conn` can see the uncommitted row.
      (binding [t2.connection/*current-connectable* nil]
        (is (= 1 (search.db/delete-unused-index-metadata!
                  conn {:engine :mutation-test :version "ours" :lang-code "en"} hour-millis)))))))

(deftest orphan-index-table-names-test
  (let [suffix       (System/nanoTime)
        orphan       (str "search_index__orphan_" suffix)
        tracked      (str "search_index__tracked_" suffix)
        other-engine (str "search_index__other_engine_" suffix)
        temp         (str "search_index__" suffix "_temp")
        unrelated    (str "search_index_unrelated_" suffix)
        legacy       "search_index_retired"
        tables       [orphan tracked other-engine temp unrelated legacy]
        drop-tables! (fn []
                       (doseq [table tables]
                         (t2/query [(str "DROP TABLE IF EXISTS " table)])))]
    ;; The legacy name is fixed, so an earlier run or an old index may have left the table behind.
    (drop-tables!)
    (try
      (doseq [table tables]
        (t2/query [(format "CREATE TABLE %s (id INT)" table)]))
      ;; Created before the transaction, since DDL would commit it on H2 and MySQL.
      (t2/with-transaction [_conn t2.connection/*current-connectable* {:rollback-only true}]
        (doseq [[engine index-name] [["appdb" tracked] ["mutation-test" other-engine]]]
          (t2/insert! :search_index_metadata
                      {:engine     engine
                       :version    "mutation-test"
                       :lang_code  "en"
                       :status     "active"
                       :index_name index-name
                       :created_at [:current-timestamp-plus-ms 0]
                       :updated_at [:current-timestamp-plus-ms 0]}))
        (testing "only current and legacy index tables without appdb metadata are orphans, and temp tables never are"
          (is (= #{orphan other-engine legacy}
                 (into #{}
                       (comp (map (comp u/lower-case-en :table_name))
                             ;; The app DB may hold orphans of its own.
                             (filter (set tables)))
                       (search.db/orphan-index-table-names))))))
      (finally
        (drop-tables!)))))

(deftest table-exists-in-the-app-database-only-test
  (when (= :mysql (mdb/db-type))
    (testing "A table of the same name in another database on the server does not count"
      (let [table-name (str "search_index__probe_" (System/nanoTime))]
        (t2/query ["CREATE DATABASE IF NOT EXISTS mb_search_other"])
        (try
          (t2/query [(format "CREATE TABLE mb_search_other.%s (id INT)" table-name)])
          (t2/with-connection [conn]
            (is (false? (search.db/table-exists? conn table-name))))
          (finally
            (t2/query ["DROP DATABASE mb_search_other"])))))))
