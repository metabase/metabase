(ns metabase.sync.sync-metadata.tables-test
  "Test for the logic that syncs Table models with the metadata fetched from a DB."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.merge-stats :as merge-stats]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.mock.toucanery :as toucanery]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2]))

(tx/defdataset db-with-a-crufty-table
  [["acquired_toucans"
    [{:field-name "species"              :base-type :type/Text}
     {:field-name "cam_has_acquired_one" :base-type :type/Boolean}]
    [["Toco"               false]
     ["Chestnut-Mandibled" true]
     ["Keel-billed"        false]
     ["Channel-billed"     false]]]
   ["south_migrationhistory"
    [{:field-name "app_name"  :base-type :type/Text}
     {:field-name "migration" :base-type :type/Text}]
    [["main" "0001_initial"]
     ["main" "0002_add_toucans"]]]])

(deftest crufty-tables-test
  (testing "south_migrationhistory, being a CRUFTY table, should still be synced, but hidden"
    (mt/dataset metabase.sync.sync-metadata.tables-test/db-with-a-crufty-table
      (is (= #{{:name "SOUTH_MIGRATIONHISTORY" :data_layer :hidden :initial_sync_status "complete"}
               {:name "ACQUIRED_TOUCANS"       :data_layer :internal :initial_sync_status "complete"}}
             (set (for [table (t2/select [:model/Table :name :data_layer :initial_sync_status] :db_id (mt/id))]
                    (into {} table))))))))

