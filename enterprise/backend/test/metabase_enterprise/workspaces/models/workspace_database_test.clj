(ns metabase-enterprise.workspaces.models.workspace-database-test
  "Tests for the `:model/Database` pre-delete hook that reconciles workspace_database
   rows before deletion.

   Background: `workspace_database.database_id -> metabase_database.id` used to be
   ON DELETE CASCADE, which silently removed the row when the parent Database was
   deleted — orphaning any `:provisioned` warehouse schemas/users because the 409
   guard in `delete-workspace!` was never consulted. We switched the FK to
   RESTRICT, which requires the app-side to reconcile rows explicitly: refuse the
   delete if any row is `:provisioned`, otherwise delete the `:unprovisioned`
   rows so the FK is satisfied."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.models.workspace]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- with-tracked-ids [f]
  (let [ids (atom {:dbs #{} :workspaces #{} :workspace-dbs #{}})]
    (try
      (f (fn track-db!  [id] (swap! ids update :dbs            conj id))
         (fn track-ws!  [id] (swap! ids update :workspaces     conj id))
         (fn track-wsd! [id] (swap! ids update :workspace-dbs  conj id)))
      (finally
        ;; Manual cleanup in reverse-FK order: wsd rows first, then workspaces, then dbs.
        (when-let [wsd-ids (seq (:workspace-dbs @ids))]
          (try (t2/delete! (t2/table-name :model/WorkspaceDatabase) :id [:in wsd-ids]) (catch Throwable _ nil)))
        (when-let [ws-ids (seq (:workspaces @ids))]
          (try (t2/delete! :model/Workspace :id [:in ws-ids]) (catch Throwable _ nil)))
        (when-let [db-ids (seq (:dbs @ids))]
          ;; Use raw table to bypass our pre-delete hook during teardown, in case
          ;; the test left behind state the hook would refuse.
          (try (t2/delete! (t2/table-name :model/WorkspaceDatabase) :database_id [:in db-ids]) (catch Throwable _ nil))
          (try (t2/delete! (t2/table-name :model/Database) :id [:in db-ids]) (catch Throwable _ nil)))))))

(deftest pre-delete-refuses-database-with-initialized-workspace-databases-test
  (testing "deleting a Database with an :provisioned WorkspaceDatabase child raises 409 and leaves state untouched"
    (mt/with-premium-features #{:workspaces}
      (with-tracked-ids
        (fn [track-db! track-ws! track-wsd!]
          (let [db-id  (t2/insert-returning-pk! :model/Database
                                                {:name "pre-delete-refuse-initialized-db"
                                                 :engine :h2 :details {}
                                                 :created_at [:now] :updated_at [:now]})
                _      (track-db! db-id)
                ws-id  (t2/insert-returning-pk! :model/Workspace
                                                {:name "pre-delete-refuse-initialized-ws"})
                _      (track-ws! ws-id)
                wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                                {:workspace_id ws-id
                                                 :database_id  db-id
                                                 :database_details {}
                                                 :output_namespace ""
                                                 :input_schemas    []
                                                 :status :provisioned})]
            (track-wsd! wsd-id)
            (let [thrown (try (database/delete-databases! [db-id]) nil
                              (catch Throwable t t))]
              (is (some? thrown)
                  "deletion of a Database with initialized workspace_database children must throw")
              (is (= 409 (:status-code (ex-data thrown)))
                  "the exception must surface as a 409 so the API layer returns Conflict, not 500")
              (is (true? (t2/exists? :model/Database :id db-id))
                  "Database row must still exist after the refused delete")
              (is (true? (t2/exists? :model/WorkspaceDatabase :id wsd-id))
                  "WorkspaceDatabase row must still exist after the refused delete"))))))))

(deftest stub-refuses-database-with-active-workspace-databases-test
  (testing "turning a Database with a :provisioned WorkspaceDatabase into a stub raises 409 and leaves it untouched"
    (with-tracked-ids
      (fn [track-db! track-ws! track-wsd!]
        (let [db-id  (t2/insert-returning-pk! :model/Database
                                              {:name       "stub-refuse-provisioned-db"
                                               :engine     :h2
                                               :details    {:db "nest"}
                                               :created_at [:now]
                                               :updated_at [:now]})
              _      (track-db! db-id)
              ws-id  (t2/insert-returning-pk! :model/Workspace {:name "stub-refuse-provisioned-ws"})
              _      (track-ws! ws-id)
              wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                              {:workspace_id     ws-id
                                               :database_id      db-id
                                               :database_details {}
                                               :output_namespace ""
                                               :input_schemas    []
                                               :status           :provisioned})]
          (track-wsd! wsd-id)
          (is (= 409 (:status-code (ex-data (try (database/stub-databases! [db-id]) nil
                                                 (catch Throwable t t))))))
          (is (=? {:details {:db "nest"} :is_stub false}
                  (t2/select-one :model/Database :id db-id)))
          (testing "an :unprovisioned row does not refuse it"
            (t2/update! :model/WorkspaceDatabase :id wsd-id {:status :unprovisioned})
            (database/stub-databases! [db-id])
            (is (=? {:details {} :is_stub true}
                    (t2/select-one :model/Database :id db-id)))
            (is (t2/exists? :model/WorkspaceDatabase :id wsd-id))))))))

(deftest pre-delete-cleans-up-uninitialized-workspace-databases-test
  (testing "deleting a Database whose only workspace_database children are :unprovisioned succeeds"
    ;; The FK is RESTRICT; the pre-delete hook must remove those rows so the delete
    ;; can proceed. Semantically this preserves the old CASCADE-like ergonomics for the
    ;; safe case (nothing provisioned on the warehouse side).
    (mt/with-premium-features #{:workspaces}
      (with-tracked-ids
        (fn [track-db! track-ws! track-wsd!]
          (let [db-id  (t2/insert-returning-pk! :model/Database
                                                {:name "pre-delete-cleanup-uninitialized-db"
                                                 :engine :h2 :details {}
                                                 :created_at [:now] :updated_at [:now]})
                _      (track-db! db-id)
                ws-id  (t2/insert-returning-pk! :model/Workspace
                                                {:name "pre-delete-cleanup-uninitialized-ws"})
                _      (track-ws! ws-id)
                wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                                {:workspace_id ws-id
                                                 :database_id  db-id
                                                 :database_details {}
                                                 :output_namespace ""
                                                 :input_schemas    []
                                                 :status :unprovisioned})]
            (track-wsd! wsd-id)
            (database/delete-databases! [db-id])
            (is (false? (t2/exists? :model/Database :id db-id))
                "Database row is gone after successful delete")
            (is (false? (t2/exists? :model/WorkspaceDatabase :id wsd-id))
                "pre-delete hook must have removed the uninitialized workspace_database row first")))))))

