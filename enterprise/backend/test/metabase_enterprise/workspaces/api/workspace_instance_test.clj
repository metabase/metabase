(ns metabase-enterprise.workspaces.api.workspace-instance-test
  "Smoke tests for the workspace-instance HTTP API.
   Behavioral logic is tested elsewhere — these just verify routing, auth, and
   request/response shape through the HTTP layer."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (try
        (thunk)
        (finally
          (table-remapping/delete-all-table-remappings!))))))

(deftest current-superuser-only-test
  (testing "GET /ee/workspace-instance/current requires data analyst or superuser"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 "ee/workspace-instance/current")))))

(deftest current-empty-test
  (testing "GET /ee/workspace-instance/current returns {:data nil} when no workspace is loaded"
    (mt/with-dynamic-fn-redefs [ws/instance-workspace (constantly nil)]
      (is (= {:data nil}
             (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current"))))))

(deftest current-with-workspace-test
  (testing "GET /ee/workspace-instance/current returns {:data {:databases [{:database_id :schema}]}} from the settings"
    (ws.tu/with-workspace-db! (mt/id) "ws_alice"
      (fn []
        (is (= {:data {:databases [{:database_id (mt/id) :schema "ws_alice"}]}}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current")))))))

(deftest current-enabled-without-schemas-test
  (testing "workspace mode with no database-workspace-schema anywhere is a workspace with no databases, not null"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
      (ws.tu/with-workspace-mode
        (is (= {:data {:databases []}}
               (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current")))))))

(deftest post-current-superuser-only-test
  (testing "POST /ee/workspace-instance/current requires data analyst or superuser"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 "ee/workspace-instance/current"
                                 {:databases []})))))

(deftest post-current-round-trip-test
  (testing "POST /ee/workspace-instance/current sets the schemas and is readable via GET"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
      (ws.tu/with-workspace-mode
        (let [expected {:databases [{:database_id (mt/id) :schema "ws_api_install"}]}]
          (is (= expected
                 (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current"
                                       expected)))
          (testing "the settings hold it"
            (is (= {:schema "ws_api_install"} (ws/db-workspace-namespace (mt/id)))))
          (testing "GET reflects the workspace just installed"
            (is (= {:data expected}
                   (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/current")))))))))

(deftest post-current-refused-outside-workspace-mode-test
  (testing "POST /ee/workspace-instance/current returns 400 and sets no schema without MB_WORKSPACES_ENABLED=true"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
      (doseq [env-value [nil "false"]]
        (testing (str "MB_WORKSPACES_ENABLED=" (pr-str env-value))
          (mt/with-temp-env-var-value! [mb-workspaces-enabled (str env-value)]
            (is (re-find #"MB_WORKSPACES_ENABLED=true"
                         (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                                               {:databases [{:database_id (mt/id) :schema "ws"}]})))
            (is (not (contains? (t2/select-one-fn :settings :model/Database :id (mt/id)) :database-workspace-schema)))
            (is (false? (ws/workspace-mode?)))))))))

(deftest post-current-changes-schemas-in-workspace-mode-test
  (testing "in workspace mode, POST /ee/workspace-instance/current changes and clears schemas, and deletes the remap rows
            of each database whose schema changes"
    (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :settings {:database-workspace-schema "ws"}}]
      (let [post!  (fn [databases]
                     (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current" {:databases databases}))
            stored #(t2/select-one-fn :settings :model/Database :id db-id)
            rows   #(t2/count :model/TableRemapping :database_id db-id)
            remap! #(t2/insert! :model/TableRemapping {:database_id db-id :from_schema "public" :from_table_name "orders"
                                                       :to_schema "ws" :to_table_name "orders"})]
        (ws.tu/with-workspace-mode
          (remap!)
          (testing "the schema the database already has keeps the rows"
            (post! [{:database_id db-id :schema " ws "}])
            (is (= {:database-workspace-schema "ws"} (stored)))
            (is (= 1 (rows))))
          (testing "another schema"
            (post! [{:database_id db-id :schema "prod"}])
            (is (= {:database-workspace-schema "prod"} (stored)))
            (is (zero? (rows))))
          (testing "a database left out is cleared"
            (remap!)
            (post! [])
            (is (not (contains? (stored) :database-workspace-schema)))
            (is (zero? (rows)))))))))

(deftest delete-current-is-not-a-route-test
  (testing "workspace mode can't be turned off at runtime: DELETE /ee/workspace-instance/current is no route"
    (ws.tu/with-workspace-mode
      (mt/user-http-request :crowberto :delete 404 "ee/workspace-instance/current")
      (is (true? (ws/workspace-mode?))))))

(deftest post-current-rejects-unknown-database-test
  (testing "POST /ee/workspace-instance/current returns 400 for a database id this instance doesn't have"
    (ws.tu/with-workspace-mode
      (is (re-find #"Unknown database ids"
                   (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                                         {:databases [{:database_id Integer/MAX_VALUE :schema "ws"}]}))))))

(deftest post-current-rejects-old-shape-test
  (testing "POST /ee/workspace-instance/current rejects (not strips) the pre-settings body with name and input_schemas"
    (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                          {:name      "old"
                           :databases {(mt/id) {:input_schemas ["PUBLIC"] :output {:schema "ws"}}}})
    (testing "and a list entry with the old keys instead of :schema"
      (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                            {:databases [{:database_id (mt/id) :output {:schema "ws"}}]}))))

(deftest post-current-refused-on-a-parent-test
  (testing "POST /ee/workspace-instance/current returns 400 on an instance with workspaces of its own"
    (mt/with-temp [:model/Workspace _ {:name "parent-ws"}]
      (ws.tu/with-workspace-mode
        (is (re-find #"manages workspaces"
                     (mt/user-http-request :crowberto :post 400 "ee/workspace-instance/current"
                                           {:databases []})))))))

(deftest post-current-repeat-with-padded-schema-keeps-table-remappings-test
  (testing "A repeat POST /ee/workspace-instance/current with a padded schema stores it trimmed and keeps the remap rows"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {}}
      (ws.tu/with-workspace-mode
        (let [body {:databases [{:database_id (mt/id) :schema " ws "}]}]
          (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current" body)
          (is (= "ws" (:database-workspace-schema (t2/select-one-fn :settings :model/Database :id (mt/id)))))
          (t2/insert! :model/TableRemapping {:database_id     (mt/id)
                                             :from_schema     "public"
                                             :from_table_name "orders"
                                             :to_schema       "ws"
                                             :to_table_name   "orders"})
          (mt/user-http-request :crowberto :post 200 "ee/workspace-instance/current" body)
          (is (t2/exists? :model/TableRemapping :database_id (mt/id))))))))

(deftest table-remappings-superuser-only-test
  (testing "GET /ee/workspace-instance/table-remappings requires data analyst or superuser"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 "ee/workspace-instance/table-remappings")))))

(deftest table-remappings-smoke-test
  (testing "GET /ee/workspace-instance/table-remappings returns all rows"
    (mt/with-model-cleanup [:model/TableRemapping]
      (t2/insert! :model/TableRemapping {:database_id     (mt/id)
                                         :from_schema     "public"
                                         :from_table_name "orders"
                                         :to_schema       "mb_iso"
                                         :to_table_name   "orders"})
      (let [result (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/table-remappings")]
        (is (some #(= "orders" (:from_table_name %)) result))))))

(deftest release-version-header-test
  (testing "characterization: a workspace-instance response carries the release in x-metabase-version and no X-Metabase-Workspaces-Version"
    (let [release   (fn [resp] (get-in resp [:headers "x-metabase-version"]))
          ws-header (fn [resp] (get-in resp [:headers "X-Metabase-Workspaces-Version"]))
          tag       (:tag config/mb-version-info)]
      (is (string? tag) "premise: the build has a release tag")
      (testing "200"
        (mt/with-dynamic-fn-redefs [ws/instance-workspace (constantly nil)]
          (let [resp (mt/user-http-request-full-response :crowberto :get 200 "ee/workspace-instance/current")]
            (is (= tag (release resp)))
            (is (nil? (ws-header resp))))))
      (testing "errors an endpoint throws keep their status and body, and carry the release"
        (testing "403"
          (let [resp (mt/user-http-request-full-response :rasta :get 403 "ee/workspace-instance/current")]
            (is (= "You don't have permissions to do that." (:body resp)))
            (is (= tag (release resp)))))
        (testing "400 from request validation"
          (let [resp (mt/user-http-request-full-response :crowberto :post 400 "ee/workspace-instance/current" {:name 1})]
            (is (=? {:errors map?} (:body resp)))
            (is (= tag (release resp)))))
        (testing "400 an endpoint throws"
          (ws.tu/with-workspace-mode
            (let [resp (mt/user-http-request-full-response :crowberto :post 400 "ee/workspace-instance/current"
                                                           {:databases [{:database_id Integer/MAX_VALUE :schema "ws"}]})]
              (is (= (str "Unknown database ids: [" Integer/MAX_VALUE "]") (:body resp)))
              (is (= tag (release resp))))))
        (testing "500"
          (mt/with-dynamic-fn-redefs [ws/instance-workspace (fn [] (throw (ex-info "boom" {})))]
            (let [resp (mt/user-http-request-full-response :crowberto :get 500 "ee/workspace-instance/current")]
              (is (=? {:message "boom"} (:body resp)))
              (is (= tag (release resp)))))))
      (testing "responses no endpoint builds carry the release too"
        (testing "401 from the auth wrapper"
          (is (= tag (release (mt/client-full-response :get 401 "ee/workspace-instance/current")))))
        (testing "402 for a missing :workspaces feature"
          (mt/with-premium-features #{}
            (is (= tag (release (mt/user-http-request-full-response :crowberto :get 402 "ee/workspace-instance/current"))))))
        (testing "404 of a path no route matches"
          (is (= tag (release (mt/user-http-request-full-response :crowberto :get 404
                                                                  "ee/workspace-instance/no-such-route")))))))))
