(ns ^:mb/driver-tests metabase-enterprise.transform-table-remapping.transforms-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.transform-table-remapping.transforms :as transform-table-remapping.transforms]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.transform-table-remapping.core :as transform-table-remapping.core]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.ordering :as transforms-base.ordering]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- test-schema []
  (t2/select-one-fn :schema :model/Table :id (mt/id :venues)))

(defn- remapping-settings []
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  (test-schema)})

(def ^:private ^:dynamic *replacements*
  "An atom with the replacement tables that the runs of a test wrote."
  nil)

(defn- do-with-remapping! [settings f]
  (mt/with-additional-premium-features #{:transform-table-remapping :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temporary-setting-values [transform-table-remapping-enabled true]
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-model-cleanup [:model/TransformTableRemapping]
              (binding [*replacements* (atom #{})]
                (try
                  (f)
                  (finally
                    (doseq [[schema table-name] @*replacements*]
                      (transforms.tu/drop-target! {:type :table, :schema schema, :name table-name}))))))))))))

(defmacro ^:private with-remapping!
  "Runs `body` as an admin with table remapping on and `settings` as those of the test Database, then drops the
  replacement tables."
  [settings & body]
  `(do-with-remapping! ~settings (fn [] ~@body)))

(defmacro ^:private without-remapping
  "Runs `body` with table remapping off."
  [& body]
  `(mt/with-temporary-setting-values [~'transform-table-remapping-enabled false]
     ~@body))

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

(defn- remappings []
  (t2/select [:model/TransformTableRemapping :from_schema :from_table_name :to_schema :to_table_name]
             {:order-by [[:id :asc]]}))

(defn- run-transform! [{:keys [id]}]
  (try
    (transforms.core/execute! (t2/select-one :model/Transform :id id) {:run-method :manual})
    (finally
      ;; read here, because the remappings made inside a `with-temp` are gone when the test ends
      (swap! *replacements* into (map (juxt :to_schema :to_table_name)) (remappings)))))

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
      (testing "a run that works in every worktree gets a replacement of its own, not that of a worktree"
        (worktree.tu/with-worktree [worktree-id]
          (with-remapping! (remapping-settings)
            (let [of-worktree (mdb/with-worktree-scope worktree-id (replacement!))
                  of-main     (mdb/with-all-worktrees-scope (replacement!))]
              (is (not= of-worktree of-main))
              (is (= of-main (mdb/with-default-worktree-scope (replacement!))))))))
      (testing "none is created when the database has remapping off"
        (with-remapping! {}
          (is (nil? (replacement!)))
          (is (empty? (remappings))))))))

(deftest run-writes-to-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "remap_orig")
                                            downstream-target             (target-of "remap_down")]
      (with-remapping! (remapping-settings)
        (mt/with-temp [:model/Transform {upstream-id :id :as upstream} (transform target "SELECT 1 AS n")
                       :model/Transform downstream (transform downstream-target
                                                              (str "SELECT n + 10 AS n FROM " (table-sql target)))]
          (without-remapping
           (run-transform! upstream))
          (let [table-id    (t2/select-one-fn :target_table_id :model/Transform :id upstream-id)
                replacement (#'transform-table-remapping.transforms/replacement-name
                             nil (test-schema) table-name)]
            (is (pos-int? table-id))
            (t2/update! :model/Transform :id upstream-id {:source (:source (transform target "SELECT 2 AS n"))})
            (testing "the first run creates the remapping, the second one uses it"
              (dotimes [_ 2]
                (run-transform! upstream)
                (is (= [{:from_schema     (test-schema)
                         :from_table_name table-name
                         :to_schema       (test-schema)
                         :to_table_name   replacement}]
                       (remappings)))))
            (testing "queries and transforms read the replacement"
              (is (= [[2]] (rows target)))
              (run-transform! downstream)
              (is (= [[12]] (rows downstream-target))))
            (testing "the replacement is a synced table, and not the table of the transform"
              (is (t2/exists? :model/Table :db_id (mt/id) :name replacement :active true))
              (is (= table-id (t2/select-one-fn :target_table_id :model/Transform :id upstream-id)))))
          (testing "the runs didn't write the original, which is read again without remapping"
            (without-remapping
             (is (= [[1]] (rows target))))))))))

