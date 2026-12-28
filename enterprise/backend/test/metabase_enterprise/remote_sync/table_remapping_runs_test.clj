(ns ^:mb/driver-tests metabase-enterprise.remote-sync.table-remapping-runs-test
  "Tests of the transform runs of a worktree, which write to replacement tables."
  {:clj-kondo/config '{:lint-as {metabase-enterprise.remote-sync.table-remapping-runs-test/with-worktree! clojure.core/let}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.test-util :as transforms.tu]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- test-schema []
  (t2/select-one-fn :schema :model/Table :id (mt/id :venues)))

(def ^:private replacement-schema
  "A schema for replacement tables, which sync leaves out."
  "mb__isolation__test")

(defn- remapping-settings []
  {:database-transform-table-remapping-enabled true
   :database-transform-table-remapping-schema  replacement-schema})

(defn- replacements
  "The schema and name of each replacement table of the test Database, in any worktree, by the id of its remapping."
  []
  (mdb/with-all-worktrees-scope
    (t2/select [:model/RemoteSyncTableRemapping :id [:to_schema :schema] [:to_table_name :name]]
               :database_id (mt/id)
               {:order-by [[:id :asc]]})))

(defn- do-with-worktree! [settings f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
          (mt/with-current-user (mt/user->id :crowberto)
            (try
              (f worktree-id)
              (finally
                (doseq [{:keys [schema], table-name :name} (replacements)]
                  (transforms.tu/drop-target! {:type :table, :schema schema, :name table-name}))
                (transforms.tu/delete-schema! driver/*driver* (mt/db) replacement-schema)))))))))

(defmacro ^:private with-worktree!
  "Runs `body` as an admin with `worktree-id` bound to the id of a new worktree and `settings` as those of the test
  Database, then drops the replacement tables and their schema."
  [[worktree-id settings] & body]
  `(do-with-worktree! ~settings (fn [~worktree-id] ~@body)))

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

(defn- table-query [table-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp table-id))))

(defn- in-warehouse? [{:keys [schema], table-name :name}]
  (try
    (driver/table-exists? driver/*driver* (lib.metadata/database (mt/metadata-provider))
                          {:schema schema :name table-name})
    ;; H2 throws when the schema doesn't exist
    (catch Exception _
      false)))

(deftest run-writes-to-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
    (transforms.tu/with-transform-cleanup! [{table-name :name :as target} (target-of "remap_orig")
                                            downstream-target             (target-of "remap_down")]
      (with-worktree! [worktree-id (remapping-settings)]
        (mt/with-temp [:model/Transform {main-id :id :as main} (transform target "SELECT 1 AS n")]
          (run-transform! main)
          (let [original-id (t2/select-one-fn :target_table_id :model/Transform :id main-id)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform {upstream-id :id :as upstream} (transform target "SELECT 2 AS n")
                             :model/Transform downstream (transform downstream-target
                                                                    (str "SELECT n + 10 AS n FROM " (table-sql target)))]
                (is (true? (:can_run (t2/hydrate upstream :can_run))))
                (testing "the first run creates the replacement, and the second one writes to the same"
                  (dotimes [_ 2]
                    (run-transform! upstream)
                    (is (=? [{:schema replacement-schema, :name #"[a-z0-9_]+"}] (replacements)))))
                (testing "the transform keeps its target, and the replacement gets no Table"
                  (is (=? {:target          {:schema (:schema target), :name table-name}
                           :target_table_id nil}
                          (t2/select-one :model/Transform :id upstream-id)))
                  (is (not (t2/exists? :model/Table :db_id (mt/id) :name (:name (first (replacements)))))))
                (testing "a sync of the database leaves out the schema of the replacement"
                  (is (in-warehouse? (first (replacements))))
                  (sync/sync-database! (mt/id) {:scan :schema})
                  (is (not (t2/exists? :model/Table :db_id (mt/id) :schema replacement-schema))))
                (testing "queries and transforms read the replacement"
                  (is (= [[2]] (rows target)))
                  (run-transform! downstream)
                  (is (= [[12]] (rows downstream-target))))))
            (testing "the main app keeps its table"
              (is (= [[1]] (rows target)))
              (is (=? {:name table-name, :active true} (t2/select-one :model/Table :id original-id)))
              (is (= original-id (t2/select-one-fn :target_table_id :model/Transform :id main-id))))))))))

(deftest new-target-gets-replacement-test
  (testing "a target that no transform has written before gets a replacement too, in a schema that the run creates"
    (mt/test-driver :postgres
      (let [schema (str "mb__isolation__" (u/lower-case-en (mt/random-name)))
            target (target-of (mt/random-name))]
        (try
          (with-worktree! [worktree-id (assoc (remapping-settings) :database-transform-table-remapping-schema schema)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform stored (transform target "SELECT 2 AS n")]
                (run-transform! stored)
                (is (= [[2]] (rows target)))
                (is (=? [{:schema schema}] (replacements)))))
            (testing "the target table isn't created"
              (is (not (transforms-base.u/target-table-exists? (transform target "SELECT 2 AS n"))))
              (is (not (t2/exists? :model/Table :db_id (mt/id) :name (:name target))))))
          (finally
            (transforms.tu/delete-schema! :postgres (mt/db) schema)
            (t2/delete! :model/Table :db_id (mt/id) :name (:name target))))))))

(deftest incremental-transform-test
  (testing "each run in a worktree writes every row, and neither reads nor changes the checkpoint"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
      (doseq [strategy [{:type "append"}
                        {:type "merge" :unique-key [{:name "id" :field-id (mt/id :venues :id)}]}]]
        (testing (:type strategy)
          (transforms.tu/with-transform-cleanup! [target (assoc (target-of "remap_incr")
                                                                :type "table-incremental"
                                                                :target-incremental-strategy strategy)]
            (with-worktree! [worktree-id (remapping-settings)]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform {transform-id :id}
                               {:source {:type  :query
                                         :query (let [mp (mt/metadata-provider)]
                                                  (-> (table-query (mt/id :venues))
                                                      (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))])))
                                         :source-incremental-strategy
                                         {:type                       "checkpoint"
                                          :checkpoint-filter-field-id (mt/id :venues :id)}}
                                :target target}]
                  ;; with this checkpoint, an incremental run would write 10 rows
                  (t2/update! :model/Transform :id transform-id {:last_checkpoint_value "90"})
                  (dotimes [_ 2]
                    (run-transform! {:id transform-id})
                    (is (= 100 (count (rows target)))))
                  (is (= "90" (t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id)))
                  (is (= [[nil nil] [nil nil]]
                         (t2/select-fn-vec (juxt :checkpoint_lo_value :checkpoint_hi_value) :model/TransformRun
                                           :transform_id transform-id)))
                  (testing "after its remapping is deleted, a run writes a new replacement"
                    (table-remapping/delete-replacement! (t2/select-one :model/RemoteSyncTableRemapping) true)
                    (is (= [] (replacements)))
                    (run-transform! {:id transform-id})
                    (is (= 100 (count (rows target))))))))))))))

(deftest dag-run-in-worktree-test
  (testing "a run with its dependents reads the replacement from a question that names the original table"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target            (target-of "remap_dag")
                                              downstream-target (target-of "remap_dag_down")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-temp [:model/Transform {main-id :id :as main} (transform target "SELECT 1 AS n")]
            (run-transform! main)
            (let [original-id (t2/select-one-fn :target_table_id :model/Transform :id main-id)]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform {upstream-id :id} (transform target "SELECT 2 AS n")
                               :model/Transform _                 {:source {:type :query, :query (table-query original-id)}
                                                                   :target downstream-target}]
                  (mt/user-http-request :crowberto :post 202 (str "transform/" upstream-id "/run-dag")
                                        (worktree.tu/worktree-request-options worktree-id)
                                        {:direction "downstream"})
                  (is (= "succeeded"
                         (some-> (tu/poll-until 20000 (t2/select-one :model/TransformDagRun
                                                                     :source_transform_id upstream-id
                                                                     :is_active nil))
                                 :status name)))
                  (is (= [[2]] (rows downstream-target)))
                  (is (= 2 (count (replacements)))))))))))))

(deftest python-transform-test
  (testing "a Python transform gets the replacement as its target"
    (mt/test-driver :postgres
      (with-worktree! [worktree-id (remapping-settings)]
        (mt/with-additional-premium-features #{:transforms-python}
          (mdb/with-worktree-scope worktree-id
            (let [table-name (mt/random-name)
                  target     (atom nil)]
              (mt/with-temp [:model/Transform stored {:source {:type            :python
                                                               :source-database (mt/id)
                                                               :source-tables   []
                                                               :body            "def transform():\n    pass"}
                                                      :target (target-of table-name)}]
                (with-redefs [transforms-base.i/execute-base! (fn [transform _options]
                                                                (reset! target (:target transform))
                                                                (throw (ex-info "stopped" {})))]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stopped" (run-transform! stored))))
                (is (= (map (juxt :schema :name) (replacements))
                       [((juxt :schema :name) @target)])))
              (mdb/with-default-worktree-scope
                (t2/delete! :model/Table :db_id (mt/id) :name table-name)))))))))

(deftest index-names-differ-from-original-test
  (testing "Postgres allows an index name once per schema, which the original and the replacement can share"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_index")]
        (with-worktree! [worktree-id (remapping-settings)]
          (let [index-name      (mt/random-name)
                run-with-index! (fn []
                                  (mt/with-temp [:model/Transform  {transform-id :id :as indexed} (transform target "SELECT 1 AS n")
                                                 :model/TableIndex {index-id :id} {:transform_id transform-id
                                                                                   :index_name   index-name
                                                                                   :status       :create-pending
                                                                                   :structured   {:kind    :btree
                                                                                                  :name    index-name
                                                                                                  :columns [{:name "n"}]}}]
                                    (run-transform! indexed)
                                    (t2/select-one-fn :status :model/TableIndex :id index-id)))]
            (is (= :succeeded (run-with-index!)))
            (is (= :succeeded (mdb/with-worktree-scope worktree-id (run-with-index!))))))))))

(deftest index-failure-keeps-driver-error-test
  (testing "the request of an index that can't be created on the replacement gets the error of the driver"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_bad_index")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mdb/with-worktree-scope worktree-id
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
                        (t2/select-one :model/TableIndex :id index-id)))))))))))

(deftest refused-run-creates-no-table-test
  (testing "a run whose user may not query the source creates no table"
    (mt/test-driver :h2
      (with-worktree! [worktree-id (remapping-settings)]
        (mt/with-no-data-perms-for-all-users!
          (mdb/with-worktree-scope worktree-id
            (let [table-name (mt/random-name)]
              (mt/with-temp [:model/Transform stored (assoc (transform (target-of table-name) "SELECT 1 AS n")
                                                            :creator_id (mt/user->id :rasta))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that"
                                      (transforms.core/execute! stored {:run-method :cron})))
                (is (not-any? in-warehouse? (replacements)))
                (is (not (t2/exists? :model/Table
                                     :db_id (mt/id)
                                     :name [:in (cons table-name (map :name (replacements)))])))))))))))

(deftest run-needs-database-settings-test
  (mt/test-driver :postgres
    (let [on (remapping-settings)]
      (doseq [[description settings can-run?]
              [["on, with a schema"    on                                                            true]
               ["off"                  (assoc on :database-transform-table-remapping-enabled false) false]]
              remapped? [false true]]
        (testing (format "table remapping is %s, and the target has %s replacement" description (if remapped? "a" "no"))
          (transforms.tu/with-transform-cleanup! [target (target-of "remap_perm")]
            (with-worktree! [worktree-id on]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform {transform-id :id :as stored} (transform target "SELECT 2 AS n")]
                  (when remapped?
                    (run-transform! stored)
                    (t2/delete! :model/TransformRun :transform_id transform-id))
                  (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
                    (let [before  (map :id (replacements))
                          request (fn [method status & [suffix]]
                                    (mt/user-http-request :crowberto method status (str "transform/" transform-id suffix)
                                                          (worktree.tu/worktree-request-options worktree-id)))]
                      (is (=? {:can_run can-run?} (request :get 200)))
                      (if can-run?
                        (do (request :post 202 "/run")
                            (is (some? (tu/poll-until 10000 (t2/select-one :model/TransformRun
                                                                           :transform_id transform-id
                                                                           :is_active nil))))
                            (is (= 1 (count (replacements)))))
                        (do (request :post 403 "/run")
                            (testing "a run that gets past the check is refused, and writes nothing"
                              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"until table remapping is set up"
                                                    (run-transform! stored))))
                            (is (= before (map :id (replacements))))
                            (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))))))))))))

(deftest stored-schema-breaks-the-rule-test
  (testing "with a stored schema that sync doesn't leave out, the transform can't be read or run in a worktree"
    (mt/test-driver :postgres
      (let [bad-settings (assoc (remapping-settings) :database-transform-table-remapping-schema (test-schema))]
        (transforms.tu/with-transform-cleanup! [target (target-of "remap_bad_schema")]
          (with-worktree! [worktree-id (remapping-settings)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform {transform-id :id :as stored} (transform target "SELECT 2 AS n")]
                (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings bad-settings}
                  (is (re-find #"must start with mb__isolation__"
                               (mt/user-http-request :crowberto :get 400 (str "transform/" transform-id)
                                                     (worktree.tu/worktree-request-options worktree-id))))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must start with mb__isolation__"
                                        (run-transform! stored)))
                  (is (empty? (replacements)))
                  (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))))))))

(deftest cancel-while-runs-are-refused-test
  (testing "a run can be canceled after the settings of the database were turned off"
    (mt/test-driver :h2
      (with-worktree! [worktree-id {}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform       {transform-id :id :as stored} (transform (target-of "remap_cancel") "SELECT 1")
                         :model/TransformRun    {run-id :id}                  {:transform_id transform-id
                                                                               :status       :started
                                                                               :is_active    true
                                                                               :run_method   :manual}
                         :model/TransformDagRun {dag-run-id :id}              {:source_transform_id transform-id
                                                                               :direction           :downstream
                                                                               :status              :started
                                                                               :is_active           true}]
            (let [cancel! #(mt/user-http-request :crowberto :post 204 % (worktree.tu/worktree-request-options worktree-id))]
              (is (false? (:can_run (t2/hydrate stored :can_run))))
              (cancel! (str "transform/" transform-id "/cancel"))
              (is (= :canceling (t2/select-one-fn :status :model/TransformRun :id run-id)))
              (cancel! (str "transform-dag-run/" dag-run-id "/cancel"))
              (is (= :canceled (t2/select-one-fn :status :model/TransformDagRun :id dag-run-id))))))))))

(deftest can-run-hydration-call-count-test
  (mt/test-driver :h2
    (with-worktree! [worktree-id (remapping-settings)]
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
            (hydrate (new-transforms 1))
            (is (= (hydrate (new-transforms 2)) (hydrate (new-transforms 6))))))))))

(deftest dashboard-reads-replacement-test
  (testing "a dashboard question on the original table reads the replacement in the worktree, with the fields of the
           original"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_e2e")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-temp [:model/Transform {main-id :id :as main} (transform target "SELECT 1 AS id, 'Main' AS category")]
            (run-transform! main)
            (let [original-id       (t2/select-one-fn :target_table_id :model/Transform :id main-id)
                  original-category (t2/select-one-pk :model/Field :table_id original-id :name "category")
                  table-count       (t2/count :model/Table :db_id (mt/id))]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform     stored             (transform target "SELECT id, category FROM products")
                               :model/Card          {card-id :id}      {:dataset_query (table-query original-id)}
                               :model/Dashboard     {dashboard-id :id} {:parameters [{:id "p" :name "P" :slug "p" :type :string/=}]}
                               :model/DashboardCard {dashcard-id :id}  {:dashboard_id       dashboard-id
                                                                        :card_id            card-id
                                                                        :parameter_mappings [{:parameter_id "p"
                                                                                              :card_id      card-id
                                                                                              :target       [:dimension [:field original-category nil]]}]}]
                  (run-transform! stored)
                  (is (= 53 (:row_count
                             (mt/user-http-request :crowberto :post 202
                                                   (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                           dashboard-id dashcard-id card-id)
                                                   (worktree.tu/worktree-request-options worktree-id)
                                                   {:parameters [{:id "p" :type :string/= :value ["Gadget"]}]}))))))
              (testing "the run in the worktree stores no Table"
                (is (= table-count (t2/count :model/Table :db_id (mt/id)))))
              (testing "the main app reads its table"
                (is (= [[1]] (rows target)))))))))))

(defn- run-with-index!
  "Runs a new transform that writes `target` and asks for an index called `index-name`. Returns the status and the
  error message of the index request."
  [target index-name]
  (mt/with-temp [:model/Transform  {transform-id :id :as indexed} (transform target "SELECT 1 AS n")
                 :model/TableIndex {index-id :id} {:transform_id transform-id
                                                   :index_name   index-name
                                                   :status       :create-pending
                                                   :structured   {:kind    :btree
                                                                  :name    index-name
                                                                  :columns [{:name "n"}]}}]
    (run-transform! indexed)
    (t2/select-one-fn (juxt :status :error_message) :model/TableIndex :id index-id)))

(defn- replacements-with-index
  "The names of the replacement tables that have an index whose name starts with `index-name`, in order."
  [index-name]
  (->> (str "SELECT tablename FROM pg_indexes WHERE schemaname = '" replacement-schema "' AND indexname LIKE '"
            index-name "%' ORDER BY tablename")
       (lib/native-query (mt/metadata-provider))
       qp/process-query
       (mt/formatted-rows [str])
       (map first)))

(deftest index-names-differ-between-worktrees-test
  (testing "the replacements of two worktrees share a schema, where Postgres allows an index name once"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_shared_index")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-temp [:model/RemoteSyncWorktree {other-worktree-id :id} {}]
            (let [index-name (u/lower-case-en (mt/random-name))]
              (testing "the index request of each worktree succeeds"
                (is (= [:succeeded nil] (mdb/with-worktree-scope worktree-id (run-with-index! target index-name))))
                (is (= [:succeeded nil]
                       (mdb/with-worktree-scope other-worktree-id (run-with-index! target index-name)))))
              (testing "each of the two replacements has its index in the warehouse"
                (is (= 2 (count (replacements))))
                (is (= (sort (map :name (replacements)))
                       (replacements-with-index index-name)))))))))))
