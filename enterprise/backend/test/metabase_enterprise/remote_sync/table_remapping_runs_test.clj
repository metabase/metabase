(ns ^:mb/driver-tests metabase-enterprise.remote-sync.table-remapping-runs-test
  "Tests of the transform runs of a worktree, which write to replacement tables."
  {:clj-kondo/config
   '{:lint-as {metabase-enterprise.remote-sync.table-remapping-runs-test/with-worktree! clojure.core/let}}}
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.transforms-python.python-runner :as python-runner]
   [metabase-enterprise.transforms-python.s3 :as s3]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.core :as transforms.core]
   [metabase.transforms.test-util :as transforms.tu]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream Closeable)))

(set! *warn-on-reflection* true)

(defn- test-schema []
  (t2/select-one-fn :schema :model/Table :id (mt/id :venues)))

(def ^:private replacement-schema
  "The schema of replacement tables, which sync leaves out."
  "mb__isolation")

(defn- remapping-settings []
  {:database-table-remapping-enabled true})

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
                ;; the schema stays: other test runs on a shared warehouse use the same one
                (doseq [{:keys [schema], table-name :name} (replacements)]
                  (transforms.tu/drop-target! {:type :table, :schema schema, :name table-name}))))))))))

(defmacro ^:private with-worktree!
  "Runs `body` as an admin with `worktree-id` bound to the id of a new worktree and `settings` as those of the test
  Database, then drops the replacement tables."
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
                                                                    (str "SELECT n + 10 AS n FROM "
                                                                         (table-sql target)))]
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
                (testing "queries and transforms read the replacement"
                  (is (= [[2]] (rows target)))
                  (run-transform! downstream)
                  (is (= [[12]] (rows downstream-target))))))
            (testing "the main app keeps its table"
              (is (= [[1]] (rows target)))
              (is (=? {:name table-name, :active true} (t2/select-one :model/Table :id original-id)))
              (is (= original-id (t2/select-one-fn :target_table_id :model/Transform :id main-id))))
            ;; last, since the sync of a test database can leave out the tables that are not of its dataset
            (testing "a sync of the database leaves out the schema of the replacement"
              (mdb/with-worktree-scope worktree-id
                (is (in-warehouse? (first (replacements))))
                (sync/sync-database! (mt/id) {:scan :schema})
                (is (not (t2/exists? :model/Table :db_id (mt/id) :schema replacement-schema)))))))))))

(deftest worktree-delete-drops-replacement-tables-test
  (testing "deleting a worktree drops its replacement tables, and neither those of another worktree nor an original"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:transforms/table :schemas]})
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_worktree_drop")]
        ;; the other worktree is around `with-worktree!`, which drops the replacement tables of the remappings left
        (mt/with-temp [:model/RemoteSyncWorktree {other-worktree-id :id} {:branch "other-branch"}]
          (with-worktree! [worktree-id (remapping-settings)]
            (mdb/with-worktree-scope other-worktree-id
              (remote-sync/ensure-built-ins!))
            (mt/with-temp [:model/Transform main (transform target "SELECT 1 AS n")]
              (run-transform! main)
              (doseq [id [worktree-id other-worktree-id]]
                (mdb/with-worktree-scope id
                  (mt/with-temp [:model/Transform changed (transform target "SELECT 2 AS n")]
                    (run-transform! changed))))
              (let [[replacement other-replacement :as tables] (replacements)]
                (is (= 2 (count tables)))
                (is (every? in-warehouse? tables))
                (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id] {:delete-tables? true})
                (is (not (in-warehouse? replacement)))
                (is (in-warehouse? other-replacement))
                (is (= [[1]] (rows target)))))))))))