(deftest worktrees-always-use-remapping-test
  (mt/test-driver :postgres
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "remap_wt")]
      (worktree.tu/with-worktree [worktree-id]
        (with-remapping! (remapping-settings)
          (without-remapping
           (mt/with-temp [:model/Transform main (transform target "SELECT 1 AS n")]
             (run-transform! main))
           (mdb/with-worktree-scope worktree-id
             (mt/with-temp [:model/Transform {transform-id :id :as stored} (transform target "SELECT 2 AS n")]
               (is (true? (:can_run (t2/hydrate stored :can_run))))
               (run-transform! stored)
               (is (= [[2]] (rows target)))
               (testing "the replacement is named after the branch"
                 (is (= [(#'transform-table-remapping.transforms/replacement-name
                          "test-branch" (test-schema) table-name)]
                        (map :to_table_name (remappings)))))
               (testing "the transform doesn't get the table of the main app"
                 (is (nil? (t2/select-one-fn :target_table_id :model/Transform :id transform-id))))
               (testing "a run that still has its original target fails"
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can only write to replacement tables"
                                       (transforms.i/execute! stored {:run-method :manual}))))
               (testing "without the feature the run is refused, and doesn't write the original"
                 (mt/with-premium-features #{:remote-sync :transforms-basic}
                   (is (false? (:can_run (t2/hydrate stored :can_run))))
                   (is (thrown-with-msg? clojure.lang.ExceptionInfo #"isn't set up" (run-transform! stored)))))))
           (is (= [[1]] (rows target)))
           (is (empty? (remappings)))))))))

(deftest python-transform-in-worktree-test
  (testing "a Python transform gets the replacement as its target in a worktree"
    (mt/test-driver :postgres
      (worktree.tu/with-worktree [worktree-id]
        (with-remapping! (remapping-settings)
          (mt/with-additional-premium-features #{:transforms-python}
            (without-remapping
             (mdb/with-worktree-scope worktree-id
               (mt/with-temp [:model/Transform stored {:source {:type            :python
                                                                :source-database (mt/id)
                                                                :source-tables   []
                                                                :body            "def transform():\n    pass"}
                                                       :target (target-of "remap_wt_python")}]
                 (let [target (atom nil)]
                   (with-redefs [transforms-base.i/execute-base! (fn [transform _options]
                                                                   (reset! target (:target transform))
                                                                   (throw (ex-info "stopped" {})))]
                     (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stopped" (run-transform! stored))))
                   (is (= (map (juxt :to_schema :to_table_name) (remappings))
                          [((juxt :schema :name) @target)]))))))))))))

(deftest ^:mb/transforms-python-test python-transform-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/python :schemas]})
    (transforms.tu/with-transform-cleanup! [target            (target-of "remap_orig")
                                            downstream-target (target-of "remap_python")]
      (with-remapping! (remapping-settings)
        (mt/with-additional-premium-features #{:transforms-python}
          (mt/with-temp [:model/Transform {upstream-id :id :as upstream} (transform target "SELECT 1 AS n")]
            (without-remapping
             (run-transform! upstream))
            (t2/update! :model/Transform :id upstream-id {:source (:source (transform target "SELECT 2 AS n"))})
            (mt/with-temp [:model/Transform downstream
                           {:source {:type            :python
                                     :source-database (mt/id)
                                     :source-tables   [{:alias       "upstream"
                                                        :table_id    (t2/select-one-fn :target_table_id :model/Transform
                                                                                       :id upstream-id)
                                                        :database_id (mt/id)}]
                                     :body            (str "def transform(upstream):\n"
                                                           "    return upstream + 10")}
                            :target downstream-target}]
              (run-transform! upstream)
              (run-transform! downstream)
              (testing "a Python transform reads and writes the replacements"
                (is (= [[12]] (rows downstream-target))))
              (testing "and does not write its target table"
                (is (not (transforms-base.u/target-table-exists? downstream)))))))))))

