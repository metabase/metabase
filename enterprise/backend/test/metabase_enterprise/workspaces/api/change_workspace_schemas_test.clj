(ns metabase-enterprise.workspaces.api.change-workspace-schemas-test
  "Tests of POST /api/ee/workspace-manager/:id/schemas against committed rows. No `mt/with-temp`: it opens an
  app-DB transaction that futures inherit, so the per-row cluster lock would not exclude a second thread."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as mdb]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- recording-provisioner
  "A stub provisioner that appends each grant!, revoke! and destroy! call to the atom `calls`. After recording,
  `revoke!` calls `(on-revoke schemas)` and `grant!` calls `(on-grant schemas)`, when given."
  [calls {:keys [on-revoke on-grant]}]
  (reify provisioning/Provisioner
    (details [_ _ _ _] {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ s] (swap! calls conj [:grant (vec s)]) (when on-grant (on-grant s)) nil)
    (revoke! [_ _ _ _ s] (swap! calls conj [:revoke (vec s)]) (when on-revoke (on-revoke s)) nil)
    (destroy! [_ _ _ _] (swap! calls conj [:destroy]) nil)))

(defn- do-with-provisioned-row
  "Insert a Database of `engine` with the `database-enable-workspaces` setting on (unless `db-settings` replaces the
  settings), active Tables in `schemas`, a Workspace and a `:provisioned` WorkspaceDatabase with `input-schemas`, call
  `(f ids)`, then delete what remains."
  ([engine schemas input-schemas f]
   (do-with-provisioned-row engine schemas input-schemas {:database-enable-workspaces true} f))
  ([engine schemas input-schemas db-settings f]
   (let [db-name (str "gap-" (random-uuid))
         ws-name (str "gap-" (random-uuid))]
     (try
       (let [db-id (t2/insert-returning-pk! :model/Database {:name db-name :engine engine :details {}
                                                             :settings db-settings})
             ws-id (t2/insert-returning-pk! :model/Workspace {:name ws-name :creator_id (mt/user->id :crowberto)})]
         (doseq [s schemas] (t2/insert! :model/Table {:db_id db-id :schema s :name (str "t_" s) :active true}))
         (let [wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                               {:workspace_id ws-id :database_id db-id :input_schemas input-schemas
                                                :output_namespace "mb_iso_gap" :status :provisioned
                                                :database_details {:user "gap_user" :password "pw"}})]
           (f {:db-id db-id :ws-id ws-id :wsd-id wsd-id :url (str "ee/workspace-manager/" ws-id "/schemas")})))
       (finally
         (let [ws-ids (t2/select-pks-vec :model/Workspace :name ws-name)
               db-ids (t2/select-pks-vec :model/Database :name db-name)]
           (when (seq ws-ids)
             (t2/delete! :model/WorkspaceDatabase :workspace_id [:in ws-ids])
             (t2/delete! :model/Workspace :id [:in ws-ids]))
           (when (seq db-ids)
             (t2/delete! :model/Table :db_id [:in db-ids])
             (t2/delete! :model/Database :id [:in db-ids]))))))))

(defn- do-with-created-workspace!
  "Insert a Database of `engine` with active Tables in `schemas`, create a workspace on it through the API with a
  [[recording-provisioner]] in place, and call `(f {:calls calls :response response})`. Then delete what remains."
  [engine schemas f]
  (let [db-id   (t2/insert-returning-pk! :model/Database {:name (str "gap-" (random-uuid)) :engine engine :details {}
                                                          :settings {:database-enable-workspaces true}})
        ws-name (str "gap-" (random-uuid))
        calls   (atom [])]
    (try
      (doseq [s schemas] (t2/insert! :model/Table {:db_id db-id :schema s :name (str "t_" s) :active true}))
      (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
        (f {:calls    calls
            :response (mt/user-http-request-full-response :crowberto :post "ee/workspace-manager/"
                                                          {:name ws-name :database_ids [db-id]})}))
      (finally
        (when-let [ws-ids (seq (t2/select-pks-vec :model/Workspace :name ws-name))]
          (t2/delete! :model/WorkspaceDatabase :workspace_id [:in ws-ids])
          (t2/delete! :model/Workspace :id [:in ws-ids]))
        (t2/delete! :model/Table :db_id db-id)
        (t2/delete! :model/Database :id db-id)))))

