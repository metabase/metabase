(ns metabase-enterprise.workspaces.transform-hooks-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.settings :as ws.settings]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase-enterprise.workspaces.transform-hooks :as ws.transform-hooks]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.interface :as transforms.i]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.transforms.util :as transforms.u]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [f] (mt/with-premium-features #{:workspaces} (f))))

(deftest workspace-transform-target-no-workspace-passthrough-test
  (testing "without a provisioned WorkspaceDatabase, target passes through unchanged"
    (mt/with-dynamic-fn-redefs [ws/db-workspace-namespace  (constantly nil)
                                ws.table-remapping/transform-target-remapping
                                (fn [& _] (throw (ex-info "transform-target-remapping must not be called when no workspace is active" {})))]
      (let [target {:schema "public" :name "orders" :type :table}]
        (is (= target (ws.transform-hooks/workspace-transform-target 42 target)))))))

(deftest workspace-transform-target-fails-closed-test
  (testing "on a workspace instance, the read-only target of a database with no workspace schema is refused too,
            so no existence check reads the production table"
    (mt/with-dynamic-fn-redefs [ws/workspace-mode?         (constantly true)
                                ws/db-workspace-namespace (constantly nil)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Database 42 has no workspace schema"
                            (ws.transform-hooks/workspace-transform-target
                             42 {:schema "public" :name "orders" :type :table}))))
    (testing "control: outside workspace mode the canonical target passes through"
      (mt/with-dynamic-fn-redefs [ws/workspace-mode?         (constantly false)
                                  ws/db-workspace-namespace (constantly nil)]
        (is (= {:schema "public" :name "orders" :type :table}
               (ws.transform-hooks/workspace-transform-target
                42 {:schema "public" :name "orders" :type :table})))))))

(deftest workspace-transform-target-rewrites-schema-test
  (testing "with a provisioned WorkspaceDatabase, target's :schema and :name come from the computed to-spec, and nothing is recorded"
    (mt/with-dynamic-fn-redefs [ws/db-workspace-namespace  (constantly {:schema "ws_alice"})
                                ws.table-remapping/transform-target-remapping
                                (constantly {:db nil :schema "ws_alice" :name "public__orders"})
                                ws.table-remapping/add-transform-target-mapping!
                                (fn [& _] (throw (ex-info "rewriting the target must not record a remapping" {})))]
      (let [result (ws.transform-hooks/workspace-transform-target 42 {:schema "public" :name "orders" :type :table})]
        (is (= {:db nil :schema "ws_alice" :name "public__orders" :type :table} result)
            "schema and collision-resistant name come from the to-spec; other target keys are preserved")))))

(defn- with-instance-workspace-for-db!
  "Make the test database write to `output-schema`, so `db-workspace-namespace`
   returns `{:schema output-schema}` for it, run `body-fn`, undo it on the way out."
  [output-schema body-fn]
  (workspaces.tu/with-workspace-db! (mt/id) output-schema body-fn))

