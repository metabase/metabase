(ns metabase.driver.connection-test
  (:require
   [clojure.test :refer :all]
   [mb.hawk.assert-exprs.approximately-equal :as =?]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.driver.connection :as driver.conn]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(comment =?/keep-me)

(deftest effective-details-default-test
  (testing "effective-details returns :details when *connection-type* is :default"
    (let [details            {:host "read-host" :port 5432}
          write-data-details {:host "write-host" :port 5432}
          database           {:lib/type           :metadata/database
                              :id                 1
                              :details            details
                              :write-data-details write-data-details}]
      (is (=? details
              (driver.conn/effective-details database))))))

(deftest effective-details-write-with-write-details-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:writable-connection}
     (let [details            {:host "read-host" :port 5432}
           write-data-details {:host "write-host" :port 5432}]
       (testing "effective-details returns write_data_details when :write-data and details exist"
         (testing "with kebab-case key (Lib metadata style)"
           (let [database {:lib/type           :metadata/database
                           :id                 1
                           :details            details
                           :write-data-details write-data-details}]
             (driver.conn/with-write-connection
               (is (=? write-data-details
                       (driver.conn/effective-details database)))))))))))

(deftest effective-details-write-with-writable-connection-basic-test
  (mt/when-ee-evailable
   (testing "Pro and Enterprise plans use write_data_details with :writable-connection-basic"
     (mt/with-premium-features #{:writable-connection-basic}
       (let [write-data-details {:host "write-host" :port 5432}
             database           {:lib/type           :metadata/database
                                 :id                 1
                                 :details            {:host "read-host" :port 5432}
                                 :write-data-details write-data-details}]
         (driver.conn/with-write-connection
           (is (=? write-data-details
                   (driver.conn/effective-details database)))))))))

(deftest effective-details-write-fallback-test
  (mt/with-premium-features #{:writable-connection}
    (let [details {:host "read-host" :port 5432}]
      (testing "effective-details falls back to :details when :write-data but no write details"
        (let [database {:lib/type :metadata/database
                        :id 1
                        :details details
                        :write-data-details nil}]
          (driver.conn/with-write-connection
            (is (=? details
                    (driver.conn/effective-details database)))))
        (testing "also when :write_data_details key is missing entirely"
          (let [database {:lib/type :metadata/database
                          :id 1
                          :details details}]
            (driver.conn/with-write-connection
              (is (=? details
                      (driver.conn/effective-details database))))))))))

(deftest effective-details-write-without-feature-test
  (testing "without :writable-connection feature, with-write-connection falls back to main connection details"
    (mt/with-premium-features #{}
      (let [details            {:host "read-host" :port 5432}
            write-data-details {:host "write-host" :port 5432}
            database           {:lib/type           :metadata/database
                                :id                 1
                                :details            details
                                :write-data-details write-data-details}]
        (driver.conn/with-write-connection
          (is (=? details
                  (driver.conn/effective-details database))))))))

(deftest effective-details-refuses-database-instance-test
  (testing "effective-details takes only the Lib metadata of a Database, so a Database instance fails fast"
    (is (thrown? clojure.lang.ExceptionInfo
                 (driver.conn/effective-details (t2/select-one :model/Database :id (mt/id)))))))

(deftest connection-telemetry-info-test
  (testing "connection-telemetry-info describes the current connection context as prose, for logging only"
    (is (= "the default connection" (driver.conn/connection-telemetry-info)))
    (driver.conn/with-write-connection
      (is (= "the write-data connection" (driver.conn/connection-telemetry-info))))
    (driver.conn/with-admin-connection
      (is (= "the admin connection" (driver.conn/connection-telemetry-info))))
    (driver.conn/with-transform-connection
      (is (= "the transform connection" (driver.conn/connection-telemetry-info))))))

(deftest effective-details-default-with-admin-details-test
  (testing "effective-details returns :details when *connection-type* is :default, even when :admin-details present"
    (let [details       {:host "read-host" :port 5432}
          admin-details {:host "admin-host" :port 5432 :user "root"}
          database      {:lib/type      :metadata/database
                         :id            1
                         :details       details
                         :admin-details admin-details}]
      (is (=? details
              (driver.conn/effective-details database))))))

(deftest effective-details-admin-with-admin-details-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:workspaces}
     (let [details       {:host "read-host" :port 5432}
           admin-details {:host "admin-host" :port 5432 :user "root"}]
       (testing "effective-details returns admin_details when :admin and details exist"
         (testing "with kebab-case key (Lib metadata style)"
           (let [database {:lib/type      :metadata/database
                           :id            1
                           :details       details
                           :admin-details admin-details}]
             (driver.conn/with-admin-connection
               (is (=? admin-details
                       (driver.conn/effective-details database)))))))))))

(deftest effective-details-admin-fallback-test
  (mt/with-premium-features #{:workspaces}
    (let [details {:host "read-host" :port 5432}]
      (testing "effective-details falls back to :details when :admin but no admin details"
        (let [database {:lib/type      :metadata/database
                        :id            1
                        :details       details
                        :admin-details nil}]
          (driver.conn/with-admin-connection
            (is (=? details
                    (driver.conn/effective-details database)))))
        (testing "also when :admin_details key is missing entirely"
          (let [database {:lib/type :metadata/database
                          :id       1
                          :details  details}]
            (driver.conn/with-admin-connection
              (is (=? details
                      (driver.conn/effective-details database))))))))))