(deftest worktree-delete-with-real-drop-test
  (mt/test-driver :postgres
    (transforms.tu/with-transform-cleanup! [target (target-of "remap_worktree_delete")]
      (with-worktree! [worktree-id (remapping-settings)]
        (let [spec    (sql-jdbc.conn/db->pooled-connection-spec
                       (lib.metadata/database (mt/metadata-provider)))
              run!    (fn [sql]
                        (mdb/with-worktree-scope worktree-id
                          (mt/with-temp [:model/Transform created (transform target sql)]
                            (run-transform! created))))
              delete! #(mt/user-http-request :crowberto :delete (str "ee/remote-sync/worktree/" worktree-id))]
          (is (thrown? Exception (run! "SELECT * FROM missing_table")))
          (let [[replacement :as tables] (replacements)]
            (testing "a run that fails records a replacement and creates no table"
              (is (= 1 (count tables)))
              (is (not (in-warehouse? replacement))))
            (testing "a table that a view depends on can't be dropped, which keeps the worktree and its remapping"
              (run! "SELECT 1 AS n")
              (jdbc/execute! spec [(str "CREATE VIEW " replacement-schema ".dependent AS SELECT * FROM "
                                        (table-sql replacement))])
              (is (=? {:message #"(?s).*other objects depend on it.*"} (delete!)))
              (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
              (is (= tables (replacements)))
              (is (in-warehouse? replacement)))
            (testing "a replacement that is already gone doesn't keep the worktree from being deleted"
              (jdbc/execute! spec [(str "DROP TABLE " (table-sql replacement) " CASCADE")])
              (is (nil? (delete!)))
              (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id)))
              (is (= [] (replacements))))))))))

(deftest new-target-gets-replacement-test
  (testing "a target that no transform has written before gets a replacement too, in a schema that the run creates"
    (mt/test-driver :postgres
      (transforms.tu/delete-schema! :postgres (mt/db) replacement-schema)
      (let [target (target-of (mt/random-name))]
        (mt/with-model-cleanup [:model/Table]
          (with-worktree! [worktree-id (remapping-settings)]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform stored (transform target "SELECT 2 AS n")]
                (run-transform! stored)
                (is (= [[2]] (rows target)))
                (is (=? [{:schema replacement-schema}] (replacements)))))
            (testing "the target table isn't created"
              (is (not (transforms-base.u/target-table-exists? (transform target "SELECT 2 AS n"))))
              (is (not (t2/exists? :model/Table :db_id (mt/id) :name (:name target)))))))))))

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
                                           :transform_id transform-id))))))))))))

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
                               :model/Transform _                 {:source {:type :query,
                                                                            :query (table-query original-id)}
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
      (mt/with-model-cleanup [:model/Table]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-additional-premium-features #{:transforms-python}
            (mdb/with-worktree-scope worktree-id
              (let [target (atom nil)]
                (mt/with-temp [:model/Transform stored {:source {:type            :python
                                                                 :source-database (mt/id)
                                                                 :source-tables   []
                                                                 :body            "def transform():\n    pass"}
                                                        :target (target-of (mt/random-name))}]
                  (with-redefs [transforms-base.i/execute-base! (fn [started _options]
                                                                  (reset! target (:target started))
                                                                  (throw (ex-info "stopped" {})))]
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stopped" (run-transform! stored))))
                  (is (= (map (juxt :schema :name) (replacements))
                         [((juxt :schema :name) @target)])))))))))))