(deftest fk-restrict-is-defense-in-depth-test
  (testing "FK constraint blocks cascade-delete of an :provisioned workspace_database even if the app-level hook is bypassed"
    ;; `(t2/delete! (t2/table-name :model/Database) ...)` against the raw table name bypasses the
    ;; `before-delete` hook (per toucan2 docs). The FK must still refuse the delete so
    ;; the warehouse schema isn't silently orphaned by a path that doesn't know about
    ;; the workspace invariants.
    (mt/with-premium-features #{:workspaces}
      (with-tracked-ids
        (fn [track-db! track-ws! track-wsd!]
          (let [db-id  (t2/insert-returning-pk! :model/Database
                                                {:name "fk-restrict-defense-db"
                                                 :engine :h2 :details {}
                                                 :created_at [:now] :updated_at [:now]})
                _      (track-db! db-id)
                ws-id  (t2/insert-returning-pk! :model/Workspace
                                                {:name "fk-restrict-defense-ws"})
                _      (track-ws! ws-id)
                wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                                {:workspace_id ws-id
                                                 :database_id  db-id
                                                 :database_details {}
                                                 :output_namespace ""
                                                 :input_schemas    []
                                                 :status :provisioned})]
            (track-wsd! wsd-id)
            (let [thrown (try (t2/delete! (t2/table-name :model/Database) :id db-id) nil
                              (catch Throwable t t))]
              (is (some? thrown)
                  "raw-table delete must still throw — the FK enforces the invariant at the DB layer")
              (is (true? (t2/exists? :model/WorkspaceDatabase :id wsd-id))
                  "WorkspaceDatabase row must survive the refused raw delete"))))))))

;;; ========================================= Permission predicates =========================================
;;;
;;; All WorkspaceDatabase permission predicates are superuser-only.

(defmacro ^:private with-normal-user [& body]
  `(mt/with-test-user :rasta ~@body))

(defmacro ^:private with-admin [& body]
  `(mt/with-test-user :crowberto ~@body))