(defn- granted-schemas [calls]
  (set (mapcat second (filter (comp #{:grant} first) calls))))

(defn- input-schemas-of-row [wsd-id]
  (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id))

(defn- post [url body]
  (mt/user-http-request-full-response :crowberto :post url body))

(defn- change-with-pause-before-lock!
  "Send the change `body` on the row of `ctx`. The request pauses after its checks before the lock, as it is about to
  take the lock; `(while-paused)` runs then. Returns the response."
  [{:keys [db-id url]} body while-paused]
  (let [entered (promise)
        release (promise)
        orig    (mt/original-fn #'provisioning/do-with-workspace-database-lock-or-busy)]
    (mt/with-dynamic-fn-redefs [provisioning/do-with-workspace-database-lock-or-busy
                                (fn [wsd-id busy thunk]
                                  (deliver entered true)
                                  (deref release 30000 :timeout)
                                  (orig wsd-id busy thunk))]
      (let [change (future (post url (merge {:database_id db-id} body)))]
        (try
          (is (true? (deref entered 30000 :timeout)) "premise: the request reached the lock")
          (while-paused)
          (finally
            (deliver release true)))
        (deref change 30000 :timeout)))))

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
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})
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
         (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []) {})]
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
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (mt/user-http-request :crowberto :post 400 url {:database_id db-id :remove ["anything"]})
             (is (= [] @calls)))))))))

(deftest stale-provisioning-row-is-not-busy-test
  (mt/with-premium-features #{:workspaces}
    (do-with-provisioned-row
     :postgres ["public" "raw"] ["public"]
     (fn [{:keys [db-id wsd-id url]}]
       (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []) {})]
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
  (testing "workspaces turned off for the database between the request's first eligibility check and its taking the
            lock: the add is refused (400) and no grant reaches the warehouse"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id wsd-id] :as ctx}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (is (=? {:status 400}
                     (change-with-pause-before-lock!
                      ctx {:add ["raw"]}
                      #(t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces false}}))))
             (is (= [] @calls))
             (is (= ["public"] (input-schemas-of-row wsd-id))))))))))

(deftest output-schema-in-other-case-is-not-added-test
  (testing "an add of another workspace's output schema spelled in upper case is refused. SQL Server's default
            collation compares names without case, so it would resolve GRANT ... ON SCHEMA::[MB__ISOLATION__...] to the
            output schema; the notify endpoint records a Table row under the spelling it is given. The refusal is in
            core, so a Postgres database, whose driver every test run loads, checks it."
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "MB__ISOLATION__OTHER_1"] ["public"]
       (fn [{:keys [db-id url]}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (testing "control: the exact spelling is refused"
               (t2/insert! :model/Table {:db_id db-id :schema "mb__isolation__other_1" :name "t_exact" :active true})
               (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                         {:database_id db-id :add ["mb__isolation__other_1"]}))))
             (testing "claim: the upper-case spelling is refused too, and nothing is granted"
               (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                         {:database_id db-id :add ["MB__ISOLATION__OTHER_1"]})))
               (is (= [] @calls))))))))))

(deftest output-schema-collation-fold-is-not-added-test
  (testing "an add of another workspace's output schema in a spelling that a case- and width-insensitive collation,
            such as SQL Server's default, resolves to it is refused, also when a Table row exists under that spelling.
            The check does not depend on the engine."
    (mt/with-premium-features #{:workspaces}
      ;; U+FF4D is the full-width Latin small letter m; the rest of the name is ASCII
      (let [fold-spelling (str (char 0xFF4D) "b__isolation__other_1")]
        (do-with-provisioned-row
         :postgres ["public" fold-spelling] ["public"]
         (fn [{:keys [db-id url]}]
           (let [calls (atom [])]
             (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
               (testing "control: the exact ASCII spelling is refused"
                 (t2/insert! :model/Table {:db_id db-id :schema "mb__isolation__other_1" :name "t_exact" :active true})
                 (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                           {:database_id db-id :add ["mb__isolation__other_1"]}))))
               (testing "the full-width-m spelling, which SQL Server folds onto the output schema, is refused too"
                 (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                           {:database_id db-id :add [fold-spelling]})))
                 (is (= [] @calls)))))))))))

(deftest create-leaves-out-workspace-output-schemas-test
  (testing "a create neither grants nor lists a workspace output schema (`mb__isolation__*`) that has an active Table row"
    (mt/with-premium-features #{:workspaces}
      (do-with-created-workspace!
       :postgres ["public" "mb__isolation__other_1"]
       (fn [{:keys [calls response]}]
         (testing "control: the create succeeds and grants the ordinary synced schema"
           (is (=? {:status 200} response))
           (is (contains? (granted-schemas @calls) "public")))
         (testing "claim: the output schema is neither granted nor listed"
           (is (not (contains? (granted-schemas @calls) "mb__isolation__other_1")))
           (is (= ["public"] (-> response :body :databases first :input_schemas)))))))))