(deftest index-names-differ-from-original-test
  (testing "Postgres allows an index name once per schema, which the original and the replacement can share"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_index")]
        (with-remapping! (remapping-settings)
          (let [index-name (mt/random-name)]
            (mt/with-temp [:model/Transform  {transform-id :id :as indexed} (transform target "SELECT 1 AS n")
                           :model/TableIndex {index-id :id} {:transform_id transform-id
                                                             :index_name   index-name
                                                             :structured   {:kind    :btree
                                                                            :name    index-name
                                                                            :columns [{:name "n"}]}}]
              (let [run-with-index! (fn []
                                      (t2/update! :model/TableIndex :id index-id {:status :create-pending})
                                      (run-transform! indexed)
                                      (t2/select-one-fn :status :model/TableIndex :id index-id))]
                (is (= :succeeded (run-with-index!)))
                (is (= :succeeded (without-remapping (run-with-index!))))))))))))

(deftest index-failure-keeps-driver-error-test
  (testing "the request of an index that can't be created on the replacement gets the error of the driver"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_bad_index")]
        (with-remapping! (remapping-settings)
          (let [index-name (apply str (repeat 63 "i"))]
            (mt/with-temp [:model/Transform  {transform-id :id :as indexed} (transform target "SELECT 1 AS n")
                           :model/TableIndex {index-id :id} {:transform_id transform-id
                                                             :index_name   index-name
                                                             :structured   {:kind    :gin
                                                                            :name    index-name
                                                                            :columns [{:name "n"}]}}]
              (is (thrown? Exception (run-transform! indexed)))
              (is (=? {:status        :failed
                       :error_message #"(?s).*no default operator class.*"}
                      (t2/select-one :model/TableIndex :id index-id))))))))))

(deftest refused-run-creates-no-remapping-test
  (testing "a run whose user may not query the source leaves the target table as it was"
    (mt/test-driver :h2
      (with-remapping! (remapping-settings)
        (mt/with-no-data-perms-for-all-users!
          (mt/with-temp [:model/Transform stored (assoc (transform (target-of "remap_refused") "SELECT 1 AS n")
                                                        :creator_id (mt/user->id :rasta))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that"
                                  (transforms.core/execute! stored {:run-method :cron})))
            (is (empty? (remappings)))))))))

(deftest cancel-while-runs-are-refused-test
  (testing "a run can be canceled after remapping was turned on without the settings of the database"
    (mt/test-driver :h2
      (with-remapping! {}
        (mt/with-temp [:model/Transform       {transform-id :id :as stored} (transform (target-of "remap_cancel") "SELECT 1")
                       :model/TransformRun    {run-id :id}                  {:transform_id transform-id
                                                                             :status       :started
                                                                             :is_active    true
                                                                             :run_method   :manual}
                       :model/TransformDagRun {dag-run-id :id}              {:source_transform_id transform-id
                                                                             :direction           :downstream
                                                                             :status              :started
                                                                             :is_active           true}]
          (is (false? (:can_run (t2/hydrate stored :can_run))))
          (mt/user-http-request :crowberto :post 204 (str "transform/" transform-id "/cancel"))
          (is (= :canceling (t2/select-one-fn :status :model/TransformRun :id run-id)))
          (mt/user-http-request :crowberto :post 204 (str "transform-dag-run/" dag-run-id "/cancel"))
          (is (= :canceled (t2/select-one-fn :status :model/TransformDagRun :id dag-run-id))))))))

(deftest target-with-replacement-is-taken-test
  (testing "a second transform can't take a target that has a replacement, though the original doesn't exist"
    (mt/test-driver :postgres
      (with-remapping! (remapping-settings)
        (let [target (target-of (mt/random-name))
              body   (assoc (transform target "SELECT 1 AS n") :name "Second")]
          (transform-table-remapping.core/transform-target-replacement! (mt/id) (:schema target) (:name target))
          (is (= "A table with that name already exists."
                 (mt/user-http-request :crowberto :post 409 "transform" body)))
          (without-remapping
           (is (not (transforms-base.u/planned-target-table-exists? body)))))))))