(defmacro ^:private with-data-analyst [& body]
  `(perms.test-util/with-data-analyst-role! (mt/user->id :rasta)
     (mt/with-test-user :rasta ~@body)))

(deftest can-read?-test
  (testing "WorkspaceDatabase `mi/can-read?`"
    (mt/with-temp [:model/Workspace         {ws-id :id} {}
                   :model/WorkspaceDatabase wsd         {:workspace_id ws-id}]
      (testing "non-superuser — false"
        (with-normal-user (is (false? (mi/can-read? (t2/hydrate wsd :can_read))))))
      (testing "Data Analyst (non-superuser) — false"
        (with-data-analyst (is (false? (mi/can-read? (t2/hydrate wsd :can_read))))))
      (testing "superuser — true"
        (with-admin (is (true? (mi/can-read? (t2/hydrate wsd :can_read)))))))))

(deftest can-create?-test
  (testing "WorkspaceDatabase `mi/can-create?`"
    (testing "non-superuser — false"
      (with-normal-user (is (false? (mi/can-create? :model/WorkspaceDatabase {:database_id (mt/id)})))))
    (testing "Data Analyst (non-superuser) — false"
      (with-data-analyst
        (is (false? (mi/can-create? :model/WorkspaceDatabase {:database_id (mt/id)})))))
    (testing "superuser — true"
      (with-admin
        (is (true? (mi/can-create? :model/WorkspaceDatabase {:database_id (mt/id)})))))))

(deftest can-write?-test
  (testing "WorkspaceDatabase `mi/can-write?`"
    (mt/with-temp [:model/Workspace         {ws-id :id} {}
                   :model/WorkspaceDatabase wsd         {:workspace_id ws-id}]
      (testing "non-superuser — false"
        (with-normal-user (is (false? (mi/can-write? (t2/hydrate wsd :can_write))))))
      (testing "Data Analyst (non-superuser) — false"
        (with-data-analyst (is (false? (mi/can-write? (t2/hydrate wsd :can_write))))))
      (testing "superuser — true"
        (with-admin (is (true? (mi/can-write? (t2/hydrate wsd :can_write)))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-premium-features #{:workspaces}
    (mt/with-temp [:model/Workspace {workspace-id :id} {}
                   :model/Database {d1 :id} {}
                   :model/Database {d2 :id} {}
                   :model/Database {d3 :id} {}
                   :model/Database {d4 :id} {}
                   :model/Database {d5 :id} {}
                   :model/Database {d6 :id} {}
                   :model/Database {d7 :id} {}]
      (let [database-ids [d1 d2 d3 d4 d5 d6 d7]
            rows         (fn [ids]
                           (mapv (fn [database-id]
                                   {:workspace_id     workspace-id
                                    :database_id      database-id
                                    :input_schemas    []
                                    :database_details {}
                                    :output_namespace ""})
                                 ids))
            clean!       #(workspace-database/delete-workspace-databases-of-databases! database-ids)
            counted      (fn [ids write!]
                           (clean!)
                           (write! ids))]
        (try
          (testing "creating workspace databases"
            (let [create! (fn [ids] (events.tu/statement-count! #(workspace-database/create-workspace-databases! (rows ids))))]
              (counted (take 1 database-ids) create!)
              (is (= (counted (take 2 database-ids) create!) (counted (take 6 database-ids) create!)))))
          (testing "deleting workspace databases by id"
            (let [delete! (fn [ids]
                            (clean!)
                            (workspace-database/create-workspace-databases! (rows ids))
                            (let [wsd-ids (t2/select-pks-vec :model/WorkspaceDatabase :database_id [:in ids])]
                              (events.tu/statement-count! #(workspace-database/delete-workspace-databases! wsd-ids))))]
              (delete! (take 1 database-ids))
              (is (= (delete! (take 2 database-ids)) (delete! (take 6 database-ids))))))
          (testing "deleting the workspace databases of databases, some not yet having any"
            (let [delete! (fn [ids]
                            (clean!)
                            (workspace-database/create-workspace-databases! (rows (take-nth 2 ids)))
                            (events.tu/statement-count! #(workspace-database/delete-workspace-databases-of-databases! ids)))]
              (delete! (take 1 database-ids))
              (is (= (delete! (take 2 database-ids)) (delete! (take 6 database-ids))))))
          (finally (clean!)))))))
