(ns metabase-enterprise.workspaces.settings-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.advanced-config.file :as advanced-config.file]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.permissions.core :as perms]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.workspaces.core :as oss-ws]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (try
                        (thunk)
                        (finally
                          (table-remapping/delete-all-table-remappings!)))))

(deftest workspaces-enabled-is-set-only-by-its-env-var-test
  (testing "without MB_WORKSPACES_ENABLED, the instance is not a workspace"
    (is (false? (ws/workspace-mode?))))
  (testing "MB_WORKSPACES_ENABLED=true makes it one"
    (workspaces.tu/with-workspace-mode
      (is (true? (ws/workspace-mode?)))))
  (testing "MB_WORKSPACES_ENABLED=false does not"
    (mt/with-temp-env-var-value! [mb-workspaces-enabled "false"]
      (is (false? (ws/workspace-mode?))))))

(defn- stored-workspaces-enabled []
  (t2/select-one-fn :value :model/Setting :key "workspaces-enabled"))

(defn- with-stored-workspaces-enabled!
  "Call `thunk` with `value` (a string, or nil for none) stored as `workspaces-enabled` in the app DB, then delete it."
  [value thunk]
  (try
    (t2/delete! :model/Setting :key "workspaces-enabled")
    (when value
      (t2/insert! :model/Setting {:key "workspaces-enabled" :value value}))
    (setting/restore-cache!)
    (thunk)
    (finally
      (t2/delete! :model/Setting :key "workspaces-enabled")
      (setting/restore-cache!))))

(deftest the-startup-step-stores-the-mode-of-a-new-app-db-test
  (doseq [[env-value expected] [[nil "false"] ["false" "false"] ["true" "true"]]]
    (testing (str "MB_WORKSPACES_ENABLED=" (pr-str env-value) ", nothing stored")
      (with-stored-workspaces-enabled!
        nil
        #(mt/with-temp-env-var-value! [mb-workspaces-enabled (str env-value)]
           (is (nil? (stored-workspaces-enabled)))
           (oss-ws/lock-workspace-mode!)
           (is (= expected (stored-workspaces-enabled)))
           (testing "and the next start in the same mode passes"
             (oss-ws/lock-workspace-mode!)
             (is (= expected (stored-workspaces-enabled)))))))))

(deftest the-startup-step-refuses-a-change-of-mode-test
  (doseq [[stored env-value] [["true" nil] ["true" "false"] ["false" "true"]]]
    (testing (str "stored " stored ", MB_WORKSPACES_ENABLED=" (pr-str env-value))
      (with-stored-workspaces-enabled!
        stored
        #(mt/with-temp-env-var-value! [mb-workspaces-enabled (str env-value)]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                 #"can't change after its application database is set up"
                                 (oss-ws/lock-workspace-mode!)))
           (is (= stored (stored-workspaces-enabled))))))))

(deftest workspaces-enabled-cannot-be-written-test
  (let [stored? #(t2/exists? :model/Setting :key "workspaces-enabled")]
    (doseq [env-value [nil "true"]]
      (testing (str "MB_WORKSPACES_ENABLED=" (pr-str env-value))
        (mt/with-temp-env-var-value! [mb-workspaces-enabled (str env-value)]
          (let [mode (ws/workspace-mode?)]
            (doseq [value [true false]]
              (testing (str "the settings API, " value)
                (mt/user-http-request :crowberto :put 500 "setting/workspaces-enabled" {:value value})
                (is (not (stored?)))
                (is (= mode (ws/workspace-mode?))))
              (testing (str "config.yml settings, " value)
                (is (thrown-with-msg? Exception #"read-only setting"
                                      (advanced-config.file/initialize! {:version 1
                                                                         :config  {:settings {:workspaces-enabled value}}})))
                (is (not (stored?)))
                (is (= mode (ws/workspace-mode?)))))))))))

(deftest set-instance-workspace-refused-outside-workspace-mode-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :postgres}]
    (doseq [env-value [nil "false"]]
      (testing (str "MB_WORKSPACES_ENABLED=" (pr-str env-value))
        (mt/with-temp-env-var-value! [mb-workspaces-enabled (str env-value)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"MB_WORKSPACES_ENABLED=true"
                                (ws/set-instance-workspace! {db-id "ws_x"})))
          (is (nil? (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema]))))))
    (testing "control: in workspace mode it sets the schema"
      (workspaces.tu/with-workspace-mode
        (ws/set-instance-workspace! {db-id "ws_x"})
        (is (= "ws_x" (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))))))