(deftest workspace-target-end-to-end-test
  (testing "end-to-end against the test app DB"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (let [target {:schema "PUBLIC" :name "ORDERS" :type :table}]
            (testing "the rewrite gives the workspace schema and the collision-resistant name, and records nothing"
              (is (= {:db nil :schema "ws_test_schema" :name "PUBLIC__ORDERS" :type :table}
                     (ws.transform-hooks/workspace-transform-target (mt/id) target)))
              (is (zero? (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))))
            (testing "recording inserts the row the rewrite pointed at, with the canonical (schema, name) on the from-side"
              (ws.transform-hooks/record-workspace-target-remapping! (mt/id) target)
              (let [row (t2/select-one :model/WorkspaceTableRemapping
                                       :database_id     (mt/id)
                                       :from_schema     "PUBLIC"
                                       :from_table_name "ORDERS")]
                (is (= "ws_test_schema" (:to_schema row)))
                (is (= "PUBLIC__ORDERS" (:to_table_name row))
                    "executor target and row agree byte-for-byte"))))
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(defn- recorded-copy
  "The `[schema table]` that the test database's remapping of `canonical` points at, or nil."
  [canonical]
  (t2/select-one-fn (juxt :to_schema :to_table_name) :model/WorkspaceTableRemapping
                    :database_id     (mt/id)
                    :from_schema     (:schema canonical)
                    :from_table_name (:name canonical)))

(defn- run-records!
  "Resolve `canonical`'s write target and record its remapping, as a run does. Returns the `[schema table]` the run
  writes."
  [canonical]
  (let [written (ws.transform-hooks/workspace-transform-target (mt/id) canonical)]
    (ws.transform-hooks/record-workspace-target-remapping! (mt/id) canonical)
    ((juxt :schema :name) written)))

(deftest run-after-a-failed-schema-change-delete-records-its-own-copy-test
  (testing "after a schema change whose remapping delete failed, a retry and a successful run leave the remapping on
            the copy that run wrote"
    (with-instance-workspace-for-db! "ws_first"
      (fn []
        (let [canonical   {:schema "PUBLIC" :name "VENUES" :type :table}
              put-schema! (fn [schema]
                            (mt/user-http-request :crowberto :put (str "database/" (mt/id))
                                                  {:settings {:database-workspace-schema schema}}))]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (run-records! canonical)
            (testing "control: a schema change whose delete succeeds"
              (put-schema! "ws_second")
              (let [written (run-records! canonical)]
                (is (= ["ws_second" "PUBLIC__VENUES"] written))
                (is (= written (recorded-copy canonical)))))
            (mt/with-dynamic-fn-redefs [ws.db/delete-table-remappings-of-database!
                                        (fn [_] (throw (ex-info "remapping delete failed" {})))]
              (put-schema! "ws_third"))
            (put-schema! "ws_third")
            (let [written (run-records! canonical)]
              (is (= ["ws_third" "PUBLIC__VENUES"] written) "premise: the run writes the new schema")
              (is (= written (recorded-copy canonical))))
            (finally
              (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))

(deftest run-recording-across-a-schema-change-leaves-the-next-run-its-own-copy-test
  (testing "a run that records while POST /current changes the schema does not stop the next run's remapping from
            pointing at its copy"
    (with-instance-workspace-for-db! "ws_first"
      (fn []
        (let [canonical   {:schema "PUBLIC" :name "VENUES" :type :table}
              enter!      (fn [schema]
                            (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current"
                                                  {:databases [{:database_id (mt/id) :schema schema}]}))
              at-insert   (promise)
              proceed     (promise)
              first-call? (atom true)
              real-upsert (mt/original-fn #'ws.db/upsert-table-remapping!)]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (run-records! canonical)
            (testing "control: a schema change with no run in progress"
              (enter! "ws_second")
              (let [written (run-records! canonical)]
                (is (= ["ws_second" "PUBLIC__VENUES"] written))
                (is (= written (recorded-copy canonical)))))
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            ;; only the run in the future records; POST /current inserts no remap row
            (mt/with-dynamic-fn-redefs [ws.db/upsert-table-remapping! (fn [& args]
                                                                        (when (compare-and-set! first-call? true false)
                                                                          (deliver at-insert true)
                                                                          @proceed)
                                                                        (apply real-upsert args))]
              (let [run (future (run-records! canonical))]
                (is (true? (deref at-insert 30000 ::timeout))
                    "premise: the run read the old schema and reached its insert")
                (try
                  (enter! "ws_third")
                  (finally
                    (deliver proceed true)))
                (is (not= ::timeout (deref run 30000 ::timeout)))))
            (let [written (run-records! canonical)]
              (is (= ["ws_third" "PUBLIC__VENUES"] written) "premise: the next run writes the new schema")
              (is (= written (recorded-copy canonical))))
            (finally
              (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))

(defn- with-stubbed-execute-multimethod!
  "Replace `transforms.i/execute!` with a stub that captures the transform map it receives.
  Returns the captured value via the supplied atom. The hook still fires before dispatch
  (wired in `transforms.execute/execute!`), so the captured target reflects the post-rewrite
  state — the question this helper answers is 'what does the per-type method actually see?'."
  [captured-atom body-fn]
  (with-redefs [transforms.i/execute! (fn [transform _opts]
                                        (reset! captured-atom transform)
                                        {:status :succeeded})]
    (body-fn)))

(deftest colliding-copy-name-is-refused-before-the-write-test
  (testing "two targets whose schema__table names collide: the second is refused with a 409, the first keeps working"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (let [first-target  {:schema "A__B" :name "C" :type :table}
                second-target {:schema "A" :name "B__C" :type :table}]
            (ws.transform-hooks/record-workspace-target-remapping! (mt/id) first-target)
            (is (= "A__B__C" (:name (ws.transform-hooks/workspace-transform-target (mt/id) first-target)))
                "the target that owns the copy still resolves to it")
            (is (= 409 (:status-code (try (ws.transform-hooks/workspace-transform-target (mt/id) second-target)
                                          nil
                                          (catch clojure.lang.ExceptionInfo e (ex-data e)))))
                "resolving the second target's copy is refused")
            (let [captured (atom nil)]
              (with-stubbed-execute-multimethod!
                captured
                (fn []
                  (is (= 409 (:status-code (try (transforms.execute/execute!
                                                 {:id     998
                                                  :source {:type :python :body "" :source-tables []}
                                                  :target {:database (mt/id) :schema "A" :name "B__C" :type "table"}})
                                                nil
                                                (catch clojure.lang.ExceptionInfo e (ex-data e)))))
                      "a run of the second target fails with the 409")))
              (is (nil? @captured)
                  "the run is refused before the executor writes"))
            (is (= 1 (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))
                "nothing was recorded for the second target"))
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(deftest python-transforms-inherit-target-rewrite-test
  (testing "Python transforms see the rewritten target via the wrapper-level gate"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (let [captured        (atom nil)
                python-transform {:id     999
                                  :source {:type :python :body "" :source-tables []}
                                  :target {:database (mt/id)
                                           :schema   "PUBLIC"
                                           :name     "FOO"
                                           :type     "table"}}]
            (with-stubbed-execute-multimethod!
              captured
              (fn []
                (transforms.execute/execute! python-transform)))
            (is (= "ws_test_schema" (get-in @captured [:target :schema]))
                "Python transform's :target.schema is rewritten before dispatch")
            (is (= "PUBLIC__FOO" (get-in @captured [:target :name]))
                ":name is rewritten to the collision-resistant warehouse identifier")
            (is (= {:database (mt/id) :schema "PUBLIC" :name "FOO" :type "table"}
                   (:workspace-canonical-target @captured))
                "the canonical target travels with the transform so the executor can record its remapping")
            (is (zero? (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))
                "the rewrite itself records nothing; the executor records after the run succeeds"))
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(defn- execute-failing-mid-run!
  "Run a Python-typed transform at `target-name` whose per-type executor throws after the target
  rewrite. Returns the number of remapping rows for the test database while it ran."
  [target-name]
  (let [rows-mid-run (atom nil)]
    (with-redefs [transforms.i/execute! (fn [_transform _opts]
                                          (reset! rows-mid-run (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))
                                          (throw (ex-info "Transform failed mid-run" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Transform failed mid-run"
                            (transforms.execute/execute!
                             {:id     997
                              :source {:type :python :body "" :source-tables []}
                              :target {:database (mt/id) :schema "PUBLIC" :name target-name :type "table"}}))))
    @rows-mid-run))

(deftest failed-run-records-no-remapping-test
  (testing "a run that fails after the target rewrite leaves no remapping row for its target"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (is (zero? (execute-failing-mid-run! "FAILS"))
              "nothing is recorded before the run succeeds")
          (is (empty? (t2/select :model/WorkspaceTableRemapping :database_id (mt/id)))
              "the failed run left no remapping row")
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(deftest failed-run-keeps-earlier-remapping-test
  (testing "a failed run leaves a remapping recorded by an earlier successful run exactly as it was"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (ws.table-remapping/add-transform-target-mapping! (mt/id) {:schema "PUBLIC" :name "SUCCEEDED"})
          (let [before (t2/select :model/WorkspaceTableRemapping :database_id (mt/id))]
            (is (= 1 (count before)))
            (execute-failing-mid-run! "SUCCEEDED")
            (is (= before (t2/select :model/WorkspaceTableRemapping :database_id (mt/id)))
                "the earlier row survives the failed run unchanged, id included"))
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(defn- with-pg-workspace-transform!
  "Postgres: with a workspace whose output schema is `iso-schema`, call `body-fn` with a native
  `SELECT 1 AS x` transform targeting `public.<table-name>`. Cleans up the remappings, the
  transform and the workspace schema.

  The transform is committed rather than made with `mt/with-temp`: a top-level `with-temp` runs
  `body-fn` in one rollback-only app-DB transaction that `future`s inherit, so concurrent runs would
  share it, and on Postgres the refused run's unique-key violation aborts it for the other run too."
  [iso-schema table-name body-fn]
  (let [spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
    (with-instance-workspace-for-db! iso-schema
      (fn []
        (let [transform (atom nil)]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (reset! transform (t2/insert-returning-instance!
                               :model/Transform
                               {:name   (str "ws-remap-" table-name)
                                :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")}
                                :target {:type :table :schema "public" :name table-name}}))
            (body-fn @transform)
            (finally
              (when-let [{transform-id :id} @transform]
                (t2/delete! :model/TransformRun :transform_id transform-id)
                (t2/delete! :model/Transform :id transform-id))
              (ws.table-remapping/clear-mappings-for-db! (mt/id))
              (jdbc/execute! spec [(format "DROP SCHEMA IF EXISTS %s CASCADE" iso-schema)]))))))))

(deftest post-success-failure-keeps-remapping-test
  (testing "a run marked succeeded whose post-run processing throws keeps its remapping"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (with-pg-workspace-transform! "ws_post_success_iso" "ws_post_success"
          (fn [transform]
            (let [real-complete (mt/original-fn #'transforms-base.u/complete-execution!)]
              (mt/with-dynamic-fn-redefs [transforms-base.u/complete-execution! (fn [transform opts]
                                                                                  (real-complete transform opts)
                                                                                  (throw (ex-info "post-run step failed" {})))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"post-run step failed"
                                      (transforms.execute/execute! transform {:run-method :manual})))))
            (is (= :succeeded (t2/select-one-fn :status :model/TransformRun :transform_id (:id transform))))
            (is (= [{:from_schema "public" :from_table_name "ws_post_success"}]
                   (t2/select [:model/WorkspaceTableRemapping :from_schema :from_table_name] :database_id (mt/id))))))))))

(deftest record-failure-fails-the-run-test
  (testing "a run whose remapping can't be recorded is marked failed, not succeeded without a remapping"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (with-pg-workspace-transform! "ws_record_fail_iso" "ws_record_fail"
          (fn [transform]
            (mt/with-dynamic-fn-redefs [transforms-base.u/record-workspace-target-remapping!
                                        (fn [_] (throw (ex-info "record failed" {})))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"record failed"
                                    (transforms.execute/execute! transform {:run-method :manual}))))
            (is (= :failed (t2/select-one-fn :status :model/TransformRun :transform_id (:id transform))))
            (is (empty? (t2/select :model/WorkspaceTableRemapping :database_id (mt/id))))))))))

(deftest delete-after-failed-first-run-drops-the-workspace-copy-test
  (testing "deleting the output table (the function behind DELETE /api/transform/:id/table) of a transform whose only run failed drops its workspace copy, not the canonical table"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (let [spec    (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              exists? (fn [schema table-name]
                        (= 1 (:count (first (jdbc/query spec ["SELECT count(*) AS count FROM information_schema.tables
                                                               WHERE table_schema = ? AND table_name = ?"
                                                              schema table-name])))))]
          (try
            (jdbc/execute! spec ["CREATE TABLE public.ws_drop_failed (id INT)"])
            (t2/insert! :model/Table {:db_id (mt/id) :schema "public" :name "ws_drop_failed" :active true})
            (with-pg-workspace-transform! "ws_drop_failed_iso" "ws_drop_failed"
              (fn [transform]
                ;; The run writes its copy, then fails before recording the remapping.
                (mt/with-dynamic-fn-redefs [transforms-base.u/record-workspace-target-remapping!
                                            (fn [_] (throw (ex-info "record failed" {})))]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"record failed"
                                        (transforms.execute/execute! transform {:run-method :manual}))))
                (is (empty? (t2/select :model/WorkspaceTableRemapping :database_id (mt/id))))
                (is (exists? "ws_drop_failed_iso" "public__ws_drop_failed")
                    "the failed run left its workspace copy behind")
                (transforms-base.u/delete-target-table! transform)
                (is (not (exists? "ws_drop_failed_iso" "public__ws_drop_failed"))
                    "the workspace copy is dropped")
                (is (exists? "public" "ws_drop_failed")
                    "the canonical table is untouched")
                (is (true? (t2/select-one-fn :active :model/Table :db_id (mt/id) :schema "public" :name "ws_drop_failed"))
                    "the canonical Table row stays active: no remapping makes it stand in for the dropped copy")))
            (finally
              (t2/delete! :model/Table :db_id (mt/id) :schema "public" :name "ws_drop_failed")
              (jdbc/execute! spec ["DROP TABLE IF EXISTS public.ws_drop_failed"]))))))))

(defn- record-deletion!
  "Run [[transforms-base.u/delete-target-table!]] on a transform targeting `target` in the test database, with the
  warehouse drop and the Table-row deactivation stubbed. Returns `{:dropped <target the driver drop got>
  :deactivated <targets whose Table row was deactivated>}`."
  [target]
  (let [dropped     (atom [])
        deactivated (atom [])]
    (with-redefs [driver/drop-transform-target!       (fn [_driver _database t] (swap! dropped conj t))
                  transforms-base.u/deactivate-table! (fn [_database t] (swap! deactivated conj t) nil)]
      (transforms-base.u/delete-target-table! {:id     1
                                               :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")}
                                               :target target}))
    {:dropped @dropped :deactivated @deactivated}))

(deftest delete-off-workspace-follows-a-remap-row-test
  (testing "off workspace mode, a leftover remap row decides the copy to drop, as it does for reads"
    (ws/clear-instance-workspace!)
    (try
      (ws.table-remapping/clear-mappings-for-db! (mt/id))
      (ws.table-remapping/add-mapping! (mt/id)
                                       {:schema "PUBLIC" :table "OFF_WS_DROP"}
                                       {:schema "LEFTOVER_COPY" :table "OFF_WS_DROP_COPY"})
      (let [target {:type :table :schema "PUBLIC" :name "OFF_WS_DROP"}]
        (is (= {:dropped     [{:type :table :schema "LEFTOVER_COPY" :name "OFF_WS_DROP_COPY"}]
                :deactivated [target]}
               (record-deletion! target))
            "the row's copy is dropped, never the canonical table, and the canonical Table row is deactivated"))
      (finally
        (ws.table-remapping/clear-mappings-for-db! (mt/id))))))

(deftest delete-off-workspace-without-a-remap-row-drops-the-canonical-table-test
  (testing "off workspace mode with no remap row, the canonical table is dropped and its Table row deactivated"
    (ws/clear-instance-workspace!)
    (ws.table-remapping/clear-mappings-for-db! (mt/id))
    (let [target {:type :table :schema "PUBLIC" :name "OFF_WS_DROP"}]
      (is (= {:dropped [target] :deactivated [target]}
             (record-deletion! target))))))

(deftest delete-in-workspace-follows-a-stale-remap-row-test
  (testing "in a workspace, a row pointing at another schema than the workspace schema still decides the copy"
    (with-instance-workspace-for-db! "ws_current_schema"
      (fn []
        (try
          (ws.table-remapping/clear-mappings-for-db! (mt/id))
          (ws.table-remapping/add-mapping! (mt/id)
                                           {:schema "PUBLIC" :table "STALE_ROW"}
                                           {:schema "ws_old_schema" :table "PUBLIC__STALE_ROW"})
          (let [target {:type :table :schema "PUBLIC" :name "STALE_ROW"}]
            (is (= {:dropped     [{:type :table :schema "ws_old_schema" :name "PUBLIC__STALE_ROW"}]
                    :deactivated [target]}
                   (record-deletion! target))
                "the row's copy in the old schema is dropped, not a table in the current workspace schema"))
          (finally
            (ws.table-remapping/clear-mappings-for-db! (mt/id))))))))

(deftest delete-in-workspace-without-a-remap-row-drops-the-computed-copy-test
  (testing "in a workspace with no remap row, the copy the transform would write to is dropped and the canonical Table row stays"
    (with-instance-workspace-for-db! "ws_current_schema"
      (fn []
        (ws.table-remapping/clear-mappings-for-db! (mt/id))
        (let [target {:type :table :schema "PUBLIC" :name "NO_ROW"}
              {:keys [dropped deactivated]} (record-deletion! target)]
          (is (= ["ws_current_schema"] (map :schema dropped)))
          (is (not= (:name target) (:name (first dropped))))
          (is (empty? deactivated)))))))

(deftest delete-off-workspace-drops-the-copy-a-remap-row-names-pg-test
  (testing "Postgres, off workspace mode: with a canonical table, a copy and a remap row, the delete drops the copy and keeps the canonical table"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (ws/clear-instance-workspace!)
        (let [spec    (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              exists? (fn [schema table-name]
                        (= 1 (:count (first (jdbc/query spec ["SELECT count(*) AS count FROM information_schema.tables
                                                               WHERE table_schema = ? AND table_name = ?"
                                                              schema table-name])))))
              transform (atom nil)]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (jdbc/execute! spec ["CREATE SCHEMA IF NOT EXISTS ws_leftover_iso"])
            (jdbc/execute! spec ["CREATE TABLE public.off_ws_drop_pg (id INT)"])
            (jdbc/execute! spec ["CREATE TABLE ws_leftover_iso.public__off_ws_drop_pg (id INT)"])
            (ws.table-remapping/add-mapping! (mt/id)
                                             {:schema "public" :table "off_ws_drop_pg"}
                                             {:schema "ws_leftover_iso" :table "public__off_ws_drop_pg"})
            (reset! transform (t2/insert-returning-instance!
                               :model/Transform
                               {:name   "off-ws-drop-pg"
                                :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")}
                                :target {:type :table :schema "public" :name "off_ws_drop_pg"}}))
            (transforms-base.u/delete-target-table! @transform)
            (is (not (exists? "ws_leftover_iso" "public__off_ws_drop_pg"))
                "the copy the remap row names is dropped")
            (is (exists? "public" "off_ws_drop_pg")
                "the canonical table is untouched")
            (finally
              (when-let [{transform-id :id} @transform]
                (t2/delete! :model/Transform :id transform-id))
              (ws.table-remapping/clear-mappings-for-db! (mt/id))
              (jdbc/execute! spec ["DROP TABLE IF EXISTS public.off_ws_drop_pg"])
              (jdbc/execute! spec ["DROP SCHEMA IF EXISTS ws_leftover_iso CASCADE"]))))))))

(deftest append-retry-after-record-failure-writes-each-row-once-test
  (testing "an incremental append run whose remapping can't be recorded fails, and its retry leaves each source row in the workspace copy once"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (let [spec       (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              iso-schema "ws_append_iso"
              copy-ids   #(map :id (jdbc/query spec [(format "SELECT id FROM %s.public__ws_append" iso-schema)]))
              transform  (atom nil)
              run-append! #(transforms.execute/execute! (t2/select-one :model/Transform :id (:id @transform))
                                                        {:run-method :manual})]
          (try
            (jdbc/execute! spec ["CREATE TABLE public.ws_append_src (id INT, ts INT)"])
            (jdbc/execute! spec ["INSERT INTO public.ws_append_src SELECT g, g FROM generate_series(1, 5) g"])
            (sync/sync-database! (mt/id) {:scan :schema})
            (with-instance-workspace-for-db! iso-schema
              (fn []
                (ws.table-remapping/clear-mappings-for-db! (mt/id))
                (let [mp       (mt/metadata-provider)
                      table-id (t2/select-one-pk :model/Table :db_id (mt/id) :schema "public" :name "ws_append_src")
                      field-id (t2/select-one-pk :model/Field :table_id table-id :name "ts")]
                  (reset! transform (t2/insert-returning-instance!
                                     :model/Transform
                                     {:name       "ws-append"
                                      :creator_id (mt/user->id :crowberto)
                                      :source     {:type                        :query
                                                   :query                       (lib/query mp (lib.metadata/table mp table-id))
                                                   :source-incremental-strategy {:type                       "checkpoint"
                                                                                 :checkpoint-filter-field-id field-id}}
                                      :target     {:type                        "table-incremental"
                                                   :schema                      "public"
                                                   :name                        "ws_append"
                                                   :target-incremental-strategy {:type "append"}}})))
                (run-append!)
                (is (= 5 (count (copy-ids))))
                (jdbc/execute! spec ["INSERT INTO public.ws_append_src SELECT g, g FROM generate_series(6, 8) g"])
                (mt/with-dynamic-fn-redefs [transforms-base.u/record-workspace-target-remapping!
                                            (fn [_] (throw (ex-info "record failed" {})))]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"record failed" (run-append!))))
                (is (= [:succeeded :failed]
                       (t2/select-fn-vec :status :model/TransformRun :transform_id (:id @transform) {:order-by [[:id :asc]]})))
                (run-append!)
                (is (= (range 1 9) (sort (copy-ids)))
                    "each source row is in the copy once")))
            (finally
              (when-let [{transform-id :id} @transform]
                (t2/delete! :model/TransformRun :transform_id transform-id)
                (t2/delete! :model/Transform :id transform-id))
              (ws.table-remapping/clear-mappings-for-db! (mt/id))
              (t2/delete! :model/Table :db_id (mt/id) :schema "public" :name "ws_append_src")
              (jdbc/execute! spec [(format "DROP SCHEMA IF EXISTS %s CASCADE" iso-schema)])
              (jdbc/execute! spec ["DROP TABLE IF EXISTS public.ws_append_src"]))))))))

(deftest refused-overlapping-run-keeps-remapping-test
  (testing "a run refused because the transform is already running leaves the running run's remapping in place"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (with-pg-workspace-transform! "ws_overlap_iso" "ws_overlap"
          (fn [transform]
            ;; Order the two runs so the refused one resolves its target first, then is held
            ;; before it asks for the run lock until the other run holds it.
            (let [refused-resolved (promise)
                  running-started  (promise)
                  refused-done     (promise)
                  refused-thread   (atom nil)
                  real-check       transforms.u/check-source-query-permissions!
                  real-base        transforms-base.i/execute-base!]
              (with-redefs [transforms.u/check-source-query-permissions!
                            (fn [& args]
                              (when (= (Thread/currentThread) @refused-thread)
                                (deliver refused-resolved true)
                                (deref running-started 60000 ::timeout))
                              (apply real-check args))
                            transforms-base.i/execute-base!
                            (fn [& args]
                              (deliver running-started true)
                              (deref refused-done 60000 ::timeout)
                              (apply real-base args))]
                (let [refused (future
                                (reset! refused-thread (Thread/currentThread))
                                (try (transforms.execute/execute! transform {:run-method :manual})
                                     :ran
                                     (catch Throwable t (:error (ex-data t)))
                                     (finally (deliver refused-done true))))
                      _       (is (not= ::timeout (deref refused-resolved 60000 ::timeout)))
                      running (future (transforms.execute/execute! transform {:run-method :manual}))]
                  (is (= :already-running (deref refused 60000 ::timeout)))
                  (is (nil? (deref running 60000 ::timeout)))))
              (is (= [{:from_schema "public" :from_table_name "ws_overlap"}]
                     (t2/select [:model/WorkspaceTableRemapping :from_schema :from_table_name] :database_id (mt/id)))
                  "the run that succeeded keeps its remapping"))))))))

(deftest no-workspace-target-handling-makes-no-app-db-calls-test
  (testing "off-workspace, rewriting and recording the target cost no app-DB calls"
    (ws/clear-instance-workspace!)
    (let [target {:database (mt/id) :schema "PUBLIC" :name "X" :type "table"}]
      (ws/instance-workspace)
      (t2/with-call-count [call-count]
        (is (= target (ws.transform-hooks/workspace-transform-target (mt/id) target)))
        (transforms-base.u/record-workspace-target-remapping!
         {:id 995 :source {:type :python :body "" :source-tables []} :target target})
        (is (zero? (call-count)))))))

(deftest non-workspaced-db-target-passthrough-via-execute-test
  (testing "When no WorkspaceDatabase is provisioned, the wrapper passes target through unchanged"
    (let [captured        (atom nil)
          python-transform {:id     998
                            :source {:type :python :body "" :source-tables []}
                            :target {:database (mt/id)
                                     :schema   "PUBLIC"
                                     :name     "BAR"
                                     :type     "table"}}]
      (with-stubbed-execute-multimethod!
        captured
        (fn []
          (transforms.execute/execute! python-transform)))
      (is (= "PUBLIC" (get-in @captured [:target :schema]))
          ":schema is unchanged when DB is not workspaced")
      (is (not (contains? @captured :workspace-canonical-target))
          "no canonical target travels with the transform, so the record step has nothing to do")
      (is (nil? (t2/select-one :model/WorkspaceTableRemapping
                               :database_id     (mt/id)
                               :from_schema     "PUBLIC"
                               :from_table_name "BAR"))
          "no WorkspaceTableRemapping row recorded for a non-workspaced DB"))))

(deftest transform-api-checks-the-workspace-target-for-existence-test
  (testing "in a workspace, POST/PUT /api/transform check the remapped target, not the canonical one"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :advanced-permissions :transforms-basic :hosting}
        (let [iso-schema "ws_target_check_iso"
              spec       (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
              query      (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")
              create!    (fn [status table-name]
                           (mt/user-http-request :crowberto :post status "transform"
                                                 {:name   (str "ws-target-check " table-name)
                                                  :source {:type "query" :query query}
                                                  :target {:type "table" :schema "public" :name table-name}}))]
          (with-instance-workspace-for-db! iso-schema
            (fn []
              (try
                (testing "create targeting an existing canonical table succeeds"
                  (create! 200 "orders")
                  (testing "and the check records no WorkspaceTableRemapping"
                    (is (zero? (t2/count :model/WorkspaceTableRemapping :database_id (mt/id))))))
                (testing "update retargeting to an existing canonical table succeeds"
                  (let [{id :id} (create! 200 "ws_target_check_new")]
                    (mt/user-http-request :crowberto :put 200 (str "transform/" id)
                                          {:target {:type "table" :schema "public" :name "products"}})))
                (testing "the workspace's own copy of the target existing is still a 409"
                  (jdbc/execute! spec [(format "CREATE SCHEMA %s; CREATE TABLE %s.public__venues (id INT)"
                                               iso-schema iso-schema)])
                  (create! 409 "venues"))
                (finally
                  (t2/delete! :model/Transform :name [:like "ws-target-check %"])
                  (jdbc/execute! spec [(format "DROP SCHEMA IF EXISTS %s CASCADE" iso-schema)]))))))))))

(deftest run-records-its-remapping-after-its-write-test
  (testing "a run records nothing before its write, and records its remapping once the write returns"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (let [rows-at-write (atom ::not-written)
              transform     (atom nil)]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (reset! transform (t2/insert-returning-instance!
                               :model/Transform
                               {:name   "ws-record-after-write"
                                :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS X")}
                                :target {:type :table :schema "PUBLIC" :name "RECORDED"}}))
            (mt/with-premium-features #{:workspaces :transforms-basic}
              (with-redefs [driver/schema-exists?             (constantly true)
                            transforms-base.i/execute-base!   (fn [& _]
                                                                (reset! rows-at-write (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))
                                                                {:status :succeeded})
                            transforms-base.u/complete-execution! (constantly nil)]
                (transforms.execute/execute! @transform {:run-method :manual})))
            (is (zero? @rows-at-write)
                "nothing is recorded before the write")
            (is (= [{:from_schema "PUBLIC" :from_table_name "RECORDED" :to_schema "ws_test_schema" :to_table_name "PUBLIC__RECORDED"}]
                   (t2/select [:model/WorkspaceTableRemapping :from_schema :from_table_name :to_schema :to_table_name] :database_id (mt/id)))
                "the remapping is recorded after the write")
            (is (= :succeeded (t2/select-one-fn :status :model/TransformRun :transform_id (:id @transform))))
            (finally
              (when-let [{transform-id :id} @transform]
                (t2/delete! :model/TransformRun :transform_id transform-id)
                (t2/delete! :model/Transform :id transform-id))
              (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))

(deftest full-create-index-failure-keeps-its-remapping-test
  (testing "a full-create run whose index step throws fails, and keeps the remapping to the copy it wrote"
    (with-instance-workspace-for-db! "ws_test_schema"
      (fn []
        (let [transform (atom nil)]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (reset! transform (t2/insert-returning-instance!
                               :model/Transform
                               {:name   "ws-index-fails"
                                :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS X")}
                                :target {:type :table :schema "PUBLIC" :name "INDEX_FAILS"}}))
            (mt/with-premium-features #{:workspaces :transforms-basic}
              (with-redefs [driver/schema-exists?                   (constantly true)
                            transforms-base.i/execute-base!         (constantly {:status :succeeded})
                            transforms-base.u/apply-target-indexes! (fn [_] (throw (ex-info "index failed" {})))
                            transforms-base.u/complete-execution!   (constantly nil)]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"index failed"
                                      (transforms.execute/execute! @transform {:run-method :manual})))))
            (is (= :failed (t2/select-one-fn :status :model/TransformRun :transform_id (:id @transform))))
            (is (= [{:from_schema "PUBLIC" :from_table_name "INDEX_FAILS" :to_schema "ws_test_schema" :to_table_name "PUBLIC__INDEX_FAILS"}]
                   (t2/select [:model/WorkspaceTableRemapping :from_schema :from_table_name :to_schema :to_table_name] :database_id (mt/id)))
                "the copy was written, so its remapping stays")
            (finally
              (when-let [{transform-id :id} @transform]
                (t2/delete! :model/TransformRun :transform_id transform-id)
                (t2/delete! :model/Transform :id transform-id))
              (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))

(defn- pg-table-exists?
  [spec schema table-name]
  (= 1 (:count (first (jdbc/query spec ["SELECT count(*) AS count FROM information_schema.tables
                                         WHERE table_schema = ? AND table_name = ?"
                                        schema table-name])))))

(deftest create-is-refused-when-only-the-workspace-copy-exists-test
  (testing "in a workspace, POST /api/transform returns 409 when the workspace copy of the target exists and the canonical table does not"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:workspaces :advanced-permissions :transforms-basic :hosting}
        (let [iso-schema "ws_copy_only_iso"
              spec       (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
          (with-instance-workspace-for-db! iso-schema
            (fn []
              (try
                (jdbc/execute! spec [(format "CREATE SCHEMA %s; CREATE TABLE %s.public__ws_copy_only (id INT)"
                                             iso-schema iso-schema)])
                (is (not (pg-table-exists? spec "public" "ws_copy_only")))
                (is (pg-table-exists? spec iso-schema "public__ws_copy_only"))
                (mt/user-http-request :crowberto :post 409 "transform"
                                      {:name   "ws-copy-only"
                                       :source {:type "query" :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")}
                                       :target {:type "table" :schema "public" :name "ws_copy_only"}})
                (finally
                  (t2/delete! :model/Transform :name "ws-copy-only")
                  (jdbc/execute! spec [(format "DROP SCHEMA IF EXISTS %s CASCADE" iso-schema)]))))))))))

(deftest delete-transform-table-never-drops-the-canonical-target-on-a-workspace-instance-test
  (testing "on a workspace instance, DELETE /api/transform/:id/table drops the workspace copy or refuses; it never drops the canonical table"
    ;; :hosting with :transforms-basic turns transforms on without a write to `transforms-enabled`.
    (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
      (let [mp     (mt/metadata-provider)
            query  (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            drops  (atom [])
            delete (fn [transform-id]
                     (reset! drops [])
                     (with-redefs [driver/drop-transform-target! (fn [_driver _database target]
                                                                   (swap! drops conj (select-keys target [:schema :name])))]
                       (mt/user-http-request-full-response :crowberto :delete (str "transform/" transform-id "/table"))))]
        (with-instance-workspace-for-db! "ws"
          (fn []
            (try
              (testing "with a remap row for the target, the drop names the workspace copy"
                (let [target {:type "table" :schema "PUBLIC" :name "t3a_with_row"}]
                  (mt/with-temp [:model/Transform transform {:name "t3a with row" :source {:type :query :query query} :target target}]
                    (ws.table-remapping/clear-mappings-for-db! (mt/id))
                    (ws.table-remapping/add-transform-target-mapping! (mt/id) target)
                    (delete (:id transform))
                    (is (= [{:schema "ws" :name "PUBLIC__t3a_with_row"}] @drops)))))
              (testing "with no remap row for the target, the canonical table is not dropped"
                (let [target {:type "table" :schema "PUBLIC" :name "t3a_no_row"}]
                  (mt/with-temp [:model/Transform transform {:name "t3a no row" :source {:type :query :query query} :target target}]
                    (ws.table-remapping/clear-mappings-for-db! (mt/id))
                    (delete (:id transform))
                    (is (not-any? #{{:schema "PUBLIC" :name "t3a_no_row"}} @drops)
                        (str "drops recorded: " (pr-str @drops)))
                    (testing "and the drop names the workspace copy the transform would write to"
                      (is (= [{:schema "ws" :name "PUBLIC__t3a_no_row"}] @drops))))))
              (finally
                (ws.table-remapping/clear-mappings-for-db! (mt/id))))))
        (testing "with a remap row to another schema than the database's workspace schema, the drop names the row's copy"
          (with-instance-workspace-for-db! "ws_new"
            (fn []
              (let [target {:type "table" :schema "PUBLIC" :name "t3a_stale_row"}]
                (mt/with-temp [:model/Transform transform {:name "t3a stale row" :source {:type :query :query query} :target target}]
                  (try
                    (ws.table-remapping/clear-mappings-for-db! (mt/id))
                    (t2/insert! :model/WorkspaceTableRemapping {:database_id (mt/id) :from_db "" :from_schema "PUBLIC"
                                                                :from_table_name "t3a_stale_row"
                                                                :to_db "" :to_schema "ws_old" :to_table_name "PUBLIC__t3a_stale_row"})
                    (is (= 204 (:status (delete (:id transform)))))
                    (is (= [{:schema "ws_old" :name "PUBLIC__t3a_stale_row"}] @drops))
                    (finally
                      (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))
        (testing "when the database has no workspace schema, the request gets a 400 and nothing is dropped"
          (let [target {:type "table" :schema "PUBLIC" :name "t3a_no_schema"}]
            (mt/with-temp [:model/Transform transform {:name "t3a no schema" :source {:type :query :query query} :target target}]
              (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
                (try
                  (ws.settings/workspaces-enabled! true)
                  (is (= 400 (:status (delete (:id transform)))))
                  (is (= [] @drops))
                  (finally
                    (ws/clear-instance-workspace!)))))))
        (testing "off a workspace instance, the canonical table is dropped"
          (let [target {:type "table" :schema "PUBLIC" :name "t3a_off_workspace"}]
            (mt/with-temp [:model/Transform transform {:name "t3a off workspace" :source {:type :query :query query} :target target}]
              (is (false? (ws/workspace-mode?)))
              (is (= 204 (:status (delete (:id transform)))))
              (is (= [{:schema "PUBLIC" :name "t3a_off_workspace"}] @drops)))))))))

(deftest delete-transform-table-drops-the-copy-of-a-leftover-remap-row-outside-workspace-mode-test
  (testing "outside workspace mode, DELETE /api/transform/:id/table with a remap row for the target drops the row's copy, not the canonical table"
    ;; :hosting with :transforms-basic turns transforms on without a write to `transforms-enabled`.
    (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
      (let [mp     (mt/metadata-provider)
            query  (lib/query mp (lib.metadata/table mp (mt/id :venues)))
            target {:type "table" :schema "PUBLIC" :name "t3a_leftover_row"}
            drops  (atom [])]
        (mt/with-temp [:model/Transform transform {:name "t3a leftover row" :source {:type :query :query query} :target target}]
          (try
            (ws.table-remapping/clear-mappings-for-db! (mt/id))
            (t2/insert! :model/WorkspaceTableRemapping {:database_id (mt/id) :from_db "" :from_schema "PUBLIC"
                                                        :from_table_name "t3a_leftover_row"
                                                        :to_db "" :to_schema "ws_old" :to_table_name "PUBLIC__t3a_leftover_row"})
            (is (false? (ws/workspace-mode?)))
            (with-redefs [driver/drop-transform-target! (fn [_driver _database target]
                                                          (swap! drops conj (select-keys target [:schema :name])))]
              (is (= 204 (:status (mt/user-http-request-full-response
                                   :crowberto :delete (str "transform/" (:id transform) "/table"))))))
            (is (= [{:schema "ws_old" :name "PUBLIC__t3a_leftover_row"}] @drops))
            (finally
              (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))

(deftest workspace-transform-target-with-the-schema-cleared-mid-call-is-not-the-canonical-target-test
  (testing "a database-workspace-schema cleared while workspace-transform-target runs gives a refusal or the workspace
            copy, never the canonical target"
    (with-instance-workspace-for-db! "ws_cleared"
      (fn []
        (let [canonical {:schema "PUBLIC" :name "VENUES" :type :table}
              resolve!  #(try
                           (ws.transform-hooks/workspace-transform-target (mt/id) canonical)
                           (catch clojure.lang.ExceptionInfo _
                             :refused))
              real-read (mt/original-fn #'ws/db-workspace-namespace)]
          (testing "control: with the schema in place, the target is the workspace copy"
            (is (= {:db nil :schema "ws_cleared" :name "PUBLIC__VENUES" :type :table} (resolve!))))
          (let [first-read (promise)
                proceed    (promise)
                reads      (atom 0)]
            (mt/with-dynamic-fn-redefs [ws/db-workspace-namespace (fn [db-id]
                                                                    (let [result (real-read db-id)]
                                                                      (when (= 1 (swap! reads inc))
                                                                        (deliver first-read true)
                                                                        @proceed)
                                                                      result))]
              (let [call (future (resolve!))]
                (is (true? (deref first-read 30000 ::timeout)) "premise: the call read the schema once")
                (try
                  (mt/user-http-request :crowberto :put 200 (str "database/" (mt/id))
                                        {:settings {:database-workspace-schema nil}})
                  (finally
                    (deliver proceed true)))
                (is (nil? (real-read (mt/id))) "premise: the schema is cleared")
                (is (not= canonical (deref call 30000 ::timeout)))))))))))

(deftest run-whose-remappings-are-deleted-before-its-sync-registers-no-workspace-table-test
  (testing "a run whose database's remap rows are deleted by a schema change between its record and its sync keeps
            the Table rows at the canonical schema"
    (mt/test-driver :h2
      (mt/with-premium-features #{:workspaces :transforms-basic :hosting}
        (let [transform  (atom nil)
              copy-name  "PUBLIC__WS_SYNC_RACE"
              table-rows #(t2/select-fn-set :schema :model/Table :db_id (mt/id) :name [:in ["WS_SYNC_RACE" copy-name]])
              ;; the warehouse write is stubbed (H2 has no :transforms/table); the record and the post-run sync are real
              run!       #(with-redefs [driver/schema-exists?           (constantly true)
                                        transforms-base.i/execute-base! (constantly {:status :succeeded})]
                            (transforms.execute/execute! @transform {:run-method :manual}))]
          (with-instance-workspace-for-db! "ws_sync_race_a"
            (fn []
              (try
                (ws.table-remapping/clear-mappings-for-db! (mt/id))
                (reset! transform (t2/insert-returning-instance!
                                   :model/Transform
                                   {:name   "ws-sync-race"
                                    :source {:type :query :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS X")}
                                    :target {:type :table :schema "PUBLIC" :name "WS_SYNC_RACE"}}))
                (testing "control: with no schema change during the run, the Table row is the canonical one"
                  (run!)
                  (is (= :succeeded (t2/select-one-fn :status :model/TransformRun :transform_id (:id @transform)
                                                      {:order-by [[:id :desc]]})))
                  (is (= #{"PUBLIC"} (table-rows))))
                (let [real-succeed (mt/original-fn #'transform-run/succeed-started-run!)]
                  (mt/with-dynamic-fn-redefs [transform-run/succeed-started-run!
                                              (fn [& args]
                                                (u/prog1 (apply real-succeed args)
                                                  (mt/user-http-request :crowberto :put 200 (str "database/" (mt/id))
                                                                        {:settings {:database-workspace-schema "ws_sync_race_b"}})))]
                    (run!)))
                (is (zero? (t2/count :model/WorkspaceTableRemapping :database_id (mt/id)))
                    "premise: the schema change deleted the remap rows")
                (is (= #{"PUBLIC"} (table-rows))
                    "no Table row is registered for the workspace copy")
                (is (= "PUBLIC" (t2/select-one-fn :schema :model/Table :id (t2/select-one-fn :target_table_id :model/Transform
                                                                                             :id (:id @transform))))
                    "the transform's target table is still the canonical one")
                (finally
                  (when-let [{transform-id :id} @transform]
                    (t2/delete! :model/TransformRun :transform_id transform-id)
                    (t2/delete! :model/Transform :id transform-id))
                  (t2/delete! :model/Table :db_id (mt/id) :name [:in ["WS_SYNC_RACE" copy-name]])
                  (ws.table-remapping/clear-mappings-for-db! (mt/id)))))))))))

(deftest rewrite-native-sql-for-workspace-names-without-a-schema-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :default_schema "public"}]
    (ws.table-remapping/add-mapping! db-id {:schema "public" :table "orders"} {:schema "ws" :table "public__orders"})
    (ws.table-remapping/add-mapping! db-id {:schema "sales" :table "people"} {:schema "ws" :table "sales__people"})
    (let [rewritten #(ws.transform-hooks/rewrite-native-sql-for-workspace :postgres db-id %)]
      (testing "a table of the default schema is its copy"
        (is (= "SELECT id FROM \"ws\".\"public__orders\"" (rewritten "SELECT id FROM orders"))))
      (testing "a name that may be a copied table of another schema is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"people without its schema"
                              (rewritten "SELECT id FROM people")))))))
