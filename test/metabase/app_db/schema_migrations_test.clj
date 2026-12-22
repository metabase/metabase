(ns ^:mb/app-db-migrations-test metabase.app-db.schema-migrations-test
  "Tests for the schema migrations defined in the Liquibase YAML files. The basic idea is:

  1. Create a temporary H2/Postgres/MySQL/MariaDB database
  2. Run all migrations up to a certain point
  3. Load some arbitrary data
  4. run migration(s) after that point (verify that they actually run)
  5. verify that data looks like what we'd expect after running migration(s)

  See [[metabase.app-db.schema-migrations-test.impl]] for the implementation of this functionality.

  As of #52254, any tests marked `^:mb/old-migrations-test` are only run on pushes to `master` or `release-`
  branches (i.e., PR merges). We don't need to run tests for ancient migrations on every single random PR, but it's
  good to run them occasionally just to be sure we didn't break stuff.

  My policy is that migrations for any version older than the current backport target are 'old'. For example at the
  time of this writing our current release is 52.6, meaning `master` is targeting 53.x; all migrations shipped with
  51.x or older are now 'old'."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.custom-migrations-test :as custom-migrations-test]
   [metabase.app-db.custom-migrations.curated-dimensions :as curated-dimensions]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.liquibase.rollback :as rollback]
   [metabase.app-db.liquibase.versions :as versions]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.cmd.dump-to-h2 :as dump-to-h2]
   [metabase.cmd.load-from-h2 :as load-from-h2]
   [metabase.cmd.load-from-h2-test :as load-from-h2-test]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (liquibase Scope)
   (liquibase.changelog ChangeLogHistoryServiceFactory)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;; Disable the search index, as older schemas may not be compatible with ingestion.
(use-fixtures :each (fn [thunk]
                      (binding [search.ingestion/*disable-updates* true]
                        (thunk))))

(deftest ^:parallel run-migrations-in-range-records-per-major-versions-test
  (testing "run-migrations-in-range! gives each legacy major its own deployment_id + databasechangelog_version row,"
    (impl/with-temp-empty-app-db [conn :h2]
      ;; from the start through v46, so the range spans many majors (we assert on two adjacent ones)
      (impl/run-migrations-in-range! conn ["v00.00-000" "v46.00-000"])
      (let [versions-table (versions/versions-table-name)
            rows           (jdbc/query {:connection conn}
                                       [(format "SELECT deployment_id, metabase_version FROM %s" versions-table)])
            major->deps    (-> (group-by #(versions/version->major (:metabase_version %)) rows)
                               (update-vals #(set (map :deployment_id %))))]
        (testing "both majors in the range are recorded"
          (is (= #{"x.45.0.0"} (set (map :metabase_version (filter #(= 45 (versions/version->major (:metabase_version %))) rows))))
              "major 45 recorded as x.45.0.0")
          (is (= #{"x.46.0.0"} (set (map :metabase_version (filter #(= 46 (versions/version->major (:metabase_version %))) rows))))
              "major 46 recorded as x.46.0.0"))
        (testing "each major gets its own distinct deployment_id"
          (is (= 1 (count (get major->deps 45))))
          (is (= 1 (count (get major->deps 46))))
          (is (empty? (set/intersection (get major->deps 45) (get major->deps 46)))
              "major 45 and 46 use different deployment_ids"))))))

(defn- migrations-versions []
  (letfn [(form->version [form]
            (cond
              (sequential? form)
              (some form->version form)

              (string? form)
              (some-> (re-find #"^(v\d{2,})\." form) second)))]
    (with-open [r (java.io.PushbackReader. (java.io.FileReader. "test/metabase/app_db/schema_migrations_test.clj"))]
      (binding [*ns*        (the-ns 'metabase.app-db.schema-migrations-test)
                *read-eval* false]
        (into []
              (comp (take-while some?)
                    (keep form->version))
              (repeatedly #(read {:eof nil} r)))))))

;; Kooky that I have to write this, but I do. Make sure people keep tests in order -- I don't want to find any more 52
;; tests sandwiched between 48 tests.
(deftest ^:parallel order-your-migration-tests-test
  (testing "Migrations tests should be grouped together by major version and those major versions should be in order"
    (let [versions (migrations-versions)]
      (is (= (sort versions)
             versions)))))

;;;
;;; 45 tests
;;;

(defn- create-raw-user!
  "create a user but skip pre and post insert steps"
  [email]
  (first (t2/insert-returning-instances! (t2/table-name :model/User)
                                         :email        email
                                         :first_name   (mt/random-name)
                                         :last_name    (mt/random-name)
                                         :password     (str (random-uuid))
                                         :date_joined  [:now]
                                         :is_active    true
                                         :is_superuser false)))

(deftest ^:mb/old-migrations-test make-database-details-not-null-test
  (testing "Migrations v45.00-042 and v45.00-043: set default value of '{}' for Database rows with NULL details"
    (impl/test-migrations ["v45.00-042" "v45.00-043"] [migrate!]
      (let [database-id (first (t2/insert-returning-pks! (t2/table-name :model/Database) (-> (dissoc (mt/with-temp-defaults :model/Database) :details :settings)
                                                                                             (assoc :engine "h2"))))]
        (is (partial= {:details nil}
                      (t2/select-one :model/Database :id database-id)))
        (migrate!)
        (is (partial= {:details {}}
                      (t2/select-one :model/Database :id database-id)))))))

(deftest ^:mb/old-migrations-test populate-collection-created-at-test
  (testing "Migrations v45.00-048 thru v45.00-050: add Collection.created_at and populate it"
    (impl/test-migrations ["v45.00-048" "v45.00-050"] [migrate!]
      (let [database-id              (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:details   "{}"
                                                                                                       :engine    "h2"
                                                                                                       :is_sample false
                                                                                                       :name      "populate-collection-created-at-test-db"}))
            user-id                  (first (t2/insert-returning-pks! (t2/table-name :model/User) {:first_name  "Cam"
                                                                                                   :last_name   "Era"
                                                                                                   :email       "cam@example.com"
                                                                                                   :password    "123456"
                                                                                                   :date_joined #t "2022-10-20T02:09Z"}))
            personal-collection-id   (first (t2/insert-returning-pks! (t2/table-name :model/Collection) {:name              "Cam Era's Collection"
                                                                                                         :personal_owner_id user-id
                                                                                                         :color             "#ff0000"
                                                                                                         :slug              "personal_collection"}))
            impersonal-collection-id (first (t2/insert-returning-pks! (t2/table-name :model/Collection) {:name  "Regular Collection"
                                                                                                         :color "#ff0000"
                                                                                                         :slug  "regular_collection"}))
            empty-collection-id      (first (t2/insert-returning-pks! (t2/table-name :model/Collection) {:name  "Empty Collection"
                                                                                                         :color "#ff0000"
                                                                                                         :slug  "empty_collection"}))
            _                        (t2/insert! (t2/table-name :model/Card) {:collection_id          impersonal-collection-id
                                                                              :name                   "Card 1"
                                                                              :display                "table"
                                                                              :dataset_query          "{}"
                                                                              :visualization_settings "{}"
                                                                              :creator_id             user-id
                                                                              :database_id            database-id
                                                                              :created_at             #t "2022-10-20T02:09Z"
                                                                              :updated_at             #t "2022-10-20T02:09Z"})
            _                        (t2/insert! (t2/table-name :model/Card) {:collection_id          impersonal-collection-id
                                                                              :name                   "Card 2"
                                                                              :display                "table"
                                                                              :dataset_query          "{}"
                                                                              :visualization_settings "{}"
                                                                              :creator_id             user-id
                                                                              :database_id            database-id
                                                                              :created_at             #t "2021-10-20T02:09Z"
                                                                              :updated_at             #t "2022-10-20T02:09Z"})]
        (migrate!)
        ;; Urgh. `collection/is-trash?` will select the Trash collection (cached) based on its `type`. But as of this
        ;; migration, this `type` does not exist yet. Neither does the Trash collection though, so let's just ... make
        ;; that so.
        (mt/with-dynamic-fn-redefs [collection/is-trash? (constantly false)]
          (testing "A personal Collection should get created_at set by to the date_joined from its owner"
            (is (= (t/offset-date-time #t "2022-10-20T02:09Z")
                   (t/offset-date-time (t2/select-one-fn :created_at [:model/Collection :created_at] :id personal-collection-id)))))
          (testing "A non-personal Collection should get created_at set to its oldest object"
            (is (= (t/offset-date-time #t "2021-10-20T02:09Z")
                   (t/offset-date-time (t2/select-one-fn :created_at [:model/Collection :created_at] :id impersonal-collection-id)))))
          (testing "Empty Collection should not have been updated"
            (let [empty-collection-created-at (t/offset-date-time (t2/select-one-fn :created_at :model/Collection :id empty-collection-id))]
              (is (not= (t/offset-date-time #t "2021-10-20T02:09Z")
                        empty-collection-created-at))
              (is (not= (t/offset-date-time #t "2022-10-20T02:09Z")
                        empty-collection-created-at)))))))))

;;;
;;; 46 tests
;;;

(deftest ^:mb/old-migrations-test rollback-test
  (testing "Migrating to latest version, rolling back to v44, and then migrating up again"
    ;; using test-migrations to excercise all drivers
    (impl/test-migrations ["v46.00-001" "v46.00-002"] [migrate!]
      (let [get-last-id (fn []
                          (-> {:datasource (mdb/app-db)}
                              ;; skip the version-tracking marker each run and rollback ends with
                              (jdbc/query ["SELECT id FROM DATABASECHANGELOG WHERE filename <> 'legacy-version-tracking' ORDER BY ORDEREXECUTED DESC LIMIT 1"])
                              first
                              :id))]
        (migrate!)
        (let [latest-id (get-last-id)]
          (migrate! :down 45)
          ;; will always be the last v44 migration
          (is (= "v45.00-057" (get-last-id)))
          (migrate!)
          (is (= latest-id (get-last-id))))))))

(deftest ^:mb/old-migrations-test deduplicate-dimensions-test
  (testing "Migrations v46.00-029 thru v46.00-031: make Dimension field_id unique instead of field_id + name"
    (impl/test-migrations ["v46.00-029" "v46.00-031"] [migrate!]
      (let [database-id (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:details   "{}"
                                                                                          :engine    "h2"
                                                                                          :is_sample false
                                                                                          :name      "populate-collection-created-at-test-db"}))
            table-id    (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      database-id
                                                                                       :name       "Table"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :active     true}))
            field-1-id  (first (t2/insert-returning-pks! (t2/table-name :model/Field) {:name          "F1"
                                                                                       :table_id      table-id
                                                                                       :base_type     "type/Text"
                                                                                       :database_type "TEXT"
                                                                                       :created_at    [:now]
                                                                                       :updated_at    [:now]}))
            field-2-id  (first (t2/insert-returning-pks! (t2/table-name :model/Field) {:name          "F2"
                                                                                       :table_id      table-id
                                                                                       :base_type     "type/Text"
                                                                                       :database_type "TEXT"
                                                                                       :created_at    [:now]
                                                                                       :updated_at    [:now]}))
            _           (t2/insert! (t2/table-name :model/Dimension) {:field_id   field-1-id
                                                                      :name       "F1 D1"
                                                                      :type       "internal"
                                                                      :created_at #t "2022-12-07T18:30:30.000-08:00"
                                                                      :updated_at #t "2022-12-07T18:30:30.000-08:00"})
            _           (t2/insert! (t2/table-name :model/Dimension) {:field_id   field-1-id
                                                                      :name       "F1 D2"
                                                                      :type       "internal"
                                                                      :created_at #t "2022-12-07T18:45:30.000-08:00"
                                                                      :updated_at #t "2022-12-07T18:45:30.000-08:00"})
            _           (t2/insert! (t2/table-name :model/Dimension) {:field_id   field-2-id
                                                                      :name       "F2 D1"
                                                                      :type       "internal"
                                                                      :created_at #t "2022-12-07T18:45:30.000-08:00"
                                                                      :updated_at #t "2022-12-07T18:45:30.000-08:00"})]
        (is (= #{"F1 D1"
                 "F1 D2"
                 "F2 D1"}
               (t2/select-fn-set :name :model/Dimension {:order-by [[:id :asc]]})))
        (migrate!)
        (testing "Keep the newest Dimensions"
          (is (= #{"F1 D2"
                   "F2 D1"}
                 (t2/select-fn-set :name :model/Dimension {:order-by [[:id :asc]]}))))))))

(deftest ^:mb/old-migrations-test able-to-delete-db-with-actions-test
  (testing "Migrations v46.00-084 and v46.00-085 set delete CASCADE for action.model_id to
           fix the bug of unable to delete database with actions"
    (impl/test-migrations ["v46.00-084" "v46.00-085"] [migrate!]
      (let [user-id  (first (t2/insert-returning-pks! (t2/table-name :model/User) {:first_name  "Howard"
                                                                                   :last_name   "Hughes"
                                                                                   :email       "howard@aircraft.com"
                                                                                   :password    "superstrong"
                                                                                   :date_joined [:now]}))
            db-id    (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                       :engine     "postgres"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :settings    "{\"database-enable-actions\":true}"
                                                                                       :details    "{}"}))
            table-id (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                    :name       "Table"
                                                                                    :created_at [:now]
                                                                                    :updated_at [:now]
                                                                                    :active     true}))
            model-id (first (t2/insert-returning-pks! (t2/table-name :model/Card) {:name                   "My Saved Question"
                                                                                   :created_at             [:now]
                                                                                   :updated_at             [:now]
                                                                                   :creator_id             user-id
                                                                                   :table_id               table-id
                                                                                   :display                "table"
                                                                                   :dataset_query          "{}"
                                                                                   :visualization_settings "{}"
                                                                                   :database_id            db-id
                                                                                   :collection_id          nil}))
            _        (t2/insert! (t2/table-name :model/Action) {:name       "Update user name"
                                                                :type       "implicit"
                                                                :model_id   model-id
                                                                :archived   false
                                                                :created_at [:now]
                                                                :updated_at [:now]})]
        (is (thrown? clojure.lang.ExceptionInfo
                     (t2/delete! :model/Database :id db-id)))
        (migrate!)
        (is (t2/delete! :model/Database :id db-id))))))

(deftest ^:mb/old-migrations-test backfill-permission-id-test
  (testing "Migrations v46.00-088-v46.00-90: backfill `permission_id` FK on sandbox table"
    (impl/test-migrations ["v46.00-088" "v46.00-090"] [migrate!]
      (let [db-id    (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "DB"
                                                                                       :engine     "h2"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :details    "{}"}))
            table-id (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                    :schema     "SchemaName"
                                                                                    :name       "Table"
                                                                                    :created_at [:now]
                                                                                    :updated_at [:now]
                                                                                    :active     true}))
            _        (t2/query-one {:insert-into :sandboxes
                                    :values      [{:group_id             1
                                                   :table_id             table-id
                                                   :attribute_remappings "{\"foo\", 1}"}
                                                  {:group_id             2
                                                   :table_id             table-id
                                                   :attribute_remappings "{\"foo\", 1}"}]})
            perm-id  (first (t2/insert-returning-pks! (t2/table-name :model/Permissions)
                                                      [{:group_id 1
                                                        :object   "/db/1/schema/SchemaName/table/1/query/segmented/"}
                                                       {:group_id 1
                                                        :object   "/db/1/schema//table/1/query/segmented/"}]))]
        ;; Two rows are present in `sandboxes`
        (is (= [{:id 1, :group_id 1, :table_id table-id, :card_id nil, :attribute_remappings "{\"foo\", 1}" :permission_id nil}
                {:id 2, :group_id 2, :table_id table-id, :card_id nil, :attribute_remappings "{\"foo\", 1}" :permission_id nil}]
               (mdb/query {:select [:*] :from [:sandboxes]})))
        (migrate!)
        ;; Only the sandbox with a corresponding `Permissions` row is present
        (is (= [{:id 1, :group_id 1, :table_id table-id, :card_id nil, :attribute_remappings "{\"foo\", 1}", :permission_id perm-id}]
               (mdb/query {:select [:*] :from [:sandboxes]})))))))

;;;
;;; 47 tests
;;;

(deftest ^:mb/old-migrations-test migrate-field-database-type-test
  (testing "Migration v47.00-001: set base-type to type/JSON for JSON database-types for postgres and mysql"
    (impl/test-migrations ["v47.00-001"] [migrate!]
      (let [[pg-db-id
             mysql-db-id] (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                    [{:name "PG Database"
                                                      :engine "postgres"
                                                      :created_at [:now]
                                                      :updated_at [:now]
                                                      :details "{}"}
                                                     {:name "MySQL Database"
                                                      :engine "mysql"
                                                      :created_at [:now]
                                                      :updated_at [:now]
                                                      :details "{}"}])
            [pg-table-id
             mysql-table-id] (t2/insert-returning-pks! (t2/table-name :model/Table)
                                                       [{:db_id pg-db-id
                                                         :name "PG Table"
                                                         :created_at [:now]
                                                         :updated_at [:now]
                                                         :active true}
                                                        {:db_id mysql-db-id
                                                         :name "MySQL Table"
                                                         :created_at [:now]
                                                         :updated_at [:now]
                                                         :active true}])
            [pg-field-1-id
             pg-field-2-id
             pg-field-3-id
             mysql-field-1-id
             mysql-field-2-id] (t2/insert-returning-pks! :model/Field [{:name "PG Field 1"    :table_id pg-table-id    :database_type "json"    :base_type :type/Structured}
                                                                       {:name "PG Field 2"    :table_id pg-table-id    :database_type "JSONB"   :base_type :type/Structured}
                                                                       {:name "PG Field 3"    :table_id pg-table-id    :database_type "varchar" :base_type :type/Text}
                                                                       {:name "MySQL Field 1" :table_id mysql-table-id :database_type "json"    :base_type :type/SerializedJSON}
                                                                       {:name "MySQL Field 2" :table_id mysql-table-id :database_type "varchar" :base_type :type/Text}])
            _ (migrate!)
            new-base-types (t2/select-pk->fn :base_type :model/Field)]
        (are [field-id expected] (= expected (get new-base-types field-id))
          pg-field-1-id :type/JSON
          pg-field-2-id :type/JSON
          pg-field-3-id :type/Text
          mysql-field-1-id :type/JSON
          mysql-field-2-id :type/Text)
        ;; TODO: this is commented out temporarily because it flakes for MySQL (metabase#37884)
        #_(testing "Rollback restores the original state"
            (migrate! :down 46)
            (let [new-base-types (t2/select-pk->fn :base_type Field)]
              (are [field-id expected] (= expected (get new-base-types field-id))
                pg-field-1-id :type/Structured
                pg-field-2-id :type/Structured
                pg-field-3-id :type/Text
                mysql-field-1-id :type/SerializedJSON
                mysql-field-2-id :type/Text)))))))

(deftest ^:mb/old-migrations-test migrate-google-auth-test
  (testing "Migrations v47.00-009 and v47.00-012: migrate google_auth into sso_source"
    (impl/test-migrations ["v47.00-009" "v47.00-012"] [migrate!]
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "Cam"
                                    :last_name     "Era"
                                    :email         "cam@era.com"
                                    :date_joined   [:now]
                                    :password      "password"
                                    :password_salt "and pepper"
                                    :google_auth   false}
                                   {:first_name    "Google Cam"
                                    :last_name     "Era"
                                    :email         "ldap_cam@era.com"
                                    :date_joined   [:now]
                                    :password      "password"
                                    :password_salt "and pepper"
                                    :google_auth   true}]})
      (migrate!)
      (is (= [{:first_name "Cam", :sso_source nil}
              {:first_name "Google Cam", :sso_source "google"}]
             (mdb/query {:select   [:first_name :sso_source]
                         :from     [:core_user]
                         :order-by [[:id :asc]]}))))))

(deftest ^:mb/old-migrations-test migrate-ldap-auth-test
  (testing "Migration v47.00-013 and v47.00-014: migrate ldap_auth into sso_source"
    (impl/test-migrations ["v47.00-013" "v47.00-014"] [migrate!]
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "Cam"
                                    :last_name     "Era"
                                    :email         "cam@era.com"
                                    :date_joined   [:now]
                                    :password      "password"
                                    :password_salt "and pepper"
                                    :ldap_auth     false}
                                   {:first_name    "LDAP Cam"
                                    :last_name     "Era"
                                    :email         "ldap_cam@era.com"
                                    :date_joined   [:now]
                                    :password      "password"
                                    :password_salt "and pepper"
                                    :ldap_auth     true}]})
      (migrate!)
      (is (= [{:first_name "Cam", :sso_source nil}
              {:first_name "LDAP Cam", :sso_source "ldap"}]
             (mdb/query {:select   [:first_name :sso_source]
                         :from     [:core_user]
                         :order-by [[:id :asc]]}))))))

(deftest ^:mb/old-migrations-test migrate-grid-from-18-to-24-test
  (impl/test-migrations ["v47.00-031" "v47.00-032"] [migrate!]
    (let [user         (create-raw-user! (mt/random-email))
          dashboard-id (first (t2/insert-returning-pks! :model/Dashboard {:name       "A dashboard"
                                                                          :creator_id (:id user)}))
          ;; this layout is from magic dashboard for order table
          cases        [{:row 15 :col 0  :size_x 12 :size_y 8}
                        {:row 7  :col 12 :size_x 6  :size_y 8}
                        {:row 2  :col 5  :size_x 5  :size_y 3}
                        {:row 25 :col 0  :size_x 7  :size_y 10}
                        {:row 2  :col 0  :size_x 5  :size_y 3}
                        {:row 7  :col 6  :size_x 6  :size_y 8}
                        {:row 25 :col 7  :size_x 11 :size_y 10}
                        {:row 7  :col 0  :size_x 6  :size_y 4}
                        {:row 23 :col 0  :size_x 18 :size_y 2}
                        {:row 5  :col 0  :size_x 18 :size_y 2}
                        {:row 0  :col 0  :size_x 18 :size_y 2}
                        ;; these 2 last cases is a specical case where the last card has (width, height) = (1, 1)
                        ;; it's to test an edge case to make sure downgrade from 24 -> 18 does not remove these cards
                        {:row 36 :col 0  :size_x 17 :size_y 1}
                        {:row 36 :col 17 :size_x 1  :size_y 1}]
          dashcard-ids (t2/insert-returning-pks! :model/DashboardCard
                                                 (map #(merge % {:dashboard_id dashboard-id
                                                                 :visualization_settings {}
                                                                 :parameter_mappings     {}}) cases))]
      (testing "forward migration migrate correctly"
        (migrate!)
        (let [migrated-to-24 (t2/select-fn-vec #(select-keys % [:row :col :size_x :size_y])
                                               :model/DashboardCard :id [:in dashcard-ids]
                                               {:order-by [[:id :asc]]})]
          (is (= [{:row 15 :col 0  :size_x 16 :size_y 8}
                  {:row 7  :col 16 :size_x 8  :size_y 8}
                  {:row 2  :col 7  :size_x 6  :size_y 3}
                  {:row 25 :col 0  :size_x 9  :size_y 10}
                  {:row 2  :col 0  :size_x 7  :size_y 3}
                  {:row 7  :col 8  :size_x 8  :size_y 8}
                  {:row 25 :col 9  :size_x 15 :size_y 10}
                  {:row 7  :col 0  :size_x 8  :size_y 4}
                  {:row 23 :col 0  :size_x 24 :size_y 2}
                  {:row 5  :col 0  :size_x 24 :size_y 2}
                  {:row 0  :col 0  :size_x 24 :size_y 2}
                  {:row 36 :col 0  :size_x 23 :size_y 1}
                  {:row 36 :col 23 :size_x 1  :size_y 1}]
                 migrated-to-24))
          (is (true? (custom-migrations-test/no-cards-are-overlap? migrated-to-24)))
          (is (true? (custom-migrations-test/no-cards-are-out-of-grid-and-has-size-0? migrated-to-24 24)))))
      ;; TODO: this is commented out temporarily because it flakes for MySQL (metabase#37884)
      #_(testing "downgrade works correctly"
          (migrate! :down 46)
          (let [rollbacked-to-18 (t2/select-fn-vec #(select-keys % [:row :col :size_x :size_y])
                                                   :model/DashboardCard :id [:in dashcard-ids]
                                                   {:order-by [[:id :asc]]})]
            (is (= cases rollbacked-to-18))
            (is (true? (custom-migrations-test/no-cards-are-overlap? rollbacked-to-18)))
            (is (true? (custom-migrations-test/no-cards-are-out-of-grid-and-has-size-0? rollbacked-to-18 18))))))))

;;;
;;; 48 tests
;;;

(deftest ^:mb/old-migrations-test add-revision-most-recent-test
  (testing "Migrations v48.00-008-v48.00-009: add `revision.most_recent`"
    (impl/test-migrations ["v48.00-007"] [migrate!]
      (let [user-id         (:id (create-raw-user! (mt/random-email)))
            old             (t/minus (t/local-date-time) (t/hours 1))
            rev-dash-1-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "dashboard"
                                                      :model_id    1
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :is_creation true
                                                      :timestamp   old})
            rev-dash-1-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "dashboard"
                                                      :model_id    1
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :timestamp   [:now]})
            rev-dash-2-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "dashboard"
                                                      :model_id    2
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :is_creation true
                                                      :timestamp   old})
            rev-dash-2-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "dashboard"
                                                      :model_id    2
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :timestamp   [:now]})
            rev-card-1-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "card"
                                                      :model_id    1
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :is_creation true
                                                      :timestamp   old})
            rev-card-1-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                     {:model       "card"
                                                      :model_id    1
                                                      :user_id     user-id
                                                      :object      "{}"
                                                      :timestamp   [:now]})]
        (migrate!)
        (is (= #{false} (t2/select-fn-set :most_recent (t2/table-name :model/Revision)
                                          :id [:in [rev-dash-1-old rev-dash-2-old rev-card-1-old]])))
        (is (= #{true} (t2/select-fn-set :most_recent (t2/table-name :model/Revision)
                                         :id [:in [rev-dash-1-new rev-dash-2-new rev-card-1-new]])))))))

(deftest ^:mb/old-migrations-test remove-collection-color-test
  (testing "Migration v48.00-019"
    (impl/test-migrations ["v48.00-019"] [migrate!]
      (mt/with-dynamic-fn-redefs [;; Urgh. `collection/is-trash?` will select the Trash collection (cached) based on its `type`. But as of this
                                  ;; migration, this `type` does not exist yet. Neither does the Trash collection though, so let's just ... make
                                  ;; that so.
                                  collection/is-trash? (constantly false)
                                  ;; Also avoid loading sample content, because this test breaks the assumption that only the trash
                                  ;; collection exists at the time of the migration
                                  config/load-sample-content? (constantly false)]
        (let [collection-id (first (t2/insert-returning-pks! (t2/table-name :model/Collection) {:name "Amazing collection"
                                                                                                :slug "amazing_collection"
                                                                                                :color "#509EE3"}))]
          (testing "Collection should exist and have the color set by the user prior to migration"
            (is (= "#509EE3" (:color (t2/select-one :model/Collection :id collection-id)))))
          (migrate!)
          (testing "should drop the existing color column"
            (is (not (contains? (t2/select-one :model/Collection :id collection-id) :color)))))))))

(deftest ^:mb/old-migrations-test audit-v2-views-test
  (testing "Migrations v48.00-029 - end"
    ;; Use an open-ended migration range so that we can detect if any migrations added after these views broke the view
    ;; queries
    (impl/test-migrations ["v48.00-029"] [migrate!]
      (let [new-view-names ["v_audit_log"
                            "v_content"
                            "v_dashboardcard"
                            "v_group_members"
                            "v_subscriptions"
                            "v_alerts"
                            "v_users"
                            "v_databases"
                            "v_fields"
                            "v_query_log"
                            "v_tables"
                            "v_view_log"]]
        (migrate!)
        (doseq [view-name new-view-names]
          (testing (str "View " view-name " should be created")
            ;; Just assert that something was returned by the query and no exception was thrown
            (is (partial= [] (t2/query {:select [[[:inline 1] :one]] :from [(keyword view-name)]})))))
        #_#_;; TODO: this is commented out temporarily because it flakes for MySQL (metabase#37884)
            (migrate! :down 47)
          (testing "Views should be removed when downgrading"
            (doseq [view-name new-view-names]
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (t2/query {:select [[[:inline 1] :one]] :from [(keyword view-name)]})))))))))

(deftest ^:mb/old-migrations-test activity-data-migration-postgres-mysql-test
  (testing "Migration v48.00-049"
    (when (#{:postgres :mysql} (mdb/db-type))
      (impl/test-migrations "v48.00-049" [migrate!]
        (create-raw-user! (mt/random-email))
        ;; Use raw :activity keyword as table name since the model has since been removed
        (let [_activity-1 (t2/insert-returning-pks! :activity
                                                    {:topic       "card-create"
                                                     :user_id     1
                                                     :timestamp   [:now]
                                                     :model       "Card"
                                                     :model_id    2
                                                     :database_id 1
                                                     :table_id    6
                                                     :details     "{\"arbitrary_key\": \"arbitrary_value\"}"})]
          (testing "activity rows are copied into audit_log"
            (is (= 0 (t2/count :model/AuditLog)))
            (is (= 1 (t2/count :activity)))
            (migrate!)
            (is (= 1 (t2/count :model/AuditLog)))
            (is (= 1 (t2/count :activity))))
          (testing "`database_id` and `table_id` are merged into `details`"
            (is (partial=
                 {:id 1
                  :topic :card-create
                  :end_timestamp nil
                  :user_id 1
                  :model "Card"
                  :model_id 2
                  :details {:database_id 1
                            :table_id 6}}
                 (t2/select-one :model/AuditLog)))))))))

(deftest ^:mb/old-migrations-test activity-data-migration-h2-test
  (testing "Migration v48.00-049"
    (when (= (mdb/db-type) :h2)
      (impl/test-migrations "v48.00-049" [migrate!]
        (create-raw-user! (mt/random-email))
        (let [_activity-1 (t2/insert-returning-pks! "activity"
                                                    {:topic       "card-create"
                                                     :user_id     1
                                                     :timestamp   [:now]
                                                     :model       "Card"
                                                     :model_id    2
                                                     :database_id 1
                                                     :table_id    6
                                                     :details     "{\"arbitrary_key\": \"arbitrary_value\"}"})]
          (testing "activity rows are copied into audit_log"
            (is (= 0 (t2/count :model/AuditLog)))
            (is (= 1 (t2/count :activity)))
            (migrate!)
            (is (= 1 (t2/count :model/AuditLog)))
            (is (= 1 (t2/count :activity))))
          (testing "`database_id` and `table_id` are inserted into `details`, but not merged with the previous value
                   (H2 limitation)"
            (is (partial=
                 {:id 1
                  :topic :card-create
                  :end_timestamp nil
                  :user_id 1
                  :model "Card"
                  :model_id 2
                  :details {:database_id 1
                            :table_id 6}}
                 (t2/select-one :model/AuditLog)))))))))

(deftest ^:mb/old-migrations-test inactive-fields-fk-migration-test
  (testing "Migration v48.00-051"
    (impl/test-migrations ["v48.00-051"] [migrate!]
      (let [database-id (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:details   "{}"
                                                                                          :engine    "h2"
                                                                                          :is_sample false
                                                                                          :name      "populate-collection-created-at-test-db"}))
            table-1-id  (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      database-id
                                                                                       :name       "Table 1"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :active     true}))
            table-2-id  (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      database-id
                                                                                       :name       "Table 2"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :active     true}))
            field-1-id  (first (t2/insert-returning-pks! (t2/table-name :model/Field) {:name          "F1"
                                                                                       :table_id      table-1-id
                                                                                       :base_type     "type/Text"
                                                                                       :database_type "TEXT"
                                                                                       :created_at    [:now]
                                                                                       :updated_at    [:now]
                                                                                       :active        false}))
            field-2-id  (first (t2/insert-returning-pks! (t2/table-name :model/Field) {:name               "F2"
                                                                                       :table_id           table-2-id
                                                                                       :base_type          "type/Text"
                                                                                       :database_type      "TEXT"
                                                                                       :created_at         [:now]
                                                                                       :updated_at         [:now]
                                                                                       :active             true
                                                                                       :fk_target_field_id field-1-id
                                                                                       :semantic_type      "type/FK"}))]
        (migrate!)
        (is (=? {:fk_target_field_id nil
                 :semantic_type      nil}
                (t2/select-one (t2/table-name :model/Field) :id field-2-id)))))))

(deftest ^:mb/old-migrations-test audit-v2-downgrade-test
  (testing "Migration v48.00-050, and v48.00-54"
    (impl/test-migrations "v48.00-054" [migrate!]
      (let [_db-audit-id (first (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                          {:name       "Audit DB"
                                                           :is_audit   true
                                                           :details    "{}"
                                                           :engine     "postgres"}))
            _db-normal-id (first (t2/insert-returning-pks! (t2/table-name :model/Database)
                                                           {:name       "Normal DB"
                                                            :is_audit   false
                                                            :details    "{}"
                                                            :engine     "postgres"}))
            _coll-analytics-id (first (t2/insert-returning-pks! (t2/table-name :model/Collection)
                                                                {:name       "Metabase Analytics"
                                                                 :type       "instance_analytics"
                                                                 :slug       "metabase_analytics"}))
            _coll-normal-id (first (t2/insert-returning-pks! (t2/table-name :model/Collection)
                                                             {:name       "Normal Collection"
                                                              :type       nil
                                                              :slug       "normal_collection"}))
            _internal-user-id (first (t2/insert-returning-pks! (t2/table-name :model/User)
                                                               {:id 13371338
                                                                :first_name "Metabase Internal User"
                                                                :email "internal@metabase.com"
                                                                :password (str (random-uuid))
                                                                :date_joined [:now]}))
            original-db-names (t2/select-fn-set :name :metabase_database)
            original-collections (t2/select-fn-set :name :collection)
            check-before (fn []
                           (is (partial= original-db-names
                                         (t2/select-fn-set :name :metabase_database)))
                           (is (partial= original-collections
                                         (t2/select-fn-set :name :collection)))
                           (is (= 1 (t2/count :core_user :id 13371338))))]
        (check-before) ;; Verify that data is inserted correctly
        (migrate!) ;; no-op forward migration
        (check-before) ;; Verify that forward migration did not change data

        (migrate! :down 47)
        ;; Verify that rollback deleted the correct rows
        (is (= 1 (t2/count :metabase_database)))
        (is (= 1 (t2/count :collection)))
        (is (= 0 (t2/count :metabase_database :is_audit true)))
        (is (= 0 (t2/count :collection :type "instance_analytics")))
        (is (= 0 (t2/count :core_user :id 13371338)))))))

;;;
;;; 49 tests
;;;

(deftest ^:mb/old-migrations-test remove-legacy-pulse-tests
  (testing "v49.00-000"
    (impl/test-migrations "v49.00-000" [migrate!]
      (let [user-id (:id (create-raw-user! (mt/random-email)))
            alert-id (first (t2/insert-returning-pks! :pulse {:name            "An Alert"
                                                              :creator_id      user-id
                                                              :dashboard_id    nil
                                                              :collection_id   nil
                                                              :alert_condition "rows"
                                                              :parameters      "[]"
                                                              :created_at      [:now]
                                                              :updated_at      [:now]}))
            dashboard-id (first (t2/insert-returning-pks! :report_dashboard {:name       "A dashboard"
                                                                             :creator_id user-id
                                                                             :parameters "[]"
                                                                             :created_at [:now]
                                                                             :updated_at [:now]}))
            dash-subscription-id (first (t2/insert-returning-pks! :pulse {:name            "A dashboard subscription"
                                                                          :creator_id      user-id
                                                                          :dashboard_id    dashboard-id
                                                                          :collection_id   nil
                                                                          :alert_condition "rows"
                                                                          :parameters      "[]"
                                                                          :created_at      [:now]
                                                                          :updated_at      [:now]}))
            legacy-pulse-id (first (t2/insert-returning-pks! :pulse {:name            "A legacy pulse"
                                                                     :creator_id      user-id
                                                                     :collection_id   nil
                                                                     :alert_condition nil
                                                                     :parameters      "[]"
                                                                     :created_at      [:now]
                                                                     :updated_at      [:now]}))]
        (migrate!)
        (is (t2/exists? :pulse :id dash-subscription-id))
        (is (t2/exists? :pulse :id alert-id))
        (is (not (t2/exists? :pulse :id legacy-pulse-id)))))))

(deftest ^:mb/old-migrations-test index-database-changelog-test
  (testing "we should have an unique constraint on databasechangelog.(id,author,filename)"
    (impl/test-migrations "v49.00-000" [migrate!]
      (migrate!)
      (is (pos?
           (:count
            (t2/query-one
             (case (mdb/db-type)
               :postgres {:select [[[:count :*] :count]]
                          :from   [:pg_indexes]
                          :where  [:and
                                   [:= :tablename "databasechangelog"]
                                   [:= :indexname "idx_databasechangelog_id_author_filename"]]}
               :mysql    {:select [[[:count :*] :count]]
                          :from   [:information_schema.statistics]
                          :where  [:and
                                   [:= :table_name "DATABASECHANGELOG"]
                                   [:= :index_name "idx_databasechangelog_id_author_filename"]]}
               ;; h2 has a strange way of naming constraint
               :h2       {:select [[[:count :*] :count]]
                          :from   [:information_schema.indexes]
                          :where  [:and
                                   [:= :table_name "DATABASECHANGELOG"]
                                   [:= :index_name "IDX_DATABASECHANGELOG_ID_AUTHOR_FILENAME_INDEX_1"]]}))))))))

(deftest ^:mb/old-migrations-test enable-public-sharing-default-test
  (testing "enable-public-sharing is not set for new instances"
    (impl/test-migrations "v49.2024-02-09T13:55:26" [migrate!]
      (migrate!)
      (is (nil?
           (t2/select-one-fn :value (t2/table-name :model/Setting) :key "enable-public-sharing"))))))

(deftest ^:mb/old-migrations-test enable-public-sharing-default-test-2
  (testing "enable-public-sharing defaults to false for already-initalized instances"
    (impl/test-migrations "v49.2024-02-09T13:55:26" [migrate!]
      (create-raw-user! (mt/random-email))
      (migrate!)
      (is (= "false"
             (t2/select-one-fn :value (t2/table-name :model/Setting) :key "enable-public-sharing"))))))

(deftest ^:mb/old-migrations-test enable-public-sharing-default-test-3
  (testing "enable-public-sharing remains true if already set"
    (impl/test-migrations "v49.2024-02-09T13:55:26" [migrate!]
      (create-raw-user! (mt/random-email))
      (t2/insert! (t2/table-name :model/Setting) :key "enable-public-sharing" :value "true")
      (migrate!)
      (is (= "true"
             (t2/select-one-fn :value (t2/table-name :model/Setting) :key "enable-public-sharing"))))))

(deftest ^:mb/old-migrations-test fix-multiple-revistion-most-recent-test
  (testing "Migrations v49.2024-05-07T10:00:00: Set revision.most_recent = true ensures that there is only one most recent revision per model_id"
    (when (= (mdb/db-type) :mysql)
      (impl/test-migrations "v49.2024-05-07T10:00:00" [migrate!]
        (let [user-id         (:id (create-raw-user! (mt/random-email)))
              old             (t/minus (t/local-date-time) (t/hours 1))
              now             (t/local-date-time)
              rev-dash-1-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "dashboard"
                                                        :model_id    1
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :is_creation true
                                                        :most_recent false
                                                        :timestamp   old})
              rev-dash-1-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "dashboard"
                                                        :model_id    1
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :most_recent true
                                                        :timestamp   now})
              rev-dash-2-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "dashboard"
                                                        :model_id    2
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :is_creation true
                                                        :most_recent true
                                                        :timestamp   old})
              rev-dash-2-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "dashboard"
                                                        :model_id    2
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :most_recent true
                                                        :timestamp   now})
              rev-card-1-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "card"
                                                        :model_id    1
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :is_creation true
                                                        :most_recent false
                                                        :timestamp   now})
              rev-card-1-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "card"
                                                        :model_id    1
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :most_recent true
                                                        :timestamp   now})
              rev-card-2-old  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "card"
                                                        :model_id    2
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :is_creation true
                                                        :most_recent true
                                                        :timestamp   now})
              rev-card-2-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "card"
                                                        :model_id    2
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        ;; both this and the previous one has most recent = true with the same timestamp,
                                                        ;; the one that has higher id will be updated
                                                        :most_recent true
                                                        :timestamp   now})
              ;; test case where there is only one migration per item
              rev-card-3-new  (t2/insert-returning-pk! (t2/table-name :model/Revision)
                                                       {:model       "card"
                                                        :model_id    3
                                                        :user_id     user-id
                                                        :object      "{}"
                                                        :most_recent true
                                                        :timestamp   now})]
          (migrate!)
          (is (= {false #{rev-dash-1-old rev-dash-2-old rev-card-1-old rev-card-2-old}
                  true  #{rev-dash-1-new rev-dash-2-new rev-card-1-new rev-card-2-new rev-card-3-new}}
                 (update-vals (group-by :most_recent (t2/select (t2/table-name :model/Revision))) #(set (map :id %))))))))))

(deftest ^:mb/old-migrations-test populate-is-defective-duplicate-test
  (testing "Migration v49.2024-06-27T00:00:02 populates is_defective_duplicate correctly"
    (impl/test-migrations ["v49.2024-06-27T00:00:00" "v49.2024-06-27T00:00:08"] [migrate!]
      (when (= (mdb/db-type) :postgres)
        ;; This is to test what happens when Postgres is rolled back to 48 from 49, and
        ;; then rolled back to 49 again. The rollback to 48 will cause the
        ;; idx_uniq_field_table_id_parent_id_name_2col index to be dropped
        (t2/query "DROP INDEX IF EXISTS idx_uniq_field_table_id_parent_id_name_2col;"))
      (let [db-id (t2/insert-returning-pk! :metabase_database
                                           {:details    "{}"
                                            :created_at [:now]
                                            :updated_at [:now]
                                            :engine     "h2"
                                            :is_sample  false
                                            :name       "populate-is-defective-duplicate-test-db"})
            table! (fn []
                     (t2/insert-returning-instance! :metabase_table
                                                    {:db_id      db-id
                                                     :name       (mt/random-name)
                                                     :created_at [:now]
                                                     :updated_at [:now]
                                                     :active     true}))
            field! (fn [table values]
                     (t2/insert-returning-instance! :metabase_field
                                                    (merge {:table_id      (:id table)
                                                            :parent_id     nil
                                                            :base_type     "type/Text"
                                                            :database_type "TEXT"
                                                            :created_at    [:now]
                                                            :updated_at    [:now]}
                                                           values)))
            earlier #t "2023-01-01T00:00:00"
            later   #t "2024-01-01T00:00:00"
              ; 1.
            table-1 (table!)
            cases-1 {; field                                                                                 ; is_defective_duplicate
                     (field! table-1 {:name "F1", :active true,  :nfc_path "NOT NULL", :created_at later})   false
                     (field! table-1 {:name "F1", :active false, :nfc_path nil,        :created_at earlier}) true}
              ; 2.
            table-2 (table!)
            cases-2 {(field! table-2 {:name "F2", :active true,  :nfc_path nil,        :created_at later})   false
                     (field! table-2 {:name "F2", :active true,  :nfc_path "NOT NULL", :created_at earlier}) true}
              ; 3.
            table-3 (table!)
            cases-3 {(field! table-3 {:name "F3", :active true,  :nfc_path nil,        :created_at earlier}) false
                     (field! table-3 {:name "F3", :active true,  :nfc_path nil,        :created_at later})   true}
              ; 4.
            table-4 (table!)
            cases-4 {(field! table-4 {:name "F4", :active true,  :nfc_path nil,        :created_at earlier}) false
                     (field! table-4 {:name "F4", :active false, :nfc_path nil,        :created_at later})   true
                     (field! table-4 {:name "F4", :active false, :nfc_path "NOT NULL", :created_at earlier}) true
                     (field! table-4 {:name "F4", :active false, :nfc_path "NOT NULL", :created_at later})   true}
              ; 5.
            table-5 (table!)
            field-no-parent-1   (field! table-5 {:name "F5", :active true,  :parent_id nil})
            field-no-parent-2   (field! table-5 {:name "F5", :active false, :parent_id nil})
            field-with-parent-1 (field! table-5 {:name "F5", :active true,  :parent_id (:id field-no-parent-1)})
            field-with-parent-2 (field! table-5 {:name "F5", :active true,  :parent_id (:id field-no-parent-2)})
            cases-5 {field-no-parent-1 false
                     field-no-parent-2 true
                     field-with-parent-1 false
                     field-with-parent-2 false}
            assert-defective-cases (fn [field->defective?]
                                     (doseq [[field-before defective?] field->defective?]
                                       (let [field-after (t2/select-one :metabase_field :id (:id field-before))]
                                         (is (= defective? (:is_defective_duplicate field-after))))))]
        (migrate!)
        (testing "1. Active is 1st preference"
          (assert-defective-cases cases-1))
        (testing "2. NULL nfc_path is 2nd preference"
          (assert-defective-cases cases-2))
        (testing "3. Earlier created_at is 3rd preference"
          (assert-defective-cases cases-3))
        (testing "4. More than two fields can be defective"
          (assert-defective-cases cases-4))
        (testing "5. Fields with different parent_id's are not defective duplicates"
          (assert-defective-cases cases-5))
        (when (not= (mdb/db-type) :mysql) ; skipping MySQL because of rollback flakes (metabase#37434)
          (testing "Migrate down succeeds"
            (migrate! :down 48)))))))

(deftest ^:mb/old-migrations-test is-defective-duplicate-constraint-test
  (testing "Migrations for H2 and MySQL to prevent duplicate fields"
    (impl/test-migrations ["v49.2024-06-27T00:00:00" "v49.2024-06-27T00:00:08"] [migrate!]
      (let [db-id (t2/insert-returning-pk! :metabase_database
                                           {:details    "{}"
                                            :created_at [:now]
                                            :updated_at [:now]
                                            :engine     "h2"
                                            :is_sample  false
                                            :name       "populate-is-defective-duplicate-test-db"})
            table (t2/insert-returning-instance! :metabase_table
                                                 {:db_id      db-id
                                                  :name       (mt/random-name)
                                                  :created_at [:now]
                                                  :updated_at [:now]
                                                  :active     true})
            field! (fn [values]
                     (t2/insert-returning-instance! :metabase_field
                                                    (merge {:table_id      (:id table)
                                                            :parent_id     nil
                                                            :base_type     "type/Text"
                                                            :database_type "TEXT"
                                                            :created_at    [:now]
                                                            :updated_at    [:now]}
                                                           values)))
            field-no-parent-1     (field! {:name "F1", :active true, :parent_id nil})
            field-no-parent-2     (field! {:name "F2", :active true, :parent_id nil})
            defective+field-thunk [; A field is defective if they have non-unique (table, name) but parent_id is NULL
                                   [true  #(field! {:name "F1", :active true, :parent_id nil, :nfc_path "NOT NULL"})]
                                   ; A field is not defective if they have non-unique (table, name) but different parent_id
                                   [false #(field! {:name "F1", :active true, :parent_id (:id field-no-parent-1)})]
                                   [false #(field! {:name "F1", :active true, :parent_id (:id field-no-parent-2)})]]
            fields-to-clean-up    (atom [])
            clean-up-fields!      (fn []
                                    (t2/delete! :metabase_field :id [:in (map :id @fields-to-clean-up)])
                                    (reset! fields-to-clean-up []))]
        (if (= (mdb/db-type) :postgres)
          (testing "Before the migrations, Postgres does not allow fields to have the same table, name, but different parent_id"
            (doseq [[defective? field-thunk] defective+field-thunk]
              (if defective?
                (is (thrown? Exception (field-thunk)))
                (let [field (field-thunk)]
                  (is (some? field))
                  (swap! fields-to-clean-up conj field)))))
          (testing "Before the migrations, all fields are allowed"
            (doseq [[_ field-thunk] defective+field-thunk]
              (let [field (field-thunk)]
                (is (some? field))
                (swap! fields-to-clean-up conj field)))))
        (migrate!)
        (clean-up-fields!)
        (testing "After the migrations, only allow fields that have the same table, name, but different parent_id"
          (doseq [[defective? field-thunk] defective+field-thunk]
            (if defective?
              (is (thrown? Exception (field-thunk)))
              (let [field (field-thunk)]
                (is (some? field))
                (swap! fields-to-clean-up conj field)))))
        (when (not= (mdb/db-type) :mysql) ; skipping MySQL because of rollback flakes (metabase#37434)
          (testing "Migrate down succeeds"
            (migrate! :down 48))
          (clean-up-fields!)
          (testing "After rolling back the migrations, all fields are allowed"
            ;; Postgres' unique index is removed on rollback, so we can add defective fields
            ;; This is needed to allow load-from-h2 to Postgres and then downgrading to work
            (testing "After migrating down, all fields are allowed"
              (doseq [[_ field-thunk] defective+field-thunk]
                (is (some? (field-thunk))))))
          (testing "Migrate up again succeeds"
            (migrate!)))))))

(deftest ^:mb/old-migrations-test is-defective-duplicate-constraint-load-from-h2
  (testing "Test that you can use load-from-h2 with fields that meet the conditions for is_defective_duplicate=TRUE"
    ;; In this test:
    ;; 1. starting from an H2 app DB, create a field that meets the conditions for is_defective_duplicate=TRUE
    ;; 2. migrate, adding constraints around is_defective_duplicate to prevent duplicates
    ;; 3. test load-from-h2 works successfully by migrating to MySQL or Postgres
    ;; 4. test you can downgrade and upgrade again after that
    (when (#{:mysql :postgres} (mdb/db-type))
      (let [original-app-db-type (mdb/db-type)]
        (impl/test-migrations-for-driver!
         :h2
         ["v49.2024-06-27T00:00:00" "v49.2024-06-27T00:00:08"]
         (fn [migrate!]
           (let [db-id (t2/insert-returning-pk! :metabase_database
                                                {:details    "{}"
                                                 :created_at [:now]
                                                 :updated_at [:now]
                                                 :engine     "h2"
                                                 :is_sample  false
                                                 :name       ""})
                 table (t2/insert-returning-instance! :metabase_table
                                                      {:db_id      db-id
                                                       :name       (mt/random-name)
                                                       :created_at [:now]
                                                       :updated_at [:now]
                                                       :active     true})
                 field! (fn [values]
                          (t2/insert-returning-instance! :metabase_field
                                                         (merge {:table_id      (:id table)
                                                                 :active        true
                                                                 :parent_id     nil
                                                                 :base_type     "type/Text"
                                                                 :database_type "TEXT"
                                                                 :created_at    [:now]
                                                                 :updated_at    [:now]}
                                                                values)))
                 _normal-field           (field! {:name "F1", :parent_id nil})
                 create-defective-field! #(field! {:name "F1", :parent_id nil})
                 defective-field-id      (:id (create-defective-field!))]
             (testing "Before the migration, creating a defective duplicate field is allowed"
               (is (some? defective-field-id)))
             (migrate!)
             (testing "After the migration, defective duplicate fields are not allowed"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unique index" (field! {:name "F1", :parent_id nil}))))
             (mt/with-temp-dir [dir nil]
               (let [h2-filename (str dir "/dump")]
                 (dump-to-h2/dump-to-h2! h2-filename) ; this migrates the DB back to the newest and creates a dump
                 (let [db-def      {:database-name "field-test-db"}
                       data-source (load-from-h2-test/get-data-source original-app-db-type db-def)]
                   (load-from-h2-test/create-current-database! original-app-db-type db-def data-source)
                   (mdb/with-application-db (mdb.connection/application-db original-app-db-type data-source)
                     (load-from-h2/load-from-h2! h2-filename)
                     (testing "The defective field should still exist after loading from H2"
                       (is (= #{defective-field-id}
                              (t2/select-pks-set (t2/table-name :model/Field) :is_defective_duplicate true)))))
                   (when-not (= original-app-db-type :mysql) ; skipping MySQL because of rollback flakes (metabase#37434)
                     (testing "Migrating down to 48 should still work"
                       (migrate! :down 48))
                     (testing "The defective field should still exist after loading from H2 and downgrading"
                       (is (t2/exists? (t2/table-name :model/Field) :id defective-field-id)))
                     (testing "Migrating up again should still work"
                       (migrate!)))))))))))))

(deftest ^:mb/old-migrations-test deactivate-defective-duplicates-test
  (testing "Migration v49.2024-06-27T00:00:09"
    (impl/test-migrations ["v49.2024-06-27T00:00:09"] [migrate!]
      (let [db-id         (t2/insert-returning-pk! :metabase_database
                                                   {:details    "{}"
                                                    :created_at [:now]
                                                    :updated_at [:now]
                                                    :engine     "h2"
                                                    :is_sample  false
                                                    :name       "some_db"})
            table         (t2/insert-returning-instance! :metabase_table
                                                         {:db_id      db-id
                                                          :name       "some_table"
                                                          :created_at [:now]
                                                          :updated_at [:now]
                                                          :active     true})
            field!        (fn [values]
                            (t2/insert-returning-instance! :metabase_field
                                                           (merge {:table_id      (:id table)
                                                                   :active        true
                                                                   :parent_id     nil
                                                                   :base_type     "type/Text"
                                                                   :database_type "TEXT"
                                                                   :created_at    [:now]
                                                                   :updated_at    [:now]}
                                                                  values)))
            active+field [[true  (field! {:name "x", :is_defective_duplicate true,  :nfc_path "[\"x\",\"y\"]"})]
                          [true  (field! {:name "x", :is_defective_duplicate false, :nfc_path nil})]
                          [false (field! {:name "x", :is_defective_duplicate true,  :nfc_path nil})]
                          [false (field! {:name "x", :is_defective_duplicate true,  :nfc_path "[\"x\"]"})]]]
        (migrate!)
        (testing "After the migration, fields are deactivated correctly"
          (doseq [[active? field] active+field]
            (is (= active? (t2/select-one-fn :active :metabase_field :id (:id field))))))))))

(deftest ^:mb/old-migrations-test populate-new-permission-fields-works
  (testing "Migration v49.2024-08-21T08:33:10"
    (impl/test-migrations ["v49.2024-08-21T08:33:06" "v49.2024-08-21T08:33:10"] [migrate!]
      (let [read-coll-id (t2/insert-returning-pk! :collection (merge (mt/with-temp-defaults :model/Collection)
                                                                     {:slug "foo"}))
            read-coll-path (perms/collection-read-path read-coll-id)
            write-coll-id (t2/insert-returning-pk! :collection (merge (mt/with-temp-defaults :model/Collection)
                                                                      {:slug "foo"}))
            write-coll-path (perms/collection-readwrite-path write-coll-id)

            ;; a nonexistent collection permission - should get deleted!
            nonexistent-path "/collection/99123457/"
            nonexistent-read-path "/collection/99123456/read/"

            both-perms-id (t2/insert-returning-pk! :collection (merge (mt/with-temp-defaults :model/Collection)
                                                                      {:slug "foo"}))]
        (t2/insert! :permissions {:object nonexistent-path
                                  :group_id (u/the-id (perms-group/all-users))})
        (t2/insert! :permissions {:object nonexistent-read-path
                                  :group_id (u/the-id (perms-group/all-users))})
        (t2/insert! :permissions {:object read-coll-path :group_id (u/the-id (perms-group/all-users))})
        (t2/insert! :permissions {:object write-coll-path :group_id (u/the-id (perms-group/all-users))})
        (t2/insert! :permissions {:object (perms/collection-readwrite-path both-perms-id)
                                  :group_id (u/the-id (perms-group/all-users))})
        (t2/insert! :permissions {:object (perms/collection-read-path both-perms-id)
                                  :group_id (u/the-id (perms-group/all-users))})
        (migrate!)
        (testing "the valid permissions objects got updated correctly"
          (is (= [{:collection_id read-coll-id
                   :perm_type :perms/collection-access
                   :perm_value :read
                   :object (str "/collection/" read-coll-id "/read/")}
                  {:collection_id write-coll-id
                   :perm_type :perms/collection-access
                   :perm_value :read-and-write
                   :object (str "/collection/" write-coll-id "/")}
                  ;; NOTE: We have two `:perms/collection-access` values for `both-perms-id`, because there were two
                  ;; permissions rows to start with. The migration doesn't do any kind of coalescing or deduplication
                  ;; - we may want do do that down the road.
                  {:collection_id both-perms-id
                   :perm_type :perms/collection-access
                   :perm_value :read-and-write
                   :object (str "/collection/" both-perms-id "/")}
                  {:collection_id both-perms-id
                   :perm_type :perms/collection-access
                   :perm_value :read
                   :object (str "/collection/" both-perms-id "/read/")}]
                 (->> [read-coll-id write-coll-id both-perms-id]
                      (mapcat #(t2/select :model/Permissions :collection_id %))
                      (map #(select-keys % [:collection_id :perm_type :perm_value :object]))))))
        (testing "the invalid permissions (for a nonexistent table) were deleted"
          (is (empty? (t2/select :model/Permissions :object [:in [nonexistent-path nonexistent-read-path]]))))))))

;;;
;;; 50 tests
;;;

(defn- clear-permissions!
  []
  (t2/delete! (t2/table-name :model/Permissions) {:where [:not= :object "/"]})
  (t2/delete! (t2/table-name :model/DataPermissions))
  (t2/delete! :connection_impersonations)
  (t2/delete! :sandboxes))

(deftest ^:mb/old-migrations-test data-access-permissions-schema-migration-basic-test
  (testing "Data access permissions are correctly migrated from `permissions` to `data_permissions`"
    (impl/test-migrations "v50.2024-01-10T03:27:30" [migrate!]
      (let [group-id   (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
            table-id-1 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))
            table-id-2 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 2"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC/with\\slash"
                                                                                      :active     true}))]
        (testing "Unrestricted data access for a DB"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/" db-id)})
          (migrate!)
          (is (= "unrestricted" (t2/select-one-fn :perm_value
                                                  (t2/table-name :model/DataPermissions)
                                                  :db_id db-id :table_id nil :group_id group-id)))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Unrestricted not-native data access for a DB"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/" db-id)})
          (migrate!)
          (is (= "unrestricted" (t2/select-one-fn :perm_value
                                                  (t2/table-name :model/DataPermissions)
                                                  :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Unrestricted data access for a schema"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/PUBLIC/" db-id)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Unrestricted data access for a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/PUBLIC/table/%d/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Query access to a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/PUBLIC/table/%d/query/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Segmented query access to a table - maps to unrestricted data access; sandboxing is determined by the
                                     `sandboxes` table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/PUBLIC/table/%d/query/segmented/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "No self service database access"
          (clear-permissions!)
          (migrate!)
          (is (= "no-self-service"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Granular table permissions"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/schema/PUBLIC\\/with\\\\slash/table/%d/" db-id table-id-2)})
          (migrate!)
          (is (nil?
               (t2/select-one-fn :perm_value
                                 (t2/table-name :model/DataPermissions)
                                 :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (= "no-self-service"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id :perm_type "perms/data-access"))))
        (testing "Block permissions for a database"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/block/db/%d/" db-id)})
          (migrate!)
          (is (= "block" (t2/select-one-fn :perm_value
                                           (t2/table-name :model/DataPermissions)
                                           :db_id db-id :table_id nil :group_id group-id :perm_type "perms/data-access")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/data-access"))))))))

(deftest ^:mb/old-migrations-test native-query-editing-permissions-schema-migration-test
  (testing "Native query editing permissions are correctly migrated from `permissions` to `data_permissions`"
    (impl/test-migrations "v50.2024-01-10T03:27:31" [migrate!]
      (let [group-id (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id    (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                       :engine     "postgres"
                                                                                       :created_at [:now]
                                                                                       :updated_at [:now]
                                                                                       :details    "{}"}))]
        (testing "Native query editing allowed"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/" db-id)})
          (migrate!)
          (is (= "yes" (t2/select-one-fn :perm_value
                                         (t2/table-name :model/DataPermissions)
                                         :db_id db-id :table_id nil :group_id group-id :perm_type "perms/native-query-editing"))))
        (testing "Native query editing explicitly allowed"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/db/%d/native/" db-id)})
          (migrate!)
          (is (= "yes" (t2/select-one-fn :perm_value
                                         (t2/table-name :model/DataPermissions)
                                         :db_id db-id :table_id nil :group_id group-id :perm_type "perms/native-query-editing"))))
        (testing "Native query editing not allowed"
          (clear-permissions!)
          (migrate!)
          (is (= "no" (t2/select-one-fn :perm_value
                                        (t2/table-name :model/DataPermissions)
                                        :db_id db-id :table_id nil :group_id group-id :perm_type "perms/native-query-editing"))))))))

(deftest ^:mb/old-migrations-test download-results-permissions-schema-migration-test
  (testing "Download results permissions are correctly migrated from `permissions` to `data_permissions`"
    (impl/test-migrations "v50.2024-01-10T03:27:32" [migrate!]
      (let [group-id   (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
            table-id-1 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))
            table-id-2 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 2"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))
            table-id-3 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 3"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))]
        (testing "One-million-rows download access for a DB"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/db/%d/" db-id)})
          (migrate!)
          (is (= "one-million-rows" (t2/select-one-fn :perm_value
                                                      (t2/table-name :model/DataPermissions)
                                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results")))
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/db/%d/schema/" db-id)})
          (migrate!)
          (is (= "one-million-rows" (t2/select-one-fn :perm_value
                                                      (t2/table-name :model/DataPermissions)
                                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "Ten-thousand-rows download access for a DB"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/limited/db/%d/" db-id)})
          (migrate!)
          (is (= "ten-thousand-rows" (t2/select-one-fn :perm_value
                                                       (t2/table-name :model/DataPermissions)
                                                       :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results")))
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/limited/db/%d/schema/" db-id)})
          (migrate!)
          (is (= "ten-thousand-rows" (t2/select-one-fn :perm_value
                                                       (t2/table-name :model/DataPermissions)
                                                       :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "No download access for a DB"
          (clear-permissions!)
          (migrate!)
          (is (= "no" (t2/select-one-fn :perm_value
                                        (t2/table-name :model/DataPermissions)
                                        :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "One-million-rows download access for a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/db/%d/schema/PUBLIC/table/%d/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (= "one-million-rows"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "One-million-rows download access for a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/db/%d/schema/PUBLIC/table/%d/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (= "one-million-rows"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "Ten-thousand-rows download access for a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/download/limited/db/%d/schema/PUBLIC/table/%d/" db-id table-id-1)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/download-results")))
          (is (= "ten-thousand-rows"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/download-results"))))
        (testing "Granular table permissions"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) [{:group_id group-id
                                                           :object   (format "/download/db/%d/schema/PUBLIC/table/%d/" db-id table-id-1)}
                                                          {:group_id group-id
                                                           :object   (format "/download/limited/db/%d/schema/PUBLIC/table/%d/" db-id table-id-2)}])
          (migrate!)
          (is (nil?
               (t2/select-one-fn :perm_value
                                 (t2/table-name :model/DataPermissions)
                                 :db_id db-id :table_id nil :group_id group-id)))
          (is (= "one-million-rows"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id)))
          (is (= "ten-thousand-rows"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id)))
          (is (= "no"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-3 :group_id group-id))))))))

(deftest ^:mb/old-migrations-test manage-table-metadata-permissions-schema-migration-test
  (testing "Manage table metadata permissions are correctly migrated from `permissions` to `data_permissions`"
    (impl/test-migrations "v50.2024-01-10T03:27:33" [migrate!]
      (let [group-id   (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
            table-id   (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))]
        (testing "Manage table metadata access for a DB"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/data-model/db/%d/" db-id)})
          (migrate!)
          (is (= "yes" (t2/select-one-fn :perm_value
                                         (t2/table-name :model/DataPermissions)
                                         :db_id db-id :table_id nil :group_id group-id :perm_type "perms/manage-table-metadata")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id :group_id group-id :perm_type "perms/manage-table-metadata"))))
        (testing "No manage table metadata access for a DB"
          (clear-permissions!)
          (migrate!)
          (is (= "no" (t2/select-one-fn :perm_value
                                        (t2/table-name :model/DataPermissions)
                                        :db_id db-id :table_id nil :group_id group-id :perm_type "perms/manage-table-metadata")))
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id :group_id group-id :perm_type "perms/manage-table-metadata"))))
        (testing "Manage table metadata access for a schema"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/data-model/db/%d/schema/PUBLIC/" db-id)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/manage-table-metadata")))
          (is (= "yes"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id :group_id group-id :perm_type "perms/manage-table-metadata"))))
        (testing "Manage table metadata access for a table"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/data-model/db/%d/schema/PUBLIC/table/%d/" db-id table-id)})
          (migrate!)
          (is (nil? (t2/select-one-fn :perm_value
                                      (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id nil :group_id group-id :perm_type "perms/manage-table-metadata")))
          (is (= "yes"
                 (t2/select-one-fn :perm_value
                                   (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id :group_id group-id :perm_type "perms/manage-table-metadata"))))))))

(deftest ^:mb/old-migrations-test manage-database-permissions-schema-migration-test
  (testing "Manage database permissions are correctly migrated from `permissions` to `data_permissions`"
    (impl/test-migrations "v50.2024-01-10T03:27:34" [migrate!]
      (let [group-id   (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))]
        (testing "Manage database permission"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/Permissions) {:group_id group-id
                                                          :object   (format "/details/db/%d/" db-id)})
          (migrate!)
          (is (= "yes" (t2/select-one-fn :perm_value
                                         (t2/table-name :model/DataPermissions)
                                         :db_id db-id :group_id group-id :perm_type "perms/manage-database"))))
        (testing "No manage database permission"
          (clear-permissions!)
          (migrate!)
          (is (= "no" (t2/select-one-fn :perm_value
                                        (t2/table-name :model/DataPermissions)
                                        :db_id db-id :group_id group-id :perm_type "perms/manage-database"))))))))

(deftest ^:mb/old-migrations-test create-internal-user-test
  (testing "The internal user is created if it doesn't already exist"
    (impl/test-migrations "v50.2024-03-28T16:30:35" [migrate!]
      (let [get-users #(t2/query {:select [:*] :from [:core_user]})]
        (is (= [] (get-users)))
        (migrate!)
        (is (=? [{:id               config/internal-mb-user-id
                  :first_name       "Metabase"
                  :last_name        "Internal"
                  :email            "internal@metabase.com"
                  :password         nil
                  :password_salt    nil
                  :is_active        false
                  :is_superuser     false
                  :login_attributes nil
                  :sso_source       nil
                  :type             "internal"
                  :date_joined      some?}]
                (get-users)))))))

(deftest ^:mb/old-migrations-test create-internal-user-test-2
  (testing "The internal user isn't created again if it already exists"
    (impl/test-migrations "v50.2024-03-28T16:30:35" [migrate!]
      (t2/insert-returning-pks!
       :core_user
       ;; Copied from the old `metabase-enterprise.internal-user` namespace
       {:id               config/internal-mb-user-id
        :first_name       "Metabase"
        :last_name        "Internal"
        :email            "internal@metabase.com"
        :password         (str (random-uuid))
        :password_salt    (str (random-uuid))
        :is_active        false
        :is_superuser     false
        :login_attributes nil
        :sso_source       nil
        :type             "internal"
        :date_joined      [:now]})
      (let [get-users    #(t2/query {:select [:*] :from [:core_user]})
            users-before (get-users)]
        (migrate!)
        (is (= users-before (get-users)))))))

(deftest ^:mb/old-migrations-test data-permissions-migration-rollback-test
  (testing "Data permissions are correctly rolled back from `data_permissions` to `permissions`"
    (impl/test-migrations ["v50.2024-01-04T13:52:51" "v50.2024-02-19T21:32:04"] [migrate!]
      (let [migrate-up!  (fn []
                           (migrate!)
                           (clear-permissions!))
            group-id     (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id        (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                           :engine     "postgres"
                                                                                           :created_at [:now]
                                                                                           :updated_at [:now]
                                                                                           :details    "{}"}))
            table-id     (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                        :name       "Table 1"
                                                                                        :created_at [:now]
                                                                                        :updated_at [:now]
                                                                                        :active     true}))
            table-id-2   (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                        :name       "Table 2"
                                                                                        :created_at [:now]
                                                                                        :updated_at [:now]
                                                                                        :active     true}))
            insert-perm! (fn [perm-type perm-value & [table-id schema]]
                           (t2/insert! (t2/table-name :model/DataPermissions)
                                       :db_id db-id
                                       :group_id group-id
                                       :table_id table-id
                                       :schema_name schema
                                       :perm_type perm-type
                                       :perm_value perm-value))]
        (migrate-up!)
        (insert-perm! "perms/data-access" "unrestricted")
        (migrate! :down 49)
        (is (= [(format "/db/%d/schema/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/data-access" "block")
        (migrate! :down 49)
        (is (= [(format "/block/db/%d/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/data-access" "no-self-service")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/data-access" "unrestricted" table-id "PUBLIC")
        (migrate! :down 49)
        (is (= [(format "/db/%d/schema/PUBLIC/table/%d/" db-id table-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/data-access" "unrestricted" table-id "schema/with\\slashes")
        (migrate! :down 49)
        (is (= [(format "/db/%d/schema/schema\\/with\\\\slashes/table/%d/" db-id table-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/data-access" "no-self-service" table-id "PUBLIC")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/native-query-editing" "yes")
        (migrate! :down 49)
        (is (= [(format "/db/%d/native/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/native-query-editing" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "one-million-rows")
        (migrate! :down 49)
        (is (= [(format "/download/db/%d/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "ten-thousand-rows")
        (migrate! :down 49)
        (is (= [(format "/download/limited/db/%d/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "one-million-rows" table-id "PUBLIC")
        (insert-perm! "perms/download-results" "no" table-id-2 "PUBLIC")
        (migrate! :down 49)
        (is (= #{(format "/download/db/%d/schema/PUBLIC/table/%d/" db-id table-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "ten-thousand-rows" table-id "PUBLIC")
        (insert-perm! "perms/download-results" "no" table-id-2 "PUBLIC")
        (migrate! :down 49)
        (is (= #{(format "/download/limited/db/%d/schema/PUBLIC/table/%d/" db-id table-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        ;; Granular download perms also get limited native download perms if all tables have at least "ten-thousand-rows"
        (migrate-up!)
        (insert-perm! "perms/download-results" "one-million-rows" table-id "PUBLIC")
        (insert-perm! "perms/download-results" "ten-thousand-rows" table-id-2 "PUBLIC")
        (migrate! :down 49)
        (is (= #{(format "/download/db/%d/schema/PUBLIC/table/%d/" db-id table-id)
                 (format "/download/limited/db/%d/schema/PUBLIC/table/%d/" db-id table-id-2)
                 (format "/download/limited/db/%d/native/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "no" table-id "PUBLIC")
        (insert-perm! "perms/download-results" "no" table-id-2 "PUBLIC")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/download-results" "one-million-rows" table-id "schema/with\\slashes")
        (insert-perm! "perms/download-results" "no" table-id-2 "PUBLIC")
        (migrate! :down 49)
        (is (= #{(format "/download/db/%d/schema/schema\\/with\\\\slashes/table/%d/" db-id table-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-table-metadata" "yes")
        (migrate! :down 49)
        (is (= [(format "/data-model/db/%d/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-table-metadata" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-table-metadata" "yes" table-id "PUBLIC")
        (migrate! :down 49)
        (is (= [(format "/data-model/db/%d/schema/PUBLIC/table/%d/" db-id table-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-table-metadata" "yes" table-id "schema/with\\slashes")
        (migrate! :down 49)
        (is (= [(format "/data-model/db/%d/schema/schema\\/with\\\\slashes/table/%d/" db-id table-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-table-metadata" "no" table-id "PUBLIC")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-database" "yes")
        (migrate! :down 49)
        (is (= [(format "/details/db/%d/" db-id)]
               (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/manage-database" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-vec :object (t2/table-name :model/Permissions) :group_id group-id)))))))

(deftest ^:mb/old-migrations-test cache-config-migration-test
  (testing "Caching config is correctly copied over"
    (impl/test-migrations ["v50.2024-06-12T12:33:07"] [migrate!]
      ;; this peculiar setup is to reproduce #44012, `enable-query-caching` should be unencrypted for the condition
      ;; to hit it
      (t2/insert! :setting [{:key "enable-query-caching", :value (encryption/maybe-encrypt "true")}])
      (encryption-test/with-secret-key "whateverwhatever"
        (t2/insert! :setting [{:key "query-caching-ttl-ratio", :value (encryption/maybe-encrypt "100.4")}
                              {:key "query-caching-min-ttl", :value (encryption/maybe-encrypt "123.4")}]))
      (let [user (create-raw-user! (mt/random-email))
            db   (t2/insert-returning-pk! :metabase_database (-> (mt/with-temp-defaults :model/Database)
                                                                 (update :details json/encode)
                                                                 (update :settings json/encode)
                                                                 (update :engine str)
                                                                 (assoc :cache_ttl 10)))
            dash (t2/insert-returning-pk! (t2/table-name :model/Dashboard)
                                          {:name       "A dashboard"
                                           :creator_id (:id user)
                                           :created_at [:now]
                                           :updated_at [:now]
                                           :cache_ttl  20
                                           :parameters ""})
            card (t2/insert-returning-pk! (t2/table-name :model/Card)
                                          {:name                   "Card"
                                           :display                "table"
                                           :dataset_query          "{}"
                                           :visualization_settings "{}"
                                           :cache_ttl              30
                                           :creator_id             (:id user)
                                           :database_id            db
                                           :created_at             [:now]
                                           :updated_at             [:now]})]
        (encryption-test/with-secret-key "whateverwhatever"
          (migrate! :up))
        (is (=? [{:model    "root"
                  :model_id 0
                  :strategy "ttl"
                  :config   {:multiplier      101
                             :min_duration_ms 124}}
                 {:model    "database"
                  :model_id db
                  :strategy "duration"
                  :config   {:duration 10 :unit "hours"}}
                 {:model    "dashboard"
                  :model_id dash
                  :strategy "duration"
                  :config   {:duration 20 :unit "hours"}}
                 {:model    "question"
                  :model_id card
                  :strategy "duration"
                  :config   {:duration 30 :unit "hours"}}]
                (->> (t2/select :cache_config)
                     (mapv #(update % :config json/decode+kw)))))))))

(deftest ^:mb/old-migrations-test cache-config-handle-big-value-test
  (testing "Caching config is correctly copied over"
    (impl/test-migrations ["v50.2024-06-12T12:33:07"] [migrate!]
      (t2/insert! :setting [{:key "enable-query-caching", :value (encryption/maybe-encrypt "true")}
                            {:key "query-caching-ttl-ratio", :value (encryption/maybe-encrypt (str (bigint 10e11)))}
                            {:key "query-caching-min-ttl", :value (encryption/maybe-encrypt (str (bigint 10e11)))}])
      (migrate!)
      (is (=? [{:model    "root"
                :strategy "ttl"
                :config   {:multiplier      2147483647
                           :min_duration_ms 2147483647}}]
              (->> (t2/select :cache_config)
                   (mapv #(update % :config json/decode+kw))))))))

(deftest ^:mb/old-migrations-test cache-config-migration-test-2
  (testing "And not copied if caching is disabled"
    (impl/test-migrations ["v50.2024-04-12T12:33:07"] [migrate!]
      (t2/insert! :setting [{:key "enable-query-caching", :value (encryption/maybe-encrypt "false")}
                            {:key "query-caching-ttl-ratio", :value (encryption/maybe-encrypt "100")}
                            {:key "query-caching-min-ttl", :value (encryption/maybe-encrypt "123")}])
      ;; this one to have custom configuration to check they are not copied over
      (t2/insert-returning-pk! :metabase_database (-> (mt/with-temp-defaults :model/Database)
                                                      (update :details json/encode)
                                                      (update :settings json/encode)
                                                      (update :engine str)
                                                      (assoc :cache_ttl 10)))
      (migrate!)
      (is (= []
             (t2/select :cache_config))))))

(deftest ^:mb/old-migrations-test cache-config-mysql-update-test
  (when (= (mdb/db-type) :mysql)
    (testing "Root cache config for mysql is updated with correct values"
      (encryption-test/with-secret-key "whateverwhatever"
        (impl/test-migrations ["v50.2024-06-12T12:33:07"] [migrate!]
          (t2/insert! :setting [{:key "enable-query-caching", :value (encryption/maybe-encrypt "true")}
                                {:key "query-caching-ttl-ratio", :value (encryption/maybe-encrypt "100.4")}
                                {:key "query-caching-min-ttl", :value (encryption/maybe-encrypt "123.4")}])
          ;; the idea here is that `v50.2024-04-12T12:33:09` during execution with partially encrypted data (see
          ;; `cache-config-migration-test`) instead of throwing an error just silently put zeros in config. If config
          ;; contains zeros, we assume human did not touch it yet and update with existing (decrypted thanks to
          ;; `v50.2024-06-12T12:33:07`) settings
          (t2/insert! :cache_config {:model    "root"
                                     :model_id 0
                                     :strategy "ttl"
                                     :config   (json/encode {:multiplier      0
                                                             :min_duration_ms 0})})
          (migrate!)
          (is (=? {:model    "root"
                   :model_id 0
                   :strategy "ttl"
                   :config {:multiplier      101
                            :min_duration_ms 124}}
                  (-> (t2/select-one :cache_config)
                      (update :config json/decode+kw)))))))))

(deftest ^:mb/old-migrations-test cache-config-old-id-cleanup
  (testing "Cache config migration old id is removed from databasechangelog"
    (impl/test-migrations ["v50.2024-06-28T12:35:50"] [migrate!]
      (let [clog       (keyword (liquibase/changelog-table-name (mdb/data-source)))
            last-order (:orderexecuted (t2/select-one clog {:order-by [[:orderexecuted :desc]]}))]
        (t2/insert! clog [{:id            "v50.2024-04-12T12:33:09"
                           :author        "piranha"
                           :filename      "001_update_migrations.yaml"
                           :dateexecuted  [:now]
                           :orderexecuted (inc last-order)
                           :exectype      "EXECUTED"}])
        (is (=? {:id            "v50.2024-04-12T12:33:09"
                 :orderexecuted pos?}
                (t2/select-one clog :id "v50.2024-04-12T12:33:09")))
        (migrate!)
        (is (nil? (t2/select-one clog :id "v50.2024-04-12T12:33:09")))))))

(deftest ^:mb/old-migrations-test split-data-permissions-migration-test
  (testing "View Data and Create Query permissions are created correctly based on existing data permissions"
    (impl/test-migrations ["v50.2024-02-26T22:15:54" "v50.2024-02-26T22:15:55"] [migrate!]
      (let [group-id   (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
            table-id-1 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))
            table-id-2 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 2"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))]
        (testing "Unrestricted data access + native query editing"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/native-query-editing"
                                                              :perm_value "yes"})
          (migrate!)
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "query-builder-and-native"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/create-queries"))))
        (testing "Unrestricted data access + no native query editing"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/native-query-editing"
                                                              :perm_value "no"})
          (migrate!)
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "query-builder"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/create-queries"))))
        (testing "No self-service data access + no native query editing"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/native-query-editing"
                                                              :perm_value "no"})
          (migrate!)
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "no"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/create-queries"))))
        (testing "Blocked data access + no native query editing"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "block"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id
                                                              :perm_type "perms/native-query-editing"
                                                              :perm_value "no"})
          (migrate!)
          (is (= "blocked"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "no"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/create-queries"))))
        (testing "Granular (table-level) data access"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-1
                                                              :schema_name "PUBLIC"
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-2
                                                              :schema_name "PUBLIC"
                                                              :group_id group-id
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (migrate!)
          ;; Granular data-access permissions always map to DB-level unrestricted view-data permissions
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id :perm_type "perms/view-data")))
          (is (= "query-builder"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id :perm_type "perms/create-queries")))
          (is (= "no"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id :perm_type "perms/create-queries"))))))))

;; every scenario reuses one expensive test-migrations rollback window; splitting re-runs it per case
#_{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
(deftest ^:mb/old-migrations-test split-data-permissions-legacy-no-self-service-migration-test
  (testing "view-data is set to `legacy-no-self-service` for groups that meet specific conditions"
    (impl/test-migrations ["v50.2024-02-26T22:15:54" "v50.2024-02-26T22:15:55"] [migrate!]
      (let [user-id    (:id (create-raw-user! (mt/random-email)))
            group-id-1 (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group 1"}))
            group-id-2 (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group 2"}))
            _pgm       (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroupMembership)
                                                 {:user_id user-id :group_id group-id-1 :is_group_manager false})
            _pgm       (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroupMembership)
                                                 {:user_id user-id :group_id group-id-2 :is_group_manager false})
            db-id      (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
            table-id-1 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))
            table-id-2 (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 2"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :schema     "PUBLIC"
                                                                                      :active     true}))]
        (testing "No self-service in group 1 and unrestricted in group 2 (normal case)"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-2
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (migrate!)
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-2 :perm_type "perms/view-data"))))
        (testing "No self-service in group 1 and block in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-2
                                                              :perm_type "perms/data-access"
                                                              :perm_value "block"})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "blocked"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-2 :perm_type "perms/view-data"))))
        (testing "Granular perms in group 1 and block in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-1
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-2
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-2
                                                              :perm_type "perms/data-access"
                                                              :perm_value "block"})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "blocked"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-2 :perm_type "perms/view-data"))))
        (testing "No self-service in group 1 and impersonation in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-2
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert-returning-pks! :connection_impersonations {:group_id group-id-2 :db_id db-id :attribute "foo"})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-2 :perm_type "perms/view-data"))))
        (testing "Granular perms in group 1 and impersonation in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-1
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-2
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert-returning-pks! :connection_impersonations {:group_id group-id-2 :db_id db-id :attribute "foo"})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id-1 :perm_type "perms/view-data"))))
        (testing "No self-service in group 1 and sandbox in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :group_id group-id-2
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert-returning-pks! :sandboxes {:group_id group-id-2 :table_id table-id-1})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-2 :perm_type "perms/view-data"))))
        (testing "Granular perms in group 1 and sandbox in group 2"
          (clear-permissions!)
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-1
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-2
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert-returning-pks! :sandboxes {:group_id group-id-2 :table_id table-id-1})
          (migrate!)
          (is (= "legacy-no-self-service"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-1 :group_id group-id-1 :perm_type "perms/view-data")))
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id table-id-2 :group_id group-id-1 :perm_type "perms/view-data")))
          (clear-permissions!)
          ;; If the sandbox is for a different table, the group should not get the legacy-no-self-service permission
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-1
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "no-self-service"})
          (t2/insert! (t2/table-name :model/DataPermissions) {:db_id db-id
                                                              :table_id table-id-2
                                                              :group_id group-id-1
                                                              :perm_type "perms/data-access"
                                                              :perm_value "unrestricted"})
          (t2/insert-returning-pks! :sandboxes {:group_id group-id-2 :table_id table-id-2})
          (migrate!)
          (is (= "unrestricted"
                 (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                   :db_id db-id :table_id nil :group_id group-id-1 :perm_type "perms/view-data")))
          (is (nil? (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-1 :group_id group-id-1 :perm_type "perms/view-data")))
          (is (nil? (t2/select-one-fn :perm_value (t2/table-name :model/DataPermissions)
                                      :db_id db-id :table_id table-id-2 :group_id group-id-1 :perm_type "perms/view-data"))))))))

(deftest ^:mb/old-migrations-test split-data-permissions-migration-rollback-test
  (impl/test-migrations ["v50.2024-01-04T13:52:51" "v50.2024-02-26T22:15:55"] [migrate!]
    (let [migrate-up!  (fn []
                         (migrate!)
                         (clear-permissions!))
          group-id     (first (t2/insert-returning-pks! (t2/table-name :model/PermissionsGroup) {:name "Test Group"}))
          db-id        (first (t2/insert-returning-pks! (t2/table-name :model/Database) {:name       "db"
                                                                                         :engine     "postgres"
                                                                                         :created_at [:now]
                                                                                         :updated_at [:now]
                                                                                         :details    "{}"}))
          table-id     (first (t2/insert-returning-pks! (t2/table-name :model/Table) {:db_id      db-id
                                                                                      :name       "Table 1"
                                                                                      :schema     "PUBLIC"
                                                                                      :created_at [:now]
                                                                                      :updated_at [:now]
                                                                                      :active     true}))
          insert-perm! (fn [perm-type perm-value & [table-id]]
                         (t2/insert! (t2/table-name :model/DataPermissions)
                                     :db_id db-id
                                     :group_id group-id
                                     :table_id table-id
                                     :schema_name "PUBLIC"
                                     :perm_type perm-type
                                     :perm_value perm-value))]
      (testing "DB-level data access"
        (migrate-up!)
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "query-builder-and-native")
        (migrate! :down 49)
        (is (= #{(format "/db/%d/schema/" db-id)
                 (format "/db/%d/native/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "query-builder")
        (migrate! :down 49)
        (is (= #{(format "/db/%d/schema/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "legacy-no-self-service")
        (insert-perm! "perms/create-queries" "no")
        (migrate! :down 49)
        (is (nil? (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "blocked")
        (insert-perm! "perms/create-queries" "no")
        (migrate! :down 49)
        (is (= #{(format "/block/db/%d/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id))))
      (testing "Table-level access"
        (migrate-up!)
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "query-builder" table-id)
        (migrate! :down 49)
        (is (= #{(format "/db/%d/schema/PUBLIC/table/%d/" db-id table-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "no" table-id)
        (migrate! :down 49)
        (is (nil? (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id))))
      (testing "Impersonated data access"
        (migrate-up!)
        (t2/insert-returning-pks! :connection_impersonations {:group_id group-id :db_id db-id :attribute "foo"})
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "query-builder-and-native")
        (migrate! :down 49)
        (is (= #{(format "/db/%d/schema/" db-id)
                 (format "/db/%d/native/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (t2/insert-returning-pks! :connection_impersonations {:group_id group-id :db_id db-id :attribute "foo"})
        (insert-perm! "perms/view-data" "unrestricted")
        (insert-perm! "perms/create-queries" "query-builder")
        (migrate! :down 49)
        (is (= #{(format "/db/%d/schema/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))
        (migrate-up!)
        (insert-perm! "perms/view-data" "blocked" table-id)
        (migrate! :down 49)
        (is (= #{(format "/block/db/%d/" db-id)}
               (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id)))))))

(deftest ^:mb/old-migrations-test dbs-with-a-single-blocked-table-downgrade-to-blocked-dbs
  (impl/test-migrations ["v50.2024-01-04T13:52:51" "v50.2024-02-26T22:15:55"] [migrate!]
    (let [user-id      (t2/insert-returning-pk! (t2/table-name :model/User)
                                                {:first_name  "Howard"
                                                 :last_name   "Hughes"
                                                 :email       "howard@aircraft.com"
                                                 :password    "superstrong"
                                                 :date_joined [:now]})
          db-id        (t2/insert-returning-pk! (t2/table-name :model/Database)
                                                {:name       "DB"
                                                 :engine     "h2"
                                                 :created_at [:now]
                                                 :updated_at [:now]
                                                 :details    "{}"})
          table-id     (t2/insert-returning-pk! (t2/table-name :model/Table)
                                                {:name       "orders"
                                                 :active     true
                                                 :schema "PUBLIC"
                                                 :db_id      db-id
                                                 :created_at #t "2020"
                                                 :updated_at #t "2020"})
          other-table-id (t2/insert-returning-pk! (t2/table-name :model/Table)
                                                  {:name       "other"
                                                   :active     true
                                                   :schema "PUBLIC"
                                                   :db_id      db-id
                                                   :created_at #t "2020"
                                                   :updated_at #t "2020"})
          group-id     (t2/insert-returning-pk! :permissions_group {:name "Test Group"})]
      (perms-group-membership/add-users-to-groups! [{:user user-id :group group-id}])
      (migrate!)
      (clear-permissions!)
      ;; set one table to be unrestricted
      (t2/insert! (t2/table-name :model/DataPermissions)
                  :db_id db-id
                  :group_id group-id
                  :table_id table-id
                  :schema_name "PUBLIC"
                  :perm_type "perms/view-data"
                  :perm_value "unrestricted")
      ;; set the other table to be blocked
      (t2/insert! (t2/table-name :model/DataPermissions)
                  :db_id db-id
                  :group_id group-id
                  :table_id other-table-id
                  :schema_name "PUBLIC"
                  :perm_type "perms/view-data"
                  :perm_value "blocked")
      (is (= 1 (t2/count (t2/table-name :model/DataPermissions) :group_id group-id :table_id table-id :perm_type "perms/view-data")))
      (migrate! :down 49)
      (is (contains?
           (t2/select-fn-set :object :model/Permissions :group_id group-id)
           (str "/block/db/" db-id "/"))))))

(deftest ^:mb/old-migrations-test sandboxing-rollback-test
  ;; Rollback tests flake on MySQL, so only run on Postgres/H2
  (when (#{:postgres :h2} (mdb/db-type))
    (testing "Can we rollback to 49 when sandboxing is configured"
      (impl/test-migrations ["v50.2024-01-10T03:27:29" "v50.2024-06-20T13:21:30"] [migrate!]
        (clear-permissions!)
        (let [db-id      (t2/insert-returning-pk! (t2/table-name :model/Database) {:name       "DB"
                                                                                   :engine     "h2"
                                                                                   :created_at [:now]
                                                                                   :updated_at [:now]
                                                                                   :details    "{}"})
              table-id-1 (t2/insert-returning-pk! (t2/table-name :model/Table) {:db_id      db-id
                                                                                :schema     "SchemaName"
                                                                                :name       "Table 1"
                                                                                :created_at [:now]
                                                                                :updated_at [:now]
                                                                                :active     true})
              table-id-2 (t2/insert-returning-pk! (t2/table-name :model/Table) {:db_id      db-id
                                                                                :schema     "SchemaName"
                                                                                :name       "Table 2"
                                                                                :created_at [:now]
                                                                                :updated_at [:now]
                                                                                :active     true})
              table-id-3 (t2/insert-returning-pk! (t2/table-name :model/Table) {:db_id      db-id
                                                                                :schema     "SchemaName"
                                                                                :name       "Table 3"
                                                                                :created_at [:now]
                                                                                :updated_at [:now]
                                                                                :active     true})
              group-id   (t2/insert-returning-pk! (t2/table-name :model/PermissionsGroup) {:name "Test Group"})
              perm-id-1  (t2/insert-returning-pk! (t2/table-name :model/Permissions)
                                                  {:object   (format "/db/%d/schema/SchemaName/table/%d/query/segmented/" db-id table-id-1)
                                                   :group_id group-id})
              perm-id-2  (t2/insert-returning-pk! (t2/table-name :model/Permissions)
                                                  {:object (format "/db/%d/schema/SchemaName/table/%d/query/segmented/" db-id table-id-2)
                                                   :group_id group-id})
              _          (t2/insert-returning-pk! (t2/table-name :model/Permissions)
                                                  {:object (format "/db/%d/schema/SchemaName/table/%d/" db-id table-id-3)
                                                   :group_id group-id})
              _          (t2/query-one {:insert-into :sandboxes
                                        :values      [{:group_id             group-id
                                                       :table_id             table-id-1
                                                       :attribute_remappings "{\"foo\", 1}"
                                                       :permission_id        perm-id-1}]})
              _          (t2/query-one {:insert-into :sandboxes
                                        :values      [{:group_id             group-id
                                                       :table_id             table-id-2
                                                       :attribute_remappings "{\"foo\", 1}"
                                                       :permission_id        perm-id-2}]})
              expected   {:group_id             group-id
                          :table_id             table-id-1
                          :attribute_remappings "{\"foo\", 1}"}]
          (migrate!)
          (is (=? expected (t2/select-one :sandboxes :table_id table-id-1)))
          (migrate! :down 49)
          (is (=? expected (t2/select-one :sandboxes :table_id table-id-1)))
          (is (= #{(format "/db/%d/schema/SchemaName/table/%d/query/segmented/" db-id table-id-1)
                   (format "/db/%d/schema/SchemaName/table/%d/query/segmented/" db-id table-id-2)
                   (format "/db/%d/schema/SchemaName/table/%d/" db-id table-id-3)}
                 (t2/select-fn-set :object (t2/table-name :model/Permissions) :group_id group-id))))))))

(deftest ^:mb/old-migrations-test view-count-test
  (testing "report_card.view_count and report_dashboard.view_count should be populated"
    (impl/test-migrations ["v50.2024-04-25T16:29:31" "v50.2024-04-25T16:29:36"] [migrate!]
      (let [user-id 13371338 ; use internal user to avoid creating a real user
            db-id   (t2/insert-returning-pk! :metabase_database {:name       "db"
                                                                 :engine     "postgres"
                                                                 :created_at [:now]
                                                                 :updated_at [:now]
                                                                 :details    "{}"})
            table-id (t2/insert-returning-pk! :metabase_table {:active     true
                                                               :db_id      db-id
                                                               :name       "a table"
                                                               :created_at [:now]
                                                               :updated_at [:now]})
            dash-id (t2/insert-returning-pk! :report_dashboard {:name       "A dashboard"
                                                                :creator_id user-id
                                                                :parameters "[]"
                                                                :created_at [:now]
                                                                :updated_at [:now]})
            card-id (t2/insert-returning-pk! :report_card {:creator_id             user-id
                                                           :database_id            db-id
                                                           :dataset_query          "{}"
                                                           :visualization_settings "{}"
                                                           :display                "table"
                                                           :name                   "a card"
                                                           :created_at             [:now]
                                                           :updated_at             [:now]})
            _ (t2/insert-returning-pk! :view_log {:user_id   user-id
                                                  :model     "table"
                                                  :model_id  table-id
                                                  :timestamp [:now]})
            _ (t2/insert-returning-pk! :view_log {:user_id   user-id
                                                  :model     "card"
                                                  :model_id  card-id
                                                  :timestamp [:now]})
            _ (dotimes [_ 2]
                (t2/insert-returning-pk! :view_log {:user_id   user-id
                                                    :model     "dashboard"
                                                    :model_id  dash-id
                                                    :timestamp [:now]}))]
        (migrate!)
        (is (= 1 (t2/select-one-fn :view_count :metabase_table :id table-id)))
        (is (= 1 (t2/select-one-fn :view_count :report_card :id card-id)))
        (is (= 2 (t2/select-one-fn :view_count :report_dashboard :id dash-id)))))))

(deftest ^:mb/old-migrations-test trash-migrations-test
  (impl/test-migrations ["v50.2024-05-29T14:04:47" "v50.2024-05-29T18:42:15"] [migrate!]
    (mt/with-dynamic-fn-redefs [collection/is-trash? (constantly false)]
      (let [collection-id    (t2/insert-returning-pk! (t2/table-name :model/Collection)
                                                      {:name     "Silly Collection"
                                                       :archived true
                                                       :slug     "silly-collection"})
            subcollection-id (t2/insert-returning-pk! (t2/table-name :model/Collection)
                                                      {:name     "Subcollection"
                                                       :slug     "subcollection"
                                                       :archived true
                                                       :location (collection/children-location (t2/select-one :model/Collection :id collection-id))})]
        (migrate!)
        (is (:archived_directly (t2/select-one :model/Collection :id collection-id)))
        (is (not (:archived_directly (t2/select-one :model/Collection :id subcollection-id))))
        (is (= (:archive_operation_id (t2/select-one :model/Collection :id collection-id))
               (:archive_operation_id (t2/select-one :model/Collection :id subcollection-id))))
        (let [trash-collection-id (collection/trash-collection-id)]
          (testing "After a down-migration, the trash is removed entirely."
            (migrate! :down 49)
            (is (nil? (t2/select-one :model/Collection :name "Trash")))
            (is (= "/" (t2/select-one-fn :location :model/Collection :id collection-id)))
            (is (= (str "/" collection-id "/") (t2/select-one-fn :location :model/Collection :id subcollection-id))))
          (testing "we can migrate back up"
            (migrate!)
            (is (:archived_directly (t2/select-one :model/Collection :id collection-id)))
            (is (not (:archived_directly (t2/select-one :model/Collection :id subcollection-id))))
            (is (not= trash-collection-id (t2/select-one-pk :model/Collection :type "trash")))
            (is (= (str "/" collection-id "/")
                   (t2/select-one-fn :location :model/Collection :id subcollection-id)))))))))

(deftest ^:mb/old-migrations-test trash-migrations-make-archive-operation-ids-correctly
  (impl/test-migrations ["v50.2024-05-29T14:04:47" "v50.2024-05-29T18:42:15"] [migrate!]
    (mt/with-dynamic-fn-redefs [collection/is-trash? (constantly false)]
      (let [relevant-collection-ids (atom #{})
            parent-id (fn [id]
                        (:parent_id (t2/hydrate (t2/select-one :model/Collection :id id) :parent_id)))
            make-collection! (fn [{:keys [archived? in]}]
                               (let [result (t2/insert-returning-pk!
                                             (t2/table-name :model/Collection) {:archived archived?
                                                                                :name (str (gensym))
                                                                                :slug (#'collection/slugify (str (gensym)))
                                                                                :location (if in
                                                                                            (collection/children-location (t2/select-one :model/Collection :id in))
                                                                                            "/")})]
                                 (swap! relevant-collection-ids conj result)
                                 result))
            a (make-collection! {:archived? true})
            b (make-collection! {:archived? false :in a})
            c (make-collection! {:archived? true :in b})
            d (make-collection! {:archived? true :in c})
            e (make-collection! {:archived? true :in d})
            f (make-collection! {:archived? true :in e})
            g (make-collection! {:archived? true :in e})
            h (make-collection! {:archived? false :in g})
            i (make-collection! {:archived? true :in h})]
        (migrate!)
        (let [archive-operation-id->collection-ids (m/map-vals #(into #{} (map :id %)) (group-by :archive_operation_id (t2/select :model/Collection :id [:in @relevant-collection-ids])))]
          (is (= 4 (count archive-operation-id->collection-ids)))
          (testing "Each contiguous subtree has its own archive_operation_id"
            (is (= #{#{a} ;; => A is one subtree, none of its children are archived.
                     #{c d e f g} ;; => C/D/E/[F,G] is a big ol' subtree
                     #{i} ;; => I is the last archived subtree. It's a grandchild of G, but H isn't archived.
                     #{b h}} ;; => not archived at all, `archive_operation_id` is nil
                   (set (vals archive-operation-id->collection-ids)))))
          (testing "Trashed directly is correctly set"
            (is (= {true #{a c i}
                    false #{d e f g}
                    nil #{b h}}
                   (m/map-vals #(into #{} (map :id %)) (group-by :archived_directly (t2/select :model/Collection :id [:in @relevant-collection-ids])))))))
        ;; We can roll back. Nothing got moved around.
        (migrate! :down 49)
        (is (= nil (parent-id a)))
        (is (= a (parent-id b)))
        (is (= b (parent-id c)))
        (is (= c (parent-id d)))
        (is (= d (parent-id e)))
        (is (= e (parent-id f)))
        (is (= e (parent-id g)))
        (is (= g (parent-id h)))
        (is (= h (parent-id i)))
        (migrate!)
        (let [archive-operation-id->collection-ids (m/map-vals #(into #{} (map :id %)) (group-by :archive_operation_id (t2/select :model/Collection :id [:in @relevant-collection-ids])))]
          (is (= 4 (count archive-operation-id->collection-ids)))
          (doseq [id (keys archive-operation-id->collection-ids)]
            (when-not (nil? id)
              (is (uuid? (java.util.UUID/fromString id)))))
          (testing "Run the same test as above just to make sure that it survives the round trip"
            (is (= #{#{a} ;; => A is one subtree, none of its children are archived.
                     #{c d e f g} ;; => C/D/E/[F,G] is a big ol' subtree
                     #{i} ;; => I is the last archived subtree. It's a grandchild of G, but H isn't archived.
                     #{b h}} ;; => not archived at all, `archive_operation_id` is nil
                   (set (vals archive-operation-id->collection-ids))))))))))

;;;
;;; 51 tests
;;;

(deftest ^:mb/old-migrations-test populate-enabled-embedding-settings-works
  (testing "Check that embedding settings are nil when enable-embedding is nil"
    (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
      (t2/delete! :setting :key "enable-embedding")
      (migrate!)
      (is (= nil (t2/select-one :setting :key "enable-embedding-interactive")))
      (is (= nil (t2/select-one :setting :key "enable-embedding-static")))
      (is (= nil (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-sdk"))))))
  (testing "Check that embedding settings are true when enable-embedding is true"
    (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
      (t2/delete! :setting :key "enable-embedding")
      (t2/insert! :setting {:key "enable-embedding" :value (encryption/maybe-encrypt "true")})
      (migrate!)
      (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-interactive"))))
      (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-static"))))
      (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-sdk"))))))
  (testing "Check that embedding settings are false when enable-embedding is false"
    (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
      (t2/delete! :setting :key "enable-embedding")
      (t2/insert! :setting {:key "enable-embedding" :value (encryption/maybe-encrypt "false")})
      (migrate!)
      (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-interactive"))))
      (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-static"))))
      (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-sdk")))))))

(deftest ^:mb/old-migrations-test populate-enabled-embedding-settings-encrypted-works
  (testing "With encryption turned on > "
    (mt/with-temp-env-var-value! [MB_ENCRYPTION_SECRET_KEY "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"]
      (testing "Check that embedding settings are nil when enable-embedding is nil"
        (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
          (t2/delete! :setting :key "enable-embedding")
          (migrate!)
          (is (= nil (t2/select-one :setting :key "enable-embedding-interactive")))
          (is (= nil (t2/select-one :setting :key "enable-embedding-static")))
          (is (= nil (t2/select-one :setting :key "enable-embedding-sdk")))))
      (testing "Check that embedding settings are true when enable-embedding is true"
        (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
          (t2/delete! :setting :key "enable-embedding")
          (t2/insert! :setting {:key "enable-embedding" :value (encryption/maybe-encrypt "true")})
          (migrate!)
          (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-interactive"))))
          (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-static"))))
          (is (= "true" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-sdk"))))))
      (testing "Check that embedding settings are false when enable-embedding is false"
        (impl/test-migrations ["v51.2024-09-26T03:01:00" "v51.2024-09-26T03:03:00"] [migrate!]
          (t2/delete! :setting :key "enable-embedding")
          (t2/insert! :setting {:key "enable-embedding" :value (encryption/maybe-encrypt "false")})
          (migrate!)
          (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-interactive"))))
          (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-static"))))
          (is (= "false" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "enable-embedding-sdk")))))))))

(deftest ^:mb/old-migrations-test populate-embedding-origin-settings-works
  (testing "Check that embedding-origins are unset when embedding-app-origin is unset"
    (impl/test-migrations "v51.2024-09-26T03:04:00" [migrate!]
      (t2/delete! :setting :key "embedding-app-origin")
      (migrate!)
      (is (= nil (t2/select-one :setting :key "embedding-app-origins-interactive")))
      (is (= nil (t2/select-one :setting :key "embedding-app-origins-sdk"))))))

(deftest ^:mb/old-migrations-test populate-embedding-origin-settings-works-2
  (testing "Check that embedding-origins settings are propigated when embedding-app-origin is set to some value"
    (impl/test-migrations "v51.2024-09-26T03:04:00" [migrate!]
      (t2/delete! :setting :key "embedding-app-origin")
      (t2/insert! :setting {:key "embedding-app-origin" :value (encryption/maybe-encrypt "1.2.3.4:5555")})
      (is (= "1.2.3.4:5555" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "embedding-app-origin"))))
      (migrate!)
      (is (= "1.2.3.4:5555" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "embedding-app-origins-interactive")))))))

(deftest ^:mb/old-migrations-test populate-embedding-origin-settings-encrypted-works
  (testing "With encryption turned on > "
    (mt/with-temp-env-var-value! [MB_ENCRYPTION_SECRET_KEY "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"]
      (testing "Check that embedding-origins are unset when embedding-app-origin is unset"
        (impl/test-migrations "v51.2024-09-26T03:04:00" [migrate!]
          (t2/delete! :setting :key "embedding-app-origin")
          (migrate!)
          (is (= nil (t2/select-one :setting :key "embedding-app-origins-interactive")))
          (is (= nil (t2/select-one :setting :key "embedding-app-origins-sdk")))))
      (testing "Check that embedding-origins settings are propigated when embedding-app-origin is set to some value"
        (impl/test-migrations "v51.2024-09-26T03:04:00" [migrate!]
          (t2/delete! :setting :key "embedding-app-origin")
          (t2/insert! :setting {:key "embedding-app-origin" :value (encryption/maybe-encrypt "1.2.3.4:5555")})
          (is (= "1.2.3.4:5555" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "embedding-app-origin"))))
          (migrate!)
          (is (= "1.2.3.4:5555" (encryption/maybe-decrypt-accepting-plaintext (t2/select-one-fn :value :setting :key "embedding-app-origins-interactive")))))))))

;;;
;;; 53+ tests should go below this line please <3
;;;

(deftest ^:mb/old-migrations-test migrate-download-results-perms-test
  (testing "Download results are set to no if view-data for a table is blocked"
    (impl/test-migrations "v52.2025-05-28T00:00:01" [migrate!]
      (let [db-id (t2/insert-returning-pk! (t2/table-name :model/Database) {:details   "{}"
                                                                            :engine    "h2"
                                                                            :is_sample false
                                                                            :name      "populate-collection-created-at-test-db"
                                                                            :created_at [:now]
                                                                            :updated_at [:now]})
            table-id-1 (t2/insert-returning-pk! (t2/table-name :model/Table) {:db_id db-id :name "test-table-1" :active true
                                                                              :created_at [:now]
                                                                              :updated_at [:now]})
            table-id-2 (t2/insert-returning-pk! (t2/table-name :model/Table) {:db_id db-id :name "test-table-2" :active true
                                                                              :created_at [:now]
                                                                              :updated_at [:now]})
            pg-id (t2/insert-returning-pk! (t2/table-name :model/PermissionsGroup) {:name "test-group"})]
        (t2/insert! (t2/table-name :model/DataPermissions) [{:group_id pg-id :db_id db-id :table_id table-id-1 :perm_type "perms/view-data" :perm_value "blocked"}
                                                            {:group_id pg-id :db_id db-id :table_id table-id-1 :perm_type "perms/download-results" :perm_value "one-million-rows"}
                                                            {:group_id pg-id :db_id db-id :table_id table-id-2 :perm_type "perms/view-data" :perm_value "unrestricted"}
                                                            {:group_id pg-id :db_id db-id :table_id table-id-2 :perm_type "perms/download-results" :perm_value "one-million-rows"}])
        (migrate!)
        (is (t2/exists? :model/DataPermissions :table_id table-id-1 :perm_value "no"))))))

(deftest ^:mb/old-migrations-test chinese-site-locale-migration-test
  (testing "Site locale is migrated from zh to zh_CN"
    (impl/test-migrations "v54.2025-03-17T18:52:44" [migrate!]
      (t2/delete! (t2/table-name :model/Setting) :key "site-locale")
      (t2/insert! (t2/table-name :model/Setting) {:key "site-locale" :value "zh"})
      (migrate!)
      (is (= "zh_CN" (t2/select-one-fn :value (t2/table-name :model/Setting) :key "site-locale"))))))

(deftest ^:mb/old-migrations-test chinese-user-locale-migration-test
  (testing "Site locale is migrated from zh to zh_CN"
    (impl/test-migrations "v54.2025-03-17T18:52:59" [migrate!]
      (let [user-id (:id (create-raw-user! (mt/random-email)))]
        (t2/update! (t2/table-name :model/User) :id user-id {:locale "zh"})
        (migrate!)
        (is (= "zh_CN" (t2/select-one-fn :locale (t2/table-name :model/User) :id user-id)))))))

(deftest ^:parallel migrate-password-auth-test
  (testing "Migration v58.2025-11-04T23:10:03: Migrate password authentication to auth_identity table"
    (impl/test-migrations ["v58.2025-11-04T23:09:49" "v58.2025-11-12T00:00:11"] [migrate!]
      ;; Insert users with password auth before migration
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "Password"
                                    :last_name     "User"
                                    :email         "password@example.com"
                                    :date_joined   [:now]
                                    :password      "hashed_password"
                                    :password_salt "salt123"}
                                   {:first_name    "NoPassword"
                                    :last_name     "User"
                                    :email         "nopass@example.com"
                                    :date_joined   [:now]
                                    :password      nil
                                    :password_salt nil}]})
      (migrate!)
      ;; Verify password user has auth_identity
      (let [results (mdb/query {:select [:u.first_name :a.provider]
                                :from   [[:core_user :u]]
                                :left-join [[:auth_identity :a] [:= :u.id :a.user_id]]
                                :where  [:in :u.email ["password@example.com" "nopass@example.com"]]
                                :order-by [[:u.id :asc]]})]
        (is (= [{:first_name "Password" :provider "password"}
                {:first_name "NoPassword" :provider nil}]
               results))))))

(deftest ^:parallel migrate-ldap-auth-test-2
  (testing "Migration v58.2025-11-04T23:10:04: Migrate LDAP authentication to auth_identity table"
    (impl/test-migrations ["v58.2025-11-04T23:09:49" "v58.2025-11-12T00:00:12"] [migrate!]
      ;; Insert users with LDAP auth before migration (using sso_source='ldap' from current schema)
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "LDAP"
                                    :last_name     "User"
                                    :email         "ldap@example.com"
                                    :date_joined   [:now]
                                    :sso_source    "ldap"
                                    :login_attributes "{\"dn\":\"cn=user,dc=example,dc=com\"}"}
                                   {:first_name    "NoLDAP"
                                    :last_name     "User"
                                    :email         "noldap@example.com"
                                    :date_joined   [:now]
                                    :sso_source    nil}]})
      (migrate!)
      ;; Verify LDAP user has auth_identity
      (let [results (mdb/query {:select [:u.first_name :a.provider]
                                :from   [[:core_user :u]]
                                :left-join [[:auth_identity :a] [:= :u.id :a.user_id]]
                                :where  [:in :u.email ["ldap@example.com" "noldap@example.com"]]
                                :order-by [[:u.id :asc]]})]
        (is (= [{:first_name "LDAP" :provider "ldap"}
                {:first_name "NoLDAP" :provider nil}]
               results))))))

(deftest ^:parallel migrate-google-sso-auth-test
  (testing "Migration v58.2025-11-04T23:10:05: Migrate Google SSO authentication to auth_identity table"
    (impl/test-migrations ["v58.2025-11-04T23:09:49" "v58.2025-11-12T00:00:13"] [migrate!]
      ;; Insert users with Google SSO before migration
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "Google"
                                    :last_name     "User"
                                    :email         "google@example.com"
                                    :date_joined   [:now]
                                    :sso_source    "google"}
                                   {:first_name    "NoSSO"
                                    :last_name     "User"
                                    :email         "nosso@example.com"
                                    :date_joined   [:now]
                                    :sso_source    nil}]})
      (migrate!)
      ;; Verify Google user has auth_identity
      (let [results (mdb/query {:select [:u.first_name :a.provider]
                                :from   [[:core_user :u]]
                                :left-join [[:auth_identity :a] [:= :u.id :a.user_id]]
                                :where  [:in :u.email ["google@example.com" "nosso@example.com"]]
                                :order-by [[:u.id :asc]]})]
        (is (= [{:first_name "Google" :provider "google"}
                {:first_name "NoSSO" :provider nil}]
               results))))))

(deftest ^:parallel migrate-saml-jwt-auth-test
  (testing "Migration v58.2025-11-04T23:10:06: Migrate SAML and JWT authentication to auth_identity table"
    (impl/test-migrations ["v58.2025-11-04T23:09:49" "v58.2025-11-12T00:00:14"] [migrate!]
      ;; Insert users with SAML and JWT before migration
      (t2/query-one {:insert-into :core_user
                     :values      [{:first_name    "SAML"
                                    :last_name     "User"
                                    :email         "saml@example.com"
                                    :date_joined   [:now]
                                    :sso_source    "saml"}
                                   {:first_name    "JWT"
                                    :last_name     "User"
                                    :email         "jwt@example.com"
                                    :date_joined   [:now]
                                    :sso_source    "jwt"}]})
      (migrate!)
      ;; Verify SAML and JWT users have auth_identity
      (let [results (mdb/query {:select [:u.first_name :a.provider]
                                :from   [[:core_user :u]]
                                :left-join [[:auth_identity :a] [:= :u.id :a.user_id]]
                                :where  [:in :u.email ["saml@example.com" "jwt@example.com"]]
                                :order-by [[:u.id :asc]]})]
        (is (= [{:first_name "SAML" :provider "saml"}
                {:first_name "JWT" :provider "jwt"}]
               results))))))

(deftest ^:parallel dedupe-data-permissions-and-add-unique-constraint-test
  (testing "v58.2026-07-31: duplicate data_permissions rows are deleted (most restrictive value, lowest id survives) and a unique constraint prevents recurrence"
    (impl/test-migrations ["v58.2026-07-31T00:00:00" "v58.2026-07-31T00:00:02"] [migrate!]
      (let [group-id (t2/insert-returning-pk! :permissions_group {:name "Dedupe Test Group"})
            db-id    (t2/insert-returning-pk! :metabase_database {:name       "Dedupe Test DB"
                                                                  :engine     "postgres"
                                                                  :created_at [:now]
                                                                  :updated_at [:now]
                                                                  :details    "{}"})
            table-id (t2/insert-returning-pk! :metabase_table {:active     true
                                                               :db_id      db-id
                                                               :name       "a table"
                                                               :created_at [:now]
                                                               :updated_at [:now]})
            perm!    (fn [m]
                       (t2/insert-returning-pk! :data_permissions
                                                (merge {:group_id group-id :db_id db-id} m)))
            ;; the incident shape: two identical DB-level rows
            vd-keep  (perm! {:perm_type "perms/view-data" :perm_value "unrestricted"})
            _vd-dup  (perm! {:perm_type "perms/view-data" :perm_value "unrestricted"})
            ;; differing values: the more restrictive row must survive even with a higher id
            _cq-perm (perm! {:perm_type "perms/create-queries" :perm_value "query-builder-and-native"})
            cq-keep  (perm! {:perm_type "perms/create-queries" :perm_value "no"})
            ;; table-level duplicates dedupe too
            _dl-perm (perm! {:perm_type   "perms/download-results"
                             :perm_value  "one-million-rows"
                             :table_id    table-id
                             :schema_name "public"})
            dl-keep  (perm! {:perm_type   "perms/download-results"
                             :perm_value  "ten-thousand-rows"
                             :table_id    table-id
                             :schema_name "public"})
            ;; not a duplicate: same perm-type on a different scope must be untouched
            md-keep  (perm! {:perm_type "perms/manage-database" :perm_value "no"})]
        (migrate!)
        (testing "exact duplicates: the lowest id survives"
          (is (= [vd-keep]
                 (map :id (t2/select :data_permissions :db_id db-id :perm_type "perms/view-data")))))
        (testing "differing values: the most restrictive survives regardless of id order"
          (is (= [cq-keep]
                 (map :id (t2/select :data_permissions :db_id db-id :perm_type "perms/create-queries")))))
        (testing "table-level duplicates dedupe by the same rule"
          (is (= [dl-keep]
                 (map :id (t2/select :data_permissions :db_id db-id :perm_type "perms/download-results")))))
        (testing "non-duplicate rows are untouched"
          (is (some? (t2/select-one :data_permissions :id md-keep))))
        (testing "the generated column coalesces NULL table_id to -1"
          (is (= -1 (t2/select-one-fn :unique_perms_helper :data_permissions :id vd-keep)))
          (is (= table-id (t2/select-one-fn :unique_perms_helper :data_permissions :id dl-keep))))
        (testing "the unique constraint rejects a new DB-level duplicate"
          (is (thrown? Exception
                       (perm! {:perm_type "perms/view-data" :perm_value "blocked"}))))))))

(deftest delete-plaintext-encryption-check-marker-test
  (testing "v58.2026-09-03T00:00:03: the plaintext \"unencrypted\" encryption-check marker is deleted"
    (impl/test-migrations "v58.2026-09-03T00:00:03" [migrate!]
      (t2/query {:delete-from :setting :where [:= :key "encryption-check"]})
      (t2/query {:insert-into :setting :values [{:key "encryption-check" :value "unencrypted"}]})
      (migrate!)
      (is (nil? (t2/select-one :setting :key "encryption-check")))))
  (testing "an encrypted sentinel is left alone"
    (encryption-test/with-secret-key "encryption-check-marker-key-1234"
      (impl/test-migrations "v58.2026-09-03T00:00:03" [migrate!]
        (let [sentinel (encryption/encrypt (str (random-uuid)))]
          (t2/query {:delete-from :setting :where [:= :key "encryption-check"]})
          (t2/query {:insert-into :setting :values [{:key "encryption-check" :value sentinel}]})
          (migrate!)
          (is (= sentinel (t2/select-one-fn :value :setting :key "encryption-check"))))))))

(deftest ^:parallel collapse-blocked-view-data-permissions-test
  (testing "table-level view-data rows that are all blocked, or repeat their db-level row, collapse into it"
    (impl/test-migrations ["v58.2026-11-12T00:00:00"] [migrate!]
      (let [group-id          (t2/insert-returning-pk! :permissions_group {:name      "collapse-test-group"
                                                                           :entity_id (u/generate-nano-id)})
            db!               (fn [db-name]
                                (t2/insert-returning-pk! :metabase_database
                                                         {:details    "{}"
                                                          :created_at [:now]
                                                          :updated_at [:now]
                                                          :engine     "h2"
                                                          :is_sample  false
                                                          :name       db-name}))
            table!            (fn [db-id active?]
                                (t2/insert-returning-pk! :metabase_table
                                                         {:db_id      db-id
                                                          :name       (mt/random-name)
                                                          :schema     "PUBLIC"
                                                          :created_at [:now]
                                                          :updated_at [:now]
                                                          :active     active?}))
            perm!             (fn [db-id table-id perm-type perm-value]
                                (t2/insert! :data_permissions
                                            {:group_id    group-id
                                             :db_id       db-id
                                             :table_id    table-id
                                             :schema_name (when table-id "PUBLIC")
                                             :perm_type   perm-type
                                             :perm_value  perm-value}))
            rows              (fn [db-id perm-type]
                                (t2/select-fn-set (juxt :table_id :perm_value) :data_permissions
                                                  :group_id group-id :db_id db-id :perm_type perm-type))
            blocked-db        (db! "collapse-blocked")
            blocked-a         (table! blocked-db true)
            blocked-b         (table! blocked-db true)
            blocked-inactive  (table! blocked-db false)
            partial-db        (db! "collapse-partial")
            partial-a         (table! partial-db true)
            _                 (table! partial-db true)
            mixed-db          (db! "collapse-mixed")
            mixed-a           (table! mixed-db true)
            mixed-b           (table! mixed-db true)
            unrestricted-db   (db! "collapse-unrestricted")
            unrestricted-a    (table! unrestricted-db true)
            other-type-db     (db! "collapse-other-type")
            other-type-a      (table! other-type-db true)
            inactive-db       (db! "collapse-inactive-differs")
            inactive-a        (table! inactive-db true)
            inactive-inactive (table! inactive-db false)
            duplicate-db      (db! "collapse-duplicate")
            duplicate-a       (table! duplicate-db true)
            duplicate-b       (table! duplicate-db true)]
        (perm! blocked-db blocked-a "perms/view-data" "blocked")
        (perm! blocked-db blocked-b "perms/view-data" "blocked")
        (perm! blocked-db blocked-inactive "perms/view-data" "blocked")
        (perm! blocked-db blocked-a "perms/create-queries" "no")
        (perm! partial-db partial-a "perms/view-data" "blocked")
        (perm! mixed-db mixed-a "perms/view-data" "blocked")
        (perm! mixed-db mixed-b "perms/view-data" "unrestricted")
        (perm! unrestricted-db unrestricted-a "perms/view-data" "unrestricted")
        (perm! other-type-db other-type-a "perms/create-queries" "no")
        (perm! inactive-db inactive-a "perms/view-data" "blocked")
        (perm! inactive-db inactive-inactive "perms/view-data" "unrestricted")
        (perm! duplicate-db nil "perms/view-data" "unrestricted")
        (perm! duplicate-db duplicate-a "perms/view-data" "unrestricted")
        (perm! duplicate-db duplicate-b "perms/view-data" "blocked")
        (migrate!)
        (testing "blocked rows covering every active table become one db-level row"
          (is (= #{[nil "blocked"]} (rows blocked-db "perms/view-data"))))
        (testing "other permission types of collapsed database are kept"
          (is (= #{[blocked-a "no"]} (rows blocked-db "perms/create-queries"))))
        (testing "partial coverage is kept"
          (is (= #{[partial-a "blocked"]} (rows partial-db "perms/view-data"))))
        (testing "mixed values are kept"
          (is (= #{[mixed-a "blocked"] [mixed-b "unrestricted"]} (rows mixed-db "perms/view-data"))))
        (testing "unrestricted rows are kept"
          (is (= #{[unrestricted-a "unrestricted"]} (rows unrestricted-db "perms/view-data"))))
        (testing "rows of other permission types are kept"
          (is (= #{[other-type-a "no"]} (rows other-type-db "perms/create-queries"))))
        (testing "differing value on inactive table prevents collapse"
          (is (= #{[inactive-a "blocked"] [inactive-inactive "unrestricted"]} (rows inactive-db "perms/view-data"))))
        (testing "only table rows equal to existing db-level row are deleted"
          (is (= #{[nil "unrestricted"] [duplicate-b "blocked"]} (rows duplicate-db "perms/view-data"))))))))

(deftest ^:parallel retire-confirmed-at-v59-ids-test
  (testing "v59.2026-07-10T22:29:18 deletes the changelog rows of the confirmed_at changesets that moved to v63 ids"
    (impl/test-migrations "v59.2026-07-10T22:29:18" [migrate!]
      (let [clog       (keyword (liquibase/changelog-table-name (mdb/data-source)))
            last-order (:orderexecuted (t2/select-one clog {:order-by [[:orderexecuted :desc]]}))
            v59-ids    ["v59.2026-07-10T22:29:16" "v59.2026-07-10T22:29:17"]]
        (t2/insert! clog (map-indexed (fn [i id]
                                        {:id            id
                                         :author        "escherize"
                                         :filename      "migrations/059_update_migrations.yaml"
                                         :dateexecuted  [:now]
                                         :orderexecuted (+ last-order i 1)
                                         :exectype      "EXECUTED"})
                                      v59-ids))
        (migrate!)
        (is (empty? (t2/select clog :id [:in v59-ids])))))))

(deftest ^:parallel workspace-input-normalization-migration-test
  (testing "Migrations v60.2026-02-09T12:00:00 through v60.2026-02-09T12:00:14:
            Drop/recreate workspace_input with normalized schema and create workspace_input_transform"
    (impl/test-migrations ["v60.2026-02-09T12:00:00" "v60.2026-02-09T12:00:14"] [migrate!]
      ;; Create workspace
      (let [ws-id (first (t2/insert-returning-pks! :workspace
                                                   {:name           "Test Workspace"
                                                    :creator_id     1
                                                    :api_key_id     1
                                                    :execution_user 1
                                                    :database_id    1
                                                    :db_status      "ready"
                                                    :base_status    "active"
                                                    :graph_version  1
                                                    :created_at     [:now]
                                                    :updated_at     [:now]}))]
        ;; Insert workspace_input rows with OLD schema (includes ref_id and transform_version).
        (t2/insert-returning-pks! :workspace_input
                                  {:workspace_id      ws-id
                                   :db_id             1
                                   :schema            "public"
                                   :table             "orders"
                                   :ref_id            (str (random-uuid))
                                   :access_granted    true
                                   :transform_version 1
                                   :created_at        [:now]
                                   :updated_at        [:now]})
        (migrate!)
        ;; 1. Old workspace_input data is dropped (table recreated with new schema)
        (testing "workspace_input table is empty after drop/recreate"
          (is (= 0 (count (mdb/query {:select [:id] :from [:workspace_input]})))))
        ;; 2. ref_id and transform_version columns no longer exist
        (testing "ref_id column removed"
          (is (thrown? Exception
                       (mdb/query {:select [:ref_id] :from [:workspace_input] :limit 1}))))
        (testing "transform_version column removed"
          (is (thrown? Exception
                       (mdb/query {:select [:transform_version] :from [:workspace_input] :limit 1}))))
        ;; 3. workspace_input_transform table exists
        (testing "workspace_input_transform table created"
          (is (= 0 (count (mdb/query {:select [:id] :from [:workspace_input_transform]})))))
        ;; 4. New unique constraint on (workspace_id, db_id, schema, table)
        (testing "can insert into new schema"
          (t2/insert-returning-pks! :workspace_input
                                    {:workspace_id   ws-id
                                     :db_id          1
                                     :schema         "public"
                                     :table          "orders"
                                     :access_granted false
                                     :created_at     [:now]
                                     :updated_at     [:now]}))
        (testing "unique constraint prevents duplicate table entries"
          (is (thrown? Exception
                       (t2/insert-returning-pks! :workspace_input
                                                 {:workspace_id   ws-id
                                                  :db_id          1
                                                  :schema         "public"
                                                  :table          "orders"
                                                  :access_granted false
                                                  :created_at     [:now]
                                                  :updated_at     [:now]}))))))))

(deftest ^:parallel dependency-status-segment-handles-missing-column-migration-test
  (testing "The whole 20260402_dependency_status changeset run survives a missing
            segment.dependency_analysis_version column (issue #74443). Every changeset that
            touches the column — the INSERT (T00:00:09) and the DROP COLUMN (T00:00:23) —
            must MARK_RAN rather than fail."
    (impl/test-migrations ["v60.2026-04-02T00:00:09" "v60.2026-04-02T00:00:24"] [migrate!]
      ;; Simulate an instance whose segment table never got dependency_analysis_version.
      (t2/query "ALTER TABLE segment DROP COLUMN dependency_analysis_version")
      ;; Must not throw: the migration run completes despite the missing column.
      (migrate!)
      (doseq [id ["v60.2026-04-02T00:00:09"   ; INSERT … SELECT FROM segment
                  "v60.2026-04-02T00:00:23"]] ; ALTER TABLE segment DROP COLUMN
        (testing (str id " is recorded as MARK_RAN")
          (is (= "MARK_RAN"
                 (:exectype (liquibase/changelog-by-id
                             (mdb.connection/current-application-db)
                             id)))))))))

;;;
;;; 62 tests
;;;

(defn- insert-legacy-library-collection!
  [attrs]
  (t2/insert-returning-pk!
   :collection
   (merge {:name             (mt/random-name)
           :slug             (mt/random-name)
           :location         "/"
           :entity_id        (mt/random-name)
           :archived         false
           :is_sample        false
           :is_remote_synced false
           :created_at       [:now]}
          attrs)))

(defn- collection-entity-id
  [collection-id]
  (str/trim (t2/select-one-fn :entity_id :collection :id collection-id)))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-test
  (testing "v62.2026-05-13T12:00:00 through v62.2026-05-13T12:00:02-updated-2: backfill canonical Library root entity IDs"
    (impl/test-migrations ["v62.2026-05-13T12:00:00" "v62.2026-05-13T12:00:02-updated-2"] [migrate!]
      (let [library-id (insert-legacy-library-collection! {:name      "Library"
                                                           :slug      "library"
                                                           :type      "library"
                                                           :entity_id "legacy-library-root"})
            data-id    (insert-legacy-library-collection! {:name      "Data"
                                                           :slug      "data"
                                                           :type      "library-data"
                                                           :location  (str "/" library-id "/")
                                                           :entity_id "legacy-library-data"})
            metrics-id (insert-legacy-library-collection! {:name      "Metrics"
                                                           :slug      "metrics"
                                                           :type      "library-metrics"
                                                           :location  (str "/" library-id "/")
                                                           :entity_id "legacy-library-metric"})]
        (migrate!)
        (is (= "librarylibrarylibrary"
               (collection-entity-id library-id)))
        (is (= "librarylibrarydatadat"
               (collection-entity-id data-id)))
        (is (= "librarylibrarymetrics"
               (collection-entity-id metrics-id)))))))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-mysql-utf8mb3-test
  (testing "Library root entity ID backfill handles utf8mb3 MySQL app DB sessions (#76510)"
    (mt/test-driver :mysql
      (impl/with-temp-empty-app-db [conn :mysql]
        (impl/run-migrations-in-range! conn
                                       [(str "v" "00.00-000") "v62.2026-05-13T12:00:00"]
                                       {:inclusive-end? false})
        (jdbc/execute! {:connection conn}
                       "ALTER TABLE collection CONVERT TO CHARACTER SET utf8 COLLATE utf8_general_ci")
        (let [library-id (insert-legacy-library-collection! {:name      "Library"
                                                             :slug      "library"
                                                             :type      "library"
                                                             :entity_id "legacy-library-root"})
              data-id    (insert-legacy-library-collection! {:name      "Data"
                                                             :slug      "data"
                                                             :type      "library-data"
                                                             :location  (str "/" library-id "/")
                                                             :entity_id "legacy-library-data"})
              metrics-id (insert-legacy-library-collection! {:name      "Metrics"
                                                             :slug      "metrics"
                                                             :type      "library-metrics"
                                                             :location  (str "/" library-id "/")
                                                             :entity_id "legacy-library-metric"})]
          (jdbc/execute! {:connection conn} "SET NAMES utf8 COLLATE utf8_general_ci")
          (impl/run-migrations-in-range! conn
                                         ["v62.2026-05-13T12:00:00" "v62.2026-05-13T12:00:02-updated-2"])
          (is (= "librarylibrarylibrary"
                 (collection-entity-id library-id)))
          (is (= "librarylibrarydatadat"
                 (collection-entity-id data-id)))
          (is (= "librarylibrarymetrics"
                 (collection-entity-id metrics-id))))))))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-test-2
  (testing "ambiguous Library Data direct children are not modified"
    (impl/test-migrations ["v62.2026-05-13T12:00:00" "v62.2026-05-13T12:00:02-updated-2"] [migrate!]
      (let [library-id        (insert-legacy-library-collection! {:name      "Library"
                                                                  :slug      "library"
                                                                  :type      "library"
                                                                  :entity_id "legacy-library-root"})
            data-id           (insert-legacy-library-collection! {:name      "Data"
                                                                  :slug      "data"
                                                                  :type      "library-data"
                                                                  :location  (str "/" library-id "/")
                                                                  :entity_id "legacy-library-data"})
            duplicate-data-id (insert-legacy-library-collection! {:name      "Other Data"
                                                                  :slug      "other-data"
                                                                  :type      "library-data"
                                                                  :location  (str "/" library-id "/")
                                                                  :entity_id "legacy-other-data"})
            metrics-id        (insert-legacy-library-collection! {:name      "Metrics"
                                                                  :slug      "metrics"
                                                                  :type      "library-metrics"
                                                                  :location  (str "/" library-id "/")
                                                                  :entity_id "legacy-library-metric"})]
        (migrate!)
        (is (= "librarylibrarylibrary"
               (collection-entity-id library-id)))
        (is (= "legacy-library-data"
               (collection-entity-id data-id)))
        (is (= "legacy-other-data"
               (collection-entity-id duplicate-data-id)))
        (is (= "librarylibrarymetrics"
               (collection-entity-id metrics-id)))))))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-test-3
  (testing "Library Data collections outside Library root do not count as ambiguous"
    (impl/test-migrations ["v62.2026-05-13T12:00:00" "v62.2026-05-13T12:00:02-updated-2"] [migrate!]
      (let [library-id      (insert-legacy-library-collection! {:name      "Library"
                                                                :slug      "library"
                                                                :type      "library"
                                                                :entity_id "legacy-library-root"})
            other-parent-id (insert-legacy-library-collection! {:name      "Other parent"
                                                                :slug      "other-parent"
                                                                :entity_id "legacy-other-parent"})
            data-id         (insert-legacy-library-collection! {:name      "Data"
                                                                :slug      "data"
                                                                :type      "library-data"
                                                                :location  (str "/" library-id "/")
                                                                :entity_id "legacy-library-data"})
            orphan-data-id  (insert-legacy-library-collection! {:name      "Orphan Data"
                                                                :slug      "orphan-data"
                                                                :type      "library-data"
                                                                :location  (str "/" other-parent-id "/")
                                                                :entity_id "legacy-orphan-data"})]
        (migrate!)
        (is (= "librarylibrarylibrary"
               (collection-entity-id library-id)))
        (is (= "librarylibrarydatadat"
               (collection-entity-id data-id)))
        (is (= "legacy-orphan-data"
               (collection-entity-id orphan-data-id)))))))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-test-4
  (testing "pre-existing canonical Library rows with missing types prevent entity_id collisions"
    (impl/test-migrations ["v62.2026-05-13T11:59:58" "v62.2026-05-13T12:00:02-updated-2"] [migrate!]
      (let [canonical-library-id (insert-legacy-library-collection! {:name      "Pre-existing canonical Library"
                                                                     :slug      "canonical-library"
                                                                     :type      nil
                                                                     :entity_id "librarylibrarylibrary"})
            legacy-library-id    (insert-legacy-library-collection! {:name      "Legacy Library"
                                                                     :slug      "legacy-library"
                                                                     :type      "library"
                                                                     :entity_id "legacy-library-root"})
            canonical-data-id    (insert-legacy-library-collection! {:name      "Pre-existing canonical Data"
                                                                     :slug      "canonical-data"
                                                                     :type      nil
                                                                     :location  (str "/" canonical-library-id "/")
                                                                     :entity_id "librarylibrarydatadat"})
            legacy-data-id       (insert-legacy-library-collection! {:name      "Legacy Data"
                                                                     :slug      "legacy-data"
                                                                     :type      "library-data"
                                                                     :location  (str "/" canonical-library-id "/")
                                                                     :entity_id "legacy-library-data"})
            canonical-metrics-id (insert-legacy-library-collection! {:name      "Pre-existing canonical Metrics"
                                                                     :slug      "canonical-metrics"
                                                                     :type      nil
                                                                     :location  (str "/" canonical-library-id "/")
                                                                     :entity_id "librarylibrarymetrics"})
            legacy-metrics-id    (insert-legacy-library-collection! {:name      "Legacy Metrics"
                                                                     :slug      "legacy-metrics"
                                                                     :type      "library-metrics"
                                                                     :location  (str "/" canonical-library-id "/")
                                                                     :entity_id "legacy-library-metric"})]
        (migrate!)
        (is (= "library"
               (t2/select-one-fn :type :collection :id canonical-library-id)))
        (is (nil? (t2/select-one-fn :type :collection :id legacy-library-id)))
        (is (= "library-data"
               (t2/select-one-fn :type :collection :id canonical-data-id)))
        (is (= "library-metrics"
               (t2/select-one-fn :type :collection :id canonical-metrics-id)))
        (is (= "librarylibrarylibrary"
               (collection-entity-id canonical-library-id)))
        (is (= "legacy-library-root"
               (collection-entity-id legacy-library-id)))
        (is (= "librarylibrarydatadat"
               (collection-entity-id canonical-data-id)))
        (is (= "legacy-library-data"
               (collection-entity-id legacy-data-id)))
        (is (= "librarylibrarymetrics"
               (collection-entity-id canonical-metrics-id)))
        (is (= "legacy-library-metric"
               (collection-entity-id legacy-metrics-id)))))))

(deftest ^:parallel backfill-legacy-library-root-collection-entity-ids-test-5
  (testing "legacy Library root is backfilled when the canonical entity_id does not already exist"
    (impl/test-migrations ["v62.2026-05-13T11:59:58" "v62.2026-05-13T12:00:00"] [migrate!]
      (let [library-id (insert-legacy-library-collection! {:name      "Library"
                                                           :slug      "library"
                                                           :type      "library"
                                                           :entity_id "legacy-library-root"})]
        (migrate!)
        (is (= "library"
               (t2/select-one-fn :type :collection :id library-id)))
        (is (= "librarylibrarylibrary"
               (collection-entity-id library-id)))))))

(deftest ^:parallel heal-effective-type-drift-without-coercion-test
  (testing "GHY-3388: heal metabase_field rows where coercion_strategy is NULL and effective_type
           drifted away from base_type. The migration must repair such rows in both metabase_field
           and metabase_field_user_settings, leaving legitimate states (real coercion, already
           consistent, null effective_type, inactive rows) alone."
    (impl/test-migrations ["v62.ghy3388-field-heal" "v62.ghy3388-user-settings-heal"] [migrate!]
      (let [db-id    (first (t2/insert-returning-pks!
                             (t2/table-name :model/Database)
                             {:name       "test-db"
                              :engine     "h2"
                              :details    "{}"
                              :created_at [:now]
                              :updated_at [:now]}))
            table-id (first (t2/insert-returning-pks!
                             (t2/table-name :model/Table)
                             {:name        "test_table"
                              :db_id       db-id
                              :active      true
                              :created_at  [:now]
                              :updated_at  [:now]}))
            insert-field! (fn [m]
                            (first (t2/insert-returning-pks!
                                    (t2/table-name :model/Field)
                                    (merge {:table_id          table-id
                                            :name              "f"
                                            :display_name      "f"
                                            :position          0
                                            :database_position 0
                                            :active            true
                                            :preview_display   true
                                            :database_type     "x"
                                            :created_at        [:now]
                                            :updated_at        [:now]}
                                           m))))
            broken-id           (insert-field! {:name              "broken"
                                                :base_type         "type/Number"
                                                :effective_type    "type/Text"
                                                :coercion_strategy nil})
            already-ok-id       (insert-field! {:name              "already_ok"
                                                :base_type         "type/Number"
                                                :effective_type    "type/Number"
                                                :coercion_strategy nil})
            with-coercion-id    (insert-field! {:name              "with_coercion"
                                                :base_type         "type/Text"
                                                :effective_type    "type/Number"
                                                :coercion_strategy "Coercion/String->Number"})
            null-effective-id   (insert-field! {:name              "null_effective"
                                                :base_type         "type/Number"
                                                :effective_type    nil
                                                :coercion_strategy nil})
            inactive-broken-id  (insert-field! {:name              "inactive_broken"
                                                :base_type         "type/Number"
                                                :effective_type    "type/Text"
                                                :coercion_strategy nil
                                                :active            false})]
        ;; mirror the broken row in metabase_field_user_settings
        (t2/insert! :metabase_field_user_settings
                    {:field_id          broken-id
                     :effective_type    "type/Text"
                     :coercion_strategy nil
                     :created_at        [:now]
                     :updated_at        [:now]})
        (t2/insert! :metabase_field_user_settings
                    {:field_id          with-coercion-id
                     :effective_type    "type/Number"
                     :coercion_strategy "Coercion/String->Number"
                     :created_at        [:now]
                     :updated_at        [:now]})
        (migrate!)
        (testing "broken active row is healed"
          (is (= "type/Number"
                 (t2/select-one-fn :effective_type (t2/table-name :model/Field) :id broken-id))))
        (testing "row that was already consistent is untouched"
          (is (= "type/Number"
                 (t2/select-one-fn :effective_type (t2/table-name :model/Field) :id already-ok-id))))
        (testing "row with a real coercion is untouched"
          (is (= "type/Number"
                 (t2/select-one-fn :effective_type (t2/table-name :model/Field) :id with-coercion-id)))
          (is (= "Coercion/String->Number"
                 (t2/select-one-fn :coercion_strategy (t2/table-name :model/Field) :id with-coercion-id))))
        (testing "row with NULL effective_type is left alone (separate concern, GHY-3367 territory)"
          (is (nil? (t2/select-one-fn :effective_type (t2/table-name :model/Field) :id null-effective-id))))
        (testing "inactive rows are skipped (avoid resurrecting dead state)"
          (is (= "type/Text"
                 (t2/select-one-fn :effective_type (t2/table-name :model/Field) :id inactive-broken-id))))
        (testing "user-settings overlay is healed in lockstep"
          (is (= "type/Number"
                 (t2/select-one-fn :effective_type :metabase_field_user_settings :field_id broken-id))))
        (testing "user-settings with a real coercion is untouched"
          (is (= "type/Number"
                 (t2/select-one-fn :effective_type :metabase_field_user_settings :field_id with-coercion-id))))))))

(deftest ^:parallel task-run-notification-id-backfill-test
  ;; Backfill is Postgres/MySQL only: H2 has no JSON-path extraction functions and isn't a production
  ;; app-db anyway. Skip the whole test there.
  (when (#{:postgres :mysql} (mdb/db-type))
    (testing "v62 backfills task_run.notification_id from the notification-send task_history child"
      (impl/test-migrations ["v62.2026-06-06T00:00:00"] [migrate!]
        (let [recent    (t/offset-date-time)
              old       (t/minus (t/offset-date-time) (t/days 100))
              new-run!  (fn [started run-type status]
                          (t2/insert-returning-pk! :task_run {:run_type    run-type
                                                              :entity_type "card"
                                                              :entity_id   1
                                                              :status      status
                                                              :started_at  started}))
              new-th!   (fn [run-id task status details]
                          ;; insert via table name (not the model) so task_details is stored as the raw
                          ;; JSON string the backfill reads, without the model's :json transform.
                          (t2/insert! :task_history {:task         task
                                                     :status       status
                                                     :started_at   recent
                                                     :run_id       run-id
                                                     :task_details details}))
              ;; the three task_history shapes a real notification-send produces, plus the edge cases
              success   (new-run! recent "alert"        "success")   ; normal: succeeded, notification_id top-level
              failed    (new-run! recent "alert"        "failed")    ; failed: with-task-history nests under original-info
              abandoned (new-run! recent "alert"        "abandoned") ; abandoned: died before writing any task_history
              too-old   (new-run! old    "alert"        "success")   ; outside the 90-day window
              chan-only (new-run! recent "alert"        "success")   ; only a channel-send child, no notification-send
              subscript (new-run! recent "subscription" "success")   ; dashboard subscription, also attributed
              jnull     (new-run! recent "alert"        "success")   ; JSON-null id top-level (GDGT-2680)
              jnull-orig (new-run! recent "alert"       "failed")    ; JSON-null id under original-info (GDGT-2680)
              no-id     (new-run! recent "alert"        "success")   ; no notification_id key at all
              no-id-orig (new-run! recent "alert"       "failed")    ; original-info present but no notification_id key
              invalid   (new-run! recent "alert"        "success")   ; non-JSON task_details — MySQL only (GDGT-2680)
              other     (new-run! recent "sync"         "success")]  ; neither alert nor subscription
          (new-th! success    "notification-send" "success" "{\"notification_id\":101}")
          (new-th! failed     "notification-send" "failed"  "{\"status\":\"failed\",\"message\":\"boom\",\"original-info\":{\"notification_id\":102}}")
          ;; `abandoned` intentionally has NO task_history (the run was killed before writing one)
          (new-th! too-old    "notification-send" "success" "{\"notification_id\":104}")
          (new-th! chan-only  "channel-send"      "success" "{\"notification_id\":105,\"channel_type\":\"channel/email\"}")
          (new-th! subscript  "notification-send" "success" "{\"notification_id\":107}")
          ;; a JSON-null value (not an absent key) made MySQL strict mode reject CAST('null' AS UNSIGNED)
          (new-th! jnull      "notification-send" "success" "{\"notification_id\":null}")
          (new-th! jnull-orig "notification-send" "failed"  "{\"status\":\"failed\",\"original-info\":{\"notification_id\":null}}")
          ;; valid JSON, but the notification_id key is simply absent (top-level, and inside original-info)
          (new-th! no-id      "notification-send" "success" "{\"status\":\"skipped\"}")
          (new-th! no-id-orig "notification-send" "failed"  "{\"status\":\"failed\",\"original-info\":{\"status\":\"started\"}}")
          (new-th! other      "notification-send" "success" "{\"notification_id\":106}")
          ;; MySQL-only: invalid JSON is skipped by the JSON_VALID guard. Postgres' ::jsonb cast has no
          ;; such guard and would throw on a non-JSON row, so this case can't run there.
          (when (= :mysql (mdb/db-type))
            (new-th! invalid "notification-send" "success" "not-json"))
          (migrate!)
          (let [nid #(t2/select-one-fn :notification_id :task_run :id %)]
            (testing "attributed from a notification-send child in the window"
              (testing "normal successful send, top-level notification_id"
                (is (= 101 (nid success))))
              (testing "failed send, notification_id nested under original-info"
                (is (= 102 (nid failed))))
              (testing "subscription run is attributed too"
                (is (= 107 (nid subscript)))))
            (testing "not attributed"
              (testing "abandoned run with no task_history stays null"
                (is (nil? (nid abandoned))))
              (testing "run older than the 90-day window"
                (is (nil? (nid too-old))))
              (testing "channel-send-only run (no notification-send)"
                (is (nil? (nid chan-only))))
              (testing "neither alert nor subscription"
                (is (nil? (nid other))))
              (testing "JSON-null notification_id stays null instead of crashing the migration (GDGT-2680)"
                (is (nil? (nid jnull)))
                (is (nil? (nid jnull-orig))))
              (testing "task_details with no notification_id key stays null"
                (is (nil? (nid no-id)))
                (is (nil? (nid no-id-orig))))
              (when (= :mysql (mdb/db-type))
                (testing "invalid JSON task_details is skipped by JSON_VALID, run stays null (GDGT-2680)"
                  (is (nil? (nid invalid))))))))))))

(deftest ^:parallel delete-destination-db-permissions-test
  (testing "v63.destperm-cleanup: data_permissions rows for destination dbs (router_database_id set) are deleted; rows for normal dbs remain"
    (impl/test-migrations ["v63.destperm-cleanup" "v63.destperm-cleanup"] [migrate!]
      (let [new-db!      (fn [name & {:as extra}]
                           (t2/insert-returning-pk! :metabase_database
                                                    (merge {:name       name
                                                            :engine     "postgres"
                                                            :created_at [:now]
                                                            :updated_at [:now]
                                                            :details    "{}"}
                                                           extra)))
            group-id     (t2/insert-returning-pk! :permissions_group {:name "Destperm Test Group"})
            router-id    (new-db! "Router DB")
            dest-id      (new-db! "Destination DB" :router_database_id router-id)
            normal-id    (new-db! "Normal DB")
            new-perm!    (fn [db-id]
                           (t2/insert-returning-pk! :data_permissions
                                                    {:group_id   group-id
                                                     :perm_type  "perms/view-data"
                                                     :db_id      db-id
                                                     :perm_value "unrestricted"}))
            dest-perm    (new-perm! dest-id)
            normal-perm  (new-perm! normal-id)]
        (testing "seeded rows exist before the migration"
          (is (some? (t2/select-one-fn :id :data_permissions :id dest-perm)))
          (is (some? (t2/select-one-fn :id :data_permissions :id normal-perm))))
        (migrate!)
        (testing "destination db permissions are deleted"
          (is (nil? (t2/select-one-fn :id :data_permissions :id dest-perm)))
          (is (zero? (t2/count :data_permissions :db_id dest-id))))
        (testing "normal db permissions are untouched"
          (is (some? (t2/select-one-fn :id :data_permissions :id normal-perm)))
          (is (= 1 (t2/count :data_permissions :db_id normal-id))))))))

(deftest auth-identity-confirmed-at-retires-misnumbered-v59-ids-test
  (testing "v63.2026-07-10 confirmed_at changesets adopt a database that ran them under their old v59 ids, and roll back"
    (impl/test-migrations ["v63.2026-07-10T22:29:15" "v63.2026-07-10T22:29:17"] [migrate!]
      (let [clog       (keyword (liquibase/changelog-table-name (mdb/data-source)))
            last-order (:orderexecuted (t2/select-one clog {:order-by [[:orderexecuted :desc]]}))
            v59-ids    ["v59.2026-07-10T22:29:16" "v59.2026-07-10T22:29:17"]
            column?    #(seq (t2/query {:select [:column_name] :from [:information_schema.columns] :where (cond-> [:and [:= [:lower :table_name] "auth_identity"] [:= [:lower :column_name] "confirmed_at"]] (= :mysql (mdb/db-type)) (conj [:= :table_schema [:database]]) (= :postgres (mdb/db-type)) (conj [:= :table_schema [:current_schema]]))}))]
        ;; simulate an instance upgraded by the code that shipped these changesets under v59 ids
        (t2/query ["ALTER TABLE auth_identity ADD COLUMN confirmed_at TIMESTAMP NULL"])
        (t2/insert! clog (map-indexed (fn [i id]
                                        {:id            id
                                         :author        "escherize"
                                         :filename      "migrations/059_update_migrations.yaml"
                                         :dateexecuted  [:now]
                                         :orderexecuted (+ last-order i 1)
                                         :exectype      "EXECUTED"})
                                      v59-ids))
        (.resetAll ^ChangeLogHistoryServiceFactory (.getSingleton (Scope/getCurrentScope) ChangeLogHistoryServiceFactory))
        (migrate!)
        (testing "the stale v59 rows are gone and the existing column is adopted"
          (is (empty? (t2/select clog :id [:in v59-ids])))
          (is (= "MARK_RAN" (t2/select-one-fn :exectype clog :id "v63.2026-07-10T22:29:16")))
          (is (column?)))
        (testing "rolling back to 62 drops the column"
          (migrate! :down 62)
          (is (not (column?))))))))

(deftest ^:parallel resolve-pending-custom-viz-plugins-test
  (testing "v63.m2tnuz, v63.18voz9: custom_viz_plugin rows left in 'pending' by older serialization imports are resolved"
    (impl/test-migrations ["v63.m2tnuz" "v63.18voz9"] [migrate!]
      (let [new-plugin! (fn [identifier status & {:as extra}]
                          (t2/insert-returning-pk! :custom_viz_plugin (merge {:identifier   identifier
                                                                              :display_name identifier
                                                                              :status       status
                                                                              :created_at   [:now]
                                                                              :updated_at   [:now]}
                                                                             extra)))
            bundle      (.getBytes "pretend tgz bytes" "UTF-8")
            pending-id  (new-plugin! "pending-viz" "pending" :bundle bundle :bundle_hash "abc")
            dev-id      (new-plugin! "pending-dev-viz" "pending")
            active-id   (new-plugin! "active-viz" "active" :bundle bundle :bundle_hash "abc")
            error-id    (new-plugin! "error-viz" "error" :error_message "stale")]
        (migrate!)
        (testing "a pending row with a bundle becomes active"
          (is (=? {:status "active" :error_message nil}
                  (t2/select-one [:custom_viz_plugin :status :error_message] :id pending-id))))
        (testing "a pending row without a bundle (dev-only plugin) becomes an error"
          (is (=? {:status "error" :error_message "Bundle is empty"}
                  (t2/select-one [:custom_viz_plugin :status :error_message] :id dev-id))))
        (testing "already resolved rows are untouched"
          (is (=? {:status "active" :error_message nil}
                  (t2/select-one [:custom_viz_plugin :status :error_message] :id active-id)))
          (is (=? {:status "error" :error_message "stale"}
                  (t2/select-one [:custom_viz_plugin :status :error_message] :id error-id))))))))

(deftest ^:parallel move-metabot-conversation-state-to-messages-test
  (testing "v64.2026-07-06: the legacy conversation state blob moves to the earliest live assistant message, then the column drops"
    (impl/test-migrations ["v64.2026-07-06T00:00:01" "v64.2026-07-06T00:00:02"] [migrate!]
      (let [user-id      (t2/insert-returning-pk! :core_user {:first_name    "State"
                                                              :last_name     "Mover"
                                                              :email         "state-mover@test.com"
                                                              :date_joined   [:now]
                                                              :password      "password"
                                                              :password_salt "salt"})
            blob         "{\"queries\":{\"q1\":{\"database\":1}},\"todos\":[{\"id\":\"a\"}]}"
            conv-a       (str (random-uuid))
            conv-b       (str (random-uuid))
            new-message! (fn [conversation-id role & {:as extra}]
                           (t2/insert-returning-pk! :metabot_message
                                                    (merge {:conversation_id conversation-id
                                                            :created_at      [:now]
                                                            :profile_id      "internal"
                                                            :role            role
                                                            :data            "[]"
                                                            :total_tokens    0
                                                            :data_version    2}
                                                           extra)))
            _            (t2/insert! :metabot_conversation {:id conv-a :user_id user-id :state blob})
            _            (t2/insert! :metabot_conversation {:id conv-b :user_id user-id})
            a-user       (new-message! conv-a "user")
            a-deleted    (new-message! conv-a "assistant" :deleted_at [:now])
            a-earliest   (new-message! conv-a "assistant")
            a-later      (new-message! conv-a "assistant")
            b-assistant  (new-message! conv-b "assistant")]
        (migrate!)
        (is (= blob (t2/select-one-fn :state :metabot_message :id a-earliest))
            "the blob lands on the earliest live assistant row")
        (is (nil? (t2/select-one-fn :state :metabot_message :id a-deleted))
            "soft-deleted rows are skipped")
        (is (nil? (t2/select-one-fn :state :metabot_message :id a-later)))
        (is (nil? (t2/select-one-fn :state :metabot_message :id a-user))
            "user rows are skipped")
        (is (nil? (t2/select-one-fn :state :metabot_message :id b-assistant))
            "conversations without a blob are untouched")
        (is (thrown? Exception (t2/query {:select [:state] :from [:metabot_conversation]}))
            "metabot_conversation.state is gone")))))

(deftest ^:parallel add-field-data-sensitivity-test
  (testing "v64.2026-09-01: data_sensitivity is added to metabase_field and metabase_field_user_settings as nullable columns"
    (impl/test-migrations ["v64.2026-09-01T00:00:00" "v64.2026-09-01T00:00:01"] [migrate!]
      (let [db-id    (t2/insert-returning-pk! :metabase_database {:name       "Sensitivity Test DB"
                                                                  :engine     "h2"
                                                                  :created_at [:now]
                                                                  :updated_at [:now]
                                                                  :details    "{}"})
            table-id (t2/insert-returning-pk! :metabase_table {:active     true
                                                               :db_id      db-id
                                                               :name       "a table"
                                                               :created_at [:now]
                                                               :updated_at [:now]})
            field-id (t2/insert-returning-pk! :metabase_field {:table_id      table-id
                                                               :name          "email"
                                                               :active        true
                                                               :base_type     "type/Text"
                                                               :database_type "TEXT"
                                                               :created_at    [:now]
                                                               :updated_at    [:now]})]
        (migrate!)
        (testing "an existing field reads NULL"
          (is (nil? (t2/select-one-fn :data_sensitivity :metabase_field :id field-id))))
        (testing "a value writes and reads back on metabase_field"
          (t2/update! :metabase_field :id field-id {:data_sensitivity "PII"})
          (is (= "PII" (t2/select-one-fn :data_sensitivity :metabase_field :id field-id))))
        (testing "a value writes and reads back on the user-settings mirror"
          (t2/insert! :metabase_field_user_settings {:field_id field-id :data_sensitivity "SYS_TELEMETRY"})
          (is (= "SYS_TELEMETRY" (t2/select-one-fn :data_sensitivity :metabase_field_user_settings :field_id field-id))))
        (testing "the mirror column is nullable"
          (t2/update! :metabase_field_user_settings :field_id field-id {:data_sensitivity nil})
          (is (nil? (t2/select-one-fn :data_sensitivity :metabase_field_user_settings :field_id field-id))))))))

(deftest ^:parallel backfill-field-user-settings-set-flags-test
  (testing "v64.2026-09-09T00:00:03: description_set, semantic_type_set and fk_target_field_id_set are backfilled
           from whether the corresponding column is already non-NULL"
    (impl/test-migrations ["v64.2026-09-09T00:00:00" "v64.2026-09-09T00:00:03"] [migrate!]
      (let [db-id        (t2/insert-returning-pk! :metabase_database {:name       "FUS Flags Test DB"
                                                                      :engine     "h2"
                                                                      :created_at [:now]
                                                                      :updated_at [:now]
                                                                      :details    "{}"})
            table-id     (t2/insert-returning-pk! :metabase_table {:active     true
                                                                   :db_id      db-id
                                                                   :name       "a table"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]})
            insert-field! (fn [name]
                            (t2/insert-returning-pk! :metabase_field {:table_id      table-id
                                                                      :name          name
                                                                      :active        true
                                                                      :base_type     "type/Text"
                                                                      :database_type "TEXT"
                                                                      :created_at    [:now]
                                                                      :updated_at    [:now]}))
            target-id    (insert-field! "target")
            all-set-id   (insert-field! "all_set")
            none-set-id  (insert-field! "none_set")
            mixed-id     (insert-field! "mixed")]
        (t2/insert! :metabase_field_user_settings {:field_id           all-set-id
                                                   :description        "a description"
                                                   :semantic_type      "type/Category"
                                                   :fk_target_field_id target-id})
        (t2/insert! :metabase_field_user_settings {:field_id none-set-id})
        (t2/insert! :metabase_field_user_settings {:field_id     mixed-id
                                                   :description  "only description is set"})
        (migrate!)
        (testing "every column set is flagged true"
          (is (=? {:description_set true, :semantic_type_set true, :fk_target_field_id_set true}
                  (t2/select-one :metabase_field_user_settings :field_id all-set-id))))
        (testing "every column NULL is flagged false"
          (is (=? {:description_set false, :semantic_type_set false, :fk_target_field_id_set false}
                  (t2/select-one :metabase_field_user_settings :field_id none-set-id))))
        (testing "only the columns that are non-NULL are flagged true"
          (is (=? {:description_set true, :semantic_type_set false, :fk_target_field_id_set false}
                  (t2/select-one :metabase_field_user_settings :field_id mixed-id))))))))

(deftest ^:parallel table-user-settings-migration-keeps-hidden-tables-hidden-test
  (testing "v64.2026-09-11T00:00:05-06: the backfill and the reset leave the visibility_type users see unchanged, with
           or without a settings row"
    (impl/test-migrations ["v64.2026-09-11T00:00:00" "v64.2026-09-11T00:00:06"] [migrate!]
      (let [db-id           (t2/insert-returning-pk! :metabase_database {:name       "Table User Settings Test DB"
                                                                         :engine     "h2"
                                                                         :created_at [:now]
                                                                         :updated_at [:now]
                                                                         :details    "{}"})
            insert-table!   (fn [table-name published? visibility-type data-layer]
                              (t2/insert-returning-pk! :metabase_table {:active          true
                                                                        :db_id           db-id
                                                                        :name            table-name
                                                                        :is_published    published?
                                                                        :visibility_type visibility-type
                                                                        :data_layer      data-layer
                                                                        :created_at      [:now]
                                                                        :updated_at      [:now]}))
            hidden          (insert-table! "hidden" true "hidden" "hidden")
            technical       (insert-table! "technical" true "technical" "internal")
            cruft           (insert-table! "cruft" true "cruft" "internal")
            visible         (insert-table! "visible" true nil "internal")
            unpublished     (insert-table! "unpublished" false "hidden" "hidden")
            user-visibility (fn [table-id]
                              (let [settings (t2/select-one :metabase_table_user_settings :table_id table-id)]
                                (if (:visibility_type_set settings)
                                  (:visibility_type settings)
                                  (t2/select-one-fn :visibility_type :metabase_table :id table-id))))]
        (migrate!)
        (testing "the backfill moves a published table's hidden or technical visibility into its settings row"
          (doseq [[table-id visibility-type] [[hidden "hidden"] [technical "technical"]]]
            (is (=? {:visibility_type nil :data_layer "internal"}
                    (t2/select-one [:metabase_table :visibility_type :data_layer] :id table-id)))
            (is (=? {:visibility_type visibility-type :visibility_type_set true}
                    (t2/select-one :metabase_table_user_settings :table_id table-id)))))
        (testing "sync's cruft stays on metabase_table and is not recorded as the user's"
          (is (= "cruft" (t2/select-one-fn :visibility_type :metabase_table :id cruft)))
          (is (=? {:visibility_type nil :visibility_type_set false}
                  (t2/select-one :metabase_table_user_settings :table_id cruft))))
        (testing "an unpublished table gets no settings row and keeps its own visibility_type"
          (is (nil? (t2/select-one :metabase_table_user_settings :table_id unpublished)))
          (is (= "hidden" (t2/select-one-fn :visibility_type :metabase_table :id unpublished))))
        (testing "the visibility_type users see is unchanged by the migration"
          (is (= {hidden "hidden" technical "technical" cruft "cruft" visible nil unpublished "hidden"}
                 (into {} (map (juxt identity user-visibility)) [hidden technical cruft visible unpublished]))))))))

(deftest ^:parallel move-user-settings-into-metabase-table-and-field-test
  (testing "ceygl0, ziqcir, 1h91ve: user-set values move into metabase_table and metabase_field"
    (impl/test-migrations ["ceygl0" "1h91ve"] [migrate!]
      (let [db-id         (t2/insert-returning-pk! :metabase_database {:name       "Move User Settings Test DB"
                                                                       :engine     "h2"
                                                                       :created_at [:now]
                                                                       :updated_at [:now]
                                                                       :details    "{}"})
            insert-table! (fn [table-name]
                            (t2/insert-returning-pk! :metabase_table {:active          true
                                                                      :db_id           db-id
                                                                      :name            table-name
                                                                      :display_name    "Synced Name"
                                                                      :description     "synced comment"
                                                                      :visibility_type "cruft"
                                                                      :data_layer      "internal"
                                                                      :field_order     "database"
                                                                      :created_at      [:now]
                                                                      :updated_at      [:now]}))
            edited        (insert-table! "edited")
            untouched     (insert-table! "untouched")
            insert-field! (fn [table-id field-name]
                            (t2/insert-returning-pk! :metabase_field {:table_id      table-id
                                                                      :name          field-name
                                                                      :display_name  "Synced Field"
                                                                      :description   "synced comment"
                                                                      :semantic_type "type/Category"
                                                                      :active        true
                                                                      :base_type     "type/Text"
                                                                      :database_type "TEXT"
                                                                      :created_at    [:now]
                                                                      :updated_at    [:now]}))
            edited-field  (insert-field! edited "edited")
            plain-field   (insert-field! edited "plain")]
        (t2/insert! :metabase_table_user_settings {:table_id        edited
                                                   :display_name    "User Name"
                                                   :description     nil
                                                   :description_set true
                                                   :caveats         "user caveats"
                                                   :caveats_set     true
                                                   :data_layer      "final"
                                                   :data_layer_set  true
                                                   :field_order     "custom"
                                                   :is_published    true})
        (t2/insert! :metabase_field_user_settings {:field_id          edited-field
                                                   :display_name      "User Field"
                                                   :description       nil
                                                   :description_set   true
                                                   :effective_type    "type/Integer"
                                                   :coercion_strategy "Coercion/String->Integer"
                                                   :custom_position   3})
        (migrate!)
        (testing "a Table gets the values its user set, user-set NULLs included, and keeps the ones nobody set"
          (is (=? {:display_name    "User Name"
                   :description     nil
                   :caveats         "user caveats"
                   :data_layer      "final"
                   :field_order     "custom"
                   :is_published    true
                   :visibility_type "cruft"}
                  (t2/select-one :metabase_table :id edited))))
        (testing "a Table without settings is untouched"
          (is (=? {:display_name "Synced Name" :description "synced comment" :field_order "database"}
                  (t2/select-one :metabase_table :id untouched))))
        (testing "a Field gets the values its user set, and keeps the semantic type nobody set"
          (is (=? {:display_name      "User Field"
                   :description       nil
                   :semantic_type     "type/Category"
                   :effective_type    "type/Integer"
                   :coercion_strategy "Coercion/String->Integer"
                   :custom_position   3}
                  (t2/select-one :metabase_field :id edited-field))))
        (testing "a Field without settings is untouched"
          (is (=? {:display_name "Synced Field" :description "synced comment"}
                  (t2/select-one :metabase_field :id plain-field))))))))

(defn- app-db-boolean
  "`x` read from a boolean column of the app DB, which MySQL returns as a number or a byte array."
  [x]
  (cond (number? x)                             (= 1 x)
        (instance? (Class/forName "[B") x)      (= 1 (first ^bytes x))
        :else                                   x))

(deftest ^:parallel move-user-settings-follows-flags-and-pairs-test
  (testing "ceygl0, ziqcir, 1h91ve: a false flag keeps the synced value and clears the settings value, a true flag
           copies NULL, and a column that follows another moves with it"
    (impl/test-migrations ["ceygl0" "1h91ve"] [migrate!]
      (let [db-id     (t2/insert-returning-pk! :metabase_database {:name "Flags Test DB" :engine "h2" :created_at [:now]
                                                                   :updated_at [:now] :details "{}"})
            coll-id   (t2/insert-returning-pk! :collection {:name "c" :slug "c" :created_at [:now]
                                                            :entity_id "flagsflagsflagsflags1"})
            table-id  (t2/insert-returning-pk! :metabase_table {:active true :db_id db-id :name "t" :display_name "Synced"
                                                                :description "synced" :visibility_type "cruft"
                                                                :data_layer "hidden" :data_source "ingested"
                                                                :field_order "database" :caveats "synced caveats"
                                                                :show_in_getting_started true :is_published true
                                                                :collection_id coll-id :created_at [:now]
                                                                :updated_at [:now]})
            field!    (fn [field-name extra]
                        (t2/insert-returning-pk! :metabase_field
                                                 (merge {:table_id table-id :name field-name :display_name "Synced"
                                                         :description "synced" :semantic_type "type/Category"
                                                         :active true :base_type "type/Text" :database_type "TEXT"
                                                         :json_unfolding true :has_field_values "auto-list"
                                                         :coercion_strategy "Coercion/Synced" :created_at [:now]
                                                         :updated_at [:now]}
                                                        extra)))
            target-id (field! "target" {})
            flagged   (field! "flagged" {:fk_target_field_id target-id})
            coerced   (field! "coerced" {})]
        (t2/insert! :metabase_table_user_settings {:table_id               table-id
                                                   :description            "stale" :description_set false
                                                   :visibility_type        "hidden" :visibility_type_set false
                                                   :data_layer             nil :data_layer_set true
                                                   :data_source            "upload" :data_source_set true
                                                   :caveats                "stale" :caveats_set false
                                                   :show_in_getting_started false
                                                   :is_published           false :collection_id nil})
        (t2/insert! :metabase_field_user_settings {:field_id               flagged
                                                   :semantic_type          nil :semantic_type_set true
                                                   :fk_target_field_id     nil :fk_target_field_id_set true
                                                   :description            "stale" :description_set false
                                                   :has_field_values       "list"
                                                   :json_unfolding         false
                                                   :settings               "{\"currency\":\"EUR\"}"
                                                   :coercion_strategy      "Coercion/Orphan"})
        (t2/insert! :metabase_field_user_settings {:field_id coerced :effective_type "type/Integer" :coercion_strategy nil})
        (migrate!)
        (let [table (t2/select-one :metabase_table :id table-id)]
          (testing "a Table"
            (is (=? {:description "synced" :visibility_type "cruft" :data_layer nil :data_source "upload"
                     :caveats "synced caveats" :collection_id nil}
                    table))
            (is (false? (app-db-boolean (:show_in_getting_started table))))
            (is (false? (app-db-boolean (:is_published table))) "collection_id follows is_published"))
          (testing "a settings value whose flag said no user set it is cleared"
            (is (nil? (:caveats (t2/select-one :metabase_table_user_settings :table_id table-id))))))
        (let [field (t2/select-one :metabase_field :id flagged)]
          (testing "a Field"
            (is (=? {:semantic_type nil :fk_target_field_id nil :description "synced" :has_field_values "list"
                     :settings "{\"currency\":\"EUR\"}" :coercion_strategy "Coercion/Synced"}
                    field))
            (is (false? (app-db-boolean (:json_unfolding field))))))
        (testing "a NULL coercion_strategy moves with the effective_type it follows"
          (is (=? {:effective_type "type/Integer" :coercion_strategy nil}
                  (t2/select-one :metabase_field :id coerced))))))))

(deftest ^:parallel glossary-entity-id-backfill-test
  (testing "v64.2026-09-11: glossary.entity_id is added, backfilled for existing rows, NOT NULL and unique"
    (impl/test-migrations ["v64.2026-09-11T12:00:00" "v64.2026-09-11T12:00:03"] [migrate!]
      (let [row      (fn [term] {:term       term
                                 :definition (str term " definition")
                                 :creator_id 13371338
                                 :created_at [:now]
                                 :updated_at [:now]})
            arr-id   (t2/insert-returning-pk! :glossary (row "ARR"))
            churn-id (t2/insert-returning-pk! :glossary (row "Churn"))]
        (migrate!)
        (let [arr-eid   (t2/select-one-fn :entity_id :glossary :id arr-id)
              churn-eid (t2/select-one-fn :entity_id :glossary :id churn-id)]
          (testing "existing rows receive distinct 21-character entity_ids"
            (is (= 21 (count arr-eid)))
            (is (= 21 (count churn-eid)))
            (is (not= arr-eid churn-eid)))
          (testing "entity_id is NOT NULL"
            (is (thrown? Exception
                         (t2/insert! :glossary (assoc (row "MRR") :entity_id nil)))))
          (testing "entity_id is unique"
            (is (thrown? Exception
                         (t2/insert! :glossary (assoc (row "NRR") :entity_id arr-eid))))))))))

(deftest glossary-entity-id-skipped-when-v65-ids-ran-test
  (testing "v64.2026-09-11 glossary changesets are MARK_RAN on a database that already ran them under their v65 ids"
    (impl/test-migrations ["v64.2026-09-11T12:00:00" "v64.2026-09-11T12:00:03"] [migrate!]
      (let [clog       (keyword (liquibase/changelog-table-name (mdb/data-source)))
            last-order (:orderexecuted (t2/select-one clog {:order-by [[:orderexecuted :desc]]}))
            suffixes   ["T12:00:00" "T12:00:01" "T12:00:02" "T12:00:03"]]
        (t2/insert! clog (map-indexed (fn [i suffix]
                                        {:id            (str "v65.2026-09-11" suffix)
                                         :author        "tplude"
                                         :filename      "migrations/065/20260911_glossary_entity_id.yaml"
                                         :dateexecuted  [:now]
                                         :orderexecuted (+ last-order i 1)
                                         :exectype      "EXECUTED"})
                                      suffixes))
        ;; Liquibase caches the ran-changeset list per connection; drop it so the precondition sees the rows above.
        (.resetAll ^ChangeLogHistoryServiceFactory (.getSingleton (Scope/getCurrentScope) ChangeLogHistoryServiceFactory))
        (migrate!)
        (is (= (repeat 4 "MARK_RAN")
               (map #(t2/select-one-fn :exectype clog :id (str "v64.2026-09-11" %)) suffixes)))
        (testing "the changes were skipped, not re-applied"
          ;; information_schema spans every database on a shared MySQL server, so scope to this app db's schema
          (is (empty? (t2/query {:select [:column_name] :from [:information_schema.columns] :where (cond-> [:and [:= [:lower :table_name] "glossary"] [:= [:lower :column_name] "entity_id"]] (= :mysql (mdb/db-type)) (conj [:= :table_schema [:database]]) (= :postgres (mdb/db-type)) (conj [:= :table_schema [:current_schema]]))}))))))))

(deftest ^:parallel action-collection-id-backfill-test
  (testing "v65.2026-10-02T00:00:06: each action takes its model's collection, model_id becomes nullable, and
            already-archived actions count as archived directly, and archived models' actions get archived"
    (impl/test-migrations ["v65.2026-10-02T00:00:00" "v65.2026-10-02T00:00:07"] [migrate!]
      (let [user-id   (t2/insert-returning-pk! :core_user {:first_name "Action"
                                                           :last_name  "Owner"
                                                           :email      "action-owner@metabase.com"
                                                           :password   "superstrong"
                                                           :entity_id  (u/generate-nano-id)
                                                           :date_joined [:now]})
            db-id     (t2/insert-returning-pk! :metabase_database {:name       "Action Test DB"
                                                                   :engine     "h2"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
            coll-id   (t2/insert-returning-pk! :collection {:name      "Models"
                                                            :slug      "models"
                                                            :entity_id (u/generate-nano-id)
                                                            :location "/"})
            insert-model! (fn [collection-id & {:keys [archived]}]
                            (t2/insert-returning-pk! :report_card {:name                   "Model"
                                                                   :entity_id              (u/generate-nano-id)
                                                                   :type                   "model"
                                                                   :display                "table"
                                                                   :dataset_query          "{}"
                                                                   :visualization_settings "{}"
                                                                   :creator_id             user-id
                                                                   :database_id            db-id
                                                                   :collection_id          collection-id
                                                                   :archived               (boolean archived)
                                                                   :created_at             [:now]
                                                                   :updated_at             [:now]}))
            insert-action! (fn [model-id & {:keys [archived]}]
                             (t2/insert-returning-pk! :action {:name       "Action"
                                                               :archived   (boolean archived)
                                                               :entity_id  (u/generate-nano-id)
                                                               :type       "implicit"
                                                               :model_id   model-id
                                                               :created_at [:now]
                                                               :updated_at [:now]}))
            in-coll   (insert-action! (insert-model! coll-id))
            in-root   (insert-action! (insert-model! nil))
            archived  (insert-action! (insert-model! coll-id) :archived true)
            on-trashed-model (insert-action! (insert-model! coll-id :archived true))]
        (migrate!)
        (is (true? (t2/select-one-fn :archived_directly :action :id archived)))
        (is (false? (t2/select-one-fn :archived_directly :action :id in-coll)))
        (testing "the actions of an archived model are archived with it"
          (is (= [true false] ((juxt :archived :archived_directly) (t2/select-one :action :id on-trashed-model)))))
        (is (= coll-id (t2/select-one-fn :collection_id :action :id in-coll)))
        (is (nil? (t2/select-one-fn :collection_id :action :id in-root)))
        (testing "an action can be inserted without a model"
          (is (pos-int? (insert-action! nil))))))))

(deftest ^:parallel drop-http-actions-test
  (testing "v65.2026-10-03T00:00:01: HTTP actions and the dashboard buttons that ran them are deleted, other actions stay"
    (impl/test-migrations ["v65.2026-10-03T00:00:00" "v65.2026-10-03T00:00:01"] [migrate!]
      (let [user-id        (t2/insert-returning-pk! :core_user {:first_name  "Action"
                                                                :last_name   "Owner"
                                                                :email       "http-action-owner@metabase.com"
                                                                :password    "superstrong"
                                                                :entity_id   (u/generate-nano-id)
                                                                :date_joined [:now]})
            dash-id        (t2/insert-returning-pk! :report_dashboard {:name       "Buttons"
                                                                       :creator_id user-id
                                                                       :parameters "[]"
                                                                       :entity_id  (u/generate-nano-id)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]})
            insert-action! (fn [action-type]
                             (t2/insert-returning-pk! :action {:name       "Action"
                                                               :entity_id  (u/generate-nano-id)
                                                               :type       action-type
                                                               :created_at [:now]
                                                               :updated_at [:now]}))
            insert-button! (fn [action-id]
                             (t2/insert-returning-pk! :report_dashboardcard {:dashboard_id dash-id
                                                                             :action_id    action-id
                                                                             :parameter_mappings "[]"
                                                                             :visualization_settings "{}"
                                                                             :entity_id    (u/generate-nano-id)
                                                                             :size_x       4
                                                                             :size_y       4
                                                                             :row          0
                                                                             :col          0
                                                                             :created_at   [:now]
                                                                             :updated_at   [:now]}))
            http-id        (insert-action! "http")
            implicit-id    (insert-action! "implicit")
            http-button    (insert-button! http-id)
            other-button   (insert-button! implicit-id)]
        (t2/insert! :http_action {:action_id http-id :template "{}"})
        (migrate!)
        (is (= #{implicit-id} (t2/select-pks-set :action)))
        (is (= #{other-button} (t2/select-pks-set :report_dashboardcard :id [:in [http-button other-button]])))))))

(deftest ^:parallel delete-actions-of-non-models-test
  (testing "v65.2026-10-22T02:00:00: the actions of non-models and archived models, and the archived actions of models, are deleted
            with their dashboard buttons"
    (impl/test-migrations ["v65.2026-10-22T02:00:00"] [migrate!]
      (let [user-id        (t2/insert-returning-pk! :core_user {:first_name  "Action"
                                                                :last_name   "Owner"
                                                                :email       "non-model-action-owner@metabase.com"
                                                                :password    "superstrong"
                                                                :entity_id   (u/generate-nano-id)
                                                                :date_joined [:now]})
            db-id          (t2/insert-returning-pk! :metabase_database {:name       "Actions DB"
                                                                        :engine     "h2"
                                                                        :details    "{}"
                                                                        :created_at [:now]
                                                                        :updated_at [:now]})
            dash-id        (t2/insert-returning-pk! :report_dashboard {:name       "Buttons"
                                                                       :creator_id user-id
                                                                       :parameters "[]"
                                                                       :entity_id  (u/generate-nano-id)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]})
            insert-card!   (fn [card-type & {:keys [archived]}]
                             (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                                    :entity_id              (u/generate-nano-id)
                                                                    :type                   card-type
                                                                    :archived               (boolean archived)
                                                                    :display                "table"
                                                                    :dataset_query          "{}"
                                                                    :visualization_settings "{}"
                                                                    :creator_id             user-id
                                                                    :database_id            db-id
                                                                    :created_at             [:now]
                                                                    :updated_at             [:now]}))
            insert-action! (fn [model-id & {:keys [archived archived-directly]}]
                             (t2/insert-returning-pk! :action {:name              "Action"
                                                               :entity_id         (u/generate-nano-id)
                                                               :type              "query"
                                                               :model_id          model-id
                                                               :archived          (boolean archived)
                                                               :archived_directly (boolean archived-directly)
                                                               :created_at        [:now]
                                                               :updated_at        [:now]}))
            insert-button! (fn [action-id]
                             (t2/insert-returning-pk! :report_dashboardcard {:dashboard_id           dash-id
                                                                             :action_id              action-id
                                                                             :parameter_mappings     "[]"
                                                                             :visualization_settings "{}"
                                                                             :entity_id              (u/generate-nano-id)
                                                                             :size_x                 4
                                                                             :size_y                 4
                                                                             :row                    0
                                                                             :col                    0
                                                                             :created_at             [:now]
                                                                             :updated_at             [:now]}))
            model-id       (insert-card! "model")
            model-action   (insert-action! model-id)
            archived-alone (insert-action! model-id :archived true :archived-directly true)
            archived-along (insert-action! model-id :archived true)
            no-model       (insert-action! nil :archived true)
            archived-model (insert-action! (insert-card! "model" :archived true))
            question       (insert-action! (insert-card! "question"))
            metric         (insert-action! (insert-card! "metric"))
            kept-button    (insert-button! model-action)
            deleted-button (insert-button! question)
            action-ids     [model-action archived-alone archived-along no-model archived-model question metric]]
        (t2/insert! :query_action {:action_id question :database_id db-id :dataset_query "{}"})
        (migrate!)
        (is (= #{model-action no-model} (t2/select-pks-set :action :id [:in action-ids])))
        (is (= #{kept-button} (t2/select-pks-set :report_dashboardcard :id [:in [kept-button deleted-button]])))
        (is (not (t2/exists? :query_action :action_id question)))))))

(deftest ^:parallel implicit-action-table-id-test
  (testing "v65.2026-10-23T00:00:00 thru v65.2026-10-23T00:00:03: implicit actions get an empty table_id that goes with its table"
    (impl/test-migrations ["v65.2026-10-23T00:00:00" "v65.2026-10-23T00:00:03"] [migrate!]
      (let [user-id   (t2/insert-returning-pk! :core_user {:first_name  "Action"
                                                           :last_name   "Owner"
                                                           :email       "implicit-action-table-owner@metabase.com"
                                                           :password    "superstrong"
                                                           :entity_id   (u/generate-nano-id)
                                                           :date_joined [:now]})
            db-id     (t2/insert-returning-pk! :metabase_database {:name       "Actions DB"
                                                                   :engine     "h2"
                                                                   :details    "{}"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]})
            table-id  (t2/insert-returning-pk! :metabase_table {:active     true
                                                                :db_id      db-id
                                                                :name       "customers"
                                                                :created_at [:now]
                                                                :updated_at [:now]})
            model-id  (t2/insert-returning-pk! :report_card {:name                   "Model"
                                                             :entity_id              (u/generate-nano-id)
                                                             :type                   "model"
                                                             :display                "table"
                                                             :dataset_query          "{}"
                                                             :visualization_settings "{}"
                                                             :creator_id             user-id
                                                             :database_id            db-id
                                                             :table_id               table-id
                                                             :created_at             [:now]
                                                             :updated_at             [:now]})
            action-id (t2/insert-returning-pk! :action {:name       "Action"
                                                        :entity_id  (u/generate-nano-id)
                                                        :type       "implicit"
                                                        :model_id   model-id
                                                        :created_at [:now]
                                                        :updated_at [:now]})]
        (t2/insert! :implicit_action {:action_id action-id :kind "row/create"})
        (migrate!)
        (is (nil? (t2/select-one-fn :table_id :implicit_action :action_id action-id)))
        (testing "deleting the table deletes the implicit actions that write to it"
          (t2/update! :implicit_action {:action_id action-id} {:table_id table-id})
          (t2/delete! :metabase_table :id table-id)
          (is (not (t2/exists? :implicit_action :action_id action-id))))))))

(deftest ^:parallel timeline-event-entity-ids-test
  (testing "v65.h1c4r5 thru v65.lpm4z3: existing timeline events get distinct portable IDs, other data unchanged"
    (impl/test-migrations ["v65.h1c4r5" "v65.lpm4z3"] [migrate!]
      (let [user-id     (t2/insert-returning-pk! :core_user {:email       "migration-birds@example.com"
                                                             :password    "password"
                                                             :date_joined [:now]
                                                             :entity_id   (u/generate-nano-id)})
            timeline-id (t2/insert-returning-pk! :timeline {:name       "Migration seasons"
                                                            :icon       "star"
                                                            :creator_id user-id
                                                            :created_at [:now]
                                                            :updated_at [:now]
                                                            :entity_id  (u/generate-nano-id)})
            event       {:name         "Swallows return"
                         :archived     false
                         :icon         "star"
                         :timeline_id  timeline-id
                         :creator_id   user-id
                         :created_at   [:now]
                         :updated_at   [:now]
                         :timestamp    #t "2027-04-20T00:00:00Z"
                         :time_matters false
                         :timezone     "UTC"}
            _           (t2/insert! :timeline_event [event (assoc event :archived true)])
            before      (t2/select :timeline_event {:order-by [:id]})]
        (migrate!)
        (let [after      (t2/select :timeline_event {:order-by [:id]})
              entity-ids (map :entity_id after)]
          (is (= before (mapv #(dissoc % :entity_id) after)))
          (is (= 2 (count (set entity-ids))))
          (is (every? #(and (string? %) (re-matches #"[A-Za-z0-9_-]{21}" %)) entity-ids))
          (is (thrown? Exception (t2/insert! :timeline_event event))
              "new events must carry an entity ID")
          (is (thrown? Exception (t2/insert! :timeline_event (assoc event :entity_id (first entity-ids))))
              "two events must not share an entity ID"))))))

(deftest ^:parallel timeline-event-entity-ids-rollback-test
  (testing "v65.h1c4r5 thru v65.lpm4z3: rolling back leaves timeline events readable and writable by older code"
    (impl/test-migrations ["v65.h1c4r5" "v65.lpm4z3"] [migrate!]
      (let [user-id       (t2/insert-returning-pk! :core_user {:email       "migration-storks@example.com"
                                                               :password    "password"
                                                               :date_joined [:now]
                                                               :entity_id   (u/generate-nano-id)})
            timeline-id   (t2/insert-returning-pk! :timeline {:name       "Rollback seasons"
                                                              :icon       "star"
                                                              :creator_id user-id
                                                              :created_at [:now]
                                                              :updated_at [:now]
                                                              :entity_id  (u/generate-nano-id)})
            event         {:name         "Swallows return"
                           :archived     false
                           :icon         "star"
                           :timeline_id  timeline-id
                           :creator_id   user-id
                           :created_at   [:now]
                           :updated_at   [:now]
                           :timestamp    #t "2027-04-20T00:00:00Z"
                           :time_matters false
                           :timezone     "UTC"}
            _             (t2/insert! :timeline_event [event (assoc event
                                                                    :name "Swifts leave"
                                                                    :archived true
                                                                    :timestamp #t "2027-08-15T00:00:00Z")])
            portable-data (fn []
                            (map #(select-keys % [:name :timestamp :timeline_id :archived])
                                 (t2/select :timeline_event {:order-by [:id]})))
            before        (portable-data)]
        (migrate!)
        (migrate! :down 64)
        (testing "events written before the upgrade are still there, unchanged"
          (is (= before (portable-data))))
        (testing "and an event can be written without an entity ID again"
          (is (some? (t2/insert-returning-pk! :timeline_event (assoc event :name "Storks nest")))))
        (migrate!)
        (testing "migrating forward again gives every event a distinct portable ID"
          (let [entity-ids (map :entity_id (t2/select :timeline_event {:order-by [:id]}))]
            (is (= 3 (count entity-ids)))
            (is (= 3 (count (set entity-ids))))
            (is (every? #(and (string? %) (re-matches #"[A-Za-z0-9_-]{21}" %)) entity-ids))))))))

(deftest ^:parallel timeline-event-timestamp-kept-on-update-test
  (testing "v65.m2xncr: updating a timeline event keeps its date"
    (impl/test-migrations ["v65.m2xncr"] [migrate!]
      (let [user-id     (t2/insert-returning-pk! :core_user {:email       "migration-cranes@example.com"
                                                             :password    "password"
                                                             :date_joined [:now]
                                                             :entity_id   (u/generate-nano-id)})
            timeline-id (t2/insert-returning-pk! :timeline {:name       "Crane seasons"
                                                            :icon       "star"
                                                            :creator_id user-id
                                                            :created_at [:now]
                                                            :updated_at [:now]
                                                            :entity_id  (u/generate-nano-id)})
            event-id    (t2/insert-returning-pk! :timeline_event {:name         "Cranes arrive"
                                                                  :archived     false
                                                                  :icon         "star"
                                                                  :timeline_id  timeline-id
                                                                  :creator_id   user-id
                                                                  :created_at   [:now]
                                                                  :updated_at   [:now]
                                                                  :timestamp    #t "2027-03-10T00:00:00Z"
                                                                  :time_matters false
                                                                  :timezone     "UTC"
                                                                  :entity_id    (u/generate-nano-id)})
            event-date  #(t2/select-one-fn :timestamp :timeline_event :id event-id)
            before      (event-date)]
        (migrate!)
        (t2/update! :timeline_event :id event-id {:archived true})
        (is (= before (event-date)))))))

(deftest ^:parallel add-library-dashboards-section-test
  (testing "v65.2026-10-06T16:00:00 through v65.2026-10-06T16:00:02: an existing Library gets a Dashboards section with its permissions"
    (impl/test-migrations ["v65.2026-10-06T16:00:00" "v65.2026-10-06T16:00:02"] [migrate!]
      (let [library-id    (insert-legacy-library-collection! {:name      "Library"
                                                              :slug      "library"
                                                              :type      "library"
                                                              :entity_id "librarylibrarylibrary"})
            read-group    (t2/insert-returning-pk! :permissions_group {:name (mt/random-name) :entity_id (u/generate-nano-id)})
            write-group   (t2/insert-returning-pk! :permissions_group {:name (mt/random-name) :entity_id (u/generate-nano-id)})
            analyst-group (t2/select-one-pk :permissions_group :magic_group_type "data-analyst")
            library-perms (fn [group-id object perm-value]
                            {:group_id      group-id
                             :object        object
                             :perm_type     "perms/collection-access"
                             :perm_value    perm-value
                             :collection_id library-id})]
        (t2/insert! :permissions [(library-perms read-group (format "/collection/%d/read/" library-id) "read")
                                  (library-perms write-group (format "/collection/%d/" library-id) "read-and-write")
                                  (library-perms analyst-group (format "/collection/%d/read/" library-id) "read")])
        (migrate!)
        (let [{dashboards-id :id :as dashboards} (t2/select-one :collection :entity_id "librarylibrarydashbrd")]
          (is (=? {:name     "Dashboards"
                   :type     "library-dashboards"
                   :location (str "/" library-id "/")}
                  dashboards))
          (is (= #{[read-group (format "/collection/%d/read/" dashboards-id) "read"]
                   [write-group (format "/collection/%d/" dashboards-id) "read-and-write"]
                   [analyst-group (format "/collection/%d/" dashboards-id) "read-and-write"]}
                 (into #{}
                       (map (juxt :group_id :object :perm_value))
                       (t2/select :permissions :collection_id dashboards-id)))))))))

(deftest ^:parallel add-library-dashboards-section-without-library-test
  (testing "v65.2026-10-06T16:00:00: no Dashboards section is created without a Library"
    (impl/test-migrations ["v65.2026-10-06T16:00:00" "v65.2026-10-06T16:00:02"] [migrate!]
      (migrate!)
      (is (not (t2/exists? :collection :entity_id "librarylibrarydashbrd"))))))

(defn- insert-legacy-library-dashboards!
  "Inserts a Library and its Dashboards section with `attrs`, returning the section's id."
  [attrs]
  (let [library-id (insert-legacy-library-collection! {:type "library" :entity_id "librarylibrarylibrary"})]
    (insert-legacy-library-collection! (merge {:name      "Dashboards"
                                               :type      "library-dashboards"
                                               :location  (str "/" library-id "/")
                                               :entity_id "librarylibrarydashbrd"}
                                              attrs))))

(defn- insert-legacy-collection-rso!
  "Inserts a remote-sync tracking row with `status` for the collection with `collection-id`, returning its id."
  [collection-id status]
  (t2/insert-returning-pk! :remote_sync_object {:model_type        "Collection"
                                                :model_id          collection-id
                                                :model_name        "Dashboards"
                                                :status            status
                                                :status_changed_at [:now]}))

(deftest ^:parallel drop-empty-library-dashboards-test
  (testing "pj1awi through pj1awj: empty Dashboards section is dropped with its permissions"
    (doseq [[label remote-sync-type status expected] [["read-write instance marks pushed row deleted" "read-write" "synced" "delete"]
                                                      ["read-write instance drops never-pushed row" "read-write" "create" nil]
                                                      ["read-only instance drops row" "read-only" "synced" nil]
                                                      ["instance without remote-sync type drops row" nil "synced" nil]]]
      (testing label
        (impl/test-migrations ["pj1awi" "pj1awj"] [migrate!]
          (when remote-sync-type
            (t2/insert! :setting {:key "remote-sync-type" :value remote-sync-type}))
          (let [id        (insert-legacy-library-dashboards! {:is_remote_synced true})
                library   (t2/select-one-pk :collection :entity_id "librarylibrarylibrary")
                group-id  (t2/insert-returning-pk! :permissions_group {:name (mt/random-name) :entity_id (u/generate-nano-id)})
                own-rso   (insert-legacy-collection-rso! id status)
                other-rso (insert-legacy-collection-rso! library "synced")]
            (t2/insert! :permissions {:group_id      group-id
                                      :object        (format "/collection/%d/" id)
                                      :perm_type     "perms/collection-access"
                                      :perm_value    "read-and-write"
                                      :collection_id id})
            (migrate!)
            (is (not (t2/exists? :collection :id id)))
            (is (not (t2/exists? :permissions :collection_id id)))
            (is (= expected (t2/select-one-fn :status :remote_sync_object :id own-rso)))
            (is (= "synced" (t2/select-one-fn :status :remote_sync_object :id other-rso))))))))
  (doseq [label ["dashboard" "sub-collection"]]
    (testing (str "pj1awi through pj1awj: Dashboards section holding " label " is kept with its remote-sync row")
      (impl/test-migrations ["pj1awi" "pj1awj"] [migrate!]
        (t2/insert! :setting {:key "remote-sync-type" :value "read-write"})
        (let [id  (insert-legacy-library-dashboards! {})
              rso (insert-legacy-collection-rso! id "synced")]
          (case label
            "dashboard"      (t2/insert! :report_dashboard {:name          (mt/random-name)
                                                            :entity_id     (u/generate-nano-id)
                                                            :collection_id id
                                                            :creator_id    (mt/user->id :rasta)
                                                            :parameters    "[]"
                                                            :created_at    [:now]
                                                            :updated_at    [:now]})
            "sub-collection" (insert-legacy-library-collection!
                              {:location (str (t2/select-one-fn :location :collection :id id) id "/")
                               :archived true}))
          (migrate!)
          (is (t2/exists? :collection :id id))
          (is (= "synced" (t2/select-one-fn :status :remote_sync_object :id rso))))))))

(deftest ^:parallel metabot-message-finish-reason-column-test
  (testing "v65.2026-10-08T00:00:00: metabot_message gains a nullable finish_reason, and finished is left alone"
    (impl/test-migrations ["v65.2026-10-08T00:00:00"] [migrate!]
      (let [user-id         (t2/insert-returning-pk! :core_user {:first_name    "Finish"
                                                                 :last_name     "Reason"
                                                                 :email         "finish-reason@test.com"
                                                                 :date_joined   [:now]
                                                                 :password      "password"
                                                                 :password_salt "salt"
                                                                 ;; NOT NULL since v64.2026-07-23T12:00:05
                                                                 :entity_id     (u/generate-nano-id)})
            conversation-id (str (random-uuid))
            _               (t2/insert! :metabot_conversation {:id conversation-id :user_id user-id})
            new-message!    (fn [finished]
                              (t2/insert-returning-pk! :metabot_message {:conversation_id conversation-id
                                                                         :created_at      [:now]
                                                                         :profile_id      "internal"
                                                                         :role            "assistant"
                                                                         :data            "[]"
                                                                         :total_tokens    0
                                                                         :data_version    2
                                                                         :finished        finished}))
            completed       (new-message! true)
            aborted         (new-message! false)
            in-flight       (new-message! nil)
            ;; Read whole rows: naming finish_reason in the query would make the pre-migration run a SQL
            ;; error, which says nothing about whether the migration added the column.
            message         (fn [id] (t2/select-one :metabot_message :id id))]
        (migrate!)
        (testing "the column exists and every pre-migration row reads NULL"
          (is (contains? (message completed) :finish_reason))
          (is (nil? (:finish_reason (message completed))))
          (is (nil? (:finish_reason (message aborted))))
          (is (nil? (:finish_reason (message in-flight)))))
        (testing "finished keeps its value: true completed, false client-aborted, NULL in flight"
          (is (true? (:finished (message completed))))
          (is (false? (:finished (message aborted))))
          (is (nil? (:finished (message in-flight)))))
        (testing "the column stores a reason"
          (t2/update! :metabot_message :id completed {:finish_reason "content-filter"})
          (is (= "content-filter" (:finish_reason (message completed)))))
        (testing "rolling back drops the column and keeps the rows"
          (migrate! :down 64)
          (is (not (contains? (message completed) :finish_reason)))
          (is (true? (:finished (message completed)))))))))

(deftest ^:parallel metabot-message-context-window-full-column-test
  (testing "v65.2026-10-08T00:00:01: metabot_message gains a nullable context_window_full"
    (impl/test-migrations ["v65.2026-10-08T00:00:01"] [migrate!]
      (let [user-id         (t2/insert-returning-pk! :core_user {:first_name    "Context"
                                                                 :last_name     "Window"
                                                                 :email         "context-window-full@test.com"
                                                                 :date_joined   [:now]
                                                                 :password      "password"
                                                                 :password_salt "salt"
                                                                 ;; NOT NULL since v64.2026-07-23T12:00:05
                                                                 :entity_id     (u/generate-nano-id)})
            conversation-id (str (random-uuid))
            _               (t2/insert! :metabot_conversation {:id conversation-id :user_id user-id})
            ;; `finish_reason` exists already: its changeset runs before this one
            message-id      (t2/insert-returning-pk! :metabot_message {:conversation_id conversation-id
                                                                       :created_at      [:now]
                                                                       :profile_id      "internal"
                                                                       :role            "assistant"
                                                                       :data            "[]"
                                                                       :total_tokens    0
                                                                       :data_version    2
                                                                       :finished        true
                                                                       :finish_reason   "length"})
            ;; Read whole rows: naming the column in the query would make the pre-migration run a SQL error,
            ;; which says nothing about whether the migration added it.
            message         #(t2/select-one :metabot_message :id message-id)]
        (migrate!)
        (testing "the column exists and a pre-migration row reads NULL"
          (is (contains? (message) :context_window_full))
          (is (nil? (:context_window_full (message)))))
        (testing "the column stores the verdict"
          (t2/update! :metabot_message :id message-id {:context_window_full true})
          (is (true? (:context_window_full (message)))))
        (testing "rolling back drops the column and keeps the row"
          (migrate! :down 64)
          (is (not (contains? (message) :context_window_full)))
          (is (true? (:finished (message)))))))))

(deftest ^:parallel data-app-group-assignment-migration-test
  (impl/test-migrations ["v65.2026-09-16T00:00:00" "v65.2026-09-16T00:00:08"] [migrate!]
    (let [legacy-group (t2/insert-returning-pk! :permissions_group
                                                {:name "Data App: birds"
                                                 :is_data_app_group true
                                                 :entity_id "legacy-app-group"})
          ordinary-group (t2/insert-returning-pk! :permissions_group
                                                  {:name "Finches" :entity_id "ordinary-group"})
          user-id (t2/insert-returning-pk! :core_user
                                           {:email "finch@test.com"
                                            :entity_id "migration-finch"
                                            :date_joined [:now]
                                            :password "password"
                                            :password_salt "salt"})
          app-id (t2/insert-returning-pk! :data_app
                                          {:name "birds"
                                           :display_name "Birds"
                                           :bundle_path "birds.js"
                                           :permission_group_id legacy-group
                                           :created_at [:now]
                                           :updated_at [:now]})]
      (t2/insert! :permissions_group_membership {:group_id legacy-group :user_id user-id})
      (t2/insert! :permissions {:group_id legacy-group :object "/collection/999/read/"})
      (testing "migration removes legacy groups and their access"
        (migrate!)
        (is (not (t2/exists? :permissions_group :id legacy-group)))
        (is (not (t2/exists? :permissions_group_membership :group_id legacy-group)))
        (is (not (t2/exists? :permissions :group_id legacy-group))))
      (testing "migration preserves apps and ordinary groups without converting legacy access"
        (is (t2/exists? :permissions_group :id ordinary-group))
        (is (t2/exists? :data_app :id app-id))
        (is (empty? (t2/select :data_app_group_assignment))))
      (testing "migration removes the obsolete columns"
        (is (not (contains? (t2/select-one :data_app :id app-id) :permission_group_id)))
        (is (not (contains? (t2/select-one :permissions_group :id ordinary-group) :is_data_app_group))))
      (testing "rollback restores the old columns without deleting apps or ordinary groups"
        (migrate! :down 64)
        (is (contains? (t2/select-one :data_app :id app-id) :permission_group_id))
        (is (false? (:is_data_app_group (t2/select-one :permissions_group :id ordinary-group)))))
      (testing "the migration can run again after rollback"
        (migrate!)
        (is (t2/exists? :data_app :id app-id))
        (is (t2/exists? :permissions_group :id ordinary-group))
        (is (empty? (t2/select :data_app_group_assignment)))))))

(deftest ^:parallel remote-sync-object-user-settings-test
  (testing "v65.2026-10-20T00:00:02, v65.2026-10-16T00:00:01-02: the RemoteSyncObject rows of Tables and Fields with user settings become their
           user settings' rows, keeping their status, unless those are already tracked, and the rest are deleted"
    (impl/test-migrations ["v65.2026-10-20T00:00:02" "v65.2026-10-16T00:00:02"] [migrate!]
      (let [db-id       (t2/insert-returning-pk! :metabase_database {:name       "Remote Sync User Settings Test DB"
                                                                     :engine     "h2"
                                                                     :created_at [:now]
                                                                     :updated_at [:now]
                                                                     :details    "{}"})
            table!      (fn [table-name]
                          (t2/insert-returning-pk! :metabase_table {:active     true
                                                                    :db_id      db-id
                                                                    :name       table-name
                                                                    :created_at [:now]
                                                                    :updated_at [:now]}))
            field!      (fn [table-id field-name]
                          (t2/insert-returning-pk! :metabase_field {:table_id          table-id
                                                                    :name              field-name
                                                                    :display_name      field-name
                                                                    :base_type         "type/Text"
                                                                    :database_type     "TEXT"
                                                                    :position          0
                                                                    :database_position 0
                                                                    :active            true
                                                                    :preview_display   true
                                                                    :created_at        [:now]
                                                                    :updated_at        [:now]}))
            rso!        (fn [model-type model-id status]
                          (t2/insert-returning-pk! :remote_sync_object {:model_type        model-type
                                                                        :model_id          model-id
                                                                        :model_name        model-type
                                                                        :status            status
                                                                        :status_changed_at [:now]
                                                                        :file_path         (str model-type "/" model-id ".yaml")}))
            published   (table! "published")
            unpublished (table! "unpublished")
            tracked     (table! "tracked")
            edited      (field! published "edited")
            unedited    (field! published "unedited")
            tracked-fld (field! tracked "tracked")]
        (t2/insert! :metabase_table_user_settings [{:table_id published :created_at [:now] :updated_at [:now]}
                                                   {:table_id tracked :created_at [:now] :updated_at [:now]}])
        (t2/insert! :metabase_field_user_settings [{:field_id edited :created_at [:now] :updated_at [:now]}
                                                   {:field_id tracked-fld :created_at [:now] :updated_at [:now]}])
        (let [table-rso (rso! "Table" published "create")
              field-rso (rso! "Field" edited "update")
              dropped   [(rso! "Table" unpublished "update") (rso! "Field" unedited "update")
                         (rso! "Table" tracked "update") (rso! "Field" tracked-fld "update")]
              kept      [(rso! "TableUserSettings" tracked "update") (rso! "FieldUserSettings" tracked-fld "update")]
              card-rso  (rso! "Card" 1 "update")]
          (migrate!)
          (is (=? {:model_type "TableUserSettings" :model_id published :status "create"}
                  (t2/select-one :remote_sync_object :id table-rso)))
          (is (=? {:model_type "FieldUserSettings" :model_id edited :status "update"}
                  (t2/select-one :remote_sync_object :id field-rso)))
          (is (not (t2/exists? :remote_sync_object :id [:in dropped])))
          (is (= (set kept)
                 (set (concat (t2/select-pks-vec :remote_sync_object :model_type "TableUserSettings" :model_id tracked)
                              (t2/select-pks-vec :remote_sync_object :model_type "FieldUserSettings" :model_id tracked-fld)))))
          (is (t2/exists? :remote_sync_object :id card-rso)))))))

(deftest ^:parallel python-library-is-default-test
  (testing "v65.pyld7a-b: python_library.is_default is added, true for a library with an empty source"
    (impl/test-migrations ["v65.pyld7a" "v65.pyld7b"] [migrate!]
      (t2/delete! :python_library)
      (let [library! (fn [path source]
                       (t2/insert-returning-pk! :python_library {:path       path
                                                                 :source     source
                                                                 :entity_id  (u/generate-nano-id)
                                                                 :created_at [:now]
                                                                 :updated_at [:now]}))
            unedited (library! "common.py" "")
            edited   (library! "other.py" "def f(): pass")]
        (migrate!)
        (is (true? (t2/select-one-fn :is_default :python_library :id unedited)))
        (is (false? (t2/select-one-fn :is_default :python_library :id edited)))))))

(deftest ^:parallel data-app-unique-resource-collection-test
  (testing "v65.2026-10-22T00:00:00-02: a shared resource collection stays with the first app, and no two apps share one"
    (impl/test-migrations ["v65.2026-10-22T00:00:00" "v65.2026-10-22T00:00:02"] [migrate!]
      (let [collection! (fn [slug]
                          (t2/insert-returning-pk! :collection {:name       slug
                                                                :slug       slug
                                                                :location   "/"
                                                                :namespace  "data-apps"
                                                                :entity_id  (u/generate-nano-id)
                                                                :created_at [:now]}))
            app!        (fn [slug collection-id]
                          (t2/insert-returning-pk! :data_app {:name                   slug
                                                              :display_name           slug
                                                              :bundle_path            "dist/index.js"
                                                              :entity_id              (u/generate-nano-id)
                                                              :resource_collection_id collection-id
                                                              :created_at             [:now]
                                                              :updated_at             [:now]}))
            shared      (collection! "shared")
            own         (collection! "own")
            first-app   (app! "first" shared)
            second-app  (app! "second" shared)
            other-app   (app! "other" own)]
        (migrate!)
        (is (= shared (t2/select-one-fn :resource_collection_id :data_app :id first-app)))
        (is (nil? (t2/select-one-fn :resource_collection_id :data_app :id second-app)))
        (is (= own (t2/select-one-fn :resource_collection_id :data_app :id other-app)))
        (testing "a second app on a collection is refused"
          (is (thrown? Exception (app! "third" shared))))))))

(deftest ^:parallel drop-data-app-group-assignment-test
  (testing "pmgj27: the data app group assignments are dropped, since the app's collection grants record its access"
    (impl/test-migrations ["pmgj27"] [migrate!]
      (is (= [] (t2/select :data_app_group_assignment)))
      (migrate!)
      (is (thrown? Exception (t2/select :data_app_group_assignment))))))

(deftest ^:parallel db-router-anonymous-access-granted-backfill-test
  (testing "migration 6m7im9: routers with published guest embeds are granted anonymous access"
    (impl/test-migrations ["3i2jpz" "6m7im9"] [migrate!]
      (let [user-id  (t2/insert-returning-pk! :core_user {:first_name  "Router"
                                                          :last_name   "Owner"
                                                          :email       "router-owner@metabase.com"
                                                          :password    "superstrong"
                                                          :entity_id   (u/generate-nano-id)
                                                          :date_joined [:now]})
            db!      (fn [db-name]
                       (t2/insert-returning-pk! :metabase_database {:details    "{}"
                                                                    :created_at [:now]
                                                                    :updated_at [:now]
                                                                    :engine     "h2"
                                                                    :is_sample  false
                                                                    :name       db-name}))
            router!  (fn [db-id]
                       (t2/insert-returning-pk! :db_router {:database_id    db-id
                                                            :user_attribute "tenant"}))
            card!    (fn [db-id & {:keys [enable-embedding public-uuid]}]
                       (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                              :entity_id              (u/generate-nano-id)
                                                              :type                   "question"
                                                              :display                "table"
                                                              :dataset_query          "{}"
                                                              :visualization_settings "{}"
                                                              :creator_id             user-id
                                                              :database_id            db-id
                                                              :enable_embedding       (boolean enable-embedding)
                                                              :public_uuid            public-uuid
                                                              :archived               false
                                                              :created_at             [:now]
                                                              :updated_at             [:now]}))
            dash!    (fn [& {:keys [enable-embedding]}]
                       (t2/insert-returning-pk! :report_dashboard {:name             "Dash"
                                                                   :creator_id       user-id
                                                                   :parameters       "[]"
                                                                   :entity_id        (u/generate-nano-id)
                                                                   :enable_embedding (boolean enable-embedding)
                                                                   :created_at       [:now]
                                                                   :updated_at       [:now]}))
            dashcard! (fn [dash-id card-id]
                        (t2/insert-returning-pk! :report_dashboardcard {:dashboard_id           dash-id
                                                                        :card_id                card-id
                                                                        :parameter_mappings     "[]"
                                                                        :visualization_settings "{}"
                                                                        :entity_id              (u/generate-nano-id)
                                                                        :size_x                 4
                                                                        :size_y                 4
                                                                        :row                    0
                                                                        :col                    0
                                                                        :created_at             [:now]
                                                                        :updated_at             [:now]}))
            series!  (fn [dashcard-id card-id]
                       (t2/insert! :dashboardcard_series {:dashboardcard_id dashcard-id
                                                          :card_id          card-id
                                                          :position         0}))
            granted? (fn [router-id]
                       (boolean (t2/select-one-fn :anonymous_access_granted :db_router :id router-id)))
            embedded-card-db     (db! "embedded-card-router")
            embedded-card-router (router! embedded-card-db)
            _                    (card! embedded-card-db :enable-embedding true)
            dashcard-db     (db! "dashcard-router")
            dashcard-router (router! dashcard-db)
            _               (dashcard! (dash! :enable-embedding true) (card! dashcard-db))
            series-db       (db! "series-router")
            series-router   (router! series-db)
            series-dashcard (dashcard! (dash! :enable-embedding true) (card! (db! "series-unrelated")))
            _               (series! series-dashcard (card! series-db))
            public-db       (db! "public-link-router")
            public-router   (router! public-db)
            _               (card! public-db :public-uuid (str (random-uuid)))
            elsewhere-db     (db! "elsewhere-router")
            elsewhere-router (router! elsewhere-db)
            _                (dashcard! (dash! :enable-embedding true) (card! (db! "elsewhere-other")))
            plain-db        (db! "plain-db")
            _               (card! plain-db :enable-embedding true)]
        (migrate!)
        (testing "granted"
          (is (true? (granted? embedded-card-router)))
          (is (true? (granted? dashcard-router)))
          (is (true? (granted? series-router))))
        (testing "left ungranted"
          (is (false? (granted? public-router)))
          (is (false? (granted? elsewhere-router))))
        (testing "a non-routed database gets no router"
          (is (not (t2/exists? :db_router :database_id plain-db))))))))

(deftest ^:parallel deactivate-unused-builtin-transform-jobs-test
  (testing "pyz33j deactivates the built-in jobs that no transform uses"
    (impl/test-migrations ["pyz33j"] [migrate!]
      (let [job-active (fn [] (t2/select-fn->fn :built_in_type :active :transform_job
                                                {:where [:not= :built_in_type nil]}))
            ;; Get the boundary before pyz33j runs. On MySQL, the version-tracking marker row that the run writes can
            ;; have the same position as pyz33j, so previous-deployment-id after the run can be pyz33j's deployment.
            boundary   (with-open [conn (.getConnection (mdb/data-source))]
                         (liquibase/with-liquibase [liquibase conn]
                           (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (testing "with no transforms, all four built-in jobs become inactive"
          (is (= {"hourly" true "daily" true "weekly" true "monthly" true} (job-active)))
          (migrate!)
          (is (= {"hourly" false "daily" false "weekly" false "monthly" false} (job-active))))
        (testing "rollback activates the built-in jobs again"
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (is (= {"hourly" true "daily" true "weekly" true "monthly" true} (job-active))))))))

(deftest ^:parallel keep-used-builtin-transform-jobs-active-test
  (testing "pyz33j keeps active the built-in jobs that a transform uses, and the jobs that are not built in"
    (impl/test-migrations ["pyz33j"] [migrate!]
      (let [user-id      (t2/insert-returning-pk! :core_user {:first_name    "Job"
                                                              :last_name     "Owner"
                                                              :email         "job-owner@test.com"
                                                              :entity_id     (u/generate-nano-id)
                                                              :date_joined   [:now]
                                                              :password      "password"
                                                              :password_salt "salt"})
            transform!   (fn [tag-id]
                           (let [transform-id (t2/insert-returning-pk!
                                               :transform {:name        (mt/random-name)
                                                           :source      "{}"
                                                           :target      "{}"
                                                           :source_type "native"
                                                           :creator_id  user-id
                                                           :entity_id   (u/generate-nano-id)
                                                           :created_at  [:now]
                                                           :updated_at  [:now]})]
                             (t2/insert! :transform_transform_tag {:transform_id transform-id
                                                                   :tag_id       tag-id
                                                                   :entity_id    (u/generate-nano-id)
                                                                   :position     0})))
            builtin-tag  (fn [built-in-type]
                           (t2/select-one-pk :transform_tag :built_in_type built-in-type))
            builtin-job  (fn [built-in-type]
                           (t2/select-one-pk :transform_job :built_in_type built-in-type))
            custom-tag   (t2/insert-returning-pk! :transform_tag {:name       "nightly"
                                                                  :entity_id  (u/generate-nano-id)
                                                                  :created_at [:now]
                                                                  :updated_at [:now]})
            job-active   (fn [] (t2/select-fn->fn :name :active :transform_job))]
        (t2/insert! :transform_job {:name        "Custom job"
                                    :description "A job without tags"
                                    :schedule    "0 0 * * * ? *"
                                    :entity_id   (u/generate-nano-id)})
        (transform! (builtin-tag "hourly"))
        (t2/insert! :transform_job_transform_tag {:job_id    (builtin-job "daily")
                                                  :tag_id    custom-tag
                                                  :entity_id (u/generate-nano-id)
                                                  :position  1})
        (transform! custom-tag)
        (migrate!)
        (is (= {"Hourly job"  true
                "Daily job"   true
                "Weekly job"  false
                "Monthly job" false
                "Custom job"  true}
               (job-active)))))))

(deftest ^:parallel unarchive-transforms-folders-test
  (testing "b20m1q unarchives every archived transforms folder and leaves every other collection as it is"
    (impl/test-migrations ["b20m1q"] [migrate!]
      (let [op-id         (str (random-uuid))
            collection!   (fn [{:keys [name namespace location archived? archived-directly?]}]
                            (t2/insert-returning-pk! :collection
                                                     (cond-> {:name       name
                                                              :slug       name
                                                              :location   location
                                                              :namespace  namespace
                                                              :entity_id  (u/generate-nano-id)
                                                              :created_at [:now]
                                                              :archived   archived?}
                                                       archived? (assoc :archived_directly    archived-directly?
                                                                        :archive_operation_id op-id))))
            folder-id     (collection! {:name "folder" :namespace "transforms" :location "/"
                                        :archived? true :archived-directly? true})
            subfolder-id  (collection! {:name "subfolder" :namespace "transforms" :location (format "/%d/" folder-id)
                                        :archived? true :archived-directly? false})
            live-id       (collection! {:name "live" :namespace "transforms" :location "/" :archived? false})
            trashed-id    (collection! {:name "trashed" :namespace nil :location "/"
                                        :archived? true :archived-directly? true})
            archive-state (fn [id]
                            (t2/select-one [:collection :archived :archived_directly :archive_operation_id] :id id))
            unarchived    {:archived false :archived_directly nil :archive_operation_id nil}]
        (migrate!)
        (testing "the archived transforms folder and its subfolder show again, in their old place"
          (is (= unarchived (archive-state folder-id)))
          (is (= unarchived (archive-state subfolder-id)))
          (is (= (format "/%d/" folder-id) (t2/select-one-fn :location :collection :id subfolder-id))))
        (testing "a transforms folder that is not archived is unchanged"
          (is (= unarchived (archive-state live-id))))
        (testing "an archived collection outside the transforms namespace stays in the Trash"
          (is (= {:archived true :archived_directly true :archive_operation_id op-id}
                 (archive-state trashed-id))))))))

(deftest ^:parallel transform-source-database-delete-cascade-test
  (testing "pz7hdr..kq4w2m delete orphan query transforms, then transforms with their source database"
    (impl/test-migrations ["pz7hdr" "kq4w2m"] [migrate!]
      (let [user-id          (t2/insert-returning-pk! :core_user {:first_name    "Transform"
                                                                  :last_name     "Owner"
                                                                  :email         "transform-owner@test.com"
                                                                  :entity_id     (u/generate-nano-id)
                                                                  :date_joined   [:now]
                                                                  :password      "password"
                                                                  :password_salt "salt"})
            db-id            (t2/insert-returning-pk! :metabase_database {:name       "Transform Source DB"
                                                                          :engine     "h2"
                                                                          :created_at [:now]
                                                                          :updated_at [:now]
                                                                          :details    "{}"})
            insert-transform (fn [source-type source-db-id]
                               (t2/insert-returning-pk! :transform {:name               (mt/random-name)
                                                                    :source             "{}"
                                                                    :target             "{}"
                                                                    :source_type        source-type
                                                                    :source_database_id source-db-id
                                                                    :creator_id         user-id
                                                                    :entity_id          (u/generate-nano-id)
                                                                    :created_at         [:now]
                                                                    :updated_at         [:now]}))
            transform-id     (insert-transform "native" db-id)
            native-orphan-id (insert-transform "native" nil)
            mbql-orphan-id   (insert-transform "mbql" nil)
            python-id        (insert-transform "python" nil)]
        (migrate!)
        (is (not (t2/exists? :transform :id native-orphan-id)))
        (is (not (t2/exists? :transform :id mbql-orphan-id)))
        (is (t2/exists? :transform :id python-id))
        (t2/delete! :metabase_database :id db-id)
        (is (not (t2/exists? :transform :id transform-id)))))))

(deftest ^:parallel recreate-table-remapping-test
  (testing "gve1yq..m6tckg recreate table_remapping as 064's drop left it: unique source and target, cascading FK"
    (impl/test-migrations ["gve1yq" "m6tckg"] [migrate!]
      (let [db-id (t2/insert-returning-pk! :metabase_database {:name       "Remapped DB"
                                                               :engine     "h2"
                                                               :created_at [:now]
                                                               :updated_at [:now]
                                                               :details    "{}"})]
        (migrate!)
        (let [row   {:database_id     db-id
                     :from_schema     "public"
                     :from_table_name "orders"
                     :to_schema       "mb__isolation_1"
                     :to_table_name   "orders"}
              rm-id (t2/insert-returning-pk! :table_remapping row)]
          (is (=? {:from_db "" :to_db "" :created_at some?}
                  (t2/select-one :table_remapping :id rm-id)))
          (testing "a second remapping of the same source table is refused"
            (is (thrown? Exception
                         (t2/insert! :table_remapping (assoc row :to_table_name "orders_2")))))
          (testing "a second source table mapped to the same target is refused"
            (is (thrown? Exception
                         (t2/insert! :table_remapping (assoc row :from_table_name "orders_2")))))
          (testing "deleting the database deletes its remappings"
            (t2/delete! :metabase_database :id db-id)
            (is (not (t2/exists? :table_remapping :id rm-id)))))))))

(deftest drop-table-remapping-catalog-columns-test
  (testing "yybk6d..hqgt41 drop from_db and to_db, and make (schema, table) alone unique on each side"
    (impl/test-migrations ["yybk6d" "hqgt41"] [migrate!]
      (let [db-id     (t2/insert-returning-pk! :metabase_database {:name       "Remapped DB"
                                                                   :engine     "sqlserver"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
            row       (fn [catalog from-table to-table]
                        {:database_id     db-id
                         :from_db         catalog
                         :from_schema     "dbo"
                         :from_table_name from-table
                         :to_db           catalog
                         :to_schema       "ws"
                         :to_table_name   to-table})
            ;; the Database's catalog changed between two runs: the first two rows have one source, the next two one
            ;; target
            _         (t2/insert! :table_remapping [(row "old" "orders" "dbo__orders")
                                                    (row "new" "orders" "dbo__orders")
                                                    (row "old" "a__b" "dbo__a__b")
                                                    (row "new" "b" "dbo__a__b")
                                                    (row "old" "people" "dbo__people")])
            remaps    #(t2/select-fn-set (juxt :from_table_name :to_table_name) :table_remapping :database_id db-id)
            kept      #{["orders" "dbo__orders"] ["b" "dbo__a__b"] ["people" "dbo__people"]}
            new-row   #(dissoc (row nil %1 %2) :from_db :to_db)
            boundary  (with-open [conn (.getConnection (mdb/data-source))]
                        (liquibase/with-liquibase [liquibase conn]
                          (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (migrate!)
        (testing "the newest row of each source and of each target stays"
          (is (= kept (remaps))))
        (is (not-any? #{:from_db :to_db} (keys (t2/select-one :table_remapping :database_id db-id))))
        (testing "a second remapping of the same source table is refused"
          (is (thrown? Exception (t2/insert! :table_remapping (new-row "orders" "other")))))
        (testing "a second source table mapped to the same target is refused"
          (is (thrown? Exception (t2/insert! :table_remapping (new-row "other" "dbo__orders")))))
        (testing "a rollback brings the columns and their constraints back, empty"
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (is (= kept (remaps)))
          (is (= #{["" ""]} (t2/select-fn-set (juxt :from_db :to_db) :table_remapping :database_id db-id)))
          (is (thrown? Exception (t2/insert! :table_remapping (row "" "orders" "other"))))
          (is (thrown? Exception (t2/insert! :table_remapping (row "" "other" "dbo__orders"))))
          (testing "two catalogs are two sources again"
            (is (= 1 (t2/insert! :table_remapping (row "other" "orders" "dbo__orders"))))))
        (testing "deleting the database still deletes its remappings"
          (t2/delete! :metabase_database :id db-id)
          (is (= #{} (set (remaps)))))))))

(deftest drop-table-remapping-catalog-columns-keeps-newest-row-test
  (testing "yybk6d..hqgt41 keep, by id, the newest row of a source with two targets and of a target with two sources"
    (impl/test-migrations ["yybk6d" "hqgt41"] [migrate!]
      (let [db-id (t2/insert-returning-pk! :metabase_database {:name       "Remapped DB"
                                                               :engine     "sqlserver"
                                                               :created_at [:now]
                                                               :updated_at [:now]
                                                               :details    "{}"})
            row   (fn [catalog from-table to-schema to-table]
                    {:database_id     db-id
                     :from_db         catalog
                     :from_schema     "dbo"
                     :from_table_name from-table
                     :to_db           catalog
                     :to_schema       to-schema
                     :to_table_name   to-table})
            ids   (fn [& rows] (mapv #(t2/insert-returning-pk! :table_remapping %) rows))
            [old-source new-source] (ids (row "old" "orders" "ws_a" "dbo__orders")
                                         (row "new" "orders" "ws_b" "dbo__orders"))
            [old-target new-target] (ids (row "old" "a__b" "ws_c" "dbo__a__b")
                                         (row "new" "b" "ws_c" "dbo__a__b"))]
        (is (< old-source new-source))
        (is (< old-target new-target))
        (migrate!)
        (is (= #{new-source new-target} (t2/select-pks-set :table_remapping :database_id db-id)))))))

(deftest ^:parallel recreate-workspace-tables-test
  (testing "ucb8em..xj2pfn recreate workspace and workspace_database as 064's drop left them"
    (impl/test-migrations ["ucb8em" "xj2pfn"] [migrate!]
      (let [user-id (t2/insert-returning-pk! :core_user {:email       (mt/random-email)
                                                         :first_name  "Workspace"
                                                         :last_name   "Creator"
                                                         :password    (str (random-uuid))
                                                         :date_joined [:now]
                                                         :entity_id   (u/generate-nano-id)})
            db-id   (t2/insert-returning-pk! :metabase_database {:name       "Workspace DB"
                                                                 :engine     "h2"
                                                                 :created_at [:now]
                                                                 :updated_at [:now]
                                                                 :details    "{}"})]
        (migrate!)
        (let [ws-id  (t2/insert-returning-pk! :workspace {:name "ws" :creator_id user-id})
              row    {:workspace_id     ws-id
                      :database_id      db-id
                      :database_details "{}"
                      :output_namespace "ws_out"
                      :input_schemas    "[\"public\"]"}
              wsd-id (t2/insert-returning-pk! :workspace_database row)]
          (is (=? {:creator_id user-id :created_at some? :updated_at some?}
                  (t2/select-one :workspace :id ws-id)))
          (is (=? {:status "unprovisioned" :created_at some? :updated_at some?}
                  (t2/select-one :workspace_database :id wsd-id)))
          (testing "a workspace configures a database at most once"
            (is (thrown? Exception (t2/insert! :workspace_database row))))
          (testing "a database with workspace rows cannot be deleted"
            (is (thrown? Exception (t2/delete! :metabase_database :id db-id))))
          (testing "deleting the creator keeps the workspace, without a creator"
            (t2/delete! :core_user :id user-id)
            (is (=? {:creator_id nil} (t2/select-one :workspace :id ws-id))))
          (testing "deleting the workspace deletes its workspace_database rows"
            (t2/delete! :workspace :id ws-id)
            (is (not (t2/exists? :workspace_database :id wsd-id)))))))))

(deftest ^:parallel readd-admin-details-migration-test
  (testing "h8xlm4 re-adds metabase_database.admin_details, nullable, after 065 dropped it"
    (impl/test-migrations ["h8xlm4"] [migrate!]
      (let [db-id (t2/insert-returning-pk! :metabase_database {:name       "Admin details DB"
                                                               :engine     "h2"
                                                               :created_at [:now]
                                                               :updated_at [:now]
                                                               :details    "{}"})]
        (is (not (contains? (t2/select-one :metabase_database :id db-id) :admin_details))
            "065 dropped the column")
        (migrate!)
        (is (= "EXECUTED" (:exectype (liquibase/changelog-by-id (mdb.connection/current-application-db) "h8xlm4"))))
        (is (=? {:admin_details nil} (t2/select-one :metabase_database :id db-id))
            "existing rows get a null admin_details")
        (t2/update! :metabase_database :id db-id {:admin_details "{\"user\":\"admin\"}"})
        (is (= "{\"user\":\"admin\"}" (:admin_details (t2/select-one :metabase_database :id db-id)))))))
  (testing "h8xlm4 is MARK_RAN when admin_details is already there"
    (impl/test-migrations ["h8xlm4"] [migrate!]
      (t2/query "ALTER TABLE metabase_database ADD COLUMN admin_details TEXT")
      (migrate!)
      (is (= "MARK_RAN" (:exectype (liquibase/changelog-by-id (mdb.connection/current-application-db) "h8xlm4")))))))

(deftest ^:parallel drop-report-card-collection-preview-test
  (testing "j38192: report_card.collection_preview is dropped, and a rollback restores it with previews enabled"
    (impl/test-migrations ["j38192"] [migrate!]
      (let [user-id (t2/insert-returning-pk! :core_user {:first_name  "Collection"
                                                         :last_name   "Preview"
                                                         :email       "collection-preview@metabase.com"
                                                         :password    "superstrong"
                                                         :entity_id   (u/generate-nano-id)
                                                         :date_joined [:now]})
            db-id   (t2/insert-returning-pk! :metabase_database {:name       "Preview DB"
                                                                 :engine     "h2"
                                                                 :details    "{}"
                                                                 :created_at [:now]
                                                                 :updated_at [:now]})
            card-id (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                           :entity_id              (u/generate-nano-id)
                                                           :display                "table"
                                                           :dataset_query          "{}"
                                                           :visualization_settings "{}"
                                                           :creator_id             user-id
                                                           :database_id            db-id
                                                           :collection_preview     false
                                                           :created_at             [:now]
                                                           :updated_at             [:now]})
            ;; Read whole rows: naming the column in the query would make the post-migration read a SQL error.
            card    #(t2/select-one :report_card :id card-id)]
        (migrate!)
        (testing "the column is gone and the card is kept"
          (is (not (contains? (card) :collection_preview)))
          (is (= "Card" (:name (card)))))
        (testing "rolling back restores the column with previews enabled"
          (migrate! :down 64)
          (is (true? (:collection_preview (card)))))))))

(deftest ^:parallel data-test-run-test
  (testing "pwaj0l..ks9hno: transform_test_run becomes data_test_run, and the rollback restores it"
    (impl/test-migrations ["pwaj0l" "ks9hno"] [migrate!]
      (let [user-id      (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                              :last_name     "Owner"
                                                              :email         "data-test-owner@test.com"
                                                              :entity_id     (u/generate-nano-id)
                                                              :date_joined   [:now]
                                                              :password      "password"
                                                              :password_salt "salt"})
            transform-id (t2/insert-returning-pk! :transform {:name        (mt/random-name)
                                                              :source      "{}"
                                                              :target      "{}"
                                                              :source_type "native"
                                                              :creator_id  user-id
                                                              :entity_id   (u/generate-nano-id)
                                                              :created_at  [:now]
                                                              :updated_at  [:now]})
            insert-test  (fn []
                           (t2/insert-returning-pk! :transform_test {:entity_id    (u/generate-nano-id)
                                                                     :transform_id transform-id
                                                                     :creator_id   user-id
                                                                     :name         (mt/random-name)
                                                                     :inputs       "[]"
                                                                     :expectations "[]"
                                                                     :created_at   [:now]
                                                                     :updated_at   [:now]}))
            test-id      (insert-test)
            deleted-id   (insert-test)
            run-row      (fn [id] {:transform_test_id id, :initiated_by user-id, :status "passed"})
            kept-run     (t2/insert-returning-pk! :transform_test_run (run-row test-id))
            deleted-run  (t2/insert-returning-pk! :transform_test_run (run-row deleted-id))
            ;; Read the boundary before the changesets run: on MySQL the marker row that a run writes can share a
            ;; changeset's position, so a deployment id read after the run can be the changeset's own.
            boundary     (with-open [conn (.getConnection (mdb/data-source))]
                           (liquibase/with-liquibase [liquibase conn]
                             (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (t2/delete! :transform_test :id deleted-id)
        (is (nil? (t2/select-one-fn :transform_test_id :transform_test_run :id deleted-run))
            "before the migration, deleting a test nulls the test id of its runs")
        (is (thrown? Exception (t2/insert! :transform_test_run (run-row Integer/MAX_VALUE)))
            "before the migration a run must name a test that exists")
        (migrate!)
        (let [dangling-run (t2/insert-returning-pk! :data_test_run {:test_type "transform", :test_id deleted-id, :status "passed"})]
          (testing "the runs keep their test, and are transform runs"
            (is (=? {:test_id test-id, :test_type "transform", :status "passed", :initiated_by user-id}
                    (t2/select-one :data_test_run :id kept-run)))
            (is (=? {:test_id nil, :test_type "transform"}
                    (t2/select-one :data_test_run :id deleted-run))))
          (testing "the old table is gone"
            (is (thrown? Exception (t2/select :transform_test_run))))
          (testing "test_id has no foreign key any more"
            (is (some? (t2/insert-returning-pk! :data_test_run {:test_type "card", :test_id Integer/MAX_VALUE, :status "passed"})))
            (let [other-test (insert-test)
                  run        (t2/insert-returning-pk! :data_test_run {:test_type "transform", :test_id other-test, :status "passed"})]
              (t2/delete! :transform_test :id other-test)
              (is (= other-test (t2/select-one-fn :test_id :data_test_run :id run)))
              (t2/delete! :data_test_run :id run)))
          (testing "a new run must name its test type"
            (is (thrown? Exception (t2/insert! :data_test_run {:test_id test-id, :status "started"}))))
          (when (= :postgres (mdb/db-type))
            (testing "the id sequence follows the table name"
              (is (= "data_test_run_id_seq"
                     (:seq (t2/query-one {:select [[[:cast [:to_regclass "data_test_run_id_seq"] :text] :seq]]}))))))
          (let [card-run (t2/select-one-pk :data_test_run :test_type "card")]
            (is (some? card-run))
            (with-open [conn (.getConnection (mdb/data-source))]
              (liquibase/with-liquibase [liquibase conn]
                (rollback/rollback-to-deployment! conn liquibase boundary)))
            (testing "rollback restores transform_test_run"
              (is (thrown? Exception (t2/select :data_test_run)))
              (is (=? {:transform_test_id test-id, :status "passed", :initiated_by user-id}
                      (t2/select-one :transform_test_run :id kept-run)))
              (is (not (contains? (t2/select-one :transform_test_run :id kept-run) :test_type)))
              (is (=? {:transform_test_id nil} (t2/select-one :transform_test_run :id deleted-run)))
              (when (= :postgres (mdb/db-type))
                (is (= "transform_test_run_id_seq"
                       (:seq (t2/query-one {:select [[[:cast [:to_regclass "transform_test_run_id_seq"] :text] :seq]]}))))))
            (testing "rollback deletes the runs of other test types, and nulls an id that names no transform test"
              (is (= 3 (t2/count :transform_test_run)) "the card run is gone")
              (is (nil? (t2/select-one-fn :transform_test_id :transform_test_run :id dangling-run))))
            (testing "rollback restores the foreign key"
              (is (thrown? Exception (t2/insert! :transform_test_run (run-row Integer/MAX_VALUE))))
              (t2/delete! :transform_test :id test-id)
              (is (nil? (t2/select-one-fn :transform_test_id :transform_test_run :id kept-run))))
            (is (nil? (t2/select-one :transform_test_run :id card-run)))))))))

(deftest ^:parallel card-test-table-test
  (testing "t1jz0k..c65vs3: card_test holds the tests of a card, and the rollback drops it"
    (impl/test-migrations ["t1jz0k" "c65vs3"] [migrate!]
      (let [user-id   (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                           :last_name     "Owner"
                                                           :email         "card-test-owner@test.com"
                                                           :entity_id     (u/generate-nano-id)
                                                           :date_joined   [:now]
                                                           :password      "password"
                                                           :password_salt "salt"})
            db-id     (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                   :engine     "h2"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
            card-id   (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                             :entity_id              (u/generate-nano-id)
                                                             :display                "table"
                                                             :dataset_query          "{}"
                                                             :visualization_settings "{}"
                                                             :creator_id             user-id
                                                             :database_id            db-id
                                                             :created_at             [:now]
                                                             :updated_at             [:now]})
            boundary  (with-open [conn (.getConnection (mdb/data-source))]
                        (liquibase/with-liquibase [liquibase conn]
                          (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
            card-test (fn [entity-id]
                        {:entity_id    entity-id
                         :card_id      card-id
                         :creator_id   user-id
                         :name         "Revenue ignores refunds"
                         :inputs       "[]"
                         :expectations "[]"})]
        (migrate!)
        (let [entity-id (u/generate-nano-id)
              test-id   (t2/insert-returning-pk! :card_test (card-test entity-id))]
          (testing "a card test is stored with its timestamps"
            (is (=? {:card_id card-id :creator_id user-id :entity_id entity-id :created_at some? :updated_at some?}
                    (t2/select-one :card_test :id test-id))))
          (testing "entity_id is unique"
            (is (thrown? Exception (t2/insert! :card_test (card-test entity-id)))))
          (testing "a card test must name a card that exists"
            (is (thrown? Exception (t2/insert! :card_test (assoc (card-test (u/generate-nano-id)) :card_id Integer/MAX_VALUE)))))
          (when (= :postgres (mdb/db-type))
            (testing "entity_id compares byte by byte"
              (is (= "C" (:collation_name (t2/query-one {:select [:collation_name]
                                                         :from   [:information_schema.columns]
                                                         :where  [:and [:= :table_name "card_test"] [:= :column_name "entity_id"]]}))))))
          (testing "deleting the card deletes its tests"
            (t2/delete! :report_card :id card-id)
            (is (nil? (t2/select-one :card_test :id test-id)))))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "rollback drops card_test"
          (is (thrown? Exception (t2/select :card_test))))))))

(deftest ^:parallel action-test-table-test
  (testing "zr2g4p..5mdmx3: action_test holds the tests of an action, one copy per worktree, and the rollback drops it"
    (impl/test-migrations ["zr2g4p" "5mdmx3"] [migrate!]
      (let [user-id     (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                             :last_name     "Owner"
                                                             :email         "action-test-owner@test.com"
                                                             :entity_id     (u/generate-nano-id)
                                                             :date_joined   [:now]
                                                             :password      "password"
                                                             :password_salt "salt"})
            action-id   (t2/insert-returning-pk! :action {:name       "Refund"
                                                          :type       "query"
                                                          :entity_id  (u/generate-nano-id)
                                                          :created_at [:now]
                                                          :updated_at [:now]})
            boundary    (with-open [conn (.getConnection (mdb/data-source))]
                          (liquibase/with-liquibase [liquibase conn]
                            (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
            action-test (fn [entity-id]
                          {:entity_id    entity-id
                           :action_id    action-id
                           :creator_id   user-id
                           :name         "Refunds one order"
                           :parameters   "{\"id\":1}"
                           :inputs       "[]"
                           :expectations "[]"})]
        (migrate!)
        (let [entity-id (u/generate-nano-id)
              test-id   (t2/insert-returning-pk! :action_test (action-test entity-id))]
          (testing "an action test is stored with its parameter values and timestamps"
            (is (=? {:action_id action-id :creator_id user-id :entity_id entity-id :parameters "{\"id\":1}"
                     :created_at some? :updated_at some?}
                    (t2/select-one :action_test :id test-id))))
          (testing "an action test may give no parameter values"
            (is (pos-int? (t2/insert-returning-pk! :action_test (dissoc (action-test (u/generate-nano-id)) :parameters)))))
          (testing "an action test belongs to the default worktree unless it names another"
            (is (= 1 (t2/select-one-fn :worktree_id :action_test :id test-id))))
          (testing "entity_id is unique in a worktree"
            (is (thrown? Exception (t2/insert! :action_test (action-test entity-id)))))
          (let [worktree-id (t2/insert-returning-pk! :remote_sync_worktree {:branch "action-test-branch"})
                copy-id     (t2/insert-returning-pk! :action_test (assoc (action-test entity-id) :worktree_id worktree-id))]
            (testing "another worktree holds its own copy, with the same entity_id"
              (is (= #{test-id copy-id} (t2/select-pks-set :action_test :entity_id entity-id))))
            (testing "deleting a worktree deletes its tests and leaves the others"
              (t2/delete! :remote_sync_worktree :id worktree-id)
              (is (= #{test-id} (t2/select-pks-set :action_test :entity_id entity-id)))))
          (testing "an action test must name a worktree that exists"
            (is (thrown? Exception (t2/insert! :action_test (assoc (action-test (u/generate-nano-id))
                                                                   :worktree_id Integer/MAX_VALUE)))))
          (testing "an action test must name an action that exists"
            (is (thrown? Exception (t2/insert! :action_test (assoc (action-test (u/generate-nano-id))
                                                                   :action_id Integer/MAX_VALUE)))))
          (testing "deleting the action deletes its tests"
            (t2/delete! :action :id action-id)
            (is (zero? (t2/count :action_test :action_id action-id)))))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "rollback drops action_test"
          (is (thrown? Exception (t2/select :action_test))))))))

(deftest ^:parallel workspace-idempotency-key-test
  (testing "wk6itt..kbq7xz: workspace.idempotency_key is unique per creator, and the rollback drops it"
    ;; No end id: kbq7xz is in the changelog on MySQL and MariaDB only, so it cannot end the range on every app DB.
    (impl/test-migrations ["wk6itt"] [migrate!]
      (let [new-user! (fn [email]
                        (t2/insert-returning-pk! :core_user {:first_name    "Workspace"
                                                             :last_name     "Creator"
                                                             :email         email
                                                             :entity_id     (u/generate-nano-id)
                                                             :date_joined   [:now]
                                                             :password      "password"
                                                             :password_salt "salt"}))
            alice     (new-user! "ws-idempotency-alice@test.com")
            bob       (new-user! "ws-idempotency-bob@test.com")
            ws!       (fn [creator-id idempotency-key]
                        (t2/insert-returning-pk! :workspace {:name            "WS"
                                                             :creator_id      creator-id
                                                             :idempotency_key idempotency-key}))
            existing  (t2/insert-returning-pk! :workspace {:name "Before" :creator_id alice})
            boundary  (with-open [conn (.getConnection (mdb/data-source))]
                        (liquibase/with-liquibase [liquibase conn]
                          (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (migrate!)
        (testing "existing workspaces get no key"
          (is (=? {:idempotency_key nil} (t2/select-one :workspace :id existing))))
        (testing "a key is unique per creator"
          (ws! alice "k1")
          (is (thrown? Exception (ws! alice "k1")))
          (is (pos-int? (ws! bob "k1")) "another creator may use the same key")
          (is (pos-int? (ws! alice "K1")) "keys that differ only in letter case are two keys, on every app DB"))
        (testing "workspaces without a key never conflict"
          (is (pos-int? (ws! alice nil)))
          (is (pos-int? (ws! alice nil))))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "rollback drops the column and keeps the workspaces"
          (is (not (contains? (t2/select-one :workspace :id existing) :idempotency_key)))
          (is (= 6 (t2/count :workspace))))))))

(deftest ^:parallel data-app-slug-and-name-columns-migration-test
  (impl/test-migrations ["rwnbah"] [migrate!]
    (let [app-id (t2/insert-returning-pk! :data_app
                                          {:entity_id    "migration-birds-appxx"
                                           :name         "birds"
                                           :display_name "Birds"
                                           :bundle_path  "birds.js"
                                           :created_at   [:now]
                                           :updated_at   [:now]})
          app    #(t2/select-one :data_app :id app-id)]
      (testing "the slug moves to slug and the display name to name"
        (migrate!)
        (is (=? {:slug "birds" :name "Birds"} (app)))
        (is (not (contains? (app) :display_name))))
      (testing "both columns stay required"
        (is (thrown? Exception (t2/insert! :data_app {:entity_id    "migration-bees-appxxx"
                                                      :name         "Bees"
                                                      :bundle_path  "bees.js"
                                                      :created_at   [:now]
                                                      :updated_at   [:now]})))
        (is (thrown? Exception (t2/insert! :data_app {:entity_id    "migration-bees-appxxx"
                                                      :slug         "bees"
                                                      :bundle_path  "bees.js"
                                                      :created_at   [:now]
                                                      :updated_at   [:now]}))))
      (testing "rollback restores the old columns"
        (migrate! :down 64)
        (is (=? {:name "birds" :display_name "Birds"} (app)))
        (is (not (contains? (app) :slug)))))))

(deftest ^:parallel segment-test-table-test
  (testing "lcbmfh..nxuoll: segment_test holds the tests of a segment, and the rollback drops it"
    (impl/test-migrations ["lcbmfh" "nxuoll"] [migrate!]
      (let [user-id      (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                              :last_name     "Owner"
                                                              :email         "segment-test-owner@test.com"
                                                              :entity_id     (u/generate-nano-id)
                                                              :date_joined   [:now]
                                                              :password      "password"
                                                              :password_salt "salt"})
            db-id        (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                      :engine     "h2"
                                                                      :created_at [:now]
                                                                      :updated_at [:now]
                                                                      :details    "{}"})
            table-id     (t2/insert-returning-pk! :metabase_table {:name       "customers"
                                                                   :db_id      db-id
                                                                   :active     true
                                                                   :created_at [:now]
                                                                   :updated_at [:now]})
            segment-id   (t2/insert-returning-pk! :segment {:name       "Active customers"
                                                            :entity_id  (u/generate-nano-id)
                                                            :table_id   table-id
                                                            :creator_id user-id
                                                            :definition "{}"
                                                            :created_at [:now]
                                                            :updated_at [:now]})
            boundary     (with-open [conn (.getConnection (mdb/data-source))]
                           (liquibase/with-liquibase [liquibase conn]
                             (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
            segment-test (fn [entity-id]
                           {:entity_id    entity-id
                            :segment_id   segment-id
                            :creator_id   user-id
                            :name         "Churned customers are excluded"
                            :inputs       "[]"
                            :expectations "[]"})]
        (migrate!)
        (let [entity-id (u/generate-nano-id)
              test-id   (t2/insert-returning-pk! :segment_test (segment-test entity-id))]
          (testing "a segment test is stored with its timestamps"
            (is (=? {:segment_id segment-id :creator_id user-id :entity_id entity-id :created_at some? :updated_at some?}
                    (t2/select-one :segment_test :id test-id))))
          (testing "entity_id is unique"
            (is (thrown? Exception (t2/insert! :segment_test (segment-test entity-id)))))
          (testing "a segment test must name a segment that exists"
            (is (thrown? Exception (t2/insert! :segment_test (assoc (segment-test (u/generate-nano-id))
                                                                    :segment_id Integer/MAX_VALUE)))))
          (when (= :postgres (mdb/db-type))
            (testing "entity_id compares byte by byte"
              (is (= "C" (:collation_name (t2/query-one {:select [:collation_name]
                                                         :from   [:information_schema.columns]
                                                         :where  [:and [:= :table_name "segment_test"] [:= :column_name "entity_id"]]}))))))
          (testing "deleting the segment deletes its tests"
            (t2/delete! :segment :id segment-id)
            (is (nil? (t2/select-one :segment_test :id test-id)))))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "rollback drops segment_test"
          (is (thrown? Exception (t2/select :segment_test))))))))

(deftest ^:parallel measure-test-table-test
  (testing "lmkpae..rklp5n: measure_test holds the tests of a measure, with a nullable now and a worktree, and the rollback drops it with the revisions, suite members and runs of its tests"
    (impl/test-migrations ["lmkpae" "rklp5n"] [migrate!]
      (let [user-id      (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                              :last_name     "Owner"
                                                              :email         "measure-test-owner@test.com"
                                                              :entity_id     (u/generate-nano-id)
                                                              :date_joined   [:now]
                                                              :password      "password"
                                                              :password_salt "salt"})
            db-id        (t2/insert-returning-pk! :metabase_database {:name       "DB"
                                                                      :engine     "h2"
                                                                      :created_at [:now]
                                                                      :updated_at [:now]
                                                                      :details    "{}"})
            table-id     (t2/insert-returning-pk! :metabase_table {:name       "customers"
                                                                   :db_id      db-id
                                                                   :active     true
                                                                   :created_at [:now]
                                                                   :updated_at [:now]})
            measure-id   (t2/insert-returning-pk! :measure {:name       "Active customers"
                                                            :entity_id  (u/generate-nano-id)
                                                            :table_id   table-id
                                                            :creator_id user-id
                                                            :definition "{}"
                                                            :created_at [:now]
                                                            :updated_at [:now]})
            boundary     (with-open [conn (.getConnection (mdb/data-source))]
                           (liquibase/with-liquibase [liquibase conn]
                             (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
            measure-test (fn [entity-id]
                           {:entity_id    entity-id
                            :measure_id   measure-id
                            :creator_id   user-id
                            :name         "Churned customers are excluded"
                            :inputs       "[]"
                            :expectations "[]"})]
        (migrate!)
        (let [entity-id (u/generate-nano-id)
              test-id   (t2/insert-returning-pk! :measure_test (measure-test entity-id))]
          (testing "a measure test is stored with its timestamps, in the default worktree, with no now"
            (is (=? {:measure_id measure-id :creator_id user-id :entity_id entity-id :created_at some? :updated_at some?
                     :worktree_id 1 :now nil}
                    (t2/select-one :measure_test :id test-id))))
          (testing "now stores a moment"
            (t2/update! :measure_test :id test-id {:now (t/offset-date-time "2026-10-13T00:00:00Z")})
            (is (some? (t2/select-one-fn :now :measure_test :id test-id))))
          (testing "entity_id is unique within a worktree"
            (is (thrown? Exception (t2/insert! :measure_test (measure-test entity-id)))))
          (testing "a measure test must name a measure that exists"
            (is (thrown? Exception (t2/insert! :measure_test (assoc (measure-test (u/generate-nano-id))
                                                                    :measure_id Integer/MAX_VALUE)))))
          (when (= :postgres (mdb/db-type))
            (testing "entity_id compares byte by byte"
              (is (= "C" (:collation_name (t2/query-one {:select [:collation_name]
                                                         :from   [:information_schema.columns]
                                                         :where  [:and [:= :table_name "measure_test"] [:= :column_name "entity_id"]]}))))))
          (testing "deleting the measure deletes its tests"
            (t2/delete! :measure :id measure-id)
            (is (nil? (t2/select-one :measure_test :id test-id)))))
        (let [revision (fn [model] (t2/insert-returning-pk! :revision {:model     model
                                                                       :model_id  1
                                                                       :user_id   user-id
                                                                       :object    "{}"
                                                                       :timestamp [:now]}))
              measure-test-revision (revision "MeasureTest")
              measure-revision      (revision "Measure")
              suite-id              (t2/insert-returning-pk! :test_suite {:entity_id  (u/generate-nano-id)
                                                                          :name       "Suite"
                                                                          :creator_id user-id})
              member                (fn [test-type position]
                                      (t2/insert-returning-pk! :test_suite_member {:suite_id       suite-id
                                                                                   :test_type      test-type
                                                                                   :test_entity_id (u/generate-nano-id)
                                                                                   :position       position}))
              measure-member        (member "measure" 0)
              segment-member        (member "segment" 1)
              run                   (fn [test-type]
                                      (t2/insert-returning-pk! :data_test_run {:test_type test-type
                                                                               :test_id   Integer/MAX_VALUE
                                                                               :status    "passed"}))
              measure-run           (run "measure")
              segment-run           (run "segment")]
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (testing "rollback drops measure_test"
            (is (thrown? Exception (t2/select :measure_test))))
          (testing "rollback deletes the revisions of measure tests, so that a test that reuses an id after a re-upgrade shows none of them"
            (is (not (t2/exists? :revision :id measure-test-revision))))
          (testing "control: rollback keeps the revisions of other models"
            (is (t2/exists? :revision :id measure-revision)))
          (testing "rollback deletes the suite members and runs of measure tests, since the tests they name are gone"
            (is (not (t2/exists? :test_suite_member :id measure-member)))
            (is (not (t2/exists? :data_test_run :id measure-run))))
          (testing "control: rollback keeps the suite members and the runs of other test types"
            (is (t2/exists? :test_suite_member :id segment-member))
            (is (t2/exists? :data_test_run :id segment-run))))))))

(deftest ^:parallel segment-test-revisions-rollback-test
  (testing "udzfnb: the upgrade changes no revision, and the rollback deletes the revisions of segment tests only"
    (impl/test-migrations ["udzfnb"] [migrate!]
      (let [user-id  (t2/insert-returning-pk! :core_user {:first_name    "Test"
                                                          :last_name     "Owner"
                                                          :email         "segment-test-revisions@test.com"
                                                          :entity_id     (u/generate-nano-id)
                                                          :date_joined   [:now]
                                                          :password      "password"
                                                          :password_salt "salt"})
            revision (fn [model] (t2/insert-returning-pk! :revision {:model     model
                                                                     :model_id  1
                                                                     :user_id   user-id
                                                                     :object    "{}"
                                                                     :timestamp [:now]}))
            segment-test-revision (revision "SegmentTest")
            segment-revision      (revision "Segment")
            boundary              (with-open [conn (.getConnection (mdb/data-source))]
                                    (liquibase/with-liquibase [liquibase conn]
                                      (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (migrate!)
        (testing "the upgrade keeps every revision"
          (is (t2/exists? :revision :id segment-test-revision))
          (is (t2/exists? :revision :id segment-revision)))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "the rollback deletes the revisions of segment tests"
          (is (not (t2/exists? :revision :id segment-test-revision))))
        (testing "control: the rollback keeps the revisions of other models"
          (is (t2/exists? :revision :id segment-revision)))))))

(deftest ^:parallel backfill-collection-permission-columns-test
  (impl/test-migrations ["fonded" "fonder"] [migrate!]
    (let [group-id      (t2/select-one-fn :id :permissions_group {:order-by [[:id :asc]]})
          collection-id (t2/insert-returning-pk! :collection {:name      "Backfill collection"
                                                              :slug      "backfill_collection"
                                                              :entity_id "backfillcollectionxxx"})
          write-id      (t2/insert-returning-pk! :permissions {:group_id group-id
                                                               :object   (format "/collection/%d/" collection-id)})
          read-id       (t2/insert-returning-pk! :permissions {:group_id group-id
                                                               :object   (format "/collection/%d/read/" collection-id)})
          root-id       (t2/insert-returning-pk! :permissions {:group_id group-id
                                                               :object   "/collection/namespace/backfill/root/"})
          row           #(t2/select-one [:permissions :collection_id :perm_type :perm_value] :id %)]
      (migrate!)
      (testing "write row"
        (is (= {:collection_id collection-id :perm_type "perms/collection-access" :perm_value "read-and-write"}
               (row write-id))))
      (testing "read row"
        (is (= {:collection_id collection-id :perm_type "perms/collection-access" :perm_value "read"}
               (row read-id))))
      (testing "row of no Collection"
        (is (= {:collection_id nil :perm_type nil :perm_value nil}
               (row root-id))))
      (testing "Trash rows"
        (let [trash-id (t2/select-one-fn :id :collection :type "trash")]
          (is (pos? (t2/count :permissions :collection_id trash-id :perm_value "read-and-write")))
          (is (zero? (t2/count :permissions :collection_id nil :object (format "/collection/%d/" trash-id)))))))))

(deftest ^:parallel user-settings-id-primary-key-test
  (impl/test-migrations ["zr3x3c" "ks9hno"] [migrate!]
    (let [db-id         (t2/insert-returning-pk! :metabase_database {:name       "User Settings Id Test DB"
                                                                     :engine     "h2"
                                                                     :created_at [:now]
                                                                     :updated_at [:now]
                                                                     :details    "{}"})
          insert-table! (fn [table-name]
                          (t2/insert-returning-pk! :metabase_table {:active       true
                                                                    :db_id        db-id
                                                                    :name         table-name
                                                                    :display_name table-name
                                                                    :created_at   [:now]
                                                                    :updated_at   [:now]}))
          insert-field! (fn [table-id field-name]
                          (t2/insert-returning-pk! :metabase_field {:table_id      table-id
                                                                    :name          field-name
                                                                    :display_name  field-name
                                                                    :active        true
                                                                    :base_type     "type/Text"
                                                                    :database_type "TEXT"
                                                                    :created_at    [:now]
                                                                    :updated_at    [:now]}))
          table-1       (insert-table! "one")
          table-2       (insert-table! "two")
          field-1       (insert-field! table-1 "one")
          field-2       (insert-field! table-2 "two")]
      (t2/insert! :metabase_table_user_settings [{:table_id table-1 :display_name "Table One"}
                                                 {:table_id table-2 :display_name "Table Two"}])
      (t2/insert! :metabase_field_user_settings [{:field_id field-1 :display_name "Field One"}
                                                 {:field_id field-2 :display_name "Field Two"}])
      (migrate!)
      (testing "existing rows get distinct ids and keep their values"
        (let [table-rows (t2/select :metabase_table_user_settings :table_id [:in [table-1 table-2]])
              field-rows (t2/select :metabase_field_user_settings :field_id [:in [field-1 field-2]])]
          (is (= {table-1 "Table One" table-2 "Table Two"}
                 (into {} (map (juxt :table_id :display_name)) table-rows)))
          (is (= {field-1 "Field One" field-2 "Field Two"}
                 (into {} (map (juxt :field_id :display_name)) field-rows)))
          (is (= 2 (count (into #{} (map :id) table-rows))))
          (is (= 2 (count (into #{} (map :id) field-rows))))
          (is (every? pos-int? (map :id (concat table-rows field-rows))))))
      (testing "new rows get generated ids"
        (let [table-3 (insert-table! "three")
              field-3 (insert-field! table-3 "three")]
          (is (pos-int? (t2/insert-returning-pk! :metabase_table_user_settings {:table_id table-3})))
          (is (pos-int? (t2/insert-returning-pk! :metabase_field_user_settings {:field_id field-3})))))
      (testing "one settings row per Table and per Field"
        (is (thrown? Exception (t2/insert! :metabase_table_user_settings {:table_id table-1})))
        (is (thrown? Exception (t2/insert! :metabase_field_user_settings {:field_id field-1}))))
      (testing "settings are deleted with their Table and Field"
        (t2/delete! :metabase_field :id field-2)
        (is (not (t2/exists? :metabase_field_user_settings :field_id field-2)))
        (t2/delete! :metabase_table :id table-2)
        (is (not (t2/exists? :metabase_table_user_settings :table_id table-2))))
      (testing "rollback"
        (migrate! :down 64)
        (is (= {:table_id table-1 :display_name "Table One"}
               (t2/select-one [:metabase_table_user_settings :table_id :display_name] :table_id table-1)))
        (is (not (contains? (t2/select-one :metabase_table_user_settings :table_id table-1) :id)))
        (is (not (contains? (t2/select-one :metabase_field_user_settings :field_id field-1) :id)))
        (is (thrown? Exception (t2/insert! :metabase_table_user_settings {:table_id table-1})))
        (t2/delete! :metabase_field :id field-1)
        (is (not (t2/exists? :metabase_field_user_settings :field_id field-1)))))))

(deftest ^:parallel osi-ai-context-id-primary-key-test
  (impl/test-migrations ["xdt6kw" "ks9hno"] [migrate!]
    (let [row (fn [entity-type local-id]
                {:entity_type     entity-type
                 :entity_local_id local-id
                 :entity_id       (format "osiaicontext%s%07d" (first entity-type) local-id)
                 :ai_context      "{}"
                 :created_at      [:now]
                 :updated_at      [:now]})]
      (t2/insert! :osi_ai_context [(row "table" 1) (row "table" 2) (row "card" 1)])
      (migrate!)
      (testing "existing rows get distinct ids and keep their keys"
        (let [rows (t2/select :osi_ai_context)]
          (is (= #{["table" 1] ["table" 2] ["card" 1]}
                 (into #{} (map (juxt :entity_type :entity_local_id)) rows)))
          (is (= 3 (count (into #{} (map :id) rows))))
          (is (every? pos-int? (map :id rows)))))
      (testing "new rows get generated ids"
        (is (pos-int? (t2/insert-returning-pk! :osi_ai_context (row "card" 2)))))
      (testing "one row per entity"
        (is (thrown? Exception (t2/insert! :osi_ai_context (row "table" 1)))))
      (testing "rollback"
        (migrate! :down 64)
        (is (not (contains? (t2/select-one :osi_ai_context :entity_type "table" :entity_local_id 1) :id)))
        (is (thrown? Exception (t2/insert! :osi_ai_context (dissoc (row "table" 1) :entity_id))))))))

(deftest ^:parallel upgrade-segment-definition-fragments-test
  (impl/test-migrations ["m8mp4e"] [migrate!]
    (let [user-id     (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                           :last_name   "User"
                                                           :email       "user@example.com"
                                                           :entity_id   (u/generate-nano-id)
                                                           :password    "superstrong"
                                                           :date_joined [:now]})
          db-id       (t2/insert-returning-pk! :metabase_database {:name       "Segment Definitions DB"
                                                                   :engine     "h2"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
          table-id    (t2/insert-returning-pk! :metabase_table {:active       true
                                                                :db_id        db-id
                                                                :name         "orders"
                                                                :display_name "Orders"
                                                                :created_at   [:now]
                                                                :updated_at   [:now]})
          segment!    (fn [definition]
                        (t2/insert-returning-pk! :segment {:name       "Segment"
                                                           :table_id   table-id
                                                           :creator_id user-id
                                                           :entity_id  (u/generate-nano-id)
                                                           :definition (json/encode definition)
                                                           :created_at [:now]
                                                           :updated_at [:now]}))
          definition  (fn [segment-id]
                        (json/decode (t2/select-one-fn :definition :segment :id segment-id)))
          filter-form ["=" ["field" 1 nil] 2]
          full-query  {"database" db-id, "type" "query", "query" {"source-table" table-id, "filter" filter-form}}
          mbql5-query {"lib/type" "mbql/query", "database" db-id, "stages" [{"lib/type" "mbql.stage/mbql"}]}
          fragment    (segment! {"filter" filter-form})
          aggregated  (segment! {"filter" filter-form, "aggregation" [["count"]]})
          other-table (segment! {"source-table" 99, "filter" filter-form})
          full        (segment! full-query)
          mbql5       (segment! mbql5-query)
          empty-one   (segment! {})]
      (migrate!)
      (testing "fragment becomes full query on its table"
        (is (= full-query (definition fragment))))
      (testing "aggregation of fragment is dropped"
        (is (= full-query (definition aggregated))))
      (testing "source table named by fragment is kept"
        (is (= (assoc-in full-query ["query" "source-table"] 99) (definition other-table))))
      (testing "full queries and empty definitions stay as they are"
        (is (= full-query (definition full)))
        (is (= mbql5-query (definition mbql5)))
        (is (= {} (definition empty-one)))))))

(deftest ^:parallel transform-tag-name-unique-test
  (testing "tgn4u7 renames duplicate transform tag names and worktrees make the names unique per worktree"
    (impl/test-migrations ["tgn4u7" "ks9hno"] [migrate!]
      (let [counter (atom 0)
            insert! (fn [tag-name]
                      (t2/insert-returning-pk! :transform_tag {:name      tag-name
                                                               :entity_id (format "transformtagentity%03d" (swap! counter inc))}))
            first-id  (insert! "etl")
            second-id (insert! "etl")
            third-id  (insert! "etl")
            taken-id  (insert! "etl (2)")
            other-id  (insert! "other")]
        (migrate!)
        (is (= "etl" (t2/select-one-fn :name :transform_tag :id first-id)))
        (is (= "etl (3)" (t2/select-one-fn :name :transform_tag :id second-id)))
        (is (= "etl (4)" (t2/select-one-fn :name :transform_tag :id third-id)))
        (is (= "etl (2)" (t2/select-one-fn :name :transform_tag :id taken-id)))
        (is (= "other" (t2/select-one-fn :name :transform_tag :id other-id)))
        (is (thrown? Exception (insert! "other")))))))

(deftest ^:parallel revoke-transforms-without-native-test
  (testing "ii2ymb revokes transforms where the group has no database-level native create-queries"
    (impl/test-migrations ["ii2ymb"] [migrate!]
      (let [group!      (fn [group-name] (t2/insert-returning-pk! :permissions_group {:name      group-name
                                                                                      :entity_id (u/generate-nano-id)}))
            native-gid  (group! "Transforms Native Group")
            table-gid   (group! "Transforms Table Group")
            builder-gid (group! "Transforms Builder Group")
            db-id       (t2/insert-returning-pk! :metabase_database {:name       "Transforms Test DB"
                                                                     :engine     "postgres"
                                                                     :created_at [:now]
                                                                     :updated_at [:now]
                                                                     :details    "{}"})
            table-id    (t2/insert-returning-pk! :metabase_table {:active     true
                                                                  :db_id      db-id
                                                                  :name       "a_table"
                                                                  :created_at [:now]
                                                                  :updated_at [:now]})
            perm!       (fn [m] (t2/insert-returning-pk! :data_permissions (merge {:db_id db-id} m)))
            transforms! (fn [group-id] (perm! {:group_id group-id :perm_type "perms/transforms" :perm_value "yes"}))
            transforms  (fn [id] (t2/select-one-fn :perm_value :data_permissions :id id))]
        (perm! {:group_id native-gid :perm_type "perms/create-queries" :perm_value "query-builder-and-native"})
        (perm! {:group_id table-gid :perm_type "perms/create-queries" :perm_value "query-builder"
                :table_id table-id :schema_name "public"})
        (perm! {:group_id builder-gid :perm_type "perms/create-queries" :perm_value "query-builder"})
        (let [native-id   (transforms! native-gid)
              granular-id (transforms! table-gid)
              builder-id  (transforms! builder-gid)]
          (migrate!)
          (is (= "yes" (transforms native-id)))
          (is (= "no" (transforms granular-id)))
          (is (= "no" (transforms builder-id))))))))

(deftest ^:parallel dashboardcard-series-position-unique-test
  (testing "dcs8w3 renumbers duplicate series positions and worktrees make the positions unique per dashcard and worktree"
    (impl/test-migrations ["dcs8w3" "ks9hno"] [migrate!]
      (let [user-id     (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                             :last_name   "User"
                                                             :email       "user@example.com"
                                                             :password    "superstrong"
                                                             :entity_id   (u/generate-nano-id)
                                                             :date_joined [:now]})
            db-id       (t2/insert-returning-pk! :metabase_database {:name       "db"
                                                                     :engine     "postgres"
                                                                     :created_at [:now]
                                                                     :updated_at [:now]
                                                                     :details    "{}"})
            dash-id     (t2/insert-returning-pk! :report_dashboard {:name       "Series"
                                                                    :creator_id user-id
                                                                    :parameters "[]"
                                                                    :entity_id  (u/generate-nano-id)
                                                                    :created_at [:now]
                                                                    :updated_at [:now]})
            insert-card!    (fn []
                              (t2/insert-returning-pk! :report_card {:name                   "Card"
                                                                     :entity_id              (u/generate-nano-id)
                                                                     :display                "table"
                                                                     :dataset_query          "{}"
                                                                     :visualization_settings "{}"
                                                                     :creator_id             user-id
                                                                     :database_id            db-id
                                                                     :created_at             [:now]
                                                                     :updated_at             [:now]}))
            insert-dashcard! (fn []
                               (t2/insert-returning-pk! :report_dashboardcard {:dashboard_id           dash-id
                                                                               :parameter_mappings     "[]"
                                                                               :visualization_settings "{}"
                                                                               :entity_id              (u/generate-nano-id)
                                                                               :size_x                 4
                                                                               :size_y                 4
                                                                               :row                    0
                                                                               :col                    0
                                                                               :created_at             [:now]
                                                                               :updated_at             [:now]}))
            insert-series!  (fn [dashcard-id position]
                              (t2/insert-returning-pk! :dashboardcard_series {:dashboardcard_id dashcard-id
                                                                              :card_id          (insert-card!)
                                                                              :position         position}))
            dashcard-id     (insert-dashcard!)
            other-dashcard  (insert-dashcard!)
            first-id        (insert-series! dashcard-id 0)
            second-id       (insert-series! dashcard-id 0)
            third-id        (insert-series! dashcard-id 1)
            other-id        (insert-series! other-dashcard 0)]
        (migrate!)
        (is (= [first-id second-id third-id]
               (t2/select-pks-vec :dashboardcard_series :dashboardcard_id dashcard-id {:order-by [[:position :asc]]})))
        (is (= [0 1 2] (t2/select-fn-vec :position :dashboardcard_series :dashboardcard_id dashcard-id {:order-by [[:position :asc]]})))
        (is (= 0 (t2/select-one-fn :position :dashboardcard_series :id other-id)))
        (is (thrown? Exception (insert-series! dashcard-id 2)))))))

(deftest ^:parallel archived-directly-columns-test
  (testing "pu1a7q, nq3c9x and tl5e3m add archived_directly, and pu2b8r, nq4d1y and tl6f4n mark archived rows whose collection is live"
    (impl/test-migrations ["pu1a7q" "tl6f4n"] [migrate!]
      (let [user-id       (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                               :last_name   "User"
                                                               :email       "user@example.com"
                                                               :password    "superstrong"
                                                               :entity_id   (u/generate-nano-id)
                                                               :date_joined [:now]})
            insert-collection! (fn [archived?]
                                 (t2/insert-returning-pk! :collection {:name      "Collection"
                                                                       :slug      "collection"
                                                                       :entity_id (u/generate-nano-id)
                                                                       :archived  archived?
                                                                       :location  "/"}))
            live-id       (insert-collection! false)
            archived-id   (insert-collection! true)
            insert-pulse! (fn [collection-id archived?]
                            (t2/insert-returning-pk! :pulse {:name          "Pulse"
                                                             :creator_id    user-id
                                                             :collection_id collection-id
                                                             :archived      archived?
                                                             :parameters    "[]"
                                                             :entity_id     (u/generate-nano-id)
                                                             :created_at    [:now]
                                                             :updated_at    [:now]}))
            insert-snippet! (fn [collection-id archived?]
                              (t2/insert-returning-pk! :native_query_snippet {:name          (str (random-uuid))
                                                                              :content       "1 = 1"
                                                                              :creator_id    user-id
                                                                              :collection_id collection-id
                                                                              :archived      archived?
                                                                              :entity_id     (u/generate-nano-id)
                                                                              :created_at    [:now]
                                                                              :updated_at    [:now]}))
            insert-timeline! (fn [collection-id archived?]
                               (t2/insert-returning-pk! :timeline {:name          "Timeline"
                                                                   :creator_id    user-id
                                                                   :collection_id collection-id
                                                                   :archived      archived?
                                                                   :icon          "star"
                                                                   :entity_id     (u/generate-nano-id)
                                                                   :created_at    [:now]
                                                                   :updated_at    [:now]}))
            rows          {:pulse    [(insert-pulse! live-id true) (insert-pulse! archived-id true) (insert-pulse! live-id false)]
                           :snippet  [(insert-snippet! live-id true) (insert-snippet! archived-id true) (insert-snippet! live-id false)]
                           :timeline [(insert-timeline! live-id true) (insert-timeline! archived-id true) (insert-timeline! live-id false)]}]
        (migrate!)
        (doseq [[table ids] [[:pulse (:pulse rows)] [:native_query_snippet (:snippet rows)] [:timeline (:timeline rows)]]]
          (testing (name table)
            (is (= [true false false]
                   (mapv #(t2/select-one-fn :archived_directly table :id %) ids)))))))))

(deftest ^:parallel drop-table-transform-id-test
  (impl/test-migrations ["nqeyec" "ks9hno"] [migrate!]
    (let [user-id    (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                          :last_name   "User"
                                                          :email       "user@example.com"
                                                          :entity_id   (u/generate-nano-id)
                                                          :password    "superstrong"
                                                          :date_joined [:now]})
          db-id      (t2/insert-returning-pk! :metabase_database {:name       "Transform Targets DB"
                                                                  :engine     "h2"
                                                                  :created_at [:now]
                                                                  :updated_at [:now]
                                                                  :details    "{}"})
          transform! (fn []
                       (t2/insert-returning-pk! :transform {:name        (mt/random-name)
                                                            :source      "{}"
                                                            :target      "{}"
                                                            :source_type "native"
                                                            :creator_id  user-id
                                                            :entity_id   (u/generate-nano-id)
                                                            :created_at  [:now]
                                                            :updated_at  [:now]}))
          table!     (fn [transform-id]
                       (t2/insert-returning-pk! :metabase_table {:active       true
                                                                 :db_id        db-id
                                                                 :name         (mt/random-name)
                                                                 :transform_id transform-id
                                                                 :created_at   [:now]
                                                                 :updated_at   [:now]}))
          target     (fn [transform-id]
                       (t2/select-one-fn :target_table_id :transform :id transform-id))
          unlinked   (transform!)
          linked     (transform!)
          no-table   (transform!)
          old-table  (table! linked)
          new-table  (table! linked)
          only-table (table! unlinked)
          plain      (table! nil)]
      (t2/update! :transform :id linked {:target_table_id new-table})
      (migrate!)
      (testing "transform without target table takes the table that named it"
        (is (= only-table (target unlinked))))
      (testing "transform with target table keeps it"
        (is (= new-table (target linked))))
      (testing "transform named by no table stays without target table"
        (is (nil? (target no-table))))
      (testing "column is gone"
        (is (not (contains? (t2/select-one :metabase_table :id only-table) :transform_id))))
      (testing "rollback restores column from target tables"
        (migrate! :down 64)
        (is (= {only-table unlinked, new-table linked, old-table nil, plain nil}
               (t2/select-pk->fn :transform_id :metabase_table :id [:in [only-table new-table old-table plain]])))))))

(deftest ^:parallel drop-table-collection-id-and-is-published-test
  (impl/test-migrations ["t5r8wm" "ks9hno"] [migrate!]
    (let [db-id         (t2/insert-returning-pk! :metabase_database {:name       "Published Tables DB"
                                                                     :engine     "h2"
                                                                     :created_at [:now]
                                                                     :updated_at [:now]
                                                                     :details    "{}"})
          collection-id (t2/insert-returning-pk! :collection {:name      "Data"
                                                              :slug      "data"
                                                              :location  "/"
                                                              :entity_id (u/generate-nano-id)})
          table!        (fn [values]
                          (t2/insert-returning-pk! :metabase_table (merge {:active     true
                                                                           :db_id      db-id
                                                                           :name       (mt/random-name)
                                                                           :created_at [:now]
                                                                           :updated_at [:now]}
                                                                          values)))
          settings!     (fn [table-id values]
                          (t2/insert! :metabase_table_user_settings (merge {:table_id   table-id
                                                                            :created_at [:now]
                                                                            :updated_at [:now]}
                                                                           values)))
          published     (table! {:is_published true, :collection_id collection-id})
          unpublished   (table! {})
          plain         (table! {})]
      (settings! published {:is_published true, :collection_id collection-id})
      (settings! unpublished {:is_published false})
      (migrate!)
      (testing "columns are gone"
        (is (not-any? #{:is_published :collection_id} (keys (t2/select-one :metabase_table :id published)))))
      (testing "settings keep publication"
        (is (= {published [true collection-id], unpublished [false nil]}
               (t2/select-fn->fn :table_id (juxt :is_published :collection_id) :metabase_table_user_settings
                                 :table_id [:in [published unpublished plain]]))))
      (testing "rollback restores columns from settings"
        (migrate! :down 64)
        (is (= {published [true collection-id], unpublished [false nil], plain [false nil]}
               (t2/select-pk->fn (juxt :is_published :collection_id) :metabase_table
                                 :id [:in [published unpublished plain]])))))))

(deftest ^:parallel backfill-table-data-layer-from-visibility-type-test
  (impl/test-migrations ["i1e0dd" "b9k3yf"] [migrate!]
    (let [db-id  (t2/insert-returning-pk! :metabase_database {:name       "Data Layer DB"
                                                              :engine     "h2"
                                                              :created_at [:now]
                                                              :updated_at [:now]
                                                              :details    "{}"})
          table! (fn [values]
                   (t2/insert-returning-pk! :metabase_table (merge {:active     true
                                                                    :db_id      db-id
                                                                    :name       (mt/random-name)
                                                                    :created_at [:now]
                                                                    :updated_at [:now]}
                                                                   values)))
          rows   {(table! {:visibility_type "cruft" :data_layer "internal"})    "hidden"
                  (table! {:visibility_type "technical" :data_layer "final"})   "hidden"
                  (table! {:visibility_type "hidden" :data_layer nil})          "hidden"
                  (table! {:visibility_type "hidden" :data_layer "hidden"})     "hidden"
                  (table! {:visibility_type nil :data_layer "hidden"})          "internal"
                  (table! {:visibility_type nil :data_layer nil})               "internal"
                  (table! {:visibility_type nil :data_layer "internal"})        "internal"
                  (table! {:visibility_type nil :data_layer "final"})           "final"}]
      (migrate!)
      (is (= rows
             (t2/select-pk->fn :data_layer :metabase_table :id [:in (keys rows)])))
      (testing "new row without data_layer gets internal"
        (is (= "internal"
               (t2/select-one-fn :data_layer :metabase_table :id (table! {})))))
      (testing "null data_layer is rejected"
        (is (thrown? Exception (table! {:data_layer nil})))))))

(deftest ^:parallel drop-table-visibility-type-test
  (impl/test-migrations ["h5v2kc" "e7g5ua"] [migrate!]
    (let [db-id     (t2/insert-returning-pk! :metabase_database {:name       "Visibility DB"
                                                                 :engine     "h2"
                                                                 :created_at [:now]
                                                                 :updated_at [:now]
                                                                 :details    "{}"})
          table!    (fn [values]
                      (t2/insert-returning-pk! :metabase_table (merge {:active     true
                                                                       :db_id      db-id
                                                                       :name       (mt/random-name)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]}
                                                                      values)))
          settings! (fn [table-id values]
                      (t2/insert! :metabase_table_user_settings (merge {:table_id   table-id
                                                                        :created_at [:now]
                                                                        :updated_at [:now]}
                                                                       values)))
          hidden    (table! {:visibility_type "hidden" :data_layer "hidden"})
          visible   (table! {:data_layer "final"})
          user-only (table! {:visibility_type "hidden" :data_layer "hidden"})]
      (settings! hidden {:visibility_type "hidden" :visibility_type_set true :data_layer "hidden" :data_layer_set true})
      (settings! user-only {:visibility_type "hidden" :visibility_type_set true})
      (migrate!)
      (testing "columns are gone"
        (is (not (contains? (t2/select-one :metabase_table :id hidden) :visibility_type)))
        (is (not-any? #{:visibility_type :visibility_type_set}
                      (keys (t2/select-one :metabase_table_user_settings :table_id hidden)))))
      (testing "setting of visibility_type alone becomes setting of data_layer"
        (is (= {hidden ["hidden" true], user-only ["hidden" true]}
               (t2/select-fn->fn :table_id (juxt :data_layer :data_layer_set) :metabase_table_user_settings
                                 :table_id [:in [hidden user-only]]))))
      (testing "usage analytics view keeps visibility_type"
        (is (= {hidden "hidden", visible nil}
               (t2/select-fn->fn :entity_id :visibility_type :v_tables :entity_id [:in [hidden visible]]))))
      (testing "rollback restores columns from data_layer"
        (migrate! :down 64)
        (is (= {hidden "hidden", visible nil, user-only "hidden"}
               (t2/select-pk->fn :visibility_type :metabase_table :id [:in [hidden visible user-only]])))
        (is (= {hidden ["hidden" true], user-only ["hidden" true]}
               (t2/select-fn->fn :table_id (juxt :visibility_type :visibility_type_set) :metabase_table_user_settings
                                 :table_id [:in [hidden user-only]])))))))

(deftest ^:parallel drop-table-visibility-type-keeps-hidden-table-whose-user-set-both-columns-test
  (impl/test-migrations ["h5v2kc" "e7g5ua"] [migrate!]
    (let [db-id    (t2/insert-returning-pk! :metabase_database {:name       "Visibility DB"
                                                                :engine     "h2"
                                                                :created_at [:now]
                                                                :updated_at [:now]
                                                                :details    "{}"})
          table-id (t2/insert-returning-pk! :metabase_table {:active          true
                                                             :db_id           db-id
                                                             :name            (mt/random-name)
                                                             :visibility_type "hidden"
                                                             :data_layer      "hidden"
                                                             :created_at      [:now]
                                                             :updated_at      [:now]})]
      (t2/insert! :metabase_table_user_settings {:table_id            table-id
                                                 :visibility_type     "hidden"
                                                 :visibility_type_set true
                                                 :data_layer          "final"
                                                 :data_layer_set      true
                                                 :created_at          [:now]
                                                 :updated_at          [:now]})
      (migrate!)
      (testing "user setting of hidden visibility_type wins over user-set data_layer"
        (is (= ["hidden" true]
               (t2/select-one-fn (juxt :data_layer :data_layer_set) :metabase_table_user_settings
                                 :table_id table-id))))
      (testing "worktree view shows table as hidden"
        (is (= "hidden"
               (t2/select-one-fn :data_layer :v_worktree_table :worktree_id 1 :id table-id)))))))

(deftest ^:parallel drop-table-visibility-type-keeps-table-data-layer-when-user-forced-visible-test
  (impl/test-migrations ["h5v2kc" "e7g5ua"] [migrate!]
    (let [db-id    (t2/insert-returning-pk! :metabase_database {:name       "Visibility DB"
                                                                :engine     "h2"
                                                                :created_at [:now]
                                                                :updated_at [:now]
                                                                :details    "{}"})
          table-id (t2/insert-returning-pk! :metabase_table {:active     true
                                                             :db_id      db-id
                                                             :name       (mt/random-name)
                                                             :data_layer "final"
                                                             :created_at [:now]
                                                             :updated_at [:now]})]
      (t2/insert! :metabase_table_user_settings {:table_id            table-id
                                                 :visibility_type_set true
                                                 :created_at          [:now]
                                                 :updated_at          [:now]})
      (migrate!)
      (testing "user setting of visible records data_layer of table"
        (is (= ["final" true]
               (t2/select-one-fn (juxt :data_layer :data_layer_set) :metabase_table_user_settings
                                 :table_id table-id))))
      (testing "worktree view shows data_layer of table"
        (is (= "final"
               (t2/select-one-fn :data_layer :v_worktree_table :worktree_id 1 :id table-id)))))))

(deftest ^:parallel retire-authoritative-data-authority-test
  (impl/test-migrations ["dsgsuy" "m6suhc"] [migrate!]
    (let [db-id     (t2/insert-returning-pk! :metabase_database {:name       "Data Authority DB"
                                                                 :engine     "h2"
                                                                 :created_at [:now]
                                                                 :updated_at [:now]
                                                                 :details    "{}"})
          table!    (fn [values]
                      (t2/insert-returning-pk! :metabase_table (merge {:active     true
                                                                       :db_id      db-id
                                                                       :name       (mt/random-name)
                                                                       :created_at [:now]
                                                                       :updated_at [:now]}
                                                                      values)))
          settings! (fn [table-id values]
                      (t2/insert! :metabase_table_user_settings (merge {:table_id   table-id
                                                                        :created_at [:now]
                                                                        :updated_at [:now]}
                                                                       values)))
          upload    (table! {:is_upload true :data_authority "authoritative"})
          admin-set (table! {:data_authority "authoritative"})
          computed  (table! {:data_authority "computed"})
          ingested  (table! {:data_authority "ingested"})
          plain     (table! {:data_authority "unconfigured"})
          ids       [upload admin-set computed ingested plain]]
      (settings! upload {:data_authority "authoritative"})
      (settings! admin-set {:data_authority "authoritative"})
      (settings! computed {:data_authority "computed"})
      (migrate!)
      (testing "authoritative uploads become ingested, other authoritative tables unconfigured, the rest keep theirs"
        (is (= {upload    "ingested"
                admin-set "unconfigured"
                computed  "computed"
                ingested  "ingested"
                plain     "unconfigured"}
               (t2/select-pk->fn :data_authority :metabase_table :id [:in ids]))))
      (testing "the retired value in settings is cleared, as not set by a user, and other values are kept"
        (is (= {upload nil, admin-set nil, computed "computed"}
               (t2/select-fn->fn :table_id :data_authority :metabase_table_user_settings :table_id [:in ids])))))))

(deftest ^:parallel default-worktree-gets-id-1-when-database-starts-ids-elsewhere-test
  (impl/test-migrations ["l9dowg" "qk7d1w"] [migrate!]
    (t2/query [(if (= (mdb/db-type) :mysql)
                 "ALTER TABLE remote_sync_worktree AUTO_INCREMENT = 5"
                 "ALTER TABLE remote_sync_worktree ALTER COLUMN id RESTART WITH 5")])
    (migrate!)
    (testing "default worktree has id every worktree_id column defaults to"
      (is (= #{1} (t2/select-fn-set :id :remote_sync_worktree :is_default true))))
    (testing "next worktree gets new id"
      (is (< 1 (t2/insert-returning-pk! :remote_sync_worktree {:branch "feature" :is_default false}))))))

(deftest ^:parallel metabot-message-prompt-fingerprint-columns-test
  (testing "kxr5bg to q7d2fz: metabot_message gains four nullable prompt fingerprint columns"
    (impl/test-migrations ["kxr5bg" "q7d2fz"] [migrate!]
      (let [user-id         (t2/insert-returning-pk! :core_user {:first_name    "Prompt"
                                                                 :last_name     "Fingerprint"
                                                                 :email         "prompt-fingerprint@test.com"
                                                                 :date_joined   [:now]
                                                                 :password      "password"
                                                                 :password_salt "salt"
                                                                 :entity_id     (u/generate-nano-id)})
            conversation-id (str (random-uuid))
            _               (t2/insert! :metabot_conversation {:id conversation-id :user_id user-id})
            message-id      (t2/insert-returning-pk! :metabot_message {:conversation_id conversation-id
                                                                       :created_at      [:now]
                                                                       :profile_id      "internal"
                                                                       :role            "assistant"
                                                                       :data            "[]"
                                                                       :total_tokens    0
                                                                       :data_version    2
                                                                       :finished        true})
            columns         [:prompt_template :prompt_template_hash :custom_instructions_hash :tools_hash]
            ;; Read whole rows: naming a column in the query would make the pre-migration read a SQL error.
            message         #(t2/select-one :metabot_message :id message-id)]
        (is (not-any? #(contains? (message) %) columns))
        (migrate!)
        (testing "a row from before the migration holds NULL in all four columns and still loads"
          (is (every? #(contains? (message) %) columns))
          (is (every? nil? (map (message) columns)))
          (is (true? (:finished (message)))))
        (testing "the columns store a template name and three SHA-256 hex strings"
          (let [values {:prompt_template          "natural-language-querying-fallback.selmer"
                        :prompt_template_hash     (apply str (repeat 64 "a"))
                        :custom_instructions_hash (apply str (repeat 64 "b"))
                        :tools_hash               (apply str (repeat 64 "c"))}]
            (t2/update! :metabot_message :id message-id values)
            (is (= values (select-keys (message) columns)))))
        (testing "rolling back drops the columns and keeps the row"
          (migrate! :down 64)
          (is (not-any? #(contains? (message) %) columns))
          (is (true? (:finished (message)))))))))

(deftest ^:parallel metabot-prompt-snapshot-test
  (testing "ps4n01 to ps4n06: metabot_prompt_snapshot, and metabot_message.system_prompt_hash with its indexes"
    (impl/test-migrations ["ps4n01" "ps4n06"] [migrate!]
      (let [user-id         (t2/insert-returning-pk! :core_user {:first_name    "Prompt"
                                                                 :last_name     "Snapshot"
                                                                 :email         "prompt-snapshot@test.com"
                                                                 :date_joined   [:now]
                                                                 :password      "password"
                                                                 :password_salt "salt"
                                                                 :entity_id     (u/generate-nano-id)})
            conversation-id (str (random-uuid))
            _               (t2/insert! :metabot_conversation {:id conversation-id :user_id user-id})
            message-id      (t2/insert-returning-pk! :metabot_message {:conversation_id conversation-id
                                                                       :created_at      [:now]
                                                                       :profile_id      "internal"
                                                                       :role            "assistant"
                                                                       :data            "[]"
                                                                       :total_tokens    0
                                                                       :data_version    2
                                                                       :finished        true
                                                                       :tools_hash      (apply str (repeat 64 "c"))})
            ;; Read whole rows: naming the column in the query would make the pre-migration read a SQL error.
            message         #(t2/select-one :metabot_message :id message-id)
            snapshot        (fn [kind hash column text]
                              {:kind kind :hash hash column text :created_at [:now]})
            hash-a          (apply str (repeat 64 "a"))]
        (is (not (contains? (message) :system_prompt_hash)))
        (migrate!)
        (testing "a message from before the migration holds NULL in system_prompt_hash and still loads"
          (is (contains? (message) :system_prompt_hash))
          (is (nil? (:system_prompt_hash (message))))
          (is (= (apply str (repeat 64 "c")) (:tools_hash (message)))))
        (testing "the table stores a long plain text, and a text in the encrypted column"
          (let [long-text (apply str (repeat 100000 "p"))]
            (t2/insert! :metabot_prompt_snapshot (snapshot "system_prompt" hash-a :content long-text))
            (t2/insert! :metabot_prompt_snapshot (snapshot "custom_instructions" hash-a :encrypted_content "secret"))
            (is (= long-text
                   (t2/select-one-fn :content :metabot_prompt_snapshot :kind "system_prompt" :hash hash-a)))
            (is (=? {:content nil :encrypted_content "secret"}
                    (t2/select-one :metabot_prompt_snapshot :kind "custom_instructions" :hash hash-a)))))
        (testing "a kind and a hash name one row"
          (is (thrown? Exception
                       (t2/insert! :metabot_prompt_snapshot (snapshot "system_prompt" hash-a :content "other"))))
          (is (= 2 (t2/count :metabot_prompt_snapshot))))
        (testing "the message stores the hash"
          (t2/update! :metabot_message :id message-id {:system_prompt_hash hash-a})
          (is (= hash-a (:system_prompt_hash (message)))))
        (testing "rolling back drops the table, the column and the indexes, and keeps the message"
          (migrate! :down 64)
          (is (thrown? Exception (t2/count :metabot_prompt_snapshot)))
          (is (not (contains? (message) :system_prompt_hash)))
          (is (true? (:finished (message)))))))))

(deftest ^:parallel usage-analytics-blanks-stand-in-email-test
  (impl/test-migrations ["lgpyhk"] [migrate!]
    (let [user!  (fn [user-type]
                   (t2/insert-returning-pk! :core_user {:first_name    "Usage"
                                                        :last_name     "Analytics"
                                                        :email         (str (mt/random-name) "@test.com")
                                                        :type          user-type
                                                        :entity_id     (u/generate-nano-id)
                                                        :date_joined   [:now]
                                                        :password      "password"
                                                        :password_salt "salt"}))
          person   (user! "personal")
          api-key  (user! "api-key")
          stand-in (user! "permission-preview")
          email    (fn [user-id] (t2/select-one-fn :email :v_users :user_id user-id))]
      (testing "before, v_users shows a stand-in's email"
        (is (some? (email stand-in))))
      (migrate!)
      (testing "a stand-in's email is blank, as an API key user's is, and a person's shows"
        (is (nil? (email stand-in)))
        (is (nil? (email api-key)))
        (is (= (t2/select-one-fn :email :core_user :id person) (email person)))))))

(deftest ^:parallel usage-analytics-blanks-recipient-external-test
  (impl/test-migrations ["sseug4" "hoc2fg"] [migrate!]
    (let [user-id         (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                               :last_name   "User"
                                                               :email       "user@example.com"
                                                               :entity_id   (u/generate-nano-id)
                                                               :date_joined [:now]
                                                               :password    "password"})
          pulse-id        (t2/insert-returning-pk! :pulse {:name       "Subscription"
                                                           :entity_id  (u/generate-nano-id)
                                                           :creator_id user-id
                                                           :parameters "[]"
                                                           :created_at [:now]
                                                           :updated_at [:now]})
          _               (t2/insert! :pulse_channel {:pulse_id      pulse-id
                                                      :entity_id     (u/generate-nano-id)
                                                      :channel_type  "email"
                                                      :details       (json/encode {:emails ["user@example.com"]})
                                                      :schedule_type "daily"
                                                      :schedule_hour 8
                                                      :created_at    [:now]
                                                      :updated_at    [:now]})
          notification-id (t2/insert-returning-pk! :notification
                                                   {:payload_type "notification/card"
                                                    :payload_id   (t2/insert-returning-pk! :notification_card
                                                                                           {:send_condition "has_result"})
                                                    :creator_id   user-id
                                                    :active       true
                                                    :created_at   [:now]
                                                    :updated_at   [:now]})
          _               (t2/insert! :notification_subscription {:notification_id notification-id
                                                                  :type            "notification-subscription/cron"
                                                                  :cron_schedule   "0 0 8 * * ? *"
                                                                  :created_at      [:now]})
          handler-id      (t2/insert-returning-pk! :notification_handler {:notification_id notification-id
                                                                          :channel_type    "channel/email"})
          _               (t2/insert! :notification_recipient [{:notification_handler_id handler-id
                                                                :type                    "notification-recipient/user"
                                                                :user_id                 user-id}
                                                               {:notification_handler_id handler-id
                                                                :type                    "notification-recipient/raw-value"
                                                                :details                 (json/encode {:value "user@example.com"})}])
          subscription    #(t2/select-one :v_subscriptions :entity_id pulse-id)
          alert           #(t2/select-one :v_alerts :entity_id notification-id)]
      (testing "before, the views show the stored recipient details"
        (is (some? (:recipient_external (subscription))))
        (is (some? (:recipient_external (alert)))))
      (migrate!)
      (testing "the views leave recipient details blank and keep the other recipient columns"
        (is (=? {:recipient_type "email" :recipient_external nil} (subscription)))
        (is (=? {:recipient_type "channel/email" :recipients "user@example.com" :recipient_external nil} (alert))))
      (testing "rolling back shows the stored recipient details again"
        (migrate! :down 64)
        (is (some? (:recipient_external (subscription))))
        (is (some? (:recipient_external (alert))))))))

(deftest collapsed-migration-checksums-rollback-test
  (impl/test-migrations "csmr6k" [migrate!]
    (let [changelog (liquibase/changelog-table-name (mdb/data-source))
          checksum #(t2/select-one-fn :md5sum changelog :id %)
          rewritten (checksum "w3nb6y")
          unchanged (checksum "k4zf7x")
          boundary (with-open [conn (.getConnection (mdb/data-source))]
                     (liquibase/with-liquibase [liquibase conn]
                       (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
      (is (some? rewritten))
      (is (some? unchanged))
      (migrate!)
      (testing "the upgrade preserves existing checksums"
        (is (= rewritten (checksum "w3nb6y"))))
      (with-open [conn (.getConnection (mdb/data-source))]
        (liquibase/with-liquibase [liquibase conn]
          (rollback/rollback-to-deployment! conn liquibase boundary)))
      (testing "rollback lets older builds recalculate rewritten checksums and preserves unrelated ones"
        (is (nil? (checksum "w3nb6y")))
        (is (= unchanged (checksum "k4zf7x")))))))

(defn- insert-w29onf-fixture!
  "Insert, by table name, what the tests of w29onf convert: a Database with ORDERS and PEOPLE and a foreign key from
  ORDERS to PEOPLE. Returns a map: `:dimensions` and `:mappings`, the fixture's dimension list as the old columns hold
  it; `:created-at`, a Field id; and `:insert-metric!`, a function of `card-schema` and an optional map `more` that
  inserts a Metric on ORDERS with that `card_schema`, the fixture's list, and the columns of `more`, which win. The
  JSON that the migration reads is written by hand: the app DB of a migration test has no tables of the test data, so
  Lib cannot build the query."
  []
  (let [user-id       (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                           :last_name   "User"
                                                           :email       "user@example.com"
                                                           :password    "superstrong"
                                                           :entity_id   (u/generate-nano-id)
                                                           :date_joined [:now]})
        db-id         (t2/insert-returning-pk! :metabase_database {:name       "db"
                                                                   :engine     "postgres"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
        insert-table! (fn [table-name]
                        (t2/insert-returning-pk! :metabase_table {:active     true
                                                                  :db_id      db-id
                                                                  :name       table-name
                                                                  :created_at [:now]
                                                                  :updated_at [:now]}))
        insert-field! (fn [table-id field-name base-type & [more]]
                        (t2/insert-returning-pk! :metabase_field (merge {:table_id      table-id
                                                                         :name          field-name
                                                                         :active        true
                                                                         :base_type     base-type
                                                                         :database_type "TEXT"
                                                                         :created_at    [:now]
                                                                         :updated_at    [:now]}
                                                                        more)))
        orders-id     (insert-table! "ORDERS")
        people-id     (insert-table! "PEOPLE")
        created-at    (insert-field! orders-id "CREATED_AT" "type/DateTime")
        people-pk     (insert-field! people-id "ID" "type/Integer" {:semantic_type "type/PK"})
        user-fk       (insert-field! orders-id "USER_ID" "type/Integer" {:semantic_type      "type/FK"
                                                                         :fk_target_field_id people-pk})
        email         (insert-field! people-id "EMAIL" "type/Text")
        dimensions    [{:id             "00000000-0000-0000-0000-000000000001"
                        :name           "CREATED_AT"
                        :display-name   "Created At"
                        :effective-type "type/DateTime"
                        :status         "status/active"
                        :group          {:id "g1", :type "main", :display-name "Orders"}}
                       {:id             "00000000-0000-0000-0000-000000000002"
                        :name           "EMAIL"
                        :display-name   "Email"
                        :description    "Where to write"
                        :effective-type "type/Text"
                        :status         "status/active"
                        :group          {:id "g2", :type "connection", :display-name "User"}}]
        mappings      [{:type "table", :dimension-id "00000000-0000-0000-0000-000000000001"
                        :target ["field" {"lib/uuid" "u1"} created-at]}
                       {:type "table", :dimension-id "00000000-0000-0000-0000-000000000002"
                        :target ["field" {"lib/uuid" "u2", "source-field" user-fk} email]}]
        query         {"lib/type" "mbql/query"
                       "database" db-id
                       "stages"   [{"lib/type"     "mbql.stage/mbql"
                                    "source-table" orders-id
                                    "aggregation"  [["count" {"lib/uuid" "u3"}]]
                                    "breakout"     [["field" {"lib/uuid" "u4", "temporal-unit" "month"} created-at]]}]}]
    {:dimensions     dimensions
     :mappings       mappings
     :created-at     created-at
     :insert-metric! (fn [card-schema & [more]]
                       (t2/insert-returning-pk! :report_card (merge {:name                   "Metric"
                                                                     :type                   "metric"
                                                                     :card_schema            card-schema
                                                                     :entity_id              (u/generate-nano-id)
                                                                     :display                "scalar"
                                                                     :dataset_query          (json/encode query)
                                                                     :dimensions             (json/encode dimensions)
                                                                     :dimension_mappings     (json/encode mappings)
                                                                     :visualization_settings "{}"
                                                                     :creator_id             user-id
                                                                     :database_id            db-id
                                                                     :table_id               orders-id
                                                                     :created_at             [:now]
                                                                     :updated_at             [:now]}
                                                                    more)))}))

(defn- w29onf-stored
  "The old columns of the `report_card` row with `card-id`, and its curated list, decoded."
  [card-id]
  (-> (t2/select-one [:report_card :dimensions :dimension_mappings :curated_dimensions] :id card-id)
      (update :curated_dimensions json/decode+kw)))

(deftest convert-metric-dimensions-to-curated-dimensions-test
  (testing "w29onf converts a Metric's dimension list in the old columns to curated_dimensions, one batch after
            another, and leaves the old columns"
    (impl/test-migrations ["w29onf" "w29onf"] [migrate!]
      (let [{:keys [dimensions mappings insert-metric!]} (insert-w29onf-fixture!)
            current-id (insert-metric! 24)
            old-id     (insert-metric! 23)
            curated    [{:id "kept", :name "EMAIL", :column "EMAIL"}]
            curated-id (insert-metric! 24 {:curated_dimensions (json/encode curated)})
            stored     w29onf-stored]
        ;; One row to a batch, so that each batch starts after the last row of the one before.
        (with-redefs-fn {#'curated-dimensions/batch-size 1} migrate!)
        (testing "a list at card_schema 24 converts entry for entry, and the old columns keep it"
          (is (= {:dimensions         (json/encode dimensions)
                  :dimension_mappings (json/encode mappings)
                  :curated_dimensions [{:id           "00000000-0000-0000-0000-000000000001"
                                        :name         "CREATED_AT"
                                        :column       "CREATED_AT"
                                        :display-name "Created At"}
                                       {:id           "00000000-0000-0000-0000-000000000002"
                                        :name         "EMAIL"
                                        :column       "EMAIL"
                                        :fk           "USER_ID"
                                        :display-name "Email"
                                        :description  "Where to write"}]}
                 (stored current-id))))
        (testing "a list below card_schema 24 gets the fixes of that upgrade"
          (is (=? {:curated_dimensions [{:column                "CREATED_AT"
                                         :default               true
                                         :default-temporal-unit "month"}
                                        {:column       "EMAIL"
                                         :display-name "User - Email"}]}
                  (stored old-id))))
        (testing "a row that already holds a curated list keeps it, and its old columns"
          (is (= {:dimensions         (json/encode dimensions)
                  :dimension_mappings (json/encode mappings)
                  :curated_dimensions curated}
                 (stored curated-id))))
        (testing "running it again changes nothing"
          (let [before (mapv stored [current-id old-id curated-id])]
            (curated-dimensions/migrate-up!)
            (is (= before (mapv stored [current-id old-id curated-id])))))))))

(deftest convert-metric-dimensions-rows-it-cannot-convert-test
  (testing "w29onf leaves SQL NULL, not the JSON `null`, in a row it cannot convert, logs its Card id, and converts the
            other rows of its batch"
    (impl/test-migrations ["w29onf" "w29onf"] [migrate!]
      (let [{:keys [dimensions insert-metric!]} (insert-w29onf-fixture!)
            good-id (insert-metric! 24)
            bad-id  (insert-metric! 24 {:dimensions "not JSON"})]
        (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.curated-dimensions :warn]]
          (migrate!)
          (is (some #(re-find (re-pattern (str "\\bCard " bad-id "\\b")) (str (:message %))) (messages))))
        (is (nil? (:curated_dimensions (t2/select-one [:report_card :curated_dimensions] :id bad-id))))
        (is (= (mapv :id dimensions) (mapv :id (:curated_dimensions (w29onf-stored good-id)))))))))

(deftest convert-metric-dimensions-field-id-above-integer-range-test
  (testing "w29onf is not stopped by a mapping target whose Field id is above the INTEGER range, and converts the other
            row of its batch"
    (impl/test-migrations ["w29onf" "w29onf"] [_migrate!]
      (let [{:keys [dimensions mappings insert-metric!]} (insert-w29onf-fixture!)
            good-id (insert-metric! 24)
            bad-id  (insert-metric! 24)
            migrate-with-field-id! (fn [field-id]
                                     (t2/update! :report_card :id [:in [good-id bad-id]] {:curated_dimensions nil})
                                     (t2/update! :report_card :id bad-id
                                                 {:dimension_mappings (json/encode
                                                                       (assoc-in mappings [0 :target 2] field-id))})
                                     (try
                                       (curated-dimensions/migrate-up!)
                                       :returned
                                       (catch Exception e
                                         (ex-message e))))]
        (testing "control: the largest INTEGER"
          (is (= :returned (migrate-with-field-id! Integer/MAX_VALUE)))
          (is (= (mapv :id dimensions) (mapv :id (:curated_dimensions (w29onf-stored good-id))))))
        (testing "one above the largest INTEGER"
          (is (= :returned (migrate-with-field-id! (inc (long Integer/MAX_VALUE)))))
          (is (= (mapv :id dimensions) (mapv :id (:curated_dimensions (w29onf-stored good-id))))))))))

(deftest rename-report-card-dimension-columns-for-downgrade-test
  (testing "pbtzi0..rq7d2k rename dimensions, dimension_mappings and card_schema with their values, and the rollback
            renames them back"
    (impl/test-migrations ["pbtzi0" "rq7d2k"] [migrate!]
      (let [user-id  (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                          :last_name   "User"
                                                          :email       "user@example.com"
                                                          :password    "superstrong"
                                                          :entity_id   (u/generate-nano-id)
                                                          :date_joined [:now]})
            db-id    (t2/insert-returning-pk! :metabase_database {:name       "db"
                                                                  :engine     "postgres"
                                                                  :created_at [:now]
                                                                  :updated_at [:now]
                                                                  :details    "{}"})
            card     (fn [more]
                       (merge {:name                   "Metric"
                               :type                   "metric"
                               :entity_id              (u/generate-nano-id)
                               :display                "scalar"
                               :dataset_query          "{}"
                               :visualization_settings "{}"
                               :creator_id             user-id
                               :database_id            db-id
                               :created_at             [:now]
                               :updated_at             [:now]}
                              more))
            stored   (fn [card-id columns]
                       (t2/select-one (into [:report_card] columns) :id card-id))
            old-id   (t2/insert-returning-pk! :report_card (card {:card_schema        22
                                                                  :dimensions         "[{\"id\":\"d1\"}]"
                                                                  :dimension_mappings "[{\"dimension-id\":\"d1\"}]"}))
            boundary (with-open [conn (.getConnection (mdb/data-source))]
                       (liquibase/with-liquibase [liquibase conn]
                         (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (migrate!)
        (testing "the renamed columns keep their values"
          (is (= {:dimensions_for_downgrade         "[{\"id\":\"d1\"}]"
                  :dimension_mappings_for_downgrade "[{\"dimension-id\":\"d1\"}]"
                  :card_schema_for_downgrade        22}
                 (stored old-id [:dimensions_for_downgrade :dimension_mappings_for_downgrade
                                 :card_schema_for_downgrade]))))
        (testing "the old names are gone"
          (is (not-any? #{:dimensions :dimension_mappings :card_schema}
                        (keys (t2/select-one :report_card :id old-id)))))
        (let [new-id (t2/insert-returning-pk! :report_card (card {}))]
          (testing "a Card created after the rename gets card_schema 24 and no list"
            (is (= {:dimensions_for_downgrade         nil
                    :dimension_mappings_for_downgrade nil
                    :card_schema_for_downgrade        24}
                   (stored new-id [:dimensions_for_downgrade :dimension_mappings_for_downgrade
                                   :card_schema_for_downgrade]))))
          (testing "card_schema_for_downgrade is still NOT NULL"
            (is (thrown? Exception (t2/insert! :report_card (card {:card_schema_for_downgrade nil})))))
          (testing "the rollback renames the columns back with their values"
            (with-open [conn (.getConnection (mdb/data-source))]
              (liquibase/with-liquibase [liquibase conn]
                (rollback/rollback-to-deployment! conn liquibase boundary)))
            (is (= {:dimensions         "[{\"id\":\"d1\"}]"
                    :dimension_mappings "[{\"dimension-id\":\"d1\"}]"
                    :card_schema        22}
                   (stored old-id [:dimensions :dimension_mappings :card_schema])))
            (is (= 24 (:card_schema (stored new-id [:card_schema])))))
          (testing "the rollback restores the default of card_schema, 20, and its NOT NULL"
            (is (= 20 (:card_schema (stored (t2/insert-returning-pk! :report_card (card {})) [:card_schema]))))
            (is (thrown? Exception (t2/insert! :report_card (card {:card_schema nil}))))))))))

(deftest rename-measure-dimension-columns-for-downgrade-test
  (testing "hv7qe3 and nd4xk9 rename dimensions and dimension_mappings with their values, and the rollback renames them
            back"
    (impl/test-migrations ["hv7qe3" "nd4xk9"] [migrate!]
      (let [user-id    (t2/insert-returning-pk! :core_user {:first_name  "Test"
                                                            :last_name   "User"
                                                            :email       "user@example.com"
                                                            :password    "superstrong"
                                                            :entity_id   (u/generate-nano-id)
                                                            :date_joined [:now]})
            db-id      (t2/insert-returning-pk! :metabase_database {:name       "db"
                                                                    :engine     "postgres"
                                                                    :created_at [:now]
                                                                    :updated_at [:now]
                                                                    :details    "{}"})
            table-id   (t2/insert-returning-pk! :metabase_table {:db_id      db-id
                                                                 :name       "t"
                                                                 :active     true
                                                                 :created_at [:now]
                                                                 :updated_at [:now]})
            measure-id (t2/insert-returning-pk! :measure {:name               "Measure"
                                                          :entity_id          (u/generate-nano-id)
                                                          :creator_id         user-id
                                                          :table_id           table-id
                                                          :definition         "{}"
                                                          :dimensions         "[1]"
                                                          :dimension_mappings "[2]"
                                                          :created_at         [:now]
                                                          :updated_at         [:now]})
            stored     #(select-keys (t2/select-one :measure :id measure-id)
                                     [:dimensions :dimension_mappings
                                      :dimensions_for_downgrade :dimension_mappings_for_downgrade])
            boundary   (with-open [conn (.getConnection (mdb/data-source))]
                         (liquibase/with-liquibase [liquibase conn]
                           (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (migrate!)
        (is (= {:dimensions_for_downgrade "[1]", :dimension_mappings_for_downgrade "[2]"} (stored)))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (is (= {:dimensions "[1]", :dimension_mappings "[2]"} (stored)))))))

(deftest rename-remote-sync-object-for-downgrade-test
  (testing "idq4ap : rollback gives back the rows of remote_sync_object"
    (impl/test-migrations ["idq4ap" "c5vx8n"] [migrate!]
      (let [id (insert-legacy-collection-rso! 1 "synced")]
        (migrate!)
        (is (= "synced" (t2/select-one-fn :status :remote_sync_object_for_downgrade :id id)))
        (migrate! :down 64)
        (is (= "synced" (t2/select-one-fn :status :remote_sync_object :id id))))))
  (testing "idq4ap : rollback creates remote_sync_object empty where an earlier v66 release dropped it"
    (impl/test-migrations ["idq4ap" "c5vx8n"] [migrate!]
      (migrate!)
      (t2/query "DROP TABLE remote_sync_object_for_downgrade")
      (migrate! :down 64)
      (is (= 0 (t2/count :remote_sync_object))))))

(deftest ^:parallel search-index-metadata-worktree-rollback-test
  (testing "zf2n8u..jbdmt2: the rollback deletes the other worktrees' index metadata before it restores the old key"
    (impl/test-migrations ["zf2n8u" "jbdmt2"] [migrate!]
      (let [boundary    (with-open [conn (.getConnection (mdb/data-source))]
                          (liquibase/with-liquibase [liquibase conn]
                            (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
            _           (migrate!)
            worktree-id (t2/insert-returning-pk! :remote_sync_worktree {:branch "search-rollback-test"})
            index-row   (fn [index-name]
                          {:engine     "appdb"
                           :version    "rollback-test"
                           :lang_code  "en"
                           :status     "active"
                           :index_name index-name})]
        ;; one active index per worktree for the same engine, version and locale, which the old key does not allow
        (t2/insert! :search_index_metadata (assoc (index-row "search_index__main") :worktree_id 1))
        (t2/insert! :search_index_metadata (assoc (index-row "search_index__worktree") :worktree_id worktree-id))
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (testing "only the default worktree's index metadata stays"
          (is (= #{"search_index__main"}
                 (t2/select-fn-set :index_name :search_index_metadata :version "rollback-test"))))
        (testing "the old key allows one active index per engine, version and locale again"
          (is (thrown? Exception
                       (t2/insert! :search_index_metadata (index-row "search_index__second")))))
        (testing "the old key covers each of engine, version, locale and status, so a change to any one is allowed"
          (doseq [[column value] {:engine "semantic", :version "rollback-test-2", :lang_code "fr", :status "pending"}]
            (is (some? (t2/insert! :search_index_metadata
                                   (assoc (index-row (str "search_index__" (name column))) column value)))
                (str "a row that differs only in " (name column)))))))))

(deftest worktree-view-flags-test
  (testing "f5e0ld and ajv6hr: a worktree reads show_in_getting_started and json_unfolding as stored or as it set them,
            and the rollback brings back the views that read both as true on MySQL and MariaDB"
    (impl/test-migrations ["f5e0ld" "ajv6hr"] [migrate!]
      (let [mysql?    (= :mysql (mdb/db-type))
            db-id     (t2/insert-returning-pk! :metabase_database {:name       "Flags DB"
                                                                   :engine     "h2"
                                                                   :created_at [:now]
                                                                   :updated_at [:now]
                                                                   :details    "{}"})
            ;; [stored flag, flag the worktree set or nil], for false, true, true over false and false over true
            cases     [[false nil] [true nil] [false true] [true false]]
            table-ids (vec (for [[stored set-flag] cases
                                 :let [table-id (t2/insert-returning-pk! :metabase_table
                                                                         {:db_id                   db-id
                                                                          :name                    (mt/random-name)
                                                                          :active                  true
                                                                          :show_in_getting_started stored
                                                                          :created_at              [:now]
                                                                          :updated_at              [:now]})]]
                             (do (when (some? set-flag)
                                   (t2/insert! :metabase_table_user_settings {:table_id                table-id
                                                                              :worktree_id             1
                                                                              :show_in_getting_started set-flag
                                                                              :created_at              [:now]
                                                                              :updated_at              [:now]}))
                                 table-id)))
            field-ids (vec (for [[stored set-flag] cases
                                 :let [field-id (t2/insert-returning-pk! :metabase_field
                                                                         {:table_id       (first table-ids)
                                                                          :name           (mt/random-name)
                                                                          :base_type      "type/Text"
                                                                          :database_type  "TEXT"
                                                                          :json_unfolding stored
                                                                          :created_at     [:now]
                                                                          :updated_at     [:now]})]]
                             (do (when (some? set-flag)
                                   (t2/insert! :metabase_field_user_settings {:field_id       field-id
                                                                              :worktree_id    1
                                                                              :json_unfolding set-flag
                                                                              :created_at     [:now]
                                                                              :updated_at     [:now]}))
                                 field-id)))
            ;; The filter on worktree_id, which every worktree read has, is what makes MySQL send the COALESCE as BIT.
            raw-flags (fn []
                        {:table (mapv #(t2/select-one-fn :show_in_getting_started :v_worktree_table :worktree_id 1 :id %)
                                      table-ids)
                         :field (mapv #(t2/select-one-fn :json_unfolding :v_worktree_field :worktree_id 1 :id %)
                                      field-ids)})
            flags     (fn [] (update-vals (raw-flags) (partial mapv (:out mi/transform-boolean))))
            expected  {:table [false true true false] :field [false true true false]}
            broken    {:table [true true true true] :field [true true true true]}
            boundary  (with-open [conn (.getConnection (mdb/data-source))]
                        (liquibase/with-liquibase [liquibase conn]
                          (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
        (testing "premise: before the changesets, MySQL and MariaDB read every flag as true"
          (is (= (if mysql? broken expected) (flags))))
        (migrate!)
        (is (= expected (flags)))
        (testing "each flag comes back as an integer from MySQL and MariaDB, and as a boolean from H2 and PostgreSQL"
          (is (every? (if mysql? integer? boolean?) (mapcat val (raw-flags)))))
        (testing "the rollback"
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (is (= (if mysql? broken expected) (flags))))))))

(deftest delete-table-remappings-test
  (testing "w7k2dq delete the table remappings of instances that were a workspace as a whole"
    (impl/test-migrations ["w7k2dq"] [migrate!]
      (let [db-id (t2/insert-returning-pk! :metabase_database {:name       "Remapped DB"
                                                               :engine     "postgres"
                                                               :created_at [:now]
                                                               :updated_at [:now]
                                                               :details    "{}"})]
        (t2/insert! :table_remapping {:database_id     db-id
                                      :from_schema     "public"
                                      :from_table_name "orders"
                                      :to_schema       "ws"
                                      :to_table_name   "public__orders"})
        (migrate!)
        (is (zero? (t2/count :table_remapping)))
        (is (t2/exists? :metabase_database :id db-id))))))

(deftest table-remapping-worktree-test
  (impl/test-migrations ["r4tw9k" "b3vj7s"] [migrate!]
    (let [db-id    (t2/insert-returning-pk! :metabase_database {:name       "Remapped DB"
                                                                :engine     "h2"
                                                                :created_at [:now]
                                                                :updated_at [:now]
                                                                :details    "{}"})
          row      {:database_id     db-id
                    :from_schema     "public"
                    :from_table_name "orders"
                    :to_schema       "mb__isolation_x"
                    :to_table_name   "public__orders"
                    :created_at      [:now]}
          main-id  (t2/insert-returning-pk! :table_remapping row)
          boundary (with-open [conn (.getConnection (mdb/data-source))]
                     (liquibase/with-liquibase [liquibase conn]
                       (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
      (migrate!)
      (let [worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "remapped-branch"})
            side-id  (t2/insert-returning-pk! :table_remapping (assoc row :worktree_id worktree))]
        (testing "a remapping belongs to the default worktree unless it names another, which may remap the same table"
          (is (= {main-id 1, side-id worktree}
                 (t2/select-pk->fn :worktree_id :table_remapping :database_id db-id))))
        (testing "a table has one remapping in a worktree, and so has a copy"
          (is (thrown? Exception (t2/insert! :table_remapping (assoc row :worktree_id worktree :to_table_name "other"))))
          (is (thrown? Exception (t2/insert! :table_remapping (assoc row :worktree_id worktree :from_table_name "other")))))
        (testing "deleting a worktree deletes its remappings"
          (t2/delete! :remote_sync_worktree :id worktree)
          (is (= [main-id] (t2/select-pks-vec :table_remapping :database_id db-id)))))
      (let [worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "remapped-again"})]
        (t2/insert! :table_remapping (assoc row :worktree_id worktree))
        (testing "rolling back keeps only the rows of the default worktree"
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (is (= [main-id] (t2/select-pks-vec :table_remapping :database_id db-id)))
          (is (not (contains? (t2/select-one :table_remapping :id main-id) :worktree_id)))
          (is (thrown? Exception (t2/insert! :table_remapping row))))))))

(deftest workspace-worktree-test
  (impl/test-migrations ["k7pw3d" "m5gc9t"] [migrate!]
    (let [workspace (fn [workspace-name & {:as columns}]
                      (merge {:name workspace-name :created_at [:now] :updated_at [:now]} columns))
          made-id   (t2/insert-returning-pk! :workspace (workspace "made here"))
          boundary  (with-open [conn (.getConnection (mdb/data-source))]
                      (liquibase/with-liquibase [liquibase conn]
                        (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
      (migrate!)
      (let [worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "given-branch"})
            given-id (t2/insert-returning-pk! :workspace (workspace "given" :worktree_id worktree))]
        (testing "a workspace belongs to no worktree unless it names one, which has one workspace at most"
          (is (= {made-id nil, given-id worktree} (t2/select-pk->fn :worktree_id :workspace)))
          (is (thrown? Exception (t2/insert! :workspace (workspace "second" :worktree_id worktree)))))
        (testing "deleting a worktree deletes its workspace"
          (t2/delete! :remote_sync_worktree :id worktree)
          (is (= [made-id] (t2/select-pks-vec :workspace)))))
      (let [worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "given-again"})]
        (t2/insert! :workspace (workspace "given" :worktree_id worktree))
        (testing "rolling back deletes the workspaces of worktrees"
          (with-open [conn (.getConnection (mdb/data-source))]
            (liquibase/with-liquibase [liquibase conn]
              (rollback/rollback-to-deployment! conn liquibase boundary)))
          (is (= [made-id] (t2/select-pks-vec :workspace))))))))

(deftest worktree-view-copies-test
  (impl/test-migrations ["n4xq7d" "h8qf6x"] [migrate!]
    (let [db-id    (t2/insert-returning-pk! :metabase_database {:name       "Copies DB"
                                                                :engine     "h2"
                                                                :created_at [:now]
                                                                :updated_at [:now]
                                                                :details    "{}"})
          table!   (fn [schema table-name]
                     (t2/insert-returning-pk! :metabase_table {:active     true
                                                               :db_id      db-id
                                                               :schema     schema
                                                               :name       table-name
                                                               :created_at [:now]
                                                               :updated_at [:now]}))
          field!   (fn [table-id base-type]
                     (t2/insert-returning-pk! :metabase_field {:table_id      table-id
                                                               :name          "total"
                                                               :display_name  "Total"
                                                               :active        true
                                                               :base_type     base-type
                                                               :database_type "X"
                                                               :created_at    [:now]
                                                               :updated_at    [:now]}))
          target   (table! "public" "orders")
          copy     (table! "mb__isolation_x" "public__orders")
          total    (field! target "type/Integer")
          _        (field! copy "type/Float")
          worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "copies-branch"})
          row      {:database_id     db-id
                    :worktree_id     worktree
                    :from_schema     "public"
                    :from_table_name "orders"
                    :to_schema       "mb__isolation_x"
                    :to_table_name   "public__orders"
                    :created_at      [:now]}
          id       (t2/insert-returning-pk! :table_remapping row)
          shown    #(t2/select-one-fn :base_type :v_worktree_field :id total :worktree_id worktree)
          boundary (with-open [conn (.getConnection (mdb/data-source))]
                     (liquibase/with-liquibase [liquibase conn]
                       (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))]
      (migrate!)
      (testing "a stored remapping is not linked, so the worktree reads the table as stored"
        (is (= {:from_table_id nil :to_table_id nil}
               (t2/select-one [:table_remapping :from_table_id :to_table_id] :id id)))
        (is (= "type/Integer" (shown))))
      (t2/update! :table_remapping :id id {:from_table_id target :to_table_id copy})
      (testing "linked, the worktree reads the column of the copy, and the default worktree the stored one"
        (is (= "type/Float" (shown)))
        (is (= "type/Integer" (t2/select-one-fn :base_type :v_worktree_field :id total :worktree_id 1))))
      (testing "a Table has one copy in a worktree, and a copy stands in for one Table"
        (let [other (assoc row :from_table_name "other" :to_table_name "public__other")]
          (is (thrown? Exception (t2/insert! :table_remapping (assoc other :from_table_id target))))
          (is (thrown? Exception (t2/insert! :table_remapping (assoc other :to_table_id copy))))))
      (testing "deleting the Table of the copy unlinks the remapping"
        (mdb/with-warehouse-tables
          (t2/delete! :metabase_field :table_id copy)
          (t2/delete! :metabase_table :id copy))
        (is (= {:from_table_id target :to_table_id nil}
               (t2/select-one [:table_remapping :from_table_id :to_table_id] :id id)))
        (is (= "type/Integer" (shown))))
      (testing "rolling back keeps the remapping and restores the views"
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (is (not (contains? (t2/select-one :table_remapping :id id) :from_table_id)))
        (is (not (contains? (t2/select-one :v_worktree_field :id total :worktree_id worktree) :source_field_id)))
        (is (= "type/Integer" (shown)))))))

(deftest worktree-view-default-copies-test
  (impl/test-migrations ["p6hc2t" "b3nk8r"] [migrate!]
    (let [now      {:created_at [:now] :updated_at [:now]}
          db-id    (t2/insert-returning-pk! :metabase_database (merge now {:name "Default DB" :engine "h2" :details "{}"}))
          worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "default-copies-branch"})
          table!   (fn [schema table-name active? base-type value]
                     (let [table-id (t2/insert-returning-pk! :metabase_table (merge now {:active active?
                                                                                         :db_id  db-id
                                                                                         :schema schema
                                                                                         :name   table-name}))
                           field-id (t2/insert-returning-pk! :metabase_field (merge now {:table_id      table-id
                                                                                         :name          "total"
                                                                                         :display_name  "Total"
                                                                                         :active        active?
                                                                                         :base_type     base-type
                                                                                         :database_type "X"}))]
                       (t2/insert! :metabase_fieldvalues (merge now {:field_id field-id :type "full" :values value}))
                       [table-id field-id]))
          [target total]      (table! "public" "orders" false "type/Integer" "[0]")
          [main main-field]   (table! "mb__isolation_m" "public__orders" true "type/Float" "[1]")
          [own _]             (table! "mb__isolation_x" "public__orders" true "type/Text" "[2]")
          remap!   (fn [worktree-id schema copy]
                     (t2/insert-returning-pk! :table_remapping {:database_id     db-id
                                                                :worktree_id     worktree-id
                                                                :from_schema     "public"
                                                                :from_table_name "orders"
                                                                :from_table_id   target
                                                                :to_schema       schema
                                                                :to_table_name   "public__orders"
                                                                :to_table_id     copy
                                                                :created_at      [:now]}))
          _        (remap! 1 "mb__isolation_m" main)
          true?    #(contains? #{true 1} %)
          shown    (fn [worktree-id]
                     [(true? (t2/select-one-fn :active :v_worktree_table :id target :worktree_id worktree-id))
                      (t2/select-one-fn :base_type :v_worktree_field :id total :worktree_id worktree-id)
                      (t2/select-fn-vec :values :v_worktree_fieldvalues :field_id total :worktree_id worktree-id)])
          boundary (with-open [conn (.getConnection (mdb/data-source))]
                     (liquibase/with-liquibase [liquibase conn]
                       (:deployment-id (first (versions/recorded-deployments conn (.getDatabase liquibase))))))
          stored   [false "type/Integer" ["[0]"]]
          of-main  [true "type/Float" ["[1]"]]]
      (testing "before, only the default worktree shows its copy"
        (is (= [of-main stored] (map shown [1 worktree]))))
      (migrate!)
      (testing "a worktree without a copy of its own shows that of the default one"
        (is (= [of-main of-main] (map shown [1 worktree])))
        (is (nil? (t2/select-fn-vec :values :v_worktree_fieldvalues :field_id main-field :worktree_id worktree))))
      (testing "its own copy comes first"
        (let [id (remap! worktree "mb__isolation_x" own)]
          (is (= [of-main [true "type/Text" ["[2]"]]] (map shown [1 worktree])))
          (t2/delete! :table_remapping :id id)))
      (testing "rolling back restores the views"
        (with-open [conn (.getConnection (mdb/data-source))]
          (liquibase/with-liquibase [liquibase conn]
            (rollback/rollback-to-deployment! conn liquibase boundary)))
        (is (= [of-main stored] (map shown [1 worktree])))))))

(deftest worktree-fieldvalues-view-test
  (impl/test-migrations ["k7dq3w"] [migrate!]
    (let [now      {:created_at [:now] :updated_at [:now]}
          db-id    (t2/insert-returning-pk! :metabase_database (merge now {:name "Values DB" :engine "h2" :details "{}"}))
          field!   (fn [schema table-name]
                     (let [table-id (t2/insert-returning-pk! :metabase_table (merge now {:active true
                                                                                         :db_id  db-id
                                                                                         :schema schema
                                                                                         :name   table-name}))]
                       [table-id (t2/insert-returning-pk! :metabase_field (merge now {:table_id      table-id
                                                                                      :name          "total"
                                                                                      :display_name  "Total"
                                                                                      :active        true
                                                                                      :base_type     "type/Integer"
                                                                                      :database_type "X"}))]))
          values!  (fn [field-id value]
                     (t2/insert! :metabase_fieldvalues (merge now {:field_id field-id :type "full" :values value})))
          [target target-field] (field! "public" "orders")
          [copy copy-field]     (field! "mb__isolation_x" "public__orders")
          worktree (t2/insert-returning-pk! :remote_sync_worktree {:branch "values-branch"})]
      (values! target-field "[1]")
      (values! copy-field "[2]")
      (t2/insert! :table_remapping {:database_id     db-id
                                    :worktree_id     worktree
                                    :from_schema     "public"
                                    :from_table_name "orders"
                                    :from_table_id   target
                                    :to_schema       "mb__isolation_x"
                                    :to_table_name   "public__orders"
                                    :to_table_id     copy
                                    :created_at      [:now]})
      (migrate!)
      (let [shown (fn [worktree-id]
                    (t2/select-fn->fn :field_id :values :v_worktree_fieldvalues
                                      :worktree_id worktree-id :field_id [:in [target-field copy-field]]))]
        (testing "the worktree of a linked remapping reads the values of the copy, once"
          (is (= {target-field "[2]"} (shown worktree))))
        (testing "the default worktree reads each row under its own Field"
          (is (= {target-field "[1]" copy-field "[2]"} (shown 1))))))))
