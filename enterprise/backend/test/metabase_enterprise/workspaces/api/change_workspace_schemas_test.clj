(ns metabase-enterprise.workspaces.api.change-workspace-schemas-test
  "Tests of POST /api/ee/workspace-manager/:id/schemas against committed rows. No `mt/with-temp`: it opens an
  app-DB transaction that futures inherit, so the per-row cluster lock would not exclude a second thread."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- recording-provisioner [calls]
  (reify provisioning/Provisioner
    (details [_ _ _ _] {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ s] (swap! calls conj [:grant (vec s)]) nil)
    (revoke! [_ _ _ _ s] (swap! calls conj [:revoke (vec s)]) nil)
    (destroy! [_ _ _ _] (swap! calls conj [:destroy]) nil)))

(defn- do-with-provisioned-row
  "Insert a Database of `engine`, active Tables in `schemas`, a Workspace and a `:provisioned` WorkspaceDatabase with
  `input-schemas`, call `(f ids)`, then delete what remains."
  [engine schemas input-schemas f]
  (let [db-id (t2/insert-returning-pk! :model/Database {:name (str "gap-" (random-uuid)) :engine engine :details {}
                                                        :settings {:database-enable-workspaces true}})
        ws-id (t2/insert-returning-pk! :model/Workspace {:name (str "gap-" (random-uuid)) :creator_id (mt/user->id :crowberto)})]
    (try
      (doseq [s schemas] (t2/insert! :model/Table {:db_id db-id :schema s :name (str "t_" s) :active true}))
      (let [wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                            {:workspace_id ws-id :database_id db-id :input_schemas input-schemas
                                             :output_namespace "mb_iso_gap" :status :provisioned
                                             :database_details {:user "gap_user" :password "pw"}})]
        (f {:db-id db-id :ws-id ws-id :wsd-id wsd-id :url (str "ee/workspace-manager/" ws-id "/schemas")}))
      (finally
        (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)
        (t2/delete! :model/Workspace :id ws-id)
        (t2/delete! :model/Table :db_id db-id)
        (t2/delete! :model/Database :id db-id)))))

(deftest delete-between-status-check-and-lock-test
  (testing "a delete that finishes after the request's first status check, before it takes the lock: 404, and no
            grant reaches the warehouse of the torn-down workspace"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id ws-id url]}]
         (let [calls   (atom [])
               entered (promise)
               release (promise)
               orig    ws.db/database
               armed   (atom true)]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls)
                         ;; the first call is the one between the pre-lock status check and the lock
                         ws.db/database (fn [id]
                                          (when (compare-and-set! armed true false)
                                            (deliver entered true)
                                            (deref release 30000 :timeout))
                                          (orig id))]
             (let [change (future (mt/user-http-request-full-response :crowberto :post url
                                                                      {:database_id db-id :add ["raw"]}))]
               (is (true? (deref entered 30000 :timeout)))
               (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))
               (deliver release true)
               (is (=? {:status 404} (deref change 30000 :timeout)))
               (is (= [[:destroy]] @calls))))))))))

(deftest driver-without-schemas-keeps-empty-list-test
  (testing "on a driver without schemas (MySQL), a request that leaves input_schemas empty is not refused"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :mysql [] []
       (fn [{:keys [db-id wsd-id url]}]
         (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []))]
           (is (=? {:databases [{:input_schemas []}]}
                   (mt/user-http-request :crowberto :post 200 url {:database_id db-id})))
           (is (= [] (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id)))))))))

(deftest mysql-remove-is-a-client-error-test
  (testing "on MySQL a remove naming any schema is a 400 that reaches no driver method, which MySQL lacks"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :mysql [] []
       (fn [{:keys [db-id url]}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls)]
             (mt/user-http-request :crowberto :post 400 url {:database_id db-id :remove ["anything"]})
             (is (= [] @calls)))))))))

(deftest stale-provisioning-row-is-not-busy-test
  (mt/with-premium-features #{:workspaces}
    (do-with-provisioned-row
     :postgres ["public" "raw"] ["public"]
     (fn [{:keys [db-id wsd-id url]}]
       (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []))]
         (testing "a :provisioning row updated just now is busy"
           (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status :provisioning :updated_at (t/offset-date-time)})
           (is (=? {:error-code "workspace_busy"}
                   (mt/user-http-request :crowberto :post 409 url {:database_id db-id :add ["raw"]}))))
         (testing "a :provisioning row last updated two hours ago, which DELETE treats as crashed, is not provisioned"
           (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status     :provisioning
                                                              :updated_at (t/minus (t/offset-date-time) (t/hours 2))})
           (is (= :provisioning (t2/select-one-fn :status :model/WorkspaceDatabase :id wsd-id)))
           (is (=? {:error-code "workspace_database_not_provisioned"}
                   (mt/user-http-request :crowberto :post 409 url {:database_id db-id :add ["raw"]})))))))))

