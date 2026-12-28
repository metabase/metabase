(ns metabase-enterprise.remote-sync.table-remapping-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private remapping-settings
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  "mb__isolation__dev"})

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
       (testing "the replacement is a name in the schema of the settings, and no Table"
         (is (=? {:schema "mb__isolation__dev" :name #"[a-z0-9_]+_public_tickets_[0-9a-f]{8}"} replacement))
         (is (not (t2/exists? :model/Table :db_id db-id))))
       (testing "the remapping has the user who ran the transform"
         (is (=? [{:database_id     db-id
                   :from_schema     "public"
                   :from_table_name "tickets"
                   :to_schema       "mb__isolation__dev"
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
                                  {:settings (assoc remapping-settings
                                                    :database-transform-table-remapping-enabled false)}
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"until table remapping is set up"
                                 (table-remapping/ensure-replacement! db-id target)))))
       (testing "the stored schema is not one that sync leaves out"
         (mt/with-temp-vals-in-db :model/Database db-id
                                  {:settings (assoc remapping-settings
                                                    :database-transform-table-remapping-schema "public")}
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must start with mb__isolation__"
                                 (table-remapping/ensure-replacement! db-id target)))))
       (testing "a replacement can't be replaced"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                               (table-remapping/ensure-replacement! db-id replacement))))
       (testing "there is no such Database"
         (is (=? {:status-code 404}
                 (try
                   (table-remapping/ensure-replacement! Integer/MAX_VALUE target)
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))))

(deftest ^:synchronized ensure-replacement-main-app-test
  (do-with-database!
   (fn [db-id]
     (testing "the main app has no replacement"
       (mdb/with-default-worktree-scope
         (is (nil? (table-remapping/ensure-replacement! db-id target)))
         (is (not (t2/exists? :model/RemoteSyncTableRemapping))))))))

(deftest ^:parallel replacement-name-ignores-printer-settings-test
  (let [replacement-name #'table-remapping/replacement-name
        names            #(mapv (partial replacement-name "dev" "sales") ["orders" "products"])]
    (testing "a thread that limits what the printer prints gets the same names"
      (is (= (names)
             (binding [*print-length* 2, *print-level* 1]
               (names)))))))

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

(deftest ^:synchronized ensure-replacement-looks-again-test
  (testing "a first call that finds no remapping, while another run records one, returns the other run's replacement"
    (do-with-database!
     (fn [db-id]
       (let [lookup     (mt/original-fn #'remote-sync.db/table-remapping-of-original)
             first-look (atom true)]
         (mt/with-dynamic-fn-redefs [remote-sync.db/table-remapping-of-original
                                     (fn [original]
                                       (if (compare-and-set! first-look true false)
                                         ;; the other run records its replacement after this look, before the lock
                                         (do (remote-sync-table-remapping/create-remote-sync-table-remappings!
                                              [{:database_id     db-id
                                                :from_schema     "public"
                                                :from_table_name "tickets"
                                                :to_schema       "mb__isolation__dev"
                                                :to_table_name   "other_run_public_tickets"}])
                                             nil)
                                         (lookup original)))]
           (is (= {:schema "mb__isolation__dev" :name "other_run_public_tickets"}
                  (table-remapping/ensure-replacement! db-id target)))
           (is (= ["other_run_public_tickets"]
                  (t2/select-fn-vec :to_table_name :model/RemoteSyncTableRemapping)))))))))

(deftest ^:synchronized ensure-replacement-lock-test
  (testing "the first call looks again and records the replacement while it holds the cluster lock"
    (do-with-database!
     (fn [db-id]
       (let [lookup    (mt/original-fn #'remote-sync.db/table-remapping-of-original)
             create!   (mt/original-fn #'remote-sync-table-remapping/create-remote-sync-table-remappings!)
             with-lock (mt/original-fn #'cluster-lock/do-with-cluster-lock)
             lock      ::table-remapping/create-replacement
             held?     (atom false)
             events    (atom [])]
         (mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock
                                     (fn [lock-options thunk]
                                       (if (= lock lock-options)
                                         (with-lock lock-options (fn []
                                                                   (reset! held? true)
                                                                   (try
                                                                     (thunk)
                                                                     (finally
                                                                       (reset! held? false)))))
                                         (with-lock lock-options thunk)))
                                     remote-sync.db/table-remapping-of-original
                                     (fn [original]
                                       (swap! events conj [:look @held?])
                                       (lookup original))
                                     remote-sync-table-remapping/create-remote-sync-table-remappings!
                                     (fn [rows]
                                       (swap! events conj [:record @held?])
                                       (create! rows))]
           (table-remapping/ensure-replacement! db-id target)
           (is (= [[:look false] [:look true] [:record true]]
                  @events))))))))

(deftest ^:parallel replacement-name-hash-covers-the-schema-test
  (let [replacement-name #'table-remapping/replacement-name]
    (testing "schemas that differ only in characters that the name leaves out give different names"
      (is (distinct? (replacement-name "dev" "a-b" "orders")
                     (replacement-name "dev" "a_b" "orders"))))))

(deftest ^:parallel replacement-name-hash-keeps-the-parts-apart-test
  (let [replacement-name #'table-remapping/replacement-name]
    (testing "a character that moves from the end of the schema to the start of the table gives a different name"
      (is (distinct? (replacement-name "dev" "a_" "b")
                     (replacement-name "dev" "a" "_b"))))))
