(ns ^:mb/driver-tests metabase-enterprise.advanced-permissions.common-drivers-test
  "The tests from [[metabase-enterprise.advanced-permissions.common-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.advanced-permissions.common :as advanced-permissions.common]
   [metabase.driver :as driver]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.upload.impl-test :as upload-test]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :row-lock))

(deftest upload-csv-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (testing "Uploads should be blocked without data access"
        (let [schema-name (sql.tx/session-schema driver/*driver*)]
          (upload-test/with-upload-table! [table (upload-test/create-upload-table!)]
            (let [db-id       (mt/id)
                  upload-csv! (fn []
                                (upload-test/do-with-uploaded-example-csv!
                                 {:grant-permission? false
                                  :schema-name       (:schema table)
                                  :table-prefix      "uploaded_magic_"}
                                 identity))]
              (mt/with-temp [:model/Table _ {:db_id db-id :schema schema-name}]
                (doseq [[schema-perms can-upload? description]
                        [[:query-builder               true  "Data permissions on schema should succeed"]
                         [:no                          false "No data permissions on schema should fail"]
                         [{(:id table) :query-builder} false "Data permissions on table should fail"]]]
                  (testing description
                    (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                                 :create-queries {"some_schema" :query-builder
                                                                                  schema-name   schema-perms}}}
                      (if can-upload?
                        (is (some? (upload-csv!)))
                        (is (thrown-with-msg?
                             clojure.lang.ExceptionInfo
                             #"You don't have permissions to do that\."
                             (upload-csv!))))))))
              (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                           :create-queries :query-builder-and-native}}
                (is (some? (upload-csv!)))))))))))

(deftest upload-csv-keeps-permissions-on-granted-schema-test
  (testing "Upload to fully `:unrestricted` schema doesn't get `:blocked`, so uploads keep working (UXW-3217)"
    (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
      (mt/with-additional-premium-features #{:advanced-permissions}
        ;; An empty, *dynamic* dataset: the upload physically creates a table, which drivers like Snowflake refuse
        ;; to do in a shared static dataset (see `metabase.test.data.snowflake/create-table!`).
        (mt/dataset (mt/dataset-definition "advanced_permissions" [])
          (let [db-id        (mt/id)
                schema-name  (sql.tx/session-schema driver/*driver*)
                all-users-id (u/the-id (perms-group/all-users))]
            (mt/with-restored-data-perms-for-group! all-users-id
              ;; Grant the whole DB, then carve out a :blocked table in a *different* schema. This is the corrupting
              ;; condition in UXW-3217: the group now has a blocked view-data row *anywhere* in the DB, so any new
              ;; table would be forced to `:blocked`, except for the special handling of uploads being tested here.
              (data-perms/set-database-permission! all-users-id db-id :perms/view-data :unrestricted)
              (data-perms/set-database-permission! all-users-id db-id :perms/create-queries :query-builder)
              (mt/with-temp [:model/Table {granted-table :id} {:db_id  db-id
                                                               :schema schema-name
                                                               :active true}
                             :model/Table {blocked-table :id} {:db_id  db-id
                                                               :schema "uxw3217_other_schema"
                                                               :active true}]
                ;; Set both rows explicitly rather than relying on the going-granular expansion to cover the upload
                ;; target schema: the dataset is empty, so there is no other table there to make it unanimous.
                (data-perms/set-table-permission! all-users-id granted-table :perms/view-data :unrestricted)
                (data-perms/set-table-permission! all-users-id blocked-table :perms/view-data :blocked)
                (is (= {all-users-id :blocked}
                       (advanced-permissions.common/new-table-view-data-permission-levels db-id [all-users-id]))
                    "precondition: the DB-wide override would block a new table for All Users")
                (upload-test/do-with-uploaded-example-csv!
                 {:grant-permission? false
                  :schema-name       schema-name
                  :table-prefix      "uxw3217_"}
                 (fn [model]
                   (let [uploaded-table  (t2/select-one [:model/Table :id :schema] :id (:table_id model))
                         uploaded-schema (:schema uploaded-table)]
                     (is (= :unrestricted
                            (get (data-perms/table-permissions-for-groups #{all-users-id} :perms/view-data {(:id uploaded-table) db-id}) (:id uploaded-table)))
                         "uploaded table in the granted schema must stay :unrestricted")
                     (testing "so the user's effective schema permission stays :unrestricted and they can upload again"
                       (is (= :unrestricted
                              (data-perms/every-table-in-schema-permission-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/view-data db-id uploaded-schema)))))))))))))))

(deftest update-csv-data-perms-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (doseq [action [:metabase.upload/append :metabase.upload/replace]]
        (testing (format "CSV %s should be blocked without data access to the schema" action)
          (let [schema-name (sql.tx/session-schema driver/*driver*)]
            (upload-test/with-upload-table!
              [table-a (upload-test/create-upload-table! :schema-name schema-name)]
              (upload-test/with-upload-table!
                [table-b (upload-test/create-upload-table! :schema-name schema-name)]
                (let [db-id       (mt/id)
                      append-csv! #(upload-test/update-csv-with-defaults!
                                    action
                                    :table-id (:id table-a)
                                    :user-id (mt/user->id :rasta))]
                  (doseq [[schema-perms          can-append? test-string]
                          [[:query-builder                 true  "Data permissions on schema should succeed"]
                           [:no                            false "No permissions on schema should fail"]
                           [{(:id table-a) :query-builder} true  "Data permissions on table should succeed"]
                           [{(:id table-b) :query-builder} false "Data permissions only on another table in the same schema should fail"]]]
                    (testing test-string
                      (mt/with-all-users-data-perms-graph! {db-id {:view-data :unrestricted
                                                                   :create-queries {(or schema-name "") schema-perms}}}
                        (if can-append?
                          (is (some? (append-csv!)))
                          (is (thrown-with-msg?
                               clojure.lang.ExceptionInfo
                               #"You don't have permissions to do that\."
                               (append-csv!))))))))))))))))

(deftest update-csv-block-perms-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (doseq [action [:metabase.upload/append :metabase.upload/replace]]
        (testing (format "We will block %s if the user has blocked data access to the database, even if they have native query editing"
                         action)
          (upload-test/with-upload-table!
            [table-a (upload-test/create-upload-table!)]
            (let [db-id       (mt/id)
                  append-csv! #(upload-test/update-csv-with-defaults!
                                action
                                :table-id (:id table-a)
                                :user-id (mt/user->id :rasta))]
              (testing "With blocked perms it should fail"
                (mt/with-all-users-data-perms-graph! {db-id {:view-data :blocked
                                                             :create-queries :no}}
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"You don't have permissions to do that\."
                       (append-csv!))))))))))))

(deftest get-database-can-upload-test
  (mt/test-drivers (mt/normal-drivers-with-feature :uploads :schemas)
    (mt/dataset (mt/dataset-definition "advanced_permissions" [])
      (testing "GET /api/database and GET /api/database/:id responses should include can_upload depending on unrestricted data access to the upload schema"
        (mt/with-model-cleanup [:model/Table]
          (let [schema-name (sql.tx/session-schema driver/*driver*)
                db-id       (mt/id)]
            (upload-test/with-upload-table! [table (upload-test/create-upload-table! :schema-name schema-name)]
              (mt/with-temp [:model/Table _ {:db_id db-id :schema "some_schema"}
                             :model/Table _ {:db_id db-id :schema schema-name}]
                (doseq [[schema-perms can-upload?] {:query-builder               true
                                                    :no                          false
                                                    {(:id table) :query-builder} false}]
                  (testing (format "can_upload should be %s if the user has %s access to the upload schema"
                                   can-upload? schema-perms)
                    (mt/with-all-users-data-perms-graph! {db-id {:view-data :unrestricted
                                                                 :create-queries {"some_schema" :query-builder
                                                                                  schema-name schema-perms}}}
                      (testing "GET /api/database"
                        (let [result (->> (mt/user-http-request :rasta :get 200 "database")
                                          :data
                                          (filter #(= (:id %) db-id))
                                          first)]
                          (is (= can-upload? (:can_upload result)))))
                      (testing "GET /api/database/:id"
                        (let [result (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))]
                          (is (= can-upload? (:can_upload result))))))))))))))))
