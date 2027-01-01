(ns metabase.warehouses-rest.api-test
  "Tests for /api/database endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.warehouses-rest.api-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.scheduler :as qs]
   [medley.core :as m]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.documents.test-util :as documents.test-util]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.secrets.core :as secret]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.core :as sync]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.sync.task.sync-databases-test :as task.sync-databases-test]
   [metabase.sync.task.sync-databases-trigger :as sync-databases-trigger]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.users :as test.users]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [metabase.util.quick-task :as quick-task]
   [metabase.util.random :as u.random]
   [metabase.warehouse-schema-rest.api.field]
   [metabase.warehouse-schema-rest.api.table]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.warehouses-rest.api :as api.database]
   [metabase.warehouses-rest.db :as warehouses-rest.db]
   [metabase.warehouses.core :as warehouses]
   [metabase.warehouses.db :as warehouses.db]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.util :as warehouses.util]
   [ring.util.codec :as codec]
   [toucan2.core :as t2]
   [toucan2.jdbc.query :as t2.jdbc.query])
  (:import
   (java.sql Connection)
   (java.util.concurrent CountDownLatch Executors)
   (org.apache.logging.log4j ThreadContext)
   (org.quartz JobDetail TriggerKey)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :plugins :test-drivers :row-lock))

;; HELPER FNS

(driver/register! ::test-driver
                  :parent :sql-jdbc
                  :abstract? true)

(defmethod driver/connection-properties ::test-driver
  [_]
  nil)

(defmethod driver/can-connect? ::test-driver
  [_ _]
  true)

(defmethod driver/dbms-version ::test-driver
  [_ _]
  {:version "1.0"})

(defmethod driver/describe-database* ::test-driver
  [_ _]
  {:tables []})

(defn- db-details
  "Return default column values for a database (either the test database, via `(mt/db)`, or optionally passed in)."
  ([]
   (-> (db-details (mt/db))
       (assoc :initial_sync_status "complete")))

  ([{driver :engine, :as db}]
   (merge
    (mt/object-defaults :model/Database)
    (select-keys db [:created_at :id :details :updated_at :timezone :name :dbms_version :default_schema
                     :metadata_sync_schedule :cache_field_values_schedule :uploads_enabled :uploads_schema_name])
    {:engine                          (u/qualified-name (:engine db))
     :settings                        {}
     :features                        (map u/qualified-name (driver.u/features driver db))
     :initial_sync_status             "complete"
     :router_user_attribute           nil
     :router_anonymous_access_granted nil})))

(defn- table-details [table]
  (-> (merge (mt/obj->json->obj (mt/object-defaults :model/Table))
             (select-keys table [:active :created_at :db_id :description :display_name :entity_type
                                 :id :name :rows :schema :updated_at :initial_sync_status
                                 :is_writable]))
      (update :entity_type #(when % (str "entity/" (name %))))
      (update :schema str)))

(defn- expected-tables [db-or-id]
  (map table-details (t2/select :model/Table
                                :db_id (u/the-id db-or-id), :active true, :data_layer [:not= :hidden]
                                {:order-by [[[:lower :schema] :asc] [[:lower :display_name] :asc]]})))

(defn- field-details [field]
  (mt/derecordize
   (merge
    (mt/object-defaults :model/Field)
    {:target nil}
    (select-keys
     field
     [:updated_at :id :created_at :last_analyzed :fingerprint :fingerprint_version :fk_target_field_id
      :position :dimension_interestingness]))))

(defn- card-with-native-query [card-name & {:as kvs}]
  (merge
   {:name          card-name
    :database_id   (mt/id)
    :dataset_query {:database (mt/id)
                    :type     :native
                    :native   {:query "SELECT * FROM VENUES"}}}
   kvs))

(deftest ^:parallel get-database-test
  (testing "GET /api/database/:id"
    (testing "DB details visibility"
      (testing "Regular users should not see DB details"
        (is (= (-> (db-details)
                   (dissoc :details :write_data_details :admin_details :initial_sync_error :schedules))
               (-> (mt/user-http-request :rasta :get 200 (format "database/%d" (mt/id)))
                   (dissoc :schedules :can_upload)))))
      (testing "Superusers should see DB details"
        (is (= (assoc (db-details) :can-manage true)
               (-> (mt/user-http-request :crowberto :get 200 (format "database/%d" (mt/id)))
                   (dissoc :schedules :can_upload))))))))

(deftest get-database-test-2
  (testing "GET /api/database/:id"
    (mt/with-temp [:model/Database db  {:name "My DB" :engine ::test-driver}
                   :model/Table    t1  {:name "Table 1" :db_id (:id db)}
                   :model/Table    t2  {:name "Table 2" :db_id (:id db)}
                   :model/Table    _t3 {:name "Table 3" :db_id (:id db) :data_layer :hidden}
                   :model/Field    f1  {:name "Field 1.1" :table_id (:id t1)}
                   :model/Field    f2  {:name "Field 2.1" :table_id (:id t2)}
                   :model/Field    f3  {:name "Field 2.2" :table_id (:id t2)}]
      (testing "`?include=tables` -- should be able to include Tables"
        (is (= {:tables [(table-details t1)
                         (table-details t2)]}
               (select-keys (mt/user-http-request :lucky :get 200 (format "database/%d?include=tables" (:id db)))
                            [:tables])))
        (testing "Schemas are always empty strings, not nil"
          (mt/with-temp [:model/Database db  {:name "My DB" :engine ::test-driver}
                         :model/Table    {}  {:name "Table 1" :db_id (:id db) :schema nil}]
            (is (= [""]
                   (->> (mt/user-http-request :lucky :get 200 (format "database/%d?include=tables" (:id db)))
                        :tables
                        (map :schema)))))))
      (testing "`?include=tables.fields` -- should be able to include Tables and Fields"
        (letfn [(field-details* [field]
                  (assoc (into {} (t2/hydrate field [:target :has_field_values] :has_field_values))
                         :base_type        "type/Text"
                         :visibility_type  "normal"
                         :has_field_values "search"))]
          (is (= {:tables [(assoc (table-details t1) :fields [(field-details* f1)])
                           (assoc (table-details t2) :fields [(field-details* f2)
                                                              (field-details* f3)])]}
                 (select-keys (mt/user-http-request :lucky :get 200 (format "database/%d?include=tables.fields" (:id db)))
                              [:tables]))))))))

(deftest ^:parallel get-database-test-3
  (testing "GET /api/database/:id"
    (testing "Invalid `?include` should return an error"
      (is (= {:errors          {:include "nullable enum of tables, tables.fields"},
              :specific-errors {:include ["should be either \"tables\" or \"tables.fields\", received: \"schemas\""]}}
             (mt/user-http-request :lucky :get 400 (format "database/%d?include=schemas" (mt/id))))))))

(deftest ^:parallel get-database-not-found-test
  (testing "GET /api/database/:id"
    (testing "A database that does not exist should return a 404 (#11037)"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 (format "database/%d" Integer/MAX_VALUE)))))))