(deftest driver-excluded-schema-is-not-an-input-schema-test
  (testing "a schema that the driver's `excluded-schemas` names (Postgres `pg_catalog`; ClickHouse `system` in its own
            module's test) is never an input schema, even with an active Table row: an add of it is a 400 with no
            grant, and a create leaves it out"
    (mt/with-premium-features #{:workspaces}
      (testing "add"
        (do-with-provisioned-row
         :postgres ["public" "other" "pg_catalog"] ["public"]
         (fn [{:keys [db-id wsd-id url]}]
           (let [calls (atom [])]
             (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
               (testing "control: an add of an ordinary synced schema is granted"
                 (is (=? {:status 200} (post url {:database_id db-id :add ["other"]})))
                 (is (= [[:grant ["other"]]] @calls)))
               (reset! calls [])
               (testing "an add of pg_catalog is refused and grants nothing"
                 (is (=? {:status 400} (post url {:database_id db-id :add ["pg_catalog"]})))
                 (is (= [] @calls))
                 (is (= ["other" "public"] (input-schemas-of-row wsd-id)))))))))
      (testing "create"
        (do-with-created-workspace!
         :postgres ["public" "pg_catalog"]
         (fn [{:keys [calls response]}]
           (testing "control: the create succeeds and grants the ordinary synced schema"
             (is (=? {:status 200} response))
             (is (contains? (granted-schemas @calls) "public")))
           (testing "pg_catalog is neither granted nor listed"
             (is (not (contains? (granted-schemas @calls) "pg_catalog")))
             (is (= ["public"] (-> response :body :databases first :input_schemas))))))))))

(deftest schema-unsynced-while-waiting-for-the-lock-is-not-added-test
  (testing "a schema whose Table rows become inactive after the request read the synced schemas, and before it takes
            the lock: the add is refused (400) and no grant reaches the warehouse"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw" "kept"] ["public"]
       (fn [{:keys [db-id wsd-id] :as ctx}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (testing "control: with the schema still synced, the paused add is granted"
               (is (=? {:status 200} (change-with-pause-before-lock! ctx {:add ["kept"]} (constantly nil))))
               (is (= [[:grant ["kept"]]] @calls)))
             (reset! calls [])
             (testing "claim: with the schema no longer synced when the lock is taken, the add is refused"
               (is (=? {:status 400}
                       (change-with-pause-before-lock!
                        ctx {:add ["raw"]} #(t2/update! :model/Table {:db_id db-id :schema "raw"} {:active false}))))
               (is (= [] @calls))
               (is (= ["kept" "public"] (input-schemas-of-row wsd-id)))))))))))

(deftest remove-of-own-output-schema-in-another-case-is-refused-test
  (testing "a remove that names the workspace's own output schema in another letter case is refused (400) and reaches
            no revoke, also when a Table row exists under that spelling. SQL Server's default collation resolves that
            spelling to the output schema."
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "MB__ISOLATION__GAP_1"] ["public"]
       (fn [{:keys [db-id wsd-id url]}]
         (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:output_namespace "mb__isolation__gap_1"})
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (testing "control: the output schema as stored is refused"
               (is (=? {:status 400} (post url {:database_id db-id :remove ["mb__isolation__gap_1"]})))
               (is (= [] @calls)))
             (testing "claim: the upper-case spelling, which has a Table row, is refused too"
               (is (=? {:status 400} (post url {:database_id db-id :remove ["MB__ISOLATION__GAP_1"]})))
               (is (= [] @calls))
               (is (= ["public"] (input-schemas-of-row wsd-id)))))))))))

(defn- do-with-crashed-sibling!
  "Insert a Workspace with two Postgres Databases, each with active Tables in `public` and `raw`: row A `:provisioned`
  and row B `:provisioning`, as a crashed create leaves it, both last updated two hours ago. Calls `(f ids)` with a
  [[recording-provisioner]] in place, then deletes what remains."
  [f]
  (let [mk-db   #(t2/insert-returning-pk! :model/Database {:name (str "gap-" (random-uuid)) :engine :postgres :details {}
                                                           :settings {:database-enable-workspaces true}})
        db-ids  [(mk-db) (mk-db)]
        ws-id   (t2/insert-returning-pk! :model/Workspace {:name (str "gap-" (random-uuid)) :creator_id (mt/user->id :crowberto)})
        two-ago (t/minus (t/offset-date-time) (t/hours 2))]
    (try
      (doseq [db-id db-ids, s ["public" "raw"]]
        (t2/insert! :model/Table {:db_id db-id :schema s :name (str "t_" s) :active true}))
      (let [wsd-ids (mapv (fn [db-id status]
                            (let [id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                                              {:workspace_id ws-id :database_id db-id :input_schemas ["public"]
                                                               :output_namespace "mb_iso_gap" :status status
                                                               :database_details {:user "gap_user" :password "pw"}})]
                              (t2/update! :model/WorkspaceDatabase {:id id} {:updated_at two-ago})
                              id))
                          db-ids [:provisioned :provisioning])]
        (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []) {})]
          (f {:db-id   (first db-ids)
              :wsd-ids wsd-ids
              :url     (str "ee/workspace-manager/" ws-id "/schemas")
              :ws-url  (str "ee/workspace-manager/" ws-id)})))
      (finally
        (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)
        (t2/delete! :model/Workspace :id ws-id)
        (t2/delete! :model/Table :db_id [:in db-ids])
        (t2/delete! :model/Database :id [:in db-ids])))))