(deftest cycle-through-replacement-test
  (testing "a transform that reads its own target through another one is a cycle, though no target table is stored"
    (mt/test-driver :h2
      (with-remapping! (remapping-settings)
        (mt/with-temp [:model/Table {table-a :id} {:db_id (mt/id), :schema (test-schema), :name "remap_cycle_a"}
                       :model/Table {table-b :id} {:db_id (mt/id), :schema (test-schema), :name "remap_cycle_b"}
                       :model/Field _             {:table_id table-a, :name "n", :base_type :type/Integer}
                       :model/Field _             {:table_id table-b, :name "n", :base_type :type/Integer}]
          (let [reading (fn [table-id table-name]
                          {:source {:type  :query
                                    :query (let [mp (mt/metadata-provider)]
                                             (lib/query mp (lib.metadata/table mp table-id)))}
                           :target (target-of table-name)})]
            (mt/with-temp [:model/TransformTableRemapping _ {:database_id     (mt/id)
                                                             :from_schema     (test-schema)
                                                             :from_table_name "remap_original_a"
                                                             :to_schema       (test-schema)
                                                             :to_table_name   "remap_cycle_a"}
                           :model/Transform {id-a :id :as a} (reading table-b "remap_original_a")
                           :model/Transform {id-b :id}       (reading table-a "remap_cycle_b")]
              (is (= #{id-a id-b}
                     (set (:cycle (transforms-base.ordering/get-transform-cycle a))))))))))))

(deftest dependencies-test
  (testing "a transform that reads the original or the replacement depends on the transform that writes to it"
    (mt/test-driver :h2
      (with-remapping! (remapping-settings)
        (mt/with-temp [:model/Table original    {:db_id (mt/id), :schema (test-schema), :name "remap_orig"}
                       :model/Table replacement {:db_id (mt/id), :schema (test-schema), :name "remap_copy"}
                       :model/Table namesake    {:db_id (mt/id), :schema "other", :name "remap_copy"}
                       :model/Field _           {:table_id (:id original), :name "n", :base_type :type/Integer}
                       :model/Field _           {:table_id (:id replacement), :name "n", :base_type :type/Integer}
                       :model/Field _           {:table_id (:id namesake), :name "n", :base_type :type/Integer}]
          (let [query-on (fn [{table-id :id}]
                           {:source {:type  :query
                                     :query (let [mp (mt/metadata-provider)]
                                              (lib/query mp (lib.metadata/table mp table-id)))}
                            :target (target-of (mt/random-name))})]
            (mt/with-temp [:model/TransformTableRemapping _                    {:database_id     (mt/id)
                                                                                :from_schema     (test-schema)
                                                                                :from_table_name "remap_orig"
                                                                                :to_schema       (test-schema)
                                                                                :to_table_name   "remap_copy"}
                           :model/Transform {upstream-id :id}    (transform (target-of "remap_orig") "SELECT 1 AS n")
                           :model/Transform {of-original :id}    (query-on original)
                           :model/Transform {of-replacement :id} (query-on replacement)
                           :model/Transform {of-namesake :id}    (query-on namesake)]
              (is (=? {of-original #{upstream-id}, of-replacement #{upstream-id}, of-namesake #{}}
                      (:dependencies (transforms.core/transform-ordering
                                      [of-original of-replacement of-namesake]
                                      (t2/select :model/Transform))))))))))))

(deftest can-run-hydration-call-count-test
  (mt/test-driver :h2
    (with-remapping! (remapping-settings)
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
                (is (= (hydrate (new-transforms 2)) (hydrate (new-transforms 6))))))))))))

(deftest merge-columns-come-from-replacement-test
  (testing "a merge lists the columns of the table that it writes"
    (is (= ["ID" "NAME"]
           (transforms-base.u/target-column-names
            (assoc (transform {:type "table", :schema (test-schema), :name "CATEGORIES", :database (mt/id)} "SELECT 1")
                   :remapped-target? true))))))

