(ns metabase.search.task.search-index-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.task.search-index :as task]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

;; TODO this is coupled to appdb engines at the moment
(defn- index-size []
  (t2/count (search.index/active-table)))

(deftest index!-test
  (search.tu/with-temp-index-table
    ;; TODO this is coupled to appdb engines at the moment
    (t2/query (sql.helpers/drop-table (search.index/active-table)))
    (testing "It can recreate the index from scratch"
      ;; May return falsey if there is nothing to index.
      (is (task/init!))
      (is (pos? (index-size))))
    (testing "It will reuse an existing index"
      (is (not (task/init!))))))

(deftest reindex!-test
  (search.tu/with-temp-index-table
    ;; TODO this is coupled to appdb engines at the moment
    (t2/query (sql.helpers/drop-table (search.index/active-table)))
    (testing "It can recreate the index from scratch"
      (is (search/reindex! {:async? false}))
      (let [initial-size (index-size)
            table-name (search.index/active-table)]
        (is (pos? initial-size))
        (t2/delete! table-name :id (t2/select-one-pk table-name))
        (is (= (dec initial-size) (index-size)))
        (testing "It can cycle the index gracefully"
          (is (search/reindex! {:async? false}))
          (is (= initial-size (index-size))))))))

(deftest index-lock-survives-ddl-test
  (when (#{:mysql :postgres} (mdb/db-type))
    (search.tu/with-temp-index-table
      (let [table     (keyword (str "search_lock_probe_" (random-uuid)))
            holding   (promise)
            release   (promise)
            attempted (promise)
            entered   (promise)
            holder    (future
                        (#'task/do-with-index-lock
                         (fn []
                           (t2/query {:create-table [table], :with-columns [[:id :integer]]})
                           (deliver holding true)
                           (deref release 10000 :timeout))))]
        (try
          (is (true? (deref holding 10000 :timeout)))
          (let [contender (future
                            (deliver attempted true)
                            (#'task/do-with-index-lock #(deliver entered true)))]
            (try
              (is (true? (deref attempted 5000 :timeout)))
              (is (= :blocked (deref entered 500 :blocked)))
              (deliver release true)
              (is (true? (deref entered 5000 :timeout)))
              (is (not= :timeout (deref contender 5000 :timeout)))
              (finally
                (future-cancel contender))))
          (finally
            (deliver release true)
            (deref holder 5000 :timeout)
            (future-cancel holder)
            (t2/query {:drop-table [:if-exists table]})))))))

(def ^:private search-index-lock-waiters-where
  "Other sessions of this database whose search index statement, started at or after the parameter, waits on a lock."
  "WHERE datname = current_database() AND pid <> pg_backend_pid()
     AND wait_event_type = 'Lock' AND query ILIKE '%search_index%' AND query_start >= ?")

(defn- app-db-now []
  (:now (first (jdbc/query {:datasource (mdb/data-source)} ["SELECT now() AS now"]))))

(defn- search-index-lock-waiters [since]
  (jdbc/query {:datasource (mdb/data-source)}
              [(str "SELECT pid FROM pg_stat_activity " search-index-lock-waiters-where) since]))

(defn- cancel-search-index-lock-waiters!
  "End a deadlock between search index writers that began at or after `since`, so that it does not outlive a
  failing test."
  [since]
  (jdbc/query {:datasource (mdb/data-source)}
              [(str "SELECT pg_cancel_backend(pid) FROM pg_stat_activity " search-index-lock-waiters-where) since]))

(defn- pending-index-ids []
  ;; `select-pks-set` returns nil, not an empty set, when no row matches
  (set (t2/select-pks-set :model/SearchIndexMetadata :status :pending)))

(defn- outcome
  "What the future `f` returned, `::timeout` if it has not finished, or what it threw."
  [f]
  (try
    (deref f 20000 ::timeout)
    (catch Throwable e
      e)))

(deftest ^:synchronized re-init-during-a-reindex-job-test
  ;; Needs the real index metadata, so no `with-temp-index-table`: it mocks the tables and skips the metadata writes.
  (when (= :postgres (mdb/db-type))
    (testing "POST /api/search/re-init during a reindex job: both finish, and the index still rotates afterwards"
      ;; The job pauses just before it activates its new index, holding a pending index row it created. The re-init
      ;; then resets the index while holding the index slot lock. While the job kept that row uncommitted in its lock
      ;; transaction, the reset's own pending row waited for the job, and the job waited for the slot lock.
      @(search/reindex! {:async? false})
      (let [started-at    (app-db-now)
            pending-ids   (pending-index-ids)
            job-thread    (promise)
            at-activation (promise)
            release       (promise)
            activate!     (mt/original-fn #'search.index/activate-table!)]
        (mt/with-dynamic-fn-redefs [search.index/activate-table! (fn []
                                                                   (when (= (Thread/currentThread) (deref job-thread 0 nil))
                                                                     (deliver at-activation true)
                                                                     (deref release 30000 :timeout))
                                                                   (activate!))]
          (let [job (future
                      (deliver job-thread (Thread/currentThread))
                      (#'task/do-with-index-lock #(search/reindex! {:async? false})))]
            (is (true? (deref at-activation 60000 :timeout)))
            (is (some? (#'search.index/pending-table)) "the job is about to activate a pending index it created")
            (let [re-init (future (mt/user-http-request :crowberto :post 200 "search/re-init"))]
              (try
                ;; let the re-init go as far as it can: it finishes, or it waits on a lock
                (loop [tries 0]
                  (when (and (< tries 200) (not (realized? re-init)) (empty? (search-index-lock-waiters started-at)))
                    (Thread/sleep 100)
                    (recur (inc tries))))
                (deliver release true)
                (let [job-result     (outcome job)
                      re-init-result (outcome re-init)]
                  (is (not= ::timeout job-result) "the reindex job finished")
                  (is (not (instance? Throwable job-result)) (str "the reindex job threw: " (ex-message job-result)))
                  (is (not= ::timeout re-init-result) "the re-init finished")
                  (is (not (instance? Throwable re-init-result)) (str "the re-init threw: " (ex-message re-init-result)))
                  (when-not (some #{::timeout} [job-result re-init-result])
                    (let [active (search.index/active-table)]
                      @(search/reindex! {:async? false})
                      (is (not= active (search.index/active-table)) "a later reindex activates a new index"))))
                (finally
                  (deliver release true)
                  (when-not (and (realized? job) (realized? re-init))
                    ;; A deadlock. Ending it leaves a pending index row whose table is gone, which would block the
                    ;; index from rotating in later tests, so drop the pending rows this test created.
                    (cancel-search-index-lock-waiters! started-at)
                    (outcome job)
                    (outcome re-init)
                    (when-let [new-ids (not-empty (remove pending-ids (pending-index-ids)))]
                      (t2/delete! :model/SearchIndexMetadata :id [:in new-ids]))
                    (search/reset-tracking!)))))))))))