(deftest effective-details-admin-without-feature-test
  (testing "without :workspaces feature, with-admin-connection falls back to main connection details"
    (mt/with-premium-features #{}
      (let [details       {:host "read-host" :port 5432}
            admin-details {:host "admin-host" :port 5432 :user "root"}
            database      {:lib/type      :metadata/database
                           :id            1
                           :details       details
                           :admin-details admin-details}]
        (driver.conn/with-admin-connection
          (is (=? details
                  (driver.conn/effective-details database))))))))

(deftest connection-pool-type-admin-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:workspaces}
     (let [details       {:host "read-host"}
           admin-details {:host "admin-host"}
           configured    {:lib/type :metadata/database :id 1
                          :details details :admin-details admin-details}
           unconfigured  {:lib/type :metadata/database :id 1 :details details}]
       (testing "returns :admin when both requested and configured"
         (driver.conn/with-admin-connection
           (is (= :admin (driver.conn/connection-pool-type (driver.conn/effective-details configured))))))
       (testing "returns :default when requested but not configured (avoids duplicate pool)"
         (driver.conn/with-admin-connection
           (is (= :default (driver.conn/connection-pool-type (driver.conn/effective-details unconfigured))))))
       (testing "returns :default when not requested even if configured"
         (is (= :default (driver.conn/connection-pool-type (driver.conn/effective-details configured)))))))))

(deftest type-resolved-metric-admin-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:workspaces}
     (testing "type-resolved counter increments when admin-details are genuinely used"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type      :metadata/database
                         :id            1
                         :details       {:host "read-host" :port 5432}
                         :admin-details {:host "admin-host"}}]
           (driver.conn/with-admin-connection
             (driver.conn/effective-details database))
           (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "admin"}))))))
     (testing "type-resolved counter does NOT increment on fallback (no admin-details)"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type :metadata/database
                         :id       1
                         :details  {:host "read-host" :port 5432}}]
           (driver.conn/with-admin-connection
             (driver.conn/effective-details database))
           (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "admin"}))))))
     (testing "type-resolved counter does NOT increment inside without-resolution-telemetry"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type      :metadata/database
                         :id            1
                         :details       {:host "read-host" :port 5432}
                         :admin-details {:host "admin-host"}}]
           (driver.conn/without-resolution-telemetry
            (driver.conn/with-admin-connection
              (is (=? {:host "admin-host" :port 5432}
                      (driver.conn/effective-details database)))))
           (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "admin"})))))))))

(deftest effective-details-write-data-merge-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:writable-connection}
     (testing "the write-data details are merged only in a write connection"
       (let [database {:lib/type           :metadata/database
                       :id                 1
                       :details            {:host "host" :user "admin"}
                       :write-data-details {:user "writer"}}]
         (is (=? {:host "host" :user "admin"}
                 (driver.conn/effective-details database)))
         (driver.conn/with-write-connection
           (is (=? {:host "host" :user "writer"}
                   (driver.conn/effective-details database)))))))))

(deftest type-resolved-metric-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:writable-connection}
     (testing "type-resolved counter increments when write-data-details are genuinely used"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type           :metadata/database
                         :id                 1
                         :details            {:host "read-host" :port 5432}
                         :write-data-details {:host "write-host"}}]
           (driver.conn/with-write-connection
             (driver.conn/effective-details database))
           (is (prometheus-test/approx= 1 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "write-data"}))))))
     (testing "type-resolved counter does NOT increment on fallback (no write-data-details)"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type :metadata/database
                         :id       1
                         :details  {:host "read-host" :port 5432}}]
           (driver.conn/with-write-connection
             (driver.conn/effective-details database))
           (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "write-data"}))))))
     (testing "type-resolved counter does NOT increment for default connection type"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type           :metadata/database
                         :id                 1
                         :details            {:host "read-host" :port 5432}
                         :write-data-details {:host "write-host"}}]
           (driver.conn/effective-details database)
           (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "write-data"}))))))
     (testing "type-resolved counter does NOT increment inside without-resolution-telemetry"
       (mt/with-prometheus-system! [_ system]
         (let [database {:lib/type           :metadata/database
                         :id                 1
                         :details            {:host "read-host" :port 5432}
                         :write-data-details {:host "write-host"}}]
           (driver.conn/without-resolution-telemetry
            (driver.conn/with-write-connection
              (is (=? {:host "write-host" :port 5432}
                      (driver.conn/effective-details database)))))
           (is (prometheus-test/approx= 0 (mt/metric-value system :metabase-db-connection/type-resolved
                                                           {:connection-type "write-data"})))))))))

(deftest write-connections-only-in-default-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (testing "default worktree writes"
        (is (= :written (driver.conn/with-write-connection :written)))
        (is (= :written (driver.conn/with-transform-connection :written))))
      (mdb/with-worktree-scope worktree-id
        (testing "worktree is refused write and transform connections"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only transform runs can write to a database"
                                (driver.conn/with-write-connection :written)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only transform runs can write to a database"
                                (driver.conn/with-transform-connection :written))))))))