(deftest schema-change-does-not-keep-a-crashed-sibling-undeletable-test
  (testing "a schema change on a healthy row does not make DELETE refuse a workspace whose other row a crashed create
            left `provisioning` two hours ago"
    (mt/with-premium-features #{:workspaces}
      (testing "control: without a schema change, DELETE tears the crashed row down"
        (do-with-crashed-sibling!
         (fn [{:keys [ws-url]}]
           (is (=? {:status 204} (mt/user-http-request-full-response :crowberto :delete ws-url))))))
      (testing "claim: after a schema change on the provisioned row, DELETE still answers 204"
        (do-with-crashed-sibling!
         (fn [{:keys [db-id url ws-url]}]
           (is (=? {:status 200} (post url {:database_id db-id :add ["raw"]})) "premise: the change succeeds")
           (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto :delete ws-url)]
             (is (= 204 status) (pr-str {:status status :error-code (:error-code body)})))))))))

(deftest delete-after-the-locked-section-is-a-404-test
  (testing "when a delete removes the workspace after the change's locked section and before the change reads the
            workspace for its response, the change answers 404 (the workspace no longer exists), not a 400"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id ws-id url]}]
         (let [calls  (atom [])
               delete (atom nil)
               orig   ws/get-workspace
               armed  (atom true)]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})
                         ws/get-workspace (fn [id]
                                            (when (compare-and-set! armed true false)
                                              (reset! delete (mt/user-http-request-full-response
                                                              :crowberto :delete (str "ee/workspace-manager/" ws-id))))
                                            (orig id))]
             (let [{:keys [status body]} (post url {:database_id db-id :add ["raw"]})]
               (testing "premise: the change ran its grant, and the delete finished before the response was read"
                 (is (= [[:grant ["raw"]] [:destroy]] @calls))
                 (is (=? {:status 204} @delete)))
               (is (= 404 status) (pr-str {:status status :message (:message body)}))))))))))

(deftest remove-on-a-driver-without-a-revoke-method-is-a-client-error-test
  (testing "with the real provisioner, a remove on a database whose driver has no `revoke-workspace-read-access!`
            method is a 4xx whose message names the driver"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :h2 ["PUBLIC" "OTHER"] ["OTHER" "PUBLIC"] {}
       (fn [{:keys [db-id wsd-id url]}]
         (let [{:keys [status body]} (post url {:database_id db-id :remove ["OTHER"]})
               message (if (map? body) (str (:message body)) (str body))]
           (is (< 399 status 500) (pr-str {:status status :message message}))
           (is (re-find #"(?i)\bh2\b" message))
           (is (= ["OTHER" "PUBLIC"] (input-schemas-of-row wsd-id)))))))))

(deftest refusals-make-no-warehouse-call-test
  (mt/with-premium-features #{:workspaces}
    (do-with-provisioned-row
     :postgres ["public" "raw" "mb__isolation__other_1"] ["public" "raw"]
     (fn [{:keys [db-id wsd-id url]}]
       (let [calls     (atom [])
             as-status (fn [status] (fn [thunk]
                                      (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status status :updated_at (t/offset-date-time)})
                                      (try (thunk)
                                           (finally (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status :provisioned})))))
             around    (fn [thunk] (thunk))]
         (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
           (doseq [[desc status body wrap]
                   [["a schema both added and removed" 400 {:add ["raw"] :remove ["raw"]} around]
                    ["an add of a workspace output schema" 400 {:add ["mb__isolation__other_1"] :remove ["raw"]} around]
                    ["an add of a schema without synced tables" 400 {:add ["nope"] :remove ["raw"]} around]
                    ["a remove of the workspace's output schema" 400 {:remove ["mb_iso_gap" "raw"]} around]
                    ["a remove of a schema neither listed nor synced" 400 {:remove ["nope" "raw"]} around]
                    ["a change that leaves no schema" 400 {:remove ["public" "raw"]} around]
                    ["an add with workspaces off for the database" 400 {:add ["public"] :remove ["raw"]}
                     (fn [thunk]
                       (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces false}})
                       (try (thunk)
                            (finally (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}}))))]
                    ["a router or destination database" 400 {:remove ["raw"]}
                     (fn [thunk] (mt/with-dynamic-fn-redefs [workspace-database/database-routed? (constantly true)] (thunk)))]
                    ["a database the workspace does not have" 404 {:database_id (mt/id) :remove ["raw"]} around]
                    ["a row a create or delete is running on" 409 {:remove ["raw"]} (as-status :provisioning)]
                    ["a row that is not provisioned" 409 {:remove ["raw"]} (as-status :unprovisioned)]]]
             (testing (str desc ": refused, with no warehouse call and the list unchanged")
               (reset! calls [])
               (wrap #(is (=? {:status status} (post url (merge {:database_id db-id} body)))))
               (is (= [] @calls))
               (is (= ["public" "raw"] (input-schemas-of-row wsd-id)))))))))))

