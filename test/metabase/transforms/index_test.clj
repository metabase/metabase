(ns metabase.transforms.index-test
  "End-to-end: indexes declared on a transform target reach the physical table when the transform runs, across
  re-runs and failures, for both transform kinds (SQL builds the table with a CTAS, Python with `create-table!`).
  Per-driver cases and helpers live in [[metabase.transforms.index-test-util]]. Each test persists real
  `:model/TableIndex` rows for its case, so the run reads them exactly like user-created requests."
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.indexes.reconcile :as reconcile]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- native-source
  "A SQL transform source that selects a constant."
  []
  {:type  :query
   :query (lib/native-query (mt/metadata-provider) "SELECT 1")})

(defn- native-source-on
  "A SQL transform source that selects a constant from the Database with `db-id`."
  [db-id]
  {:type  :query
   :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")})

(deftest ^:parallel fetch-table-indexes-unsupported-driver-test
  (testing "a driver that can't introspect indexes doesn't declare :index/fetch"
    (is (not (driver/database-supports? :h2 :index/fetch nil))))
  (testing "fetch-table-indexes has no safe default: its method throws for such a driver"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fetch-table-indexes is not implemented for driver :h2"
                          (driver/fetch-table-indexes :h2 nil "public" "t")))))

;; The reconcile logic that decides each request's outcome from the warehouse read is unit-tested purely in
;; metabase.indexes.reconcile-test/classify-index-outcomes-test (no warehouse, no stubbing). Here we cover the
;; write-back on real rows, and the whole create-then-verify loop against a live warehouse
;; (managed-indexes-verified-against-warehouse-after-run-test above).
(deftest ^:synchronized apply-index-outcomes!-writes-each-bucket-test
  (testing "each classified outcome is written back: status, error message, last_executed_at, and row removal"
    (mt/with-temp [:model/Transform {tid :id} {:name               (mt/random-name)
                                               :source             (native-source)
                                               :source_database_id (mt/id)
                                               :target             {:database (mt/id) :type "table"
                                                                    :schema "public" :name "t"}}
                   :model/TableIndex {succeeded-id :id} {:transform_id tid :index_name "succeeded_idx"
                                                         :status :running :error_message "stale"
                                                         :structured {:kind :btree :name "succeeded_idx"
                                                                      :columns [{:name "a"}]}}
                   :model/TableIndex {failed-id :id} {:transform_id tid :index_name "failed_idx"
                                                      :status :running
                                                      :structured {:kind :btree :name "failed_idx"
                                                                   :columns [{:name "b"}]}}
                   :model/TableIndex {kept-id :id} {:transform_id tid :index_name "kept_idx"
                                                    :status :delete-pending
                                                    :structured {:kind :btree :name "kept_idx"
                                                                 :columns [{:name "c"}]}}
                   :model/TableIndex {dropped-id :id} {:transform_id tid :index_name "dropped_idx"
                                                       :status :delete-pending
                                                       :structured {:kind :btree :name "dropped_idx"
                                                                    :columns [{:name "d"}]}}]
      (#'transforms-base.u/apply-index-outcomes! {:succeeded      [{:id succeeded-id}]
                                                  :failed         [{:id failed-id}]
                                                  :delete-pending [{:id kept-id}]
                                                  :delete-row     [{:id dropped-id}]})
      (testing "succeeded: status set, stale error cleared, execution stamped"
        (is (= :succeeded (t2/select-one-fn :status :model/TableIndex :id succeeded-id)))
        (is (nil? (t2/select-one-fn :error_message :model/TableIndex :id succeeded-id)))
        (is (some? (t2/select-one-fn :last_executed_at :model/TableIndex :id succeeded-id))))
      (testing "failed: status set with the not-found message"
        (is (= :failed (t2/select-one-fn :status :model/TableIndex :id failed-id)))
        (is (re-find #"not.*found" (t2/select-one-fn :error_message :model/TableIndex :id failed-id))))
      (testing "a still-present delete-pending row is kept and stamped"
        (is (= :delete-pending (t2/select-one-fn :status :model/TableIndex :id kept-id)))
        (is (some? (t2/select-one-fn :last_executed_at :model/TableIndex :id kept-id))))
      (testing "a vanished delete-pending row is removed, freeing its (transform, name) for re-create"
        (is (not (t2/exists? :model/TableIndex :id dropped-id)))
        (is (some? (t2/insert-returning-pk! :model/TableIndex
                                            {:transform_id tid :index_name "dropped_idx"
                                             :structured {:kind :btree :name "dropped_idx"
                                                          :columns [{:name "e"}]}})))))))

(deftest ^:synchronized ddl-failure-marks-row-failed-test
  (mt/with-temp [:model/Transform {tid :id} {:name (mt/random-name)
                                             :source (native-source)
                                             :source_database_id (mt/id)
                                             :target {:database (mt/id) :type "table" :schema "public" :name "t"}}
                 :model/TableIndex {idx-id :id} {:transform_id tid :index_name "boom_idx"
                                                 :structured {:kind :btree :name "boom_idx" :columns [{:name "x"}]}}]
    (let [transform {:id tid :target {:database (mt/id) :type "table" :schema "public" :name "t"
                                      :indexes [{:kind :btree :name "boom_idx" :columns [{:name "x"}]}]}}]
      (with-redefs [driver/supported-index-methods (fn [& _] {:btree {:lifecycle :standalone}})
                    driver/connection-spec        (fn [& _] {})
                    driver/compile-create-index   (fn [& _] "CREATE INDEX boom_idx ...")
                    driver/execute-raw-queries!   (fn [& _] (throw (ex-info "ddl boom" {})))]
        (is (thrown? Throwable
                     (#'transforms-base.u/apply-standalone-indexes!
                      {:lib/type :metadata/database :engine :postgres :id (mt/id)} (assoc (:target transform) :transform-id tid))))
        (is (= :failed (t2/select-one-fn :status :model/TableIndex :id idx-id)))
        (is (re-find #"ddl boom" (t2/select-one-fn :error_message :model/TableIndex :id idx-id)))))))

(def ^:private access-denied-message
  "A ClickHouse privilege error, as Cloud Storage's shared ClickHouse raises it for a tenant reading `system`."
  "Code: 497. DB::Exception: Not enough privileges. (ACCESS_DENIED) (version 26.6.1.2047 (official build))")

(deftest ^:synchronized unreadable-warehouse-marks-running-indexes-failed-test
  (testing "a failed warehouse read fails the requests this run started, carrying the driver's own reason"
    (mt/with-temp [:model/Database {pg-id :id} {:engine :postgres :details {}}
                   :model/Transform {tid :id} {:name (mt/random-name)
                                               :source (native-source-on pg-id)
                                               :source_database_id pg-id
                                               :target {:database pg-id :type "table" :schema "public" :name "t"}}
                   :model/TableIndex {running-id :id} {:transform_id tid :index_name "running_idx"
                                                       :status :running
                                                       :structured {:kind :btree :name "running_idx"
                                                                    :columns [{:name "a"}]}}
                   :model/TableIndex {pending-id :id} {:transform_id tid :index_name "pending_idx"
                                                       :structured {:kind :btree :name "pending_idx"
                                                                    :columns [{:name "b"}]}}]
      (with-redefs [driver/fetch-table-indexes (fn [& _] (throw (ex-info access-denied-message {})))]
        (transforms-base.u/verify-managed-indexes!
         {:id     tid
          :source (native-source-on pg-id)
          :target {:database pg-id :type "table" :schema "public" :name "t"}}))
      (testing "the running request is failed, with the driver message trimmed of its version tail"
        (is (= :failed (t2/select-one-fn :status :model/TableIndex :id running-id)))
        (is (= (str "Couldn't read the table's indexes to verify this one: "
                    (reconcile/driver-error-message :postgres (ex-info access-denied-message {})))
               (t2/select-one-fn :error_message :model/TableIndex :id running-id))))
      (testing "a request this run never started is left for the next one"
        (is (= :create-pending (t2/select-one-fn :status :model/TableIndex :id pending-id)))))))

(deftest ^:synchronized unreadable-index-catalog-not-queried-on-verify-test
  (testing "verification on a driver without :index/fetch fails the running requests without reading the warehouse"
    (mt/with-temp [:model/Database {h2-id :id} {:engine :h2 :details {}}
                   :model/Transform {tid :id} {:name (mt/random-name)
                                               :source (native-source-on h2-id)
                                               :source_database_id h2-id
                                               :target {:database h2-id :type "table" :schema "public" :name "t"}}
                   :model/TableIndex {running-id :id} {:transform_id tid :index_name "running_idx"
                                                       :status :running
                                                       :structured {:kind :btree :name "running_idx"
                                                                    :columns [{:name "a"}]}}]
      (with-redefs [driver/fetch-table-indexes (fn [& _] (throw (ex-info "catalog read" {})))]
        (transforms-base.u/verify-managed-indexes!
         {:id     tid
          :source (native-source-on h2-id)
          :target {:database h2-id :type "table" :schema "public" :name "t"}}))
      (is (= {:status        :failed
              :error_message "Index was not found on the target table after the transform ran."}
             (t2/select-one [:model/TableIndex :status :error_message] :id running-id))))))