(deftest set-instance-workspace-refused-on-a-parent-test
  (testing "an instance with workspaces of its own sets no schema, even in workspace mode"
    (mt/with-temp [:model/Workspace _ {:name "parent-ws"}
                   :model/Database {db-id :id} {:engine :postgres}]
      (workspaces.tu/with-workspace-mode
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"manages workspaces"
                              (ws/set-instance-workspace! {db-id "ws_x"})))
        (is (nil? (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))))))

(deftest db-workspace-namespace-reads-database-local-setting-test
  (testing "db-workspace-namespace expands the database's database-workspace-schema, only in workspace mode"
    (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :settings {:database-workspace-schema "ws_scratch"}}
                   :model/Database {other-id :id} {:engine :postgres}]
      (is (nil? (ws/db-workspace-namespace db-id)))
      (workspaces.tu/with-workspace-mode
        (is (= {:schema "ws_scratch"} (ws/db-workspace-namespace db-id)))
        (is (nil? (ws/db-workspace-namespace other-id)))))))

(deftest clearing-a-database-schema-deletes-its-remappings-test
  (testing "a database dropped from the workspace loses its remap rows, so its reads stop going to the old schema"
    (mt/with-temp [:model/Database {db-a :id} {:engine :postgres}
                   :model/Database {db-b :id} {:engine :postgres}]
      (workspaces.tu/with-workspace-mode
        (ws/set-instance-workspace! {db-a "ws_a" db-b "ws_b"})
        (doseq [db-id [db-a db-b]]
          (t2/insert! :model/TableRemapping {:database_id db-id :from_db "" :from_schema "public" :from_table_name "t"
                                             :to_db "" :to_schema "ws" :to_table_name "public__t"}))
        (ws/set-instance-workspace! {db-b "ws_b"})
        (is (= [db-b] (t2/select-fn-vec :database_id :model/TableRemapping :database_id [:in [db-a db-b]])))))))

(deftest put-database-schema-change-deletes-remappings-test
  (testing "PUT /api/database/:id changing database-workspace-schema deletes that database's remap rows"
    (mt/with-premium-features #{:workspaces}
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details (:details (mt/db))}]
        (workspaces.tu/with-workspace-db! db-id "ws_old"
          (fn []
            (t2/insert! :model/TableRemapping {:database_id db-id :from_db "" :from_schema "PUBLIC" :from_table_name "VENUES"
                                               :to_db "" :to_schema "ws_old" :to_table_name "PUBLIC__VENUES"})
            (testing "unchanged schema, after trimming, keeps the rows"
              (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                    {:settings {:database-workspace-schema " ws_old "}})
              (is (= 1 (t2/count :model/TableRemapping :database_id db-id)))
              (testing "and transforms write to the trimmed schema, the one the rows point at"
                (is (= {:schema "ws_old"} (ws/db-workspace-namespace db-id)))))
            (testing "changed schema deletes them"
              (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                    {:settings {:database-workspace-schema "ws_new"}})
              (is (zero? (t2/count :model/TableRemapping :database_id db-id))))))))))

(defn- checkpoint [transform-id]
  (t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id))

(defn- with-checkpointed-transform!
  "Call `f` with the id of a Transform whose target is in `db-id` and whose checkpoint is \"9\"."
  [db-id f]
  (mt/with-temp [:model/Transform {transform-id :id} {:target {:type     "table"
                                                               :name     (str "t_" (u/generate-nano-id))
                                                               :database db-id}}]
    ;; on the table: a plain insert derives no `target_db_id`, and a run saves the checkpoint this way
    (t2/update! (t2/table-name :model/Transform) :id transform-id {:target_db_id db-id :last_checkpoint_value "9"})
    (f transform-id)))