(defn- do-with-python-output!
  "Calls `(f sent)` with a Python runner that returns the `numbers` as the column `n`, where `sent` is an atom with the
  source rows that each run sent to the runner. The call of the runner and the file storage are replaced."
  [numbers f]
  (let [sent    (atom [])
        files   {"output"          (apply str (map #(str (json/encode {:n %}) "\n") numbers))
                 "output-manifest" (json/encode {:fields [{:name "n" :base_type "Integer"}]})}
        storage (fn [[{:keys [table_id]}]]
                  (reify
                    clojure.lang.IDeref
                    (deref [_]
                      {:objects {[:table table_id :data]     {:path "source-rows"}
                                 [:table table_id :manifest] {:path "source-manifest"}
                                 :output                     {:path "output"}
                                 :output-manifest            {:path "output-manifest"}}})
                    Closeable
                    (close [_])))
        upload  (fn [_client _bucket path file]
                  (when (= path "source-rows")
                    (with-open [reader (io/reader file)]
                      (swap! sent conj (mapv json/decode+kw (line-seq reader))))))
        open    (fn [_client _bucket path]
                  (when-let [content (get files path)]
                    (ByteArrayInputStream. (.getBytes ^String content))))]
    (mt/with-dynamic-fn-redefs [s3/open-shared-storage! storage
                                s3/upload-file          upload
                                s3/open-object          open
                                python-runner/execute-python-code-http-call!
                                (constantly {:status 200 :body {:exit_code 0}})]
      (f sent))))

(deftest python-run-reads-and-writes-replacements-test
  (testing "an incremental Python transform reads each row of the replacement of its source, writes every row to its own
           replacement, and leaves the checkpoint"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [source-target (target-of "remap_py_source")
                                              target        (assoc (target-of "remap_py")
                                                                   :type "table-incremental"
                                                                   :target-incremental-strategy {:type "append"})]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-additional-premium-features #{:transforms-python}
            (mt/with-temp [:model/Transform {main-id :id :as main} (transform source-target "SELECT 1 AS n")]
              (run-transform! main)
              (let [source-id (t2/select-one-fn :target_table_id :model/Transform :id main-id)
                    source    {:type                        :python
                               :source-database             (mt/id)
                               :source-tables               [(transforms.tu/source-table-entry "source" source-id)]
                               :body                        "def transform(source):\n    pass"
                               :source-incremental-strategy {:type                       "checkpoint"
                                                             :checkpoint-filter-field-id (t2/select-one-pk
                                                                                          :model/Field
                                                                                          :table_id source-id)}}]
                (mdb/with-worktree-scope worktree-id
                  (mt/with-temp [:model/Transform upstream (transform source-target "SELECT 2 AS n UNION ALL SELECT 3")
                                 :model/Transform {python-id :id :as python} {:source                source
                                                                              :target                target
                                                                              :last_checkpoint_value "2"}]
                    (run-transform! upstream)
                    (do-with-python-output!
                     [10 20]
                     (fn [sent]
                       (dotimes [_ 2]
                         (run-transform! python)
                         (is (= [[10] [20]] (sort (rows target)))))
                       (is (= (repeat 2 [{:n 2} {:n 3}]) (map #(sort-by :n %) @sent)))))
                    (is (= 2 (count (replacements))))
                    (is (= "2" (t2/select-one-fn :last_checkpoint_value :model/Transform :id python-id)))))))))))))

(deftest run-in-other-worktree-test
  (testing "a transform runs only in its own worktree, so a run never writes to the table of another one"
    (mt/test-driver :postgres
      (with-worktree! [worktree-id (remapping-settings)]
        (let [target   (target-of (mt/random-name))
              refused?  (fn [stored]
                          (try
                            (transforms.core/execute! stored {:run-method :manual})
                            false
                            (catch clojure.lang.ExceptionInfo e
                              (= "A transform can only run in its own worktree." (ex-message e)))))]
          (mt/with-temp [:model/Transform main (transform target "SELECT 1 AS n")]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Transform copy (transform target "SELECT 2 AS n")]
                (is (refused? main))
                (mdb/with-default-worktree-scope
                  (is (refused? copy)))
                (mdb/with-all-worktrees-scope
                  (is (refused? copy)))))
            (is (empty? (replacements)))
            (is (not (in-warehouse? target)))))))))

