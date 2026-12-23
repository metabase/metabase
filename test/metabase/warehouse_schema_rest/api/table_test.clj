(ns metabase.warehouse-schema-rest.api.table-test
  "Tests for /api/table endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.warehouse-schema-rest.api.table-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.api.response :as api.response]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.collections.core :as collections]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.logger.core :as logger]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.upload.core :as upload]
   [metabase.upload.impl-test :as upload-test]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema-rest.api.table :as api.table]
   [metabase.warehouse-schema-rest.db :as warehouse-schema-rest.db]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.table :as schema.table]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Executors)))

(set! *warn-on-reflection* true)

;; ## /api/org/* AUTHENTICATION Tests
;; We assume that all endpoints for a given context are enforced by the same middleware, so we don't run the same
;; authentication test on every single individual endpoint

(defn- user-table-fn
  "The value of `column` on the Table with `table-id`."
  [column table-id]
  (t2/select-one-fn column :model/Table :id table-id))

(deftest ^:parallel unauthenticated-test
  (is (= (get api.response/response-unauthentic :body)
         (client/client :get 401 "table")))
  (is (= (get api.response/response-unauthentic :body)
         (client/client :get 401 (format "table/%d" (mt/id :users))))))

(defn- db-details []
  (merge
   (select-keys (mt/db) [:id :entity_id :created_at :updated_at :timezone :creator_id :initial_sync_status :dbms_version
                         :default_schema
                         :cache_field_values_schedule :metadata_sync_schedule :uploads_enabled :uploads_schema_name
                         :uploads_table_prefix])
   {:engine                      "h2"
    :name                        "test-data (h2)"
    :is_attached_dwh             false
    :is_sample                   false
    :is_stub                     false
    :is_full_sync                true
    :is_on_demand                false
    :description                 nil
    :caveats                     nil
    :points_of_interest          nil
    :features                    (mapv u/qualified-name (driver.u/features :h2 (mt/db)))
    :refingerprint               nil
    :auto_run_queries            true
    :settings                    {}
    :cache_ttl                   nil
    :provider_name               nil
    :is_audit                    false}))

