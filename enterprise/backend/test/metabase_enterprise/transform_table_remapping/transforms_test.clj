(ns metabase-enterprise.transform-table-remapping.transforms-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.transform-table-remapping.transforms :as transform-table-remapping.transforms]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.transform-table-remapping.core :as transform-table-remapping.core]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- test-schema []
  (t2/select-one-fn :schema :model/Table :id (mt/id :venues)))

(defn- remapping-settings []
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  (test-schema)})

(defn- do-with-remapping! [settings f]
  (mt/with-additional-premium-features #{:transform-table-remapping :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temporary-setting-values [transform-table-remapping-enabled true]
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-model-cleanup [:model/TransformTableRemapping]
              (try
                (f)
                (finally
                  (mdb/with-all-worktrees-scope
                    (doseq [remapping (t2/select :model/TransformTableRemapping :database_id (mt/id))]
                      (transforms.tu/drop-target! {:type   :table
                                                   :schema (:to_schema remapping)
                                                   :name   (:to_table_name remapping)}))))))))))))

(defmacro ^:private with-remapping!
  "Runs `body` as an admin with table remapping on and `settings` as those of the test Database, then drops the
  replacement tables."
  [settings & body]
  `(do-with-remapping! ~settings (fn [] ~@body)))

(defn- remappings []
  (t2/select [:model/TransformTableRemapping :from_schema :from_table_name :to_schema :to_table_name]
             {:order-by [[:id :asc]]}))

(deftest transform-target-replacement-test
  (mt/test-driver :h2
    (let [replacement! #(transform-table-remapping.core/transform-target-replacement!
                         (mt/id) (test-schema) "remap_orig")]
      (with-remapping! (remapping-settings)
        (testing "the first call creates the remapping, and the second one finds it"
          (let [replacement (replacement!)]
            (is (= {:schema (test-schema)
                    :name   (#'transform-table-remapping.transforms/replacement-name nil (test-schema) "remap_orig")}
                   replacement))
            (is (= replacement (replacement!)))
            (is (= 1 (count (remappings)))))))
      (testing "none is created when the database has remapping off"
        (with-remapping! {}
          (is (nil? (replacement!)))
          (is (empty? (remappings))))))))

(deftest new-replacement-uses-settings-and-branch-test
  (mt/test-driver :h2
    (worktree.tu/with-worktree [worktree-id]
      (let [replacement!  #(transform-table-remapping.core/transform-target-replacement!
                            (mt/id) (test-schema) "remap_orig")
            name-on       #(#'transform-table-remapping.transforms/replacement-name % (test-schema) "remap_orig")
            set-up-ids    #(transform-table-remapping.core/transform-table-remapping-database-ids [(mt/id)])
            schema        "INFORMATION_SCHEMA"
            settings      {:database-transform-table-remapping-enabled true
                           :database-transform-table-remapping-schema  schema}]
        (testing "a new replacement is in the schema of the settings, and named after the branch of the main app"
          (mt/with-temporary-setting-values [git-sync-branch "main"]
            (with-remapping! settings
              (is (= #{(mt/id)} (set-up-ids)))
              (is (= {:schema schema, :name (name-on "main")} (replacement!)))
              (is (=? {:from_schema (test-schema), :to_schema schema, :creator_id (mt/user->id :crowberto)}
                      (t2/select-one :model/TransformTableRemapping))))))
        (testing "in a worktree it is named after the branch of the worktree"
          (with-remapping! settings
            (mdb/with-worktree-scope worktree-id
              (is (= {:schema schema, :name (name-on "test-branch")} (replacement!))))))
        (testing "none is created without both settings"
          (doseq [incomplete [(assoc settings :database-transform-table-remapping-enabled false)
                              (assoc settings :database-transform-table-remapping-enabled "false")
                              (assoc settings :database-transform-table-remapping-schema " ")
                              (dissoc settings :database-transform-table-remapping-schema)]]
            (with-remapping! incomplete
              (is (= #{} (set-up-ids)))
              (is (nil? (replacement!)))
              (is (empty? (remappings))))))))))

(deftest ^:parallel replacement-name-test
  (let [replacement-name #'transform-table-remapping.transforms/replacement-name
        fits?            #(<= (count %) 60)]
    (is (re-matches #"fix_order_totals_sales_orders_[0-9a-f]{8}"
                    (replacement-name "Fix/order-totals" "sales" "orders")))
    (testing "a part that is nil is left out"
      (is (re-matches #"sales_orders_[0-9a-f]{8}" (replacement-name nil "sales" "orders"))))
    (testing "the characters that could end a quoted name are gone"
      (is (re-matches #"sales_o_UNION_ALL_SELECT_1_[0-9a-f]{8}"
                      (replacement-name nil "sales" "o\\\" UNION ALL SELECT 1"))))
    (testing "so are letters that are not ASCII, and the names stay apart"
      (let [names (map #(replacement-name "dev" "sales" %) ["Größe" "Große" "注文" "顧客"])]
        (is (every? #(re-matches #"[A-Za-z0-9_]+" %) names))
        (is (apply distinct? names))))
    (testing "names that are the same without the hash stay apart"
      (is (distinct? (replacement-name nil "sales" "or ders")
                     (replacement-name nil "sales" "or-ders")))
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

(deftest database-settings-need-feature-and-schemas-test
  (let [availability (fn []
                       (-> (mt/user-http-request :crowberto :get 200 (format "database/%d/settings-available" (mt/id)))
                           (get-in [:settings :database-transform-table-remapping-enabled])
                           :enabled))]
    (mt/test-drivers #{:h2 :mysql}
      (mt/with-premium-features #{:transform-table-remapping}
        (is (= (= :h2 driver/*driver*) (availability)))))
    (mt/with-premium-features #{:remote-sync}
      (is (nil? (availability))))))