(deftest refused-run-creates-no-table-test
  (testing "a run whose user may not query the source creates no table"
    (mt/test-driver :postgres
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
              [["on"  on                                          true]
               ["off" {:database-table-remapping-enabled false} false]]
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
                                    (mt/user-http-request :crowberto method status
                                                          (str "transform/" transform-id suffix)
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
                              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"turned off for this database"
                                                    (run-transform! stored))))
                            (is (= before (map :id (replacements))))
                            (is (not (t2/exists? :model/TransformRun :transform_id transform-id))))))))))))))))

(deftest cancel-while-runs-are-refused-test
  (testing "a run can be canceled after the settings of the database were turned off"
    (mt/test-driver :h2
      (with-worktree! [worktree-id {}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform       {transform-id :id :as stored} (transform (target-of "remap_cancel")
                                                                                         "SELECT 1")
                         :model/TransformRun    {run-id :id}                  {:transform_id transform-id
                                                                               :status       :started
                                                                               :is_active    true
                                                                               :run_method   :manual}
                         :model/TransformDagRun {dag-run-id :id}              {:source_transform_id transform-id
                                                                               :direction           :downstream
                                                                               :status              :started
                                                                               :is_active           true}]
            (let [cancel! #(mt/user-http-request :crowberto :post 204 %
                                                 (worktree.tu/worktree-request-options worktree-id))]
              (is (false? (:can_run (t2/hydrate stored :can_run))))
              (cancel! (str "transform/" transform-id "/cancel"))
              (is (= :canceling (t2/select-one-fn :status :model/TransformRun :id run-id)))
              (cancel! (str "transform-dag-run/" dag-run-id "/cancel"))
              (is (= :canceled (t2/select-one-fn :status :model/TransformDagRun :id dag-run-id))))))))))

(deftest dag-run-and-checkpoint-reset-while-runs-are-refused-test
  (testing "while the settings of the database refuse runs, a run with dependents is refused, and a checkpoint can be
           reset"
    (mt/test-driver :h2
      (with-worktree! [worktree-id {}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Transform {transform-id :id :as stored}
                         (assoc (transform (target-of "remap_reset") "SELECT 1") :last_checkpoint_value "7")]
            (let [options (worktree.tu/worktree-request-options worktree-id)]
              (is (false? (:can_run (t2/hydrate stored :can_run))))
              (mt/user-http-request :crowberto :post 403 (str "transform/" transform-id "/run-dag") options
                                    {:direction "downstream"})
              (is (not (t2/exists? :model/TransformDagRun :source_transform_id transform-id)))
              (mt/user-http-request :crowberto :post 204 (str "transform/" transform-id "/reset-checkpoint") options)
              (is (nil? (t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id))))))))))