(deftest get-database-stub-test
  (testing "GET /api/database"
    (testing "A stub database should not be included in the response"
      (mt/with-temp [:model/Database {db-id-1 :id} {:is_stub true}
                     :model/Database {db-id-2 :id} {:is_stub false}]
        (let [{databases :data} (mt/user-http-request :lucky :get 200 "database")]
          (is (nil? (m/find-first #(= (:id %) db-id-1) databases)))
          (is (some? (m/find-first #(= (:id %) db-id-2) databases))))
        (testing "unless include_stubs is passed"
          (let [{databases :data} (mt/user-http-request :crowberto :get 200 "database" :include_stubs true)]
            (is (some? (m/find-first #(= (:id %) db-id-1) databases)))
            (is (some? (m/find-first #(= (:id %) db-id-2) databases)))))
        (testing "A stub database can be fetched by id"
          (is (=? {:id db-id-1 :is_stub true}
                  (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id-1)))))))))

(deftest get-database-legacy-no-self-service-test
  (testing "GET /api/database/:id"
    (testing "A database can be fetched even if one table has legacy-no-self-service permissions"
      (mt/with-user-in-groups [group {:name "Legacy no-self-service group"}
                               user  [group]]
        (mt/with-temp [:model/Database         {db-id :id}      {}
                       :model/Table            {table-id-1 :id} {:db_id  db-id}
                       :model/Table            {table-id-2 :id} {:db_id  db-id}]
          (mt/with-no-data-perms-for-all-users!
            ;; Query permissions for a single table is enough to fetch the DB
            (data-perms/set-table-permission! group table-id-1 :perms/view-data :legacy-no-self-service)
            (data-perms/set-table-permission! group table-id-1 :perms/create-queries :no)
            (data-perms/set-table-permission! group table-id-2 :perms/view-data :unrestricted)
            (data-perms/set-table-permission! group table-id-2 :perms/create-queries :query-builder)
            (mt/user-http-request user :get 200 (format "database/%d" db-id))))))))

(deftest get-database-can-upload-test
  (testing "GET /api/database"
    (mt/with-discard-model-updates! [:model/Database] ; to restore any existing metabase_database.uploads_enabled=true
      (doseq [uploads-enabled? [true false]]
        (mt/with-temp [:model/Database {db-id :id} {:engine          :postgres
                                                    :name            "The Chosen One"
                                                    :uploads_enabled uploads-enabled?
                                                    :uploads_schema_name "public"}]
          (testing (format "The database with uploads enabled for the public schema has can_upload=%s" uploads-enabled?)
            (let [result (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
              (is (= uploads-enabled? (:can_upload result))))))))))

(deftest get-database-usage-info-test
  (mt/with-temp
    [:model/Database {db-id :id}      {}
     :model/Table    {table-id-1 :id} {:db_id db-id}
     :model/Table    {table-id-2 :id} {:db_id db-id}
     ;; question
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-1
                                       :type        :question}
     ;; dataset
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-1
                                       :type        :model}
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-2
                                       :type        :model
                                       :archived    true}

     ;; metric
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-1
                                       :type        :metric
                                       :archived    true}
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-1
                                       :type        :metric}
     :model/Card     _                {:database_id db-id
                                       :table_id    table-id-2
                                       :type        :metric}
     :model/Segment  _                {:definition (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                     (-> (lib/query mp (lib.metadata/table mp table-id-2))
                                                         (lib/filter (lib/= 1 1))))}
     :model/Transform _                {:name   "Source DB transform"
                                        :source {:type  :query
                                                 :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "select 1")}
                                        :target {:type     "table"
                                                 :database db-id
                                                 :schema "PUBLIC"
                                                 :name "source_db_transform_target"}}
     :model/Transform _                {:name   "Target DB transform"
                                        :source {:type  :query
                                                 :query (lib/native-query (lib-be/application-database-metadata-provider db-id) "select 1")}
                                        :target {:type     "table"
                                                 :database db-id
                                                 :schema "PUBLIC"
                                                 :name "target_db_transform_target"}}]
    (testing "should require admin"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 (format "database/%d/usage_info" db-id)))))
    (testing "return the correct usage info"
      (is (= {:question  1
              :dataset   2
              :metric    3
              :segment   1
              :transform 2}
             (mt/user-http-request :crowberto :get 200 (format "database/%d/usage_info" db-id)))))
    (testing "404 if db does not exist"
      (let [non-existing-db-id (inc (t2/select-one-pk :model/Database {:order-by [[:id :desc]]}))]
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404
                                     (format "database/%d/usage_info" non-existing-db-id))))))))

(defn- find-in-clauses
  "Walk a HoneySQL map and return any [:in ...] clauses where the value is a collection."
  [hsql]
  (match/match-all hsql
    [:in _ (val :guard (and (coll? val) (not (map? val))))] &match))

(deftest get-database-usage-info-no-large-in-test
  (testing "usage_info query should not use IN clauses with more than 100 items (GHY-2413)"
    (mt/with-temp
      [:model/Database {db-id :id} {}
       :model/Table    _           {:db_id db-id}]
      (let [queries    (volatile! [])
            orig-query (mt/original-fn #'mdb/query)]
        (mt/with-dynamic-fn-redefs [mdb/query (fn [hsql]
                                                (vswap! queries conj hsql)
                                                (orig-query hsql))]
          (mt/user-http-request :crowberto :get 200 (format "database/%d/usage_info" db-id)))
        (doseq [q @queries]
          (is (empty? (find-in-clauses q))
              "usage_info should not generate IN clauses with inline collections"))))))

(deftest get-database-usage-info-test-2
  (mt/with-temp
    [:model/Database {db-id :id} {}]
    (testing "should work with DB that has no tables"
      (is (= {:question  0
              :dataset   0
              :metric    0
              :segment   0
              :transform 0}
             (mt/user-http-request :crowberto :get 200 (format "database/%d/usage_info" db-id)))))))

(defn- anonymous-reach [db-id]
  (mt/user-http-request :crowberto :get 200 (format "database/%d/anonymous-reach" db-id)))

(deftest get-database-anonymous-reach-requires-superuser-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 (format "database/%d/anonymous-reach" db-id))))))

(deftest get-database-anonymous-reach-404-test
  (let [non-existing-db-id (inc (t2/select-one-pk :model/Database {:order-by [[:id :desc]]}))]
    (is (= "Not found."
           (mt/user-http-request :crowberto :get 404
                                 (format "database/%d/anonymous-reach" non-existing-db-id))))))

(deftest get-database-anonymous-reach-nothing-published-test
  (mt/with-temp
    [:model/Database {db-id :id}    {}
     :model/Table    {table-id :id} {:db_id db-id}
     :model/Card     _              {:database_id db-id, :table_id table-id, :type :question}]
    (testing "a database whose questions are neither shared nor published is reached by nothing"
      (is (= {:total 0, :data []}
             (anonymous-reach db-id))))))

(deftest get-database-anonymous-reach-lists-published-entities-test
  (mt/with-temporary-setting-values [enable-embedding-modular true]
    (mt/with-temp
      [:model/Database      {db-id :id}        {}
       :model/Table         {table-id :id}     {:db_id db-id}
       :model/Card          {question-id :id}  {:database_id      db-id
                                                :table_id         table-id
                                                :type             :question
                                                :name             "A question"
                                                :public_uuid      (str (random-uuid))
                                                :enable_embedding true}
       :model/Card          {on-dashboard :id} {:database_id db-id, :table_id table-id, :type :question}
       :model/Dashboard     {dashboard-id :id} {:name "B dashboard", :enable_embedding true}
       :model/DashboardCard _                  {:dashboard_id dashboard-id, :card_id on-dashboard}
       :model/Document      {document-id :id}  {:name "C document", :public_uuid (str (random-uuid))}
       :model/Card          {in-document :id}  {:database_id db-id
                                                :table_id    table-id
                                                :type        :question
                                                :document_id document-id}]
      (t2/update! :model/Document :id document-id
                  {:document (documents.test-util/cards->prose-mirror-ast [in-document])})
      (testing "each published entity reaching the database is one row, by name, saying which surfaces open it"
        (is (= {:total 3
                :data  [{:id                 question-id
                         :model              "card"
                         :name               "A question"
                         :surfaces           ["guest-embed" "public-link"]
                         :reaches_indirectly false}
                        {:id                 dashboard-id
                         :model              "dashboard"
                         :name               "B dashboard"
                         :surfaces           ["guest-embed"]
                         :reaches_indirectly false}
                        {:id                 document-id
                         :model              "document"
                         :name               "C document"
                         :surfaces           ["public-link"]
                         :reaches_indirectly false}]}
               (anonymous-reach db-id))))
      (testing "and the question on the dashboard is not itself a row -- nothing published opens it"
        (is (not-any? #(= on-dashboard (:id %)) (:data (anonymous-reach db-id))))))))

(deftest get-database-anonymous-reach-model-names-test
  (mt/with-temp
    [:model/Database {db-id :id}    {}
     :model/Table    {table-id :id} {:db_id db-id}
     :model/Card     _              {:database_id db-id, :table_id table-id, :type :model
                                     :name "A model", :public_uuid (str (random-uuid))}
     :model/Card     _              {:database_id db-id, :table_id table-id, :type :metric
                                     :name "B metric", :public_uuid (str (random-uuid))}]
    (testing "a published question's row says which kind of question it is, so a client can link to it"
      (is (= [["A model" "dataset"] ["B metric" "metric"]]
             (map (juxt :name :model) (:data (anonymous-reach db-id))))))))

(defn- card-value-source-parameter
  "A dashboard or question filter drawing its value list from the Card with `card-id`."
  [card-id]
  {:id                   "_FILTER_"
   :name                 "Filter"
   :slug                 "filter"
   :type                 "string/="
   :values_source_type   "card"
   :values_source_config {:card_id card-id, :value_field ["field" 1 nil]}})

(deftest get-database-anonymous-reach-indirect-test
  (mt/with-temp
    [:model/Database      {db-id :id}       {}
     :model/Table         {table-id :id}    {:db_id db-id}
     :model/Card          {source-id :id}   {:database_id db-id, :table_id table-id, :type :question}
     :model/Database      {other-db :id}    {}
     :model/Table         {other-table :id} {:db_id other-db}
     :model/Card          {elsewhere :id}   {:database_id other-db, :table_id other-table, :type :question}
     :model/Dashboard     {only-filter :id} {:name        "A filter only"
                                             :public_uuid (str (random-uuid))
                                             :parameters  [(card-value-source-parameter source-id)]}
     :model/DashboardCard _                 {:dashboard_id only-filter, :card_id elsewhere}
     :model/Dashboard     {shows-it :id}    {:name        "B shows it too"
                                             :public_uuid (str (random-uuid))
                                             :parameters  [(card-value-source-parameter source-id)]}
     :model/DashboardCard _                 {:dashboard_id shows-it, :card_id source-id}]
    (testing "a dashboard reaching the database only through a filter's value list says so, and one that also shows a
             question on the database does not -- its connection needs no explaining"
      (is (= [{:id                 only-filter
               :model              "dashboard"
               :name               "A filter only"
               :surfaces           ["public-link"]
               :reaches_indirectly true}
              {:id                 shows-it
               :model              "dashboard"
               :name               "B shows it too"
               :surfaces           ["public-link"]
               :reaches_indirectly false}]
             (:data (anonymous-reach db-id)))))))

(deftest get-database-anonymous-reach-caps-rows-test
  (mt/with-temp
    [:model/Database {db-id :id}    {}
     :model/Table    {table-id :id} {:db_id db-id}]
    (mt/with-model-cleanup [:model/Card]
      (t2/insert! :model/Card
                  (for [i (range 101)]
                    (assoc (mt/with-temp-defaults :model/Card)
                           :name        (format "Question %03d" i)
                           :database_id db-id
                           :table_id    table-id
                           :type        :question
                           :public_uuid (str (random-uuid)))))
      (testing "the rows stop at the server's cap while the total stays exact, so a client can say how many of them
               it is not showing"
        (let [{:keys [total data]} (anonymous-reach db-id)]
          (is (= 101 total))
          (is (= 100 (count data)))
          (is (= ["Question 000" "Question 099"]
                 [(:name (first data)) (:name (last data))])
              "and they are the first hundred by name, so an admin sees the same hundred each time"))))))

(deftest get-database-anonymous-reach-question-reaches-indirectly-test
  (mt/with-temp
    [:model/Database {db-id :id}       {}
     :model/Table    {table-id :id}    {:db_id db-id}
     :model/Card     {source-id :id}   {:database_id db-id, :table_id table-id, :type :question}
     :model/Database {other-db :id}    {}
     :model/Table    {other-table :id} {:db_id other-db}
     :model/Card     {question-id :id} {:database_id other-db
                                        :table_id    other-table
                                        :type        :question
                                        :name        "Elsewhere"
                                        :public_uuid (str (random-uuid))
                                        :parameters  [(card-value-source-parameter source-id)]}]
    (testing "a published question whose own query runs elsewhere, and which reaches this database only through its
             filter's value list, says its reach is indirect too"
      (is (= [{:id                 question-id
               :model              "card"
               :name               "Elsewhere"
               :surfaces           ["public-link"]
               :reaches_indirectly true}]
             (:data (anonymous-reach db-id)))))))

(deftest get-database-anonymous-reach-surfaces-are-the-ones-that-reach-test
  (mt/with-temporary-setting-values [enable-embedding-modular true]
    (mt/with-temp
      [:model/Database      {db-id :id}        {}
       :model/Table         {table-id :id}     {:db_id db-id}
       :model/Card          {source-id :id}    {:database_id db-id, :table_id table-id, :type :question}
       :model/Database      {other-db :id}     {}
       :model/Table         {other-table :id}  {:db_id other-db}
       :model/Card          {elsewhere :id}    {:database_id other-db, :table_id other-table, :type :question}
       :model/Dashboard     {dashboard-id :id} {:name             "Both ways"
                                                :public_uuid      (str (random-uuid))
                                                :enable_embedding true
                                                :embedding_params {}
                                                :parameters       [(card-value-source-parameter source-id)]}
       :model/DashboardCard _                  {:dashboard_id dashboard-id, :card_id elsewhere}]
      (testing "a dashboard published both ways, reaching this database only through a filter its guest embed leaves
               disabled, names only the public link -- the surface that would actually stop returning data"
        (is (= [{:id                 dashboard-id
                 :model              "dashboard"
                 :name               "Both ways"
                 :surfaces           ["public-link"]
                 :reaches_indirectly true}]
               (:data (anonymous-reach db-id)))))
      (testing "and names both once the guest embed enables that filter"
        (t2/update! :model/Dashboard :id dashboard-id {:embedding_params {:filter "enabled"}})
        (is (= [["guest-embed" "public-link"]]
               (map :surfaces (:data (anonymous-reach db-id)))))))))

(defn- create-db-via-api! [& [m]]
  (let [db-name (mt/random-name)]
    (mt/with-model-cleanup [:model/Database]
      (let [{db-id :id, :as response} (with-redefs [driver/available?   (constantly true)
                                                    driver/can-connect? (constantly true)]
                                        (mt/user-http-request :crowberto :post 200 "database"
                                                              (merge
                                                               {:name    db-name
                                                                :engine  (u/qualified-name ::test-driver)
                                                                :details {:db "my_db"}}
                                                               m)))]
        (is (malli= [:map [:id ::lib.schema.id/database]]
                    response))
        (t2/select-one :model/Database :id db-id)))))

(def ^:private monthly-schedule {:schedule_type "monthly" :schedule_day "fri" :schedule_frame "last"})

(defn- sync-and-analyze-trigger-name
  [db]
  (.getName ^TriggerKey (#'sync-databases-trigger/trigger-key db sync-databases-trigger/sync-analyze-task-info)))

(defmacro with-test-driver-available!
  [& body]
  `(mt/with-model-cleanup [:model/Database]
     (with-redefs [driver/available?   (constantly true)
                   driver/can-connect? (constantly true)]
       ~@body)))

(defmacro with-db-scheduler-setup!
  [& body]
  `(mt/with-temp-scheduler!
     (#'task.sync-databases/job-init)
     (u/prog1 ~@body
       (qs/delete-job (#'task/scheduler) (.getKey ^JobDetail @#'task.sync-databases/sync-analyze-job))
       (qs/delete-job (#'task/scheduler) (.getKey ^JobDetail @#'task.sync-databases/field-values-job)))))

(deftest create-db-default-schedule-test
  (testing "POST /api/database"
    (testing "create a db with default scan options"
      (with-db-scheduler-setup!
        (with-test-driver-available!
          ;; The create event starts a sync on another thread. If it gets as far as the dbms-version step before the
          ;; row is read back, `dbms_version` is no longer its default, so keep it from running.
          (let [resp (mt/with-dynamic-fn-redefs [quick-task/submit-task! (constantly nil)]
                       (mt/user-http-request :crowberto :post 200 "database"
                                             {:name    (mt/random-name)
                                              :engine  (u/qualified-name ::test-driver)
                                              :details {:db "my_db"}}))
                db   (t2/select-one :model/Database :id (:id resp))]
            (is (malli= [:merge
                         (into [:map] (m/map-vals (fn [v] [:= {} v]) (mt/object-defaults :model/Database)))
                         [:map
                          [:settings                    :nil]
                          [:metadata_sync_schedule      #"0 \d{1,2} \* \* \* \? \*"]
                          [:cache_field_values_schedule #"0 \d{1,2} \d{1,2} \* \* \? \*"]
                          [:created_at                  (ms/InstanceOfClass java.time.temporal.Temporal)]
                          [:engine                      [:= ::test-driver]]
                          [:id                          ms/PositiveInt]
                          [:details                     [:fn #(= % {:db "my_db"})]]
                          [:updated_at                  (ms/InstanceOfClass java.time.temporal.Temporal)]
                          [:name                        ms/NonBlankString]
                          [:features                    [:= (driver.u/features ::test-driver (mt/db))]]
                          [:creator_id                  [:= (mt/user->id :crowberto)]]]]
                        db))
            (is (= (task.sync-databases-test/all-db-sync-triggers-name db)
                   (task.sync-databases-test/query-all-db-sync-triggers-name db)))))))))

(deftest create-db-no-full-sync-test
  (testing "POST /api/database"
    (testing "can we set `is_full_sync` to `false` when we create the Database?"
      (is (= {:is_full_sync false}
             (select-keys (create-db-via-api! {:is_full_sync false}) [:is_full_sync]))))))

(deftest create-db-provider-name-test
  (testing "POST /api/database"
    (testing "`provider_name` is derived from the engine and the host, not taken from the request"
      (is (= {:provider_name nil}
             (select-keys (create-db-via-api! {:provider_name "AWS RDS"}) [:provider_name]))))))

(deftest create-db-ignore-schedules-if-no-manual-sync-test
  (testing "POST /api/database"
    (testing "if `:let-user-control-scheduling` is false it will ignore any schedules provided"
      (let [{:keys [details metadata_sync_schedule cache_field_values_schedule]}
            (create-db-via-api! {:schedules {:metadata_sync      monthly-schedule
                                             :cache_field_values monthly-schedule}})]
        (is (not (:let-user-control-scheduling details)))
        (is (= "daily" (-> cache_field_values_schedule u.cron/cron-string->schedule-map :schedule_type)))
        (is (= "hourly" (-> metadata_sync_schedule u.cron/cron-string->schedule-map :schedule_type)))))))

(deftest create-db-known-error-connection-test
  (testing "POST /api/database"
    (testing "well known connection errors are reported properly"
      (let [dbname (mt/random-name)
            exception (Exception. (format "FATAL: database \"%s\" does not exist" dbname))]
        (is (= {:errors {:dbname "check your database name settings"},
                :message "Looks like the Database name is incorrect."}
               (with-redefs [driver/can-connect? (fn [& _] (throw exception))]
                 (mt/user-http-request :crowberto :post 400 "database"
                                       {:name         dbname
                                        :engine       "postgres"
                                        :details      {:host "localhost", :port 5432
                                                       :dbname "fakedb", :user "rastacan"}}))))))))

(deftest create-db-unknown-error-connection-test
  (testing "POST /api/database"
    (testing "unknown connection errors are reported properly"
      (let [exception (Exception. "Unknown driver message" (java.net.ConnectException. "Failed!"))]
        (is (= {:errors  {:host "check your host settings"
                          :port "check your port settings"}
                :message "Hmm, we couldn't connect to the database. Make sure your Host and Port settings are correct."}
               (with-redefs [driver/available?   (constantly true)
                             driver/can-connect? (fn [& _] (throw exception))]
                 (mt/user-http-request :crowberto :post 400 "database"
                                       {:name    (mt/random-name)
                                        :engine  (u/qualified-name ::test-driver)
                                        :details {:db "my_db"}}))))))))

(deftest create-db-set-cache-ttl-throw-402-on-oss-test
  (testing "POST /api/database"
    (testing "should throw a 402 error if trying to set `cache_ttl` on OSS"
      (with-redefs [premium-features/enable-cache-granular-controls? (constantly false)]
        (mt/user-http-request :crowberto :post 402 "database"
                              {:name      (mt/random-name)
                               :engine    (u/qualified-name ::test-driver)
                               :details   {:db "my_db"}
                               :cache_ttl 13})))))

(deftest create-db-set-cache-ttl-on-ee-test
  (testing "POST /api/database"
    (testing "should allow setting `cache_ttl` on EE"
      (with-redefs [premium-features/enable-cache-granular-controls? (constantly true)]
        (is (partial= {:cache_ttl 13}
                      (create-db-via-api! {:cache_ttl 13})))))))

(deftest ^:mb/driver-tests create-db-succesful-track-snowplow-test
  ;; h2 is no longer supported as a db source
  ;; the rests are disj because it's timeouted when adding it as a DB for some reasons
  ;;
  ;; TODO (Cam 6/20/25) -- we should NOT be hardcoding driver names in tests
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
                         :h2 :bigquery-cloud-sdk :snowflake)
    (snowplow-test/with-fake-snowplow-collector
      (let [dataset-def (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'avian-singles))]
        ;; trigger this to make sure the database exists before we add them
        (data.impl/get-or-create-database! driver/*driver* dataset-def)
        (mt/with-model-cleanup [:model/Database]
          (is (=? {:id int?}
                  (mt/user-http-request :crowberto :post 200 "database"
                                        {:name    (mt/random-name)
                                         :engine  (u/qualified-name driver/*driver*)
                                         :details (tx/dbdef->connection-details driver/*driver* nil dataset-def)})))
          (is (=? {"database"     (name driver/*driver*)
                   "database_id"  int?
                   "source"       "admin"
                   "dbms_version" string?
                   "event"        "database_connection_successful"}
                  (:data (last (snowplow-test/pop-event-data-and-user-id!))))))))))

(deftest create-db-audit-log-test
  (testing "POST /api/database"
    (testing "The id captured in the database-create event matches the new db's id"
      (mt/with-premium-features #{:audit-app}
        (with-redefs [premium-features/enable-cache-granular-controls? (constantly true)]
          (let [{:keys [id] :as _db} (create-db-via-api! {:id 19999999})
                audit-entry (mt/latest-audit-log-entry "database-create")]
            (is (= id (-> audit-entry :model_id)))
            (is (= id (-> audit-entry :details :id)))))))))

(deftest disallow-creating-h2-database-test
  (testing "POST /api/database/:id"
    (mt/with-model-cleanup [:model/Database]
      (let [db-name (mt/random-name)
            details (:details (mt/db))]
        (is (= {:message "H2 is not supported as a data warehouse"}
               (mt/user-http-request :crowberto :post 400 "database" {:engine :h2, :name db-name, :details details})))
        (is (not (t2/exists? :model/Database :name db-name)))))))

(deftest delete-database-test
  (testing "DELETE /api/database/:id"
    (testing "Check that a superuser can delete a Database"
      (mt/with-temp [:model/Database db]
        (mt/user-http-request :crowberto :delete 204 (format "database/%d" (:id db)))
        (is (false? (t2/exists? :model/Database :id (u/the-id db))))))
    (testing "Check that a non-superuser cannot delete a Database"
      (mt/with-temp [:model/Database db]
        (mt/user-http-request :rasta :delete 403 (format "database/%d" (:id db)))))))

(let [normalize (fn normalize [audit-log-details] (update audit-log-details :engine keyword))]
  (deftest delete-database-audit-log-test
    (testing "DELETE /api/database/:id"
      (testing "Check that an audit log entry is created when someone deletes a Database"
        (mt/with-premium-features #{:audit-app}
          (mt/with-temp [:model/Database db]
            (mt/user-http-request :crowberto :delete 204 (format "database/%d" (:id db)))
            (is (= (select-keys db [:id :name :engine])
                   (->> (mt/latest-audit-log-entry "database-delete")
                        :details
                        normalize)))))))))

(defn- api-update-database! [expected-status-code db-or-id changes]
  (with-redefs [driver.settings/*allow-testing-h2-connections* true]
    (mt/user-http-request :crowberto :put expected-status-code (format "database/%d" (u/the-id db-or-id))
                          changes)))

(deftest overlapping-connection-edits-test
  (mt/with-premium-features #{:writable-connection :workspaces}
    (let [details {:host "db.example.com" :port 5432 :dbname "x" :user "u" :password "hunter2"}
          writer  {:write-data-connection true :user "w"}
          admin   {:admin-connection true :user "a"}]
      (doseq [[k first-edit second-edit]
              [[:details            {:details (assoc details :host "first.example.com")}
                {:details (assoc details :port 1)}]
               [:write_data_details {:write_data_details (assoc writer :user "first")}
                {:write_data_details (assoc writer :user "second")}]
               [:admin_details      {:admin_details (assoc admin :user "first")}
                {:admin_details (assoc admin :user "second")}]
               [:engine             {:engine "mysql" :details details}
                {:engine "postgres" :details (assoc details :port 1)}]]]
        (testing (str "an edit of " k " that finishes during the connection test of another edit")
          (mt/with-temp [:model/Database {id :id} {:engine             :postgres
                                                   :details            details
                                                   :write_data_details (when (= k :write_data_details) writer)
                                                   :admin_details      (when (= k :admin_details) admin)}]
            (let [stored      #(t2/select-one [:model/Database :engine :details :write_data_details :admin_details]
                                              :id id)
                  before      (stored)
                  after-first (atom nil)
                  pending     (atom (fn []
                                      (api-update-database! 200 id first-edit)
                                      (reset! after-first (stored))))]
              (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection
                                          (fn [& _] (when-let [f (first (reset-vals! pending nil))] (f)) nil)]
                (is (=? {:message    #"The connection settings of this database changed .*"
                         :error-code "connection-changed"}
                        (api-update-database! 409 id second-edit)))
                (testing "is kept"
                  (is (not= (k before) (k @after-first)))
                  (is (= @after-first (stored))))
                (testing "and the other edit can be made after a reload"
                  (api-update-database! 200 id second-edit)
                  (is (=? (m/update-existing second-edit :engine keyword) (stored))))))))))))

;; The rows are committed, not made by `mt/with-temp`: inside its transaction the endpoint takes no lock.
(deftest uncommitted-connection-edit-test
  (testing "an edit that reaches its write before another edit has committed waits for it, and is then refused"
    (let [details     {:host "db.example.com" :port 5432 :dbname "x" :user "u" :password "hunter2"}
          moved       (assoc details :host "first.example.com")
          timeout-ms  30000
          written     (promise)
          at-write    (promise)
          [{id :id}]  (database/create-databases! [{:name (mt/random-name) :engine :postgres :details details}])
          first-edit  (future
                        (t2/with-transaction [_conn]
                          (database/update-databases! [{:id id :details moved}])
                          (deliver written true)
                          (when-not (deref at-write timeout-ms false)
                            (throw (ex-info "The second edit did not reach its write" {})))))]
      (try
        (is (true? (deref written timeout-ms :timeout)))
        (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (constantly nil)
                                    warehouses.db/lock-databases!
                                    (fn [ids]
                                      (deliver at-write true)
                                      ((mt/original-fn #'warehouses.db/lock-databases!) ids))
                                    ;; without the lock, let the first edit commit only after the second has read
                                    warehouses-rest.db/database
                                    (fn [db-id]
                                      (let [db ((mt/original-fn #'warehouses-rest.db/database) db-id)]
                                        (when (mdb/in-transaction?)
                                          (deliver at-write true))
                                        db))]
          (is (=? {:status 409 :body {:error-code "connection-changed"}}
                  (deref (future (mt/user-http-request-full-response :crowberto :put (format "database/%d" id)
                                                                     {:details (assoc details :port 1)}))
                         timeout-ms :timeout))))
        (is (not= :timeout (deref first-edit timeout-ms :timeout)))
        (is (= moved (t2/select-one-fn :details :model/Database :id id)))
        (finally
          (deliver at-write true)
          (deref first-edit timeout-ms nil)
          (database/delete-databases! [id]))))))

(deftest overlapping-name-and-connection-edits-test
  (testing "an edit that sets no connection setting is saved beside a connection edit that finishes during it"
    (let [details {:host "db.example.com" :port 5432 :dbname "x" :user "u" :password "hunter2"}
          moved   (assoc details :host "first.example.com")]
      (mt/with-temp [:model/Database {id :id} {:engine :postgres :details details}]
        (let [locked? (mt/original-fn #'database/sample-database-locked?)
              pending (atom #(api-update-database! 200 id {:details moved}))]
          (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (constantly nil)
                                      ;; runs after the request has read the Database
                                      database/sample-database-locked?
                                      (fn [db] (when-let [f (first (reset-vals! pending nil))] (f)) (locked? db))]
            (api-update-database! 200 id {:name "Renamed"}))
          (is (nil? @pending))
          (is (=? {:name "Renamed" :details moved} (t2/select-one :model/Database :id id))))))))

(deftest update-database-test
  (testing "PUT /api/database/:id"
    (testing "Check that we can update fields in a Database"
      (mt/with-temp [:model/Database {db-id :id}]
        (let [updates {:name         "Cam's Awesome Toucan Database"
                       :engine       "h2"
                       :is_full_sync false
                       :details      {:host "localhost", :port 5432, :dbname "fakedb", :user "rastacan"}}
              update! (fn [expected-status-code]
                        (api-update-database! expected-status-code db-id updates))]
          (testing "Should check that connection details are valid on save"
            (is (=? {:errors {:db "check your connection string"}}
                    (update! 400))))
          (testing "If connection details are valid, we should be able to update the Database"
            (with-redefs [driver/can-connect? (constantly true)]
              (is (= nil
                     (:valid (update! 200))))
              (let [curr-db (t2/select-one [:model/Database :id :name :engine :details :is_full_sync], :id db-id)]
                (is (=
                     {:details      {:host "localhost", :port 5432, :dbname "fakedb", :user "rastacan"}
                      :engine       :h2
                      :name         "Cam's Awesome Toucan Database"
                      :is_full_sync false
                      :features     (driver.u/features :h2 curr-db)}
                     (dissoc (into {} curr-db) :id)))))))))))

(deftest update-database-test-2
  (testing "PUT /api/database/:id"
    (testing "should be able to set `auto_run_queries`"
      (testing "when creating a Database"
        (is (= {:auto_run_queries false}
               (select-keys (create-db-via-api! {:auto_run_queries false}) [:auto_run_queries]))))
      (testing "when updating a Database"
        (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
          (let [updates {:auto_run_queries false}]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) updates))
          (is (= false
                 (t2/select-one-fn :auto_run_queries :model/Database, :id db-id))))))))

(deftest update-database-test-3
  (testing "PUT /api/database/:id"
    (testing "should not be able to modify `cache_ttl` in OSS"
      (with-redefs [premium-features/enable-cache-granular-controls? (constantly false)]
        (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
          (let [updates {:cache_ttl 13}]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) updates))
          (is (= nil
                 (t2/select-one-fn :cache_ttl :model/Database, :id db-id))))))))

(deftest update-database-test-4
  (testing "PUT /api/database/:id"
    (testing "should be able to set and unset `cache_ttl` in EE"
      (with-redefs [premium-features/enable-cache-granular-controls? (constantly true)]
        (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
          (let [updates1 {:cache_ttl 1337}
                updates2 {:cache_ttl nil}
                updates1! (fn [] (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) updates1))
                updates2! (fn [] (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) updates2))]
            (updates1!)
            (let [curr-db (t2/select-one [:model/Database :cache_ttl], :id db-id)]
              (is (= 1337 (:cache_ttl curr-db))))
            (updates2!)
            (let [curr-db (t2/select-one [:model/Database :cache_ttl], :id db-id)]
              (is (= nil (:cache_ttl curr-db))))))))))

(deftest reject-is-stub-in-create-test
  (testing "POST /api/database returns a 400 when :is_stub=true is in the request body (advanced-config only path)"
    (mt/with-model-cleanup [:model/Database]
      (with-redefs [driver/available?   (constantly true)
                    driver/can-connect? (constantly true)]
        (is (= "is_stub may not be set via the API"
               (mt/user-http-request :crowberto :post 400 "database"
                                     {:name    (mt/random-name)
                                      :engine  (u/qualified-name ::test-driver)
                                      :details {:db "my_db"}
                                      :is_stub true})))))))

(deftest connect-stub-database-test
  (testing "PUT /api/database/:id with connection details for a stub clears is_stub and restarts the initial sync"
    (mt/with-temporary-setting-values [disable-auto-sync true]
      (mt/with-temp [:model/Database {db-id :id} {:engine              :postgres
                                                  :details             {}
                                                  :is_stub             true
                                                  :initial_sync_status "complete"
                                                  :initial_sync_error  "stale"}]
        (with-redefs [driver/can-connect? (constantly true)]
          (api-update-database! 200 db-id {:details {:host "localhost" :dbname "prod"}}))
        (is (=? {:is_stub             false
                 :initial_sync_status "incomplete"
                 :initial_sync_error  nil}
                (t2/select-one :model/Database :id db-id)))))))

(deftest reject-is-stub-in-update-test
  (testing "PUT /api/database/:id returns a 400 when :is_stub=true is in the request body"
    (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
      (is (= "is_stub may not be set via the API"
             (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                   {:is_stub true})))
      (testing "the row is unchanged"
        (is (false? (t2/select-one-fn :is_stub :model/Database :id db-id))))))
  (testing "PUT /api/database/:id passes when :is_stub=false is in the body (no-op, matches default)"
    ;; Real callers often PUT the full database row (which includes :is_stub false) and the API
    ;; must not reject that.
    (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
      (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                            {:is_stub false :name "still-fine"})
      (is (= "still-fine" (t2/select-one-fn :name :model/Database :id db-id))))))

(deftest clear-is-stub-on-successful-main-connection-update-test
  (testing "PUT /api/database/:id with new :details clears :is_stub when the main connection test succeeds"
    (mt/with-temp [:model/Database {db-id :id} {:engine  ::test-driver
                                                :details {:db "old"}
                                                :is_stub true}]
      (with-redefs [driver/can-connect? (constantly true)]
        (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                              {:details {:db "new"}}))
      (is (false? (t2/select-one-fn :is_stub :model/Database :id db-id))))))

(deftest preserve-is-stub-when-main-details-unchanged-test
  (testing "PUT /api/database/:id that does not change :details leaves :is_stub untouched"
    (mt/with-temp [:model/Database {db-id :id} {:engine  ::test-driver
                                                :details {:db "x"}
                                                :is_stub true
                                                :name    "before"}]
      (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                            {:name "after"})
      (is (true? (t2/select-one-fn :is_stub :model/Database :id db-id))
          ":is_stub must stay true when the main connection is not re-tested"))))

(deftest preserve-is-stub-on-failed-main-connection-test
  (testing "PUT /api/database/:id with new :details whose connection FAILS leaves :is_stub true"
    (mt/with-temp [:model/Database {db-id :id} {:engine  ::test-driver
                                                :details {:db "old"}
                                                :is_stub true}]
      (with-redefs [driver/can-connect? (fn [& _] (throw (Exception. "nope")))]
        (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                              {:details {:db "new"}}))
      (is (true? (t2/select-one-fn :is_stub :model/Database :id db-id))))))

(def ^:private stub-healthcheck-message
  "This database has placeholder connection details. Replace that with actual connection details to make this connection Active.")

(defn- stub-database! [user expected-status-code db-id]
  (mt/user-http-request user :post expected-status-code (format "database/%d/stub" db-id)))

(deftest stub-database-test
  (testing "POST /api/database/:id/stub clears the connection details of a Database and keeps what it holds"
    (mt/with-temp [:model/Database {db-id :id}    {:engine              ::test-driver
                                                   :details             {:db "nest" :password "egg"}
                                                   :write_data_details  {:user "heron"}
                                                   :admin_details       {:user "osprey"}
                                                   :uploads_enabled     true
                                                   :uploads_schema_name "PUBLIC"
                                                   :dbms_version        {:flavor "Finch" :version "1.0"}
                                                   :timezone            "UTC"
                                                   :initial_sync_status "aborted"
                                                   :initial_sync_error  "the nest was empty"}
                   :model/Table    {table-id :id} {:db_id db-id}
                   :model/Field    {field-id :id} {:table_id table-id}
                   :model/Card     {card-id :id}  {:database_id db-id :table_id table-id}]
      (testing "the response is the Database as GET /api/database/:id returns it"
        (is (=? {:id db-id :is_stub true :details {} :can_upload false :schedules map? :can-manage true}
                (stub-database! :crowberto 200 db-id))))
      (is (=? {:details             {}
               :write_data_details  nil
               :admin_details       nil
               :is_stub             true
               :initial_sync_status "complete"
               :initial_sync_error  nil
               :dbms_version        nil
               :timezone            nil
               :uploads_enabled     false
               :uploads_schema_name nil}
              (t2/select-one :model/Database :id db-id)))
      (testing "its Table, its Field and a Card on it remain"
        (is (true? (:active (t2/select-one :model/Table :id table-id))))
        (is (t2/exists? :model/Field :id field-id))
        (is (= db-id (t2/select-one-fn :database_id :model/Card :id card-id))))
      (testing "the connection test answers the placeholder message without connecting"
        (with-redefs [driver/can-connect? (fn [& _] (throw (Exception. "connected")))]
          (is (= {:status "error" :message stub-healthcheck-message}
                 (mt/user-http-request :crowberto :get 200 (format "database/%d/healthcheck" db-id))))))
      (testing "a Database that is already a stub stays one"
        (is (=? {:id db-id :is_stub true :details {}}
                (stub-database! :crowberto 200 db-id))))
      (testing "connection details make it a Database to sync again"
        (mt/with-temporary-setting-values [disable-auto-sync true]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) {:details {:db "nest"}})))
        (is (=? {:details             {:db "nest"}
                 :is_stub             false
                 :initial_sync_status "incomplete"}
                (t2/select-one :model/Database :id db-id)))))))

(deftest stub-database-permissions-test
  (testing "POST /api/database/:id/stub"
    (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver :details {:db "nest"}}]
      (testing "refuses a user who is not a superuser"
        (is (= "You don't have permissions to do that."
               (stub-database! :rasta 403 db-id)))
        (is (=? {:details {:db "nest"} :is_stub false}
                (t2/select-one :model/Database :id db-id)))))
    (testing "answers 404 for no such Database"
      (stub-database! :crowberto 404 Integer/MAX_VALUE))
    (testing "refuses a user who is not a superuser before it says whether the Database exists"
      (stub-database! :rasta 403 Integer/MAX_VALUE))))

(deftest stub-database-settings-test
  (testing "POST /api/database/:id/stub turns off the settings that make Metabase connect on its own, and keeps the others"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {:host "localhost"}
                                                :settings {:database-enable-actions       true
                                                           :persist-models-enabled        true
                                                           :database-source-dataset-name "finches"}}]
      (stub-database! :crowberto 200 db-id)
      (is (= {:database-source-dataset-name "finches"}
             (t2/select-one-fn :settings :model/Database :id db-id))))))

(deftest stub-database-clears-stub-with-details-test
  (testing "POST /api/database/:id/stub clears the connection details a stub has, and leaves it a stub"
    (mt/with-temp [:model/Database {db-id :id} {:engine  ::test-driver
                                                :details {:db "nest"}
                                                :is_stub true}]
      (stub-database! :crowberto 200 db-id)
      (is (=? {:details {} :is_stub true}
              (t2/select-one :model/Database :id db-id))))))

(deftest stub-database-deletes-secrets-test
  (testing "POST /api/database/:id/stub deletes the Secrets that each set of connection details of the Database refers to"
    (let [secret {:kind :pem-cert :value "feather" :creator_id (mt/user->id :crowberto)}]
      (mt/with-temp [:model/Secret   {secret-id :id}       (assoc secret :name "root cert")
                     :model/Secret   {write-secret-id :id} (assoc secret :name "write root cert")
                     :model/Secret   {admin-secret-id :id} (assoc secret :name "admin root cert")
                     :model/Database {db-id :id}           {:engine             :postgres
                                                            :details            {:host             "localhost"
                                                                                 :ssl-root-cert-id secret-id}
                                                            :write_data_details {:ssl-root-cert-id write-secret-id}
                                                            :admin_details      {:ssl-root-cert-id admin-secret-id}}]
        (stub-database! :crowberto 200 db-id)
        (is (= {} (t2/select-one-fn :details :model/Database :id db-id)))
        (is (not (t2/exists? :model/Secret :id [:in [secret-id write-secret-id admin-secret-id]])))))))

(driver/register! ::notified-driver, :parent ::test-driver)

(def ^:private notified-databases
  "The Databases that [[driver/notify-database-updated]] got for `::notified-driver`."
  (atom []))

(defmethod driver/notify-database-updated ::notified-driver
  [_driver database]
  (swap! notified-databases conj database))

(deftest stub-database-releases-connections-test
  (testing "Stubbing a Database, once the outermost transaction commits"
    (with-db-scheduler-setup!
      ;; created outside `mt/with-temp`, whose transaction never commits
      (mt/with-model-cleanup [:model/Database]
        (let [db (first (database/create-databases! [{:name    (mt/random-name)
                                                      :engine  ::notified-driver
                                                      :details {:db "nest"}}]))]
          (sync-databases-trigger/check-and-schedule-tasks-for-db! db)
          (is (seq (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (reset! notified-databases [])
          (t2/with-transaction [_conn]
            (database/stub-databases! [(:id db)])
            (testing "before the commit, only the update event has told the driver, and the sync is still scheduled"
              (is (= [[(:id db) {}]]
                     (mapv (juxt :id :details) @notified-databases)))
              (is (seq (task.sync-databases-test/query-all-db-sync-triggers-name db)))))
          (testing "tells the driver again after the commit, and never gives it the connection details"
            (is (= [[(:id db) {}] [(:id db) {}]]
                   (mapv (juxt :id :details) @notified-databases))))
          (testing "unschedules its sync after the commit"
            (is (empty? (task.sync-databases-test/query-all-db-sync-triggers-name db)))))))))

(deftest stub-database-refusals-test
  (testing "POST /api/database/:id/stub answers 400 for a Database that cannot be a stub"
    (mt/with-temp [:model/Database {sample-id :id}      {:engine ::test-driver :is_sample true}
                   :model/Database {audit-id :id}       {:engine ::test-driver :is_audit true}
                   :model/Database {attached-id :id}    {:engine ::test-driver :is_attached_dwh true}
                   :model/Database {router-id :id}      {:engine ::test-driver}
                   :model/Database {destination-id :id} {:engine ::test-driver :router_database_id router-id}]
      (doseq [[db-id message] {sample-id      "The sample database cannot be turned into a stub."
                               audit-id       "The audit database cannot be turned into a stub."
                               attached-id    "An attached data warehouse cannot be turned into a stub."
                               router-id      "A database with destination databases cannot be turned into a stub."
                               destination-id "A destination database cannot be turned into a stub."}]
        (testing message
          (is (= message (stub-database! :crowberto 400 db-id)))
          (is (false? (t2/select-one-fn :is_stub :model/Database :id db-id))))))))

(deftest stub-database-refuses-router-without-destinations-test
  (when config/ee-available?
    (testing "POST /api/database/:id/stub answers 400 for a Database with database routing enabled and no destination"
      (mt/with-temp [:model/Database       {db-id :id} {:engine ::test-driver :details {:db "nest"}}
                     :model/DatabaseRouter _           {:database_id db-id :user_attribute "flock"}]
        (is (= "A database with database routing enabled cannot be turned into a stub."
               (stub-database! :crowberto 400 db-id)))
        (is (=? {:details {:db "nest"} :is_stub false}
                (t2/select-one :model/Database :id db-id)))))))

(def ^:private connection-tests
  "How many times [[driver/can-connect?]] was called for `::connection-tests-driver`."
  (atom 0))

(driver/register! ::connection-tests-driver
                  :parent ::test-driver
                  :abstract? true)

(defmethod driver/can-connect? ::connection-tests-driver
  [_ _]
  (swap! connection-tests inc)
  true)

(def ^:private stub-message
  "This database is a placeholder with no connection details, so Metabase does not connect to it.")

(deftest stub-database-connection-test-refused-test
  (testing "Each sync that starts with a connection test refuses or skips a stub database without testing it"
    (mt/with-temp [:model/Database {db-id :id} {:engine ::connection-tests-driver :details {} :is_stub true}
                   :model/Table    table       {:db_id db-id}
                   :model/Field    field       {:table_id (:id table)}]
      (reset! connection-tests 0)
      (testing "POST /api/database/:id/sync_schema"
        (mt/with-premium-features #{:audit-app}
          (is (= stub-message (mt/user-http-request :crowberto :post 422 (format "database/%d/sync_schema" db-id))))
          (testing "records no manual sync"
            (is (nil? (mt/latest-audit-log-entry "database-manual-sync" db-id))))))
      (testing "POST /api/table/:id/sync_schema"
        (is (= stub-message (mt/user-http-request :crowberto :post 422 (format "table/%d/sync_schema" (:id table))))))
      (testing "POST /api/data-studio/table/sync-schema"
        (is (= stub-message
               (mt/user-http-request :crowberto :post 422 "data-studio/table/sync-schema" {:database_ids [db-id]}))))
      (testing "syncing unhidden tables"
        ;; inline, so the task sees the temp rows
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f] (f))]
          (sync/sync-tables-in-background! [table])))
      (testing "refingerprinting a field"
        (is (= :sync/no-connection (sync/refingerprint-field! field))))
      (is (zero? @connection-tests)))))

(deftest reject-sample-database-edit-test
  (testing "PUT /api/database/:id rejects any edit to the sample database"
    (mt/with-temp [:model/Database {db-id :id} {:engine    ::test-driver
                                                :is_sample true
                                                :name      "Sample Database"}]
      (is (= "The sample database cannot be edited."
             (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                   {:name "New Name"})))
      (testing "a user who cannot write the database is refused first"
        (mt/user-http-request :rasta :put 403 (format "database/%d" db-id) {:name "New Name"}))
      (testing "the row is unchanged"
        (is (= "Sample Database" (t2/select-one-fn :name :model/Database :id db-id))))
      (testing "the guard is lifted when test endpoints are enabled (e2e tests edit the sample database)"
        (mt/with-temp-env-var-value! [mb-enable-test-endpoints "true"]
          (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                {:name "New Name"})
          (is (= "New Name" (t2/select-one-fn :name :model/Database :id db-id))))))))

(deftest database-modifiability-flags-test
  (testing "GET /api/database/:id returns the is_sample and is_attached_dwh flags the admin UI uses to disable editing"
    (testing "sample database"
      (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver, :is_sample true}]
        (let [db (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
          (is (true? (:is_sample db)))
          (is (false? (:is_attached_dwh db))))))
    (testing "attached DWH"
      (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver, :is_attached_dwh true}]
        (let [db (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
          (is (true? (:is_attached_dwh db)))
          (is (false? (:is_sample db))))))
    (testing "ordinary database is editable (both flags false)"
      (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
        (let [db (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
          (is (false? (:is_sample db)))
          (is (false? (:is_attached_dwh db))))))))

(deftest update-database-provider-name-test
  (testing "PUT /api/database/:id"
    (testing "`provider_name` in the request is ignored, since it is derived from the engine and the host"
      (mt/with-temp [:model/Database {db-id :id} {:engine ::test-driver}]
        (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) {:provider_name "AWS RDS"})
        (is (nil? (t2/select-one-fn :provider_name :model/Database :id db-id)))))))

(deftest update-database-audit-log-test
  (testing "Check that we get audit log entries that match the db when updating a Database"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Database {db-id :id}]
        (with-redefs [driver/can-connect? (constantly true)]
          (is (= "Original Database Name" (:name (api-update-database! 200 db-id {:name "Original Database Name"})))
              "A db update occured")
          (is (= "Updated Database Name" (:name (api-update-database! 200 db-id {:name "Updated Database Name"})))
              "A db update occured")
          (let [audit-log-entry (mt/latest-audit-log-entry)]
            (is (partial=
                 {:previous {:name "Original Database Name"}
                  :new      {:name "Updated Database Name"}}
                 (:details audit-log-entry)))))))))

(deftest disallow-updating-h2-database-details-test
  (testing "PUT /api/database/:id"
    (letfn [(update! [db request-body]
              (mt/user-http-request :crowberto :put 400 (str "database/" (u/the-id db)) request-body))]
      (mt/with-temp [:model/Database db {:name    (mt/random-name)
                                         :details (:details (mt/db))
                                         :engine  :postgres}]
        (testing "Don't allow changing engine to H2"
          (is (= {:message "H2 is not supported as a data warehouse"}
                 (update! db {:engine :h2})))
          (is (= :postgres
                 (t2/select-one-fn :engine :model/Database :id (u/the-id db))))))
      (mt/with-temp [:model/Database db {:name    (mt/random-name)
                                         :details (:details (mt/db))
                                         :engine  :h2}]
        (testing "Don't allow editing H2 connection details"
          (is (= {:message "H2 is not supported as a data warehouse"}
                 (update! db {:details {:db "mem:test-data;USER=GUEST;PASSWORD=guest;WHATEVER=true"}})))
          (is (= (:details db)
                 (t2/select-one-fn :details :model/Database :id (u/the-id db)))))))))

(deftest enable-model-actions-with-user-controlled-scheduling-test
  (testing "Should be able to enable/disable actions for a database with user-controlled scheduling (metabase#30699)"
    (mt/with-temp [:model/Database {db-id :id} {:details  {:let-user-control-scheduling true}
                                                :settings {:database-enable-actions true}}]
      (is (false? (get-in (mt/user-http-request :crowberto
                                                :put 200
                                                (format "database/%s" db-id)
                                                {:settings {:database-enable-actions false}})
                          [:settings :database-enable-actions])))
      (is (true? (get-in (mt/user-http-request :crowberto
                                               :put 200
                                               (format "database/%s" db-id)
                                               {:settings {:database-enable-actions true}})
                         [:settings :database-enable-actions]))))))

(deftest update-database-settings-only-validates-changed-settings-test
  (testing "PUT /api/database/:id only validates settings that are being changed"
    (testing "should not validate existing settings that aren't being changed"
      ;; api-test-disabled-for-database is always disabled, so it would fail validation if we tried to validate it
      ;; Here we create a database with that setting already set, then update a different setting.
      ;; If validation happens on all settings, it would fail. If it only validates changed settings, it should succeed.
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :settings {:api-test-disabled-for-database true
                                                             :database-enable-actions        false}}]
        (is (= {:api-test-disabled-for-database true
                :database-enable-actions        true}
               (:settings (mt/user-http-request :crowberto :put 200
                                                (format "database/%s" db-id)
                                                {:settings {:database-enable-actions true}}))))))
    (testing "should not validate settings where the value hasn't changed"
      ;; Same setup, but we set the same value as before - should skip validation
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :settings {:api-test-disabled-for-database true}}]
        (is (= {:api-test-disabled-for-database true}
               (:settings (mt/user-http-request :crowberto :put 200
                                                (format "database/%s" db-id)
                                                {:settings {:api-test-disabled-for-database true}}))))))
    (testing "should still validate settings that are actually being changed to a new value"
      ;; If we try to change api-test-disabled-for-database to a different value, it should fail validation
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :settings {:api-test-disabled-for-database false}}]
        (is (= "Setting api-test-disabled-for-database is not enabled for this database"
               (mt/user-http-request :crowberto :put 400
                                     (format "database/%s" db-id)
                                     {:settings {:api-test-disabled-for-database true}})))))
    (testing "should not validate settings being reset to nil (default)"
      ;; Resetting a setting to nil should always be allowed, even if the setting would fail validation
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :settings {:api-test-disabled-for-database true}}]
        (is (= {}
               (:settings (mt/user-http-request :crowberto :put 200
                                                (format "database/%s" db-id)
                                                {:settings {:api-test-disabled-for-database nil}}))))))
    (testing "should not validate settings being reset to default value (literally)"
      ;; Resetting a setting to default should always be allowed, even if the setting would fail validation
      (mt/with-temp [:model/Database {db-id :id} {:engine   :h2
                                                  :settings {:api-test-disabled-for-database true}}]
        (is (= {:api-test-disabled-for-database false}
               (:settings (mt/user-http-request :crowberto :put 200
                                                (format "database/%s" db-id)
                                                {:settings {:api-test-disabled-for-database false}}))))))))

(deftest update-database-whose-driver-lacks-stored-setting-feature-test
  (testing "PUT /api/database/:id saves a database whose stored setting needs a driver feature it lacks (metabase#68629)"
    (mt/with-temp [:model/Database {db-id :id :as db} {:engine   :h2
                                                       :settings {:database-enable-actions true}}]
      (tx/with-driver-supports-feature! [:h2 :actions false]
        (is (false? (driver.u/supports? :h2 :actions db)))
        (testing "when it is renamed"
          (is (=? {:name     "Renamed"
                   :settings {:database-enable-actions true}}
                  (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) {:name "Renamed"}))))
        (testing "when the engine and the stored settings are sent back, as the admin form does"
          (is (=? {:name "Saved"}
                  (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                        {:name     "Saved"
                                         :engine   "h2"
                                         :settings {:database-enable-actions true}}))))
        (testing "when the setting is turned off"
          (is (=? {:settings {:database-enable-actions false}}
                  (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                        {:settings {:database-enable-actions false}}))))
        (testing "but not when the setting is turned on again"
          (is (= "Setting database-enable-actions requires driver feature :actions, but the database does not support it"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:settings {:database-enable-actions true}}))))))))

(deftest ^:mb/driver-tests update-database-enable-actions-open-connection-test
  (testing "Updating a database's `database-enable-actions` setting shouldn't close existing connections (metabase#27877)"
    (mt/test-drivers (filter #(isa? driver/hierarchy % :sql-jdbc)
                             (mt/normal-drivers-with-feature :actions :test/dynamic-dataset-loading))
      (let [;; 1. create a database and sync
            database-name      (u.random/random-name)
            empty-dbdef        {:database-name database-name}
            _                  (tx/create-db! driver/*driver* empty-dbdef)
            connection-details (tx/dbdef->connection-details driver/*driver* :db empty-dbdef)
            db                 (first (t2/insert-returning-instances! :model/Database {:name    database-name
                                                                                       :engine  (u/qualified-name driver/*driver*)
                                                                                       :details connection-details}))
            _                  (sync/sync-database! (:id db))
            ;; 2. start a long running process on another thread that uses a connection
            connections-stay-open? (future
                                     (sql-jdbc.execute/do-with-connection-with-options
                                      driver/*driver*
                                      (driver.u/ensure-lib-database db)
                                      nil
                                      (fn [^Connection conn]
                                        ;; sleep long enough to make sure the PUT request below finishes processing,
                                        ;; including any async operations that it might trigger
                                        (Thread/sleep 1000)
                                        ;; test the connection is open by executing a query
                                        (try
                                          (let [stmt      (.createStatement conn)
                                                resultset (.executeQuery stmt "SELECT 1")]
                                            (.next resultset))
                                          (catch Exception _e
                                            false)))))]
        ;; 3. update the database's `database-enable-actions` setting
        (mt/user-http-request :crowberto :put 200 (format "database/%d" (u/the-id db))
                              {:settings {:database-enable-actions true}})
        ;; 4. test the connection was still open at the end of it of the long running process
        (is (true? @connections-stay-open?))
        (tx/destroy-db! driver/*driver* empty-dbdef)))))

(deftest ^:parallel fetch-database-metadata-test
  (testing "GET /api/database/:id/metadata"
    (is (= (merge (dissoc (db-details) :details :write_data_details :admin_details :initial_sync_error
                          :router_user_attribute :router_anonymous_access_granted)
                  {:engine        "h2"
                   :name          "test-data (h2)"
                   :features      (map u/qualified-name (driver.u/features :h2 (mt/db)))
                   :tables        [(merge
                                    (mt/obj->json->obj (mt/object-defaults :model/Table))
                                    (t2/select-one [:model/Table :created_at :updated_at :is_writable] :id (mt/id :categories))
                                    {:schema              "PUBLIC"
                                     :name                "CATEGORIES"
                                     :display_name        "Categories"
                                     :entity_type         "entity/GenericTable"
                                     :initial_sync_status "complete"
                                     :data_layer          "internal"
                                     :fields              [(merge
                                                            (field-details (t2/select-one :model/Field :id (mt/id :categories :id)))
                                                            {:table_id          (mt/id :categories)
                                                             :semantic_type     "type/PK"
                                                             :name              "ID"
                                                             :display_name      "ID"
                                                             :database_type     "BIGINT"
                                                             :base_type         "type/BigInteger"
                                                             :effective_type    "type/BigInteger"
                                                             :visibility_type   "normal"
                                                             :has_field_values  "none"
                                                             :database_position 0
                                                             :database_required false
                                                             ;; Index sync is turned off across the application as it is not used ATM.
                                                             #_#_:database_indexed  true
                                                             :database_is_auto_increment true
                                                             :database_is_generated      false
                                                             :database_is_nullable       false
                                                             :database_is_pk             true})
                                                           (merge
                                                            (field-details (t2/select-one :model/Field :id (mt/id :categories :name)))
                                                            {:table_id          (mt/id :categories)
                                                             :semantic_type     "type/Name"
                                                             :name              "NAME"
                                                             :display_name      "Name"
                                                             :database_type     "CHARACTER VARYING"
                                                             :base_type         "type/Text"
                                                             :effective_type    "type/Text"
                                                             :visibility_type   "normal"
                                                             :has_field_values  "list"
                                                             :database_position 1
                                                             :database_required true
                                                             ;; Index sync is turned off across the application as it is not used ATM.
                                                             #_#_:database_indexed  false
                                                             :database_is_auto_increment false
                                                             :database_is_generated      false
                                                             :database_is_nullable       false
                                                             :database_is_pk             nil})]
                                     :segments     []
                                     :metrics      []
                                     :id           (mt/id :categories)
                                     :db_id        (mt/id)})]})
           (let [resp (mt/derecordize (mt/user-http-request :rasta :get 200 (format "database/%d/metadata" (mt/id))))]
             (assoc resp :tables (filter #(= "CATEGORIES" (:name %)) (:tables resp))))))))

(deftest fetch-database-metadata-primes-table-perms-cache-test
  (testing "GET /api/database/:id/metadata primes the table-perms cache before its per-table read checks"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t1"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t2"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t3"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t4"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t5"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t6"}]
      (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
      (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder)
      (let [tables (:tables (mt/user-http-request :rasta :get 200 (format "database/%d/metadata" db-id)))]
        (is (= #{"t1" "t2" "t3" "t4" "t5" "t6"} (set (map :name tables)))
            "every table is returned to a non-admin user with table-granular perms, without tripping the backstop")))))

(deftest fetch-database-metadata-metrics-statement-count-test
  (testing "GET /api/database/:id/metadata takes as many statements for many tables with a metric as for few, as a non-admin"
    (let [metadata! (fn [n]
                      (mt/with-temp [:model/Database {db-id :id} {}]
                        (mt/with-model-cleanup [:model/Card]
                          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
                          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder)
                          (doseq [i (range n)]
                            (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :schema "public" :name (str "t" i) :active true})
                                  _        (t2/insert! :model/Field {:table_id table-id :name "id" :base_type :type/Integer
                                                                     :database_type "INTEGER"})
                                  mp       (lib-be/application-database-metadata-provider db-id)]
                              (t2/insert! :model/Card (merge (mt/with-temp-defaults :model/Card)
                                                             {:name          (str "metric " i)
                                                              :type          :metric
                                                              :database_id   db-id
                                                              :dataset_query (lib/aggregate (lib/query mp (lib.metadata/table mp table-id))
                                                                                            (lib/count))}))))
                          (t2/with-call-count [call-count]
                            (is (= n (count (mapcat :metrics (:tables (mt/user-http-request :rasta :get 200 (format "database/%d/metadata" db-id)))))))
                            (call-count)))))]
      (metadata! 1)
      (is (= (metadata! 2) (metadata! 6))))))

(deftest fetch-database-fields-test
  (letfn [(f [fields] (m/index-by #(str (:table_name %) "." (:name %)) fields))]
    (testing "GET /api/database/:id/fields"
      (is (partial= {"VENUES.ID"        {:name "ID" :display_name "ID"
                                         :table_name "VENUES"}
                     "CHECKINS.USER_ID" {:name "USER_ID" :display_name "User ID"
                                         :table_name "CHECKINS"}}
                    (f (mt/user-http-request :rasta :get 200 (format "database/%d/fields" (mt/id))))))
      (testing "shows display names"
        (mt/with-temp [:model/Table {t-id :id} {:name "FOO_TABLE" :display_name "irrelevant"
                                                :db_id (mt/id)}
                       :model/Field _ {:name "F_NAME" :display_name "user editable"
                                       :table_id t-id}]
          (is (partial= {"FOO_TABLE.F_NAME" {:name "F_NAME" :display_name "user editable"
                                             :table_name "FOO_TABLE"}}
                        (f (mt/user-http-request :rasta :get 200 (format "database/%d/fields" (mt/id)))))))))))

(deftest fetch-database-metadata-include-hidden-test
  ;; NOTE: test for the exclude_uneditable parameter lives in metabase-enterprise.advanced-permissions.common-test
  (mt/with-temp-vals-in-db :model/Table (mt/id :categories) {:data_layer :hidden}
    (mt/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type "sensitive"}
      (let [metadata           (fn [user & params]
                                 (apply mt/user-http-request user :get 200 (format "database/%d/metadata" (mt/id)) params))
            table-names        (fn [{:keys [tables]}]
                                 (set (map :name tables)))
            venues-field-names (fn [{:keys [tables]}]
                                 (->> tables
                                      (filter #(= "VENUES" (:name %)))
                                      first
                                      :fields
                                      (map :name)
                                      set))]
        (testing "GET /api/database/:id/metadata excludes hidden tables and sensitive fields"
          (let [response (metadata :rasta)]
            (is (not (contains? (table-names response) "CATEGORIES")))
            (is (not (contains? (venues-field-names response) "PRICE")))))
        (testing "GET /api/database/:id/metadata?include_hidden=true includes hidden tables but not sensitive fields"
          (let [response (metadata :crowberto :include_hidden true)]
            (is (contains? (table-names response) "CATEGORIES"))
            (is (not (contains? (venues-field-names response) "PRICE")))))
        (testing "GET /api/database/:id/metadata?include_sensitive_fields=true"
          (testing "includes sensitive fields for users who can edit the data model"
            (is (contains? (venues-field-names (metadata :crowberto :include_sensitive_fields true)) "PRICE")))
          (testing "does not include sensitive fields for other users"
            (is (not (contains? (venues-field-names (metadata :rasta :include_sensitive_fields true)) "PRICE")))))))))

(deftest fetch-database-metadata-remove-inactive-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    _ {:db_id db-id, :active false}]
    (testing "GET /api/database/:id/metadata?include_hidden=true"
      (let [tables (->> (mt/user-http-request :rasta :get 200 (format "database/%d/metadata?remove_inactive=true" db-id))
                        :tables)]
        (is (= () tables))))))

(deftest fetch-database-metadata-skip-fields-test
  (mt/with-empty-h2-app-db!
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table table {:db_id db-id}
                   :model/Field _ {:table_id (u/the-id table)}]
      (testing "GET /api/database/:id/metadata?skip_fields=true"
        (let [table (->> (mt/user-http-request :rasta :get 200 (format "database/%d/metadata?skip_fields=true" db-id))
                         :tables
                         first)]
          (is (not (contains? table :fields))))))))

(deftest oss-include-editable-data-model-fails-closed-test
  (testing "without the advanced-permissions feature, include_editable_data_model must not bypass the read check"
    ;; `include_editable_data_model=true` tells the API to skip the query-access check and run the
    ;; data-model-perms check instead. Only EE with an advanced-permissions token grants non-admins any
    ;; data-model perms; every other build (OSS, or EE without the token) runs the OSS `defenterprise`
    ;; implementation, which has to fail closed -- admins only.
    (mt/with-premium-features #{}
      (mt/with-no-data-perms-for-all-users!
        (testing "non-admin"
          (testing "GET /api/database"
            (is (empty? (filter #(= (mt/id) (:id %))
                                (:data (mt/user-http-request :rasta :get 200
                                                             "database?include_editable_data_model=true"))))))
          (testing "GET /api/database/:id"
            (mt/user-http-request :rasta :get 403
                                  (format "database/%d?include_editable_data_model=true" (mt/id))))
          (testing "GET /api/database/:id/metadata"
            (mt/user-http-request :rasta :get 403
                                  (format "database/%d/metadata?include_editable_data_model=true&include_hidden=true"
                                          (mt/id))))
          (testing "GET /api/database/:id/schemas"
            (is (= [] (mt/user-http-request :rasta :get 200
                                            (format "database/%d/schemas?include_editable_data_model=true" (mt/id))))))
          (testing "GET /api/database/:id/schema/:schema"
            (mt/user-http-request :rasta :get 404
                                  (format "database/%d/schema/PUBLIC?include_editable_data_model=true" (mt/id))))
          (testing "GET /api/database/:id/idfields"
            (mt/user-http-request :rasta :get 403
                                  (format "database/%d/idfields?include_editable_data_model=true" (mt/id)))))
        (testing "admins are unaffected"
          (is (some #(= (mt/id) (:id %))
                    (:data (mt/user-http-request :crowberto :get 200
                                                 "database?include_editable_data_model=true"))))
          (is (seq (:tables (mt/user-http-request :crowberto :get 200
                                                  (format "database/%d/metadata?include_editable_data_model=true"
                                                          (mt/id))))))
          (is (= ["PUBLIC"] (mt/user-http-request :crowberto :get 200
                                                  (format "database/%d/schemas?include_editable_data_model=true"
                                                          (mt/id)))))
          (is (seq (mt/user-http-request :crowberto :get 200
                                         (format "database/%d/schema/PUBLIC?include_editable_data_model=true"
                                                 (mt/id)))))
          (is (seq (mt/user-http-request :crowberto :get 200
                                         (format "database/%d/idfields?include_editable_data_model=true"
                                                 (mt/id))))))))))

(deftest ^:parallel autocomplete-suggestions-test
  (let [prefix-fn (fn [db-id prefix]
                    (mt/user-http-request :rasta :get 200
                                          (format "database/%d/autocomplete_suggestions" db-id)
                                          :prefix prefix))]
    (testing "GET /api/database/:id/autocomplete_suggestions"
      (doseq [[prefix expected] {"u"   [["USERS" "Table"]
                                        ["USER_ID" "CHECKINS :type/Integer :type/FK"]
                                        ["USER_ID" "ORDERS :type/Integer :type/FK"]]
                                 "c"   [["CATEGORIES" "Table"]
                                        ["CHECKINS" "Table"]
                                        ["CATEGORY" "PRODUCTS :type/Text :type/Category"]
                                        ["CATEGORY_ID" "VENUES :type/Integer :type/FK"]
                                        ["CITY" "PEOPLE :type/Text :type/City"]
                                        ["CREATED_AT" "ORDERS :type/DateTimeWithLocalTZ :type/CreationTimestamp"]
                                        ["CREATED_AT" "PEOPLE :type/DateTimeWithLocalTZ :type/CreationTimestamp"]
                                        ["CREATED_AT" "PRODUCTS :type/DateTimeWithLocalTZ :type/CreationTimestamp"]
                                        ["CREATED_AT" "REVIEWS :type/DateTimeWithLocalTZ :type/CreationTimestamp"]]
                                 "cat" [["CATEGORIES" "Table"]
                                        ["CATEGORY" "PRODUCTS :type/Text :type/Category"]
                                        ["CATEGORY_ID" "VENUES :type/Integer :type/FK"]]}]
        (is (= expected (prefix-fn (mt/id) prefix)))))))

(deftest autocomplete-suggestions-honors-user-set-semantic-type-and-visibility-test
  (testing "GET /api/database/:id/autocomplete_suggestions honors the user's semantic_type/visibility_type"
    (let [field-id  (mt/id :venues :price)
          base-type (t2/select-one-fn :base_type :model/Field :id field-id)
          venues-row (fn [] (first (filter (fn [[_ desc]] (str/starts-with? desc "VENUES "))
                                           (mt/user-http-request :rasta :get 200
                                                                 (format "database/%d/autocomplete_suggestions" (mt/id))
                                                                 :prefix "price"))))]
      (mt/with-temp-vals-in-db :model/Field field-id (select-keys (t2/select-one :model/Field :id field-id)
                                                                  [:semantic_type :visibility_type])
        (testing "a user-set semantic_type replaces the sync value"
          (try
            (field-user-settings/upsert-field-user-settings! {:id field-id} {:semantic_type :type/Currency})
            (is (= ["PRICE" (str "VENUES " base-type " :type/Currency")] (venues-row)))
            (finally
              (field-user-settings/delete-field-user-settings! (field-user-settings/ids-of-fields [field-id])))))
        (testing "a user-set sensitive visibility_type hides the Field"
          (try
            (field-user-settings/upsert-field-user-settings! {:id field-id} {:visibility_type :sensitive})
            (is (nil? (venues-row)))
            (finally
              (field-user-settings/delete-field-user-settings! (field-user-settings/ids-of-fields [field-id])))))))))

(deftest ^:parallel autocomplete-suggestions-test-2
  (testing "GET /api/database/:id/autocomplete_suggestions"
    (testing " returns sane Cache-Control headers"
      (is (=? {"Cache-Control" "public, max-age=60"
               "Vary"          "Cookie"}
              (-> (client/client-full-response (test.users/username->token :rasta) :get 200
                                               (format "database/%s/autocomplete_suggestions" (mt/id))
                                               :prefix "u")
                  :headers))))))

(deftest autocomplete-suggestions-test-3
  (let [prefix-fn (fn [db-id prefix]
                    (mt/user-http-request :rasta :get 200
                                          (format "database/%d/autocomplete_suggestions" db-id)
                                          :prefix prefix))
        substring-fn (fn [db-id search]
                       (mt/user-http-request :rasta :get 200
                                             (format "database/%d/autocomplete_suggestions" db-id)
                                             :substring search))]
    (testing "GET /api/database/:id/autocomplete_suggestions"
      (testing " handles large numbers of tables and fields sensibly with prefix"
        (mt/with-model-cleanup [:model/Field :model/Table :model/Database]
          (mt/with-temp [:model/Database tmp-db {:name "Temp Autocomplete Pagination DB" :engine "h2"}]
            ;; insert more than 50 temporary tables and fields
            (doseq [i (range 60)]
              (let [tmp-tbl (first (t2/insert-returning-instances! :model/Table {:name (format "My Table %d" i) :db_id (u/the-id tmp-db) :active true}))]
                (t2/insert! :model/Field {:name (format "My Field %d" i) :table_id (u/the-id tmp-tbl) :base_type "type/Text" :database_type "varchar"})))
            ;; for each type-specific prefix, we should get 50 fields
            (is (= 50 (count (prefix-fn (u/the-id tmp-db) "My Field"))))
            (is (= 50 (count (prefix-fn (u/the-id tmp-db) "My Table"))))
            (let [my-results (prefix-fn (u/the-id tmp-db) "My")]
              ;; for this prefix, we should a mixture of 25 fields and 25 tables
              (is (= 50 (count my-results)))
              (is (= 25 (-> (filter #(str/starts-with? % "My Field") (map first my-results))
                            count)))
              (is (= 25 (-> (filter #(str/starts-with? % "My Table") (map first my-results))
                            count))))
            (testing " behaves differently with search and prefix query params"
              (is (= 0 (count (prefix-fn (u/the-id tmp-db) "a"))))
              (is (= 50 (count (substring-fn (u/the-id tmp-db) "a"))))
              ;; setting both uses search:
              (is (= 50 (count (mt/user-http-request :rasta :get 200
                                                     (format "database/%d/autocomplete_suggestions" (u/the-id tmp-db))
                                                     :prefix "a"
                                                     :substring "a")))))))))))

(deftest card-autocomplete-suggestions-test
  (testing "GET /api/database/:id/card_autocomplete_suggestions"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name "Maz Analytics"}])]
        (mt/with-temp [:model/Card       card-1     (card-with-native-query "Maz Quote Views Per Month" :collection_id (:id collection))
                       :model/Card       card-2     (card-with-native-query "Maz Quote Views Per Day" :type :model)
                       :model/Card       card-3     (card-with-native-query "Maz Quote Views Per Day")]
          (let [card->result {card-1 (assoc (select-keys card-1 [:id :name]) :type "question", :collection_name (:name collection))
                              card-2 (assoc (select-keys card-2 [:id :name]) :type "model", :collection_name nil)
                              card-3 (assoc (select-keys card-3 [:id :name]) :type "question", :collection_name nil)}]
            (testing "exclude cards without perms"
              (mt/with-non-admin-groups-no-root-collection-perms
                (is (= [(card->result card-1)]
                       (mt/user-http-request :rasta :get 200
                                             (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                             :query "maz"))))
              (testing "cards should match the query"
                (doseq [[query expected-cards] [; in all these queries, card-2 should be first because it's a model,
                                                ; followed by card-3 because it's created more recently than card-1
                                                ["QUOTE-views" [card-2 card-3 card-1]]
                                                ["per-day" [card-2 card-3]]
                                                [(str (:id card-1)) [card-1]]
                                                [(str (:id card-2) "-maz") [card-2]]
                                                [(str (:id card-2) "-kyle") []]]]
                  (testing (format "query = %s" query)
                    (is (= (map card->result expected-cards)
                           (mt/user-http-request :rasta :get 200
                                                 (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                                 :query query))))))))
          (testing "should reject requests for databases for which the user has no perms"
            (mt/with-temp [:model/Database {database-id :id} {}
                           :model/Card     _ (card-with-native-query "Maz Quote Views Per Month" :database_id database-id)] {}
              (mt/with-no-data-perms-for-all-users!
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :get 403
                                             (format "database/%d/card_autocomplete_suggestions" database-id)
                                             :query "maz")))))))))))

(driver/register! ::no-nested-query-support
                  :parent :sql-jdbc
                  :abstract? true)

(defmethod driver/database-supports? [::no-nested-query-support :nested-queries] [_driver _feature _db] false)

(defn- get-all
  ([endpoint existing-ids]
   (get-all :rasta endpoint existing-ids))
  ([user endpoint existing-ids]
   (let [new?        (complement (set existing-ids))
         dbs         (->> (mt/user-http-request user :get 200 endpoint)
                          :data
                          (filter (comp new? :id)))]
     {:data  dbs
      :total (count dbs)})))

(deftest ^:parallel databases-list-test
  (testing "GET /api/database"
    (testing "Test that we can get all the DBs (ordered by name, then driver)"
      (testing "Database details/settings *should not* come back for Rasta since she's not a superuser"
        (let [expected-keys (-> #{:features :native_permissions :can_upload :router_user_attribute
                                  :router_anonymous_access_granted :transforms_permissions}
                                (into (keys (t2/select-one :model/Database :id (mt/id))))
                                (disj :details :write_data_details :admin_details :initial_sync_error))]
          (doseq [db (:data (mt/user-http-request :rasta :get 200 "database"))]
            (testing (format "Database %s %d %s" (:engine db) (u/the-id db) (pr-str (:name db)))
              (is (= expected-keys
                     (set (keys db)))))))))))

(deftest databases-list-transforms-permissions-test
  (testing "GET /api/database gives each Database the transforms permission that the current user has on it"
    (mt/with-temp [:model/Database         {granted-id :id} {}
                   :model/Database         {denied-id :id}  {}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id group-id}]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-data-analyst-role! (mt/user->id :rasta)
          (doseq [db-id [granted-id denied-id]]
            (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
            (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder-and-native))
          (data-perms/set-database-permission! group-id granted-id :perms/transforms :yes)
          (data-perms/set-database-permission! group-id denied-id :perms/transforms :no)
          (let [dbs (->> (mt/user-http-request :rasta :get 200 "database")
                         :data
                         (filter (comp #{granted-id denied-id} :id))
                         (map (juxt :id :transforms_permissions))
                         (into {}))]
            (is (= {granted-id "write"
                    denied-id  "none"}
                   dbs))))))))

(defn- database-list-call-count
  "The number of app-db queries a `GET /api/database` by Rasta makes once its caches are warm."
  []
  ;; The first request fills caches that outlive it, so only the second one counts.
  (mt/user-http-request :rasta :get 200 "database")
  (t2/with-call-count [call-count]
    (mt/user-http-request :rasta :get 200 "database")
    (call-count)))

;; Not ^:parallel: `GET /api/database` lists every Database in the app DB, so Databases that concurrently running
;; tests create or delete (and any caches they invalidate) can change the query count between the warm-up request
;; and the counted one.
(deftest ^:synchronized databases-caching
  (testing "GET /api/database"
    (testing "Testing that listing all databases does not make excessive queries with multiple databases"
      (mt/with-temp [:model/Database _ {:engine ::test-driver}
                     :model/Database _ {:engine ::test-driver}]
        (let [small (database-list-call-count)]
          (mt/with-temp [:model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}
                         :model/Database _ {:engine ::test-driver}]
            (is (= small (database-list-call-count)))))))))

(deftest databases-list-test-2
  (testing "GET /api/database"
    (testing "Test that we can get all the DBs (ordered by name, then driver)"
      (testing "Make sure databases don't paginate"
        (mt/with-temp [:model/Database _ {:engine ::test-driver}
                       :model/Database _ {:engine ::test-driver}
                       :model/Database _ {:engine ::test-driver}]
          (is (=? {:data #(> (count %) 1)}
                  (mt/user-http-request :rasta :get 200 "database" :limit 1 :offset 0))))))))

(deftest databases-list-test-3
  (testing "GET /api/database"
    (testing "`?include=tables`"
      (let [old-ids (t2/select-pks-set :model/Database)]
        (mt/with-temp [:model/Database _ {:engine (u/qualified-name ::test-driver)}]
          (doseq [db (:data (get-all "database?include=tables" old-ids))]
            (testing (format "Database %s %d %s" (:engine db) (u/the-id db) (pr-str (:name db)))
              (is (= (expected-tables db)
                     (:tables db))))))))))

(deftest databases-list-test-4
  (testing "GET /api/database"
    (testing "`?include_only_uploadable=true` -- excludes drivers that don't support uploads"
      (let [old-ids (t2/select-pks-set :model/Database)]
        (mt/with-temp [:model/Database _ {:engine ::test-driver}]
          (is (= {:data  []
                  :total 0}
                 (get-all "database?include_only_uploadable=true" old-ids))))))))

(deftest databases-list-test-5
  (testing "GET /api/database"
    (testing "`?include_only_uploadable=true` -- includes drivers that do support uploads"
      (let [old-ids (t2/select-pks-set :model/Database)]
        (mt/with-temp [:model/Database _ {:engine :postgres :name "The Chosen One"}]
          (testing "Must be an admin"
            (let [result (get-all :crowberto "database?include_only_uploadable=true" old-ids)]
              (is (= 1 (:total result)))
              (is (= "The Chosen One" (-> result :data first :name)))))
          (testing "No results for non-admins"
            (is (= {:data []
                    :total 0}
                   (get-all :rasta "database?include_only_uploadable=true" old-ids)))))))))

(deftest databases-list-can-upload-test
  (mt/with-empty-h2-app-db!
    (testing "GET /api/database"
      (let [old-ids (t2/select-pks-set :model/Database)]
        (doseq [uploads-enabled? [true false]]
          (testing (format "The database with uploads enabled for the public schema has can_upload=%s" uploads-enabled?)
            (mt/with-temp [:model/Database _ {:engine              :postgres
                                              :name                "The Chosen One"
                                              :uploads_enabled     uploads-enabled?
                                              :uploads_schema_name "public"}]
              (let [result (get-all :crowberto "database" old-ids)]
                (is (= 1
                       (:total result)))
                (is (= uploads-enabled?
                       (-> result :data first :can_upload)))))))))))

(deftest fetch-databases-with-invalid-driver-test
  (testing "GET /api/database"
    (testing "\nEndpoint should still work even if there is a Database saved with a invalid driver"
      (mt/with-temp [:model/Database {db-id :id} {:engine "my-invalid-driver"}]
        (testing (format "\nID of Database with invalid driver = %d" db-id)
          (doseq [params [nil
                          "?include=tables"]]
            (testing (format "\nparams = %s" (pr-str params))
              (let [db-ids (set (map :id (:data (mt/user-http-request :lucky :get 200 (str "database" params)))))]
                (testing "DB should still come back, even though driver is invalid :shrug:"
                  (is (contains? db-ids db-id)))))))))))

(deftest ^:parallel ^:mb/driver-tests db-metadata-tables-have-non-nil-schemas
  (mt/test-drivers (mt/normal-drivers)
    (is (every? some?
                (->> (mt/user-http-request :crowberto :get 200
                                           (format "database/%d/metadata" (mt/id)))
                     :tables
                     (map :schema))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                CRON SCHEDULES!                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private schedule-map-for-last-friday-at-11pm
  {:schedule_minute 0
   :schedule_day    "fri"
   :schedule_frame  "last"
   :schedule_hour   23
   :schedule_type   "monthly"})

(def ^:private schedule-map-for-weekly
  {:schedule_minute 0
   :schedule_day    "fri"
   :schedule_frame  nil
   :schedule_hour   nil
   :schedule_type   "weekly"})

(deftest create-db-with-manual-schedules-test
  (testing "POST /api/database"
    (testing "create a db with scan field values option is \"regularly on a schedule\""
      (with-db-scheduler-setup!
        (with-test-driver-available!
          (let [{:keys [details] :as db}
                (mt/user-http-request :crowberto :post 200 "database"
                                      {:name    (mt/random-name)
                                       :engine  (u/qualified-name ::test-driver)
                                       :details   {:let-user-control-scheduling true}
                                       :schedules {:metadata_sync      schedule-map-for-weekly
                                                   :cache_field_values schedule-map-for-last-friday-at-11pm}
                                       :is_on_demand false
                                       :is_full_sync true})]
            (is (:let-user-control-scheduling details))
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-last-friday-at-11pm)
                   (:cache_field_values_schedule db)))
            (is (= (task.sync-databases-test/all-db-sync-triggers-name db)
                   (task.sync-databases-test/query-all-db-sync-triggers-name db)))))))))

(deftest create-db-never-scan-field-values-test
  (testing "POST /api/database"
    (testing "create a db with scan field values option is \"Never, I'll do it myself\""
      (with-db-scheduler-setup!
        (with-test-driver-available!
          (let [resp (mt/user-http-request :crowberto :post 200 "database"
                                           {:name         (mt/random-name)
                                            :engine       (u/qualified-name ::test-driver)
                                            :details      {:db                          "my_db"
                                                           :let-user-control-scheduling true}
                                            :schedules    {:metadata_sync      schedule-map-for-weekly
                                                           :cache_field_values schedule-map-for-last-friday-at-11pm}
                                            :is_on_demand false
                                            :is_full_sync false})
                db   (t2/select-one :model/Database :id (:id resp))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (nil? (:cache_field_values_schedule db)))
            (is (= #{(sync-and-analyze-trigger-name db)}
                   (task.sync-databases-test/query-all-db-sync-triggers-name db)))))))))

(deftest create-db-on-demand-scan-field-values-test
  (testing "POST /api/database"
    (testing "create a db with scan field values option is \"Only when adding a new filter widget\""
      (with-db-scheduler-setup!
        (with-test-driver-available!
          (let [resp (mt/user-http-request :crowberto :post 200 "database"
                                           {:name         (mt/random-name)
                                            :engine       (u/qualified-name ::test-driver)
                                            :details      {:db                          "my_db"
                                                           :let-user-control-scheduling true}
                                            :schedules    {:metadata_sync      schedule-map-for-weekly
                                                           :cache_field_values schedule-map-for-last-friday-at-11pm}
                                            :is_on_demand true
                                            :is_full_sync false})
                db   (t2/select-one :model/Database :id (:id resp))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (nil? (:cache_field_values_schedule db)))
            (is (= #{(sync-and-analyze-trigger-name db)}
                   (task.sync-databases-test/query-all-db-sync-triggers-name db)))))))))

(deftest update-db-to-sync-on-custom-schedule-test
  (with-db-scheduler-setup!
    (with-test-driver-available!
      (mt/with-temp
        [:model/Database db {}]
        (testing "can't update if let-user-control-scheduling is false"
          (let [db (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                         {:details     {}
                                          :schedules   {:metadata_sync      schedule-map-for-weekly
                                                        :cache_field_values schedule-map-for-last-friday-at-11pm}
                                          :is_full_sync true
                                          :is_on_demand false})]
            (is (not= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                      (:metadata_sync_schedule db)))
            (is (not= (u.cron/schedule-map->cron-string schedule-map-for-last-friday-at-11pm)
                      (:cache_field_values_schedule db)))))
        (testing "update db setting with a custom trigger should reschedule scan field values"
          (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                {:details     {:let-user-control-scheduling true}
                                 :schedules   {:metadata_sync      schedule-map-for-weekly
                                               :cache_field_values schedule-map-for-last-friday-at-11pm}
                                 :is_full_sync true
                                 :is_on_demand false})
          (is (= (task.sync-databases-test/all-db-sync-triggers-name db)
                 (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (let [db (t2/select-one :model/Database :id (:id db))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-last-friday-at-11pm)
                   (:cache_field_values_schedule db)))))
        (testing "update db setting to never scan should remove scan field values trigger"
          (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                {:details     {:let-user-control-scheduling true}
                                 :schedules   {:metadata_sync      schedule-map-for-weekly
                                               :cache_field_values schedule-map-for-last-friday-at-11pm}
                                 :is_full_sync false
                                 :is_on_demand false})
          (is (= #{(sync-and-analyze-trigger-name db)}
                 (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (let [db (t2/select-one :model/Database :id (:id db))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (nil? (:cache_field_values_schedule db)))))
        (testing "turn back to default settings should recreate all tasks with randomized schedule"
          (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                {:details     {:let-user-control-scheduling false}
                                 :schedules   {:metadata_sync      schedule-map-for-weekly
                                               :cache_field_values schedule-map-for-last-friday-at-11pm}
                                 :is_full_sync true
                                 :is_on_demand false})
          (is (= (task.sync-databases-test/all-db-sync-triggers-name db)
                 (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (let [db (t2/select-one :model/Database :id (:id db))]
            ;; make sure the new schedule is randomized, not from the payload
            (is (not= (-> schedule-map-for-weekly u.cron/schedule-map->cron-string)
                      (:metadata_sync_schedule db)))
            (is (not= (-> schedule-map-for-last-friday-at-11pm u.cron/schedule-map->cron-string)
                      (:cache_field_values_schedule db)))))))))

(deftest update-db-to-never-scan-values-on-demand-test
  (with-db-scheduler-setup!
    (with-test-driver-available!
      (let [db (first (database/create-databases! [(mt/with-temp-defaults :model/Database)]))]
        (testing "update db setting to never scan should remove scan field values trigger"
          (testing "sanity check that it has all triggers to begin with"
            (is (= (task.sync-databases-test/all-db-sync-triggers-name db)
                   ;; this is flaking and I suspect it's because the triggers is created async in
                   ;; post-insert hook of Database
                   (u/poll {:thunk     #(task.sync-databases-test/query-all-db-sync-triggers-name db)
                            :done?      not-empty
                            :timeout-ms 300}))))
          (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                {:details     {:let-user-control-scheduling true}
                                 :schedules   {:metadata_sync      schedule-map-for-weekly
                                               :cache_field_values schedule-map-for-last-friday-at-11pm}
                                 :is_full_sync false
                                 :is_on_demand false})
          (is (= #{(sync-and-analyze-trigger-name db)}
                 (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (let [db (t2/select-one :model/Database :id (:id db))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (nil? (:cache_field_values_schedule db)))))))))

(deftest update-db-to-scan-field-values-on-demand-test
  (with-db-scheduler-setup!
    (with-test-driver-available!
      (testing "update db to scan on demand should remove scan field values trigger"
        (mt/with-temp
          [:model/Database db {}]
          (mt/user-http-request :crowberto :put 200 (format "/database/%d" (:id db))
                                {:details     {:let-user-control-scheduling true}
                                 :schedules   {:metadata_sync      schedule-map-for-weekly
                                               :cache_field_values schedule-map-for-last-friday-at-11pm}
                                 :is_full_sync false
                                 :is_on_demand true})
          (is (= #{(sync-and-analyze-trigger-name db)}
                 (task.sync-databases-test/query-all-db-sync-triggers-name db)))
          (let [db (t2/select-one :model/Database :id (:id db))]
            (is (= (u.cron/schedule-map->cron-string schedule-map-for-weekly)
                   (:metadata_sync_schedule db)))
            (is (nil? (:cache_field_values_schedule db)))))))))

(deftest fetch-db-with-expanded-schedules
  (testing "If we FETCH a database will it have the correct 'expanded' schedules?"
    (mt/with-temp [:model/Database db {:details                     {:let-user-control-scheduling true}
                                       :metadata_sync_schedule      "0 0 * ? * 6 *"
                                       :cache_field_values_schedule "0 0 23 ? * 6L *"}]
      (is (= {:cache_field_values_schedule "0 0 23 ? * 6L *"
              :metadata_sync_schedule      "0 0 * ? * 6 *"
              :schedules                   {:cache_field_values schedule-map-for-last-friday-at-11pm
                                            :metadata_sync      schedule-map-for-weekly}}
             (-> (mt/user-http-request :crowberto :get 200 (format "database/%d" (u/the-id db)))
                 (select-keys [:cache_field_values_schedule :metadata_sync_schedule :schedules])))))))

;; Five minutes
(def ^:private long-timeout (* 5 60 1000))

(defn- deliver-when-db [promise-to-deliver expected-db-id]
  (fn [db]
    (when (= (u/the-id db) expected-db-id)
      (deliver promise-to-deliver true))))

(deftest trigger-metadata-sync-for-db-test
  (testing "Can we trigger a metadata sync for a DB?"
    (let [sync-called?    (promise)
          analyze-called? (promise)]
      (mt/with-premium-features #{:audit-app}
        (mt/with-temp [:model/Database {db-id :id} {:engine "h2", :details (:details (mt/db))}]
          ;; redefine quick-task/submit-task! so as not to depend on the capacity of the quick-task executor.
          ;; The Sync-now endpoint dispatches to the *explicit* sync fns (which bypass disable-auto-sync).
          (mt/with-dynamic-fn-redefs [quick-task/submit-task!                   future-call
                                      sync-metadata/sync-db-metadata-explicit! (deliver-when-db sync-called? db-id)
                                      analyze/analyze-db-explicit!             (deliver-when-db analyze-called? db-id)]
            (snowplow-test/with-fake-snowplow-collector
              (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id))
              ;; Block waiting for the promises from sync and analyze to be delivered. Should be delivered instantly,
              ;; however if something went wrong, don't hang forever, eventually timeout and fail
              (testing "sync called?"
                (is (true?
                     (deref sync-called? long-timeout :sync-never-called))))
              (testing "analyze called?"
                (is (true?
                     (deref analyze-called? long-timeout :analyze-never-called))))
              (testing "audit log entry generated"
                (is (= db-id
                       (:model_id (mt/latest-audit-log-entry "database-manual-sync")))))
              (testing "triggers snowplow event"
                (is (=?
                     {"event" "database_manual_sync", "target_id" db-id}
                     (:data (last (snowplow-test/pop-event-data-and-user-id!)))))))))))))

(deftest manual-sync-schema-runs-despite-disable-auto-sync-test
  (testing (str "POST /api/database/:id/sync_schema is an explicit-request sync and must actually run "
                "(not merely dispatch) when disable-auto-sync=true — the setting suppresses only "
                "automatically-triggered syncs.")
    ;; Resolve the test-data H2 connection details OUTSIDE the disable-auto-sync window, so loading the
    ;; reference DB isn't itself suppressed. Create the target DB INSIDE the window so its creation event
    ;; doesn't auto-sync it — then the only thing that can flip initial_sync_status to "complete" is the
    ;; explicit Sync-now request under test. We deliberately do NOT stub sync-db-metadata!/analyze-db!:
    ;; the real sync body must execute so the should-sync? gate inside do-sync-operation is genuinely
    ;; exercised. The submit-task! redef runs the sync synchronously (so we can assert its effect) with
    ;; H2 connections permitted on whatever thread the endpoint dispatches to.
    (let [details (:details (mt/db))]
      (mt/with-temporary-setting-values [disable-auto-sync true]
        (mt/with-temp [:model/Database {db-id :id} {:engine              "h2"
                                                    :details             details
                                                    :initial_sync_status "incomplete"}]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f]
                                                                (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                  (f)))]
            (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
          (testing "the explicit sync actually ran, not merely dispatched"
            (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id db-id))
                "Sync-now must complete the sync even when disable-auto-sync is on")
            (is (pos? (t2/count :model/Table :db_id db-id))
                "Sync-now must populate tables even when disable-auto-sync is on")))))))

(deftest sync-schema-failure-cause-is-readable-through-api-test
  (testing (str "GHY-3856: when Sync-now fails because the metadata fetch throws (e.g. Athena credentials lacking "
                "glue:GetDatabases), GET /api/database/:id tells the admin why, not only that initial sync aborted")
    (let [details (:details (mt/db))
          cause   "User: arn:aws:iam::123:user/x is not authorized to perform: glue:GetDatabases"]
      (mt/with-temporary-setting-values [disable-auto-sync true]
        (mt/with-temp [:model/Database {db-id :id} {:engine              "h2"
                                                    :details             details
                                                    :initial_sync_status "incomplete"}]
          (mt/with-dynamic-fn-redefs [fetch-metadata/db-metadata (fn [_] (throw (ex-info cause {})))
                                      quick-task/submit-task!    (fn [f]
                                                                   (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                     (try (f) (catch Throwable _))))]
            (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
          (let [response (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
            (is (= "aborted" (:initial_sync_status response)))
            (testing "the admin page reads the failure cause from the database"
              (is (str/includes? (str (:initial_sync_error response)) "glue:GetDatabases"))))
          (testing "GET /api/database, which the sync status panel reads, carries the cause too"
            (is (str/includes? (->> (mt/user-http-request :crowberto :get 200 "database")
                                    :data
                                    (some #(when (= db-id (:id %)) %))
                                    :initial_sync_error
                                    str)
                               "glue:GetDatabases"))))))))

(deftest initial-sync-error-hidden-without-write-perms-test
  (testing "GHY-3856: the sync failure cause can name connection details, so only users who can edit the database see it"
    (mt/with-temp [:model/Database {db-id :id} {:initial_sync_status "aborted"
                                                :initial_sync_error  "boom"}]
      (is (= "boom"
             (:initial_sync_error (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id)))))
      (is (not (contains? (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))
                          :initial_sync_error))))))

(deftest ^:mb/driver-tests sync-schema-does-not-refetch-database-per-field-test
  (testing (str "GHY-3289: POST /api/database/:id/sync_schema must not read the Database row from the app DB once "
                "per column. The Database does not change during a sync, so the number of reads should not grow "
                "with the number of columns.")
    (mt/test-drivers #{:h2 :postgres}
      (mt/dataset (mt/dataset-definition "ghy_3289_wide"
                                         [["wide_table"
                                           (for [i (range 60)]
                                             {:field-name (str "col_" i) :base-type :type/Integer})
                                           [(vec (range 60))]]])
        ;; `mt/dataset` syncs the dataset's own Database when it loads. Sync a new Database row that points at the
        ;; same warehouse instead, so its Fields exist only if the sync_schema request really ran.
        (let [details (:details (mt/db))]
          (mt/with-temporary-setting-values [disable-auto-sync true]
            (mt/with-temp [:model/Database {db-id :id} {:engine (tx/driver) :details details}]
              (let [db-reads  (atom 0)
                    run-query (mt/original-fn #'t2.jdbc.query/reduce-jdbc-query)]
                (mt/with-dynamic-fn-redefs [quick-task/submit-task!           (fn [f]
                                                                                (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                                  (f)))
                                            t2.jdbc.query/reduce-jdbc-query (fn [rf init conn model [sql :as sql-args] opts]
                                                                              ;; app DB quoting differs: "..." on Postgres and H2, `...` on MySQL.
                                                                              ;; The id is a `?` parameter under Honey SQL but an inlined literal
                                                                              ;; under FunnySQL, so accept either.
                                                                              (when (re-find #"(?i)^SELECT \* FROM [\"`]?metabase_database[\"`]? WHERE [\"`]?id[\"`]? = (?:\?|\d+)$" sql)
                                                                                (swap! db-reads inc))
                                                                              (run-query rf init conn model sql-args opts))]
                  (t2/select-one :model/Database :id db-id)
                  (testing "the counter sees a Database read on this app DB"
                    (is (= 1 @db-reads)))
                  (reset! db-reads 0)
                  (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
                (let [fields (->> (mt/user-http-request :crowberto :get 200 (format "database/%d/metadata" db-id))
                                  :tables
                                  (mapcat :fields))]
                  (testing "the sync ran and created a field for every column"
                    (is (<= 60 (count fields))))
                  (testing "the Database row is read a few times per sync, not once per column"
                    (is (< @db-reads 30))))))))))))

(deftest sync-schema-labels-data-sensitivity-test
  (testing "POST /api/database/:id/sync_schema runs the data sensitivity step when the setting is on"
    ;; Same shape as the test above: create the Database under disable-auto-sync so only the explicit request syncs
    ;; it, and run the quick task synchronously so the labels can be asserted after the request returns.
    (let [details (:details (mt/db))]
      (mt/with-temporary-setting-values [disable-auto-sync             true
                                         data-sensitivity-scan-enabled true]
        (mt/with-temp [:model/Database {db-id :id} {:engine              "h2"
                                                    :details             details
                                                    :initial_sync_status "incomplete"}]
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f]
                                                                (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                  (f)))]
            (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
          (let [label (fn [table-name field-name]
                        (t2/select-one-fn :data_sensitivity :model/Field
                                          :table_id (t2/select-one-pk :model/Table :db_id db-id :name table-name)
                                          :name field-name))]
            (is (= :PII (label "PEOPLE" "EMAIL")))
            (is (= :SEC_KEY (label "PEOPLE" "PASSWORD")))
            (is (= :PUBLIC (label "ORDERS" "TOTAL")))))))))

(deftest initial-sync-skips-field-values-scan-test
  (testing (str "GHY-3274: the initial sync of a new Database must not scan FieldValues. A new Database has no "
                "FieldValues (they are made on demand by the `/values` endpoints), so the scan can only issue a "
                "useless per-Field clear/update attempt for every Field.")
    (let [details (:details (mt/db))]
      (mt/with-model-cleanup [:model/Database]
        (let [db-id (binding [driver.settings/*allow-testing-h2-connections* true]
                      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f]
                                                                            (binding [driver.settings/*allow-testing-h2-connections* true]
                                                                              (f)))]
                        (:id (mt/user-http-request :crowberto :post 200 "database"
                                                   {:name         (mt/random-name)
                                                    :engine       "h2"
                                                    :details      details
                                                    :is_full_sync true}))))
              task-runs (fn [task-name]
                          (->> (mt/user-http-request :crowberto :get 200 "task/" :task task-name :limit 1000)
                               :data
                               (filter #(= db-id (:db_id %)))))]
          (testing "the initial sync ran"
            (is (= "complete" (:initial_sync_status (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id)))))
            (is (seq (task-runs "sync-fields")))
            (is (seq (task-runs "fingerprint-fields"))))
          (testing "the initial sync did not scan FieldValues"
            (is (empty? (task-runs "field values scanning")))
            (is (empty? (task-runs "update-field-values")))
            (is (empty? (task-runs "delete-expired-advanced-field-values")))))))))

(deftest sync-schema-executes-when-executor-busy-test
  (testing "POST /api/database/:id/sync_schema should execute sync even when quick-task executor is busy (GHY-3254)"
    (let [gate-started?    (promise)
          gate-latch       (CountDownLatch. 1)
          blocker-started? (promise)
          blocker-latch    (CountDownLatch. 1)
          sync-called?     (promise)
          ;; Run on a pool of our own: the shared one is process-wide and holds fire-and-forget tasks left
          ;; behind by earlier tests, each with the default two-hour timeout. One of those still running
          ;; ahead of the blocker delays everything below it past the deref timeout, which is what happens
          ;; on driver CI, where those leftover tasks are real syncs over the network.
          pool             (Executors/newSingleThreadExecutor)]
      (mt/with-temp [:model/Database {db-id :id} {:engine "h2" :details (:details (mt/db))}]
        (with-redefs [quick-task/executor                      (delay pool)
                      sync-metadata/sync-db-metadata-explicit! (deliver-when-db sync-called? db-id)
                      analyze/analyze-db-explicit!             (constantly nil)]
          (try
            ;; Hold the single-thread executor until both the stuck task and the HTTP sync request are queued,
            ;; so a slow cold HTTP request cannot arrive after the blocker has already timed out.
            (.submit pool ^Runnable (fn []
                                      (deliver gate-started? true)
                                      (.await gate-latch)))
            (is (true? (deref gate-started? long-timeout :gate-never-started)))
            (mt/with-dynamic-fn-redefs [quick-task/task-timeout-ms (constantly 250)]
              (quick-task/submit-task! (fn []
                                         (deliver blocker-started? true)
                                         (.await blocker-latch))))
            (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id))
            (is (not (realized? blocker-started?)))
            (is (not (realized? sync-called?)))
            (.countDown gate-latch)
            ;; After the gate opens, the blocker hits its timeout and gets evicted so the queued sync runs.
            (testing "sync executes after stuck task is evicted"
              (is (true? (deref sync-called? long-timeout :sync-never-called))))
            (finally
              (.countDown gate-latch)
              (.countDown blocker-latch)
              (.shutdownNow pool))))))))

(deftest dismiss-spinner-test
  (testing "Can we dismiss the spinner? (#20863)"
    (mt/with-temp [:model/Database db    {:engine "h2", :details (:details (mt/db)) :initial_sync_status "incomplete"}
                   :model/Table    table {:db_id (u/the-id db) :initial_sync_status "incomplete"}]
      (mt/user-http-request :crowberto :post 200 (format "database/%d/dismiss_spinner" (u/the-id db)))
      (testing "dismissed db spinner"
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db)))))
      (testing "dismissed table spinner"
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Table :id (:id table))))))))

(deftest dismiss-spinner-test-2
  (testing "can we dissmiss the spinner if db has no tables? (#30837)"
    (mt/with-temp [:model/Database db    {:engine "h2", :details (:details (mt/db)) :initial_sync_status "incomplete"}]
      (mt/user-http-request :crowberto :post 200 (format "database/%d/dismiss_spinner" (u/the-id db)))
      (testing "dismissed db spinner"
        (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id (:id db))))))))

(deftest ^:parallel non-admins-cant-trigger-sync
  (testing "Non-admins should not be allowed to trigger sync"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 (format "database/%d/sync_schema" (mt/id)))))))

(deftest can-rescan-fieldvalues-for-a-db
  (testing "Can we RESCAN all the FieldValues for a DB?"
    (mt/with-premium-features #{:audit-app}
      (let [rescan-called? (promise)
            ;; Isolated pool, for the same reasons as in `sync-schema-executes-when-executor-busy-test`.
            pool           (Executors/newSingleThreadExecutor)]
        (try
          (mt/with-temp [:model/Database db {:engine "h2", :details (:details (mt/db))}]
            (with-redefs [quick-task/executor (delay pool)]
              (mt/with-dynamic-fn-redefs [sync.field-values/rescan-field-values! (fn [synced-db]
                                                                                   (when (= (u/the-id synced-db) (u/the-id db))
                                                                                     (deliver rescan-called? :sync-called)))]
                (snowplow-test/with-fake-snowplow-collector
                  (mt/user-http-request :crowberto :post 200 (format "database/%d/rescan_values" (u/the-id db)))
                  (is (= :sync-called
                         (deref rescan-called? long-timeout :sync-never-called)))
                  (is (= (:id db) (:model_id (mt/latest-audit-log-entry "database-manual-scan"))))
                  (is (= (:id db) (-> (mt/latest-audit-log-entry "database-manual-scan")
                                      :details :id)))
                  (testing "triggers snowplow event"
                    (is (=?
                         {"event" "database_manual_scan", "target_id" (u/the-id db)}
                         (:data (last (snowplow-test/pop-event-data-and-user-id!))))))))))
          (finally
            (.shutdownNow pool)))))))

(deftest ^:parallel nonadmins-cant-trigger-rescan-test
  (testing "Non-admins should not be allowed to trigger re-scan"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 (format "database/%d/rescan_values" (mt/id)))))))

(deftest discard-db-fieldvalues-test
  (testing "Can we DISCARD all the FieldValues for a DB?"
    (mt/with-temp [:model/Database    db       {:engine "h2", :details (:details (mt/db))}
                   :model/Table       table-1  {:db_id (u/the-id db)}
                   :model/Table       table-2  {:db_id (u/the-id db)}
                   :model/Field       field-1  {:table_id (u/the-id table-1)}
                   :model/Field       field-2  {:table_id (u/the-id table-2)}
                   :model/FieldValues values-1 {:field_id (u/the-id field-1), :values [1 2 3 4]}
                   :model/FieldValues values-2 {:field_id (u/the-id field-2), :values [1 2 3 4]}]
      (snowplow-test/with-fake-snowplow-collector
        (is (= {:status "ok"}
               (mt/user-http-request :crowberto :post 200 (format "database/%d/discard_values" (u/the-id db)))))
        (testing "triggers snowplow event"
          (is (=?
               {"event" "database_discard_field_values", "target_id" (u/the-id db)}
               (:data (last (snowplow-test/pop-event-data-and-user-id!)))))))
      (testing "values-1 still exists?"
        (is (= false
               (t2/exists? :model/FieldValues :id (u/the-id values-1)))))
      (testing "values-2 still exists?"
        (is (= false
               (t2/exists? :model/FieldValues :id (u/the-id values-2))))))))

(deftest discard-db-fieldvalues-runs-model-hooks-test
  (testing "discarding FieldValues deletes them through the model, so their delete hooks run"
    (mt/with-temp [:model/Database    {db-id :id}    {:engine "h2", :details (:details (mt/db))}
                   :model/Table       {table-id :id} {:db_id db-id}
                   :model/Field       {field-id :id} {:table_id table-id}
                   :model/FieldValues {fv-id :id}    {:field_id field-id, :values [1 2 3 4]}]
      (let [deleted (atom #{})]
        (with-redefs [events/publish-event! (fn [topic event]
                                              (when (= :event/field-values-delete topic)
                                                (swap! deleted into (map (comp :id :previous-object) (:changes event)))))]
          (field-values/delete-field-values! (field-values/ids-of-database db-id)))
        (is (contains? @deleted fv-id))))))

(deftest discard-db-fieldvalues-audit-log-test
  (testing "Do we get an audit log entry when we discard all the FieldValues for a DB?"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Database db {:engine "h2", :details (:details (mt/db))}]
        (is (= {:status "ok"} (mt/user-http-request :crowberto :post 200 (format "database/%d/discard_values" (u/the-id db)))))
        (is (= (:id db) (:model_id (mt/latest-audit-log-entry))))))))

(deftest ^:parallel nonadmins-cant-discard-all-fieldvalues
  (testing "Non-admins should not be allowed to discard all FieldValues"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :post 403 (format "database/%d/discard_values" (mt/id)))))))

(defn- api-validate-database!
  ([request-body]
   (api-validate-database! nil request-body))

  ([{:keys [expected-status-code user]
     :or   {expected-status-code 200
            user                 :crowberto}}
    request-body]
   (with-redefs [driver.settings/*allow-testing-h2-connections* true]
     (mt/user-http-request user :post expected-status-code "database/validate" request-body))))

(defn- test-connection-details! [engine details]
  (with-redefs [driver.settings/*allow-testing-h2-connections* true]
    (warehouses/test-connection-details engine details)))

(deftest validate-database-test
  (testing "POST /api/database/validate"
    (testing "Should require superuser permissions"
      (is (= "You don't have permissions to do that."
             (api-validate-database! {:user :rasta, :expected-status-code 403}
                                     {:details {:engine :h2, :details (:details (mt/db))}}))))))

(deftest validate-database-test-1b
  (testing "POST /api/database/validate"
    (testing "Underlying `test-connection-details` function should work"
      (is (= (:details (mt/db))
             (test-connection-details! "h2" (:details (mt/db))))))))

(deftest validate-database-test-1c
  (testing "POST /api/database/validate"
    (testing "Valid database connection details"
      (is (= (merge (:details (mt/db)) {:valid true})
             (api-validate-database! {:details {:engine :h2, :details (:details (mt/db))}}))))))

(deftest validate-database-test-1d
  (testing "POST /api/database/validate"
    (testing "invalid database connection details"
      (testing "calling test-connection-details directly"
        (is (= {:errors  {:db "check your connection string"}
                :message "Implicitly relative file paths are not allowed."
                :valid   false}
               (test-connection-details! "h2" {:db "ABC"})))))))

(deftest validate-database-test-1e
  (testing "POST /api/database/validate"
    (testing "invalid database connection details"
      (testing "via the API endpoint"
        (is (= {:errors  {:db "check your connection string"}
                :message "Implicitly relative file paths are not allowed."
                :valid   false}
               (api-validate-database! {:details {:engine :h2, :details {:db "ABC"}}})))))))

(def ^:private redacted-secret-db-details
  {:host "db.example.com", :port 5432, :dbname "x", :user "u", :password "hunter2"})

(deftest validate-database-resolves-redacted-secrets-test
  (testing "POST /api/database/validate"
    (testing "with an `id`, sensitive values the client left redacted come from the stored Database"
      (mt/with-temp [:model/Database db {:engine :postgres, :details redacted-secret-db-details}]
        (let [tested-details (atom nil)]
          (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (fn [_engine details & _]
                                                                                 (reset! tested-details details)
                                                                                 nil)]
            (api-validate-database! {:details {:engine  :postgres
                                               :id      (u/the-id db)
                                               :details (assoc redacted-secret-db-details
                                                               :password secret/protected-password)}})
            (testing "the stored password reaches the driver, not the placeholder"
              (is (= "hunter2" (:password @tested-details))))))))))

(def ^:private overlays
  {:write_data_details {:write-data-connection true}, :admin_details {:admin-connection true}})

(def ^:private client-key-details
  (assoc redacted-secret-db-details :ssl true :ssl-use-client-auth true :ssl-key-password-value "saved key"))

(defn- connection-passwords
  "Every password that `details` hold for a Postgres connection."
  [details]
  [(:password details) (:tunnel-pass details) (secret/value-as-string :postgres details "ssl-key-password")])

(def ^:private connection-features
  #{:writable-connection :workspaces :database-auth-providers})

(defn- do-with-connection!
  "Calls `f` with the id of a new Postgres Database with `columns`, and an atom of the details that were tested."
  [columns f]
  (mt/with-premium-features connection-features
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [tested (atom [])
            [{:keys [id]}] (database/create-databases! [(merge {:engine :postgres :name (mt/random-name)} columns)])]
        (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection
                                    (fn [_ details & _] (swap! tested conj details) nil)]
          (f id tested))))))

(defn- untouched-form
  "What the form sends for the connection `details-key` of the Database `id`: its visible fields, with their defaults."
  [engine id details-key]
  (let [fields  (#'api.database/form-fields engine)
        values  (merge (into {} (for [field fields
                                      :let  [boolean? (#{:boolean :section :hidden} (keyword (:type field)))]]
                                  [(keyword (:name field)) (if boolean? (boolean (:default field)) (:default field))]))
                       (m/filter-vals some? (get (mt/user-http-request :crowberto :get 200 (str "database/" id)) details-key))
                       (overlays details-key))
        visible (for [{:keys [visible-if] field :name} fields
                      :when (every? (fn [[f v]] (contains? (set (u/one-or-many v)) (get values (keyword f)))) visible-if)]
                  (keyword field))]
    (merge (select-keys values visible) (overlays details-key))))

(defn- validate-edit! [status id details]
  (api-validate-database! {:expected-status-code status} {:details {:engine :postgres :id id :details details}}))

(deftest saved-password-does-not-follow-changed-settings-test
  (let [tunnel  {:tunnel-enabled true :tunnel-host "t" :tunnel-pass "saved tunnel"}
        details (merge client-key-details tunnel)]
    (do-with-connection!
     {:details details}
     (fn [id tested]
       (let [stored #(t2/select-one :model/Database :id id)
             before (stored)]
         (doseq [edit [{:host "new"} {:port 1} {:tunnel-host "new"} {:driver-option ""} {:ssl-root-cert-value "new"}]]
           (testing (str "the placeholder is refused, and nothing is tested: " edit)
             (doseq [field [:password :tunnel-pass :ssl-key-password-value]
                     :let  [edit (assoc edit field secret/protected-password)]]
               (is (=? {:message #"Re-enter the saved password.*" :errors {field string?}}
                       (api-update-database! 400 id {:details edit})))
               (is (=? {:errors {field string?}} (validate-edit! 400 id edit)))))
           (testing (str "an omitted password is not put back: " edit)
             (validate-edit! 200 id edit)
             (is (= [nil nil nil] (connection-passwords (last @tested))))
             (reset! tested [])))
         (is (= before (stored)))
         (testing "a null or an empty password clears it, and a new one is used"
           (doseq [[sent expected] {nil nil, "" "", "mine" "mine"}
                   :let            [edit {:host "new" :password sent :tunnel-pass sent :ssl-key-password-value sent}]]
             (validate-edit! 200 id edit)
             (is (= [expected expected (not-empty expected)]
                    (update (connection-passwords (last @tested)) 2 not-empty)))))
         (testing "a save deletes the omitted passwords"
           (api-update-database! 200 id {:details {:host "new" :password "mine"}})
           (is (= ["mine" nil nil] (connection-passwords (last @tested)) (connection-passwords (:details (stored)))))
           (is (not (t2/exists? :model/Secret :id (:ssl-key-password-id (:details before)))))))))))

(defn- test-and-save!
  "Sends `details` for the connection `details-key` of the Database `id` to the connection test and then to a save.
  Returns for each the status, the refusal, and the details that it tried to connect with."
  [id tested details-key details]
  (doall (for [[method url body] [[:post "database/validate" {:details {:engine :postgres :id id :details details}}]
                                  [:put (str "database/" id) {details-key details}]]]
           (do (reset! tested [])
               (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto method url body)]
                 [status (when (= status 400) (select-keys body [:message :errors])) @tested])))))

(deftest overlay-is-tested-like-it-is-saved-test
  (doseq [[k marker] overlays
          :let       [dots  {:password secret/protected-password}
                      own   {:user "w" :password "own" :ssl-key-password-value "own key"}
                      typed {:host "new" :password "mine" :ssl-key-password-value "my key"}]
          [stored edit expected] [[own         {}                                ["own" nil "own key"]]
                                  [own         {:host "new"}                     nil]
                                  [own         typed                             ["mine" nil "my key"]]
                                  ;; the details of the main connection
                                  [own         (merge client-key-details dots)   nil]
                                  [own         (update-vals marker (constantly "false")) ["own" nil "own key"]]
                                  ;; inherits the main password, and has other settings
                                  [{:user "w"} {}                                ["hunter2" nil "saved key"]]
                                  [nil         {}                                ["hunter2" nil "saved key"]]
                                  [nil         {:host "new"}                     nil]]]
    (testing [k stored edit]
      (do-with-connection!
       {:details (assoc client-key-details :user "main") k (some-> stored (merge marker))}
       (fn [id tested]
         (let [shown (mt/user-http-request :crowberto :get 200 (str "database/" id))
               ;; as the form does: the own values over those of the main connection, without its password
               form  (merge (dissoc (:details shown) :password) (get shown k) marker edit)
               [as-test as-save] (test-and-save! id tested k form)]
           (is (= as-test as-save))
           (is (= [(if expected 200 400) (if expected [expected] [])]
                  [(first as-test) (map connection-passwords (last as-test))]))))))))

(deftest overlay-marker-does-not-move-a-saved-password-test
  (doseq [[k marker] overlays
          :let       [both (apply merge (vals overlays))
                      dots {:password secret/protected-password}
                      own  (merge redacted-secret-db-details {:ssl true :user "w" :password "own"})]]
    (do-with-connection!
     {:details (assoc redacted-secret-db-details :ssl true :user "main") k (merge own marker)}
     (fn [id tested]
       (doseq [features [#{} connection-features]
               edit     [{} (update-vals marker (constantly false)) (assoc marker :host "new") (assoc both :host "new")]]
         (testing [k features edit]
           (mt/with-premium-features features
             (validate-edit! 400 id (merge own dots edit)))))
       (is (empty? @tested))))
    (testing "an engine change"
      (do-with-connection!
       {:details redacted-secret-db-details}
       (fn [id tested]
         (let [change! (fn [status details]
                         (api-validate-database! {:expected-status-code status}
                                                 {:details {:engine :mysql :id id :details details}}))]
           (change! 400 marker)
           (change! 400 (merge marker dots))
           (is (empty? @tested))
           (testing "of the main connection, with its password typed"
             (change! 200 (assoc redacted-secret-db-details :password "typed"))
             (is (= ["typed"] (map :password @tested))))))))))

(deftest validate-overlay-does-not-echo-secrets-test
  (doseq [[k marker] overlays
          own        [{} {:password "own" :ssl-key-password-value "own key"}]]
    (do-with-connection!
     {:details client-key-details k (merge marker {:user "w"} own)}
     (fn [id tested]
       (let [response (validate-edit! 200 id (merge marker {:user "w"} (update-vals own (constantly secret/protected-password))))]
         (is (= (:password own "hunter2") (:password (last @tested))))
         (is (= secret/protected-password (:password response)))
         (is (not (re-find #"hunter2|saved key|own key|\"own\"" (pr-str response)))))))))

(deftest saved-password-does-not-follow-engine-change-test
  (do-with-connection!
   {:details client-key-details}
   (fn [id tested]
     (api-update-database! 400 id {:engine :mysql})
     (api-update-database! 400 id {:engine :mysql :details redacted-secret-db-details :name "x"
                                   :write_data_details {:write-data-connection true :password secret/protected-password}})
     (doseq [password [secret/protected-password nil]
             :let     [body {:engine :mysql :details (assoc redacted-secret-db-details :password password)}]]
       (if password
         (do (api-update-database! 400 id body)
             (api-validate-database! {:expected-status-code 400} {:details (assoc body :id id)})
             (is (empty? @tested)))
         (do (api-update-database! 200 id body)
             (is (= [nil nil nil] (connection-passwords (last @tested))
                    (connection-passwords (t2/select-one-fn :details :model/Database :id id))))))))))

(mt/when-ee-evailable
 (deftest saved-password-does-not-follow-changed-overlay-test
   (doseq [[k marker] overlays
           own        [nil {:password "own"}]]
     (testing [k own]
       (do-with-connection!
        {:details redacted-secret-db-details, k (when own (merge marker own))}
        (fn [id tested]
          (let [moved (assoc marker :host "new")]
            (is (=? {:errors {:password string?}}
                    (api-update-database! 400 id {k (assoc moved :password secret/protected-password)})))
            (is (empty? @tested))
            (testing "an omitted password is not put back, and the one of the main connection is not inherited"
              (api-update-database! 200 id {k moved})
              (is (=? [{:host "new" :password nil}] @tested))
              (is (=? (assoc moved :password nil) (t2/select-one-fn k :model/Database :id id))))
            (testing "also when the main password changes later"
              (api-update-database! 200 id {:details {:password "rotated"}})
              (is (nil? (:password (t2/select-one-fn k :model/Database :id id)))))
            (api-update-database! 200 id {k (assoc moved :password "mine")})
            (is (=? {:host "new" :password "mine"} (last @tested)))))))
     (testing "a password that is stored as a Secret, of the main connection or its own"
       (do-with-connection!
        {:details client-key-details, k (when own (merge marker {:ssl-key-password-value "own"}))}
        (fn [id tested]
          (let [moved (merge marker {:host "new" :password "mine"})
                used  (fn []
                        (let [db (t2/select-one :model/Database :id id)]
                          ((if (= k :admin_details) driver.conn/do-with-admin-connection driver.conn/do-with-write-connection)
                           #(connection-passwords (driver.conn/effective-details (driver.u/ensure-lib-database db))))))]
            (is (=? {:errors {:ssl-key-password-value string?}}
                    (api-update-database! 400 id {k (assoc moved :ssl-key-password-value secret/protected-password)})))
            (is (empty? @tested))
            (doseq [edit [{k moved}
                          {k (assoc moved :ssl-key-password-value nil)}
                          {:name "Renamed"}
                          {:details {:json-unfolding false}}
                          {:details {:ssl-key-password-value "rotated"}}]]
              (testing (str "it does not inherit one, also after " edit)
                (api-update-database! 200 id edit)
                (is (= ["mine" nil nil] (used)))))
            (is (= [nil] (distinct (map #(last (connection-passwords %)) (filter #(= "new" (:host %)) @tested)))))
            (api-update-database! 200 id {k (assoc moved :ssl-key-password-value "mine")})
            (is (= ["mine" nil "mine"] (used)))
            (testing "also after its own one is cleared without a change of the settings"
              (api-update-database! 200 id {k (assoc moved :ssl-key-password-value nil)})
              (is (= ["mine" nil nil] (used)))))))))))

(deftest main-edit-does-not-move-or-break-overlay-test
  (doseq [[k marker] overlays
          :let       [message {:message (re-pattern (format ".*the %s connection.*" (if (= k :admin_details) "admin" "writable")))
                               ;; the form would mark the field of the main connection
                               :errors  empty?}
                      moved   {:host "new" :password "mine"}]]
    (testing k
      (testing "an overlay with its own password, in the details or in a Secret, does not move with the main connection"
        (doseq [own [{:password "own"} {:password nil :ssl-key-password-value "own"}]]
          (do-with-connection!
           {:details (assoc redacted-secret-db-details :ssl true) k (merge marker own)}
           (fn [id tested]
             (is (=? message (api-update-database! 400 id {:details moved})))
             (is (empty? @tested))
             (testing "unless the request has the overlay too"
               (api-update-database! 200 id {:details moved k (merge marker own)}))))))
      (testing "an overlay with other settings keeps the password that it inherits"
        (do-with-connection!
         {:details redacted-secret-db-details k (assoc marker :user "w")}
         (fn [id _]
           (doseq [edit [{:password "rotated"} {:password nil} moved]]
             (is (=? message (api-update-database! 400 id {:details edit})))))))
      (testing "also when the request has the overlay, unchanged"
        (do-with-connection!
         {:details redacted-secret-db-details k (assoc marker :user "w")}
         (fn [id tested]
           (is (=? message (api-update-database! 400 id {:details {:password "rotated"} k (assoc marker :user "w")})))
           (testing "and it can be sent again on its own"
             (api-update-database! 200 id {k (assoc marker :user "w" :schema-filters-type "all")})
             (is (= ["hunter2"] (map :password @tested)))))))
      (testing "an overlay that turns the tunnel on does not move with a tunnel host that the main connection does not use"
        (do-with-connection!
         {:details (assoc redacted-secret-db-details :tunnel-enabled false :tunnel-host "t") k (assoc marker :tunnel-enabled true)}
         (fn [id tested]
           (is (=? message (api-update-database! 400 id {:details {:tunnel-host "new"}})))
           (is (empty? @tested)))))
      (testing "an overlay with the same settings follows the main connection, also when the request has it"
        (doseq [edit [{:details moved} {:details moved k marker}]]
          (do-with-connection!
           {:details redacted-secret-db-details k (assoc marker :json-unfolding true)}
           (fn [id _]
             (api-update-database! 200 id edit)
             (let [db (t2/select-one :model/Database :id id)]
               (is (=? moved (merge (:details db) (get db k)))))))))
      (testing "an overlay with all its own settings is not affected, also when the main tunnel is turned on"
        (do-with-connection!
         {:details redacted-secret-db-details
          k        (merge redacted-secret-db-details marker {:user "w" :tunnel-enabled false :ssl false})}
         (fn [id _]
           (api-update-database! 200 id {:details (assoc moved :tunnel-enabled true :tunnel-host "t" :ssl true
                                                         :ssl-mode "verify-full" :tunnel-pass "mine")})))))))

(deftest untouched-form-keeps-saved-passwords-test
  (doseq [hosted? [false true]
          details [redacted-secret-db-details
                   (dissoc redacted-secret-db-details :port)
                   (merge client-key-details
                          {:tunnel-enabled true :tunnel-pass "saved tunnel" :ssl-mode "verify-ca"
                           :ssl-key-options "uploaded" :ssl-key-value "key"}
                          (if hosted?
                            {:ssl-root-cert-options "uploaded" :ssl-root-cert-value "certificate"}
                            {:ssl-root-cert-options "local" :ssl-root-cert-path "/tmp/root.pem"}))]
          k       (cons nil (keys overlays))]
    (do-with-connection!
     (cond-> {:details details} k (assoc k (merge details (overlays k) {:user "w"})))
     (fn [id tested]
       (mt/with-premium-features (cond-> connection-features hosted? (conj :hosting))
         (let [stored #(t2/select-one [:model/Database :details :write_data_details :admin_details] :id id)
               before (stored)
               k      (or k :details)
               form   (untouched-form :postgres id k)]
           (testing [hosted? k form]
             (is (contains? form :password))
             (is (not (and hosted? (contains? form :ssl-key-options))))
             (api-update-database! 200 id {k form})
             (is (= (connection-passwords (merge (:details before) (get before k)))
                    (connection-passwords (last @tested))
                    (connection-passwords (let [after (stored)] (merge (:details after) (get after k))))))
             (testing "a file stays"
               (is (= (select-keys (get before k) [:ssl-key-id :ssl-root-cert-id])
                      (select-keys (get (stored) k) [:ssl-key-id :ssl-root-cert-id]))))
             (testing "a preference is not a setting, and a new password needs no other one"
               (api-update-database! 200 id {k (assoc form :schema-filters-type "exclusion" :password "x")})
               (is (= "x" (:password (get (stored) k))))))))))))

(deftest file-path-after-move-to-cloud-test
  (testing "the form of Metabase Cloud cannot show a saved path, so a save removes the path, which is a change"
    (do-with-connection!
     {:details (assoc redacted-secret-db-details :ssl true :ssl-mode "verify-ca" :ssl-root-cert-path "/tmp/root.pem")}
     (fn [id _]
       (mt/with-premium-features (conj connection-features :hosting)
         (let [form (untouched-form :postgres id :details)]
           (is (=? {:errors {:password string?}} (api-update-database! 400 id {:details form})))
           (api-update-database! 200 id {:details (assoc form :password "mine" :ssl-root-cert-value "certificate")})
           (api-update-database! 200 id {:details (untouched-form :postgres id :details)})
           (is (= "mine" (t2/select-one-fn (comp :password :details) :model/Database :id id)))))))))

(deftest value-without-options-is-an-uploaded-file-test
  (do-with-connection!
   {:details (assoc redacted-secret-db-details :ssl true :ssl-root-cert-options "uploaded" :ssl-root-cert-value "certificate")}
   (fn [id _]
     (doseq [features [connection-features (conj connection-features :hosting)]
             :let     [edit {:password secret/protected-password :ssl-root-cert-value secret/protected-password}]]
       (mt/with-premium-features features
         (validate-edit! 200 id edit)
         (validate-edit! 200 id (assoc edit :ssl-root-cert-options "uploaded"))
         (validate-edit! 400 id (assoc edit :ssl-root-cert-options "local"))
         (validate-edit! 400 id (assoc edit :ssl-root-cert-value "other")))))))

(deftest null-value-beside-saved-path-test
  (testing "a null value makes a save drop the certificate, although the path in the request is the saved one"
    (do-with-connection!
     {:details (assoc redacted-secret-db-details :ssl true :ssl-mode "verify-ca" :ssl-root-cert-options "local" :ssl-root-cert-path "/tmp/root.pem")}
     (fn [id _]
       (let [stored #(t2/select-one-fn :details :model/Database :id id)
             before (stored)]
         (doseq [hosted? [false true]
                 options [{} {:ssl-root-cert-options nil} {:ssl-root-cert-options ""}]
                 :let    [edit (merge options {:password            secret/protected-password
                                               :ssl-root-cert-path  "/tmp/root.pem"
                                               :ssl-root-cert-value nil})]]
           (testing [hosted? options]
             (mt/with-premium-features (cond-> connection-features hosted? (conj :hosting))
               (is (=? {:errors {:password string?}} (validate-edit! 400 id edit)))
               (is (=? {:errors {:password string?}} (api-update-database! 400 id {:details edit})))
               (api-update-database! 200 id {:name (mt/random-name)})
               (is (= before (stored))))))
         (testing "the untouched form keeps it"
           (api-update-database! 200 id {:details (untouched-form :postgres id :details)})
           (is (=? (select-keys before [:password :ssl-root-cert-id]) (stored)))))))))

(deftest ssl-settings-while-ssl-is-off-test
  (testing "only Postgres is known to ignore them"
    (doseq [[engine status] {:postgres 200, :mysql 400}]
      (do-with-connection!
       {:engine engine :details (assoc redacted-secret-db-details :ssl false)}
       (fn [id _]
         (api-validate-database! {:expected-status-code status}
                                 {:details {:engine engine :id id :details {:ssl-cert "new" :password secret/protected-password}}}))))))

(deftest explicit-false-is-not-an-absent-default-test
  (do-with-connection!
   {:details redacted-secret-db-details}
   (fn [id _]
     (mt/with-dynamic-fn-redefs [driver.u/connection-props-server->client
                                 (constantly [{:name "password" :type :password}
                                              {:name "verify" :type :boolean :default true}])]
       (let [edit {:password secret/protected-password}]
         (validate-edit! 200 id (assoc edit :verify true))
         (validate-edit! 200 id (assoc edit :verify nil))
         (validate-edit! 400 id (assoc edit :verify false))
         (testing "drivers read an empty string as true"
           (validate-edit! 400 id (assoc edit :verify "" :host "db.example.com"))))))))

(deftest equal-settings-in-another-form-test
  (do-with-connection!
   {:details redacted-secret-db-details}
   (fn [id tested]
     ;; the form has the authentication provider only with its feature
     (doseq [features [#{} #{:database-auth-providers}]
             same     [{:port "5432"} {:port 5432} {:use-auth-provider false} {:use-auth-provider nil}]]
       (testing [features same]
         (mt/with-premium-features features
           (validate-edit! 200 id (assoc same :password secret/protected-password)))
         (is (= "hunter2" (:password (last @tested))))))
     (doseq [other [{:port "5433"} {:use-auth-provider true}]]
       (testing other
         (validate-edit! 400 id (assoc other :password secret/protected-password)))))))

(mt/when-ee-evailable
 (deftest connection-without-its-feature-test
   (doseq [k (keys overlays)]
     (testing k
       (doseq [[features tested-hosts] {#{} ["new"], connection-features ["new" "other"]}]
         (do-with-connection!
          {:details (dissoc redacted-secret-db-details :password) k (merge {:host "other"} (overlays k))}
          (fn [id tested]
            (mt/with-premium-features features
              (testing "an engine change tests it only with its feature"
                (api-update-database! 200 id {:engine "mysql" :details {:host "new"}})
                (is (= tested-hosts (map :host @tested))))))))
       (do-with-connection!
        {:details redacted-secret-db-details k (merge {:password "own"} (overlays k))}
        (fn [id _]
          (mt/with-premium-features #{}
            (testing "its saved password does not move, since the feature can come back, and it can be removed"
              (is (=? {:message #"This change would affect the .*"}
                      (api-update-database! 400 id {:details {:host "new" :password "mine"}})))
              (api-update-database! 200 id {:details {:host "new" :password "mine"} k nil})))))))))

(deftest password-of-old-engine-after-engine-change-test
  (testing "a password field that only the old engine has is not put back"
    (do-with-connection!
     {:details client-key-details}
     (fn [id tested]
       (let [body {:engine :mysql :details (assoc redacted-secret-db-details :password "mine")}]
         (is (=? {:errors {:ssl-key-password-value string?}}
                 (api-update-database! 400 id (assoc-in body [:details :ssl-key-password-value] secret/protected-password))))
         (is (empty? @tested))
         (api-update-database! 200 id body)
         (is (not-any? #(str/starts-with? (name %) "ssl-key-password")
                       (mapcat keys [(last @tested) (t2/select-one-fn :details :model/Database :id id)]))))))))

(deftest writable-form-with-inherited-certificate-test
  (doseq [own-certificate? [false true]]
    (testing (if own-certificate? "its own certificate was cleared" "it never had its own certificate")
      (let [certificate #(hash-map :ssl true :ssl-mode "verify-ca" :ssl-root-cert-options "uploaded" :ssl-root-cert-value %)
            marker      (:write_data_details overlays)]
        (do-with-connection!
         (cond-> {:details (merge redacted-secret-db-details (certificate "main"))}
           own-certificate? (assoc :write_data_details (merge marker (certificate "own") {:user "w" :password "typed"})))
         (fn [id tested]
           (let [form (fn []
                        (let [{:keys [details write_data_details]} (mt/user-http-request :crowberto :get 200 (str "database/" id))]
                          (-> (merge (dissoc details :password) write_data_details marker)
                              (dissoc :ssl-root-cert-id))))
                 save (fn [edit]
                        (api-update-database! 200 id {:write_data_details (merge (form) edit)})
                        (let [db (t2/select-one :model/Database :id id)]
                          (is (= ["typed" "main"]
                                 ((juxt :password #(secret/value-as-string :postgres % "ssl-root-cert"))
                                  (merge (:details db) (:write_data_details db)))))))]
             (save (cond-> {:user "w" :password "typed"} own-certificate? (assoc :ssl-root-cert-value nil)))
             (doseq [edit [{} {} {:schema-filters-type "exclusion" :schema-filters-patterns "x"}]]
               (save edit))
             (is (= secret/protected-password (:ssl-root-cert-value (form))))
             (reset! tested [])
             (is (=? {:errors {:password string?}}
                     (api-update-database! 400 id {:write_data_details (assoc (form) :host "new")})))
             (is (empty? @tested)))))))))

(driver/register! ::secret-login-driver, :parent ::test-driver)

(defmethod driver/connection-properties ::secret-login-driver
  [_driver]
  ;; as for Druid JDBC, which the normal test run does not load
  [{:name "host"}
   {:name "auth-enabled" :type :boolean :default false}
   {:name "auth-username"}
   {:name "auth-password" :type :secret :secret-kind :password :visible-if {"auth-enabled" true}}])

(deftest login-stored-as-secret-does-not-follow-changed-settings-test
  (do-with-connection!
   {:engine ::secret-login-driver
    :details {:host "good" :auth-enabled true :auth-username "u" :auth-password-value "saved"}}
   (fn [id tested]
     (let [login     #(secret/value-as-string ::secret-login-driver % "auth-password")
           stored    #(t2/select-one-fn :details :model/Database :id id)
           validate! (fn [status details]
                       (api-validate-database! {:expected-status-code status}
                                               {:details {:engine ::secret-login-driver :id id :details details}}))
           dots      {:auth-password-value secret/protected-password}]
       (is (= "saved" (login (stored))))
       (validate! 200 (assoc dots :host "good"))
       (is (= "saved" (login (last @tested))))
       (reset! tested [])
       (doseq [edit [{:host "new"} {:auth-username "w"}]]
         (is (=? {:errors {:auth-password-value string?}} (validate! 400 (merge edit dots))))
         (is (=? {:errors {:auth-password-value string?}} (api-update-database! 400 id {:details (merge edit dots)}))))
       (is (empty? @tested))
       (validate! 200 {:host "new"})
       (is (=? {:host "new"} (last @tested)))
       (is (nil? (login (last @tested))))
       (api-update-database! 200 id {:details {:host "new" :auth-password-value "mine"}})
       (is (= "mine" (login (last @tested)) (login (stored))))))))

;; the fields of BigQuery, Snowflake and SQL Server, which the normal test run does not load
(driver/register! ::login-key-driver, :parent ::test-driver)

(defmethod driver/connection-properties ::login-key-driver
  [_driver]
  [{:name "host"}
   {:name "service-account-json" :type :textFile}
   {:name "use-jvm-timezone" :type :boolean :default false}
   {:name "include-user-id-and-hash" :type :boolean :default true}
   {:name "private-key" :type :secret :secret-kind :pem-cert}
   {:name "ad-client-certificate" :type :secret :secret-kind :keystore}
   {:name "ad-client-key" :type :secret :secret-kind :pem-cert}
   {:name "other-key" :type :secret :secret-kind :pem-cert}])

(def ^:private login-key-fields
  [:service-account-json :private-key-value :ad-client-certificate-value :ad-client-key-value])

(defn- login-keys
  "The value of each of the [[login-key-fields]] that `details` hold."
  [details]
  (into [(:service-account-json details)]
        (map #(secret/value-as-string ::login-key-driver details %))
        ["private-key" "ad-client-certificate" "ad-client-key"]))

(deftest login-key-after-changed-settings-test
  (doseq [hosted?    [false true]
          [k marker] (assoc overlays :details {})
          own?       (if (= k :details) [true] [true false])
          :let       [all-keys #(zipmap login-key-fields (repeat %))
                      saved    (assoc (all-keys "saved") :host "good" :other-key-value "saved")]]
    (testing [hosted? k (if own? "its own keys" "inherited keys")]
      (do-with-connection!
       (merge {:engine ::login-key-driver :details saved}
              (when (not= k :details) {k (merge marker (when own? saved))}))
       (fn [id tested]
         (mt/with-premium-features (cond-> connection-features hosted? (conj :hosting))
           (let [stored    #(let [db (t2/select-one :model/Database :id id)] (merge (:details db) (get db k)))
                 validate! (fn [status details]
                             (api-validate-database! {:expected-status-code status}
                                                     {:details {:engine ::login-key-driver :id id :details details}}))
                 before    (stored)]
             (testing "the untouched form, and an edit of a preference, keep the keys"
               (doseq [edit [{} {:use-jvm-timezone true} {:include-user-id-and-hash false} {:schema-filters-type "exclusion"}]
                       :let [form (cond-> (merge (untouched-form ::login-key-driver id (if own? k :details)) marker edit)
                                    ;; the placeholder of a key that is not a Secret has never stood for an inherited one
                                    (not own?) (dissoc :service-account-json))]]
                 (is (= (repeat 4 "saved") (do (api-update-database! 200 id {k form}) (login-keys (last @tested)))))
                 (is (= (repeat 4 "saved") (login-keys (stored))))))
             (reset! tested [])
             (testing "the placeholder is refused after another change, and nothing is tested"
               (doseq [field login-key-fields
                       :let  [edit (merge marker {:host "new" field secret/protected-password})]]
                 (is (=? {:message #"Re-enter the saved password or key .*" :errors {field string?}}
                         (api-update-database! 400 id {k edit})))
                 (is (=? {:errors {field string?}} (validate! 400 (merge {:host "new"} (select-keys edit [field]))))))
               (is (empty? @tested))
               (is (= (login-keys before) (login-keys (stored)))))
             (testing "omitted keys are not used"
               (validate! 200 {:host "new"})
               (is (= (repeat 4 nil) (login-keys (last @tested)))))
             (testing "new ones are"
               (api-update-database! 200 id {k (merge marker (all-keys "new") {:host "new"})})
               (is (= (repeat 4 "new") (login-keys (last @tested)) (login-keys (stored)))))
             (testing "a key that does not log in stays"
               (is (= "saved" (secret/value-as-string ::login-key-driver (stored) "other-key")))))))))))

(deftest login-key-of-overlay-after-main-edit-test
  (doseq [[k marker] overlays
          field      login-key-fields
          own        [{:host "other"} {field "own"}]]
    (testing [k field own]
      (do-with-connection!
       {:engine ::login-key-driver :details {:host "good" field "saved"} k (merge marker own)}
       (fn [id tested]
         (is (=? {:message #".*uses a saved password or key\..*" :errors empty?}
                 (api-update-database! 400 id {:details {:host "new" field "new"}})))
         (is (empty? @tested)))))))

(deftest saved-key-file-path-is-no-new-key-test
  (mt/with-temp-file [path "key.p8"]
    (spit path "saved")
    (do-with-connection!
     {:engine ::login-key-driver :details {:host "good" :private-key-options "local" :private-key-path path}}
     (fn [id tested]
       (api-update-database! 200 id {:details (untouched-form ::login-key-driver id :details)})
       (is (= "saved" (second (login-keys (last @tested)))))
       (is (=? {:errors {:private-key-path string?}}
               (api-update-database! 400 id {:details (assoc (untouched-form ::login-key-driver id :details) :host "new")})))))))

(deftest password-given-as-path-test
  (let [by-path {:ssl-key-password-options "local" :ssl-key-password-path "/tmp/key-password"}
        edit    (merge redacted-secret-db-details by-path {:ssl true :ssl-use-client-auth true :password "mine"})]
    (testing "a path is used if no password is saved for its field"
      (doseq [[k marker] (assoc overlays :details {})]
        (do-with-connection!
         {:details redacted-secret-db-details}
         (fn [id tested]
           (api-update-database! 200 id {k (merge edit marker)})
           (is (=? by-path (last @tested)))
           (is (=? by-path (get (mt/user-http-request :crowberto :get 200 (str "database/" id)) k)))))))
    (testing "a path is refused if a password is saved"
      (doseq [saved [by-path {:ssl-key-password-value "saved key"}]]
        (do-with-connection!
         {:details (merge edit {:ssl-key-password-options "uploaded"} saved)}
         (fn [id tested]
           (doseq [[k marker] (assoc overlays :details {})
                   :let       [body {k (merge edit marker {:host "new"})}]]
             (is (=? {:errors {:ssl-key-password-path string? :ssl-key-password-value (symbol "nil #_\"key is not present.\"")}}
                     (api-update-database! 400 id body))))
           (is (empty? @tested))))))))

(deftest login-as-path-after-null-id-test
  (mt/with-temp-file [path "new-login.txt"]
    (spit path "content of the file")
    (doseq [[k marker]      overlays
            ;; the Secret code reads the placeholder as a list of bytes as no value
            [sent expected] {path "content of the file", (mapv int secret/protected-password) nil}
            :let            [moved (merge marker {:host "new" :auth-username "u"})]]
      (testing [k sent]
        (do-with-connection!
         {:engine  ::secret-login-driver
          :details {:host "good" :auth-enabled true :auth-username "u" :auth-password-value "saved"}}
         (fn [id tested]
           (let [login #(secret/value-as-string ::secret-login-driver % "auth-password")]
             (api-update-database! 200 id {k moved})
             (is (= [nil] (map login @tested)))
             (api-update-database! 200 id {k (assoc moved :host "new2" :auth-password-options "local" :auth-password-path sent)})
             (is (= expected (login (last @tested))))
             (let [db (t2/select-one :model/Database :id id)]
               (is (= expected (login (merge (:details db) (get db k)))))))))))))

(deftest main-edit-beside-overlay-of-existing-release-test
  (testing "existing releases stored an overlay without the keys that it does not have, and without null ids"
    (doseq [[engine login main] [[:postgres :password (assoc redacted-secret-db-details :ssl true :ssl-mode "verify-ca"
                                                             :ssl-root-cert-options "uploaded" :ssl-root-cert-value "certificate")]
                                 [::secret-login-driver :auth-password-value
                                  {:host "good" :auth-enabled true :auth-username "u" :auth-password-value "saved"}]
                                 [::secret-login-driver nil {:host "good" :auth-enabled false}]]
            [k marker]          overlays
            hosted?             [false true]
            :let                [own     (cond-> (merge (dissoc main :ssl-root-cert-options :ssl-root-cert-value) marker {:user "w"})
                                           login (assoc login "own"))
                                 new     (cond-> {:host "new"} login (assoc login "mine"))
                                 used    #(if (= engine :postgres) (:password %) (secret/value-as-string engine % "auth-password"))]]
      (testing [engine login k hosted?]
        (do-with-connection!
         {:engine engine :details main k own}
         (fn [id _]
           (mt/with-premium-features (cond-> connection-features hosted? (conj :hosting))
             (let [stored #(let [db (t2/select-one :model/Database :id id)] [(:details db) (get db k)])
                   before (stored)
                   logins #(map used (stored))]
               (is (not-any? nil? (vals (second before))))
               (api-update-database! 200 id {:name (mt/random-name)})
               (is (= before (stored)))
               (api-update-database! 200 id {:details (untouched-form engine id :details)})
               (is (= [(get main login) (get own login)] (logins)))
               (api-update-database! 200 id {:details (merge (untouched-form engine id :details) new)})
               (is (= [(get new login) (get own login)] (logins)))
               (is (= (second before) (second (stored))))
               (api-update-database! 200 id {k (untouched-form engine id k)})
               (is (= [(get new login) (get own login)] (logins)))))))))))

(deftest stored-secret-id-from-client-is-ignored-test
  (do-with-connection!
   {:details client-key-details}
   (fn [other-id tested]
     (let [secret-id (t2/select-one-fn (comp :ssl-key-password-id :details) :model/Database :id other-id)
           details   (assoc redacted-secret-db-details :ssl true :ssl-key-password-id secret-id
                            :tunnel-known-hosts-id secret-id)
           stored-id #(t2/select-one-fn (comp :ssl-key-password-id :details) :model/Database :id %)]
       (is (some? secret-id))
       (let [{:keys [id]} (with-redefs [driver/dbms-version (constantly nil)]
                            (mt/user-http-request :crowberto :post 200 "database"
                                                  {:name (mt/random-name) :engine :postgres :details details}))]
         (is (nil? (stored-id id)))
         (api-update-database! 200 id {:details details})
         (is (nil? (stored-id id)))
         (validate-edit! 200 id details)
         (api-validate-database! {:details {:engine :postgres :details details}})
         (is (= [nil] (distinct (map #(last (connection-passwords %)) @tested))))
         (is (not-any? :tunnel-known-hosts-id @tested)))))))

(deftest failed-connection-test-changes-nothing-test
  (do-with-connection!
   {:details redacted-secret-db-details :write_data_details (assoc client-key-details :write-data-connection true)}
   (fn [id _]
     (let [state  #(vector (t2/select-one [:model/Database :details :write_data_details] :id id)
                           (t2/select-fn-vec (juxt :id :version (comp vec :value)) :model/Secret {:order-by [:id :version]}))
           before (state)]
       (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (constantly {:message "no connection"})]
         (doseq [k [:details :write_data_details]]
           (is (= {:message "no connection"}
                  (api-update-database! 400 id {k (merge {:host "new"} (overlays k))})))
           (is (= before (state)))))))))

(deftest validate-database-does-not-echo-secrets-test
  (testing "POST /api/database/validate"
    (testing "secrets resolved from the stored Database are not echoed back to the client"
      (mt/with-temp [:model/Database db {:engine :postgres, :details redacted-secret-db-details}]
        (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (constantly nil)]
          (let [response (api-validate-database! {:details {:engine  :postgres
                                                            :id      (u/the-id db)
                                                            :details (assoc redacted-secret-db-details
                                                                            :password secret/protected-password)}})]
            (is (true? (:valid response)))
            (is (= secret/protected-password (:password response)))
            (testing "no value anywhere in the response is the real secret"
              (is (not-any? (partial = "hunter2") (vals response))))))))))

(deftest validate-database-test-2
  (testing "POST /api/database/validate"
    (let [call-count (atom 0)
          ssl-values (atom [])
          valid?     (atom false)]
      (mt/with-dynamic-fn-redefs [warehouses.util/test-database-connection (fn [_ details & _]
                                                                             (swap! call-count inc)
                                                                             (swap! ssl-values conj (:ssl details))
                                                                             (if @valid? nil {:valid false}))]
        (testing "with SSL enabled, do not allow non-SSL connections"
          (#'warehouses.util/test-connection-details "postgres" {:ssl true})
          (is (= 1 @call-count))
          (is (= [true] @ssl-values)))
        (reset! call-count 0)
        (reset! ssl-values [])
        (testing "with SSL disabled, try twice (once with, once without SSL)"
          (#'warehouses.util/test-connection-details "postgres" {:ssl false})
          (is (= 2 @call-count))
          (is (= [true false] @ssl-values)))
        (reset! call-count 0)
        (reset! ssl-values [])
        (testing "with SSL unspecified, try twice (once with, once without SSL)"
          (#'warehouses.util/test-connection-details "postgres" {})
          (is (= 2 @call-count))
          (is (= [true nil] @ssl-values)))
        (reset! call-count 0)
        (reset! ssl-values [])
        (reset! valid? true)
        (testing "with SSL disabled, but working try once (since SSL work we don't try without SSL)"
          (is (= {:ssl true}
                 (#'warehouses.util/test-connection-details "postgres" {:ssl false})))
          (is (= 1 @call-count))
          (is (= [true] @ssl-values)))))))

(deftest no-ssrf-via-database-add-test
  (testing "endpoints that test connection details cannot be used to probe the internal network (SEC-556)"
    (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
      (let [private-details {:host "10.224.7.141" :port 5432 :dbname "postgres" :user "postgres"}]
        (testing "POST /api/database"
          (let [response (mt/user-http-request :crowberto :post 400 "database"
                                               {:name "internal" :engine "postgres" :details private-details})]
            (is (=? {:message "Cannot connect to a private or internal network address."} response))
            (is (not (t2/exists? :model/Database :name "internal")))))
        (testing "POST /api/database/validate"
          (is (=? {:valid false, :message "Cannot connect to a private or internal network address."}
                  (mt/user-http-request :crowberto :post 200 "database/validate"
                                        {:details {:engine "postgres" :details private-details}}))))
        (testing "every blocked address gives the same answer, so nothing can be learned about what is behind it"
          (is (apply = (for [host ["10.224.7.141" "127.0.0.1" "169.254.169.254" "192.168.55.55"]]
                         (mt/user-http-request :crowberto :post 200 "database/validate"
                                               {:details {:engine "postgres"
                                                          :details (assoc private-details :host host)}})))))
        (testing "PUT /api/database/:id cannot repoint an existing database at an internal address either"
          (mt/with-temp [:model/Database db {:engine "postgres"
                                             :details {:host "db.example.com" :port 5432 :dbname "x"}}]
            (is (=? {:message "Cannot connect to a private or internal network address."}
                    (mt/user-http-request :crowberto :put 400 (str "database/" (u/the-id db))
                                          {:details private-details})))))
        (testing "a Database with internal details cannot be written directly (serialization import, config files)"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                #"private or internal network address"
                                (t2/insert! :model/Database {:name    "internal"
                                                             :engine  "postgres"
                                                             :details private-details}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                      GET /api/database/:id/schemas & GET /api/database/:id/schema/:schema                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest get-schemas-test
  (testing "GET /api/database/:id/schemas"
    (testing "Multiple schemas are ordered by name"
      (mt/with-temp
        [:model/Database {db-id :id} {}
         :model/Table    _           {:db_id db-id :schema "schema3"}
         :model/Table    _           {:db_id db-id :schema "schema2"}
         :model/Table    _           {:db_id db-id :schema "schema1"}]
        (is (= ["schema1" "schema2" "schema3"]
               (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))))))
    (testing "Looking for a database that doesn't exist should return a 404"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 (format "database/%s/schemas" Integer/MAX_VALUE)))))
    (testing "null and empty schemas should both come back as blank strings"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table    _ {:db_id db-id :schema ""}
                     :model/Table    _ {:db_id db-id :schema nil}
                     :model/Table    _ {:db_id db-id :schema " "}]
        (is (= ["" " "]
               (mt/user-http-request :lucky :get 200 (format "database/%d/schemas" db-id))))))))

(deftest blank-schema-identifier-test
  (testing "We should handle Databases with blank schema correctly (#12450)"
    (mt/with-temp [:model/Database {db-id :id} {:name "my/database"}]
      (doseq [schema-name [nil ""]]
        (testing (str "schema name = " (pr-str schema-name))
          (mt/with-temp [:model/Table _ {:db_id db-id, :schema schema-name, :name "just a table"}]
            (is (= [""] (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))))))))))

(deftest get-syncable-schemas-test
  (testing "GET /api/database/:id/syncable_schemas"
    (testing "Multiple schemas are ordered by name"
      ;; We need to redef driver/syncable-schemas here because different databases might have different schemas
      (with-redefs [driver/syncable-schemas (constantly #{"PUBLIC"})]
        (is (= ["PUBLIC"]
               (mt/user-http-request :crowberto :get 200 (format "database/%d/syncable_schemas" (mt/id)))))
        (testing "Non-admins don't have permission to see syncable schemas"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "database/%d/syncable_schemas" (mt/id))))))))))

(mt/when-ee-evailable
 (deftest get-syncable-schemas-transforms-permission-test
   (testing "GET /api/database/:id/syncable_schemas accepts the transforms permission only from an entitled data analyst"
     (with-redefs [driver/syncable-schemas (constantly #{"PUBLIC"})]
       (mt/with-premium-features #{:advanced-permissions :transforms-basic}
         (mt/with-data-analyst-role! (mt/user->id :lucky)
           (mt/with-db-perm-for-group! (perms-group/all-users) (mt/id) :perms/transforms :yes
             (mt/user-http-request :rasta :get 403 (format "database/%d/syncable_schemas" (mt/id)))
             (is (= ["PUBLIC"]
                    (mt/user-http-request :lucky :get 200 (format "database/%d/syncable_schemas" (mt/id))))))))))))

(deftest get-syncable-schemas-checks-permissions-correctly
  (testing "GET /api/database/:id/syncable_schemas"
    (testing "Non-admins can get syncable schemas on the attached DWH"
      (mt/with-temp [:model/Database {id :id} {:is_attached_dwh true}]
        (with-redefs [driver/syncable-schemas (constantly #{"PUBLIC"})]
          (is (= ["PUBLIC"]
                 (mt/user-http-request :rasta :get 200 (format "database/%d/syncable_schemas" id)))))))))

(deftest get-schemas-for-schemas-with-no-visible-tables
  (mt/with-temp
    [:model/Database {db-id :id} {}
     :model/Table    _ {:db_id db-id :schema "schema_1a" :name "table_1"}
     :model/Table    _ {:db_id db-id :schema "schema_1c" :name "table_1"} ;; out of order for sorting
     :model/Table    _ {:db_id db-id :schema "schema_1b" :name "table_1"}
     ;; table is not visible. A hidden data_layer means Table shouldn't be visible
     :model/Table    _ {:db_id db-id :schema "schema_2" :name "table_2a" :data_layer :hidden}
     :model/Table    _ {:db_id db-id :schema "schema_2" :name "table_2b" :data_layer :hidden}
     ;; table is not active
     :model/Table    _ {:db_id db-id :schema "schema_3" :name "table_3" :active false}]
    (testing "GET /api/database/:id/schemas should not return schemas with no VISIBLE TABLES"
      (is (= ["schema_1a" "schema_1b" "schema_1c"]
             (mt/user-http-request :crowberto :get 200 (format "database/%d/schemas" db-id)))))
    (testing "GET /api/database/:id/schemas?include_hidden=true should return schemas with no VISIBLE TABLES"
      (is (= ["schema_1a" "schema_1b" "schema_1c" "schema_2"]
             (mt/user-http-request :crowberto :get 200 (format "database/%d/schemas?include_hidden=true" db-id)))))))

(deftest get-schemas-permissions-test
  (testing "GET /api/database/:id/schemas against permissions"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1 {:db_id db-id :schema "schema1"}
                   :model/Table    t2 {:db_id db-id :schema "schema1"}]
      (testing "should work if user has full DB perms..."
        (is (= ["schema1"]
               (mt/with-full-data-perms-for-all-users!
                 (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))))))
      (testing "...or just table read perms..."
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t1) :perms/create-queries :query-builder)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t2) :perms/create-queries :query-builder)
          (is (= ["schema1"]
                 (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))))))
      (testing "should return a 403 for a user that doesn't have read permissions for the database"
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "database/%s/schemas" db-id))))))
      (testing "returns empty list when user has no create-queries perms for any schema"
        (mt/with-full-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t1) :perms/create-queries :no)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t2) :perms/create-queries :no)
          ;; User can access the endpoint but sees no schemas since they have no query perms
          (is (= []
                 (mt/user-http-request :rasta :get 200 (format "database/%s/schemas" db-id)))))))
    (testing "should exclude schemas for which the user has no perms"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    {t1-id :id} {:db_id database-id :schema "schema-with-perms"}
                     :model/Table    _ {:db_id database-id :schema "schema-without-perms"}]
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) database-id :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) t1-id :perms/create-queries :query-builder)
          (is (= ["schema-with-perms"]
                 (mt/user-http-request :rasta :get 200 (format "database/%s/schemas" database-id)))))))))

(deftest ^:parallel get-schema-tables-test
  (testing "GET /api/database/:id/schema/:schema"
    (testing "Should return a 404 if the database isn't found"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 (format "database/%s/schema/%s" Integer/MAX_VALUE "schema1")))))))

(deftest get-schema-tables-test-2
  (testing "GET /api/database/:id/schema/:schema"
    (testing "Should return a 404 if the schema isn't found"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table    _ {:db_id db-id :schema "schema1"}]
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 (format "database/%d/schema/%s" db-id "not schema1"))))))))

(deftest get-schema-tables-test-3
  (testing "GET /api/database/:id/schema/:schema"
    (testing "should exclude Tables for which the user has no perms"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    table-with-perms {:db_id database-id :schema "public" :name "table-with-perms"}
                     :model/Table    _                {:db_id database-id :schema "public" :name "table-without-perms"}]
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) database-id :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) table-with-perms :perms/create-queries :query-builder)
          (is (= ["table-with-perms"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%s/schema/%s" database-id "public"))))))))))

(deftest get-schema-tables-test-4
  (testing "GET /api/database/:id/schema/:schema"
    (testing "should exclude inactive Tables"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    _ {:db_id database-id :schema "public" :name "table"}
                     :model/Table    _ {:db_id database-id :schema "public" :name "inactive-table" :active false}]
        (is (= ["table"]
               (map :name (mt/user-http-request :rasta :get 200 (format "database/%s/schema/%s" database-id "public")))))))))

(deftest get-schema-tables-test-5
  (testing "GET /api/database/:id/schema/:schema"
    (testing "should exclude hidden Tables"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    _ {:db_id database-id :schema "public" :name "table"}
                     :model/Table    _ {:db_id database-id :schema "public" :name "hidden-table" :data_layer :hidden}]
        (is (= ["table"]
               (map :name (mt/user-http-request :rasta :get 200 (format "database/%s/schema/%s" database-id "public")))))))))

(deftest get-schema-tables-test-6
  (testing "GET /api/database/:id/schema/:schema"
    (testing "should show hidden Tables when explicitly asked for"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    _ {:db_id database-id :schema "public" :name "table"}
                     :model/Table    _ {:db_id database-id :schema "public" :name "hidden-table" :data_layer :hidden}]
        (is (= #{"table" "hidden-table"}
               (set (map :name (mt/user-http-request :rasta :get 200 (format "database/%s/schema/%s" database-id "public")
                                                     :include_hidden true)))))))))

(deftest get-schema-tables-test-9
  (testing "GET /api/database/:id/schema/:schema"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    _ {:db_id db-id :schema nil :name "t1"}
                   :model/Table    _ {:db_id db-id :schema "" :name "t2"}]
      (testing "to fetch Tables with `nil` or empty schemas, use the blank string"
        (is (= ["t1" "t2"]
               (map :name (mt/user-http-request :lucky :get 200 (format "database/%d/schema/" db-id)))))))))

(deftest get-schema-tables-schema-query-param-test
  (testing "GET /api/database/:id/schema/?schema=:schema"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    _ {:db_id db-id :schema nil :name "t1"}
                   :model/Table    _ {:db_id db-id :schema "" :name "t2"}
                   :model/Table    _ {:db_id db-id :schema "public" :name "t3"}]
      (let [url (format "database/%d/schema/" db-id)]
        (testing "the schema can be passed as a query parameter"
          (is (= ["t3"]
                 (map :name (mt/user-http-request :lucky :get 200 url :schema "public")))))
        (testing "which, unlike the route param, supports schema names containing characters rejected in URL
                 paths at the HTTP layer: slashes (#77353), backslashes, and percent signs"
          (doseq [schema-name ["public/transactions" "back\\slash" "per%cent"]]
            (mt/with-temp [:model/Table _ {:db_id db-id :schema schema-name :name (str "table in " schema-name)}]
              (is (= [(str "table in " schema-name)]
                     (map :name (mt/user-http-request :lucky :get 200 url :schema schema-name)))))))
        (testing "an empty schema query param behaves like no schema param: `nil` and empty schemas"
          (is (= ["t1" "t2"]
                 (map :name (mt/user-http-request :lucky :get 200 url :schema "")))))
        (testing "should return a 404 for a schema that doesn't exist"
          (is (= "Not found."
                 (mt/user-http-request :lucky :get 404 url :schema "no such schema"))))
        (testing "the route-param form of such names is rejected at the HTTP layer, which is why the query
                 param exists; if this assertion fails, the query-param workaround may be obsolete (#77353)"
          (is (= 400 (:status (mt/user-real-request-full-response
                               :lucky :get 400
                               (str url "public%2Ftransactions"))))))))))

(deftest get-schema-tables-publishing-test
  (testing "GET /api/database/:id/schema/:schema"
    (testing "should return collection for published tables"
      (mt/with-model-cleanup [:model/Collection]
        (let [[{collection-id :id}] (collection/create-collections! [{:name "Published Tables"}])]
          (mt/with-temp [:model/Database   {database-id :id} {}
                         :model/Table      {table-id :id} {:db_id database-id :schema "public" :name "published-table"}
                         :model/TableUserSettings _ {:table_id table-id :is_published true :collection_id collection-id}
                         :model/Table      _ {:db_id database-id :schema "public" :name "unpublished-table"}]
            (let [tables (mt/user-http-request :rasta :get 200 (format "database/%s/schema/%s" database-id "public"))]
              (is (=? {:collection {:id collection-id}} (m/find-first #(= "published-table" (:name %)) tables)))
              (is (=? {:collection nil} (m/find-first #(= "unpublished-table" (:name %)) tables))))))))))

(deftest get-schema-tables-permissions-test
  (testing "GET /api/database/:id/schema/:schema against permissions"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1  {:db_id db-id :schema "schema1" :name "t1"}
                   :model/Table    _t2 {:db_id db-id :schema "schema2"}
                   :model/Table    t3  {:db_id db-id :schema "schema1" :name "t3"}]
      (testing "if we have full data perms for the DB"
        (mt/with-full-data-perms-for-all-users!
          (is (= ["t1" "t3"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1")))))))
      (testing "if we have query perms for all tables in the schema"
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t1) :perms/create-queries :query-builder)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t3) :perms/create-queries :query-builder)
          (is (= ["t1" "t3"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1")))))))
      (testing "if we have query perms for one table in the schema, and legacy-no-self-service data perms for another"
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t1) :perms/view-data :legacy-no-self-service)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t1) :perms/create-queries :no)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t3) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (u/the-id t3) :perms/create-queries :query-builder)
          (is (= ["t3"]
                 (map :name (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "schema1"))))))))))

(deftest get-schema-tables-permissions-test-2
  (testing "GET /api/database/:id/schema/:schema against permissions"
    (testing "should return a 403 for a user that doesn't have read permissions"
      (testing "for the DB"
        (mt/with-temp [:model/Database {database-id :id} {}
                       :model/Table    _ {:db_id database-id :schema "test"}]
          (mt/with-no-data-perms-for-all-users!
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (format "database/%s/schema/%s" database-id "test"))))))))))

(deftest get-schema-tables-permissions-test-2b
  (testing "GET /api/database/:id/schema/:schema against permissions"
    (testing "should return a 403 for a user that doesn't have read permissions"
      (testing "for all tables in the schema"
        (mt/with-temp [:model/Database {database-id :id} {}
                       :model/Table    {t1-id :id} {:db_id database-id :schema "schema-with-perms"}
                       :model/Table    _ {:db_id database-id :schema "schema-without-perms"}]
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! (perms-group/all-users) database-id :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) t1-id :perms/create-queries :query-builder)
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (format "database/%s/schema/%s" database-id "schema-without-perms"))))))))))

(deftest slashes-in-identifiers-test
  (testing "We should handle Databases with slashes in identifiers correctly (#12450)"
    (mt/with-temp [:model/Database {db-id :id} {:name "my/database"}]
      (doseq [schema-name ["my/schema"
                           "my//schema"
                           "my\\schema"
                           "my\\\\schema"
                           "my\\//schema"
                           "my_schema/"
                           "my_schema\\"]]
        (testing (format "\nschema name = %s" (pr-str schema-name))
          (mt/with-temp [:model/Table _ {:db_id db-id, :schema schema-name, :name "my/table"}]
            (testing "\nFetch schemas"
              (testing "\nGET /api/database/:id/schemas/"
                (is (= [schema-name]
                       (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))))))
            (testing (str "\nFetch schema tables -- should work if you URL escape the schema name"
                          "\nGET /api/database/:id/schema/:schema")
              (let [url (format "database/%d/schema/%s" db-id (codec/url-encode schema-name))]
                (testing (str "\nGET /api/" url)
                  (is (=? [{:schema schema-name}]
                          (mt/user-http-request :rasta :get 200 url))))))))))))

(deftest ^:parallel upsert-sensitive-fields-no-changes-test
  (testing "empty maps are okay"
    (is (= {}
           (#'api.database/upsert-sensitive-fields {} {}))))
  (testing "no details updates are okay"
    (is (= nil
           (#'api.database/upsert-sensitive-fields nil nil)))))

(deftest ^:parallel upsert-sensitive-fields-fields-are-replaced-test
  (testing "fields are replaced"
    (is (= {:use-service-account           nil
            :dataset-id                    "dacort"
            :use-jvm-timezone              false
            :service-account-json          "{\"foo\": \"bar\"}"
            :password                      "foo"
            :pass                          "bar"
            :tunnel-pass                   "quux"
            :tunnel-private-key            "foobar"
            :tunnel-private-key-passphrase "fooquux"
            :access-token                  "foobarfoo"
            :refresh-token                 "foobarquux"}
           (#'api.database/upsert-sensitive-fields {:description nil
                                                    :name        "customer success BQ"
                                                    :details     {:use-service-account           nil
                                                                  :dataset-id                    "dacort"
                                                                  :service-account-json          "{}"
                                                                  :use-jvm-timezone              false
                                                                  :password                      "password"
                                                                  :pass                          "pass"
                                                                  :tunnel-pass                   "tunnel-pass"
                                                                  :tunnel-private-key            "tunnel-private-key"
                                                                  :tunnel-private-key-passphrase "tunnel-private-key-passphrase"
                                                                  :access-token                  "access-token"
                                                                  :refresh-token                 "refresh-token"}
                                                    :id          (mt/id)}
                                                   {:service-account-json          "{\"foo\": \"bar\"}"
                                                    :password                      "foo"
                                                    :pass                          "bar"
                                                    :tunnel-pass                   "quux"
                                                    :tunnel-private-key            "foobar"
                                                    :tunnel-private-key-passphrase "fooquux"
                                                    :access-token                  "foobarfoo"
                                                    :refresh-token                 "foobarquux"})))))

(deftest ^:parallel upsert-sensitive-fields-one-field-replaced-test
  (testing "only one field is replaced"
    (is (= {:use-service-account           nil
            :dataset-id                    "dacort"
            :use-jvm-timezone              false
            :service-account-json          "{}"
            :password                      "new-password"
            :pass                          "pass"
            :tunnel-pass                   "tunnel-pass"
            :tunnel-private-key            "tunnel-private-key"
            :tunnel-private-key-passphrase "tunnel-private-key-passphrase"
            :access-token                  "access-token"
            :refresh-token                 "refresh-token"}
           (#'api.database/upsert-sensitive-fields {:description nil
                                                    :name        "customer success BQ"
                                                    :details     {:use-service-account           nil
                                                                  :dataset-id                    "dacort"
                                                                  :use-jvm-timezone              false
                                                                  :service-account-json          "{}"
                                                                  :password                      "password"
                                                                  :pass                          "pass"
                                                                  :tunnel-pass                   "tunnel-pass"
                                                                  :tunnel-private-key            "tunnel-private-key"
                                                                  :tunnel-private-key-passphrase "tunnel-private-key-passphrase"
                                                                  :access-token                  "access-token"
                                                                  :refresh-token                 "refresh-token"}
                                                    :id          (mt/id)}
                                                   {:service-account-json          secret/protected-password
                                                    :password                      "new-password"
                                                    :pass                          secret/protected-password
                                                    :tunnel-pass                   secret/protected-password
                                                    :tunnel-private-key            secret/protected-password
                                                    :tunnel-private-key-passphrase secret/protected-password
                                                    :access-token                  secret/protected-password
                                                    :refresh-token                 secret/protected-password})))))

(deftest ^:parallel upsert-sensitive-fields-no-fields-replaced-test
  (testing "no fields are replaced"
    (is (= {:use-service-account           nil
            :dataset-id                    "dacort"
            :use-jvm-timezone              false
            :service-account-json          "{}"
            :password                      "password"
            :pass                          "pass"
            :tunnel-pass                   "tunnel-pass"
            :tunnel-private-key            "tunnel-private-key"
            :tunnel-private-key-passphrase "tunnel-private-key-passphrase"
            :access-token                  "access-token"
            :refresh-token                 "refresh-token"}
           (#'api.database/upsert-sensitive-fields {:description nil
                                                    :name        "customer success BQ"
                                                    :details     {:use-service-account           nil
                                                                  :dataset-id                    "dacort"
                                                                  :use-jvm-timezone              false
                                                                  :service-account-json          "{}"
                                                                  :password                      "password"
                                                                  :pass                          "pass"
                                                                  :tunnel-pass                   "tunnel-pass"
                                                                  :tunnel-private-key            "tunnel-private-key"
                                                                  :tunnel-private-key-passphrase "tunnel-private-key-passphrase"
                                                                  :access-token                  "access-token"
                                                                  :refresh-token                 "refresh-token"}
                                                    :id          (mt/id)}
                                                   {:service-account-json          secret/protected-password
                                                    :password                      secret/protected-password
                                                    :pass                          secret/protected-password
                                                    :tunnel-pass                   secret/protected-password
                                                    :tunnel-private-key            secret/protected-password
                                                    :tunnel-private-key-passphrase secret/protected-password
                                                    :access-token                  secret/protected-password
                                                    :refresh-token                 secret/protected-password})))))

(deftest update-database-engine-changed-details-not-merged-test
  (let [existing-details {:host "localhost",
                          :port 5432,
                          :dbname "postgres",
                          :user "postgres"
                          :password "password",
                          :schema-filters-type "all"
                          :ssl false,
                          :tunnel-enabled false,
                          :advanced-options false}
        new-details      {:host "mysql.example.com",
                          :port 3306,
                          :dbname "shop",
                          :user "shop",
                          :password "password",
                          :advanced-options false}]
    ;; saving a Database validates its details through the driver, which loads it on first use -- and a driver namespace
    ;; cannot load while one of its multimethods is redefined below
    (driver/the-initialized-driver :mysql)
    (with-redefs [driver/can-connect? (constantly true)]
      (testing "when the engine changes, the existing details are not merged into the new ones (#77480)"
        (mt/with-temp [:model/Database {db-id :id} {:engine :postgres, :details existing-details}]
          (api-update-database! 200 db-id {:engine :mysql, :details new-details})
          (is (= new-details
                 (t2/select-one-fn :details :model/Database :id db-id))))
        (testing "without an engine change, existing details are still merged into partial updates"
          (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres :details existing-details}]
            (api-update-database! 200 db-id {:details {:port 5433, :password "password"}})
            (is (= (assoc existing-details :port 5433)
                   (t2/select-one-fn :details :model/Database :id db-id)))))))))

(deftest secret-file-paths-returned-by-api-test
  (mt/with-driver :secret-test-driver
    (testing "File path values for secrets are returned as plaintext in the API (#20030)"
      (mt/with-model-cleanup [:model/Database :model/Secret]
        (let [[database] (database/create-databases! [{:engine  :secret-test-driver
                                                       :name    "Test secret DB with password path"
                                                       :details {:host           "localhost"
                                                                 :password-path "/path/to/password.txt"}}])]
          (is (=? {:password-options "local"
                   :password-path  "/path/to/password.txt"}
                  (as-> (u/the-id database) d
                    (format "database/%d" d)
                    (mt/user-http-request :crowberto :get 200 d)
                    (:details d)))))))))

;; these descriptions use deferred-tru because the `defsetting` macro complains if they're not, but since these are in
;; tests they won't get scraped for i18n purposes so it's ok.
(defsetting test-db-local-setting-public
  (deferred-tru "Test Database-local Setting with internal visibility.")
  :database-local :only
  :visibility :public
  :type :integer)

(defsetting test-db-local-setting-authenticated
  (deferred-tru "Test Database-local Setting with internal visibility.")
  :database-local :only
  :visibility :authenticated
  :type :integer)

(defsetting test-db-local-setting-admin
  (deferred-tru "Test Database-local Setting with internal visibility.")
  :database-local :only
  :visibility :admin
  :type :integer)

(defsetting test-db-local-setting-internal
  "Test Database-local Setting with internal visibility."
  :database-local :only
  :visibility :internal
  :type :integer)

(defsetting test-db-local-setting-admin-write-public-read
  (deferred-tru "Test Database-local Setting with admin-write-public-read visibility.")
  :database-local :only
  :visibility :admin-write-public-read
  :type :integer)

(defsetting test-db-local-setting-admin-write-authed-read
  (deferred-tru "Test Database-local Setting with admin-write-authed-read visibility.")
  :database-local :only
  :visibility :admin-write-authed-read
  :type :integer)

(deftest database-local-settings-come-back-with-database-test
  (testing "Database-local Settings should come back with"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:test-db-local-setting-public        1
                                                                 :test-db-local-setting-authenticated 1
                                                                 :test-db-local-setting-admin         1
                                                                 :test-db-local-setting-internal      1}}
      (doseq [[user user-type] {:crowberto :admin, :rasta :non-admin}]
        (doseq [{:keys [endpoint response]} [{:endpoint "GET /api/database/:id"
                                              :response (fn []
                                                          (mt/user-http-request user :get 200 (format "database/%d" (mt/id))))}
                                             {:endpoint "GET /api/database"
                                              :response (fn []
                                                          (some
                                                           (fn [database]
                                                             (when (= (:id database) (mt/id))
                                                               database))
                                                           (:data (mt/user-http-request user :get 200 "database"))))}]]
          (testing endpoint
            (let [{:keys [settings], :as response} (response)]
              (is (map? response))
              (is (map? settings))
              (doseq [{:keys [setting visible?]} [{:setting  :test-db-local-setting-public
                                                   :visible? (if (= user-type :non-admin) true true)}
                                                  {:setting  :test-db-local-setting-authenticated
                                                   :visible? (if (= user-type :non-admin) true true)}
                                                  {:setting  :test-db-local-setting-admin
                                                   :visible? (if (= user-type :non-admin) false true)}
                                                  {:setting  :test-db-local-setting-internal
                                                   :visible? (if (= user-type :non-admin) false false)}]
                      :let                       [{:keys [visibility]} (setting/resolve-setting setting)]]
                (testing (format "\nIf Setting visibility is %s, %s user should %s be able to see its value"
                                 visibility user-type (if visible? "SHOULD" "SHOULD NOT"))
                  (testing (format "\nresponse = %s" (u/pprint-to-str response))
                    (if visible?
                      (is (partial= {setting 1}
                                    settings))
                      (is (not (contains? settings setting))))))))))))))

(deftest admins-set-database-local-settings-test
  (testing "Admins should be allowed to update Database-local Settings (#19409)"
    (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings nil}
      (letfn [(settings []
                (t2/select-one-fn :settings :model/Database :id (mt/id)))
              (set-settings! [m]
                (with-redefs [driver.settings/*allow-testing-h2-connections* true]
                  (u/prog1 (mt/user-http-request :crowberto :put 200 (format "database/%d" (mt/id))
                                                 {:settings m})
                    (is (=? {:id (mt/id)}
                            <>)))))]
        (testing "Should not contain :unaggregated-query-row-limit"
          (is (=? {:unaggregated-query-row-limit (symbol "nil #_\"key is not present.\"")}
                  (settings))))
        (testing "Set initial value"
          (testing "response"
            (is (=? {:settings {:unaggregated-query-row-limit 1337}}
                    (set-settings! {:unaggregated-query-row-limit 1337}))))
          (testing "App DB"
            (is (=? {:unaggregated-query-row-limit 1337}
                    (settings)))))
        (testing "Setting a different value should not affect anything not specified (PATCH-style update)"
          (testing "response"
            (is (=? {:settings {:unaggregated-query-row-limit 1337
                                :database-enable-actions      true}}
                    (set-settings! {:database-enable-actions true}))))
          (testing "App DB"
            (is (=? {:unaggregated-query-row-limit 1337
                     :database-enable-actions      true}
                    (settings)))))
        (testing "Update existing value"
          (testing "response"
            (is (=? {:settings {:unaggregated-query-row-limit 1337
                                :database-enable-actions      false}}
                    (set-settings! {:database-enable-actions false}))))
          (testing "App DB"
            (is (=? {:unaggregated-query-row-limit 1337
                     :database-enable-actions      false}
                    (settings)))))
        (testing "Unset a value"
          (testing "response"
            (is (=? {:settings {:database-enable-actions      false
                                :unaggregated-query-row-limit (symbol "nil #_\"key is not present.\"")}}
                    (set-settings! {:unaggregated-query-row-limit nil}))))
          (testing "App DB"
            (is (=? {:database-enable-actions      false
                     :unaggregated-query-row-limit (symbol "nil #_\"key is not present.\"")}
                    (settings)))))))))

(deftest database-managers-cannot-set-admin-only-database-local-settings-test
  (testing "PUT /api/database/:id refuses admin-write database-local settings from a database manager"
    (when config/ee-available?
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details (:details (mt/db))}]
          (mt/with-user-in-groups [group {:name "Database managers"}
                                   user  [group]]
            (data-perms/set-database-permission! group db-id :perms/manage-database :yes)
            (letfn [(settings []
                      (t2/select-one-fn :settings :model/Database :id db-id))]
              (testing "control: the user can set an :authenticated database-local setting"
                (mt/user-http-request user :put 200 (format "database/%d" db-id)
                                      {:settings {:test-db-local-setting-authenticated 1}})
                (is (=? {:test-db-local-setting-authenticated 1}
                        (settings))))
              (doseq [k [:test-db-local-setting-admin
                         :test-db-local-setting-admin-write-public-read
                         :test-db-local-setting-admin-write-authed-read]]
                (testing k
                  (mt/user-http-request user :put 403 (format "database/%d" db-id) {:settings {k 1}})
                  (is (=? {k (symbol "nil #_\"key is not present.\"")}
                          (settings)))
                  (testing "while an admin can"
                    (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id) {:settings {k 2}})
                    (is (= 2 (get (settings) k)))))))))))))

(deftest hide-undefined-setting-test
  (testing "undefined settings are hidden from the response without logging an error"
    (mt/with-temp [:model/Database {db-id :id} {:settings {:undefined-setting true}}]
      (mt/with-log-messages-for-level [messages :error]
        (is (not (contains? (:settings (mt/user-http-request :crowberto :get 200 (str "database/" db-id)))
                            :undefined-setting)))
        (is (not-any? #(str/includes? (:message %) "undefined-setting") (messages)))))))

(deftest autocomplete-suggestions-do-not-include-dashboard-cards
  (testing "GET /api/database/:id/card_autocomplete_suggestions"
    (mt/with-temp
      [:model/Dashboard {dash-id :id} {}
       :model/Card {card-id :id} {:dashboard_id dash-id :name "flozzlebarger"}]
      (testing "dashboard cards are excluded"
        (is (= []
               (mt/user-http-request :rasta :get 200
                                     (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                     :query "flozzlebarger"))))
      (testing "dashboard cards can be included if you pass `include_dashboard_questions=true`"
        (is (= 1
               (count
                (mt/user-http-request :rasta :get 200
                                      (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                      :query "flozzlebarger"
                                      :include_dashboard_questions "true")))))
      (testing "sanity check: removing the `dashboard_id` lets us get it"
        (t2/update! :model/Card :id card-id {:dashboard_id nil})
        (is (= 1
               (count
                (mt/user-http-request :rasta :get 200
                                      (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                      :query "flozzlebarger"))))))))

(deftest healthcheck-works
  (testing "GET /api/database/:id/healthcheck"
    (mt/with-temp [:model/Database {id :id} {}]
      (with-redefs [driver/available?   (constantly true)
                    driver/can-connect? (constantly true)]
        (is (= {:status "ok"} (mt/user-http-request :crowberto :get 200 (str "database/" id "/healthcheck"))))))
    (mt/with-temp [:model/Database {id :id} {}]
      (testing "connection throws"
        (with-redefs [driver/available? (constantly true)
                      driver/can-connect? (fn [& _args]
                                            (throw (Exception. "oh no")))]
          (is (= {:status "error"
                  :message "oh no"}
                 (mt/user-http-request :crowberto :get 200 (str "database/" id "/healthcheck"))))))
      (testing "connection just fails, doesn't throw"
        (with-redefs [driver/available? (constantly true)
                      driver/can-connect? (constantly false)]
          (is (= {:status "error"
                  :message "Failed to connect to Database"}
                 (mt/user-http-request :crowberto :get 200 (str "database/" id "/healthcheck")))))))
    (testing "stub database reports that it has no connection details without trying to connect"
      (mt/with-temp [:model/Database {id :id} {:is_stub true :details {}}]
        (with-redefs [driver/available?   (constantly true)
                      driver/can-connect? (constantly true)]
          (is (= {:status  "error"
                  :message "This database has placeholder connection details. Replace that with actual connection details to make this connection Active."}
                 (mt/user-http-request :crowberto :get 200 (str "database/" id "/healthcheck")))))))
    (when config/ee-available?
      (testing "connection-type passed and configured"
        (mt/with-premium-features #{:writable-connection}
          (mt/with-temp [:model/Database {id :id} {:details {:host "primary"}
                                                   :write_data_details {:host "write"}}]
            (with-redefs [driver/available? (constantly true)
                          driver/can-connect? (constantly true)]
              (is (= {:status "ok"}
                     (mt/user-http-request :crowberto :get 200 (str "database/" id "/healthcheck?connection-type=write-data")))))))))
    (testing "connection-type passed but not configured returns 400"
      (mt/with-temp [:model/Database {id :id} {:details {:host "primary"}}]
        (mt/with-dynamic-fn-redefs [driver/available? (constantly true)]
          (is (mt/user-http-request :crowberto :get 400 (str "database/" id "/healthcheck?connection-type=write-data"))))))
    (testing "invalid connection-type value returns 400"
      (mt/with-temp [:model/Database {id :id} {}]
        (is (mt/user-http-request :crowberto :get 400 (str "database/" id "/healthcheck?connection-type=invalid")))))))

(defsetting api-test-missing-premium-feature
  "A feature used for testing /settings-available (1)"
  :type :boolean
  :database-local :only
  :feature :forever-withheld-feature)

(defsetting api-test-missing-driver-feature
  "A feature used for testing /settings-available (2)"
  :type :boolean
  :database-local :only
  ;; Something h2 will never support
  :driver-feature :test/jvm-timezone-setting)

(defsetting api-test-disabled-for-database
  "A feature used for testing /settings-available (3)"
  :type :boolean
  :default false
  :database-local :only
  :enabled-for-db? (constantly false))

(defsetting api-test-disabled-for-custom-reasons
  "A feature used for testing /settings-available (4)"
  :type :boolean
  :database-local :only
  :enabled-for-db? (fn [_]
                     (setting/custom-disabled-reasons! [{:key :custom/one, :type :warning, :message "Because..."}
                                                        {:key :custom/two, :type :warning, :message "Also..."}])))

(defsetting api-test-disabled-for-multiple-reasons
  "A feature used for testing /settings-available (5)"
  :type :boolean
  :database-local :only
  ;; Something h2 will never support
  :driver-feature :test/jvm-timezone-setting
  :enabled-for-db? (fn [_]
                     (setting/custom-disabled-reasons! [{:key :custom/three, :type :error, :message "Never"}])))

(deftest settings-available-test
  (testing "GET /api/database/:id/settings-available"
    (mt/with-premium-features #{:table-data-editing}
      (mt/with-temp [:model/Database {id :id} {:engine :h2}]
        (testing "returns database-local settings with correct business logic"
          (let [settings (:settings (mt/user-http-request :rasta :get 200 (str "database/" id "/settings-available")))]
            (is (= {:unaggregated-query-row-limit
                    {:enabled true}

                    :api-test-missing-driver-feature
                    {:enabled false
                     :reasons [{:key     "driver-feature-missing"
                                :type    "error"
                                :message "The H2 driver does not support the `jvm-timezone-setting` feature"}]}

                    :api-test-disabled-for-database
                    {:enabled false
                     :reasons [{:key     "disabled-for-db"
                                :type    "error"
                                :message "This database does not support this setting"}]}

                    :api-test-disabled-for-custom-reasons
                    {:enabled true
                     :reasons [{:key "custom/one", :type "warning", :message "Because..."}
                               {:key "custom/two", :type "warning", :message "Also..."}]}

                    :api-test-disabled-for-multiple-reasons
                    {:enabled false
                     :reasons [{:key     "driver-feature-missing"
                                :type    "error"
                                :message "The H2 driver does not support the `jvm-timezone-setting` feature"}
                               {:key     "custom/three"
                                :type    "error"
                                :message "Never"}]}}
                   (select-keys settings [:unaggregated-query-row-limit
                                          :api-test-missing-premium-feature
                                          :api-test-missing-driver-feature
                                          :api-test-disabled-for-database
                                          :api-test-disabled-for-custom-reasons
                                          :api-test-disabled-for-multiple-reasons])))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         can-query filter tests                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest list-databases-can-query-filter-test
  (testing "GET /api/database with can-query=true filters to only queryable databases"
    (mt/with-temp [:model/Database {db-1-id :id} {:name "Queryable DB"}
                   :model/Database {db-2-id :id} {:name "Not Queryable DB"}
                   :model/Table    _             {:db_id db-1-id :name "table1" :active true}
                   :model/Table    _             {:db_id db-2-id :name "table2" :active true}
                   :model/PermissionsGroup {pg-id :id :as pg} {}
                   :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id pg-id}]
      (t2/delete! :model/DataPermissions :db_id db-1-id)
      (t2/delete! :model/DataPermissions :db_id db-2-id)
      ;; Grant full permissions to db-1 (queryable)
      (data-perms/set-database-permission! pg db-1-id :perms/view-data :unrestricted)
      (data-perms/set-database-permission! pg db-1-id :perms/create-queries :query-builder)
      ;; Grant only view-data to db-2 (not queryable)
      (data-perms/set-database-permission! pg db-2-id :perms/view-data :unrestricted)
      (let [response (->> (mt/user-http-request :rasta :get 200 "database" :can-query true)
                          :data
                          (filter #(#{db-1-id db-2-id} (:id %))))]
        (is (= 1 (count response)))
        (is (= "Queryable DB" (-> response first :name)))))))

(deftest list-schemas-can-query-filter-test
  (testing "GET /api/database/:id/schemas with can-query=true filters to only schemas with queryable tables"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1 {:db_id db-id :schema "queryable_schema" :name "t1" :active true}
                   :model/Table    _ {:db_id db-id :schema "not_queryable_schema" :name "t2" :active true}]
      (mt/with-no-data-perms-for-all-users!
        ;; Grant view-data at database level (required for accessing the endpoint)
        (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
        ;; Grant create-queries only to t1 (queryable)
        (data-perms/set-table-permission! (perms-group/all-users) t1 :perms/create-queries :query-builder)
        (let [response (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id) :can-query true)]
          (is (= ["queryable_schema"] response)))))))

(deftest list-schema-tables-can-query-filter-test
  (testing "GET /api/database/:id/schema/:schema with can-query=true filters to only queryable tables"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    t1 {:db_id db-id :schema "test_schema" :name "queryable_table" :active true}
                   :model/Table    _ {:db_id db-id :schema "test_schema" :name "not_queryable_table" :active true}]
      (mt/with-no-data-perms-for-all-users!
        ;; Grant view-data at database level (required for accessing the endpoint)
        (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
        ;; Grant create-queries only to t1 (queryable)
        (data-perms/set-table-permission! (perms-group/all-users) t1 :perms/create-queries :query-builder)
        (let [response (mt/user-http-request :rasta :get 200 (format "database/%d/schema/%s" db-id "test_schema") :can-query true)]
          (is (= 1 (count response)))
          (is (= "queryable_table" (-> response first :name))))))))

(deftest list-databases-includes-manage-permissions-test
  (testing "GET /api/database includes databases where user has manage-database permission (details :yes)"
    (mt/with-temp [:model/Database {db-1-id :id} {:name "Query DB"}
                   :model/Database {db-2-id :id} {:name "Manage DB"}
                   :model/Database {db-3-id :id} {:name "No Access DB"}
                   :model/Table    _             {:db_id db-1-id :name "table1" :active true}
                   :model/Table    _             {:db_id db-2-id :name "table2" :active true}
                   :model/Table    _             {:db_id db-3-id :name "table3" :active true}
                   :model/PermissionsGroup {pg-id :id :as pg} {}
                   :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id pg-id}]
      (t2/delete! :model/DataPermissions :db_id db-1-id)
      (t2/delete! :model/DataPermissions :db_id db-2-id)
      (t2/delete! :model/DataPermissions :db_id db-3-id)
      ;; Grant query permissions to db-1 (queryable)
      (data-perms/set-database-permission! pg db-1-id :perms/view-data :unrestricted)
      (data-perms/set-database-permission! pg db-1-id :perms/create-queries :query-builder)
      ;; Grant only manage-database (details) permission to db-2 (no query access)
      (data-perms/set-database-permission! pg db-2-id :perms/manage-database :yes)
      ;; No permissions for db-3

      (let [response (->> (mt/user-http-request :rasta :get 200 "database")
                          :data
                          (filter #(#{db-1-id db-2-id db-3-id} (:id %)))
                          (map :name)
                          set)]
        (testing "Both query-accessible and manage-accessible databases should be included"
          (is (contains? response "Query DB"))
          (is (contains? response "Manage DB")))
        (testing "Database with no permissions should not be included"
          (is (not (contains? response "No Access DB"))))))))

;;; ----------------------------------------- write_data_details tests -----------------------------------------

(deftest ^:parallel upsert-sensitive-fields-write-data-details-test
  (testing "upsert-sensitive-fields works with :write_data_details key"
    (is (= {:host "localhost"
            :port 5432
            :password "new-password"}
           (#'api.database/upsert-sensitive-fields
            {:engine :h2
             :id (mt/id)
             :details {:host "localhost" :port 5432 :password "main-pass"}
             :write_data_details {:host "localhost" :port 5432 :password "write-pass"}}
            {:host "localhost"
             :port 5432
             :password "new-password"}
            :write_data_details)))
    (testing "protected passwords are replaced from original"
      (is (= {:host "localhost"
              :port 5432
              :password "write-pass"}
             (#'api.database/upsert-sensitive-fields
              {:engine :h2
               :id (mt/id)
               :details {:host "localhost" :port 5432 :password "main-pass"}
               :write_data_details {:host "localhost" :port 5432 :password "write-pass"}}
              {:host "localhost"
               :port 5432
               :password secret/protected-password}
              :write_data_details))))))

(deftest get-database-write-data-details-test
  (testing "GET /api/database/:id"
    (testing "Superusers see write_data_details with sensitive fields redacted"
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                  :details {:host "localhost"}
                                                  :write_data_details {:host "write-host"
                                                                       :password "secret-write-pass"}}]
        (let [response (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
          (is (some? (:write_data_details response)))
          (is (= "write-host" (get-in response [:write_data_details :host])))
          (is (= secret/protected-password (get-in response [:write_data_details :password]))))))
    (testing "Regular users do not see write_data_details"
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                  :details {:host "localhost"}
                                                  :write_data_details {:host "write-host"}}]
        (let [response (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))]
          (is (not (contains? response :write_data_details)))
          (is (not (contains? response :details))))))))

(deftest update-database-write-data-details-test
  (testing "PUT /api/database/:id with write_data_details"
    (testing "Superusers can set write_data_details"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (let [response (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                                 {:write_data_details {:host "write-host"
                                                                       :password "write-pass"
                                                                       :write-data-connection true}})]
              (is (= "write-host" (get-in response [:write_data_details :host])))
              (is (= secret/protected-password (get-in response [:write_data_details :password])))
              (let [db (t2/select-one :model/Database :id db-id)]
                (is (= {:host "write-host" :password "write-pass" :write-data-connection true}
                       (:write_data_details db)))))))))
    (testing "Superusers can clear write_data_details by setting it to nil"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}
                                                    :write_data_details {:host "write-host"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:write_data_details nil})
            (let [db (t2/select-one :model/Database :id db-id)]
              (is (nil? (:write_data_details db))))))))
    (testing "Sensitive fields are preserved when protected-password is sent"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}
                                                    :write_data_details {:host "write-host"
                                                                         :password "original-pass"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:write_data_details {:host "write-host"
                                                        :schema-filters-type "all"
                                                        :password secret/protected-password
                                                        :write-data-connection true}})
            (let [db (t2/select-one :model/Database :id db-id)]
              (is (= "all" (get-in db [:write_data_details :schema-filters-type])))
              (is (= "original-pass" (get-in db [:write_data_details :password]))))))))
    (testing "Pro and Enterprise plans can set write_data_details with :writable-connection-basic"
      (mt/with-premium-features #{:writable-connection-basic}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:write_data_details {:host "write-host" :write-data-connection true}})
            (is (= {:host "write-host" :write-data-connection true}
                   (t2/select-one-fn :write_data_details :model/Database :id db-id)))))))
    (testing "Returns 402 without :writable-connection feature"
      (mt/with-dynamic-fn-redefs [premium-features/has-feature? (constantly false)]
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}}]
          (mt/user-http-request :crowberto :put 402 (format "database/%d" db-id)
                                {:write_data_details {:host "write-host"}}))))))

(deftest put-validates-write-data-details-connection-test
  (when config/ee-available?
    (testing "PUT /api/database/:id returns 400 when write connection test fails"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (with-redefs [driver/can-connect? (fn [_engine details]
                                              (if (:write-data-connection details)
                                                (throw (Exception. "Write connection failed"))
                                                true))]
            (let [response (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                                 {:write_data_details {:host "totally-bogus-host"
                                                                       :write-data-connection true}})]
              (is (= "Write connection failed" (:message response))))))))))

(deftest write-data-details-guardrails-test
  (testing "PUT /api/database/:id write_data_details guardrails"
    (testing "write-data-connection must not be truthy in details"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "write-data-connection must not be set in details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:details {:host                  "localhost"
                                                  :write-data-connection true}}))))))
    (testing "write-data-connection must be truthy in write_data_details"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "write-data-connection must be set in write_data_details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:write_data_details {:host "write-host"}}))))))
    (testing "Destination-database must be false in write_data_details"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "destination-database must be false in write_data_details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:write_data_details {:host                  "write-host"
                                                             :write-data-connection true
                                                             :destination-database  true}}))))))
    (testing "Fields hidden for write connections must not be in write_data_details"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (str/includes?
               (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                     {:write_data_details {:host                  "write-host"
                                                           :write-data-connection true
                                                           :auto_run_queries      true}})
               "write_data_details must not contain fields hidden for write connections")))))
    (testing "Cannot set write_data_details on a destination database"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {router-id :id} {:engine  :h2
                                                        :details {:host "localhost"}}
                       :model/Database {dest-id :id} {:engine             :h2
                                                      :details            {:host "localhost"}
                                                      :router_database_id router-id}]
          (with-redefs [driver/can-connect? (constantly true)]
            (is (= "Cannot configure a write connection on a destination database."
                   (mt/user-http-request :crowberto :put 400 (format "database/%d" dest-id)
                                         {:write_data_details {:host                  "write-host"
                                                               :write-data-connection true}})))))))
    (testing "Cannot set write_data_details on a router database"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-temp [:model/Database {router-id :id} {:engine  :h2
                                                        :details {:host "localhost"}}
                       :model/Database {_dest-id :id} {:engine :h2
                                                       :details {:host "localhost"}
                                                       :router_database_id router-id}]
          (is (= "Cannot configure a write connection on a router database"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" router-id)
                                       {:write_data_details {:host "write-host"
                                                             :write-data-connection true}}))))))))

;;; ----------------------------------------- admin_details tests -----------------------------------------

(deftest ^:parallel upsert-sensitive-fields-admin-details-test
  (testing "upsert-sensitive-fields works with :admin_details key"
    (is (= {:host "localhost"
            :port 5432
            :password "new-password"}
           (#'api.database/upsert-sensitive-fields
            {:engine :h2
             :id (mt/id)
             :details {:host "localhost" :port 5432 :password "main-pass"}
             :admin_details {:host "localhost" :port 5432 :password "admin-pass"}}
            {:host "localhost"
             :port 5432
             :password "new-password"}
            :admin_details)))
    (testing "protected passwords are replaced from original"
      (is (= {:host "localhost"
              :port 5432
              :password "admin-pass"}
             (#'api.database/upsert-sensitive-fields
              {:engine :h2
               :id (mt/id)
               :details {:host "localhost" :port 5432 :password "main-pass"}
               :admin_details {:host "localhost" :port 5432 :password "admin-pass"}}
              {:host "localhost"
               :port 5432
               :password secret/protected-password}
              :admin_details))))))

(deftest get-database-admin-details-test
  (testing "GET /api/database/:id"
    (testing "Superusers see admin_details with sensitive fields redacted"
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                  :details {:host "localhost"}
                                                  :admin_details {:host "admin-host"
                                                                  :password "secret-admin-pass"}}]
        (let [response (mt/user-http-request :crowberto :get 200 (format "database/%d" db-id))]
          (is (= "admin-host" (get-in response [:admin_details :host])))
          (is (= secret/protected-password (get-in response [:admin_details :password]))))))
    (testing "Regular users do not see admin_details"
      (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                  :details {:host "localhost"}
                                                  :admin_details {:host "admin-host"}}]
        (let [response (mt/user-http-request :rasta :get 200 (format "database/%d" db-id))]
          (is (not (contains? response :admin_details)))
          (is (not (contains? response :details))))))))

(deftest update-database-admin-details-test
  (testing "PUT /api/database/:id with admin_details"
    (testing "Superusers can set admin_details"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (let [response (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                                 {:admin_details {:host "admin-host"
                                                                  :password "admin-pass"
                                                                  :admin-connection true}})]
              (is (= "admin-host" (get-in response [:admin_details :host])))
              (is (= secret/protected-password (get-in response [:admin_details :password])))
              (let [db (t2/select-one :model/Database :id db-id)]
                (is (= {:host "admin-host" :password "admin-pass" :admin-connection true}
                       (:admin_details db)))))))))
    (testing "Superusers can clear admin_details by setting it to nil"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}
                                                    :admin_details {:host "admin-host"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:admin_details nil})
            (let [db (t2/select-one :model/Database :id db-id)]
              (is (nil? (:admin_details db))))))))
    (testing "Sensitive fields are preserved when protected-password is sent"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}
                                                    :admin_details {:host "admin-host"
                                                                    :password "original-pass"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:admin_details {:host "admin-host"
                                                   :schema-filters-type "all"
                                                   :password secret/protected-password
                                                   :admin-connection true}})
            (let [db (t2/select-one :model/Database :id db-id)]
              (is (= "all" (get-in db [:admin_details :schema-filters-type])))
              (is (= "original-pass" (get-in db [:admin_details :password]))))))))
    (testing "Returns 402 without :workspaces feature"
      (mt/with-dynamic-fn-redefs [premium-features/has-feature? (constantly false)]
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2
                                                    :details {:host "localhost"}}]
          (mt/user-http-request :crowberto :put 402 (format "database/%d" db-id)
                                {:admin_details {:host "admin-host"}}))))))

(deftest update-database-preserves-overlay-details-test
  (testing "PUT /api/database/:id without write_data_details/admin_details keys"
    (testing "preserves nullable fields instead of nil-ing them out"
      (mt/with-premium-features #{:writable-connection :workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine             :h2
                                                    :details            {:host "localhost"}
                                                    :write_data_details {:host "write-host"}
                                                    :admin_details      {:host "admin-host"}}]
          (with-redefs [driver/can-connect? (constantly true)]
            (mt/user-http-request :crowberto :put 200 (format "database/%d" db-id)
                                  {:name "Renamed DB"})
            (is (=? {:name               "Renamed DB"
                     :write_data_details {:host "write-host"}
                     :admin_details      {:host "admin-host"}}
                    (t2/select-one :model/Database :id db-id)))))))))

(deftest put-validates-admin-details-connection-test
  (when config/ee-available?
    (testing "PUT /api/database/:id returns 400 when admin connection test fails"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (with-redefs [driver/can-connect? (fn [_engine details]
                                              (if (:admin-connection details)
                                                (throw (Exception. "Admin connection failed"))
                                                true))]
            (let [response (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                                 {:admin_details {:host "totally-bogus-host"
                                                                  :admin-connection true}})]
              (is (= "Admin connection failed" (:message response))))))))))

(deftest admin-details-guardrails-test
  (testing "PUT /api/database/:id admin_details guardrails"
    (testing "admin-connection must not be truthy in details"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "admin-connection must not be set in details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:details {:host             "localhost"
                                                  :admin-connection true}}))))))
    (testing "admin-connection must be truthy in admin_details"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "admin-connection must be set in admin_details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:admin_details {:host "admin-host"}}))))))
    (testing "Destination-database must be false in admin_details"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (= "destination-database must be false in admin_details"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                       {:admin_details {:host                 "admin-host"
                                                        :admin-connection     true
                                                        :destination-database true}}))))))
    (testing "Fields hidden for admin connections must not be in admin_details"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                    :details {:host "localhost"}}]
          (is (str/includes?
               (mt/user-http-request :crowberto :put 400 (format "database/%d" db-id)
                                     {:admin_details {:host             "admin-host"
                                                      :admin-connection true
                                                      :auto_run_queries true}})
               "admin_details must not contain fields hidden for admin connections")))))
    (testing "Cannot set admin_details on a destination database"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {router-id :id} {:engine  :h2
                                                        :details {:host "localhost"}}
                       :model/Database {dest-id :id}   {:engine             :h2
                                                        :details            {:host "localhost"}
                                                        :router_database_id router-id}]
          (with-redefs [driver/can-connect? (constantly true)]
            (is (= "Cannot configure an admin connection on a destination database."
                   (mt/user-http-request :crowberto :put 400 (format "database/%d" dest-id)
                                         {:admin_details {:host             "admin-host"
                                                          :admin-connection true}})))))))
    (testing "Cannot set admin_details on a router database"
      (mt/with-premium-features #{:workspaces}
        (mt/with-temp [:model/Database {router-id :id} {:engine  :h2
                                                        :details {:host "localhost"}}
                       :model/Database {_dest-id :id}  {:engine             :h2
                                                        :details            {:host "localhost"}
                                                        :router_database_id router-id}]
          (is (= "Cannot configure an admin connection on a router database"
                 (mt/user-http-request :crowberto :put 400 (format "database/%d" router-id)
                                       {:admin_details {:host             "admin-host"
                                                        :admin-connection true}}))))))))

(deftest databases-list-can-upload-respects-view-data-test
  (testing "GET /api/database/:id can_upload reflects the user's view-data permission, not just uploads_enabled"
    (mt/with-temp [:model/Database {db-id :id} {:engine              :postgres
                                                :uploads_enabled     true
                                                :uploads_schema_name "public"}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/manage-database :yes)
        (testing "view-data blocked => can_upload is false"
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :blocked)
          (is (false? (:can_upload (mt/user-http-request :rasta :get 200 (str "database/" db-id))))))
        (testing "unrestricted view-data + query-builder create-queries => can_upload is true"
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder)
          (is (true? (:can_upload (mt/user-http-request :rasta :get 200 (str "database/" db-id))))))))))

(deftest native-permissions-value-test
  (testing "GET /api/database :native_permissions is :write only when create-queries is :query-builder-and-native (#39053)"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (letfn [(native-perms []
                (->> (mt/user-http-request :rasta :get 200 "database")
                     :data
                     (m/find-first (comp #{db-id} :id))
                     :native_permissions
                     keyword))]
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder)
          (is (= :none (native-perms)))
          (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder-and-native)
          (is (= :write (native-perms)))
          (testing "revoking native access reverts :native_permissions to :none"
            (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder)
            (is (= :none (native-perms)))))))))

(deftest idfields-excludes-model-cards-test
  (testing "GET /api/database/:id/idfields only returns real table/field pairs, never model Cards (#31663)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card _ {:type          :model
                                    :name          "Orders Model"
                                    :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
        (let [rows (mt/user-http-request :crowberto :get 200 (format "database/%d/idfields" (mt/id)))]
          (is (seq rows))
          (is (every? #(t2/exists? :model/Table :id (:table_id %)) rows))
          (is (every? #(t2/exists? :model/Field :id (:id %)) rows)))))))

(deftest get-schema-tables-include-measures-test
  (let [mp          (mt/metadata-provider)
        schema      (t2/select-one-fn :schema :model/Table :id (mt/id :orders))
        orders-name (t2/select-one-fn :name :model/Table :id (mt/id :orders))
        people-name (t2/select-one-fn :name :model/Table :id (mt/id :people))]
    (testing "GET /api/database/:id/schema/:schema?include_measures=true hydrates :measures per table"
      (mt/with-temp [:model/Measure _ {:name       "Some measure"
                                       :creator_id (mt/user->id :crowberto)
                                       :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                       (lib/aggregate (lib/count)))}]
        (let [tables  (mt/user-http-request :crowberto :get 200
                                            (format "database/%d/schema/%s" (mt/id) schema)
                                            :include_measures true)
              by-name (into {} (map (juxt :name identity)) tables)]
          (is (seq (:measures (get by-name orders-name))))
          (is (= [] (:measures (get by-name people-name)))))))
    (testing "measures key is omitted when include_measures is not passed"
      (let [tables (mt/user-http-request :crowberto :get 200
                                         (format "database/%d/schema/%s" (mt/id) schema))]
        (is (not (contains? (first tables) :measures)))))))

(deftest delete-database-cascades-to-content-test
  (testing "DELETE /api/database/:id removes the database's dependent Cards and Segments"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    {t :id}     {:db_id db-id}
                   :model/Card     {c :id}     {:database_id db-id :table_id t}
                   :model/Segment  {s :id}     {:definition (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                              (-> (lib/query mp (lib.metadata/table mp t))
                                                                  (lib/filter (lib/= 1 1))))}]
      (mt/user-http-request :crowberto :delete 204 (format "database/%d" db-id))
      (is (not (t2/exists? :model/Database :id db-id)))
      (is (not (t2/exists? :model/Card :id c)))
      (is (not (t2/exists? :model/Segment :id s))))))

(deftest ^:mb/driver-tests restore-sample-database-endpoint-test
  (testing "POST /api/database/sample_database"
    (testing "requires a superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 "database/sample_database"))))
    (testing "restores and returns the sample database"
      (mt/with-model-cleanup [:model/Database]
        (is (=? {:is_sample true}
                (mt/user-http-request :crowberto :post 200 "database/sample_database")))))))

(deftest sync-schema-request-runs-for-database-test
  (let [database-ids (atom [])]
    (mt/with-dynamic-fn-redefs [sync/schedule-database-sync! #(swap! database-ids conj %)]
      (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" (mt/id)))
      (is (= [(mt/id)] @database-ids)))))

(deftest database-by-name-test
  (testing "GET /api/database/by-name"
    (let [db-name (:name (mt/db))]
      (testing "returns the same Database as GET /api/database/:id"
        (is (= (mt/user-http-request :crowberto :get 200 (str "database/" (mt/id)))
               (mt/user-http-request :crowberto :get 200 "database/by-name" :db db-name))))
      (testing "takes the query params of GET /api/database/:id"
        (is (=? {:id     (mt/id)
                 :tables (mt/malli=? [:sequential {:min 1} :map])}
                (mt/user-http-request :crowberto :get 200 "database/by-name" :db db-name :include "tables")))
        (are [param] (= (mt/user-http-request :crowberto :get 200 (str "database/" (mt/id)) param true)
                        (mt/user-http-request :crowberto :get 200 "database/by-name" :db db-name param true))
          :include_editable_data_model
          :exclude_uneditable_details)
        (testing "and they change the permission check, as they do there"
          (mt/with-premium-features #{}
            (mt/user-http-request :rasta :get 200 "database/by-name" :db db-name)
            (are [param] (= "You don't have permissions to do that."
                            (mt/user-http-request :rasta :get 403 (str "database/" (mt/id)) param true)
                            (mt/user-http-request :rasta :get 403 "database/by-name" :db db-name param true))
              :include_editable_data_model
              :exclude_uneditable_details))))
      (testing "an unknown name is a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "database/by-name" :db "no such database"))))
      (testing "a name is required"
        (mt/user-http-request :crowberto :get 400 "database/by-name"))))
  (testing "PUT /api/database/by-name updates like PUT /api/database/:id"
    (mt/with-temp [:model/Database {db-id :id} {:name "by-name put" :engine :h2 :details {}}]
      (is (=? {:id db-id :description "Updated by name"}
              (mt/user-http-request :crowberto :put 200 "database/by-name" {:description "Updated by name"}
                                    :db "by-name put")))
      (is (= "Updated by name" (t2/select-one-fn :description :model/Database :id db-id)))
      (testing "and checks permissions"
        (mt/user-http-request :rasta :put 403 "database/by-name" {:description "No"} :db "by-name put")))))

(deftest database-by-name-twins-test
  (mt/with-temp [:model/Database {older :id} {:name "by-name twin" :engine :h2 :details {}}
                 :model/Database {newer :id} {:name "by-name twin" :engine :h2 :details {}}]
    (testing "GET names the oldest of the Databases with the name that the user can read"
      (is (=? {:id older}
              (mt/user-http-request :crowberto :get 200 "database/by-name" :db "by-name twin"))))
    (testing "PUT refuses a name that several Databases the user can read share, and changes none of them"
      (is (= "More than one Database has this name."
             (mt/user-http-request :crowberto :put 409 "database/by-name" {:description "Ambiguous"}
                                   :db "by-name twin")))
      (is (= #{nil} (t2/select-fn-set :description :model/Database :id [:in [older newer]]))))
    (testing "a Database the user cannot read does not take the name from one they can, so a name reveals nothing"
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) newer :perms/view-data :unrestricted)
        (data-perms/set-database-permission! (perms-group/all-users) newer :perms/create-queries :query-builder)
        (is (=? {:id newer}
                (mt/user-http-request :rasta :get 200 "database/by-name" :db "by-name twin")))
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 "database/by-name" {:description "No"} :db "by-name twin")))))))

(deftest database-by-name-exact-name-test
  (testing "a name names only the Database with exactly that name, where the app DB's collation ignores case and
           trailing spaces"
    (mt/with-temp [:model/Database {upper :id}   {:name "By-Name Exact" :engine :h2 :details {}}
                   :model/Database {lower :id}   {:name "by-name exact" :engine :h2 :details {}}
                   :model/Table    _             {:db_id upper :schema "S" :name "UPPER"}
                   :model/Table    {lower-t :id} {:db_id lower :schema "S" :name "LOWER"}]
      (is (=? {:id lower}
              (mt/user-http-request :crowberto :get 200 "database/by-name" :db "by-name exact")))
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 "database/by-name" :db "by-name exact ")))
      (testing "so a PUT changes that Database, and the other one does not make its name ambiguous"
        (is (=? {:id lower}
                (mt/user-http-request :crowberto :put 200 "database/by-name" {:description "Exact"}
                                      :db "by-name exact")))
        (is (= {upper nil, lower "Exact"}
               (t2/select-pk->fn :description :model/Database :id [:in [upper lower]]))))
      (testing "and GET /api/database/by-name/schema returns only its Tables"
        (is (=? [{:id lower-t}]
                (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                      :db "by-name exact" :schema "S"))))))
  (testing "GET /api/database/by-name/schema returns only the Tables with exactly the schema"
    (mt/with-temp [:model/Database {db-id :id}   {:name "by-name padded schemas" :engine :h2 :details {}}
                   :model/Table    {empty-t :id} {:db_id db-id :schema "" :name "EMPTY"}
                   :model/Table    {space-t :id} {:db_id db-id :schema " " :name "SPACE"}
                   :model/Table    {named-t :id} {:db_id db-id :schema "S" :name "NAMED"}
                   :model/Table    _             {:db_id db-id :schema "S " :name "PADDED"}]
      (is (=? [{:id empty-t}]
              (mt/user-http-request :crowberto :get 200 "database/by-name/schema" :db "by-name padded schemas")))
      (is (=? [{:id space-t}]
              (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                    :db "by-name padded schemas" :schema " ")))
      (is (=? [{:id named-t}]
              (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                    :db "by-name padded schemas" :schema "S")))
      (testing "and so do GET /api/database/:id/schema/ and GET /api/database/:id/schema/:schema"
        (is (=? [{:id named-t}]
                (mt/user-http-request :crowberto :get 200 (format "database/%d/schema/" db-id) :schema "S")))
        (is (=? [{:id named-t}]
                (mt/user-http-request :crowberto :get 200 (format "database/%d/schema/S" db-id))))))))

(deftest database-by-name-inexact-match-test
  (testing "a row is not found by a name that is not exactly its own, also when the app DB's collation matches the two"
    (mt/with-temp [:model/Database {db-id :id :as database} {:name "by-name collation" :engine :h2 :details {}}
                   :model/Table    {table-id :id :as table} {:db_id db-id :schema "S" :name "T"}]
      (testing "a Database"
        (mt/with-dynamic-fn-redefs [warehouses-rest.db/databases-named (constantly [database])]
          (is (=? {:id db-id}
                  (mt/user-http-request :crowberto :get 200 "database/by-name" :db "by-name collation")))
          (doseq [inexact ["By-Name Collation" "by-name collation "]]
            (testing (pr-str inexact)
              (is (= "Not found."
                     (mt/user-http-request :crowberto :get 404 "database/by-name" :db inexact)
                     (mt/user-http-request :crowberto :put 404 "database/by-name" {:description "No"} :db inexact)
                     (mt/user-http-request :crowberto :get 404 "database/by-name/schema" :db inexact :schema "S")))))
          (is (nil? (t2/select-one-fn :description :model/Database :id db-id)))))
      (testing "a schema"
        (mt/with-dynamic-fn-redefs [schema.table/schema-tables-list (constantly [table])]
          (is (=? [{:id table-id}]
                  (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                        :db "by-name collation" :schema "S")))
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "database/by-name/schema"
                                       :db "by-name collation" :schema "S ")
                 (mt/user-http-request :crowberto :get 404 (format "database/%d/schema/" db-id) :schema "S ")
                 (mt/user-http-request :crowberto :get 404 (format "database/%d/schema/S%%20" db-id)))))))))

(deftest database-by-name-schema-test
  (testing "GET /api/database/by-name/schema returns the Tables of a schema, like GET /api/database/:id/schema/:schema"
    (let [db-name (:name (mt/db))
          schema  (t2/select-one-fn :schema :model/Table :id (mt/id :venues))]
      (is (= (mt/user-http-request :crowberto :get 200 (format "database/%d/schema/%s" (mt/id) schema))
             (mt/user-http-request :crowberto :get 200 "database/by-name/schema" :db db-name :schema schema)))
      (testing "a missing schema param names the Tables with no schema"
        (mt/with-temp [:model/Database {db-id :id} {:name "by-name no schema" :engine :h2 :details {}}
                       :model/Table    {table-id :id} {:db_id db-id :schema nil :name "SCHEMALESS"}]
          (is (=? [{:id table-id}]
                  (mt/user-http-request :crowberto :get 200 "database/by-name/schema" :db "by-name no schema")))))
      (testing "takes the query params of GET /api/database/:id/schema/:schema"
        (mt/with-temp [:model/Database {db-id :id}  {:name "by-name hidden" :engine :h2 :details {}}
                       :model/Table    {hidden :id} {:db_id db-id :schema "S" :name "T" :data_layer :hidden}]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "database/by-name/schema" :db "by-name hidden" :schema "S")))
          (is (=? [{:id hidden}]
                  (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                        :db "by-name hidden" :schema "S" :include_hidden true)))))
      (testing "an unknown schema is a 404"
        (mt/user-http-request :crowberto :get 404 "database/by-name/schema" :db db-name :schema "NO_SUCH_SCHEMA"))))
  (testing "a schema of whitespace names that schema, not the Tables with no schema, as GET /api/table/by-name does"
    (mt/with-temp [:model/Database {db-id :id}      {:name "by-name whitespace" :engine :h2 :details {}}
                   :model/Table    _                {:db_id db-id :schema nil :name "SCHEMALESS"}]
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 "database/by-name/schema" :db "by-name whitespace" :schema " ")))
      (mt/with-temp [:model/Table {whitespace :id} {:db_id db-id :schema " " :name "WHITESPACE"}]
        (is (=? [{:id whitespace}]
                (mt/user-http-request :crowberto :get 200 "database/by-name/schema"
                                      :db "by-name whitespace" :schema " ")))))))

(deftest database-by-name-unreadable-test
  (let [db-name (:name (mt/db))
        schema  (t2/select-one-fn :schema :model/Table :id (mt/id :venues))]
    (testing "a Database the user cannot read is a 404 by name, as an unknown one is, so a name reveals nothing"
      (mt/with-no-data-perms-for-all-users!
        (is (= "Not found." (mt/user-http-request :rasta :get 404 "database/by-name" :db db-name)))
        (is (= "Not found." (mt/user-http-request :rasta :put 404 "database/by-name" {:description "No"} :db db-name)))
        (is (= "Not found." (mt/user-http-request :rasta :get 404 "database/by-name/schema" :db db-name :schema schema)))))
    (testing "a Database the user can read but not edit is a 403, as by id"
      (mt/user-http-request :rasta :put 403 "database/by-name" {:description "No"} :db db-name))))

(defn- query-param-names
  "The names of the query params that the OpenAPI spec of the routes of `nmspace` documents for `method` `path`."
  [nmspace path method]
  (into #{}
        (comp (filter (comp #{:query} :in)) (map :name))
        (-> (open-api/open-api-spec (api.macros/ns-handler nmspace) "")
            (get-in [:paths path method :parameters]))))

(deftest ^:parallel by-name-routes-document-their-query-params-test
  (testing "the OpenAPI spec documents the query params of the by-name routes and of the routes by id they share a
           query schema with"
    (are [nmspace path method params] (= params (query-param-names nmspace path method))
      'metabase.warehouses-rest.api "/{id}" :get
      #{"include" "include_editable_data_model" "exclude_uneditable_details"}

      'metabase.warehouses-rest.api "/{id}/schema" :get
      #{"schema" "include_hidden" "include_editable_data_model" "can-query" "include_measures"}

      'metabase.warehouse-schema-rest.api.table "/{id}" :get
      #{"include_editable_data_model"}

      'metabase.warehouse-schema-rest.api.field "/{id}" :get
      #{"include_editable_data_model"}

      'metabase.warehouses-rest.api "/by-name" :get
      #{"db" "include" "include_editable_data_model" "exclude_uneditable_details"}

      'metabase.warehouses-rest.api "/by-name" :put
      #{"db"}

      'metabase.warehouses-rest.api "/by-name/schema" :get
      #{"db" "schema" "include_hidden" "include_editable_data_model" "can-query" "include_measures"}

      'metabase.warehouse-schema-rest.api.table "/by-name" :get
      #{"db" "schema" "table" "include_editable_data_model"}

      'metabase.warehouse-schema-rest.api.table "/by-name" :put
      #{"db" "schema" "table"}

      'metabase.warehouse-schema-rest.api.field "/by-name" :get
      #{"db" "schema" "table" "field" "include_editable_data_model"}

      'metabase.warehouse-schema-rest.api.field "/by-name" :put
      #{"db" "schema" "table" "field"})))

(defn- insert-restricted-databases!
  "Inserts `n` Databases with a Table in each schema of `schemas`, gives All Users nothing on them and the group with
  `group-id` query builder access to the Tables in the schemas of `queryable`, and returns their ids."
  [n group-id schemas queryable]
  (vec (for [_ (range n)]
         (let [db-id     (first (t2/insert-returning-pks! :model/Database
                                                          [(merge (mt/with-temp-defaults :model/Database)
                                                                  {:engine :h2 :details {:db "mem:statement-count-test"}})]))
               table-ids (t2/insert-returning-pks! :model/Table
                                                   (for [schema schemas]
                                                     (merge (mt/with-temp-defaults :model/Table)
                                                            {:db_id db-id :schema schema :active true})))]
           (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :blocked)
           (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :no)
           (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
           (data-perms/set-table-permissions! group-id :perms/create-queries
                                              (zipmap table-ids
                                                      (for [schema schemas]
                                                        (if (contains? queryable schema) :query-builder :no))))
           db-id))))

(defn- request-statement-count
  "The number of statements the request `args` of rasta costs."
  [& args]
  (t2/with-call-count [call-count]
    (apply mt/user-http-request :rasta args)
    (call-count)))

(deftest ^:synchronized database-list-statement-count-test
  (testing "GET /api/database costs as many statements for 6 restricted Databases as for 2"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (doseq [path ["database" "database?include=schemas" "database?include=tables"]]
          (testing path
            (insert-restricted-databases! 2 group-id ["A" "B"] #{"A"})
            (mt/user-http-request :rasta :get 200 path)
            (let [small (request-statement-count :get 200 path)]
              (insert-restricted-databases! 4 group-id ["A" "B"] #{"A"})
              (is (= small (request-statement-count :get 200 path))))))))))

(deftest schemas-readable-in-bulk-test
  (testing "GET /api/database/:id/schemas and ?include=schemas list the schemas the per-schema check reads"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (let [[db-id]  (insert-restricted-databases! 1 group-id ["A" "B" "C" nil] #{"A" "C"})
              per-row  (request/with-current-user (mt/user->id :rasta)
                         (vec (sort (map #(or % "")
                                         (filter #(schema.table/can-read-schema? db-id %) ["A" "B" "C" nil])))))
              listed   (mt/user-http-request :rasta :get 200 (format "database/%d/schemas" db-id))
              included (->> (mt/user-http-request :rasta :get 200 "database?include=schemas")
                            :data
                            (some #(when (= db-id (:id %)) %))
                            :schemas)]
          (is (= ["A" "C"] per-row))
          (is (= per-row listed))
          (is (= per-row included)))))))

(deftest schemas-read-once-per-schema-test
  (testing "GET /api/database?include=schemas reads one row per schema of each Database, not one per Table"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (let [[db-id] (insert-restricted-databases! 1 group-id ["A" "A" "A" "B" nil nil] #{"A" "B"})]
          (is (= [[db-id nil] [db-id "A"] [db-id "B"]]
                 (sort-by second
                          (map (juxt :db_id :schema)
                               (warehouses-rest.db/active-visible-schemas-for-databases [db-id])))))
          (is (= ["A" "B"]
                 (->> (mt/user-http-request :rasta :get 200 "database?include=schemas")
                      :data
                      (some #(when (= db-id (:id %)) %))
                      :schemas))))))))

(deftest schemas-statement-count-test
  (testing "GET /api/database/:id/schemas costs as many statements for 8 schemas as for 2"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (let [counts (fn [schemas]
                       (let [[db-id] (insert-restricted-databases! 1 group-id schemas (set (take-nth 2 schemas)))
                             path    (format "database/%d/schemas" db-id)]
                         (mt/user-http-request :rasta :get 200 path)
                         (request-statement-count :get 200 path)))]
          (is (= (counts ["S0" "S1"])
                 (counts ["S0" "S1" "S2" "S3" "S4" "S5" "S6" "S7"]))))))))

(deftest connection-test-log-context-test
  (testing "each connection test of an endpoint runs with the database in the log context"
    (mt/with-temp [:model/Database {db-id :id} {:name "Remote" :engine :h2 :details {:db "mem:remote"}}]
      (let [seen    (atom [])
            in-db   {"mb-db-id" (str db-id), "mb-db-name" "Remote"}
            request (fn [& args]
                      (reset! seen [])
                      (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details?
                                                  (fn [& _]
                                                    (swap! seen conj (select-keys (ThreadContext/getImmutableContext)
                                                                                  ["mb-db-id" "mb-db-name"]))
                                                    (throw (Exception. "connection refused")))]
                        (apply mt/user-http-request :crowberto args))
                      (distinct @seen))]
        (testing "GET /api/database/:id/healthcheck"
          (is (= [in-db] (request :get 200 (format "database/%d/healthcheck" db-id)))))
        (testing "POST /api/database/:id/sync_schema"
          (is (= [in-db] (request :post 422 (format "database/%d/sync_schema" db-id)))))
        (testing "POST /api/database/validate with the id of a database"
          (is (= [in-db] (request :post 200 "database/validate"
                                  {:details {:engine "h2", :details {:db "mem:other"}, :id db-id}}))))
        (testing "PUT /api/database/:id with new details"
          (is (= [in-db] (request :put 400 (format "database/%d" db-id) {:details {:db "mem:other"}}))))
        (testing "POST /api/database, before the database has an id"
          (mt/with-model-cleanup [:model/Database]
            (is (= [{"mb-db-name" "New"}]
                   (request :post 400 "database" {:name "New", :engine "h2", :details {:db "mem:new"}})))))))))