(deftest transform-temp-tables-are-skipped-without-premium-features
  (let [temp-table   {:name   "mb_transform_temp_table_temp_123"
                      :schema "public"}
        normal-table {:name   "orders"
                      :schema "public"}
        db-metadata  {:tables #{temp-table normal-table}}]
    (testing "when hosted, includes transform temporary tables"
      (mt/with-premium-features #{:hosting}
        (is (= #{normal-table temp-table}
               (into #{} (remove #'sync-tables/ignore-table?) (:tables db-metadata))))))
    (testing "when hosted with `transforms` enabled, excludes the temp tables"
      (mt/with-premium-features #{:hosting :transforms-basic}
        (is (= #{normal-table}
               (into #{} (remove #'sync-tables/ignore-table?) (:tables db-metadata))))))))

(deftest retire-tables-test
  (testing "`retire-tables!` should retire the Table(s) passed to it, not all Tables in the DB -- see #9593"
    (mt/with-temp [:model/Database db               {}
                   :model/Table    {table-1-id :id} {:name "Table 1" :db_id (u/the-id db)}
                   :model/Table    _                {:name "Table 2" :db_id (u/the-id db)}]
      (#'sync-tables/retire-tables! #{table-1-id})
      (is (= {"Table 1" false "Table 2" true}
             (t2/select-fn->fn :name :active :model/Table :db_id (u/the-id db)))))))

(deftest sync-table-update-info-of-new-table-added-during-sync-test
  (testing "during sync, if a table is reactivated, we should update the table info if needed"
    (let [dbdef (mt/dataset-definition "sync-retired-table"
                                       [["user" [{:field-name "name" :base-type :type/Text}] [["Ngoc"]]]])]
      (mt/dataset dbdef
        (t2/update! :model/Table :id (mt/id :user) {:active false})
        ;; table description is changed
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       [(sql.tx/standalone-table-comment-sql
                         (:engine (mt/db))
                         dbdef
                         (tx/map->TableDefinition {:table-name "user" :table-comment "added comment"}))])
        (sync/sync-database! (mt/id) {:scan :schema})
        (is (=? {:active true
                 :description "added comment"}
                (t2/select-one :model/Table :id (mt/id :user))))))))

(deftest sync-estimated-row-count-test
  (mt/test-driver :postgres
    (testing "Can sync row count"
      (mt/dataset test-data
        ;; row count is estimated so we VACUUM so the statistic table is updated before syncing
        (sql-jdbc.execute/do-with-connection-with-options
         driver/*driver*
         (lib.metadata/database (mt/metadata-provider))
         nil
         (fn [conn]
           (next.jdbc/execute! conn ["VACUUM;"])))
        (sync/sync-database! (mt/id) {:scan :schema})
        (is (= 100
               (t2/select-one-fn :estimated_row_count :model/Table :id (mt/id :venues))))))))

(defmacro ^:private run-twice
  "Run body twice. In this case, we are checking that creating and updating syncs the tables correctly w.r.t.
  cruftiness."
  [& body]
  `(do ~@body ~@body))

(deftest auto-cruft-all-tables-test
  (testing "Make sure a db's settings.auto-cruft-tables actually hide tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables [".*"]}}]
      (run-twice
       (sync-metadata/sync-db-metadata! (:id db))
       (is (= #{:hidden}
              (t2/select-fn-set :data_layer
                                :model/Table
                                :db_id
                                (u/the-id db))))))))

(deftest cruft-does-not-happen-during-update-test
  (testing "Make sure a db's settings.auto-cruft-tables actually hide tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables [".*"]}}]
      (let [->tables-info #(t2/select-fn-set (juxt :name :data_layer) :model/Table :db_id (u/the-id db))]
        (sync-metadata/sync-db-metadata! (:id db))
        (testing "Observe: the tables are hidden"
          (is (= #{["employees" :hidden] ["transactions" :hidden]} (->tables-info))))
        ;; make employees visible:
        (t2/update! :model/Table :db_id (u/the-id db) :name "employees" {:data_layer :internal})
        (testing "Observe: employees is visible, but transactions is still hidden"
          (is (= #{["employees" :internal] ["transactions" :hidden]} (->tables-info))))
        (sync-metadata/sync-db-metadata! (:id db))
        (testing "tables are unchanged after sync"
          (is (= #{["employees" :internal] ["transactions" :hidden]} (->tables-info))))))))

(deftest empty-auto-cruft-keeps-hidden-tables-test
  (testing "Make sure a db's settings.auto-cruft-tables do not unhide hidden tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables []}}]
      (try
        (sync-metadata/sync-db-metadata! (:id db))
        (t2/update! :model/Table :db_id (u/the-id db) {:data_layer :hidden})
        (sync-metadata/sync-db-metadata! (:id db))
        (is (= #{["employees" :hidden]
                 ["transactions" :hidden]}
               (t2/select-fn-set (juxt :name :data_layer) :model/Table :db_id (u/the-id db))))
        (finally
          (testing "removes the nested Fields it synced through delete-databases!, since on MySQL a plain delete cannot: their parent reference is ON DELETE RESTRICT"
            (database/delete-databases! [(:id db)])))))))

(deftest auto-cruft-employee-table-test
  (testing "Make sure a db's settings.auto-cruft-tables actually hide tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables ["employees"]}}]
      (try
        (run-twice
         (sync-metadata/sync-db-metadata! (:id db))
         (is (= #{["employees" :hidden]
                  ["transactions" :internal]}
                (t2/select-fn-set (juxt :name :data_layer) :model/Table :db_id (u/the-id db)))))
        (finally
          (testing "removes the nested Fields it synced through delete-databases!, since on MySQL a plain delete cannot: their parent reference is ON DELETE RESTRICT"
            (database/delete-databases! [(:id db)])))))))

(deftest auto-cruft-tables-with-an-l-test
  (testing "Make sure a db's settings.auto-cruft-tables actually hide tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables ["l"]}}]
      (try
        (run-twice
         (sync-metadata/sync-db-metadata! (:id db))
         (is (= #{["employees" :hidden]
                  ["transactions" :internal]}
                (t2/select-fn-set (juxt :name :data_layer) :model/Table :db_id (u/the-id db)))))
        (finally
          (testing "removes the nested Fields it synced through delete-databases!, since on MySQL a plain delete cannot: their parent reference is ON DELETE RESTRICT"
            (database/delete-databases! [(:id db)])))))))

(deftest auto-cruft-tables-with-an-l-or-a-y-test
  (testing "Make sure a db's settings.auto-cruft-tables actually hide tables"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery
                                       :settings {:auto-cruft-tables ["l" "y"]}}]
      (try
        (run-twice
         (sync-metadata/sync-db-metadata! (:id db))
         (is (= #{["employees" :hidden]
                  ["transactions" :internal]}
                (t2/select-fn-set (juxt :name :data_layer) :model/Table :db_id (u/the-id db)))))
        (finally
          (testing "removes the nested Fields it synced through delete-databases!, since on MySQL a plain delete cannot: their parent reference is ON DELETE RESTRICT"
            (database/delete-databases! [(:id db)])))))))

(deftest archive-tables-test
  (testing "Tables deactivated for more than 14 days should be archived"
    (mt/with-temp [:model/Database db {}
                   :model/Table table-1 {:name "old_table"
                                         :db_id (u/the-id db)
                                         :active false
                                         :deactivated_at (t/minus (t/offset-date-time) (t/days 15))}
                   :model/Table table-2 {:name "recent_table"
                                         :db_id (u/the-id db)
                                         :active false
                                         :deactivated_at (t/minus (t/offset-date-time) (t/days 7))}
                   :model/Table table-3 {:name "active_table"
                                         :db_id (u/the-id db)
                                         :active true}]
      (#'sync-tables/archive-tables! (driver.u/lib-database (:id db)))
      (testing "Old deactivated table is archived with suffix"
        (let [archived-table (t2/select-one :model/Table :id (:id table-1))]
          (is (some? (:archived_at archived-table)))
          (is (str/starts-with? (:name archived-table) "old_table__mbarchiv__"))))
      (testing "Recently deactivated table is not archived"
        (let [recent-table (t2/select-one :model/Table :id (:id table-2))]
          (is (nil? (:archived_at recent-table)))
          (is (= "recent_table" (:name recent-table)))))
      (testing "Active table is not affected"
        (let [active-table (t2/select-one :model/Table :id (:id table-3))]
          (is (nil? (:archived_at active-table)))
          (is (= "active_table" (:name active-table)))
          (is (true? (:active active-table))))))))

(deftest archive-tables-skips-transform-targets-test
  (testing "Tables with transform_target=true should never be archived, even if old enough"
    (mt/with-temp [:model/Database db {}
                   :model/Table provisional {:name             "transform_output"
                                             :db_id            (u/the-id db)
                                             :active           false
                                             :transform_target true
                                             :deactivated_at   (t/minus (t/offset-date-time) (t/days 30))}
                   :model/Table normal     {:name             "old_table"
                                            :db_id            (u/the-id db)
                                            :active           false
                                            :transform_target false
                                            :deactivated_at   (t/minus (t/offset-date-time) (t/days 30))}]
      (#'sync-tables/archive-tables! (driver.u/lib-database (:id db)))
      (testing "Transform target table is not archived or renamed"
        (let [table (t2/select-one :model/Table :id (:id provisional))]
          (is (nil? (:archived_at table)))
          (is (= "transform_output" (:name table)))))
      (testing "Normal table is archived as usual"
        (let [table (t2/select-one :model/Table :id (:id normal))]
          (is (some? (:archived_at table)))
          (is (str/starts-with? (:name table) "old_table__mbarchiv__")))))))

(deftest archive-tables-already-archived-test
  (testing "Already archived tables should not be processed again"
    (mt/with-temp [:model/Database db {}
                   :model/Table table {:name "already_archived"
                                       :db_id (u/the-id db)
                                       :active false
                                       :deactivated_at (t/minus (t/offset-date-time) (t/days 20))
                                       :archived_at (t/minus (t/offset-date-time) (t/days 5))}]
      (let [original-name (:name table)
            original-archived-at (:archived_at table)]
        (#'sync-tables/archive-tables! (driver.u/lib-database (:id db)))
        (let [updated-table (t2/select-one :model/Table :id (:id table))]
          (is (= original-name (:name updated-table)))
          (is (= original-archived-at (:archived_at updated-table))))))))

(deftest deactivated-at-timestamp-test
  (testing "deactivated_at is set when table becomes inactive"
    (mt/with-temp [:model/Database db {}
                   :model/Table table {:name "test_table"
                                       :db_id (u/the-id db)
                                       :active true}]
      (testing "Initially active table has no deactivated_at"
        (is (nil? (:deactivated_at (t2/select-one :model/Table :id (:id table))))))
      (testing "Setting active to false sets deactivated_at"
        (t2/update! :model/Table :id (:id table) {:active false})
        (let [updated-table (t2/select-one :model/Table :id (:id table))]
          (is (some? (:deactivated_at updated-table)))
          (is (false? (:active updated-table)))))
      (testing "Reactivating table clears deactivated_at and archived_at"
        (t2/update! :model/Table :id (:id table) {:archived_at (t/offset-date-time)})
        (t2/update! :model/Table :id (:id table) {:active true})
        (let [reactivated-table (t2/select-one :model/Table :id (:id table))]
          (is (nil? (:deactivated_at reactivated-table)))
          (is (nil? (:archived_at reactivated-table)))
          (is (true? (:active reactivated-table))))))))

(deftest archive-tables-permissions-security-test
  (testing "Archival prevents permission inheritance on table recreation"
    (mt/with-temp [:model/Database db {}
                   :model/Table original-table {:name "sensitive_table"
                                                :db_id (u/the-id db)
                                                :active false
                                                :deactivated_at (t/minus (t/offset-date-time) (t/days 20))}]
      (#'sync-tables/archive-tables! (driver.u/lib-database (:id db)))
      (testing "the original table was archived and renamed"
        (let [archived-table (t2/select-one :model/Table :id (:id original-table))]
          (is (some? (:archived_at archived-table)))
          (is (str/starts-with? (:name archived-table) "sensitive_table__mbarchiv__"))))
      (mt/with-temp [:model/Table new-table {:name "sensitive_table"
                                             :db_id (u/the-id db)
                                             :active true}]
        (testing "the new table should be treated as completely separate"
          (is (not= (:id original-table) (:id new-table)))
          (is (= "sensitive_table" (:name new-table)))
          (is (nil? (:archived_at new-table))))))))

(deftest computed-tables-not-marked-writable-by-sync-test
  (testing "Sync should not mark computed tables as writable, even if the driver reports them as writable"
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery}
                   :model/Table computed-table {:name           "computed_table"
                                                :db_id          (u/the-id db)
                                                :data_authority :computed
                                                :is_writable    false}
                   :model/Table normal-table   {:name           "normal_table"
                                                :db_id          (u/the-id db)
                                                :data_authority :unconfigured
                                                :is_writable    false}]
      ;; Simulate what happens during sync: the driver reports both tables as writable
      (let [select-cols (into [:model/Table :id :name :schema :data_authority] @#'sync-tables/keys-to-update)]
        (#'sync-tables/update-tables-metadata-if-needed!
         #{{:name "computed_table" :schema nil :is_writable true}}
         #{(t2/select-one select-cols :id (:id computed-table))}
         (driver.u/lib-database (:id db)))
        (#'sync-tables/update-tables-metadata-if-needed!
         #{{:name "normal_table" :schema nil :is_writable true}}
         #{(t2/select-one select-cols :id (:id normal-table))}
         (driver.u/lib-database (:id db))))
      (testing "computed table should remain non-writable"
        (is (false? (t2/select-one-fn :is_writable :model/Table :id (:id computed-table)))))
      (testing "normal table should be updated to writable"
        (is (true? (t2/select-one-fn :is_writable :model/Table :id (:id normal-table))))))))

(deftest no-spurious-update-when-metadata-unchanged-test
  (testing (str "update-tables-metadata-if-needed! should not issue an UPDATE (which would bump updated_at) "
                "when none of the tracked metadata fields have changed. Regression test for GHY-3272 — "
                "a customer with a trigger on metabase_table.updated_at was seeing it fire on every sync.")
    (mt/with-temp [:model/Database db {:engine ::toucanery/toucanery}
                   :model/Table    tbl {:name                    "stable_table"
                                        :db_id                   (u/the-id db)
                                        :description             nil
                                        :database_require_filter nil
                                        :estimated_row_count     100
                                        :initial_sync_status     "complete"
                                        :is_writable             false
                                        :data_authority          :unconfigured}]
      (let [select-cols        (into [:model/Table :id :name :schema :data_authority]
                                     @#'sync-tables/keys-to-update)
            matching-metadata  {:name                    "stable_table"
                                :schema                  nil
                                :description             nil
                                :database_require_filter nil
                                :estimated_row_count     100
                                :is_writable             false}
            initial-updated-at (t2/select-one-fn :updated_at :model/Table :id (:id tbl))]
        (testing "no-op sync does not bump updated_at"
          (#'sync-tables/update-tables-metadata-if-needed!
           #{matching-metadata}
           #{(t2/select-one select-cols :id (:id tbl))}
           (driver.u/lib-database (:id db)))
          (is (= initial-updated-at
                 (t2/select-one-fn :updated_at :model/Table :id (:id tbl)))))
        (testing "a real change still bumps updated_at"
          (#'sync-tables/update-tables-metadata-if-needed!
           #{(assoc matching-metadata :estimated_row_count 999)}
           #{(t2/select-one select-cols :id (:id tbl))}
           (driver.u/lib-database (:id db)))
          (is (not= initial-updated-at
                    (t2/select-one-fn :updated_at :model/Table :id (:id tbl))))
          (is (= 999
                 (t2/select-one-fn :estimated_row_count :model/Table :id (:id tbl)))))))))

(driver/register! ::toucanery-with-estimates, :parent ::toucanery/toucanery, :abstract? true)

(defmethod driver/database-supports? [::toucanery-with-estimates :metadata/table-row-count-estimates]
  [_driver _feature _database]
  true)

(defn- sync-estimate!
  "Syncs `table` with `table-metadata` as the driver's map of it, and returns its stored row count estimate."
  [table table-metadata]
  (let [select-cols (into [:model/Table :id :name :schema :data_authority] @#'sync-tables/keys-to-update)]
    (#'sync-tables/update-tables-metadata-if-needed!
     #{(merge {:name (:name table), :schema nil} table-metadata)}
     #{(t2/select-one select-cols :id (:id table))}
     (driver.u/lib-database (:db_id table)))
    (t2/select-one-fn :estimated_row_count :model/Table :id (:id table))))

(deftest stored-estimated-row-count-without-a-new-one-test
  (testing "for a driver with row count estimates"
    (mt/with-temp [:model/Database db    {:engine ::toucanery-with-estimates}
                   :model/Table    table {:name                "counted_table"
                                          :db_id               (u/the-id db)
                                          :estimated_row_count 100
                                          :initial_sync_status "complete"}]
      (testing "sync keeps the stored estimate when the table has no :estimated_row_count key, as after a failed read"
        (is (= 100 (sync-estimate! table {}))))
      (testing "a new estimate replaces it"
        (is (= 200 (sync-estimate! table {:estimated_row_count 200}))))
      (testing "an explicit nil clears it"
        (is (nil? (sync-estimate! table {:estimated_row_count nil}))))))
  (testing "for a driver without row count estimates, sync clears a stored estimate"
    (mt/with-temp [:model/Database db    {:engine ::toucanery/toucanery}
                   :model/Table    table {:name                "counted_table"
                                          :db_id               (u/the-id db)
                                          :estimated_row_count 100
                                          :initial_sync_status "complete"}]
      (is (nil? (sync-estimate! table {}))))))

(deftest create-or-reactivate-tables-deterministic-id-order-test
  (testing "new tables are inserted sorted by [schema name] so auto-increment ids are assigned deterministically"
    (let [metadatas #{{:schema "public" :name "zebra"}
                      {:schema "alpha"  :name "beta"}
                      {:schema "public" :name "apple"}
                      {:schema "public" :name "mango"}}]
      (mt/with-temp [:model/Database db {}]
        (#'sync-tables/create-tables! (driver.u/lib-database (:id db)) metadatas {:sample? false})
        (is (= ["beta" "apple" "mango" "zebra"]
               (map :name (t2/select [:model/Table :name]
                                     :db_id (u/the-id db)
                                     {:order-by [[:id :asc]]}))))))))

(deftest new-table-gets-estimated-row-count-test
  (testing "a new table stores the row count estimate of its first sync, so it does not wait for the next sync"
    (mt/with-temp [:model/Database db {}]
      (#'sync-tables/create-tables! (driver.u/lib-database (:id db))
                                    #{{:schema "public" :name "counted" :estimated_row_count 42}
                                      {:schema "public" :name "uncounted"}}
                                    {:sample? false})
      (is (= {"counted" 42, "uncounted" nil}
             (t2/select-fn->fn :name :estimated_row_count [:model/Table :name :estimated_row_count]
                               :db_id (u/the-id db)))))))

(deftest estimated-row-count-through-sync-tables-and-database-test
  (mt/with-temp [:model/Database db {:engine ::toucanery-with-estimates}]
    (let [sync!    (fn [& tables]
                     (sync-tables/sync-tables-and-database! (driver.u/lib-database (:id db))
                                                            {:tables (set tables)}))
          estimate #(t2/select-one-fn :estimated_row_count :model/Table :db_id (:id db) :name %)
          active?  #(t2/select-one-fn :active :model/Table :db_id (:id db) :name %)]
      (testing "the first sync stores the estimate of a new table"
        (sync! {:schema "s" :name "a" :estimated_row_count 42}
               {:schema "s" :name "b" :estimated_row_count 7})
        (is (= {"a" 42, "b" 7} {"a" (estimate "a"), "b" (estimate "b")})))
      (testing "a sync without the key keeps the stored estimate"
        (sync! {:schema "s" :name "a"} {:schema "s" :name "b" :estimated_row_count 7})
        (is (= 42 (estimate "a"))))
      (testing "a sync with a new number replaces it"
        (sync! {:schema "s" :name "a" :estimated_row_count 50} {:schema "s" :name "b" :estimated_row_count 7})
        (is (= 50 (estimate "a"))))
      (testing "a sync with an explicit nil clears it"
        (sync! {:schema "s" :name "a" :estimated_row_count nil} {:schema "s" :name "b" :estimated_row_count 7})
        (is (nil? (estimate "a"))))
      (testing "a reactivated table takes the estimate of the sync that reactivates it"
        (sync! {:schema "s" :name "a" :estimated_row_count nil})
        (is (false? (active? "b")))
        (sync! {:schema "s" :name "a" :estimated_row_count nil} {:schema "s" :name "b" :estimated_row_count 9})
        (is (true? (active? "b")))
        (is (= 9 (estimate "b"))))
      (testing "a reactivated table keeps its stored estimate when the sync gives no key"
        (sync! {:schema "s" :name "a" :estimated_row_count nil})
        (is (false? (active? "b")))
        (sync! {:schema "s" :name "a" :estimated_row_count nil} {:schema "s" :name "b"})
        (is (true? (active? "b")))
        (is (= 9 (estimate "b")))))))

(defn- h2-sends-estimates?
  "Whether `describe-database` of the H2 Database with `db-id` gives `:estimated_row_count` for any table."
  [db-id]
  (boolean (some #(contains? % :estimated_row_count)
                 (into [] (:tables (driver/describe-database :h2 (driver.u/lib-database db-id)))))))

(deftest sync-of-a-driver-without-estimates-clears-a-stored-estimate-test
  (mt/test-driver :h2
    (mt/with-temp-copy-of-db
      (testing "premise: H2 gives no row count estimates"
        (is (false? (h2-sends-estimates? (mt/id)))))
      (testing "a sync of a driver that never gives estimates clears an estimate that another source stored"
        (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 987654})
        (sync/sync-database! (mt/id) {:scan :schema})
        (is (nil? (t2/select-one-fn :estimated_row_count :model/Table :id (mt/id :venues))))))))

(deftest merged-estimate-is-refreshed-on-a-receiver-without-estimates-test
  (mt/test-driver :h2
    (mt/with-temp-copy-of-db
      (let [venues-id (mt/id :venues)
            merge!    (fn [n]
                        (let [values {:estimated_row_count n}]
                          (merge-stats/merge-stats! (mt/id) {:covers [{:from nil :to nil}]
                                                             :tables [(merge {:schema "PUBLIC" :name "VENUES"
                                                                              :hash   (stats/stats-hash values)}
                                                                             values)]}))
                        (t2/select-one-fn :estimated_row_count :model/Table :id venues-id))]
        (t2/update! :model/Table :id venues-id {:estimated_row_count nil})
        ;; a stored tables hash marks the Table as one that metadata sync merged
        (t2/insert! :model/MetadataSyncMergedHash {:table_id venues-id :tables_hash "merged"})
        (testing "a metadata sync merge stores the sender's estimate"
          (is (= 500 (merge! 500))))
        (testing "the receiver's own sync, which gives no estimates, clears it"
          (sync-tables/sync-tables-and-database! (driver.u/lib-database (mt/id)))
          (is (nil? (t2/select-one-fn :estimated_row_count :model/Table :id venues-id))))
        (testing "the next merge stores the sender's new estimate"
          (is (= 700 (merge! 700))))))))

(deftest sample-database-tables-data-authority-test
  (testing "Tables from sample databases should be marked as :ingested"
    (mt/with-temp [:model/Database sample-db {:is_sample true}
                   :model/Database normal-db {:is_sample false}]
      (let [sample-table-metadata {:name "sample_table"}
            normal-table-metadata {:name "normal_table"}]
        (testing "creating a table in a sample database"
          (let [created-table (sync-tables/create-table! (driver.u/lib-database (:id sample-db)) sample-table-metadata)]
            (is (= :ingested (:data_authority created-table)))))
        (testing "creating a table in a normal database"
          (let [created-table (sync-tables/create-table! (driver.u/lib-database (:id normal-db)) normal-table-metadata)]
            (is (= :unconfigured (:data_authority created-table)))))
        (testing "reactivating a table in a sample database"
          (mt/with-temp [:model/Table existing-table {:db_id          (:id sample-db)
                                                      :name           "existing_sample_table"
                                                      :active         false
                                                      :data_authority :computed}]
            (sync-tables/create-or-reactivate-table! (driver.u/lib-database (:id sample-db)) {:name "existing_sample_table"})
            (let [updated-table (t2/select-one :model/Table :id (:id existing-table))]
              (is (= :ingested (:data_authority updated-table)))
              (is (:active updated-table)))))))))

(deftest ensure-table-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :postgres}]
    (let [database (assoc (driver.u/lib-database db-id) :default-schema "public")
          tables   #(t2/select-fn-set (juxt :id :schema :name :active) :model/Table :db_id db-id)
          {:keys [id]} (sync/ensure-table! database {:schema "dev" :name "finches" :data_authority :computed})]
      (testing "a missing table is created inactive"
        (is (= #{[id "dev" "finches" false]} (tables)))
        (is (=? {:data_authority :computed, :display_name "Finches", :initial_sync_status "incomplete"}
                (t2/select-one :model/Table :id id))))
      (testing "an existing table is returned as it is, active or not"
        (is (= id (:id (sync/ensure-table! database {:schema "dev" :name "finches"}))))
        (t2/update! :model/Table :id id {:active true})
        (is (= id (:id (sync/ensure-table! database {:schema "dev" :name "finches"}))))
        (is (= #{[id "dev" "finches" true]} (tables))))
      (testing "a table without a schema is the one in the default schema"
        (mt/with-temp [:model/Table {public-id :id} {:db_id db-id :schema "public" :name "finches"}]
          (is (= public-id (:id (sync/ensure-table! database {:schema nil :name "finches"}))))
          (testing "also when a table without a schema exists"
            (mt/with-temp [:model/Table _ {:db_id db-id :schema nil :name "finches"}]
              (is (= public-id (:id (sync/ensure-table! database {:schema nil :name "finches"}))))))))
      (testing "a table that another thread creates first is returned"
        (let [lookup (mt/original-fn #'sync.db/table-by-schema-and-name)
              calls  (atom 0)]
          (mt/with-dynamic-fn-redefs [sync.db/table-by-schema-and-name (fn [& args]
                                                                         (when (< 1 (swap! calls inc))
                                                                           (apply lookup args)))]
            (is (= id (:id (sync/ensure-table! database {:schema "dev" :name "finches"}))))))))))

(deftest remove-tables-with-too-long-names-test
  (testing "Tables whose name is too long to store in the app DB are dropped, so they don't abort the creation pass"
    (let [remove-too-long @#'sync-tables/remove-tables-with-too-long-names
          database        {:lib/type :metadata/database, :id 1, :name "db", :engine :h2}
          tbl             (fn [nm] {:name nm, :schema "public"})
          ok              (tbl "short_name")
          too-long        (tbl (apply str (repeat 300 "a")))]
      (testing "an over-long name is removed while the rest are kept"
        (is (= #{ok} (remove-too-long database #{ok too-long}))))
      (testing "everything is kept when all names fit"
        (is (= #{ok} (remove-too-long database #{ok}))))
      (testing "boundary: a name of exactly the max length is kept; one character longer is dropped"
        (let [at-limit   (tbl (apply str (repeat 256 "a")))
              over-limit (tbl (apply str (repeat 257 "a")))]
          (is (= #{at-limit} (remove-too-long database #{at-limit over-limit})))))
      (testing "a table whose schema (dataset) name is too long is also dropped"
        (let [long-schema {:name "t", :schema (apply str (repeat 300 "s"))}]
          (is (= #{ok} (remove-too-long database #{ok long-schema})))))
      (testing "boundary: a schema of exactly the max length is kept; one character longer is dropped"
        (let [at-limit   {:name "t1", :schema (apply str (repeat 254 "s"))}
              over-limit {:name "t2", :schema (apply str (repeat 255 "s"))}]
          (is (= #{at-limit} (remove-too-long database #{at-limit over-limit}))))))))