(deftest failed-revoke-reaches-the-client-and-changes-nothing-test
  (mt/with-premium-features #{:workspaces}
    (doseq [[desc error expected]
            [["a revoke that leaves the schema readable (412)"
              (ex-info "survivor" {:status-code 412})
              {:status 412 :body "survivor"}]
             ["a revoke refused because a view reads the schema (409 workspace_schema_in_use)"
              (ex-info "views exist" {:status-code   409
                                      :error-code    "workspace_schema_in_use"
                                      :views         ["`out`.`mv`"]
                                      :response/keys #{:views}})
              {:status 409 :body {:message "views exist" :error-code "workspace_schema_in_use" :views ["`out`.`mv`"]}}]]]
      (testing (str desc ": the client gets the status and body, and the row is unchanged")
        (do-with-provisioned-row
         :postgres ["public" "raw" "extra"] ["public" "raw"]
         (fn [{:keys [db-id wsd-id url]}]
           (let [calls (atom [])]
             (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {:on-revoke (fn [_] (throw error))})]
               (let [{:keys [status body]} (post url {:database_id db-id :add ["extra"] :remove ["raw"]})]
                 (is (= expected {:status status :body (cond-> body (map? body) (select-keys [:message :error-code :views]))})))
               (is (= [[:revoke ["raw"]]] @calls))
               (is (= ["public" "raw"] (input-schemas-of-row wsd-id)))))))))))

(deftest schema-change-holds-the-row-lock-while-it-calls-the-warehouse-test
  (testing "while one schema change is inside the warehouse revoke, a second change on the same row does not reach the
            warehouse until the first returns"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw" "extra"] ["public" "raw"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [calls   (atom [])
               entered (promise)
               release (promise)
               granted (promise)]
           (with-redefs [provisioning/dispatching-provisioner
                         (recording-provisioner calls
                                                {:on-revoke (fn [_] (deliver entered true) (deref release 30000 :timeout))
                                                 :on-grant  (fn [_] (deliver granted true))})]
             (let [first-change (future (post url {:database_id db-id :remove ["raw"]}))]
               (try
                 (is (true? (deref entered 30000 :timeout)) "premise: the first change is inside revoke!")
                 (let [second-change (future (post url {:database_id db-id :add ["extra"]}))]
                   (is (= :not-reached (deref granted 3000 :not-reached))
                       "the second change does not reach the warehouse while the first holds the row")
                   (deliver release true)
                   (is (=? {:status 200} (deref first-change 30000 :timeout)))
                   (if (= :h2 (mdb/db-type))
                     (testing "an H2 application database's lock is in-process: the second change waits, then runs"
                       (is (=? {:status 200} (deref second-change 70000 :timeout)))
                       (is (= [[:revoke ["raw"]] [:grant ["extra"]]] @calls))
                       (is (= ["extra" "public"] (input-schemas-of-row wsd-id))))
                     (testing "on other application databases the second change is refused after a short wait"
                       (is (=? {:status 409 :body {:error-code "workspace_busy"}} (deref second-change 70000 :timeout)))
                       (is (= [[:revoke ["raw"]]] @calls))
                       (is (= ["public"] (input-schemas-of-row wsd-id))))))
                 (finally
                   (deliver release true)
                   (deref first-change 30000 nil)))))))))))

(deftest remove-of-a-listed-schema-without-synced-tables-is-accepted-test
  (testing "a remove of a schema that input_schemas lists and that has no synced tables is revoked and dropped from the list"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public"] ["gone" "public"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (is (=? {:status 200 :body {:databases [{:input_schemas ["public"]}]}}
                     (post url {:database_id db-id :remove ["gone"]})))
             (is (= [[:revoke ["gone"]]] @calls))
             (is (= ["public"] (input-schemas-of-row wsd-id))))))))))

