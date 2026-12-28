(ns metabase.search.appdb.completion-test
  "Tests of the recorded completion time of the active app-db search index."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.core :as appdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- with-completion-index
  ([f]
   (with-completion-index :completion-test f))
  ([table f]
   (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
     (let [{:keys [coordinate table] :as rebuild} (search.index/rebuild-context table)]
       (mt/with-temp [:model/SearchIndexMetadata _ {:engine     (:engine coordinate)
                                                    :index_name (name table)
                                                    :lang_code  (:lang-code coordinate)
                                                    :status     :active
                                                    :version    (:version coordinate)}]
         (f rebuild))))))

(defn- do-with-mysql-time-zone
  "Call `thunk` with the session time zone of `conn` set to `time-zone` on MySQL and MariaDB."
  [^Connection conn time-zone thunk]
  (if (= :mysql (mdb/db-type))
    (with-open [statement (.createStatement conn)]
      (.execute statement "SET @original_time_zone = @@session.time_zone")
      (try
        (.execute statement (format "SET time_zone = '%s'" time-zone))
        (thunk)
        (finally
          (.execute statement "SET time_zone = @original_time_zone"))))
    (thunk)))

(deftest completion-time-is-read-as-utc-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (t2/with-connection [conn]
        (do-with-mysql-time-zone
         conn "+05:00"
         (fn []
           (search.db/record-active-completion! conn rebuild)
           (is (< (abs (t/time-between (search.db/active-index-completion coordinate) (t/instant) :seconds)) 60))))))))

(deftest wrong-destination-cannot-complete-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer active"
                            (search.index/complete-rebuild! (assoc rebuild :table :another-table))))
      (is (nil? (search.db/active-index-completion coordinate)))
      (search.index/complete-rebuild! rebuild)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer active"
                            (search.index/invalidate-completion! (assoc rebuild :table :another-table))))
      (is (some? (search.db/active-index-completion coordinate))))))

(deftest completion-rolls-back-with-transaction-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"rollback"
                            (t2/with-transaction [conn]
                              (is (= 1 (search.db/record-active-completion! conn rebuild)))
                              (throw (ex-info "rollback" {})))))
      (is (nil? (search.db/active-index-completion coordinate))))))

(deftest empty-rebuild-still-reports-test
  (search.tu/with-temp-index-table
    (is (= {} (search.index/index-docs! :search/updating [])))))

(deftest failed-in-place-population-invalidates-and-retries-on-init-test
  (let [table (keyword (str "completion_test_" (random-uuid)))]
    ;; H2 DDL implicitly commits, so keep it outside with-temp's rollback-only transaction.
    (t2/query {:create-table table, :with-columns [[:id :integer]]})
    (try
      (with-completion-index table
        (fn [{:keys [coordinate] :as rebuild}]
          (t2/insert! table {:id 1})
          (search.index/complete-rebuild! rebuild)
          (let [attempts (atom 0)]
            (mt/with-dynamic-fn-redefs [search.index/active-table (constantly table)
                                        search.index/delete-obsolete-tables! (constantly nil)
                                        search.index/ensure-ready! (constantly false)
                                        search.index/when-index-created (constantly (t/offset-date-time))
                                        appdb/populate-index! (fn [& _]
                                                                (when (= 1 (swap! attempts inc))
                                                                  (t2/insert! table {:id 2})
                                                                  (throw (ex-info "population failed" {})))
                                                                (t2/insert! table {:id 3})
                                                                {})]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"population failed"
                                    (search.engine/reindex! :search.engine/appdb {:in-place? true})))
              (is (nil? (search.db/active-index-completion coordinate)))
              (is (= #{2} (t2/select-fn-set :id table)))
              (is (= {} (search.engine/init! :search.engine/appdb {})))
              (is (= #{3} (t2/select-fn-set :id table)) "recovery deletes the stale row before completing")
              (is (some? (search.db/active-index-completion coordinate)))
              (is (nil? (search.engine/init! :search.engine/appdb {})) "completed reuse does not populate again")
              (is (= 2 @attempts))))))
      (finally
        (t2/query {:drop-table [table]})))))