(deftest missing-schema-is-created-test
  (mt/test-driver :postgres
    (let [schema (mt/random-name)]
      (try
        (with-remapping! (assoc (remapping-settings) :database-transform-table-remapping-schema schema)
          (mt/with-temp [:model/Transform new-transform (transform (target-of "remap_never_run") "SELECT 2 AS n")]
            (run-transform! new-transform)
            (is (= [[2]] (rows (:target new-transform))))))
        (finally
          (transforms.tu/delete-schema! :postgres (mt/db) schema))))))

(deftest incremental-transform-test
  (testing "the checkpoint describes the original, so a run that writes to the replacement neither uses nor moves it"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
      (transforms.tu/with-transform-cleanup! [target (assoc (target-of "remap_incr")
                                                            :type "table-incremental"
                                                            :target-incremental-strategy {:type "append"})]
        (with-remapping! (remapping-settings)
          (mt/with-temp [:model/Transform {transform-id :id}
                         {:source {:type  :query
                                   :query (let [mp (mt/metadata-provider)]
                                            (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))])))
                                   :source-incremental-strategy
                                   {:type                       "checkpoint"
                                    :checkpoint-filter-field-id (mt/id :venues :id)}}
                          :target target}]
            (let [run-it!    #(run-transform! {:id transform-id})
                  checkpoint #(t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id)]
              (without-remapping
               (run-it!)
               (is (= 100 (count (rows target)))))
              ;; the runs of a test share a transaction, and so a start time, which decides what the last run is
              (t2/update! :model/TransformRun :transform_id transform-id
                          {:start_time (t/minus (t/offset-date-time) (t/hours 1))})
              ;; as if 10 rows had been added since
              (t2/update! :model/Transform :id transform-id {:last_checkpoint_value "90"})
              (testing "every run rebuilds the replacement in full"
                (dotimes [_ 2]
                  (run-it!)
                  (is (= 100 (count (rows target))))))
              (is (= "90" (checkpoint)))
              (testing "the API, which prefers the checkpoint of the last run, shows it too"
                (is (= "90" (:last_checkpoint_value
                             (mt/user-http-request :crowberto :get 200 (str "transform/" transform-id))))))
              (testing "without remapping, the next run appends the rows that the original lacks"
                (without-remapping
                 (run-it!)
                 (is (= 110 (count (rows target)))))))))))))

(deftest run-permission-test
  (mt/test-driver :h2
    (let [on (remapping-settings)]
      (doseq [[description settings can-run?]
              [["on, with a schema"    on                                                            true]
               ["on, without a schema" (dissoc on :database-transform-table-remapping-schema)              false]
               ["off"                  (assoc on :database-transform-table-remapping-enabled false)        false]]
              remapped? [false true]]
        (testing (format "the database has remapping %s, and the target has %s remapping"
                         description (if remapped? "a" "no"))
          (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "remap_perm")]
            (with-remapping! settings
              (when remapped?
                (t2/insert! :model/TransformTableRemapping {:database_id     (mt/id)
                                                            :from_schema     (test-schema)
                                                            :from_table_name table-name
                                                            :to_schema       (test-schema)
                                                            :to_table_name   (str table-name "_copy")}))
              (mt/with-temp [:model/Transform {transform-id :id :as stored} (transform target "SELECT 2 AS n")]
                (let [before (remappings)]
                  (is (=? {:can_run can-run?}
                          (mt/user-http-request :crowberto :get 200 (str "transform/" transform-id))))
                  (if can-run?
                    (do (mt/user-http-request :crowberto :post 202 (str "transform/" transform-id "/run"))
                        (is (some? (tu/poll-until 10000
                                                  (t2/select-one :model/TransformRun
                                                                 :transform_id transform-id
                                                                 :is_active nil))))
                        (is (= 1 (count (remappings)))))
                    (do (mt/user-http-request :crowberto :post 403 (str "transform/" transform-id "/run"))
                        (testing "and a run that gets past the check writes nothing"
                          (is (= 400
                                 (:status-code
                                  (ex-data (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                                                 #"isn't set up for the target database"
                                                                 (run-transform! stored))))))))
                        (is (= before (remappings)))
                        (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))))))))))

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
