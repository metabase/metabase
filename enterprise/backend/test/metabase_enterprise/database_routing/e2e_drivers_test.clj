(ns ^:mb/driver-tests metabase-enterprise.database-routing.e2e-drivers-test
  "The tests from [[metabase-enterprise.database-routing.e2e-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.database-routing.e2e-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.database-routing.e2e-drivers-test]}
                                                            metabase.test.data/query          {:namespaces [metabase-enterprise.database-routing.e2e-drivers-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing]]
   [clojurewerkz.quartzite.conversion :as qc]
   [metabase-enterprise.database-routing.e2e-test :as e2e-test]
   [metabase-enterprise.test :as met]
   [metabase.driver :as driver]
   [metabase.sync.core :as sync]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [toucan2.core :as t2]))

;; the test requires both datasets share a hash (for the name qualifier)
;; this is because the qp when routing a db does not map to the routed table (it reuses metadata of original)
;; the end result is the compiled query would retain the routed sha_* qualifier rather than the hash of the original.
;; using :hash-key now forces the hash key used to sha to be shared between the two datasets.

(defn- router-dataset [driver]
  (let [dataset (mt/dataset-definition (e2e-test/router-dataset-name driver)
                                       [["t"
                                         [{:field-name "f", :base-type :type/Text}]
                                         [["original-foo"]
                                          ["original-bar"]]]])]
    (assoc dataset :hash-key dataset)))

(defn- routed-dataset [driver]
  (let [router (router-dataset driver)
        dataset (mt/dataset-definition (e2e-test/routed-dataset-name driver)
                                       [["t"
                                         [{:field-name "f", :base-type :type/Text}]
                                         [["routed-foo"]
                                          ["routed-bar"]]]])]
    (assoc dataset :hash-key (:hash-key router))))

(deftest db-routing-e2e-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:database-routing]})
    (mt/with-premium-features #{:database-routing}
      ;; Router: a normal synced DB that owns the Table/Field rows (matches prod + the H2 `with-routing-setup!`).
      (mt/dataset (router-dataset driver/*driver*)
        (let [router (mt/db)]
          (t2/update! :model/Database :id (u/the-id router)
                      {:details (merge (:details router)
                                       (e2e-test/router-dataset-details driver/*driver*))})
          (let [router (t2/select-one :model/Database :id (u/the-id router))]
            (sync/sync-database! (:id router) {:scan :schema})
            ;; Load the physical routed warehouse only for its connection-details + name; discard the normal
            ;; `:model/Database` row `mt/dataset` registers. The destination is inserted prod-shaped below.
            (let [[routed-name routed-details]
                  (binding [tx/*use-routing-details* true]
                    (mt/dataset (routed-dataset driver/*driver*)
                      (let [routed (mt/db)]
                        [(:name routed)
                         (merge (:details routed)
                                (e2e-test/routed-dataset-details driver/*driver*))])))]
              ;; Not synced — routing compiles against the router's metadata, not the destination's.
              (mt/with-temp [:model/Database _routed {:engine             driver/*driver*
                                                      :name               routed-name
                                                      :details            routed-details
                                                      :router_database_id (u/the-id router)}
                             :model/DatabaseRouter _ {:database_id    (u/the-id router)
                                                      :user_attribute "db_name"}]
                (met/with-user-attributes! :rasta {"db_name" routed-name}
                  (mt/with-current-user (mt/user->id :crowberto)
                    (is (= [[1 "original-foo"] [2 "original-bar"]]
                           (->> (mt/query t)
                                (mt/process-query)
                                (mt/formatted-rows [int str])))))
                  (mt/with-current-user (mt/user->id :rasta)
                    (is (= [[1 "routed-foo"] [2 "routed-bar"]]
                           (->> (mt/query t)
                                (mt/process-query)
                                (mt/formatted-rows [int str]))))))
                (testing "sync task can see database"
                  (let [job-data       (reify qc/JobDataMapConversion
                                         ;; i'm doing this at the "job-data" level so it's as close to what runs in
                                         ;; the task itself without actually hitting scheduler stuff.
                                         (from-job-data [_] {"db-id" (u/the-id router)})
                                         (to-job-data [_]))
                        results        (#'task.sync-databases/sync-and-analyze-database! job-data)
                        step-with-name (fn [step-name]
                                         (->> results :metadata-results :steps
                                              (some (fn [step] (when (= step-name (first step)) (second step))))))]
                    (is (set/subset? #{"sync-fields" "sync-tables"}
                                     (->> results :metadata-results :steps (map first) set)))
                    ;; this is usually 1 total tables, but some cloud dbs put multiple databases inside of a
                    ;; single catalog
                    (is (=? {:updated-tables 0 :total-tables pos-int?}
                            (step-with-name "sync-tables")))))))))))))

(deftest athena-region-bucket-routing-test
  (mt/test-driver :athena
    (mt/with-premium-features #{:database-routing}
      ;; Router: a normal synced DB that owns the Table/Field rows (matches prod + the H2 `with-routing-setup!`).
      (mt/dataset (mt/dataset-definition "db-routing-data"
                                         [["t_0"
                                           [{:field-name "f", :base-type :type/Text}]
                                           [["us-east-1-foo"]
                                            ["us-east-1-bar"]]]])
        (let [router (mt/db)]
          (t2/update! :model/Database :id (u/the-id router)
                      {:details (assoc (:details router) :dbname nil)})
          (let [router (t2/select-one :model/Database :id (u/the-id router))]
            (sync/sync-database! (:id router) {:scan :schema})
            ;; Load the physical routed warehouse only for its connection-details + name; discard the normal
            ;; `:model/Database` row `mt/dataset` registers. The destination is inserted prod-shaped below.
            (let [[routed-name routed-details]
                  (binding [tx/*use-routing-details* true]
                    (mt/dataset (mt/dataset-definition "db-routing-data"
                                                       [["t_0"
                                                         [{:field-name "f", :base-type :type/Text}]
                                                         [["us-east-2-foo"]
                                                          ["us-east-2-bar"]]]])
                      (let [routed (mt/db)]
                        [(:name routed)
                         (assoc (:details routed)
                                :dbname nil
                                :s3_staging_dir (tx/db-test-env-var-or-throw :athena :s3-staging-dir-routing)
                                :region (tx/db-test-env-var-or-throw :athena :region-routing))])))]
              ;; Not synced — routing compiles against the router's metadata, not the destination's.
              (mt/with-temp [:model/Database _routed {:engine             :athena
                                                      :name               routed-name
                                                      :details            routed-details
                                                      :router_database_id (u/the-id router)}
                             :model/DatabaseRouter _ {:database_id    (u/the-id router)
                                                      :user_attribute "db_name"}]
                (met/with-user-attributes! :rasta {"db_name" routed-name}
                  (mt/with-current-user (mt/user->id :crowberto)
                    (is (= [[1 "us-east-1-foo"] [2 "us-east-1-bar"]]
                           (->> (mt/query t_0)
                                (mt/process-query)
                                (mt/formatted-rows [int str])))))
                  (mt/with-current-user (mt/user->id :rasta)
                    (is (= [[1 "us-east-2-foo"] [2 "us-east-2-bar"]]
                           (->> (mt/query t_0)
                                (mt/process-query)
                                (mt/formatted-rows [int str]))))))))))))))
