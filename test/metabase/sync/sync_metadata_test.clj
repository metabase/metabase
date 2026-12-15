(ns metabase.sync.sync-metadata-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fields :as sync-fields]
   [metabase.sync.sync-metadata.fks :as sync-fks]
   [metabase.sync.sync-metadata.metabase-metadata :as metabase-metadata]
   [metabase.sync.sync-metadata.sync-timezone :as sync-tz]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.test.sync :refer [sync-survives-crash?! cache-normal-sync-steps-fixture]]
   [toucan2.core :as t2])
  (:import
   (org.apache.logging.log4j ThreadContext)))

(set! *warn-on-reflection* true)

(use-fixtures :once #'cache-normal-sync-steps-fixture)

(deftest survive-metadata-errors
  (testing "Make sure we survive metadata sync failing"
    (sync-survives-crash?! metabase-metadata/sync-metabase-metadata!)))

(deftest survive-tz-errors
  (testing "Make sure we survive metadataDB timezone sync failing"
    (sync-survives-crash?! sync-tz/sync-timezone!)))

(deftest survive-fields-errors
  (testing "Make sure we survive field sync failing"
    (sync-survives-crash?! sync-fields/sync-and-update!)))

(deftest survive-table-errors
  (testing "Make sure we survive table sync failing"
    (sync-survives-crash?! sync-tables/create-tables!)
    (sync-survives-crash?! sync-tables/retire-tables!)
    (sync-survives-crash?! sync-tables/update-tables-metadata-if-needed!)))

(deftest survive-fk-errors
  (testing "Make sure we survive FK sync failing"
    (sync-survives-crash?! sync-fks/mark-fks!)))

(deftest metadata-fetch-failure-aborts-initial-sync-test
  (testing "When fetching DB metadata throws (e.g. Athena lacking glue:GetDatabases, GHY-3534),"
    (testing "the initial sync status is marked aborted instead of left stuck at \"incomplete\""
      (mt/with-temp [:model/Database db {:initial_sync_status "incomplete"}]
        (mt/with-dynamic-fn-redefs [fetch-metadata/db-metadata (fn [_] (throw (ex-info "boom" {})))]
          (is (thrown? Throwable
                       (#'sync-metadata/sync-db-metadata!* (driver.u/lib-database (:id db))))))
        (is (= "aborted"
               (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))
        (testing "and the message of the error is recorded as the cause (GHY-3856)"
          (is (= "boom"
                 (t2/select-one-fn :initial_sync_error :model/Database :id (:id db)))))))))

(deftest field-sync-failure-aborts-initial-sync-test
  (testing "When an essential sync step fails non-transiently mid-initial-sync (e.g. MariaDB <10.2 whose"
    (testing "information_schema lacks generation_expression, so describe-fields throws, GHY-3943),"
      (testing "the initial sync status is marked aborted instead of falsely reporting \"complete\""
        (mt/with-temp-copy-of-db
          (t2/update! :model/Database :id (mt/id) {:initial_sync_status "incomplete"})
          (mt/with-dynamic-fn-redefs [fetch-metadata/fields-metadata
                                      (fn [& _]
                                        (throw (doto (java.sql.SQLSyntaxErrorException.
                                                      "Unknown column 'generation_expression' in 'field list'")
                                                 (.setStackTrace (into-array StackTraceElement [])))))]
            (#'sync-metadata/sync-db-metadata!* (driver.u/lib-database (mt/id))))
          (is (= "aborted"
                 (t2/select-one-fn :initial_sync_status :model/Database :id (mt/id))))
          (testing "and the step's own error message is recorded as the cause, not a schema-validation error (GHY-3856)"
            (is (= "Unknown column 'generation_expression' in 'field list'"
                   (t2/select-one-fn :initial_sync_error :model/Database :id (mt/id))))))))))

(deftest completed-sync-clears-initial-sync-error-test
  (testing "GHY-3856: a sync that completes after an aborted one clears the recorded cause, so the UI shows no stale error"
    (mt/with-temp-copy-of-db
      (t2/update! :model/Database :id (mt/id) {:initial_sync_status "aborted"
                                               :initial_sync_error  "boom"})
      (#'sync-metadata/sync-db-metadata!* (driver.u/lib-database (mt/id)))
      (is (= {:initial_sync_status "complete", :initial_sync_error nil}
             (t2/select-one [:model/Database :initial_sync_status :initial_sync_error] :id (mt/id)))))))

(deftest transient-db-metadata-failure-is-logged-test
  (testing "an unreachable warehouse logs a WARN even when the caller drops the exception (e.g. POST /api/notify/db)"
    (mt/with-dynamic-fn-redefs [fetch-metadata/db-metadata
                                (fn [_database]
                                  (throw (java.sql.SQLException.
                                          "Connections could not be acquired from the underlying database!"
                                          (com.mchange.v2.resourcepool.CannotAcquireResourceException. "x"))))]
      (mt/with-log-messages-for-level [messages [metabase.sync.sync-metadata :warn]]
        (is (thrown? Throwable (sync-metadata/sync-db-metadata! (mt/id))))
        (is (=? [{:level :warn, :message #"Could not fetch metadata for .*Connections could not be acquired.*"}]
                (messages)))))))

(deftest sync-table-metadata-log-context-test
  (testing "sync-table-metadata! runs with the database of the table in the log context"
    (let [seen (atom nil)]
      (mt/with-dynamic-fn-redefs [sync-fields/sync-fields-for-table!
                                  (fn [& _]
                                    (reset! seen (select-keys (ThreadContext/getImmutableContext)
                                                              ["mb-db-id" "mb-db-name"]))
                                    (throw (ex-info "stop here" {})))]
        (is (thrown-with-msg? Exception #"stop here"
                              (sync-metadata/sync-table-metadata! (t2/select-one :model/Table :id (mt/id :venues))))))
      (is (= {"mb-db-id" (str (mt/id)), "mb-db-name" (:name (mt/db))} @seen)))))
