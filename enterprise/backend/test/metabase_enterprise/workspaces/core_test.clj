(ns metabase-enterprise.workspaces.core-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest isolation-passwords-test
  (mt/with-temp [:model/Workspace {ws-id :id} {}
                 :model/Database  {db-1 :id}  {}
                 :model/Database  {db-2 :id}  {}
                 :model/Database  {db-3 :id}  {}
                 :model/Database  {db-4 :id}  {}]
    ;; the details as the drivers make them, so a change of their shape breaks this test
    (let [jdbc-details (:database_details (driver/workspace-isolation-details :postgres nil {:id ws-id}))
          h2-details   (:database_details (driver/workspace-isolation-details :h2 (mt/db) {:id ws-id}))
          h2-password  (second (re-find #"PASSWORD=([^;]*)" (:db h2-details)))
          bad-details  (json/encode {:user "bad" :password "unreadable-pa55" :nonce (str (random-uuid))})]
      (mt/with-temp [:model/WorkspaceDatabase _ {:workspace_id ws-id :database_id db-1 :database_details jdbc-details}
                     :model/WorkspaceDatabase _ {:workspace_id ws-id :database_id db-2 :database_details h2-details}
                     ;; BigQuery impersonates a service account, with no password
                     :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                                 :database_id      db-3
                                                 :database_details {:user                        "sa@p.iam"
                                                                    :impersonate-service-account "sa@p.iam"}}
                     :model/WorkspaceDatabase {bad-id :id} {:workspace_id ws-id :database_id db-4}]
        (testing "the password of each sql-jdbc and H2 workspace user, and nothing for BigQuery"
          (is (string? h2-password))
          (is (= #{(:password jdbc-details) h2-password}
                 (set (ws/isolation-passwords)))))
        (testing "details that do not decrypt are left out, with no warning, and the other rows are read"
          (t2/update! (t2/table-name :model/WorkspaceDatabase) :id bad-id {:database_details bad-details})
          (mt/with-dynamic-fn-redefs [encryption/maybe-decrypt (fn [v & _]
                                                                 (if (= bad-details v)
                                                                   (throw (ex-info "Expected an encrypted value" {}))
                                                                   v))]
            (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces :warn]]
              (is (= #{(:password jdbc-details) h2-password}
                     (set (ws/isolation-passwords))))
              (is (empty? (messages))))))))))
