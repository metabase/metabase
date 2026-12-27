(ns ^:mb/driver-tests metabase-enterprise.remote-sync.transform-remapping-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.remote-sync.transform-remapping :as transform-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- test-schema []
  (t2/select-one-fn :schema :model/Table :id (mt/id :venues)))

(defn- remapping-settings []
  {:database-transform-remapping-enabled true
   :database-transform-remapping-schema  (test-schema)})

(defn- do-with-settings! [settings f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:table-remapping :transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
          (mt/with-current-user (mt/user->id :crowberto)
            (try
              (f worktree-id)
              (finally
                (mdb/with-all-worktrees-scope
                  (doseq [remapping (t2/select :model/TableRemapping :database_id (mt/id))]
                    (transforms.tu/drop-target! {:type   :table
                                                 :schema (:to_schema remapping)
                                                 :name   (:to_table_name remapping)})))))))))))

(defmacro ^:private with-settings!
  "Runs `body` as an admin with `worktree-id` bound to the ID of a new worktree and `settings` as those of the test
  Database, then drops the replacement tables."
  {:clj-kondo/lint-as 'clojure.core/let}
  [[worktree-id settings] & body]
  `(do-with-settings! ~settings (fn [~worktree-id] ~@body)))

(defn- target-of [table-name]
  {:type "table", :schema (test-schema), :name table-name, :database (mt/id)})

(defn- transform [target sql]
  {:source {:type :query, :query (lib/native-query (mt/metadata-provider) sql)}
   :target target})

(defn- table-sql [{:keys [schema], table-name :name}]
  (sql.u/quote-name driver/*driver* :table schema table-name))

(defn- rows [target]
  (mt/formatted-rows [int] (qp/process-query (lib/native-query (mt/metadata-provider)
                                                               (str "SELECT * FROM " (table-sql target))))))

(defn- run-transform! [{:keys [id]}]
  (transforms.core/execute! (t2/select-one :model/Transform :id id) {:run-method :manual}))

(defn- remappings []
  (t2/select [:model/TableRemapping :from_schema :from_table_name :to_schema :to_table_name] {:order-by [[:id :asc]]}))

(deftest run-writes-to-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "wt_orig")
                                            downstream-target             (target-of "wt_down")]
      (with-settings! [worktree-id (remapping-settings)]
        (mt/with-temp [:model/Transform main (transform target "SELECT 1 AS n")]
          (run-transform! main))
        (let [replacement (#'transform-remapping/replacement-name driver/*driver* "test-branch" (test-schema) table-name)]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Transform upstream   (transform target "SELECT 2 AS n")
                           :model/Transform downstream (transform downstream-target
                                                                  (str "SELECT n + 10 AS n FROM " (table-sql target)))]
              (testing "the first run creates the remapping, the second one uses it"
                (dotimes [_ 2]
                  (run-transform! upstream)
                  (is (= [{:from_schema     (test-schema)
                           :from_table_name table-name
                           :to_schema       (test-schema)
                           :to_table_name   replacement}]
                         (remappings)))))
              (testing "queries and transforms of the worktree read the replacement"
                (is (= [[2]] (rows target)))
                (run-transform! downstream)
                (is (= [[12]] (rows downstream-target))))
              (testing "the replacement is a synced table, and not the table of the transform"
                (is (t2/exists? :model/Table :db_id (mt/id) :name replacement :active true))
                (is (nil? (t2/select-one-fn :target_table_id :model/Transform :id (:id upstream)))))))
          (testing "the main app reads the target table, which the worktree did not write"
            (is (= [[1]] (rows target)))
            (is (empty? (remappings)))))))))

(deftest ^:mb/transforms-python-test python-transform-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/python :schemas]})
    (transforms.tu/with-transform-cleanup! [target            (target-of "wt_orig")
                                            downstream-target (target-of "wt_python")]
      (with-settings! [worktree-id (remapping-settings)]
        (mt/with-additional-premium-features #{:transforms-python}
          (mt/with-temp [:model/Transform {main-id :id :as main} (transform target "SELECT 1 AS n")]
            (run-transform! main)
            (let [table-id (t2/select-one-fn :target_table_id :model/Transform :id main-id)]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform upstream   (transform target "SELECT 2 AS n")
                               :model/Transform downstream {:source {:type            :python
                                                                     :source-database (mt/id)
                                                                     :source-tables   [{:alias       "upstream"
                                                                                        :table_id    table-id
                                                                                        :database_id (mt/id)}]
                                                                     :body            (str "def transform(upstream):\n"
                                                                                           "    return upstream + 10")}
                                                            :target downstream-target}]
                  (run-transform! upstream)
                  (run-transform! downstream)
                  (testing "a Python transform reads and writes the replacements"
                    (is (= [[12]] (rows downstream-target))))
                  (testing "and does not write its target table"
                    (is (not (transforms-base.u/target-table-exists? downstream)))))))))))))

(deftest missing-schema-is-created-test
  (mt/test-driver :postgres
    (let [schema (mt/random-name)]
      (try
        (with-settings! [worktree-id (assoc (remapping-settings) :database-transform-remapping-schema schema)]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Transform new-transform
                           (transform (target-of "wt_never_run_in_main") "SELECT 2 AS n")]
              (run-transform! new-transform)
              (is (= [[2]] (rows (:target new-transform)))))))
        (finally
          (transforms.tu/delete-schema! :postgres (mt/db) schema))))))

(deftest manual-remapping-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table]})
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "wt_orig")]
      (with-settings! [worktree-id {}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/TableRemapping _ {:database_id     (mt/id)
                                                  :from_schema     (test-schema)
                                                  :from_table_name table-name
                                                  :to_schema       (test-schema)
                                                  :to_table_name   (str table-name "_b")}
                         :model/Transform      manual (transform target "SELECT 2 AS n")]
            (testing "a transform with a remapped target runs without the settings"
              (is (:can_run (t2/hydrate manual :can_run)))
              (run-transform! manual)
              (is (= [[2]] (rows target))))))))))

(deftest incremental-transform-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
    (transforms.tu/with-transform-cleanup! [target (assoc (target-of "wt_incr")
                                                          :type "table-incremental"
                                                          :target-incremental-strategy {:type "append"})]
      (with-settings! [worktree-id (remapping-settings)]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform stored
                         {:source                {:type  :query
                                                  :query (let [mp (mt/metadata-provider)]
                                                           (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                               (lib/with-fields
                                                                 [(lib.metadata/field mp (mt/id :venues :id))])))
                                                  :source-incremental-strategy
                                                  {:type                       "checkpoint"
                                                   :checkpoint-filter-field-id (mt/id :venues :id)}}
                          :target                target
                          :last_checkpoint_value "90"}]
            (testing "the run that creates the remapping builds the whole replacement"
              (run-transform! stored)
              (is (= 100 (count (rows target)))))
            (testing "the next one appends to it, and finds nothing new"
              (run-transform! stored)
              (is (= 100 (count (rows target)))))
            (testing "a new remapping to a replacement table that exists rebuilds it"
              (t2/delete! :model/TableRemapping :database_id (mt/id))
              (run-transform! stored)
              (is (= 100 (count (rows target)))))))))))

(defn- main-app-remapping [table-name]
  {:database_id     (mt/id)
   :from_schema     (test-schema)
   :from_table_name table-name
   :to_schema       (test-schema)
   :to_table_name   (str table-name "_b")})

(deftest main-app-run-writes-to-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table]})
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "main_orig")
                                            downstream-target             (target-of "main_down")]
      (with-settings! [_worktree-id (if (driver/database-supports? driver/*driver* :schemas (mt/db))
                                      (remapping-settings)
                                      {})]
        (mt/with-temp [:model/Transform {upstream-id :id :as upstream} (transform target "SELECT 1 AS n")]
          (run-transform! upstream)
          (testing "the settings create no remapping for a run in the main app"
            (is (empty? (remappings)))
            (is (= [[1]] (rows target))))
          (let [table-id (t2/select-one-fn :target_table_id :model/Transform :id upstream-id)]
            (t2/update! :model/Transform :id upstream-id {:source (:source (transform target "SELECT 2 AS n"))})
            (mt/with-temp [:model/TableRemapping {remapping-id :id} (main-app-remapping table-name)
                           :model/Transform      downstream         (transform downstream-target
                                                                               (str "SELECT n + 10 AS n FROM "
                                                                                    (table-sql target)))]
              (is (= {:schema (test-schema), :name (str table-name "_b")}
                     (:target_replacement (mt/user-http-request :crowberto :get 200 (str "transform/" upstream-id)))))
              (run-transform! upstream)
              (run-transform! downstream)
              (testing "queries and transforms read what the run wrote"
                (is (= [[2]] (rows target)))
                (is (= [[12]] (rows downstream-target))))
              (testing "the transform keeps the Table of its target"
                (is (= table-id (t2/select-one-fn :target_table_id :model/Transform :id upstream-id))))
              (t2/delete! :model/TableRemapping :id remapping-id)
              (testing "the run didn't write the original"
                (is (= [[1]] (rows target)))
                (is (nil? (:target_replacement
                           (mt/user-http-request :crowberto :get 200 (str "transform/" upstream-id)))))))))))))

(deftest main-app-incremental-transform-keeps-checkpoint-test
  (testing "the checkpoint describes the original, so a run that writes to the replacement must not move it"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table]})
      (transforms.tu/with-transform-cleanup! [{table-name :name :as target}
                                              (assoc (target-of "main_incr")
                                                     :type "table-incremental"
                                                     :target-incremental-strategy {:type "append"})]
        (with-settings! [_worktree-id {}]
          (let [up-to (fn [max-id]
                        {:type  :query
                         :query (let [mp (mt/metadata-provider)
                                      id (lib.metadata/field mp (mt/id :venues :id))]
                                  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                      (lib/with-fields [id])
                                      (lib/filter (lib/<= id max-id))))
                         :source-incremental-strategy {:type                       "checkpoint"
                                                       :checkpoint-filter-field-id (mt/id :venues :id)}})]
            (mt/with-temp [:model/Transform {id :id :as incremental} {:source (up-to 100), :target target}]
              (run-transform! incremental)
              (is (= 100 (count (rows target))))
              ;; the runs of a test share a transaction, and so a start time, which decides what the last run is
              (t2/update! :model/TransformRun :transform_id id {:start_time (t/minus (t/offset-date-time) (t/hours 1))})
              ;; as if rows had been added since: the original lacks the rows after 90
              (t2/update! :model/Transform :id id {:last_checkpoint_value "90"})
              (mt/with-temp [:model/TableRemapping {remapping-id :id} (main-app-remapping table-name)]
                (testing "every run rebuilds the replacement in full"
                  (dotimes [_ 2]
                    (run-transform! incremental)
                    (is (= 100 (count (rows target))))))
                (is (= "90" (t2/select-one-fn :last_checkpoint_value :model/Transform :id id)))
                (testing "the API, which prefers the checkpoint of the last run, shows it too"
                  (is (= "90" (:last_checkpoint_value
                               (mt/user-http-request :crowberto :get 200 (str "transform/" id))))))
                (t2/delete! :model/TableRemapping :id remapping-id))
              (testing "without the remapping, the next run appends the rows that the original lacks"
                (run-transform! incremental)
                (is (= 110 (count (rows target))))))))))))

(deftest main-app-dependencies-test
  (testing "a transform that reads the replacement by name depends on the transform that writes to it"
    (mt/test-driver :h2
      (with-settings! [_worktree-id {}]
        (mt/with-temp [:model/Table replacement {:db_id (mt/id), :schema (test-schema), :name "main_orig_b"}
                       :model/Field _           {:table_id (:id replacement), :name "n", :base_type :type/Integer}
                       :model/TableRemapping _  (main-app-remapping "main_orig")
                       :model/Transform {upstream-id :id}   (transform (target-of "main_orig") "SELECT 1 AS n")
                       :model/Transform {downstream-id :id}
                       {:source {:type  :query
                                 :query (let [mp (mt/metadata-provider)]
                                          (lib/query mp (lib.metadata/table mp (:id replacement))))}
                        :target (target-of (mt/random-name))}]
          (is (=? {downstream-id #{upstream-id}}
                  (:dependencies (transforms.core/transform-ordering
                                  [downstream-id]
                                  (t2/select :model/Transform))))))))))

(deftest failed-first-run-forgets-checkpoint-test
  (mt/test-driver :h2
    (with-settings! [worktree-id (remapping-settings)]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/Transform {transform-id :id :as failing}
                       (assoc (transform (target-of "wt_fails") "SELECT * FROM missing_table")
                              :last_checkpoint_value "90")]
          (is (thrown? Exception (run-transform! failing)))
          (is (= 1 (count (remappings))))
          (is (nil? (t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id))))))))

(deftest index-names-differ-from-main-app-test
  (testing "Postgres allows an index name once per schema, which the main app and a worktree can share"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "wt_index")]
        (with-settings! [worktree-id (remapping-settings)]
          (let [run-with-index! (fn []
                                  (mt/with-temp [:model/Transform  {transform-id :id :as indexed}
                                                 (transform target "SELECT 1 AS n")

                                                 :model/TableIndex {index-id :id}
                                                 {:transform_id transform-id
                                                  :index_name   "wt_index_n"
                                                  :structured   {:kind    :btree
                                                                 :name    "wt_index_n"
                                                                 :columns [{:name "n"}]}}]
                                    (run-transform! indexed)
                                    (t2/select-one-fn :status :model/TableIndex :id index-id)))]
            (is (= :succeeded (mdb/with-worktree-scope worktree-id (run-with-index!))))
            (is (= :succeeded (run-with-index!)))))))))

(deftest dependencies-in-worktree-test
  (testing "transforms of a worktree have no target_table_id, and still depend on one another by Table"
    (mt/test-driver :h2
      (with-settings! [worktree-id (remapping-settings)]
        (mt/with-temp [:model/Table original    {:db_id (mt/id), :schema (test-schema), :name "wt_orig"}
                       :model/Table replacement {:db_id (mt/id), :schema (test-schema), :name "wt_copy"}
                       :model/Field _           {:table_id (:id original), :name "n", :base_type :type/Integer}
                       :model/Field _           {:table_id (:id replacement), :name "n", :base_type :type/Integer}]
          (mdb/with-worktree-scope worktree-id
            (let [query-on (fn [{table-id :id}]
                             {:source {:type  :query
                                       :query (let [mp (mt/metadata-provider)]
                                                (lib/query mp (lib.metadata/table mp table-id)))}
                              :target (target-of (mt/random-name))})]
              (mt/with-temp [:model/TableRemapping _                    {:database_id     (mt/id)
                                                                         :from_schema     (test-schema)
                                                                         :from_table_name "wt_orig"
                                                                         :to_schema       (test-schema)
                                                                         :to_table_name   "wt_copy"}
                             :model/Transform {upstream-id :id}    (transform (target-of "wt_orig") "SELECT 1 AS n")
                             :model/Transform {of-original :id}    (query-on original)
                             :model/Transform {of-replacement :id} (query-on replacement)]
                (is (=? {of-original #{upstream-id}, of-replacement #{upstream-id}}
                        (:dependencies (transforms.core/transform-ordering
                                        [of-original of-replacement]
                                        (t2/select :model/Transform)))))))))))))

(deftest can-run-hydration-call-count-test
  (mt/test-driver :h2
    (with-settings! [worktree-id (remapping-settings)]
      (mdb/with-worktree-scope worktree-id
        (let [new-transforms (fn [n]
                               (t2/insert-returning-instances!
                                :model/Transform
                                (for [_ (range n)]
                                  (merge (mt/with-temp-defaults :model/Transform)
                                         (transform (target-of (mt/random-name)) "SELECT 1 AS n")))))
              hydrate        (fn [transforms]
                               (t2/with-call-count [call-count]
                                 (t2/hydrate transforms :can_run)
                                 (call-count)))]
          (mt/with-model-cleanup [:model/Transform]
            (doseq [user [:crowberto :rasta]]
              (testing user
                (mt/with-current-user (mt/user->id user)
                  (hydrate (new-transforms 1))
                  (is (= (hydrate (new-transforms 2)) (hydrate (new-transforms 6)))))))))))))

(deftest merge-columns-come-from-replacement-test
  (testing "a merge lists the columns of the table that it writes"
    (is (= ["ID" "NAME"]
           (transforms-base.u/target-column-names
            (assoc (transform {:type "table", :schema (test-schema), :name "CATEGORIES", :database (mt/id)} "SELECT 1")
                   :remapped-target? true))))))

(deftest run-permission-test
  (mt/test-driver :h2
    (let [schema       (test-schema)
          all-features #{:remote-sync :transforms-basic :table-remapping}]
      (doseq [[description settings features can-run?]
              [["on, with a schema"
                {:database-transform-remapping-enabled true, :database-transform-remapping-schema schema}
                all-features true]
               ["on, without schema"
                {:database-transform-remapping-enabled true}
                all-features false]
               ["off, with a schema"
                {:database-transform-remapping-enabled false, :database-transform-remapping-schema schema}
                all-features false]
               ["without the feature"
                {:database-transform-remapping-enabled true, :database-transform-remapping-schema schema}
                (disj all-features :table-remapping) false]]]
        (testing (str "transform remapping " description)
          (transforms.tu/with-transform-cleanup! [target (target-of "wt_perm")]
            (with-settings! [worktree-id settings]
              (mt/with-premium-features features
                (mdb/with-worktree-scope worktree-id
                  (mt/with-temp [:model/Transform {transform-id :id :as stored} (transform target "SELECT 2 AS n")]
                    (let [opts (worktree.tu/worktree-request-options worktree-id)]
                      (is (=? {:can_run can-run?}
                              (mt/user-http-request :crowberto :get 200 (str "transform/" transform-id) opts)))
                      (if can-run?
                        (do (mt/user-http-request :crowberto :post 202 (str "transform/" transform-id "/run") opts)
                            (is (some? (tu/poll-until 10000
                                                      (t2/select-one :model/TransformRun
                                                                     :transform_id transform-id
                                                                     :is_active nil))))
                            (is (= 1 (count (remappings)))))
                        (do (mt/user-http-request :crowberto :post 403 (str "transform/" transform-id "/run") opts)
                            (testing "and a run that gets past the check writes nothing"
                              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"its target table has a remapping"
                                                    (run-transform! stored))))
                            (is (empty? (remappings)))
                            (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))))))))))))

(deftest replacement-name-test
  (mt/test-drivers #{:h2 :postgres}
    (let [replacement-name (partial #'transform-remapping/replacement-name driver/*driver*)
          limit            (driver/table-name-length-limit driver/*driver*)
          fits?            #(<= (count (.getBytes ^String % "UTF-8")) limit)]
      (is (re-matches #"fix_order_totals_sales_orders_[0-9a-f]{8}"
                      (replacement-name "Fix/order-totals" "sales" "orders")))
      (testing "names that are the same without the hash stay apart"
        (is (distinct? (replacement-name "a-b" "sales" "orders")
                       (replacement-name "a_b" "sales" "orders")
                       (replacement-name "a" "b_sales" "orders"))))
      (testing "a long branch is shortened, and the table stays readable"
        (let [names (for [end ["x" "y"]]
                      (replacement-name (str (str/join (repeat limit "b")) end) "sales" "orders"))]
          (is (every? fits? names))
          (is (every? #(re-matches #"b+_sales_orders_[0-9a-f]{8}" %) names))
          (is (apply distinct? names))))
      (testing "long tables stay within the limit and apart"
        (let [names (for [end ["x" "y"]]
                      (replacement-name "dev" "sales" (str (str/join (repeat limit "é")) end)))]
          (is (every? fits? names))
          (is (every? #(str/starts-with? % "dev_sales_") names))
          (is (apply distinct? names)))))))

(deftest settings-need-both-features-and-schemas-test
  (let [availability (fn []
                       (-> (mt/user-http-request :crowberto :get 200 (format "database/%d/settings-available" (mt/id)))
                           (get-in [:settings :database-transform-remapping-enabled])
                           :enabled))]
    (mt/test-drivers #{:h2 :mysql}
      (mt/with-premium-features #{:remote-sync :table-remapping}
        (is (= (= :h2 driver/*driver*) (availability)))))
    (mt/with-premium-features #{:remote-sync}
      (is (false? (availability))))
    (mt/with-premium-features #{:table-remapping}
      (is (nil? (availability))))))