(deftest schema-change-leaves-updated-at-test
  (testing "a schema change leaves the row's updated_at, the clock of the busy rule, as it was"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id wsd-id url]}]
         (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:updated_at (t/minus (t/offset-date-time) (t/hours 2))})
         (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []) {})]
           (let [cutoff (t/minus (t/offset-date-time) (t/minutes 1))]
             (is (t/before? (t2/select-one-fn :updated_at :model/WorkspaceDatabase :id wsd-id) cutoff) "premise")
             (is (=? {:status 200} (post url {:database_id db-id :add ["raw"]})))
             (is (t/before? (t2/select-one-fn :updated_at :model/WorkspaceDatabase :id wsd-id) cutoff)))))))))

(deftest config-shows-the-changed-input-schemas-test
  (testing "after a schema change, GET /:id/config names the added schema and not the removed one"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["cfg_keep" "cfg_add" "cfg_drop"] ["cfg_drop" "cfg_keep"]
       (fn [{:keys [db-id ws-id url]}]
         (let [config #(mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id "/config"))]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner (atom []) {})]
             (testing "premise: before the change"
               (let [before (config)]
                 (is (str/includes? before "cfg_drop"))
                 (is (not (str/includes? before "cfg_add")))))
             (is (=? {:status 200} (post url {:database_id db-id :add ["cfg_add"] :remove ["cfg_drop"]})))
             (let [after (config)]
               (is (str/includes? after "cfg_add"))
               (is (str/includes? after "cfg_keep"))
               (is (not (str/includes? after "cfg_drop")))))))))))

(deftest change-workspace-schemas-of-a-missing-workspace-is-a-404-test
  (testing "the core function refuses a missing workspace with 404 \"Workspace not found\""
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id]}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (let [e (try (ws/change-workspace-schemas! Integer/MAX_VALUE {:database_id db-id :add ["raw"]})
                          nil
                          (catch clojure.lang.ExceptionInfo e e))]
               (is (= "Workspace not found" (ex-message e)))
               (is (= 404 (:status-code (ex-data e))))
               (is (= [] @calls))))))))))

(defn- pg-details [db-name]
  (mt/dbdef->connection-details :postgres :db {:database-name db-name}))

(defn- exec! [spec sqls]
  (doseq [sql sqls]
    (jdbc/execute! spec [sql])))

(defn- drop-role-if-exists! [spec role]
  (when (seq (jdbc/query spec ["SELECT 1 FROM pg_roles WHERE rolname = ?" role]))
    (exec! spec [(format "DROP OWNED BY \"%s\"" role) (format "DROP ROLE \"%s\"" role)])))

(defn- query-as [details sql]
  (try
    (jdbc/query (sql-jdbc.conn/connection-details->spec :postgres details) [sql])
    (catch java.sql.SQLException e
      (ex-message e))))