(defn- table-defaults
  ([]
   (table-defaults (or driver/*driver* :h2)))
  ([driver]
   (merge
    (-> (mt/object-defaults :model/Table)
        (update :data_authority name)
        (update :data_layer name))
    {:db          (db-details)
     :db_id       (mt/id)
     :entity_type "entity/GenericTable"
     :field_order "database"
     :view_count  0
     :measures    []
     :metrics     []
     :segments    []
     :is_writable (or (= driver :h2) nil)
     :default_segment_id nil})))

(defn- field-defaults []
  (merge
   (mt/object-defaults :model/Field)
   {;; Index sync is turned off across the application as it is not used ATM.
    #_#_:database_indexed         false
    :dimensions               []
    :position                 0
    :target                   nil
    :visibility_type          "normal"}))

(defn- field-details [field]
  (merge
   (field-defaults)
   (select-keys
    field
    [:created_at :fingerprint :fingerprint_version :fk_target_field_id :id :last_analyzed :updated_at
     :database_required :database_is_auto_increment :database_is_pk :database_is_generated :database_is_nullable
     :entity_id :dimension_interestingness])))

(deftest ^:parallel list-table-test
  (testing "GET /api/table"
    (testing "These should come back in alphabetical order and include relevant metadata"
      (is (= #{{:name         (mt/format-name "categories")
                :display_name "Categories"
                :id           (mt/id :categories)
                :entity_type  "entity/GenericTable"}
               {:name         (mt/format-name "checkins")
                :display_name "Checkins"
                :id           (mt/id :checkins)
                :entity_type  "entity/EventTable"}
               {:name         (mt/format-name "orders")
                :display_name "Orders"
                :id           (mt/id :orders)
                :entity_type  "entity/TransactionTable"}
               {:name         (mt/format-name "people")
                :display_name "People"
                :id           (mt/id :people)
                :entity_type  "entity/UserTable"}
               {:name         (mt/format-name "products")
                :display_name "Products"
                :id           (mt/id :products)
                :entity_type  "entity/ProductTable"}
               {:name         (mt/format-name "reviews")
                :display_name "Reviews"
                :id           (mt/id :reviews)
                :entity_type  "entity/GenericTable"}
               {:name         (mt/format-name "users")
                :display_name "Users"
                :id           (mt/id :users)
                :entity_type  "entity/UserTable"}
               {:name         (mt/format-name "venues")
                :display_name "Venues"
                :id           (mt/id :venues)
                :entity_type  "entity/GenericTable"}}
             (->> (mt/user-http-request :rasta :get 200 "table")
                  (filter #(= (:db_id %) (mt/id))) ; prevent stray tables from affecting unit test results
                  (map #(select-keys % [:name :display_name :id :entity_type]))
                  set))))))

(deftest list-table-test-2
  (testing "GET /api/table"
    (testing "Schema is \"\" rather than nil, if not set"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    {}                {:db_id        database-id
                                                        :name         "schemaless_table"
                                                        :display_name "Schemaless"
                                                        :entity_type  "entity/GenericTable"
                                                        :schema       nil}]
        (is (= [""]
               (->> (mt/user-http-request :rasta :get 200 "table")
                    (filter #(= (:db_id %) database-id))
                    (map :schema))))))))

(defmacro with-tables-as-uploads
  "Temporarily mark the given tables as uploads, as an alternate to making more expensive or brittle changes to the db."
  [table-keys & body]
  `(t2/with-transaction []
     (let [where-clause# {:id [:in (map mt/id ~table-keys)]}]
       (try
         (t2/update! :model/Table where-clause# {:is_upload true})
         ~@body
         (finally
           (t2/update! :model/Table where-clause# {:is_upload false}))))))

(deftest ^:parallel get-table-test
  (testing "GET /api/table/:id"
    (is (= (merge
            (dissoc (table-defaults :h2) :segments :field_values :metrics :measures)
            (t2/hydrate (t2/select-one [:model/Table :id :created_at :updated_at :initial_sync_status
                                        :view_count]
                                       :id (mt/id :venues))
                        :pk_field :collection)
            {:schema       "PUBLIC"
             :name         "VENUES"
             :display_name "Venues"
             :db_id        (mt/id)})
           (mt/user-http-request :rasta :get 200 (format "table/%d" (mt/id :venues)))))))

(deftest ^:parallel get-table-test-2
  (testing "GET /api/table/:id"
    (testing " returns schema as \"\" not nil"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    {table-id :id}    {:db_id        database-id
                                                        :name         "schemaless_table"
                                                        :display_name "Schemaless"
                                                        :entity_type  "entity/GenericTable"
                                                        :schema       nil}]
        (is (= (merge
                (dissoc (table-defaults) :segments :field_values :metrics :measures :db)
                (t2/hydrate (t2/select-one [:model/Table :id :created_at :updated_at :initial_sync_status
                                            :view_count]
                                           :id table-id)
                            :pk_field :collection)
                {:schema       ""
                 :name         "schemaless_table"
                 :display_name "Schemaless"
                 :db_id        database-id
                 :is_writable  nil})
               (dissoc (mt/user-http-request :rasta :get 200 (str "table/" table-id))
                       :db)))))))

(deftest get-table-test-3
  (testing "GET /api/table/:id"
    (testing " should return a 403 for a user that doesn't have read permissions for the table"
      (mt/with-temp [:model/Database {database-id :id} {}
                     :model/Table    {table-id :id}    {:db_id database-id}]
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (str "table/" table-id)))))))))

(deftest api-database-table-endpoint-test
  (testing "GET /api/table/:table-id/data"
    (mt/dataset test-data
      (let [table-id (mt/id :orders)
            published-events (atom [])]
        (with-redefs [events/publish-event! (fn [& args] (swap! published-events conj args))]
          (testing "returns dataset in same format as POST /api/dataset"
            (let [response (mt/user-http-request :rasta :get 202 (format "table/%d/data" table-id))]
              (is (contains? response :data))
              (is (contains? response :row_count))
              (is (contains? response :status))
              (is (= #{"Created At"
                       "Discount"
                       "ID"
                       "Product ID"
                       "Quantity"
                       "Subtotal"
                       "Tax"
                       "Total"
                       "User ID"}
                     (into #{} (map :display_name) (:cols (:data response)))))
              (is (seq (:rows (:data response))))
              (is (empty? (set/intersection #{:json_query :context :cached :average_execution_time} (set (keys response)))))))
          (testing "we track a table-read event"
            (is (= [["public" "orders"]]
                   (->> @published-events
                        (filter (comp #{:event/table-read} first))
                        (map (comp #(mapv u/lower-case-en %)
                                   (juxt :schema :name)
                                   :object
                                   second)))))))
        (testing "returns 404 for tables that don't exist"
          (mt/user-http-request :rasta :get 404 (format "table/%d/data" 133713371337)))))))

(deftest table-data-required-filter-test
  (testing "GET /api/table/:table-id/data"
    (let [mp             (mt/metadata-provider)
          table-id       (mt/id :orders)
          quantity-field (lib.metadata/field mp (mt/id :orders :quantity))
          path           (format "table/%d/data" table-id)
          ;; test-data orders are from 2016 to 2020, so the default range is the 30 days that end this many years ago
          years          (- (t/as (t/local-date) :year) 2019)
          end            (t/minus (t/local-date) (t/years years))
          start          (t/minus end (t/days 30))]
      (mt/with-temp [:model/Segment {segment-id :id} {:table_id   table-id
                                                      :definition (-> (lib/query mp (lib.metadata/table mp table-id))
                                                                      (lib/filter (lib/> quantity-field 4)))}]
        (try
          (testing "applies the default range of the required filter and the default segment"
            (mt/user-http-request :crowberto :put 200 (str "table/" table-id)
                                  {:required_filter_field_id (mt/id :orders :created_at)
                                   :required_filter_default  {:type "filter" :operator "relative-time-interval"
                                                              :args [-30 "day" (- years) "year"]}
                                   :default_segment_id       segment-id})
            (let [{{:keys [cols rows]} :data} (mt/user-http-request :rasta :get 202 path)
                  column                      (fn [col-name] (u/index-of #(= col-name (:name %)) cols))
                  created-at                  (column "CREATED_AT")
                  quantity                    (column "QUANTITY")]
              (is (seq rows))
              (testing "every row is in the default range, give or take a day for the time zone"
                (is (every? #(let [date (t/local-date (t/offset-date-time (nth % created-at)))]
                               (and (not (t/before? date (t/minus start (t/days 1))))
                                    (not (t/after? date (t/plus end (t/days 1))))))
                            rows)))
              (testing "every row is in the default segment"
                (is (every? #(> (nth % quantity) 4) rows)))))
          (testing "returns a 400 that names the Table and the field when the required filter has no default value"
            (mt/user-http-request :crowberto :put 200 (str "table/" table-id) {:required_filter_default nil
                                                                               :default_segment_id      nil})
            (is (= "Queries on Orders need a filter on Created At."
                   (mt/user-http-request :rasta :get 400 path))))
          (finally
            (mt/user-http-request :crowberto :put 200 (str "table/" table-id) {:required_filter_field_id nil
                                                                               :required_filter_default  nil
                                                                               :default_segment_id       nil})))))))

(deftest ^:parallel sensitive-fields-included-test
  (mt/with-premium-features #{}
    (testing "GET api/table/:id/query_metadata?include_sensitive_fields"
      (testing "Sensitive fields are included"
        (is (= (merge
                (update (table-defaults) :db merge {:details nil, :write_data_details nil, :admin_details nil, :initial_sync_error nil})
                (t2/hydrate (t2/select-one [:model/Table :created_at :updated_at :initial_sync_status :view_count]
                                           :id (mt/id :users))
                            :collection)
                {:schema       "PUBLIC"
                 :can_write    true
                 :name         "USERS"
                 :display_name "Users"
                 :entity_type  "entity/UserTable"
                 :fields       [(assoc (field-details (t2/select-one :model/Field :id (mt/id :users :id)))
                                       :semantic_type              "type/PK"
                                       :table_id                   (mt/id :users)
                                       :name                       "ID"
                                       :display_name               "ID"
                                       :database_type              "BIGINT"
                                       :base_type                  "type/BigInteger"
                                       :effective_type             "type/BigInteger"
                                       :visibility_type            "normal"
                                       :has_field_values           "none"
                                       :database_required          false
                                       ;; Index sync is turned off across the application as it is not used ATM.
                                       #_#_:database_indexed           true
                                       :database_is_auto_increment true
                                       :name_field                 {:base_type "type/Text",
                                                                    :display_name "Name",
                                                                    :effective_type "type/Text",
                                                                    :fk_target_field_id nil,
                                                                    :has_field_values "list",
                                                                    :id (mt/id :users :name),
                                                                    :name "NAME",
                                                                    :semantic_type "type/Name",
                                                                    :settings nil,
                                                                    :table_id (mt/id :users)})
                                (assoc (field-details (t2/select-one :model/Field :id (mt/id :users :name)))
                                       :semantic_type              "type/Name"
                                       :table_id                   (mt/id :users)
                                       :name                       "NAME"
                                       :display_name               "Name"
                                       :database_type              "CHARACTER VARYING"
                                       :base_type                  "type/Text"
                                       :effective_type             "type/Text"
                                       :visibility_type            "normal"
                                       :has_field_values           "list"
                                       :position                   1
                                       :database_position          1
                                       :database_required          false
                                       :database_is_auto_increment false
                                       :name_field                 nil)
                                (assoc (field-details (t2/select-one :model/Field :id (mt/id :users :last_login)))
                                       :table_id                   (mt/id :users)
                                       :name                       "LAST_LOGIN"
                                       :display_name               "Last Login"
                                       :database_type              "TIMESTAMP"
                                       :base_type                  "type/DateTime"
                                       :effective_type             "type/DateTime"
                                       :visibility_type            "normal"
                                       :has_field_values           "none"
                                       :position                   2
                                       :database_position          2
                                       :database_required          false
                                       :database_is_auto_increment false
                                       :name_field                 nil)
                                (assoc (field-details (t2/select-one :model/Field :table_id (mt/id :users), :name "PASSWORD"))
                                       :semantic_type              "type/Category"
                                       :table_id                   (mt/id :users)
                                       :name                       "PASSWORD"
                                       :display_name               "Password"
                                       :database_type              "CHARACTER VARYING"
                                       :base_type                  "type/Text"
                                       :effective_type             "type/Text"
                                       :visibility_type            "sensitive"
                                       :has_field_values           "list"
                                       :position                   3
                                       :database_position          3
                                       :database_required          false
                                       :database_is_auto_increment false
                                       :name_field                 nil)]
                 :id           (mt/id :users)})
               (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata?include_sensitive_fields=true" (mt/id :users))))
            "Make sure that getting the User table *does* include info about the password field, but not actual values themselves")))))

(deftest ^:parallel sensitive-fields-require-write-perms-test
  (mt/with-premium-features #{}
    (testing "GET api/table/:id/query_metadata?include_sensitive_fields ignores the flag for users who can't edit the table's metadata"
      (is (= ["ID" "NAME" "LAST_LOGIN"]
             (->> (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata?include_sensitive_fields=true" (mt/id :users)))
                  :fields
                  (map :name)))))))

(deftest ^:parallel sensitive-fields-not-included-test
  (mt/with-premium-features #{}
    (testing "GET api/table/:id/query_metadata"
      (testing "Sensitive fields should not be included"
        (is (= (merge
                (table-defaults)
                (t2/hydrate (t2/select-one [:model/Table :created_at :updated_at :initial_sync_status :view_count]
                                           :id (mt/id :users))
                            :collection)
                {:schema       "PUBLIC"
                 :can_write    false
                 :name         "USERS"
                 :display_name "Users"
                 :entity_type  "entity/UserTable"
                 :fields       [(assoc (field-details (t2/select-one :model/Field :id (mt/id :users :id)))
                                       :table_id         (mt/id :users)
                                       :semantic_type    "type/PK"
                                       :name             "ID"
                                       :display_name     "ID"
                                       :database_type    "BIGINT"
                                       :base_type        "type/BigInteger"
                                       :effective_type   "type/BigInteger"
                                       :has_field_values "none"
                                       ;; Index sync is turned off across the application as it is not used ATM.
                                       #_#_:database_indexed  true
                                       :database_required false
                                       :database_is_auto_increment true
                                       :name_field {:base_type "type/Text",
                                                    :display_name "Name",
                                                    :effective_type "type/Text",
                                                    :fk_target_field_id nil,
                                                    :has_field_values "list",
                                                    :id (mt/id :users :name),
                                                    :name "NAME",
                                                    :semantic_type "type/Name",
                                                    :settings nil,
                                                    :table_id (mt/id :users)})
                                (assoc (field-details (t2/select-one :model/Field :id (mt/id :users :name)))
                                       :table_id         (mt/id :users)
                                       :semantic_type     "type/Name"
                                       :name             "NAME"
                                       :display_name     "Name"
                                       :database_type    "CHARACTER VARYING"
                                       :base_type        "type/Text"
                                       :effective_type   "type/Text"
                                       :has_field_values "list"
                                       :position          1
                                       :database_position 1
                                       :database_required false
                                       :database_is_auto_increment false
                                       :name_field        nil)
                                (assoc (field-details (t2/select-one :model/Field :id (mt/id :users :last_login)))
                                       :table_id                 (mt/id :users)
                                       :name                     "LAST_LOGIN"
                                       :display_name             "Last Login"
                                       :database_type            "TIMESTAMP"
                                       :base_type                "type/DateTime"
                                       :effective_type           "type/DateTime"
                                       :has_field_values         "none"
                                       :position                 2
                                       :database_position        2
                                       :database_required        false
                                       :database_is_auto_increment false
                                       :name_field               nil)]
                 :id           (mt/id :users)})
               (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :users))))
            "Make sure that getting the User table does *not* include password info")))))

(deftest query-metadata-data-sensitivity-test
  (testing "GET api/table/:id/query_metadata returns each field's data_sensitivity, nil when unclassified"
    (mt/with-temp [:model/Database db    {}
                   :model/Table    table {:db_id (:id db)}
                   :model/Field    _     {:table_id (:id table) :name "email" :data_sensitivity :PII}
                   :model/Field    _     {:table_id (:id table) :name "id"}]
      (is (= {"email" "PII"
              "id"    nil}
             (->> (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" (:id table)))
                  :fields
                  (into {} (map (juxt :name :data_sensitivity)))))))))

(deftest query-metadata-transform-hydration-test
  (testing "GET /api/table/:id/query_metadata hydrates the source :transform based on transforms availability (GDGT-2523)"
    (mt/with-temp [:model/Table     {table-id :id} {:db_id (mt/id)}
                   :model/Transform transform {:name            "My transform"
                                               :source          {:type  :query
                                                                 :query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                                               :target          {:type "table" :database (mt/id) :name "my_transform_table"}
                                               :target_table_id table-id}]
      (testing "self-hosted (not hosted) without :transforms-basic still hydrates the source transform"
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-premium-features #{}
            (is (=? {:transform {:id (:id transform)}}
                    (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" table-id)))))))
      (testing "hosted instance without :transforms-basic does not hydrate the source transform"
        (mt/with-premium-features #{:hosting}
          (is (nil? (:transform (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" table-id))))))))))

(deftest get-table-transform-hydration-test
  (testing "GET /api/table/:id and GET /api/table/by-name hydrate the :transform that writes the Table"
    (mt/with-temp [:model/Table     {table-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "bird_sightings"}
                   :model/Transform transform {:name            "Bird sightings"
                                               :source          {:type  :query
                                                                 :query (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT 'finch' AS bird")}
                                               :target          {:type "table" :database (mt/id) :name "bird_sightings"}
                                               :target_table_id table-id}]
      (let [get-table (fn [user]
                        {:by-id   (mt/user-http-request user :get 200 (format "table/%d" table-id))
                         :by-name (mt/user-http-request user :get 200 "table/by-name"
                                                        :db (:name (mt/db)) :schema "PUBLIC" :table "bird_sightings")})]
        (testing "self-hosted without :transforms-basic"
          (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
            (mt/with-premium-features #{}
              (testing "a user who can read the Transform gets it"
                (is (=? {:by-id   {:transform {:id (:id transform)}}
                         :by-name {:transform {:id (:id transform)}}}
                        (get-table :crowberto))))
              (testing "a user who can read the Table but not the Transform gets nil"
                (is (=? {:by-id   {:transform nil}
                         :by-name {:transform nil}}
                        (get-table :rasta)))))))
        (testing "a hosted instance without :transforms-basic does not hydrate it"
          (mt/with-premium-features #{:hosting}
            (is (=? {:by-id   {:transform (symbol "nil #_\"key is not present.\"")}
                     :by-name {:transform (symbol "nil #_\"key is not present.\"")}}
                    (get-table :crowberto)))))))))

(deftest fk-target-permissions-test
  (testing "GET /api/table/:id/query_metadata"
    (testing (str "Check that FK fields belonging to Tables we don't have permissions for don't come back as hydrated "
                  "`:target`(#3867)")
      ;; create a temp DB with two tables; table-2 has an FK to table-1
      (mt/with-temp [:model/Database db          {}
                     :model/Table    table-1     {:db_id (u/the-id db)}
                     :model/Table    table-2     {:db_id (u/the-id db)}
                     :model/Field    table-1-id  {:table_id (u/the-id table-1), :name "id", :base_type :type/Integer, :semantic_type :type/PK}
                     :model/Field    _table-2-id {:table_id (u/the-id table-2), :name "id", :base_type :type/Integer, :semantic_type :type/PK}
                     :model/Field    _table-2-fk {:table_id (u/the-id table-2), :name "fk", :base_type :type/Integer, :semantic_type :type/FK, :fk_target_field_id (u/the-id table-1-id)}]
        (mt/with-no-data-perms-for-all-users!
          ;; grant create-queries to table-2 only
          (data-perms/set-table-permission! (perms-group/all-users) table-2 :perms/create-queries :query-builder)
          (data-perms/set-database-permission! (perms-group/all-users) db :perms/view-data :unrestricted)
          ;; metadata for table-2 should show all fields for table-2, but the FK target info shouldn't be hydrated
          (is (= #{{:name "id", :target false}
                   {:name "fk", :target false}}
                 (set (for [field (:fields (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (u/the-id table-2))))]
                        (-> (select-keys field [:name :target])
                            (update :target boolean)))))))))))

(deftest ^:parallel update-table-test
  (testing "PUT /api/table/:id"
    (mt/with-temp [:model/Table table]
      (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                            {:display_name     "Userz"
                             :description      "What a nice table!"
                             :data_source      "transform"
                             :data_layer       "hidden"
                             :owner_email      "bob@org.com"
                             :owner_user_id    (mt/user->id :crowberto)})
      (is (= (merge
              (-> (table-defaults)
                  (dissoc :segments :field_values :metrics :measures :updated_at)
                  (update :db merge (select-keys (mt/db) [:details :write_data_details :admin_details :initial_sync_error])))
              (t2/hydrate (t2/select-one [:model/Table :id :schema :name :created_at :initial_sync_status] :id (u/the-id table))
                          :pk_field :collection)
              {:description     "What a nice table!"
               :entity_type     nil
               :schema          ""
               :display_name    "Userz"
               :is_writable     nil
               :data_source      "transform"
               :data_layer       "hidden"
               ;; exclusive later (not now)
               :owner_email      "bob@org.com"
               :owner_user_id    (mt/user->id :crowberto)})
             (dissoc (mt/user-http-request :crowberto :get 200 (format "table/%d" (u/the-id table)))
                     :updated_at))))))

(deftest ^:parallel update-table-test-2
  (testing "PUT /api/table/:id"
    (testing "Can update description, caveat, points of interest to be empty (#11097)"
      (doseq [property [:caveats :points_of_interest :description]]
        (mt/with-temp [:model/Table table]
          (is (= ""
                 (get (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                                            {property ""})
                      property))))))))

(deftest ^:parallel update-table-test-3
  (testing "PUT /api/table/:id"
    (testing "Don't change data_layer when updating properties (#22287)"
      (doseq [property [:caveats :points_of_interest :description :display_name]]
        (mt/with-temp [:model/Table table {:data_layer :hidden}]
          (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                                {property (mt/random-name)})
          (is (= :hidden (user-table-fn :data_layer (:id table)))))))))

(deftest ^:parallel update-table-test-4
  (testing "PUT /api/table/:id"
    (testing "A table can only be updated by a superuser"
      (mt/with-temp [:model/Table table]
        (mt/user-http-request :rasta :put 403 (format "table/%d" (u/the-id table)) {:display_name "Userz"})))))

(deftest ^:parallel update-data-authority-test
  (testing "PUT /api/table/:id"
    (testing "data_authority field behavior"
      (mt/with-temp [:model/Table table {}]
        (testing "Initially data_authority should be unconfigured"
          (is (= :unconfigured (user-table-fn :data_authority (u/the-id table)))))
        (testing "Can save an unrelated change with this field redundantly included"
          (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                                {:active false, :data_authority "unconfigured"})
          (is (= :unconfigured (user-table-fn :data_authority (u/the-id table)))))
        (testing "Can set data_authority to computed"
          (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                                {:data_authority "computed"})
          (is (= :computed (user-table-fn :data_authority (u/the-id table)))))
        (testing "Can set data_authority between different values"
          (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                                {:data_authority "ingested"})
          (is (= :ingested (user-table-fn :data_authority (u/the-id table)))))
        (testing "Cannot un-configure again"
          (is (= "Cannot set data_authority back to unconfigured once it has been configured"
                 (mt/user-http-request :crowberto :put 400 (format "table/%d" (u/the-id table))
                                       {:data_authority "unconfigured"}))))
        (testing "Cannot set data_authority to unknown or the retired authoritative via API (BOT-2735)"
          (doseq [value ["unknown" "authoritative"]]
            (is (= [:data_authority]
                   (keys (:errors (mt/user-http-request :crowberto :put 400 (format "table/%d" (u/the-id table))
                                                        {:data_authority value})))))))))))

(deftest ^:parallel unknown-data-authority-value-test
  (testing "Tables with unknown data_authority values from database are read as :unknown"
    (mt/with-temp [:model/Table table {}]
      ;; Directly insert an unknown value into the database, bypassing Toucan transforms
      (t2/query-one {:update (t2/table-name :model/Table)
                     :set    {:data_authority "federated"}
                     :where  [:= :id (:id table)]})
      (testing "Unexpected values are converted to :unknown"
        (is (= :unknown (t2/select-one-fn :data_authority [:model/Table :data_authority] :id (:id table)))))
      (testing "API GET endpoint returns :unknown for tables with unknown data_authority"
        (let [api-response (mt/user-http-request :crowberto :get 200 (format "table/%d" (:id table)))]
          (is (= "unknown" (:data_authority api-response))))))))

;; see how many times sync-table! gets called when we call the PUT endpoint. It should happen when you switch from
;; hidden -> not hidden at the spots marked below, twice total
(deftest update-table-sync-test
  (testing "PUT /api/table/:id"
    (testing "Table should get synced when it gets unhidden"
      (mt/with-temp [:model/Database db    {:details (:details (mt/db))}
                     :model/Table    table (-> (t2/select-one :model/Table :id (mt/id :venues))
                                               (dissoc :id :entity_id)
                                               (assoc :db_id (:id db)))]
        (let [called (atom 0)
              ;; need contents of var before redefining it
              original (mt/original-fn #'sync/sync-tables-in-background!)]
          (mt/with-dynamic-fn-redefs [sync/sync-tables-in-background!
                                      (fn [unhidden]
                                        (when (seq unhidden)
                                          (is (= (:id table)
                                                 (:id (first unhidden)))
                                              "Unhidden callback did not get correct tables.")
                                          (swap! called inc)
                                          (let [fut (original unhidden)]
                                            (when (future? fut)
                                              (deref fut)))))]
            (letfn [(set-visibility! [state]
                      (testing (format "Set state => %s" (pr-str state))
                        (mt/user-http-request :crowberto :put 200 (format "table/%d" (:id table))
                                              {:display_name "Userz"
                                               :data_layer   state
                                               :description  "What a nice table!"})))
                    (set-name! []
                      (testing "set display name"
                        (mt/user-http-request :crowberto :put 200 (format "table/%d" (:id table))
                                              {:display_name (mt/random-name)
                                               :description  "What a nice table!"})))]
              (set-visibility! "hidden")
              (set-visibility! "internal") ; <- should get synced
              (is (= 1
                     @called))
              (set-visibility! "hidden")
              (set-visibility! "final")    ; <- should get synced again
              (is (= 2
                     @called))
              (set-visibility! "hidden")
              (is (= 2
                     @called))
              (testing "Update table's properties shouldn't trigger sync"
                (set-name!)
                (is (= 2
                       @called))))))))))

(deftest update-table-sync-test-2
  (testing "Bulk updating visibility"
    (let [unhidden-ids (atom #{})]
      (mt/with-temp [:model/Table {id-1 :id} {}
                     :model/Table {id-2 :id} {:data_layer :hidden}]
        (mt/with-dynamic-fn-redefs [sync/sync-tables-in-background! (fn [unhidden] (reset! unhidden-ids (set (map :id unhidden))))]
          (letfn [(set-many-vis! [ids state]
                    (reset! unhidden-ids #{})
                    (testing (format "Set data layer => %s" (pr-str state))
                      (mt/user-http-request :crowberto :put 200 "table/"
                                            {:ids ids :data_layer state})))]
            (set-many-vis! [id-1 id-2] "internal") ;; unhides only 2
            (is (= @unhidden-ids #{id-2}))
            (set-many-vis! [id-1 id-2] "hidden")
            (is (= #{}
                   @unhidden-ids)) ;; no syncing when they are hidden

            (set-many-vis! [id-1 id-2] "internal") ;; both are made unhidden so both synced
            (is (= @unhidden-ids #{id-1 id-2}))))))))

(deftest unhide-through-data-layer-syncs-table-test
  (let [unhidden-ids (atom #{})]
    (mt/with-temp [:model/Table {id-1 :id} {}
                   :model/Table {id-2 :id} {:data_layer :hidden}
                   :model/Table {id-3 :id} {:data_layer :hidden}]
      (mt/with-dynamic-fn-redefs [sync/sync-tables-in-background! (fn [unhidden] (reset! unhidden-ids (set (map :id unhidden))))]
        (testing "PUT /api/table/:id with non-hidden data_layer syncs hidden table"
          (mt/user-http-request :crowberto :put 200 (format "table/%d" id-2) {:data_layer "internal"})
          (is (= #{id-2} @unhidden-ids)))
        (testing "PUT /api/table/ with non-hidden data_layer syncs only hidden tables"
          (reset! unhidden-ids #{})
          (mt/user-http-request :crowberto :put 200 "table/" {:ids [id-1 id-3] :data_layer "internal"})
          (is (= #{id-3} @unhidden-ids)))))))

(deftest ^:parallel get-fks-test
  (testing "GET /api/table/:id/fks"
    (testing "We expect a single FK from CHECKINS.USER_ID -> USERS.ID"
      (let [checkins-user-field (t2/select-one :model/Field :id (mt/id :checkins :user_id))
            users-id-field      (t2/select-one :model/Field :id (mt/id :users :id))]
        (is (= [{:origin_id      (:id checkins-user-field)
                 :destination_id (:id users-id-field)
                 :relationship   "Mt1"
                 :origin         (-> (field-details checkins-user-field)
                                     (dissoc :target :dimensions :values)
                                     (assoc :table_id          (mt/id :checkins)
                                            :name              "USER_ID"
                                            :display_name      "User ID"
                                            :database_type     "INTEGER"
                                            :base_type         "type/Integer"
                                            :effective_type    "type/Integer"
                                            :semantic_type     "type/FK"
                                            :database_position 2
                                            :position          2
                                            ;; Index sync is turned off across the application as it is not used ATM.
                                            #_#_:database_indexed  true
                                            :table         (merge
                                                            (dissoc (table-defaults) :segments :field_values :metrics :measures :default_segment_id)
                                                            (t2/select-one [:model/Table
                                                                            :id :created_at :updated_at
                                                                            :initial_sync_status :view_count]
                                                                           :id (mt/id :checkins))
                                                            {:schema       "PUBLIC"
                                                             :name         "CHECKINS"
                                                             :display_name "Checkins"
                                                             :entity_type  "entity/EventTable"})))
                 :destination    (-> (field-details users-id-field)
                                     (dissoc :target :dimensions :values)
                                     (assoc :table_id         (mt/id :users)
                                            :name             "ID"
                                            :display_name     "ID"
                                            :base_type        "type/BigInteger"
                                            :effective_type   "type/BigInteger"
                                            :database_type    "BIGINT"
                                            :semantic_type    "type/PK"
                                            ;; Index sync is turned off across the application as it is not used ATM.
                                            #_#_:database_indexed true
                                            :table            (merge
                                                               (dissoc (table-defaults :h2) :db :segments :field_values :metrics :measures :default_segment_id)
                                                               (t2/select-one [:model/Table
                                                                               :id :created_at :updated_at
                                                                               :initial_sync_status :view_count]
                                                                              :id (mt/id :users))
                                                               {:schema       "PUBLIC"
                                                                :name         "USERS"
                                                                :display_name "Users"
                                                                :entity_type  "entity/UserTable"})))}]
               (mt/user-http-request :rasta :get 200 (format "table/%d/fks" (mt/id :users)))))))))

(deftest ^:parallel basic-query-metadata-test
  (mt/with-premium-features #{}
    (testing "GET /api/table/:id/query_metadata"
      (is (= (merge
              (table-defaults)
              (t2/hydrate (t2/select-one [:model/Table :created_at :updated_at :initial_sync_status] :id (mt/id :categories))
                          :collection)
              {:schema       "PUBLIC"
               :can_write    false
               :name         "CATEGORIES"
               :display_name "Categories"
               :fields       [(merge
                               (field-details (t2/select-one :model/Field :id (mt/id :categories :id)))
                               {:table_id          (mt/id :categories)
                                :semantic_type     "type/PK"
                                :name              "ID"
                                :display_name      "ID"
                                :database_type     "BIGINT"
                                :base_type         "type/BigInteger"
                                :effective_type    "type/BigInteger"
                                :has_field_values  "none"
                                :database_required false
                                ;; Index sync is turned off across the application as it is not used ATM.
                                #_#_:database_indexed  true
                                :database_is_auto_increment true
                                :name_field        {:base_type "type/Text",
                                                    :display_name "Name",
                                                    :effective_type "type/Text",
                                                    :fk_target_field_id nil,
                                                    :has_field_values "list",
                                                    :id (mt/id :categories :name),
                                                    :name "NAME",
                                                    :semantic_type "type/Name",
                                                    :settings nil,
                                                    :table_id (mt/id :categories)}})
                              (merge
                               (field-details (t2/select-one :model/Field :id (mt/id :categories :name)))
                               {:table_id                   (mt/id :categories)
                                :semantic_type              "type/Name"
                                :name                       "NAME"
                                :display_name               "Name"
                                :database_type              "CHARACTER VARYING"
                                :base_type                  "type/Text"
                                :effective_type             "type/Text"
                                :has_field_values           "list"
                                :database_position          1
                                :position                   1
                                :database_required          true
                                :database_is_auto_increment false
                                :name_field                 nil})]
               :id           (mt/id :categories)})
             (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :categories))))))))

(deftest ^:parallel table-metric-query-metadata-test
  (testing "GET /api/table/:id/query_metadata"
    (mt/with-temp [:model/Card metric {:type :metric
                                       :name "Category metric"
                                       :database_id (mt/id)
                                       :table_id (mt/id :categories)}
                   :model/Card _      {:type :metric
                                       :name "Venues metric"
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)}
                   :model/Card _      {:type :question
                                       :name "Category question"
                                       :database_id (mt/id)
                                       :table_id (mt/id :categories)}
                   :model/Card _      {:type :metric
                                       :name "Archived metric"
                                       :archived true
                                       :database_id (mt/id)
                                       :table_id (mt/id :categories)}]
      ;; The curated dimension list of a metric is not part of a Card as an API returns it.
      (is (=? {:metrics [(assoc metric
                                :type               "metric"
                                :display            "table"
                                :curated_dimensions (symbol "nil #_\"key is not present.\""))]}
              (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :categories))))))))

(deftest ^:parallel table-segment-query-metadata-test
  (testing "GET /api/table/:id/query_metadata"
    (testing "segments include :definition_description"
      (mt/with-temp [:model/Segment _ {:definition (let [mp (mt/metadata-provider)]
                                                     (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                         (lib/filter (lib/= (lib.metadata/field mp (mt/id :venues :price)) 4))))}]
        (is (=? {:segments [{:definition_description "Filtered by Price is equal to 4"}]}
                (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :venues)))))))))

;; Make sure metadata for 'virtual' tables comes back as expected
(defn- narrow-fields [category-names api-response]
  (for [field (:fields api-response)
        :when (contains? (set category-names) (:name field))]
    (-> field
        (select-keys [:id :table_id :name :values :dimensions])
        (update :dimensions (fn [dimensions]
                              (for [dim dimensions]
                                (dissoc dim :id :entity_id :created_at :updated_at)))))))

(defn- category-id-semantic-type!
  "Field values will only be returned when the field's semantic type is set to type/Category. This function will change
  that for `category_id`, then invoke `f` and roll it back afterwards"
  [semantic-type f]
  (mt/with-temp-vals-in-db :model/Field (mt/id :venues :category_id) {:semantic_type      semantic-type
                                                                      :fk_target_field_id (mt/id :categories :id)}
    (f)))

(deftest query-metadata-remappings-test
  (testing "GET /api/table/:id/query_metadata"
    (mt/with-column-remappings [venues.category_id (values-of categories.name)]
      (testing "Ensure internal remapped dimensions and human_readable_values are returned"
        (is (= [{:table_id   (mt/id :venues)
                 :id         (mt/id :venues :category_id)
                 :name       "CATEGORY_ID"
                 :dimensions [{:name                    "Category ID [internal remap]"
                               :field_id                (mt/id :venues :category_id)
                               :human_readable_field_id nil
                               :type                    "internal"}]}
                {:id         (mt/id :venues :price)
                 :table_id   (mt/id :venues)
                 :name       "PRICE"
                 :dimensions []}]
               (category-id-semantic-type!
                :type/Category
                (fn []
                  (narrow-fields ["PRICE" "CATEGORY_ID"]
                                 (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :venues))))))))))))

(deftest query-metadata-remappings-test-2
  (testing "GET /api/table/:id/query_metadata"
    (mt/with-column-remappings [venues.category_id (values-of categories.name)]
      (testing "Ensure internal remapped dimensions and human_readable_values are returned when type is enum"
        (is (= [{:table_id   (mt/id :venues)
                 :id         (mt/id :venues :category_id)
                 :name       "CATEGORY_ID"
                 :dimensions [{:name                    "Category ID [internal remap]"
                               :field_id                (mt/id :venues :category_id)
                               :human_readable_field_id nil
                               :type                    "internal"}]}
                {:id         (mt/id :venues :price)
                 :table_id   (mt/id :venues)
                 :name       "PRICE"
                 :dimensions []}]
               (category-id-semantic-type!
                :type/Enum
                (fn []
                  (narrow-fields ["PRICE" "CATEGORY_ID"]
                                 (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :venues))))))))))))

(deftest query-metadata-remappings-test-3
  (testing "GET /api/table/:id/query_metadata"
    (mt/with-column-remappings [venues.category_id categories.name]
      (testing "Ensure FK remappings are returned"
        (is (= [{:table_id   (mt/id :venues)
                 :id         (mt/id :venues :category_id)
                 :name       "CATEGORY_ID"
                 :dimensions [{:name                    "Category ID [external remap]"
                               :field_id                (mt/id :venues :category_id)
                               :human_readable_field_id (mt/id :categories :name)
                               :type                    "external"}]}
                {:id         (mt/id :venues :price)
                 :table_id   (mt/id :venues)
                 :name       "PRICE"
                 :dimensions []}]
               (narrow-fields ["PRICE" "CATEGORY_ID"]
                              (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :venues))))))))))

(deftest ^:parallel related-test
  (testing "GET /api/table/:id/related"
    (testing "related/recommended entities"
      (is (= #{:metrics :segments :linked-from :linking-to :tables}
             (-> (mt/user-http-request :crowberto :get 200 (format "table/%s/related" (mt/id :venues))) keys set))))))

(deftest ^:parallel discard-values-test
  (testing "POST /api/table/:id/discard_values"
    (mt/with-temp [:model/Table       table        {}
                   :model/Field       field        {:table_id (u/the-id table)}
                   :model/FieldValues field-values {:field_id (u/the-id field) :values ["A" "B" "C"]}]
      (let [url (format "table/%d/discard_values" (u/the-id table))]
        (testing "Non-admin toucans should not be allowed to discard values"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 url)))
          (testing "FieldValues should still exist"
            (is (t2/exists? :model/FieldValues :id (u/the-id field-values)))))
        (testing "Admins should be able to successfuly delete them"
          (is (= {:status "success"}
                 (mt/user-http-request :crowberto :post 200 url)))
          (testing "FieldValues should be gone"
            (is (not (t2/exists? :model/FieldValues :id (u/the-id field-values))))))))
    (testing "For tables that don't exist, we should return a 404."
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404 (format "table/%d/discard_values" Integer/MAX_VALUE)))))))

(deftest discard-values-runs-model-hooks-test
  (testing "discarding FieldValues deletes them through the model, so their delete hooks run"
    (mt/with-temp [:model/Table       {table-id :id} {}
                   :model/Field       {field-id :id} {:table_id table-id}
                   :model/FieldValues {fv-id :id}    {:field_id field-id, :values [1 2 3 4]}]
      (let [deleted (atom #{})]
        (with-redefs [events/publish-event! (fn [topic event]
                                              (when (= :event/field-values-delete topic)
                                                (swap! deleted into (map (comp :id :previous-object) (:changes event)))))]
          (field-values/delete-field-values! (field-values/ids-of-fields [field-id])))
        (is (contains? @deleted fv-id))))))

(deftest field-ordering-test
  (let [original-field-order (user-table-fn :field_order (mt/id :venues))]
    (try
      (testing "Can we set alphabetical field ordering?"
        (is (= ["CATEGORY_ID" "ID" "LATITUDE" "LONGITUDE" "NAME" "PRICE"]
               (->> (mt/user-http-request :crowberto :put 200 (format "table/%s" (mt/id :venues))
                                          {:field_order :alphabetical})
                    :fields
                    (map :name)))))
      (testing "Can we set smart field ordering?"
        (is (= ["ID" "NAME" "CATEGORY_ID" "LATITUDE" "LONGITUDE" "PRICE"]
               (->> (mt/user-http-request :crowberto :put 200 (format "table/%s" (mt/id :venues))
                                          {:field_order :smart})
                    :fields
                    (map :name)))))
      (testing "Can we set database field ordering?"
        (is (= ["ID" "NAME" "CATEGORY_ID" "LATITUDE" "LONGITUDE" "PRICE"]
               (->> (mt/user-http-request :crowberto :put 200 (format "table/%s" (mt/id :venues))
                                          {:field_order :database})
                    :fields
                    (map :name)))))
      (testing "Can we set custom field ordering?"
        (let [custom-field-order [(mt/id :venues :price) (mt/id :venues :longitude) (mt/id :venues :id)
                                  (mt/id :venues :category_id) (mt/id :venues :name) (mt/id :venues :latitude)]]
          (is (=? {:success true}
                  (mt/user-http-request :crowberto :put 200 (format "table/%s/fields/order" (mt/id :venues)) custom-field-order)))
          (is (= custom-field-order
                 (->> (t2/hydrate (t2/select-one :model/Table :id (mt/id :venues)) :fields)
                      :fields
                      (map u/the-id))))))
      (testing "Can we set custom field ordering with a wrapped {:field_order [...]} body?"
        (let [custom-field-order [(mt/id :venues :name) (mt/id :venues :id) (mt/id :venues :price)
                                  (mt/id :venues :latitude) (mt/id :venues :longitude) (mt/id :venues :category_id)]]
          (is (=? {:success true}
                  (mt/user-http-request :crowberto :put 200 (format "table/%s/fields/order" (mt/id :venues))
                                        {:field_order custom-field-order})))
          (is (= custom-field-order
                 (->> (t2/hydrate (t2/select-one :model/Table :id (mt/id :venues)) :fields)
                      :fields
                      (map u/the-id))))))
      (finally
        (mt/user-http-request :crowberto :put 200 (format "table/%s" (mt/id :venues))
                              {:field_order original-field-order})
        (t2/delete! :model/TableUserSettings :table_id (mt/id :venues))
        (t2/delete! :model/FieldUserSettings :field_id [:in (t2/select-pks-vec :model/Field :table_id (mt/id :venues))])))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/table/:id/append-csv                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn create-csv! []
  (mt/with-current-user (mt/user->id :rasta)
    (upload-test/create-upload-table!)))

(defn- update-csv! [options]
  (@#'api.table/update-csv! (merge {:filename "test.csv"} options)))

(defn- update-csv-via-api!
  "Upload a small CSV file to the given collection ID. Default args can be overridden"
  [action]
  (let [table (create-csv!)
        file  (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] (mt/random-name))]
    (mt/with-current-user (mt/user->id :crowberto)
      (update-csv! {:action   action
                    :table-id (:id table)
                    :file     file}))))

(deftest ^:mb/driver-tests append-csv-test
  (mt/test-driver :h2
    (mt/with-empty-db
      (testing "Happy path"
        (upload-test/with-uploads-enabled!
          (is (= {:status 204, :body nil}
                 (update-csv-via-api! :metabase.upload/append)))))
      (testing "Failure paths return an appropriate status code and a message in the body"
        (upload-test/with-uploads-disabled!
          (is (= {:status 422, :body {:message "Uploads are not enabled."}}
                 (update-csv-via-api! :metabase.upload/append))))))))

(deftest ^:mb/driver-tests append-csv-deletes-file-test
  (testing "File gets deleted after appending"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-empty-db
          (let [filename (mt/random-name)
                file (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] filename)
                table (upload-test/create-upload-table!)]
            (is (.exists file) "File should exist before append-csv!")
            (mt/with-current-user (mt/user->id :crowberto)
              (update-csv! {:action :metabase.upload/append
                            :table-id (:id table)
                            :file     file}))
            (is (not (.exists file)) "File should be deleted after append-csv!")))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/table/:id/replace-csv                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:mb/driver-tests replace-csv-test
  (mt/test-driver :h2
    (mt/with-empty-db
      (testing "Happy path"
        (upload-test/with-uploads-enabled!
          (is (= {:status 204, :body nil}
                 (update-csv-via-api! :metabase.upload/replace)))))
      (testing "Failure paths return an appropriate status code and a message in the body"
        (upload-test/with-uploads-disabled!
          (is (= {:status 422, :body {:message "Uploads are not enabled."}}
                 (update-csv-via-api! :metabase.upload/replace))))))))

(deftest ^:mb/driver-tests replace-csv-deletes-file-test
  (testing "File gets deleted after replacing"
    (mt/test-driver :h2
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-empty-db
          (let [filename (mt/random-name)
                file     (upload-test/csv-file-with ["name" "Luke Skywalker" "Darth Vader"] filename)
                table    (upload-test/create-upload-table!)]
            (is (.exists file) "File should exist before replace-csv!")
            (mt/with-current-user (mt/user->id :crowberto)
              (update-csv! {:action   :metabase.upload/replace
                            :table-id (:id table)
                            :file     file}))
            (is (not (.exists file)) "File should be deleted after replace-csv!")))))))

(def ^:private multipart-request-options
  {:request-options {:headers {"content-type" "multipart/form-data"}}})

(deftest update-csv-too-large-test
  ;; One byte over the cap is enough: the multipart middleware aborts streaming the file part as soon as it
  ;; crosses the limit, so the oversized body is never fully buffered.
  (let [oversized (byte-array (inc upload/max-upload-size-bytes))
        calls     (atom 0)]
    (mt/with-dynamic-fn-redefs [api.table/update-csv! (fn [& _] (swap! calls inc) nil)]
      (doseq [endpoint ["append-csv" "replace-csv"]]
        (testing (format "POST /api/table/:id/%s rejects a file over the size cap with a 413" endpoint)
          (is (= "Uploaded content exceeded limits."
                 (mt/user-http-request :crowberto :post 413 (format "table/%d/%s" (mt/id :venues) endpoint)
                                       multipart-request-options
                                       {:file oversized})))))
      (is (zero? @calls) "the endpoint bodies should never run"))))

(deftest update-csv-too-many-parts-test
  (let [calls (atom 0)]
    (mt/with-dynamic-fn-redefs [api.table/update-csv! (fn [& _] (swap! calls inc) nil)]
      (doseq [endpoint ["append-csv" "replace-csv"]]
        (testing (format "POST /api/table/:id/%s rejects too many multipart parts with a 413" endpoint)
          (is (= "Uploaded content exceeded limits."
                 (mt/user-http-request :crowberto :post 413 (format "table/%d/%s" (mt/id :venues) endpoint)
                                       multipart-request-options
                                       [[:collection_id "root"]
                                        [:file (byte-array [97 44 98 10 49 44 50])]
                                        [:file (byte-array [99 44 100 10 51 44 52])]])))))
      (is (zero? @calls) "the endpoint bodies should never run"))))

(deftest update-csv-with-extra-field-test
  (let [calls (atom 0)]
    ;; like the real handler, the stub owns the uploaded tempfile and must delete it
    (mt/with-dynamic-fn-redefs [api.table/update-csv! (fn [{:keys [file]}]
                                                        (swap! calls inc)
                                                        (io/delete-file file :silently)
                                                        {:status 200, :body ""})]
      (doseq [endpoint ["append-csv" "replace-csv"]]
        (testing (format "POST /api/table/:id/%s accepts the collection_id field the frontend sends" endpoint)
          (mt/user-http-request :crowberto :post 200 (format "table/%d/%s" (mt/id :venues) endpoint)
                                multipart-request-options
                                [[:collection_id "root"]
                                 [:file (byte-array [97 44 98 10 49 44 50])]])))
      (is (= 2 @calls) "the endpoint bodies should run"))))

(deftest update-csv-smuggled-file-part-test
  (let [calls (atom 0)]
    (mt/with-dynamic-fn-redefs [api.table/update-csv! (fn [& _] (swap! calls inc) nil)]
      (doseq [endpoint  ["append-csv" "replace-csv"]
              ;; collection_id is caught by its :string constraint, unknown names by the closed map
              part-name [:collection_id :unexpected_part]]
        (testing (format "POST /api/table/:id/%s rejects a second file part smuggled as %s"
                         endpoint (name part-name))
          (mt/user-http-request :crowberto :post 400 (format "table/%d/%s" (mt/id :venues) endpoint)
                                multipart-request-options
                                [[:file (byte-array [97 44 98 10 49 44 50])]
                                 [part-name (byte-array [99 44 100 10 51 44 52])]])))
      (is (zero? @calls) "the endpoint bodies should never run"))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/table/:id/sync_schema                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel non-admins-cant-trigger-sync-test
  (testing "Non-admins should not be allowed to trigger sync"
    (mt/with-temp [:model/Table table {}]
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 (format "table/%d/sync_schema" (u/the-id table))))))))

(defn- deliver-when-tbl [promise-to-deliver expected-tbl]
  (fn [tbl]
    (when (= (u/the-id tbl) (u/the-id expected-tbl))
      (deliver promise-to-deliver true))))

(deftest trigger-metadata-sync-for-table-test
  (testing "Can we trigger a metadata sync for a table?"
    (let [sync-called? (promise)
          timeout (* 60 1000)]
      (mt/with-premium-features #{:audit-app}
        (mt/with-temp [:model/Database {db-id :id} {:engine "h2", :details (:details (mt/db))}
                       :model/Table    table       {:db_id db-id :schema "PUBLIC"}]
          ;; `with-redefs` would restore `sync-table!` when the request returns, before the async sync runs.
          ;; `submit-task!` is stubbed so the sync doesn't queue behind other tasks on the 1-thread executor.
          (mt/with-dynamic-fn-redefs [quick-task/submit-task! future-call
                                      sync/sync-table!        (deliver-when-tbl sync-called? table)]
            (mt/user-http-request :crowberto :post 200 (format "table/%d/sync_schema" (u/the-id table))))))
      (testing "sync called?"
        (is (true?
             (deref sync-called? timeout :sync-never-called)))))))

(deftest sync-schema-connection-error-log-context-test
  (testing "POST /api/table/:id/sync_schema logs a failed connection test with the database in the log context"
    (mt/with-temp [:model/Database {db-id :id}    {:name "Toucans", :engine "h2", :details {:db "mem:toucans"}}
                   :model/Table    {table-id :id} {:db_id db-id, :name (mt/random-name)}]
      (with-redefs [driver/can-connect? (fn [& _] (throw (Exception. "connection refused")))]
        (mt/user-http-request :crowberto :post 422 (format "table/%d/sync_schema" table-id)))
      (is (= #{"metabase.driver.util" "metabase.warehouse-schema-rest.api.table"}
             (into #{}
                   (keep #(when (= (str db-id) (get-in % [:context "db-id"])) (:fqns %)))
                   (logger/messages)))))))

(deftest sync-schema-with-manage-table-metadata-permission-test
  (testing "POST /api/table/:id/sync_schema"
    (testing "User with manage-table-metadata permission can sync table"
      (let [sync-called? (promise)
            timeout (* 60 1000)
            ;; Isolated pool: the shared one is process-wide and holds fire-and-forget tasks left behind by
            ;; earlier tests, each with the default two-hour timeout. One of those still running ahead of
            ;; this sync starves it past the deref below, which is what happens on driver CI, where those
            ;; leftover tasks are real syncs over the network.
            pool (Executors/newSingleThreadExecutor)]
        (try
          (mt/with-premium-features #{:audit-app}
            (mt/with-temp [:model/Database {db-id :id} {:engine "h2", :details (:details (mt/db))}
                           :model/Table    table       {:db_id db-id :schema "PUBLIC"}]
              (mt/with-no-data-perms-for-all-users!
                ;; Grant only manage-table-metadata permission for this table
                (data-perms/set-table-permission! (perms-group/all-users) (:id table) :perms/manage-table-metadata :yes)
                (with-redefs [quick-task/executor (delay pool)]
                  (mt/with-dynamic-fn-redefs [sync/sync-table! (deliver-when-tbl sync-called? table)]
                    (mt/user-http-request :rasta :post 200 (format "table/%d/sync_schema" (u/the-id table)))
                    (testing "sync called?"
                      (is (true?
                           (deref sync-called? timeout :sync-never-called)))))))))
          (finally
            (.shutdownNow pool)))))))

(deftest rescan-values-runs-a-rescan-test
  (testing "POST /api/table/:id/rescan_values runs a rescan of the Table"
    (let [rescanned (promise)
          ;; Isolated pool, for the same reasons as in `sync-schema-with-manage-table-metadata-permission-test`.
          pool      (Executors/newSingleThreadExecutor)]
      (try
        (mt/with-temp [:model/Database {db-id :id} {:engine "h2", :details (:details (mt/db))}
                       :model/Table    table       {:db_id db-id :schema "PUBLIC"}]
          (with-redefs [quick-task/executor (delay pool)]
            (mt/with-dynamic-fn-redefs [sync/rescan-field-values-for-table! (fn [t] (deliver rescanned (:id t)))]
              (mt/user-http-request :crowberto :post 200 (format "table/%d/rescan_values" (:id table)))
              (is (= (:id table) (deref rescanned (* 60 1000) :never-rescanned))))))
        (finally
          (.shutdownNow pool))))))

(deftest sync-schema-mirror-database-test
  (testing "POST /api/table/:id/sync_schema"
    (testing "Mirror databases (with router_database_id set) return 404"
      (mt/with-temp [:model/Database {source-db-id :id} {:engine "h2", :details (:details (mt/db))}
                     :model/Database {mirror-db-id :id} {:engine "h2"
                                                         :details (:details (mt/db))
                                                         :router_database_id source-db-id}]
        ;; A table can't exist on a mirror (destination) db in production (destinations aren't synced),
        ;; so a normal `with-temp :model/Table` trips the destination-permission guard. Insert it
        ;; directly to fabricate the mirror-db table this 404 test needs.
        (let [table-id (t2/insert-returning-pk! (t2/table-name :model/Table)
                                                {:db_id      mirror-db-id
                                                 :schema     "PUBLIC"
                                                 :name       "mirror_table"
                                                 :active     true
                                                 :created_at [:now]
                                                 :updated_at [:now]})]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :post 404 (format "table/%d/sync_schema" table-id)))))))))

(deftest ^:parallel sync-schema-nonexistent-table-test
  (testing "POST /api/table/:id/sync_schema"
    (testing "Non-existent table returns 404"
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404 (format "table/%d/sync_schema" Integer/MAX_VALUE)))))))

(deftest ^:parallel list-table-filtering-test
  (let [list-tables (fn [& params]
                      (->> (apply mt/user-http-request :crowberto :get 200 "table" params)
                           (filter #(= (:db_id %) (mt/id))) ; prevent stray tables from affecting unit test results
                           (map #(select-keys % [:display_name]))))]
    (testing "term filtering"
      (is (=? [{:display_name "Users"}] (list-tables :term "Use")))
      (testing "wildcard"
        (is (=? [{:display_name "Users"}] (list-tables :term "*S*rs"))))
      (testing "escaping"
        (mt/with-temp [:model/Table _ {:name         "what-a_cool%table\\name"
                                       :display_name "coolest table ever"
                                       :db_id        (mt/id)
                                       :active       true}
                       :model/Table _ {:name         "what_a_cool_table_name"
                                       :display_name "not a cool table"
                                       :db_id        (mt/id)
                                       :active       true}]
          (let [match [{:display_name "coolest table ever"}]
                q     #(list-tables :term %)]
            (is (= match (q "what-a_cool%table\\name")))
            (is (= [] (q "what%a%cool%table%name"))))))
      (testing "display name"
        (mt/with-temp [:model/Table _ {:name         "order_item_discount"
                                       :display_name "Order Item Discount"
                                       :db_id        (mt/id)
                                       :active       true}]
          (let [match [{:display_name "Order Item Discount"}]
                q     #(list-tables :term %)]
            (is (= match (q "Order Item")))
            (is (= match (q "Ite")))
            (is (= match (q "Item Di")))
            (is (= match (q "Ite* Discount")))
            (is (= []    (q "order_item discount")))
            (is (= []    (q "Discount Item")))))))
    (testing "filter composition"
      (mt/with-temp [:model/Table {products2-id :id} {:name         "PrOdUcTs2"
                                                      :display_name "Products2"
                                                      :db_id        (mt/id)
                                                      :active       true}]
        (is (=? [{:display_name "People"}
                 {:display_name "Products"}
                 {:display_name "Products2"}]
                (list-tables :term "P")))
        (mt/user-http-request :crowberto :put 200 (format "table/%d" products2-id) {:data_layer "final"})
        (is (=? [{:display_name "Products2"}]
                (list-tables :term "P" :data-layer "final")))
        (is (=? [{:display_name "People"}
                 {:display_name "Products"}]
                (list-tables :term "P" :data-layer "internal")))))))

(deftest ^:parallel update-table-data-layer-test
  (testing "PUT /api/table/:id data_layer"
    (mt/with-temp [:model/Table table {}]
      (testing "updating data_layer to hidden hides table"
        (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                              {:data_layer "hidden"})
        (is (= :hidden (user-table-fn :data_layer (u/the-id table)))))
      (testing "updating data_layer to internal unhides table"
        (mt/user-http-request :crowberto :put 200 (format "table/%d" (u/the-id table))
                              {:data_layer "internal"})
        (is (= :internal (user-table-fn :data_layer (u/the-id table))))))))

(deftest orphan-only-filter-test
  (testing "GET /api/table?orphan-only=true"
    (testing "filters tables that have no owner"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/User {user-id :id} {:email "owner@example.com"}
                     :model/Table {table-1-id :id} {:db_id db-id
                                                    :name "table_1"
                                                    :active true
                                                    :owner_user_id user-id
                                                    :owner_email "owner@example.com"}
                     :model/Table {table-2-id :id} {:db_id db-id
                                                    :name "table_2"
                                                    :active true
                                                    :owner_user_id nil
                                                    :owner_email nil}]
        (testing "both tables returned without filter"
          (is (= #{table-1-id table-2-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table")
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))
        (testing "both tables returned with orphan-only=false"
          (is (= #{table-1-id table-2-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table" :orphan-only false)
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))
        (testing "only table-2 is returned with orphan-only=true"
          (is (= #{table-2-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table" :orphan-only true)
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))))))

(deftest published-only-filter-test
  (testing "GET /api/table?published-only=true"
    (testing "filters tables that are not published"
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table {table-1-id :id} {:db_id db-id
                                                    :name "table_1"
                                                    :active true}
                     :model/TableUserSettings _ {:table_id table-1-id :is_published true}
                     :model/Table {table-2-id :id} {:db_id db-id
                                                    :name "table_2"
                                                    :active true}]
        (testing "both tables returned without filter"
          (is (= #{table-1-id table-2-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table")
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))
        (testing "both tables returned with published-only=false"
          (is (= #{table-1-id table-2-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table" :published-only false)
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))
        (testing "only table-1 is returned with published-only=true"
          (is (= #{table-1-id}
                 (->> (mt/user-http-request :crowberto :get 200 "table" :published-only true)
                      (filter #(= (:db_id %) db-id))
                      (map :id)
                      set))))))))

(defn- listed-tables
  "The Tables of the Database with `db-id` that `GET /api/table` lists with query `params`."
  [db-id & params]
  (filter #(= (:db_id %) db-id)
          (apply mt/user-http-request :crowberto :get 200 "table" params)))

(defn- listed-table-ids
  "The ids of the Tables of the Database with `db-id` that `GET /api/table` lists with query `params`."
  [db-id & params]
  (into #{} (map :id) (apply listed-tables db-id params)))

(deftest present-tables-reads-collections-together-test
  (mt/with-temp [:model/Collection {readable-id :id}   {}
                 :model/Collection {unreadable-id :id} {}]
    (perms/grant-collection-read-permissions! (perms-group/all-users) readable-id)
    (mt/with-test-user :rasta
      (let [collections! (fn [n]
                           (vec (t2/insert-returning-instances! :model/Collection (repeat n {:name "published into"}))))
            tables       (fn [collections]
                           (mapv (fn [collection] {:id (:id collection) :schema nil :db {} :collection collection}) collections))
            statements   (fn [collections]
                           (let [tables (tables collections)]
                             (t2/with-call-count [call-count] (schema.table/present-tables tables) (call-count))))
            small        (collections! 3)
            large        (collections! 10)]
        (doseq [collection (concat small large)]
          (perms/grant-collection-read-permissions! (perms-group/all-users) (:id collection)))
        (statements small)
        (is (= (statements small) (statements (concat small large))))
        (testing "a Collection the user cannot read is removed and one they can read is kept"
          (let [[readable unreadable] (schema.table/present-tables
                                       (tables [(t2/select-one :model/Collection :id readable-id)
                                                (t2/select-one :model/Collection :id unreadable-id)]))]
            (is (= readable-id (-> readable :collection :id)))
            (is (nil? (:collection unreadable)))))))))

(deftest published-only-skips-unpublished-settings-test
  (testing "GET /api/table?published-only=true skips Table with unpublished settings"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {published :id} {:db_id db-id :name "table_1" :active true}
                   :model/TableUserSettings _ {:table_id published :is_published true}
                   :model/Table {unpublished :id} {:db_id db-id :name "table_2" :active true}
                   :model/TableUserSettings _ {:table_id unpublished :is_published false}]
      (is (= #{published unpublished} (listed-table-ids db-id)))
      (is (= #{published} (listed-table-ids db-id :published-only true))))))

(deftest published-only-with-term-filter-test
  (testing "GET /api/table?published-only=true&term="
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {matching :id} {:db_id        db-id
                                                :name         "ledger_entries"
                                                :display_name "Ledger Entries"
                                                :active       true}
                   :model/TableUserSettings _ {:table_id     matching
                                               :is_published true
                                               :display_name "Bookkeeping"}
                   :model/Table {other-name :id} {:db_id        db-id
                                                  :name         "invoices"
                                                  :display_name "Invoices"
                                                  :active       true}
                   :model/TableUserSettings _ {:table_id other-name :is_published true}
                   :model/Table {unpublished :id} {:db_id        db-id
                                                   :name         "ledger_accounts"
                                                   :display_name "Ledger Accounts"
                                                   :active       true}]
      (testing "term alone matches published and unpublished Tables"
        (is (= #{matching unpublished} (listed-table-ids db-id :term "ledger"))))
      (testing "term matches name of published Table, which comes back with its own names"
        (is (=? [{:id matching :name "ledger_entries" :display_name "Ledger Entries"}]
                (listed-tables db-id :published-only true :term "ledger_e"))))
      (testing "term matches display name of published Table"
        (is (= #{matching} (listed-table-ids db-id :published-only true :term "Ledger")))
        (is (= #{matching} (listed-table-ids db-id :published-only true :term "Entr"))))
      (testing "term does not match display name of settings"
        (is (= #{} (listed-table-ids db-id :published-only true :term "Bookkeeping")))))))

(deftest owner-filters-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/User {user-id :id} {:email "table-owner@example.com"}
                 :model/User {other-user-id :id} {:email "other-table-owner@example.com"}
                 :model/Table {by-user :id} {:db_id db-id :name "table_1" :active true :owner_user_id user-id}
                 :model/Table {by-other-user :id} {:db_id db-id :name "table_2" :active true
                                                   :owner_user_id other-user-id}
                 :model/Table {by-email :id} {:db_id db-id :name "table_3" :active true
                                              :owner_email "table-owner@example.com"}
                 :model/Table {by-other-email :id} {:db_id db-id :name "table_4" :active true
                                                    :owner_email "other-table-owner@example.com"}
                 :model/Table _ {:db_id db-id :name "table_5" :active true}]
    (testing "GET /api/table?owner-user-id="
      (is (= #{by-user} (listed-table-ids db-id :owner-user-id user-id)))
      (is (= #{by-other-user} (listed-table-ids db-id :owner-user-id other-user-id))))
    (testing "GET /api/table?owner-email="
      (is (= #{by-email} (listed-table-ids db-id :owner-email "table-owner@example.com")))
      (is (= #{by-other-email} (listed-table-ids db-id :owner-email "other-table-owner@example.com"))))))

(deftest data-source-filter-test
  (testing "GET /api/table?data-source="
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {ingested :id} {:db_id db-id :name "table_1" :active true :data_source :ingested}
                   :model/Table {uploaded :id} {:db_id db-id :name "table_2" :active true :data_source :upload}
                   :model/Table {unset :id} {:db_id db-id :name "table_3" :active true}]
      (is (= #{ingested uploaded unset} (listed-table-ids db-id)))
      (is (= #{ingested} (listed-table-ids db-id :data-source "ingested")))
      (is (= #{uploaded} (listed-table-ids db-id :data-source "upload"))))))

(deftest include-transform-targets-filter-test
  (testing "GET /api/table?include-transform-targets=true"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {active :id} {:db_id db-id :name "table_1" :active true}
                   :model/Table {target :id} {:db_id db-id :name "table_2" :active false :transform_target true}
                   :model/Table _ {:db_id db-id :name "table_3" :active false}]
      (testing "inactive transform target is not listed by default"
        (is (= #{active} (listed-table-ids db-id)))
        (is (= #{active} (listed-table-ids db-id :include-transform-targets false))))
      (testing "inactive transform target is listed with option, other inactive Table is not"
        (is (= #{active target} (listed-table-ids db-id :include-transform-targets true)))))))

(deftest no-fks-for-missing-tables-test
  (testing "Check that we don't return foreign keys for missing/inactive tables"
    (mt/with-temp-test-data
      [["continent" []
        []]
       ["country" [{:field-name "continent_id", :base-type :type/Integer}]
        []]]
      (let [db (mt/db)
            db-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
            get-fk-target #(t2/select-one-fn :fk_target_field_id :model/Field :id (mt/id :country :continent_id))]
        ;; 1. add FK relationship in the database targeting continent_1
        (jdbc/execute! db-spec "ALTER TABLE country ADD CONSTRAINT country_continent_id_fkey FOREIGN KEY (continent_id) REFERENCES continent(id);")
        (sync/sync-database! (:id db) {:scan :schema})
        (testing "initially country's continent_id is targeting continent_1"
          (is (= (mt/id :continent :id)
                 (get-fk-target))))
        (is (= 1 (count (mt/user-http-request :rasta :get 200 (format "table/%d/fks" (mt/id :continent))))))
        ;; 2. drop the country table
        (jdbc/execute! db-spec "DROP TABLE country;")
        (sync/sync-database! (:id db) {:scan :schema})
        (is (= () (mt/user-http-request :rasta :get 200 (format "table/%d/fks" (mt/id :continent)))))))))

;;; -------------------------------------------- can-query filter tests --------------------------------------------

(deftest list-tables-can-query-filter-returns-only-queryable-tables-test
  (testing "can-query=true filters to only queryable tables"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {table-1-id :id} {:db_id db-id :name "queryable_table" :active true}
                   :model/Table {table-2-id :id} {:db_id db-id :name "not_queryable_table" :active true}
                   :model/PermissionsGroup {pg-id :id :as pg} {}
                   :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id pg-id}]
      (t2/delete! :model/DataPermissions :db_id db-id)
      ;; Block database-level access
      (data-perms/set-database-permission! pg db-id :perms/view-data :blocked)
      (data-perms/set-database-permission! pg db-id :perms/create-queries :no)
      ;; Grant both view-data and create-queries to table-1 (queryable)
      (data-perms/set-table-permission! pg table-1-id :perms/view-data :unrestricted)
      (data-perms/set-table-permission! pg table-1-id :perms/create-queries :query-builder)
      ;; Grant only view-data to table-2 (not queryable)
      (data-perms/set-table-permission! pg table-2-id :perms/view-data :unrestricted)
      (let [response (->> (mt/user-http-request :rasta :get 200 "table" :can-query true)
                          (filter #(= (:db_id %) db-id)))]
        (is (= 1 (count response)))
        (is (= "queryable_table" (-> response first :name)))))))

(deftest list-tables-include-editable-data-model-filter-test
  (testing "include-editable-data-model=true filters to only tables the user can edit the data model of"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Database {db-id :id} {}
                     :model/Table    {table-id :id} {:db_id db-id :active true}]
        (let [table-ids (fn [user]
                          (into #{} (comp (filter #(= db-id (:db_id %))) (map :id))
                                (mt/user-http-request user :get 200 "table" :include-editable-data-model true)))]
          (is (= #{table-id} (table-ids :crowberto)))
          (is (= #{} (table-ids :rasta))))))))

;;; ---------------------------------------- /data endpoint permission tests ----------------------------------------

(deftest get-table-data-endpoint-denies-when-cannot-query-test
  (testing "GET /api/table/:id/data returns 403 when user cannot query the table"
    (mt/dataset test-data
      (let [table-id (mt/id :orders)]
        (mt/with-no-data-perms-for-all-users!
          ;; Grant view-data but NOT create-queries (so can-query is false)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "table/%d/data" table-id)))))))))

(deftest get-table-data-endpoint-allows-when-can-query-test
  (testing "GET /api/table/:id/data returns 202 when user can query the table"
    (mt/dataset test-data
      (let [table-id (mt/id :orders)]
        (mt/with-no-data-perms-for-all-users!
          ;; Grant both view-data and create-queries (so can-query is true)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) table-id :perms/create-queries :query-builder)
          (let [response (mt/user-http-request :rasta :get 202 (format "table/%d/data" table-id))]
            (is (map? response))))))))

(deftest bulk-update-tables-visibility-persists-test
  (testing "PUT /api/table with an ids vector flips data_layer on every listed table"
    (mt/with-temp [:model/Table {t1 :id} {:db_id (mt/id)}
                   :model/Table {t2 :id} {:db_id (mt/id)}]
      (mt/user-http-request :crowberto :put 200 "table"
                            {:ids [t1 t2] :data_layer "hidden"})
      (is (= [:hidden :hidden]
             (map #(user-table-fn :data_layer %) [t1 t2])))
      (mt/user-http-request :crowberto :put 200 "table"
                            {:ids [t1 t2] :data_layer "internal"})
      (is (= [:internal :internal]
             (map #(user-table-fn :data_layer %) [t1 t2]))))))

(deftest bulk-update-tables-collection-id-persists-test
  (testing "PUT /api/table with an ids vector moves every listed published table to collection_id"
    (mt/with-temp [:model/Collection {coll-id :id} {:type collections/library-data-collection-type}
                   :model/Table      {t1 :id}      {:db_id (mt/id)}
                   :model/TableUserSettings _      {:table_id t1 :is_published true}
                   :model/Table      {t2 :id}      {:db_id (mt/id)}
                   :model/TableUserSettings _      {:table_id t2 :is_published true}]
      (mt/user-http-request :crowberto :put 200 "table"
                            {:ids [t1 t2] :collection_id coll-id})
      (is (= [coll-id coll-id]
             (map #(t2/select-one-fn :collection_id :model/TableUserSettings :table_id %) [t1 t2])))
      (testing "and leaves is_published as it was, as PUT /api/table/:id does"
        (is (= [true true]
               (map #(t2/select-one-fn :is_published :model/TableUserSettings :table_id %) [t1 t2])))))))

(deftest update-unpublished-table-collection-id-test
  (testing "PUT /api/table/:id with collection_id refuses an unpublished table"
    (mt/with-temp [:model/Collection {coll-id :id} {:type collections/library-data-collection-type}
                   :model/Table      {table-id :id} {:db_id (mt/id)}]
      (mt/user-http-request :crowberto :put 400 (format "table/%d" table-id) {:collection_id coll-id})
      (is (nil? (t2/select-one-fn :collection_id :model/TableUserSettings :table_id table-id))))))

(deftest update-table-data-source-metabase-transform-test
  (testing "PUT /api/table/:id does not accept metabase-transform as data_source"
    (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :data_source :ingested}]
      (mt/user-http-request :crowberto :put 400 (format "table/%d" table-id) {:data_source "metabase-transform"})
      (is (= :ingested (user-table-fn :data_source table-id))))))

(deftest bulk-update-tables-collection-id-checks-test
  (mt/with-temp [:model/Collection {plain-coll-id :id} {}
                 :model/Collection {library-coll-id :id} {:type collections/library-data-collection-type}
                 :model/Table      {t1 :id}            {:db_id (mt/id)}
                 :model/Table      {t2 :id}            {:db_id (mt/id)}]
    (doseq [[desc user status coll-id] [["a missing collection is a 404" :crowberto 404 Integer/MAX_VALUE]
                                        ["a collection outside the Library is a 400" :crowberto 400 plain-coll-id]
                                        ["a non-admin is a 403" :rasta 403 library-coll-id]]]
      (testing (str "PUT /api/table with collection_id: " desc)
        (mt/user-http-request user :put status "table"
                              {:ids [t1 t2] :collection_id coll-id})
        (is (= [nil nil]
               (map #(t2/select-one-fn :collection_id :model/TableUserSettings :table_id %) [t1 t2])))))))

(deftest bulk-update-tables-field-order-persists-test
  (testing "PUT /api/table with an ids vector sets field_order on every listed table"
    (mt/with-temp [:model/Table {t1 :id} {:db_id (mt/id)}
                   :model/Table {t2 :id} {:db_id (mt/id)}
                   :model/Field _        {:table_id t1 :name "b" :database_position 0 :position 0}
                   :model/Field _        {:table_id t1 :name "a" :database_position 1 :position 1}
                   :model/Field _        {:table_id t2 :name "d" :database_position 0 :position 0}
                   :model/Field _        {:table_id t2 :name "c" :database_position 1 :position 1}]
      (let [response (mt/user-http-request :crowberto :put 200 "table"
                                           {:ids [t1 t2] :field_order "alphabetical"})]
        (is (= [:alphabetical :alphabetical]
               (map #(user-table-fn :field_order %) [t1 t2])))
        (testing "the response lists each table's fields in the new order"
          (is (= {t1 ["a" "b"] t2 ["c" "d"]}
                 (into {} (map (juxt :id #(map :name (:fields %)))) response))))
        (testing "the new positions are stored"
          (is (= [["a" "b"] ["c" "d"]]
                 (for [table-id [t1 t2]]
                   (->> (t2/hydrate (t2/select-one :model/Table :id table-id) :fields)
                        :fields
                        (map :name))))))))))

;;; ---------------------------------- #83937 dimension-backfill canary -----------------------------------

(defn- counting-dimension-pairs
  "Calls `thunk` with [[lib-metric.dimension.jvm/compute-dimension-pairs]] counted, returning
  `[result call-count]`.

  That function is the primitive behind the default dimensions of a metric that stores none: it runs
  `lib/visible-columns` over the metric's table and fetches its Fields. The read of a metric created before v64 used
  to run it over every FK-reachable table as well, and running that once per metric is what made `query_metadata`
  for a wide table take minutes and exhaust the heap in #83937, so these tests assert it never runs at all on that
  path."
  [thunk]
  (let [calls (atom 0)
        orig  (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
    (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                (fn [& args]
                                  (clojure.core/swap! calls inc)
                                  (apply orig args))]
      [(thunk) @calls])))

(defn- make-pre-curation-metric!
  "Put `card-id` back into the pre-64 shape: no stored dimensions, and `card_schema` 23 in the column kept for a
  downgrade."
  [card-id]
  (metrics.tu/make-old-metric! card-id))

(deftest query-metadata-does-not-compute-metric-dimensions-test
  (testing "query_metadata must not compute the default dimensions of a table's metrics (#83937)"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :venues)
                                                :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                   :model/Card {question-id :id} {:database_id   (mt/id)
                                                  :table_id      (mt/id :venues)
                                                  :dataset_query (mt/mbql-query venues)}
                   :model/Dashboard {dash-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dash-id, :card_id question-id}]
      (make-pre-curation-metric! metric-id)
      ;; Without this the whole test could pass vacuously: if the fixture ever stopped being a metric that stores
      ;; no dimensions, nothing would be computed and the zero-call assertions below would be meaningless.
      (testing "the fixture really is a metric whose dimensions are computed for a reader that asks for them"
        (is (pos? (second (counting-dimension-pairs
                           #(metrics/with-dimensions [(t2/select-one :model/Card :id metric-id)]))))))
      (testing "an ordinary read of the metric computes none"
        (is (zero? (second (counting-dimension-pairs
                            #(t2/select-one :model/Card :id metric-id))))))
      (testing "GET /api/table/:id/query_metadata"
        (let [[response calls] (counting-dimension-pairs
                                #(mt/user-http-request :crowberto :get 200
                                                       (format "table/%d/query_metadata" (mt/id :venues))))
              metrics          (:metrics response)]
          (is (zero? calls)
              "dimensions were computed while hydrating a table's metrics")
          (is (some #(= metric-id (:id %)) metrics)
              "the metric should still be hydrated, just without any dimensions")
          (is (every? (comp nil? :dimensions) metrics)
              "no metric should come back carrying a computed dimension set")))
      (testing "GET /api/dashboard/:id/query_metadata"
        (let [[_response calls] (counting-dimension-pairs
                                 #(mt/user-http-request :crowberto :get 200
                                                        (format "dashboard/%d/query_metadata" dash-id)))]
          (is (zero? calls)
              "dimensions were computed while loading dashboard query metadata")))
      (testing "the stored row is untouched — still schema 23 for a downgrade"
        (is (= 23 (t2/select-one-fn :card_schema_for_downgrade (t2/table-name :model/Card) :id metric-id)))))))

(deftest query-metadata-does-not-resolve-curated-metric-dimensions-test
  (testing "query_metadata must not resolve the curated dimensions of a table's metrics"
    (mt/with-temp [:model/Card {metric-id :id} {:type               :metric
                                                :database_id        (mt/id)
                                                :table_id           (mt/id :venues)
                                                :dataset_query      (let [mp (mt/metadata-provider)]
                                                                      (-> (lib/query mp (lib.metadata/table
                                                                                         mp (mt/id :venues)))
                                                                          (lib/aggregate (lib/count))))
                                                :curated_dimensions [{:id     (str (random-uuid))
                                                                      :name   "PRICE"
                                                                      :column "PRICE"}
                                                                     {:id     (str (random-uuid))
                                                                      :name   "NAME"
                                                                      :column "NAME"
                                                                      :fk     "CATEGORY_ID"}]}]
      (testing "the fixture really is a metric whose dimensions are resolved for a reader that asks for them"
        (let [[[metric] calls] (counting-dimension-pairs
                                #(metrics/with-dimensions [(t2/select-one :model/Card :id metric-id)]))]
          (is (pos? calls))
          (is (= ["PRICE" "NAME"] (mapv :name (:dimensions metric))))))
      (testing "an ordinary read of the metric resolves none"
        (is (zero? (second (counting-dimension-pairs
                            #(t2/select-one :model/Card :id metric-id))))))
      (testing "GET /api/table/:id/query_metadata"
        (let [[response calls] (counting-dimension-pairs
                                #(mt/user-http-request :crowberto :get 200
                                                       (format "table/%d/query_metadata" (mt/id :venues))))
              metric           (m/find-first #(= metric-id (:id %)) (:metrics response))]
          (is (zero? calls)
              "dimensions were resolved while hydrating a table's metrics")
          (is (=? {:id                 metric-id
                   :dimensions         (symbol "nil #_\"key is not present.\"")
                   :curated_dimensions (symbol "nil #_\"key is not present.\"")}
                  metric)
              "the metric is hydrated without its dimensions, and without the list it stores"))))))

(deftest table-by-name-test
  (testing "GET /api/table/by-name returns the same Table as GET /api/table/:id"
    (let [{table-schema :schema table-name :name} (t2/select-one :model/Table :id (mt/id :venues))]
      (is (= (mt/user-http-request :crowberto :get 200 (str "table/" (mt/id :venues)))
             (mt/user-http-request :crowberto :get 200 "table/by-name"
                                   :db (:name (mt/db)) :schema table-schema :table table-name)))
      (testing "an unknown name is a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "table/by-name"
                                     :db (:name (mt/db)) :schema table-schema :table "NO_SUCH_TABLE"))))
      (testing "a db and a table are required"
        (mt/user-http-request :crowberto :get 400 "table/by-name" :table table-name)
        (mt/user-http-request :crowberto :get 400 "table/by-name" :db (:name (mt/db))))))
  (mt/with-temp [:model/Database {db-id :id}      {:name "by-name tables" :engine :h2 :details {}}
                 :model/Table    {schemaless :id} {:db_id db-id :schema nil :name "T"}
                 :model/Table    {in-schema :id}  {:db_id db-id :schema "S" :name "T"}]
    (testing "a missing schema param names the Table with no schema"
      (is (=? {:id schemaless}
              (mt/user-http-request :crowberto :get 200 "table/by-name" :db "by-name tables" :table "T"))))
    (testing "PUT /api/table/by-name updates like PUT /api/table/:id"
      (is (=? {:id in-schema :description "Updated by name"}
              (mt/user-http-request :crowberto :put 200 "table/by-name" {:description "Updated by name"}
                                    :db "by-name tables" :schema "S" :table "T")))
      (is (= "Updated by name" (t2/select-one-fn :description :model/Table :id in-schema)))
      (testing "and checks permissions"
        (mt/user-http-request :rasta :put 403 "table/by-name" {:description "No"}
                              :db "by-name tables" :schema "S" :table "T")))))

(deftest table-by-name-twins-test
  (mt/with-temp [:model/Database {older-db :id}  {:name "by-name twin tables" :engine :h2 :details {}}
                 :model/Database {newer-db :id}  {:name "by-name twin tables" :engine :h2 :details {}}
                 :model/Table    {only-newer :id} {:db_id newer-db :schema "S" :name "ONLY_NEWER"}
                 ;; the Table of the newer Database is the older row, so the age of the row alone names the wrong one
                 :model/Table    {newer-t :id}   {:db_id newer-db :schema "S" :name "T"}
                 :model/Table    {older-t :id}   {:db_id older-db :schema "S" :name "T"}]
    (testing "a Table name is looked up in every Database with the name, not only the oldest"
      (is (=? {:id only-newer}
              (mt/user-http-request :crowberto :get 200 "table/by-name"
                                    :db "by-name twin tables" :schema "S" :table "ONLY_NEWER"))))
    (testing "GET names the Table of the oldest Database when several Databases with the name have it"
      (is (=? {:id older-t}
              (mt/user-http-request :crowberto :get 200 "table/by-name"
                                    :db "by-name twin tables" :schema "S" :table "T"))))
    (testing "PUT refuses a name that several Tables the user can read share, and changes none of them"
      (is (= "More than one Table has this name."
             (mt/user-http-request :crowberto :put 409 "table/by-name" {:description "Ambiguous"}
                                   :db "by-name twin tables" :schema "S" :table "T")))
      (is (= #{nil} (t2/select-fn-set :description :model/Table :id [:in [older-t newer-t]]))))
    (testing "a Table the user cannot read does not take the name from one they can"
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) newer-db :perms/view-data :unrestricted)
        (data-perms/set-database-permission! (perms-group/all-users) newer-db :perms/create-queries :query-builder)
        (is (=? {:id newer-t}
                (mt/user-http-request :rasta :get 200 "table/by-name"
                                      :db "by-name twin tables" :schema "S" :table "T")))))))

(deftest table-by-name-exact-name-test
  (testing "a name names only the Table with exactly that Database name, schema and name, where the app DB's collation
           ignores case and trailing spaces"
    (mt/with-temp [:model/Database {upper-db :id} {:name "By-Name Exact Tables" :engine :h2 :details {}}
                   :model/Database {lower-db :id} {:name "by-name exact tables" :engine :h2 :details {}}
                   :model/Table    {upper-t :id}  {:db_id upper-db :schema "S" :name "T"}
                   :model/Table    {lower-t :id}  {:db_id lower-db :schema "S" :name "T"}
                   :model/Table    _              {:db_id lower-db :schema "" :name "NO_SCHEMA"}]
      (let [params [:db "by-name exact tables" :schema "S" :table "T"]]
        (is (=? {:id lower-t}
                (apply mt/user-http-request :crowberto :get 200 "table/by-name" params)))
        (testing "so a PUT changes that Table, and the one of the other Database does not make its name ambiguous"
          (is (=? {:id lower-t}
                  (apply mt/user-http-request :crowberto :put 200 "table/by-name" {:description "Exact"} params)))
          (is (= {upper-t nil, lower-t "Exact"}
                 (t2/select-pk->fn :description :model/Table :id [:in [upper-t lower-t]])))))
      (are [schema table] (= "Not found."
                             (mt/user-http-request :crowberto :get 404 "table/by-name"
                                                   :db "by-name exact tables" :schema schema :table table))
        "S"  "T "
        "S " "T"
        " "  "NO_SCHEMA"))))

(deftest table-by-name-inexact-match-test
  (testing "a Table is not found by a name that is not exactly its own, also when the app DB's collation matches the
           two"
    (mt/with-temp [:model/Database {db-id :id :as database} {:name "by-name table collation" :engine :h2 :details {}}
                   :model/Table    {table-id :id :as table} {:db_id db-id :schema "S" :name "T"}]
      (mt/with-dynamic-fn-redefs [warehouse-schema-rest.db/databases-named (constantly [database])
                                  warehouse-schema-rest.db/tables-named    (constantly [table])]
        (is (=? {:id table-id}
                (mt/user-http-request :crowberto :get 200 "table/by-name"
                                      :db "by-name table collation" :schema "S" :table "T")))
        (are [db schema table-name] (= "Not found."
                                       (mt/user-http-request :crowberto :get 404 "table/by-name"
                                                             :db db :schema schema :table table-name)
                                       (mt/user-http-request :crowberto :put 404 "table/by-name" {:description "No"}
                                                             :db db :schema schema :table table-name))
          "By-Name Table Collation" "S"  "T"
          "by-name table collation " "S"  "T"
          "by-name table collation" "S " "T"
          "by-name table collation" "S"  "T ")
        (is (nil? (t2/select-one-fn :description :model/Table :id table-id)))))))

(deftest table-by-name-unreadable-database-test
  (testing "a Table of a Database the user cannot read is not found by name, as that Database is not"
    (mt/with-temp [:model/Database {db-id :id}    {:name "by-name hidden database" :engine :h2 :details {}}
                   :model/Table    {table-id :id} {:db_id db-id :schema "S" :name "T"}]
      (let [params [:db "by-name hidden database" :schema "S" :table "T"]]
        (mt/with-premium-features #{}
          (testing "the Table is found while the user can read the Database"
            (is (=? {:id table-id}
                    (apply mt/user-http-request :crowberto :get 200 "table/by-name" params))))
          (testing "and not while it is the audit Database and the audit app is off"
            (with-redefs [audit/audit-db-id db-id]
              (is (= "Not found."
                     (mt/user-http-request :crowberto :get 404 "database/by-name" :db "by-name hidden database")
                     (apply mt/user-http-request :crowberto :get 404 "table/by-name" params)
                     (apply mt/user-http-request :crowberto :put 404 "table/by-name" {:description "No"} params)))
              (is (nil? (t2/select-one-fn :description :model/Table :id table-id))))))))))

(deftest table-by-name-query-params-test
  (testing "GET /api/table/by-name passes the query params of GET /api/table/:id on"
    (let [{table-schema :schema table-name :name} (t2/select-one :model/Table :id (mt/id :venues))]
      (is (= (mt/user-http-request :crowberto :get 200 (str "table/" (mt/id :venues))
                                   :include_editable_data_model true)
             (mt/user-http-request :crowberto :get 200 "table/by-name"
                                   :db (:name (mt/db)) :schema table-schema :table table-name
                                   :include_editable_data_model true)))
      (testing "for a user who may read the Table but not edit its metadata"
        (is (= (mt/user-http-request :rasta :get 403 (str "table/" (mt/id :venues)) :include_editable_data_model true)
               (mt/user-http-request :rasta :get 403 "table/by-name"
                                     :db (:name (mt/db)) :schema table-schema :table table-name
                                     :include_editable_data_model true)))))))

(deftest table-by-name-unreadable-test
  (let [{table-schema :schema table-name :name} (t2/select-one :model/Table :id (mt/id :venues))
        params                                  [:db (:name (mt/db)) :schema table-schema :table table-name]]
    (testing "a Table the user cannot read is a 404 by name, as an unknown one is, so a name reveals nothing"
      (mt/with-no-data-perms-for-all-users!
        (is (= "Not found." (apply mt/user-http-request :rasta :get 404 "table/by-name" params)))
        (is (= "Not found." (apply mt/user-http-request :rasta :put 404 "table/by-name" {:description "No"} params)))))
    (testing "a Table the user can read but not edit is a 403, as by id"
      (apply mt/user-http-request :rasta :put 403 "table/by-name" {:description "No"} params))))

(deftest table-by-name-empty-schema-test
  (testing "a missing or empty schema param names the Table with no schema or an empty one, which are never both there"
    (mt/with-temp [:model/Database {db-id :id}    {:name "by-name empty schema" :engine :h2 :details {}}
                   :model/Table    {empty-id :id} {:db_id db-id :schema "" :name "T"}]
      (is (=? {:id empty-id}
              (mt/user-http-request :crowberto :get 200 "table/by-name"
                                    :db "by-name empty schema" :schema "" :table "T")))
      (is (=? {:id empty-id}
              (mt/user-http-request :crowberto :get 200 "table/by-name" :db "by-name empty schema" :table "T"))))))

(deftest table-by-name-whitespace-schema-test
  (testing "a schema of whitespace names the Table with that schema, not the one with no schema, as in serialization"
    ;; a Database for each Table: the unique key of a MySQL app DB takes no schema and a schema of whitespace as one
    (mt/with-temp [:model/Database {schemaless-db :id} {:name "by-name schemaless" :engine :h2 :details {}}
                   :model/Database {whitespace-db :id} {:name "by-name whitespace schema" :engine :h2 :details {}}
                   :model/Table    {schemaless :id}    {:db_id schemaless-db :schema nil :name "T"}
                   :model/Table    {whitespace :id}    {:db_id whitespace-db :schema " " :name "T"}
                   :model/Field    {field-id :id}      {:table_id whitespace :name "F" :base_type :type/Integer}]
      (is (=? {:id whitespace}
              (mt/user-http-request :crowberto :get 200 "table/by-name"
                                    :db "by-name whitespace schema" :schema " " :table "T")))
      (is (=? {:id schemaless}
              (mt/user-http-request :crowberto :get 200 "table/by-name" :db "by-name schemaless" :table "T")))
      (is (=? {:id field-id}
              (mt/user-http-request :crowberto :get 200 "field/by-name" :db "by-name whitespace schema" :schema " "
                                    :table "T" :field "F")))
      (testing "and neither Table has the other's name"
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "table/by-name" :db "by-name whitespace schema" :table "T")))
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "table/by-name"
                                     :db "by-name schemaless" :schema " " :table "T")))
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 "field/by-name"
                                     :db "by-name whitespace schema" :table "T" :field "F"))))
      (testing "and a PUT changes that Table"
        (is (=? {:id whitespace}
                (mt/user-http-request :crowberto :put 200 "table/by-name" {:description "Whitespace"}
                                      :db "by-name whitespace schema" :schema " " :table "T")))
        (is (= {schemaless nil, whitespace "Whitespace"}
               (t2/select-pk->fn :description :model/Table :id [:in [schemaless whitespace]])))))))

(defn- insert-fk-star!
  "Inserts a Database with a center Table and `n` other Tables, each other Table with an FK Field to the center's PK
  and the center with an FK Field to each other Table's PK, gives All Users nothing on it and the group with
  `group-id` full query access, and returns `{:db-id :center-id :pk-id}`."
  [n group-id]
  (let [db-id    (first (t2/insert-returning-pks! :model/Database
                                                  [(merge (mt/with-temp-defaults :model/Database)
                                                          {:engine :h2 :details {:db "mem:statement-count-test"}})]))
        table!   (fn [] (first (t2/insert-returning-pks! :model/Table [(merge (mt/with-temp-defaults :model/Table)
                                                                              {:db_id db-id :active true})])))
        pk!      (fn [table-id] (first (t2/insert-returning-pks! :model/Field
                                                                 [(merge (mt/with-temp-defaults :model/Field)
                                                                         {:table_id table-id :name "ID"
                                                                          :semantic_type :type/PK})])))
        fk!      (fn [table-id target-id name]
                   (t2/insert! :model/Field (merge (mt/with-temp-defaults :model/Field)
                                                   {:table_id table-id :name name :semantic_type :type/FK
                                                    :fk_target_field_id target-id})))
        center   (table!)
        pk-id    (pk! center)]
    (doseq [i (range n)]
      (let [other    (table!)
            other-pk (pk! other)]
        (fk! other pk-id "CENTER_ID")
        (fk! center other-pk (str "OTHER_" i))))
    (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :blocked)
    (data-perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :no)
    (data-perms/set-database-permission! group-id db-id :perms/view-data :unrestricted)
    (data-perms/set-database-permission! group-id db-id :perms/create-queries :query-builder)
    {:db-id db-id :center-id center :pk-id pk-id}))

(defn- request-statement-count
  "The number of statements the request `args` of rasta costs."
  [& args]
  (t2/with-call-count [call-count]
    (apply mt/user-http-request :rasta args)
    (call-count)))

(deftest fks-statement-count-test
  (testing "GET /api/table/:id/fks costs as many statements for 8 FKs as for 2, and loads each destination with its Table"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (let [counts (fn [n]
                       (let [{:keys [center-id pk-id]} (insert-fk-star! n group-id)
                             path                      (format "table/%d/fks" center-id)
                             fks                       (mt/user-http-request :rasta :get 200 path)]
                         (is (= n (count fks)))
                         (is (every? #(and (= pk-id (get-in % [:destination :id]))
                                           (= center-id (get-in % [:destination :table :id])))
                                     fks))
                         (request-statement-count :get 200 path)))]
          (is (= (counts 2) (counts 8))))))))

(deftest related-statement-count-test
  (testing "GET /api/table/:id/related costs as many statements for 28 linked Tables as for 14"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (let [counts (fn [n]
                       (let [{:keys [center-id]} (insert-fk-star! n group-id)
                             path                (format "table/%d/related" center-id)
                             related             (mt/user-http-request :rasta :get 200 path)]
                         (is (= (min n 5) (count (:linked-from related)) (count (:linking-to related))))
                         (request-statement-count :get 200 path)))]
          (is (= (counts 14) (counts 28))))))))

(deftest ^:synchronized table-list-statement-count-test
  (testing "GET /api/table costs as many statements for Tables in 6 Databases as in 2"
    (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
      (mt/with-model-cleanup [:model/Database]
        (dotimes [_ 2] (insert-fk-star! 0 group-id))
        (mt/user-http-request :rasta :get 200 "table")
        (let [small (request-statement-count :get 200 "table")]
          (dotimes [_ 4] (insert-fk-star! 0 group-id))
          (is (= small (request-statement-count :get 200 "table"))))))))

(deftest ^:mb/driver-tests update-table-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id :display_name "Main name" :description "Main description"}]
          (let [opts (worktree.tu/worktree-request-options worktree-id)
                path (str "table/" table-id)]
            (testing "worktree edit is what worktree reads"
              (is (=? {:display_name "Worktree name" :description "Worktree description"}
                      (mt/user-http-request :crowberto :put 200 path opts
                                            {:display_name "Worktree name" :description "Worktree description"})))
              (is (=? {:display_name "Worktree name" :description "Worktree description"}
                      (mt/user-http-request :crowberto :get 200 path opts))))
            (testing "main app keeps its Table as it was"
              (is (=? {:display_name "Main name" :description "Main description"}
                      (mt/user-http-request :crowberto :get 200 path)))
              (is (= "Main name" (user-table-fn :display_name table-id))))))))))

(def ^:private past-30-days
  {:type "filter" :operator "time-interval" :args [-30 "day"]})

(defn- segment-definition
  "A Segment definition on the Table with `table-id` of the Database with `db-id`."
  [db-id table-id]
  (let [mp (lib-be/application-database-metadata-provider db-id)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/= 1 1)))))

(deftest required-filter-update-test
  (mt/with-temp [:model/Table   {table-id :id}   {:db_id (mt/id)}
                 :model/Field   {date-id :id}    {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime}
                 :model/Field   {other-date :id} {:table_id table-id :base_type :type/Date :effective_type :type/Date}
                 :model/Segment {segment-id :id} {:definition (segment-definition (mt/id) table-id)}]
    (let [path (str "table/" table-id)
          put! #(mt/user-http-request :crowberto :put 200 path %)]
      (testing "PUT sets the required field, its default and the default segment, and returns them"
        (is (=? {:required_filter_field_id date-id
                 :required_filter_default  past-30-days
                 :required_filter_set_at   some?
                 :default_segment_id       segment-id}
                (put! {:required_filter_field_id date-id
                       :required_filter_default  past-30-days
                       :default_segment_id       segment-id}))))
      (testing "GET and the query metadata return them"
        (doseq [path [path (str path "/query_metadata")]]
          (is (=? {:required_filter_field_id date-id
                   :required_filter_default  past-30-days
                   :required_filter_set_at   some?
                   :default_segment_id       segment-id}
                  (mt/user-http-request :crowberto :get 200 path)))))
      (let [set-at (user-table-fn :required_filter_set_at table-id)]
        (testing "a change of the default alone leaves the time the field was set"
          (put! {:required_filter_default {:type "filter" :operator "time-interval" :args [-7 "week"]}})
          (put! {:required_filter_field_id date-id})
          (is (= set-at (user-table-fn :required_filter_set_at table-id))))
        (testing "a change of the field moves the time"
          (is (=? {:required_filter_field_id other-date
                   :required_filter_default  {:type "filter" :operator "time-interval" :args [-7 "week"]}}
                  (put! {:required_filter_field_id other-date})))
          (is (not= set-at (user-table-fn :required_filter_set_at table-id)))))
      (testing "a default takes the offset and include-current parts of a relative date"
        (doseq [default [{:type "filter" :operator "time-interval" :args [-30 "day"] :options {:include-current true}}
                         {:type "filter" :operator "relative-time-interval" :args [-30 "day" -7 "day"]}]]
          (is (=? {:required_filter_default default}
                  (put! {:required_filter_default default})))))
      (testing "the client cannot set the time"
        (let [set-at (user-table-fn :required_filter_set_at table-id)]
          (put! {:required_filter_set_at "2020-01-01T00:00:00Z"})
          (is (= set-at (user-table-fn :required_filter_set_at table-id)))))
      (testing "an archived default segment is left out of the responses and kept in the settings"
        (t2/update! :model/Segment :id segment-id {:archived true})
        (doseq [path [path (str path "/query_metadata")]]
          (is (=? {:default_segment_id nil}
                  (mt/user-http-request :crowberto :get 200 path))))
        (is (= segment-id (t2/select-one-fn :default_segment_id :model/TableUserSettings :table_id table-id)))
        (t2/update! :model/Segment :id segment-id {:archived false})
        (is (=? {:default_segment_id segment-id}
                (mt/user-http-request :crowberto :get 200 path))))
      (testing "null clears the default segment"
        (is (=? {:default_segment_id nil} (put! {:default_segment_id nil}))))
      (testing "null clears the required field, its default and the time"
        (is (=? {:required_filter_field_id nil
                 :required_filter_default  nil
                 :required_filter_set_at   nil}
                (put! {:required_filter_field_id nil})))))))

(deftest default-segment-moved-to-another-table-test
  (testing "a Table whose default segment moves to another Table has no default segment, and new queries on it run"
    (mt/with-temp [:model/Segment {segment-id :id} {:definition (segment-definition (mt/id) (mt/id :orders))}]
      (mt/with-temp [:model/TableUserSettings _ {:table_id           (mt/id :orders)
                                                 :default_segment_id segment-id}]
        (let [path              (str "table/" (mt/id :orders))
              default-segment   #(:default_segment_id (mt/user-http-request :crowberto :get 200 path))
              people            (lib/query (mt/metadata-provider)
                                           (lib.metadata/table (mt/metadata-provider) (mt/id :people)))
              people-definition (lib/filter people (lib/> (lib.metadata/field people (mt/id :people :id)) 1))]
          (is (= segment-id (default-segment)))
          (mt/user-http-request :crowberto :put 200 (str "segment/" segment-id)
                                {:definition       people-definition
                                 :revision_message "moved to People"})
          (is (nil? (default-segment)))
          (is (=? {:status "completed"}
                  (mt/user-http-request :crowberto :get 202 (str path "/data")))))))))

(deftest required-filter-update-rejects-test
  (mt/with-temp [:model/Table   {table-id :id}     {:db_id (mt/id)}
                 :model/Table   {other-table :id}  {:db_id (mt/id)}
                 :model/Field   {date-id :id}      {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime}
                 :model/Field   {text-id :id}      {:table_id table-id :base_type :type/Text :effective_type :type/Text}
                 :model/Field   {num-id :id}       {:table_id table-id :base_type :type/Integer :effective_type :type/Integer}
                 :model/Field   {bool-id :id}      {:table_id table-id :base_type :type/Boolean :effective_type :type/Boolean}
                 :model/Field   {time-id :id}      {:table_id table-id :base_type :type/Time :effective_type :type/Time}
                 :model/Field   {unix-id :id}      {:table_id          table-id
                                                    :base_type         :type/Integer
                                                    :effective_type    :type/DateTime
                                                    :coercion_strategy :Coercion/UNIXSeconds->DateTime}
                 :model/Field   {inactive-id :id}  {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime
                                                    :active false}
                 :model/Field   {sensitive-id :id} {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime
                                                    :visibility_type :sensitive}
                 :model/Field   {retired-id :id}   {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime
                                                    :visibility_type :retired}
                 :model/Field   {foreign-id :id}   {:table_id other-table :base_type :type/DateTime :effective_type :type/DateTime}
                 :model/Segment {foreign-seg :id}  {:definition (segment-definition (mt/id) other-table)}
                 :model/Segment {archived-seg :id} {:definition (segment-definition (mt/id) table-id) :archived true}]
    (let [path (str "table/" table-id)]
      (doseq [[desc body] [["an inactive field"          {:required_filter_field_id inactive-id}]
                           ["a sensitive field"          {:required_filter_field_id sensitive-id}]
                           ["a retired field"            {:required_filter_field_id retired-id}]
                           ["a field of another table"   {:required_filter_field_id foreign-id}]
                           ["a field that does not exist" {:required_filter_field_id Integer/MAX_VALUE}]
                           ["a segment of another table" {:default_segment_id foreign-seg}]
                           ["an archived segment"        {:default_segment_id archived-seg}]
                           ["the removed legacy relative-date shape"
                            {:required_filter_field_id date-id :required_filter_default {:type "relative-date" :value -30 :unit "day"}}]
                           ["a default of an unknown type"
                            {:required_filter_field_id date-id :required_filter_default {:type "user-attribute" :value "org"}}]
                           ["a time field with date literal"
                            {:required_filter_field_id time-id :required_filter_default {:type "filter" :operator ">" :args ["2026-12-21"]}}]
                           ["a boolean field with !="
                            {:required_filter_field_id bool-id :required_filter_default {:type "filter" :operator "!=" :args [true]}}]
                           ["a default with an unknown operator"
                            {:required_filter_field_id date-id :required_filter_default {:type "filter" :operator "and" :args []}}]
                           ["a time-interval default without a unit"
                            {:required_filter_field_id date-id :required_filter_default {:type "filter" :operator "time-interval" :args [-30]}}]
                           ["a time-interval default with an unknown unit"
                            {:required_filter_field_id date-id :required_filter_default {:type "filter" :operator "time-interval" :args [-30 "fortnight"]}}]
                           ["a relative-time-interval default with wrong arg count"
                            {:required_filter_field_id date-id
                             :required_filter_default  {:type "filter" :operator "relative-time-interval" :args [-30 "day" -7]}}]
                           ["a relative date default on a text field"
                            {:required_filter_field_id text-id :required_filter_default past-30-days}]
                           ["a relative date default on a time field"
                            {:required_filter_field_id time-id :required_filter_default past-30-days}]
                           ["a string-only operator on a numeric field"
                            {:required_filter_field_id num-id
                             :required_filter_default  {:type "filter" :operator "contains" :args ["foo"]}}]
                           ["a numeric comparison with string args on a numeric field"
                            {:required_filter_field_id num-id
                             :required_filter_default  {:type "filter" :operator ">" :args ["abc"]}}]
                           ["a boolean field with non-boolean equality args"
                            {:required_filter_field_id bool-id
                             :required_filter_default  {:type "filter" :operator "=" :args ["true"]}}]
                           ["a relative-time-interval with include-current"
                            {:required_filter_field_id date-id
                             :required_filter_default  {:type "filter" :operator "relative-time-interval"
                                                        :args [-30 "day" -7 "day"] :options {:include-current true}}}]
                           ["an equality filter with case-sensitive option"
                            {:required_filter_field_id text-id
                             :required_filter_default  {:type "filter" :operator "=" :args ["US"] :options {:case-sensitive false}}}]
                           ["a default without a required field" {:required_filter_default past-30-days}]]]
        (testing (str "PUT rejects " desc)
          (let [resp (mt/user-http-request :crowberto :put 400 path body)]
            (is (or (string? resp) (map? resp))))
          (is (=? {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil}
                  (t2/select-one :model/Table :id table-id)))
          (is (nil? (t2/select-one-fn :default_segment_id :model/TableUserSettings :table_id table-id)))))
      (testing "PUT accepts filter defaults matching text, numeric, boolean, and time fields"
        (doseq [[field-id default]
                [[text-id {:type "filter" :operator "contains" :args ["vip"] :options {:case-sensitive false}}]
                 [num-id  {:type "filter" :operator "between" :args [10 50]}]
                 [bool-id {:type "filter" :operator "=" :args [true]}]
                 [time-id {:type "filter" :operator ">" :args ["09:00"]}]]]
          (is (=? {:required_filter_field_id field-id :required_filter_default default}
                  (mt/user-http-request :crowberto :put 200 path {:required_filter_field_id field-id
                                                                  :required_filter_default  default})))))
      (testing "PUT matches a default by the effective type of the field"
        (is (=? {:required_filter_field_id unix-id :required_filter_default past-30-days}
                (mt/user-http-request :crowberto :put 200 path {:required_filter_field_id unix-id
                                                                :required_filter_default  past-30-days}))))
      (testing "PUT rejects a change of the field that the stored default does not fit"
        (mt/user-http-request :crowberto :put 400 path {:required_filter_field_id text-id})
        (is (= unix-id (user-table-fn :required_filter_field_id table-id))))
      (testing "PUT rejects a default with a cleared field"
        (mt/user-http-request :crowberto :put 400 path {:required_filter_field_id nil
                                                        :required_filter_default  past-30-days})
        (is (= unix-id (user-table-fn :required_filter_field_id table-id)))))))

(deftest required-filter-default-redacted-for-sensitive-and-inactive-fields-test
  (mt/with-temp [:model/Table {table-id :id}       {:db_id (mt/id)}
                 :model/Field {pk-id :id}          {:table_id table-id :base_type :type/Integer :semantic_type :type/PK}
                 :model/Field {text-id :id}        {:table_id table-id :base_type :type/Text :effective_type :type/Text}
                 :model/Table {other-table-id :id} {:db_id (mt/id)}
                 :model/Field {_fk-id :id}         {:table_id           other-table-id
                                                    :base_type          :type/Integer
                                                    :semantic_type      :type/FK
                                                    :fk_target_field_id pk-id}]
    (let [secret-default {:type "filter" :operator "=" :args ["VIP-secret-account-123"]}
          table-path     (str "table/" table-id)
          qm-path        (str table-path "/query_metadata")
          fks-path       (str table-path "/fks")
          related-path   (str "table/" other-table-id "/related")
          db-meta-path   (str "database/" (mt/id) "/metadata")]
      (mt/user-http-request :crowberto :put 200 table-path {:required_filter_field_id text-id
                                                            :required_filter_default  secret-default})
      (doseq [[label field-update] [["sensitive" {:visibility_type :sensitive}]
                                    ["inactive"  {:active false :visibility_type :normal}]]]
        (t2/update! :model/Field :id text-id field-update)
        (testing (str "when the required field becomes " label ", non-admins never receive the literal default")
          (is (nil? (:required_filter_default (mt/user-http-request :rasta :get 200 table-path))))
          (is (nil? (:required_filter_default (mt/user-http-request :rasta :get 200 qm-path))))
          (let [db-table (some #(when (= table-id (:id %)) %)
                               (:tables (mt/user-http-request :rasta :get 200 db-meta-path)))]
            (is (nil? (:required_filter_default db-table))))
          (let [fks (mt/user-http-request :rasta :get 200 fks-path)]
            (is (seq fks))
            (is (every? #(nil? (get-in % [:destination :table :required_filter_default])) fks)))
          (let [related       (mt/user-http-request :rasta :get 200 related-path)
                related-table (some #(when (= table-id (:id %)) %) (:linking-to related))]
            (is (some? related-table))
            (is (nil? (:required_filter_default related-table)))))
        (testing (str "when the required field becomes " label ", admins still see the stored default")
          (is (= secret-default (:required_filter_default (mt/user-http-request :crowberto :get 200 table-path))))
          (is (= secret-default (:required_filter_default (mt/user-http-request :crowberto :get 200 qm-path))))
          (let [fks (mt/user-http-request :crowberto :get 200 fks-path)]
            (is (every? #(= secret-default (get-in % [:destination :table :required_filter_default])) fks)))
          (let [related       (mt/user-http-request :crowberto :get 200 related-path)
                related-table (some #(when (= table-id (:id %)) %) (:linking-to related))]
            (is (= secret-default (:required_filter_default related-table)))))))))

(deftest required-filter-update-after-field-deleted-test
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id)}
                 :model/Field {date-id :id}  {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime}
                 :model/Field {text-id :id}  {:table_id table-id :base_type :type/Text :effective_type :type/Text}]
    (let [path (str "table/" table-id)]
      (mt/user-http-request :crowberto :put 200 path {:required_filter_field_id date-id
                                                      :required_filter_default  past-30-days})
      ;; a delete that bypasses the Field write function, as in another remote sync worktree, where ON DELETE SET NULL
      ;; clears only the required field
      (t2/delete! :model/Field :id date-id)
      (is (=? {:required_filter_field_id nil :required_filter_default past-30-days}
              (t2/select-one :model/Table :id table-id)))
      (testing "a Table whose required field is gone takes no default without a field"
        (mt/user-http-request :crowberto :put 400 path {:required_filter_default past-30-days}))
      (testing "a new required field does not take the default of the field that is gone"
        (is (=? {:required_filter_field_id text-id
                 :required_filter_default  nil
                 :required_filter_set_at   some?}
                (mt/user-http-request :crowberto :put 200 path {:required_filter_field_id text-id})))))))

(deftest required-filter-update-permissions-test
  (mt/with-temp [:model/Table {table-id :id} {}
                 :model/Field {date-id :id}  {:table_id table-id :base_type :type/DateTime}]
    (testing "a user who cannot write the Table gets a 403"
      (mt/user-http-request :rasta :put 403 (str "table/" table-id) {:required_filter_field_id date-id})
      (is (nil? (user-table-fn :required_filter_field_id table-id))))))

(deftest required-filter-not-in-bulk-update-test
  (mt/with-temp [:model/Table {table-id :id} {}
                 :model/Field {date-id :id}  {:table_id table-id :base_type :type/DateTime}]
    (testing "the bulk update does not set the required field"
      (mt/user-http-request :crowberto :put 200 "table" {:ids [table-id] :required_filter_field_id date-id})
      (is (nil? (user-table-fn :required_filter_field_id table-id))))))

(deftest required-filter-update-audit-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Table   {table-id :id :as table} {:db_id (mt/id)}
                   :model/Field   {date-id :id}            {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime}
                   :model/Segment {segment-id :id}         {:definition (segment-definition (mt/id) table-id)}]
      (mt/with-model-cleanup [:model/AuditLog]
        (let [path    (str "table/" table-id)
              entries #(t2/count :model/AuditLog :topic "table-filter-settings-update" :model_id table-id)]
          (doseq [[desc body] [["sets the rule"         {:required_filter_field_id date-id
                                                         :required_filter_default  past-30-days
                                                         :default_segment_id       segment-id}]
                               ["changes the default"   {:required_filter_default {:type "filter" :operator "time-interval" :args [-7 "day"]}}]
                               ["clears the segment"    {:default_segment_id nil}]
                               ["clears the rule, its last setting" {:required_filter_field_id nil}]]]
            (testing (str "the audit log records a Table update that " desc)
              (let [before (entries)]
                (mt/user-http-request :crowberto :put 200 path body)
                (is (= (inc before) (entries)))
                (is (=? {:topic    :table-filter-settings-update
                         :user_id  (mt/user->id :crowberto)
                         :model    "Table"
                         :model_id table-id
                         :details  {:id table-id :name (:name table) :db_id (mt/id)}}
                        (mt/latest-audit-log-entry :table-filter-settings-update table-id))))))
          (testing "an update of other columns records no such row"
            (let [before (entries)]
              (mt/user-http-request :crowberto :put 200 path {:description "New description"})
              (is (= before (entries))))))))))

(deftest ^:mb/driver-tests required-filter-update-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id}
                       :model/Field    {date-id :id}  {:table_id table-id :base_type :type/DateTime :effective_type :type/DateTime}]
          ;; a worktree has Segments of its own, and its default segment is one of them
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Segment {segment-id :id} {:definition (segment-definition db-id table-id)}]
              (let [opts (worktree.tu/worktree-request-options worktree-id)
                    path (str "table/" table-id)
                    rule {:required_filter_field_id date-id
                          :required_filter_default  past-30-days
                          :default_segment_id       segment-id}]
                (testing "a worktree reads the rule it sets"
                  (is (=? (assoc rule :required_filter_set_at some?)
                          (mt/user-http-request :crowberto :put 200 path opts rule)))
                  (is (=? (assoc rule :required_filter_set_at some?)
                          (mt/user-http-request :crowberto :get 200 path opts))))
                (testing "a worktree refuses a Segment of the main app"
                  (mdb/with-default-worktree-scope
                    (mt/with-temp [:model/Segment {main-segment :id} {:definition (segment-definition db-id table-id)}]
                      (mt/user-http-request :crowberto :put 400 path opts {:default_segment_id main-segment}))))
                (testing "the main app's Table has no rule"
                  (is (=? {:required_filter_field_id nil :required_filter_default nil :default_segment_id nil}
                          (mt/user-http-request :crowberto :get 200 path))))))))))))

(deftest ^:mb/driver-tests required-filter-clear-in-worktree-test
  (when config/ee-available?
    (mt/test-driver :h2
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-additional-premium-features #{:audit-app}
          (mt/with-temp [:model/Database {db-id :id}      {}
                         :model/Table    {table-id :id}   {:db_id db-id}
                         :model/Field    {date-id :id}    {:table_id       table-id :base_type :type/DateTime
                                                           :effective_type :type/DateTime}
                         :model/Field    {other-date :id} {:table_id       table-id :base_type :type/DateTime
                                                           :effective_type :type/DateTime}]
            (mt/with-model-cleanup [:model/AuditLog]
              (let [opts            (worktree.tu/worktree-request-options worktree-id)
                    path            (str "table/" table-id)
                    rule-keys       [:required_filter_field_id :required_filter_default :required_filter_set_at]
                    get-in-worktree #(mt/user-http-request :crowberto :get 200 path opts)
                    get-main        #(mt/user-http-request :crowberto :get 200 path)
                    past-7-days     {:type "filter" :operator "time-interval" :args [-7 "day"]}]
                (testing "a worktree that clears a rule it does not have keeps following the main app"
                  (mt/user-http-request :crowberto :put 200 path opts {:required_filter_field_id nil})
                  (mt/user-http-request :crowberto :put 200 path {:required_filter_field_id date-id
                                                                  :required_filter_default  past-30-days})
                  (is (= (select-keys (get-main) rule-keys) (select-keys (get-in-worktree) rule-keys))))
                (let [main (select-keys (get-main) rule-keys)]
                  (testing "a worktree that changes only the default keeps the field and the time it inherits"
                    (mt/user-http-request :crowberto :put 200 path opts {:required_filter_default past-7-days})
                    (is (= (assoc main :required_filter_default past-7-days)
                           (select-keys (get-in-worktree) rule-keys))))
                  (testing "a worktree that changes the field keeps its default and moves the time"
                    (mt/user-http-request :crowberto :put 200 path opts {:required_filter_field_id other-date})
                    (let [worktree-rule (get-in-worktree)]
                      (is (=? {:required_filter_field_id other-date :required_filter_default past-7-days}
                              worktree-rule))
                      (is (not= (:required_filter_set_at main) (:required_filter_set_at worktree-rule)))))
                  (testing "a worktree that clears only the default keeps its field"
                    (mt/user-http-request :crowberto :put 200 path opts {:required_filter_default nil})
                    (is (=? {:required_filter_field_id other-date :required_filter_default nil} (get-in-worktree))))
                  (testing "a worktree that clears the field clears its rule, and the main app keeps its rule"
                    (mt/user-http-request :crowberto :put 200 path opts {:required_filter_field_id nil})
                    (is (= {:required_filter_field_id nil :required_filter_default nil :required_filter_set_at nil}
                           (select-keys (get-in-worktree) rule-keys)))
                    (is (= main (select-keys (get-main) rule-keys))))
                  (testing "a worktree that clears an inherited rule records it"
                    (mdb/with-worktree-scope worktree-id
                      (t2/delete! :model/TableUserSettings :table_id table-id))
                    (is (= main (select-keys (get-in-worktree) rule-keys)))
                    (let [entries #(mdb/with-worktree-scope worktree-id
                                     (t2/count :model/AuditLog
                                               :topic "table-filter-settings-update" :model_id table-id))
                          before  (entries)]
                      (mt/user-http-request :crowberto :put 200 path opts {:required_filter_field_id nil})
                      (is (nil? (:required_filter_field_id (get-in-worktree))))
                      (is (= (inc before) (entries))))))))))))))