(deftest can-run-hydration-call-count-test
  (mt/test-driver :h2
    (with-worktree! [worktree-id (remapping-settings)]
      (mdb/with-worktree-scope worktree-id
        (mt/with-model-cleanup [:model/Transform :model/Database]
          (doseq [[description new-database-id]
                  {"transforms on one database"
                   mt/id
                   "transforms on a database each"
                   #(t2/insert-returning-pk! :model/Database (assoc (mt/with-temp-defaults :model/Database)
                                                                    :settings (remapping-settings)))}]
            (testing description
              (let [new-transform (fn []
                                    (let [mp (lib-be/application-database-metadata-provider (new-database-id))]
                                      (merge (mt/with-temp-defaults :model/Transform)
                                             {:source {:type :query, :query (lib/native-query mp "SELECT 1 AS n")}
                                              :target (target-of (mt/random-name))})))
                    [few many]    (transforms.tu/statements-at-two-sizes
                                   (fn [n]
                                     (let [transforms (t2/insert-returning-instances! :model/Transform
                                                                                      (repeatedly n new-transform))]
                                       #(is (every? :can_run (t2/hydrate transforms :can_run))))))]
                (is (= few many))))))))))

(deftest can-run-of-each-transform-test
  (testing "in a worktree, each transform of a list can run by the settings of its own database, and only when its kind
           of transform is enabled"
    (mt/test-driver :h2
      (with-worktree! [worktree-id (remapping-settings)]
        (mt/with-temp [:model/Database {on-id :id}         {:settings (remapping-settings)}
                       :model/Database {off-id :id}        {:settings {}}
                       :model/Database {no-schemas-id :id} {:engine :mysql, :settings {}}]
          (mdb/with-worktree-scope worktree-id
            (let [target-on (fn [database-id]
                              (assoc (target-of (mt/random-name)) :database database-id))
                  query-on  (fn [database-id]
                              (let [mp (lib-be/application-database-metadata-provider database-id)]
                                {:source {:type :query, :query (lib/native-query mp "SELECT 1 AS n")}
                                 :target (target-on database-id)}))]
              (mt/with-temp [:model/Transform on         (query-on on-id)
                             :model/Transform off        (query-on off-id)
                             :model/Transform no-schemas (query-on no-schemas-id)
                             :model/Transform python     {:source {:type            :python
                                                                   :source-database on-id
                                                                   :source-tables   []
                                                                   :body            "def transform():\n    pass"}
                                                          :target (target-on on-id)}]
                (let [can-run #(mapv :can_run (t2/hydrate [on off no-schemas python] :can_run))]
                  (is (= [true false false false] (can-run)))
                  (mt/with-additional-premium-features #{:transforms-python}
                    (is (= [true false false true] (can-run)))))))))))))

(deftest dashboard-reads-replacement-test
  (testing "a dashboard question on the original table reads the replacement in the worktree, with the fields of the
           original"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_e2e")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mt/with-temp [:model/Transform {main-id :id :as main} (transform target
                                                                            "SELECT 1 AS id, 'Main' AS category")]
            (run-transform! main)
            (let [original-id       (t2/select-one-fn :target_table_id :model/Transform :id main-id)
                  original-category (t2/select-one-pk :model/Field :table_id original-id :name "category")
                  mapping           {:parameter_id "p", :target [:dimension [:field original-category nil]]}
                  table-count       (t2/count :model/Table :db_id (mt/id))]
              (mdb/with-worktree-scope worktree-id
                (mt/with-temp [:model/Transform     stored             (transform target
                                                                                  "SELECT id, category FROM products")
                               :model/Card          {card-id :id}      {:dataset_query (table-query original-id)}
                               :model/Dashboard     {dashboard-id :id} {:parameters [{:id "p" :name "P"
                                                                                      :slug "p" :type :string/=}]}
                               :model/DashboardCard {dashcard-id :id}  {:dashboard_id       dashboard-id
                                                                        :card_id            card-id
                                                                        :parameter_mappings [(assoc mapping
                                                                                                    :card_id card-id)]}]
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

(deftest run-creates-no-index-on-replacement-test
  (testing "a run in a worktree creates no index on the replacement, and leaves the index request as it is"
    (mt/test-driver :postgres
      (transforms.tu/with-transform-cleanup! [target (target-of "remap_index")]
        (with-worktree! [worktree-id (remapping-settings)]
          (mdb/with-worktree-scope worktree-id
            (let [index-name (u/lower-case-en (mt/random-name))]
              (mt/with-temp [:model/Transform  {transform-id :id :as indexed} (transform target "SELECT 1 AS n")
                             :model/TableIndex {index-id :id} {:transform_id transform-id
                                                               :index_name   index-name
                                                               :status       :create-pending
                                                               :structured   {:kind    :btree
                                                                              :name    index-name
                                                                              :columns [{:name "n"}]}}]
                (run-transform! indexed)
                (is (= 1 (count (replacements))))
                (is (= :create-pending (t2/select-one-fn :status :model/TableIndex :id index-id)))
                (is (= []
                       (->> (str "SELECT indexname FROM pg_indexes WHERE schemaname = '" replacement-schema "'")
                            (lib/native-query (mt/metadata-provider))
                            qp/process-query
                            (mt/formatted-rows [str]))))))))))))