(defn- warehouse-provisioner
  "A provisioner whose warehouse is the atom `granted`, a set of schemas: `revoke!` removes schemas from it, and
  `grant!` adds them, or throws when `(fail-grant? schemas)` is true."
  [granted fail-grant?]
  (reify provisioning/Provisioner
    (details [_ _ _ _] {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ s]
      (when (fail-grant? s)
        (throw (ex-info "grant failed" {:schemas s})))
      (swap! granted into s)
      nil)
    (revoke! [_ _ _ _ s] (swap! granted #(reduce disj % s)) nil)
    (destroy! [_ _ _ _] nil)))

(deftest repeated-request-repairs-failed-grant-test
  (mt/with-premium-features #{:workspaces}
    (doseq [[desc fail-grant?] [["a grant that fails once, then succeeds"
                                 (let [failed (atom false)]
                                   (fn [s] (and (some #{"bad"} s) (compare-and-set! failed false true))))]
                                ["a grant that fails every time"
                                 (fn [s] (boolean (some #{"bad"} s)))]]]
      (testing (str desc ": after the same request is sent again, the row's input_schemas match what the warehouse grants")
        (do-with-provisioned-row
         :postgres ["a" "b" "bad"] ["a" "b"]
         (fn [{:keys [db-id wsd-id url]}]
           (let [granted (atom #{"a" "b"})
                 request {:database_id db-id :add ["bad"] :remove ["b"]}]
             (with-redefs [provisioning/dispatching-provisioner (warehouse-provisioner granted fail-grant?)]
               (testing "the first request fails after the revoke"
                 (is (<= 400 (:status (mt/user-http-request-full-response :crowberto :post url request))))
                 (is (= #{"a"} @granted)))
               (mt/user-http-request-full-response :crowberto :post url request)
               (is (= @granted
                      (set (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id))))))))))))

(deftest refuses-at-once-while-a-create-runs-test
  (testing "while a create holds the per-row lock in init!, a schema change answers 409 workspace_busy at once, without
            waiting for the lock"
    (mt/with-premium-features #{:workspaces}
      (let [db-id    (t2/insert-returning-pk! :model/Database {:name (str "busy-" (random-uuid)) :engine :postgres
                                                               :details {} :settings {:database-enable-workspaces true}})
            ws-name  (str "busy-" (random-uuid))
            started  (promise)
            release  (promise)
            blocking (reify provisioning/Provisioner
                       (details [_ _ _ _] {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "pw"}})
                       (init! [_ _ _ _] (deliver started true) (deref release 60000 nil) nil)
                       (grant! [_ _ _ _ _] nil)
                       (revoke! [_ _ _ _ _] nil)
                       (destroy! [_ _ _ _] nil))]
        (try
          (t2/insert! :model/Table {:db_id db-id :schema "public" :name "t" :active true})
          (with-redefs [provisioning/dispatching-provisioner blocking]
            (let [create (future (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                       {:name ws-name :database_ids [db-id]}))]
              (try
                (is (true? (deref started 30000 false)) "the create reached init!")
                (let [ws-id   (t2/select-one-pk :model/Workspace :name ws-name)
                      started (System/nanoTime)
                      body    (mt/user-http-request :crowberto :post 409 (str "ee/workspace-manager/" ws-id "/schemas")
                                                    {:database_id db-id :add ["public"]})]
                  (is (=? {:error-code "workspace_busy"} body))
                  (is (< (/ (- (System/nanoTime) started) 1e9) 10) "answered without waiting for the create's lock"))
                (finally
                  (deliver release true)
                  (deref create 30000 nil)))))
          (finally
            (let [ws-ids (t2/select-pks-vec :model/Workspace :name ws-name)]
              (when (seq ws-ids)
                (t2/delete! :model/WorkspaceDatabase :workspace_id [:in ws-ids])
                (t2/delete! :model/Workspace :id [:in ws-ids])))
            (t2/delete! :model/Table :db_id db-id)
            (t2/delete! :model/Database :id db-id)))))))

(deftest grant-failure-after-revoke-keeps-an-input-schema-test
  (testing "when a request replaces the only input schema and the grant fails after the revoke, the row keeps at least
            one input schema, as every other path on a driver with schemas does"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["a" "b"] ["a"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [granted (atom #{"a"})]
           (with-redefs [provisioning/dispatching-provisioner (warehouse-provisioner granted (fn [s] (boolean (some #{"b"} s))))]
             (testing "premise: the request fails after the revoke ran"
               (is (<= 400 (:status (mt/user-http-request-full-response :crowberto :post url
                                                                        {:database_id db-id :add ["b"] :remove ["a"]}))))
               (is (= #{} @granted)))
             (testing "control: the same request with a grant that succeeds records [\"b\"]"
               (with-redefs [provisioning/dispatching-provisioner (warehouse-provisioner (atom #{}) (constantly false))]
                 (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:input_schemas ["a"]})
                 (is (=? {:databases [{:input_schemas ["b"]}]}
                         (mt/user-http-request :crowberto :post 200 url {:database_id db-id :add ["b"] :remove ["a"]})))
                 (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:input_schemas ["a"]})))
             (testing "claim: after the failed grant the row still lists an input schema"
               (mt/user-http-request-full-response :crowberto :post url {:database_id db-id :add ["b"] :remove ["a"]})
               (is (seq (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id)))))))))))

(deftest repeat-after-a-failed-grant-leaves-out-applied-removes-test
  (testing "after a failed grant took a removed schema out of the list, and that schema has since lost its synced
            tables, the same request is refused (400), and the request without the applied remove applies the add"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["a" "gone" "y"] ["a" "gone"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [granted (atom #{"a" "gone"})
               failed  (atom false)
               request {:database_id db-id :add ["y"] :remove ["gone"]}]
           (with-redefs [provisioning/dispatching-provisioner
                         (warehouse-provisioner granted (fn [_] (compare-and-set! failed false true)))]
             (testing "the first request revokes gone, then its grant fails"
               (is (<= 500 (:status (mt/user-http-request-full-response :crowberto :post url request))))
               (is (= ["a"] (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id))))
             (t2/delete! :model/Table :db_id db-id :schema "gone")
             (testing "the same request again is refused, naming the remove it already applied"
               (is (re-find #"no synced tables in: gone\."
                            (mt/user-http-request :crowberto :post 400 url request))))
             (testing "without that remove, the request adds y"
               (is (=? {:databases [{:input_schemas ["a" "y"]}]}
                       (mt/user-http-request :crowberto :post 200 url (dissoc request :remove))))
               (is (= #{"a" "y"} @granted))))))))))

(deftest setting-turned-off-while-waiting-for-the-lock-test
  (testing "workspaces turned off for the database after the request's checks before the lock, and
            before it takes the lock: the add is refused (400) and no grant reaches the warehouse"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [calls   (atom [])
               entered (promise)
               release (promise)
               orig    workspace-database/database-input-schemas
               armed   (atom true)]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls)
                         ;; called once, after the eligibility check before the lock and before the lock
                         workspace-database/database-input-schemas (fn [db]
                                                                     (when (compare-and-set! armed true false)
                                                                       (deliver entered true)
                                                                       (deref release 30000 :timeout))
                                                                     (orig db))]
             (let [change (future (mt/user-http-request-full-response :crowberto :post url
                                                                      {:database_id db-id :add ["raw"]}))]
               (is (true? (deref entered 30000 :timeout)) "premise: the request passed the checks before the lock")
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces false}})
               (deliver release true)
               (is (=? {:status 400} (deref change 30000 :timeout)))
               (is (= [] @calls))
               (is (= ["public"] (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id)))))))))))

(deftest output-schema-in-other-case-is-not-added-test
  (testing "an add of another workspace's output schema spelled in upper case is refused. SQL Server's default
            collation compares names without case, so it would resolve GRANT ... ON SCHEMA::[MB__ISOLATION_...] to the
            output schema; the notify endpoint records a Table row under the spelling it is given. The refusal is in
            core, so a Postgres database, whose driver every test run loads, checks it."
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "MB__ISOLATION_OTHER_1"] ["public"]
       (fn [{:keys [db-id url]}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls)]
             (testing "control: the exact spelling is refused"
               (t2/insert! :model/Table {:db_id db-id :schema "mb__isolation_other_1" :name "t_exact" :active true})
               (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                         {:database_id db-id :add ["mb__isolation_other_1"]}))))
             (testing "claim: the upper-case spelling is refused too, and nothing is granted"
               (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                         {:database_id db-id :add ["MB__ISOLATION_OTHER_1"]})))
               (is (= [] @calls))))))))))
