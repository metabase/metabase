(ns metabase-enterprise.remote-sync.table-remapping-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private remapping-settings
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  "dev"})

(def ^:private target
  "The target of a transform, a table that the tests replace."
  {:type "table" :schema "public" :name "finches"})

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
     (let [replacement (table-remapping/ensure-replacement! db-id target)
           worktree-id (mdb/worktree-id)]
       (testing "the replacement is a name in the schema of the settings, and no Table"
         (is (=? {:schema "dev" :name #"test_branch_public_finches_[0-9a-f]{8}"} replacement))
         (is (not (t2/exists? :model/Table :db_id db-id))))
       (testing "the remapping has the user who ran the transform"
         (is (=? [{:database_id     db-id
                   :from_schema     "public"
                   :from_table_name "finches"
                   :to_schema       "dev"
                   :to_table_name   (:name replacement)
                   :creator_id      (mt/user->id :crowberto)}]
                 (t2/select :model/RemoteSyncTableRemapping))))
       (testing "the next call finds it"
         (is (= replacement (table-remapping/ensure-replacement! db-id target)))
         (is (= 1 (t2/count :model/RemoteSyncTableRemapping))))
       (testing "and is refused when table remapping is off by then"
         (mt/with-temp-vals-in-db :model/Database db-id
                                  {:settings (assoc remapping-settings
                                                    :database-transform-table-remapping-enabled false)}
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"until table remapping is set up"
                                 (table-remapping/ensure-replacement! db-id target)))))
       (testing "a replacement can't be replaced"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                               (table-remapping/ensure-replacement! db-id replacement))))
       (testing "the replacement has a Table once a sync has found it"
         (is (true? (table-remapping/replaced-table? db-id "public" "finches")))
         (is (nil? (table-remapping/replacement-table db-id "public" "finches")))
         (mdb/with-default-worktree-scope
           (mt/with-temp [:model/Table {table-id :id} {:db_id db-id :schema "dev" :name (:name replacement)}]
             (mdb/with-worktree-scope worktree-id
               (is (=? {:id table-id} (table-remapping/replacement-table db-id "public" "finches")))))))
       (testing "the main app has no replacement"
         (mdb/with-default-worktree-scope
           (is (nil? (table-remapping/ensure-replacement! db-id target)))
           (is (false? (table-remapping/replaced-table? db-id "public" "finches")))
           (is (nil? (table-remapping/replacement-table db-id "public" "finches")))))))))

(deftest ^:synchronized content-is-not-changed-test
  (testing "creating and deleting a replacement leaves the content of the worktree on the original"
    (do-with-database!
     (fn [db-id]
       (mt/with-temp [:model/Table {table-id :id} {:db_id db-id :schema "public" :name "finches"}
                      :model/Field _              {:table_id table-id :name "wingspan" :base_type :type/Integer}]
         (let [mp    (lib-be/application-database-metadata-provider db-id)
               query (lib/query mp (lib.metadata/table mp table-id))]
           (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
             (let [stored #(t2/select-one [:model/Card :table_id :dataset_query] :id card-id)
                   before (stored)]
               (table-remapping/ensure-replacement! db-id target)
               (is (= before (stored)))
               (with-redefs [driver/drop-transform-target! (constantly nil)]
                 (table-remapping/delete-replacement! (t2/select-one :model/RemoteSyncTableRemapping)))
               (is (= before (stored)))))))))))

(deftest ^:synchronized delete-replacement-test
  (do-with-database!
   (fn [db-id]
     (let [remapping   #(t2/select-one :model/RemoteSyncTableRemapping)
           replacement (table-remapping/ensure-replacement! db-id target)
           worktree-id (mdb/worktree-id)
           mp          (lib-be/application-database-metadata-provider db-id)
           dropped     (atom [])]
       (mt/with-temp [:model/Transform {transform-id :id} {:source {:type :query :query (lib/native-query mp "SELECT 1")}
                                                           :target (assoc target :database db-id)}]
         (let [new-table-id (mdb/with-default-worktree-scope
                              (t2/insert-returning-pk! :model/Table {:db_id  db-id
                                                                     :schema "dev"
                                                                     :name   (:name replacement)
                                                                     :active true}))]
           (mdb/with-worktree-scope worktree-id
             (t2/update! :model/Transform :id transform-id {:target_table_id new-table-id :last_checkpoint_value "7"})
             (testing "is refused while a transform runs"
               (mt/with-temp [:model/TransformRun _ {:transform_id transform-id :status :started :is_active true
                                                     :run_method :manual}]
                 (is (= 409 (try (table-remapping/delete-replacement! (remapping)) nil
                                 (catch clojure.lang.ExceptionInfo e (:status-code (ex-data e))))))
                 (is (some? (remapping)))))
             (testing "fails and keeps the remapping when the replacement table can't be dropped"
               (with-redefs [driver/drop-transform-target! (fn [& _] (throw (ex-info "No connection" {})))]
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No connection"
                                       (table-remapping/delete-replacement! (remapping)))))
               (is (=? {:to_table_name (:name replacement)} (remapping)))
               (is (=? {:target_table_id new-table-id} (t2/select-one :model/Transform :id transform-id))))
             (with-redefs [driver/drop-transform-target! (fn [_driver _database target] (swap! dropped conj target))]
               (table-remapping/delete-replacement! (remapping)))
             (is (nil? (remapping)))
             (testing "the replacement is dropped in the warehouse"
               (is (= [{:type :table :schema "dev" :name (:name replacement)}] @dropped)))
             (testing "the transform is as if it had never run"
               (is (=? {:target_table_id nil :last_checkpoint_value nil}
                       (t2/select-one :model/Transform :id transform-id))))
             (testing "the Table of the replacement is deleted"
               (is (not (t2/exists? :model/Table :id new-table-id)))))))))))

(deftest ^:parallel replacement-name-test
  (let [replacement-name #'table-remapping/replacement-name
        fits?            #(<= (count %) 60)]
    (is (re-matches #"fix_order_totals_sales_orders_[0-9a-f]{8}"
                    (replacement-name "Fix/order-totals" "sales" "orders")))
    (testing "the characters that could end a quoted name are gone"
      (is (re-matches #"dev_sales_o_UNION_ALL_SELECT_1_[0-9a-f]{8}"
                      (replacement-name "dev" "sales" "o\\\" UNION ALL SELECT 1"))))
    (testing "so are letters that are not ASCII, and the names stay apart"
      (let [names (map #(replacement-name "dev" "sales" %) ["Größe" "Große" "注文" "顧客"])]
        (is (every? #(re-matches #"[A-Za-z0-9_]+" %) names))
        (is (apply distinct? names))))
    (testing "names that are the same without the hash stay apart"
      (is (distinct? (replacement-name "a-b" "sales" "orders")
                     (replacement-name "a_b" "sales" "orders")
                     (replacement-name "a" "b_sales" "orders"))))
    (testing "a long branch is shortened, and the table stays readable"
      (let [names (for [end ["x" "y"]]
                    (replacement-name (str (str/join (repeat 60 "b")) end) "sales" "orders"))]
        (is (every? fits? names))
        (is (every? #(re-matches #"b+_sales_orders_[0-9a-f]{8}" %) names))
        (is (apply distinct? names))))
    (testing "long tables stay within the limit and apart"
      (let [names (for [end ["x" "y"]]
                    (replacement-name "dev" "sales" (str (str/join (repeat 60 "t")) end)))]
        (is (every? fits? names))
        (is (every? #(str/starts-with? % "dev_sales_") names))
        (is (apply distinct? names))))))