(deftest remove-through-the-real-provisioner-revokes-in-the-warehouse-test
  ;; needs a live Postgres warehouse: runs only where Postgres is a test driver
  (mt/test-driver :postgres
    (testing "on Postgres, with the real provisioner, a remove takes away the workspace user's read access on the
              removed schema, running the revoke as the admin connection's login; the kept schema stays readable"
      (mt/with-premium-features #{:workspaces}
        (let [run         (str/replace (str (random-uuid)) #"-.*" "")
              db-name     (str "t3_c55_" run)
              admin       {:user (str "t3_prov_" run) :password "T3ProvisionerPassw0rd"}
              query-login {:user (str "t3_query_" run) :password "T3QueryPassw0rd"}
              etl         (str "t3_etl_" run)
              ws-name     (str "t3-c55-" run)
              maintenance (sql-jdbc.conn/connection-details->spec :postgres (pg-details "postgres"))
              ws-user     (atom nil)
              db-id       (atom nil)]
          (tx/drop-if-exists-and-create-db! :postgres db-name)
          (try
            (exec! (sql-jdbc.conn/connection-details->spec :postgres (pg-details db-name))
                   ["REVOKE CREATE ON SCHEMA public FROM PUBLIC"
                    (format "CREATE ROLE %s LOGIN CREATEROLE PASSWORD '%s'" (:user admin) (:password admin))
                    (format "GRANT CREATE ON DATABASE %s TO %s" db-name (:user admin))
                    (format "CREATE ROLE %s LOGIN PASSWORD '%s'" (:user query-login) (:password query-login))
                    (format "CREATE ROLE %s NOLOGIN" etl)
                    (format "GRANT %s TO %s" etl (:user admin))
                    (format "CREATE SCHEMA t3_keep AUTHORIZATION %s" etl)
                    (format "CREATE SCHEMA t3_drop AUTHORIZATION %s" etl)
                    (format (str "SET ROLE %s; CREATE TABLE t3_keep.k (id int); INSERT INTO t3_keep.k VALUES (1); "
                                 "CREATE TABLE t3_drop.d (id int); INSERT INTO t3_drop.d VALUES (2); RESET ROLE")
                            etl)])
            (reset! db-id (t2/insert-returning-pk! :model/Database {:name          db-name
                                                                    :engine        :postgres
                                                                    :details       (merge (pg-details db-name) query-login)
                                                                    :admin_details admin
                                                                    :settings      {:database-enable-workspaces true}}))
            (t2/insert! :model/Table {:db_id @db-id :schema "t3_keep" :name "k" :active true})
            (t2/insert! :model/Table {:db_id @db-id :schema "t3_drop" :name "d" :active true})
            (with-redefs-fn {(requiring-resolve 'metabase.driver.postgres/connectable-databases) (constantly [db-name])}
              (fn []
                (let [{ws-id :id} (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                        {:name ws-name :database_ids [@db-id]})
                      wsd-details (t2/select-one-fn :database_details :model/WorkspaceDatabase :workspace_id ws-id)
                      as-ws-user  #(query-as (merge (pg-details db-name) wsd-details) %)]
                  (reset! ws-user (:user wsd-details))
                  (testing "premise: after the create, the workspace user reads both schemas"
                    (is (= [{:id 1}] (as-ws-user "SELECT id FROM t3_keep.k")))
                    (is (= [{:id 2}] (as-ws-user "SELECT id FROM t3_drop.d"))))
                  (is (=? {:databases [{:input_schemas ["t3_keep"]}]}
                          (mt/user-http-request :crowberto :post 200 (str "ee/workspace-manager/" ws-id "/schemas")
                                                {:database_id @db-id :remove ["t3_drop"]})))
                  (testing "the removed schema is no longer readable, and the kept one is"
                    (is (str/includes? (pr-str (as-ws-user "SELECT id FROM t3_drop.d")) "permission denied"))
                    (is (= [{:id 1}] (as-ws-user "SELECT id FROM t3_keep.k"))))
                  (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))
            (finally
              (when-let [ws-ids (seq (t2/select-pks-vec :model/Workspace :name ws-name))]
                (t2/delete! :model/WorkspaceDatabase :workspace_id [:in ws-ids])
                (t2/delete! :model/Workspace :id [:in ws-ids]))
              (when @db-id
                (sql-jdbc.conn/invalidate-pool-for-db! @db-id)
                (t2/delete! :model/Table :db_id @db-id)
                (t2/delete! :model/Database :id @db-id))
              (jdbc/execute! maintenance [(str "DROP DATABASE IF EXISTS " db-name " WITH (FORCE)")] {:transaction? false})
              (doseq [role (remove nil? [@ws-user (:user admin) (:user query-login) etl])]
                (drop-role-if-exists! maintenance role)))))))))

(deftest lock-taken-by-another-change-is-workspace-busy-test
  (testing "a schema change that cannot take the row's lock answers 409 workspace_busy and runs nothing"
    (let [ran (atom false)
          e   (is (thrown? clojure.lang.ExceptionInfo
                           (mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock
                                                       (fn [_opts _thunk]
                                                         (throw (ex-info "Failed to obtain cluster lock: x"
                                                                         {:lock-names ["x"] :retries 0})))]
                             (provisioning/do-with-workspace-database-lock-or-busy
                              1 (ex-info "busy" {:status-code 409 :error-code "workspace_busy"}) #(reset! ran true)))))]
      (is (=? {:status-code 409 :error-code "workspace_busy"} (ex-data e)))
      (is (false? @ran))))
  (testing "an error of the locked work that the lock marks as a failure to take it reaches the caller as thrown"
    (let [cancelled (ex-info "cancelled" {:status-code 500})
          e         (is (thrown? clojure.lang.ExceptionInfo
                                 (mt/with-dynamic-fn-redefs [cluster-lock/do-with-cluster-lock
                                                             (fn [_opts thunk]
                                                               (try (thunk)
                                                                    (catch Throwable t
                                                                      (throw (ex-info "Failed to obtain cluster lock: x"
                                                                                      {:lock-names ["x"] :retries 0}
                                                                                      t)))))]
                                   (provisioning/do-with-workspace-database-lock-or-busy
                                    1 (ex-info "busy" {:status-code 409 :error-code "workspace_busy"})
                                    #(throw cancelled)))))]
      (is (identical? cancelled e))))
  (testing "an error of the locked work itself passes through"
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (provisioning/do-with-workspace-database-lock-or-busy
                          1 (ex-info "busy" {}) #(throw (ex-info "warehouse" {:status-code 412})))))]
      ;; a non-H2 application database runs the work in a transaction, and toucan2 adds its context to the ex-data
      (is (=? {:status-code 412} (ex-data e))))))

(deftest create-refuses-input-schemas-test
  (testing "a create whose body has input_schemas is a 400 and provisions nothing: create grants every synced schema"
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["public" "raw"] ["public"]
       (fn [{:keys [db-id]}]
         (let [calls   (atom [])
               ws-name (str "gap-" (random-uuid))]
           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
             (is (= (str "Create does not take input_schemas: it grants every schema with synced tables. Remove "
                         "schemas with POST /:id/schemas after the create.")
                    (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                          {:name ws-name :database_ids [db-id] :input_schemas {(str db-id) ["public"]}})))
             (is (= [] @calls))
             (is (not (t2/exists? :model/Workspace :name ws-name))))))))))

(deftest output-schema-with-an-ignorable-character-is-not-added-test
  (testing "SQL Server's default collation ignores some format characters, so it resolves
            `mb__iso<U+200D>lation__x` (zero-width joiner), `mb__iso<U+2060>lation__x` (word joiner) and
            `<U+FEFF>mb__isolation__x` (byte-order mark) to the output schema `mb__isolation__x`. An add of each
            is refused, also when a Table row exists under that spelling. The refusal is in core, so a Postgres
            database checks it."
    (mt/with-premium-features #{:workspaces}
      (let [spellings [(str "mb__iso" (char 0x200D) "lation__other_1")
                       (str "mb__iso" (char 0x2060) "lation__other_1")
                       (str (char 0xFEFF) "mb__isolation__other_1")]]
        (do-with-provisioned-row
         :postgres (into ["public"] spellings) ["public"]
         (fn [{:keys [db-id wsd-id url]}]
           (let [calls (atom [])]
             (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls {})]
               (testing "control: the upper-case spelling is refused"
                 (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                           {:database_id db-id :add ["MB__ISOLATION__OTHER_1"]}))))
               (doseq [s spellings]
                 (testing (str "claim: " (pr-str s) " is refused, and nothing is granted")
                   (is (=? {:status 400} (mt/user-http-request-full-response :crowberto :post url
                                                                             {:database_id db-id :add [s]})))))
               (is (= [] @calls))
               (is (= ["public"] (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id)))))))))))

(deftest cancelled-grant-after-a-revoke-is-not-workspace-busy-test
  (testing "a grant that the warehouse cancels (SQLSTATE 57014, such as a Postgres
            statement_timeout) after the revoke committed does not answer 409 workspace_busy \"Nothing was changed\":
            the revoke stands and input_schemas has dropped the removed schema. On an H2 application database the
            lock does not wrap errors, so the claim is checked only on other application databases."
    (mt/with-premium-features #{:workspaces}
      (do-with-provisioned-row
       :postgres ["a" "b" "c"] ["a" "b"]
       (fn [{:keys [db-id wsd-id url]}]
         (let [calls  (atom [])
               cancel (fn [sql-state]
                        (reify provisioning/Provisioner
                          (details [_ _ _ _] {:schema "mb_iso_stub" :database_details {:user "u" :password "p"}})
                          (init! [_ _ _ _] nil)
                          (grant! [_ _ _ _ s]
                            (swap! calls conj [:grant (vec s)])
                            (throw (ex-info "grant failed" {}
                                            (java.sql.SQLException. "ERROR: canceling statement" sql-state))))
                          (revoke! [_ _ _ _ s] (swap! calls conj [:revoke (vec s)]) nil)
                          (destroy! [_ _ _ _] nil)))]
           (testing "control: another SQLSTATE reaches the client as the grant's error"
             (with-redefs [provisioning/dispatching-provisioner (cancel "42501")]
               (is (=? {:status 500} (mt/user-http-request-full-response :crowberto :post url
                                                                         {:database_id db-id :add ["c"] :remove ["b"]})))))
           (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:input_schemas ["a" "b"]})
           (reset! calls [])
           (with-redefs [provisioning/dispatching-provisioner (cancel "57014")]
             (let [resp (mt/user-http-request-full-response :crowberto :post url
                                                            {:database_id db-id :add ["c"] :remove ["b"]})]
               (testing "premise: the revoke ran, then the grant, and the row dropped the removed schema"
                 (is (= [[:revoke ["b"]] [:grant ["c"]]] @calls))
                 (is (= ["a"] (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :id wsd-id))))
               (when-not (= :h2 (mdb/db-type))
                 (testing "claim: the client is not told that nothing was changed"
                   (is (not= "workspace_busy" (get-in resp [:body :error-code])))))))))))))
