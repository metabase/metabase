(ns metabase-enterprise.remote-sync.table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private remapping-settings
  {:database-table-remapping-enabled true})

(def ^:private target
  "The target of a transform, a table that the tests replace."
  {:type "table" :schema "public" :name "tickets"})

(defn- do-with-database!
  "Calls `f` in a new worktree with the id of a Database with table remapping on."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:transforms-basic :actions}
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :settings remapping-settings}]
        (mt/with-current-user (mt/user->id :crowberto)
          (mdb/with-worktree-scope worktree-id
            (f db-id)))))))

(deftest ^:synchronized ensure-replacement-test
  (do-with-database!
   (fn [db-id]
     (let [replacement (table-remapping/ensure-replacement! db-id target)]
       (testing "the replacement is a new name in the isolation schema, and no Table"
         (is (=? {:schema "mb__isolation" :name #"[0-9a-f]{32}"} replacement))
         (is (not (t2/exists? :model/Table :db_id db-id))))
       (testing "the remapping has the user who ran the transform"
         (is (=? [{:database_id     db-id
                   :from_schema     "public"
                   :from_table_name "tickets"
                   :to_schema       "mb__isolation"
                   :to_table_name   (:name replacement)
                   :creator_id      (mt/user->id :crowberto)}]
                 (t2/select :model/RemoteSyncTableRemapping))))
       (testing "the next call finds it"
         (is (= replacement (table-remapping/ensure-replacement! db-id target)))
         (is (= 1 (t2/count :model/RemoteSyncTableRemapping))))))))

(deftest ^:synchronized ensure-replacement-refusals-test
  (do-with-database!
   (fn [db-id]
     (let [replacement (table-remapping/ensure-replacement! db-id target)]
       (testing "table remapping is off by then"
         (mt/with-temp-vals-in-db :model/Database db-id
                                  {:settings {:database-table-remapping-enabled false}}
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"turned off for this database"
                                 (table-remapping/ensure-replacement! db-id target)))))
       (testing "a replacement can't be replaced"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema of an original table can't start with"
                               (table-remapping/ensure-replacement! db-id replacement))))))))

(deftest ^:synchronized ensure-replacement-logs-no-warning-test
  (do-with-database!
   (fn [db-id]
     (testing "reading the settings of the Database logs no warning"
       (mt/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
         (table-remapping/ensure-replacement! db-id target)
         (is (= [] (messages))))))))

(deftest ^:synchronized ensure-replacement-main-app-test
  (do-with-database!
   (fn [db-id]
     (testing "the main app has no replacement"
       (mdb/with-default-worktree-scope
         (is (nil? (table-remapping/ensure-replacement! db-id target)))
         (is (not (t2/exists? :model/RemoteSyncTableRemapping))))))))

(deftest ^:synchronized ensure-replacement-every-worktree-test
  (do-with-database!
   (fn [db-id]
     (table-remapping/ensure-replacement! db-id target)
     (testing "a thread that works in every worktree gets no replacement, also when a worktree has one"
       (mdb/with-all-worktrees-scope
         (is (nil? (table-remapping/ensure-replacement! db-id target)))
         (is (nil? (table-remapping/ensure-replacement! db-id (assoc target :name "tasks"))))
         (is (= 1 (t2/count :model/RemoteSyncTableRemapping :database_id db-id))))))))

(deftest ^:synchronized replacements-of-two-tables-test
  (do-with-database!
   (fn [db-id]
     (testing "each table gets a name of its own"
       (is (distinct? (:name (table-remapping/ensure-replacement! db-id target))
                      (:name (table-remapping/ensure-replacement! db-id (assoc target :name "tasks")))
                      (:name (table-remapping/ensure-replacement! db-id (assoc target :schema "main")))))))))

(deftest ^:synchronized replacements-of-two-worktrees-test
  (do-with-database!
   (fn [db-id]
     (testing "each worktree gets a replacement of its own, and keeps it"
       (let [replacement (table-remapping/ensure-replacement! db-id target)]
         (mdb/with-default-worktree-scope
           (worktree.tu/with-worktree [other-worktree-id]
             (mdb/with-worktree-scope other-worktree-id
               (let [other-replacement (table-remapping/ensure-replacement! db-id target)]
                 (is (not= (:name replacement) (:name other-replacement)))
                 (is (= other-replacement (table-remapping/ensure-replacement! db-id target)))))))
         (is (= replacement (table-remapping/ensure-replacement! db-id target))))))))

(deftest ^:synchronized replacements-of-two-databases-test
  (do-with-database!
   (fn [db-id]
     (mt/with-temp [:model/Database {other-db-id :id} {:engine :h2 :settings remapping-settings}]
       (testing "a table of another Database gets a replacement of its own"
         (is (not= (:name (table-remapping/ensure-replacement! db-id target))
                   (:name (table-remapping/ensure-replacement! other-db-id target)))))))))

(deftest ^:synchronized refusals-record-nothing-test
  (do-with-database!
   (fn [db-id]
     (doseq [[reason settings refused-target]
             [["table remapping is off"
               {:database-table-remapping-enabled false}
               target]
              ["the target is in a schema for replacement tables"
               remapping-settings
               (assoc target :schema "mb__isolation")]]]
       (testing reason
         (mt/with-temp-vals-in-db :model/Database db-id {:settings settings}
           (is (=? {:status-code 400}
                   (try
                     (table-remapping/ensure-replacement! db-id refused-target)
                     (catch clojure.lang.ExceptionInfo e
                       (ex-data e)))))
           (is (not (t2/exists? :model/RemoteSyncTableRemapping)))))))))

(deftest ^:synchronized ensure-replacement-needs-remote-sync-feature-test
  (do-with-database!
   (fn [db-id]
     (testing "without the remote sync feature, there is no replacement"
       (mt/with-premium-features #{}
         (is (nil? (remote-sync/ensure-replacement! db-id target))))
       (is (not (t2/exists? :model/RemoteSyncTableRemapping))))
     (testing "with it, the function that other modules call records one"
       (is (=? {:schema "mb__isolation" :name string?}
               (remote-sync/ensure-replacement! db-id target)))
       (is (t2/exists? :model/RemoteSyncTableRemapping :from_table_name "tickets"))))))