(deftest another-schema-forgets-the-checkpoints-test
  (testing "a database whose workspace schema changes, or is cleared, forgets the checkpoints of its transforms"
    (mt/with-temp [:model/Database {db-a :id} {:engine :postgres}
                   :model/Database {db-b :id} {:engine :postgres}]
      (workspaces.tu/with-workspace-mode
        (ws/set-instance-workspace! {db-a "ws_a" db-b "ws_b"})
        (with-checkpointed-transform!
          db-a
          (fn [transform-a]
            (with-checkpointed-transform!
              db-b
              (fn [transform-b]
                (testing "the same schema keeps them"
                  (ws/set-instance-workspace! {db-a "ws_a" db-b "ws_b"})
                  (is (= ["9" "9"] [(checkpoint transform-a) (checkpoint transform-b)])))
                (testing "another schema forgets only the checkpoints of its own database"
                  (ws/set-instance-workspace! {db-a "ws_a2" db-b "ws_b"})
                  (is (= [nil "9"] [(checkpoint transform-a) (checkpoint transform-b)])))
                (testing "no schema forgets them too"
                  (ws/set-instance-workspace! {db-a "ws_a2"})
                  (is (nil? (checkpoint transform-b))))))))))))

(deftest put-database-schema-change-forgets-the-checkpoints-test
  (testing "PUT /api/database/:id changing database-workspace-schema forgets the checkpoints of its transforms"
    (mt/with-premium-features #{:workspaces}
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details (:details (mt/db))}]
        (workspaces.tu/with-workspace-db! db-id "ws_old"
          (fn []
            (with-checkpointed-transform!
              db-id
              (fn [transform-id]
                (testing "unchanged schema, after trimming, keeps it"
                  (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                        {:settings {:database-workspace-schema " ws_old "}})
                  (is (= "9" (checkpoint transform-id))))
                (testing "changed schema forgets it"
                  (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                        {:settings {:database-workspace-schema "ws_new"}})
                  (is (nil? (checkpoint transform-id))))))))))))

(deftest put-database-refuses-non-string-workspace-schema-test
  (testing "PUT /api/database/:id refuses a non-string database-workspace-schema"
    (mt/with-premium-features #{:workspaces}
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details (:details (mt/db))}]
        (doseq [bad [5 true ["ws"] {:schema "ws"}]]
          (testing (pr-str bad)
            (is (= "Setting database-workspace-schema must be a string."
                   (mt/user-http-request :crowberto :put 400 (str "database/" db-id)
                                         {:settings {:database-workspace-schema bad}})))
            (is (nil? (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))))))))

(deftest put-database-workspace-schema-superuser-only-test
  (testing "a non-superuser with manage-database permission can't set or clear database-workspace-schema"
    (mt/with-premium-features #{:workspaces :advanced-permissions}
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :details  (:details (mt/db))
                                                  :settings {:database-workspace-schema "ws"}}]
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms/all-users-group) db-id :perms/manage-database :yes)
          (testing "the manager can still edit the database"
            (mt/user-http-request :rasta :put 200 (str "database/" db-id) {:description "edited"}))
          (doseq [value ["elsewhere" nil]]
            (testing (pr-str value)
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :put 403 (str "database/" db-id)
                                           {:settings {:database-workspace-schema value}})))
              (is (= "ws" (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))))
          (testing "sending the current value is refused too, so the status doesn't confirm a guess"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 (str "database/" db-id)
                                         {:settings {:database-workspace-schema "ws"}}))))
          (testing "a snake_case key is the same setting, so it's refused too and stores nothing"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 (str "database/" db-id)
                                         {:settings {:database_workspace_schema "evil"}})))
            (is (= {:database-workspace-schema "ws"} (t2/select-one-fn :settings :model/Database :id db-id))))
          (testing "another database-local setting is still the manager's to change"
            (mt/user-http-request :rasta :put 200 (str "database/" db-id)
                                  {:settings {:database-enable-actions true}})
            (is (true? (get-in (t2/select-one :model/Database :id db-id) [:settings :database-enable-actions]))))
          (testing "a superuser can"
            (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                  {:settings {:database-workspace-schema "elsewhere"}})
            (is (= "elsewhere"
                   (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))
            (testing "and a snake_case key is stored as the setting, after the type check"
              (is (= "Setting database-workspace-schema must be a string."
                     (mt/user-http-request :crowberto :put 400 (str "database/" db-id)
                                           {:settings {:database_workspace_schema 5}})))
              (mt/user-http-request :crowberto :put 200 (str "database/" db-id)
                                    {:settings {:database_workspace_schema "snake"}})
              (is (= "snake" (get-in (t2/select-one :model/Database :id db-id) [:settings :database-workspace-schema])))
              (is (not (contains? (t2/select-one-fn :settings :model/Database :id db-id)
                                  :database_workspace_schema))))))))))
