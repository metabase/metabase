(ns metabase.warehouses-rest.catalog-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.bigquery-cloud-sdk :as bigquery]
   [metabase.driver.clickhouse-introspection :as clickhouse]
   [metabase.driver.databricks :as databricks]
   [metabase.driver.motherduck :as motherduck]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.redshift :as redshift]
   [metabase.driver.snowflake :as snowflake]
   [metabase.driver.sqlserver :as sqlserver]
   [metabase.driver.sync :as driver.s]
   [metabase.sync.analyze.fingerprint :as fingerprint]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.embedded-postgres.core :as emb-pg]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouses-rest.api :as warehouses-rest.api]
   [toucan2.core :as t2])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- create-temp-h2-warehouse!
  "Create a fresh file-backed H2 warehouse with tables, a view, PK/UK/FK/CHECK constraints, comments, and an index.
  Returns `{:dir Path, :db-details {:db String}}`."
  []
  (let [dir     (Files/createTempDirectory "mb-catalog-stage1a-" (into-array FileAttribute []))
        db-base (.getAbsolutePath (io/file (.toFile dir) "warehouse"))
        h2-url  (str "jdbc:h2:file:" db-base ";USER=GUEST;PASSWORD=guest")
        spec    {:classname   "org.h2.Driver"
                 :subprotocol "h2"
                 :subname     (str "file:" db-base ";USER=GUEST;PASSWORD=guest")}]
    (doseq [sql ["CREATE TABLE CUSTOMERS (
                    ID BIGINT PRIMARY KEY,
                    EMAIL VARCHAR(255) NOT NULL UNIQUE,
                    TIER VARCHAR(32) NOT NULL,
                    CONSTRAINT CHK_CUSTOMER_TIER CHECK (TIER IN ('free', 'pro', 'enterprise'))
                  )"
                 "COMMENT ON TABLE CUSTOMERS IS 'Registered customer accounts'"
                 "COMMENT ON COLUMN CUSTOMERS.TIER IS 'Subscription plan tier'"
                 "CREATE INDEX IDX_CUSTOMERS_TIER ON CUSTOMERS (TIER)"
                 "INSERT INTO CUSTOMERS (ID, EMAIL, TIER) VALUES
                    (1, 'ada@example.com', 'pro'),
                    (2, 'grace@example.com', 'enterprise'),
                    (3, 'linus@example.com', 'free')"
                 "CREATE TABLE ORDERS (
                    ID BIGINT PRIMARY KEY,
                    CUSTOMER_ID BIGINT NOT NULL,
                    AMOUNT DECIMAL(10, 2) NOT NULL,
                    PAYLOAD VARCHAR(1000),
                    CONSTRAINT FK_ORDERS_CUSTOMER FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID),
                    CONSTRAINT CHK_ORDERS_AMOUNT CHECK (AMOUNT >= 0)
                  )"
                 "INSERT INTO ORDERS (ID, CUSTOMER_ID, AMOUNT, PAYLOAD) VALUES
                    (10, 1, 120.50, '{\"currency\":\"USD\"}'),
                    (11, 2, 450.00, '{\"currency\":\"EUR\"}')"
                 "CREATE VIEW PRO_CUSTOMER_ORDERS AS
                    SELECT c.EMAIL, o.AMOUNT
                    FROM CUSTOMERS c
                    JOIN ORDERS o ON o.CUSTOMER_ID = c.ID
                    WHERE c.TIER <> 'free'"]]
      (jdbc/execute! spec [sql]))
    {:dir        dir
     :h2-url     h2-url
     :db-details {:db (str "file:" db-base ";USER=GUEST;PASSWORD=guest")}}))

(defn- delete-dir-quietly!
  [^java.nio.file.Path dir]
  (when dir
    (doseq [^File f (reverse (file-seq (.toFile dir)))]
      (.delete f))))

(deftest stage-1a-fast-sync-then-stage-1b-analyze-catalog-test
  (let [{:keys [dir db-details]} (create-temp-h2-warehouse!)]
    (try
      (let [fingerprint-calls (atom 0)]
        (mt/with-temp [:model/Database {db-id :id :as db} {:name         "Stage 1A Warehouse"
                                                           :engine       :h2
                                                           :details      db-details
                                                           :is_full_sync false}]
          (with-redefs [fingerprint/fingerprint-fields-for-db!
                        (let [orig fingerprint/fingerprint-fields-for-db!]
                          (fn [& args]
                            (swap! fingerprint-calls inc)
                            (apply orig args)))]
            (testing "Stage 1A sync with is_full_sync=false populates DDL, view SQL, constraints, and comments with 0 fingerprint queries"
              (mt/with-dynamic-fn-redefs [task/schedule-once!     (constantly nil)
                                          quick-task/submit-task! (fn [f] (f))]
                (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
              (is (= 0 @fingerprint-calls))
              ;; Add a nested child Field under ORDERS.PAYLOAD so nested field catalog export is verified alongside H2 sync
              (let [orders-table (t2/select-one :model/Table :db_id db-id :name "ORDERS")
                    payload-fld  (t2/select-one :model/Field :table_id (:id orders-table) :name "PAYLOAD")]
                (t2/insert! :model/Field {:table_id          (:id orders-table)
                                          :parent_id         (:id payload-fld)
                                          :name              "currency"
                                          :display_name      "Payload -> Currency"
                                          :nfc_path          ["PAYLOAD" "currency"]
                                          :database_type     "VARCHAR"
                                          :base_type         :type/Text
                                          :effective_type    :type/Text
                                          :position          4
                                          :database_position 3}))
              (let [catalog   (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))
                    by-name   (m/index-by :name (:tables catalog))
                    customers (get by-name "CUSTOMERS")
                    orders    (get by-name "ORDERS")
                    pro-view  (get by-name "PRO_CUSTOMER_ORDERS")]
                (is (=? {:id                  db-id
                         :name                "Stage 1A Warehouse"
                         :engine              "h2"
                         :initial_sync_status "complete"
                         :has_fingerprints    false}
                        catalog))
                (is (= ["CUSTOMERS" "ORDERS" "PRO_CUSTOMER_ORDERS"]
                       (mapv :name (:tables catalog))))
                ;; Table comments, table_type, constraints, and field metadata on CUSTOMERS
                (is (=? {:schema      "PUBLIC"
                         :name        "CUSTOMERS"
                         :table_type  "table"
                         :description "Registered customer accounts"}
                        customers))
                (let [c-types (group-by :constraint_type (:constraints customers))]
                  (is (=? [{:constraint_type "primary_key"
                            :columns         ["ID"]
                            :is_enforced     true}]
                          (get c-types "primary_key")))
                  (is (some #(= ["EMAIL"] (:columns %)) (get c-types "unique")))
                  (is (some #(and (:is_enforced %)
                                  (str/includes? (str/upper-case (or (:check_clause %) "")) "TIER"))
                            (get c-types "check"))))
                (let [tier-field (m/find-first #(= "TIER" (:name %)) (:fields customers))
                      id-field   (m/find-first #(= "ID" (:name %)) (:fields customers))]
                  (is (=? {:name                 "ID"
                           :database_is_pk       true
                           :database_is_nullable false
                           :fingerprint          nil}
                          id-field))
                  (is (=? {:name                 "TIER"
                           :description          "Subscription plan tier"
                           :base_type            "type/Text"
                           :database_is_nullable false
                           :fingerprint          nil}
                          tier-field)))
                ;; Foreign key constraint, resolved fk_target, and nested field on ORDERS
                (let [fk-constraints (filter #(= "foreign_key" (:constraint_type %)) (:constraints orders))
                      customer-fk    (m/find-first #(= "CUSTOMER_ID" (:name %)) (:fields orders))
                      nested-curr    (m/find-first #(= "currency" (:name %)) (:fields orders))
                      payload-fld    (m/find-first #(= "PAYLOAD" (:name %)) (:fields orders))]
                  (is (=? [{:constraint_type "foreign_key"
                            :columns         ["CUSTOMER_ID"]
                            :target_schema   "PUBLIC"
                            :target_table    "CUSTOMERS"
                            :target_columns  ["ID"]
                            :is_enforced     true}]
                          fk-constraints))
                  (is (=? {:fk_target {:table_id (:id customers)
                                       :schema   "PUBLIC"
                                       :table    "CUSTOMERS"
                                       :column   "ID"}}
                          customer-fk))
                  (is (=? {:name      "currency"
                           :parent_id (:id payload-fld)
                           :nfc_path  ["PAYLOAD" "currency"]
                           :base_type "type/Text"}
                          nested-curr)))
                ;; View definition on PRO_CUSTOMER_ORDERS
                (is (=? {:schema     "PUBLIC"
                         :name       "PRO_CUSTOMER_ORDERS"
                         :table_type "view"}
                        pro-view))
                (is (and (string? (:view_definition pro-view))
                         (str/includes? (str/upper-case (:view_definition pro-view)) "SELECT")))
                (is (= 0 @fingerprint-calls))))
            (testing "Inventory endpoint exposes Stage 1A table_type and pk_enforced"
              (let [inv      (mt/user-http-request :crowberto :get 200 (format "database/%d/inventory" db-id)
                                                   :include-structure true)
                    families (mapcat :families (get-in inv [:structure :schema_groups]))
                    cust-fam (m/find-first #(= "CUSTOMERS" (:template %)) families)
                    view-fam (m/find-first #(= "PRO_CUSTOMER_ORDERS" (:template %)) families)]
                (is (=? {:table_type "table"} cust-fam))
                (is (=? {:table_type "view"} view-fam))
                (is (=? {:name "ID", :pk true, :database_is_pk true, :pk_enforced true}
                        (m/find-first #(= "ID" (:name %)) (:columns cust-fam))))))
            (testing "Stage 1B POST /api/database/:id/analyze populates fingerprints, semantic types, and has_fingerprints=true"
              (binding [warehouses-rest.api/*analyze-async* false]
                (is (= {:status "ok"}
                       (mt/user-http-request :crowberto :post 200 (format "database/%d/analyze" db-id)))))
              (is (pos? @fingerprint-calls))
              ;; Seed cached FieldValues on TIER (<= 200 values) and EMAIL (> 200 values) to verify inline value cap
              (let [customers-tbl (t2/select-one :model/Table :db_id db-id :name "CUSTOMERS")
                    tier-id       (t2/select-one-pk :model/Field :table_id (:id customers-tbl) :name "TIER")
                    email-id      (t2/select-one-pk :model/Field :table_id (:id customers-tbl) :name "EMAIL")]
                (t2/delete! :model/FieldValues :field_id [:in [tier-id email-id]])
                (t2/insert! :model/FieldValues {:field_id tier-id
                                                :type     :full
                                                :values   ["enterprise" "free" "pro"]})
                (t2/insert! :model/FieldValues {:field_id email-id
                                                :type     :full
                                                :values   (mapv #(str "u" % "@example.com") (range 205))}))
              (let [catalog    (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))
                    customers  (m/find-first #(= "CUSTOMERS" (:name %)) (:tables catalog))
                    tier-field (m/find-first #(= "TIER" (:name %)) (:fields customers))
                    email-fld  (m/find-first #(= "EMAIL" (:name %)) (:fields customers))
                    no-vals    (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id)
                                                     :include-field-values false)]
                (is (true? (:has_fingerprints catalog)))
                (is (map? (:fingerprint tier-field)))
                (is (= 3 (get-in tier-field [:fingerprint :global :distinct-count])))
                (is (some? (:last_analyzed tier-field)))
                (is (= "type/Email" (:semantic_type email-fld)))
                (is (= ["enterprise" "free" "pro"] (:values tier-field)))
                (is (nil? (:values email-fld)))
                (is (every? #(nil? (:values %))
                            (mapcat :fields (:tables no-vals)))))))))
      (finally
        (delete-dir-quietly! dir)))))

(deftest catalog-permissions-and-visibility-test
  (mt/with-temp [:model/Database {db-id :id}       {:name "cat-perms"}
                 :model/Table    {visible-id :id}  {:db_id db-id, :schema "public", :name "visible", :table_type "table"}
                 :model/Table    {hidden-id :id}   {:db_id db-id, :schema "public", :name "hidden_tbl", :data_layer :hidden}
                 :model/Table    _                 {:db_id db-id, :schema "public", :name "inactive_tbl", :active false}
                 :model/Field    _                 {:table_id visible-id, :name "id", :base_type :type/Integer, :position 0}
                 :model/Field    {secret-id :id}   {:table_id visible-id, :name "secret_json", :base_type :type/JSON
                                                    :position 1, :visibility_type :sensitive}
                 :model/Field    _                 {:table_id visible-id, :parent_id secret-id, :name "nested_token"
                                                    :nfc_path ["secret_json" "nested_token"], :base_type :type/Text
                                                    :position 2}
                 :model/Field    _                 {:table_id hidden-id, :name "id", :base_type :type/Integer, :position 0}]
    (testing "hidden and inactive tables, sensitive fields, and nested children of sensitive fields are excluded"
      (let [cat (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))]
        (is (= ["visible"] (mapv :name (:tables cat))))
        (is (= ["id"] (mapv :name (:fields (first (:tables cat))))))))
    (testing "include-hidden=true includes hidden tables while still omitting inactive tables"
      (let [cat (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id) :include-hidden true)]
        (is (= ["hidden_tbl" "visible"] (mapv :name (:tables cat))))))
    (testing "a user without permissions receives 403"
      (mt/with-no-data-perms-for-all-users!
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 (format "database/%d/catalog" db-id))))))))

(deftest postgres-stage-1a-and-1b-catalog-test
  (emb-pg/with-system [sys {::emb-pg/db-server {::emb-pg/port 0}}]
    (let [{::emb-pg/keys [port jdbc-url]} (::emb-pg/db-server sys)
          fingerprint-calls               (atom 0)]
      (doseq [sql ["CREATE SCHEMA shop"
                   "CREATE TABLE shop.tenants (
                      id BIGINT PRIMARY KEY,
                      slug TEXT NOT NULL UNIQUE,
                      plan TEXT NOT NULL CONSTRAINT chk_tenant_plan CHECK (plan IN ('starter', 'growth', 'enterprise'))
                    )"
                   "COMMENT ON TABLE shop.tenants IS 'SaaS tenant accounts'"
                   "COMMENT ON COLUMN shop.tenants.plan IS 'Active billing tier'"
                   "INSERT INTO shop.tenants (id, slug, plan) VALUES
                      (1, 'acme', 'growth'),
                      (2, 'globex', 'enterprise')"
                   "CREATE TABLE shop.invoices (
                      tenant_id BIGINT NOT NULL REFERENCES shop.tenants (id),
                      invoice_id BIGINT NOT NULL,
                      issued_on DATE NOT NULL,
                      total_cents BIGINT NOT NULL CONSTRAINT chk_total_nonneg CHECK (total_cents >= 0),
                      meta JSONB,
                      PRIMARY KEY (tenant_id, invoice_id, issued_on)
                    ) PARTITION BY RANGE (issued_on)"
                   "CREATE TABLE shop.invoices_2026 PARTITION OF shop.invoices
                      FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')"
                   "INSERT INTO shop.invoices (tenant_id, invoice_id, issued_on, total_cents, meta) VALUES
                      (1, 100, DATE '2026-06-01', 9900, '{\"currency\": \"USD\"}'::jsonb),
                      (2, 101, DATE '2026-06-02', 25000, '{\"currency\": \"EUR\"}'::jsonb)"
                   "CREATE VIEW shop.v_enterprise_invoices AS
                      SELECT t.slug, i.invoice_id, i.total_cents
                      FROM shop.tenants t
                      JOIN shop.invoices i ON i.tenant_id = t.id
                      WHERE t.plan = 'enterprise'"
                   "CREATE MATERIALIZED VIEW shop.mv_tenant_totals AS
                      SELECT tenant_id, SUM(total_cents) AS lifetime_cents
                      FROM shop.invoices
                      GROUP BY tenant_id"]]
        (jdbc/execute! {:connection-uri jdbc-url} [sql]))
      (mt/with-temp [:model/Database {db-id :id} {:name         "Postgres Stage 1A"
                                                  :engine       :postgres
                                                  :is_full_sync false
                                                  :details      {:host                  "localhost"
                                                                 :port                  port
                                                                 :dbname                "postgres"
                                                                 :user                  "postgres"
                                                                 :schema-filters-type   "inclusion"
                                                                 :schema-filters-patterns "shop"
                                                                 :json-unfolding        true}}]
        (with-redefs [fingerprint/fingerprint-fields-for-db!
                      (let [orig fingerprint/fingerprint-fields-for-db!]
                        (fn [& args]
                          (swap! fingerprint-calls inc)
                          (apply orig args)))]
          (testing "Stage 1A Postgres sync populates pg_views, pg_matviews, pg_total_relation_size, partition_by, pg_constraint, and JSONB nested fields with 0 fingerprint queries"
            (mt/with-dynamic-fn-redefs [task/schedule-once!     (constantly nil)
                                        quick-task/submit-task! (fn [f] (f))]
              (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
            (is (= 0 @fingerprint-calls))
            (let [cat      (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))
                  by-name  (m/index-by :name (:tables cat))
                  tenants  (get by-name "tenants")
                  invoices (get by-name "invoices")
                  v-ent    (get by-name "v_enterprise_invoices")
                  mv-tot   (get by-name "mv_tenant_totals")]
              (is (false? (:has_fingerprints cat)))
              (is (=? {:schema      "shop"
                       :table_type  "table"
                       :description "SaaS tenant accounts"}
                      tenants))
              (is (pos? (or (:estimated_bytes tenants) 0)))
              (is (=? {:schema       "shop"
                       :table_type   "table"
                       :partition_by "RANGE (issued_on)"}
                      invoices))
              ;; Composite PK, FK, and CHECK constraints on partitioned table
              (let [ctypes (group-by :constraint_type (:constraints invoices))]
                (is (=? [{:constraint_type "primary_key"
                          :columns         ["tenant_id" "invoice_id" "issued_on"]
                          :is_enforced     true}]
                        (get ctypes "primary_key")))
                (is (=? [{:constraint_type "foreign_key"
                          :columns         ["tenant_id"]
                          :target_schema   "shop"
                          :target_table    "tenants"
                          :target_columns  ["id"]
                          :is_enforced     true}]
                        (get ctypes "foreign_key")))
                (is (some #(str/includes? (or (:check_clause %) "") "total_cents")
                          (get ctypes "check"))))
              ;; Unfolded JSONB nested field (Postgres JSONB unfolding populates nfc_path with database_type "text")
              (let [meta-fld (m/find-first #(= "meta" (:name %)) (:fields invoices))
                    curr-fld (m/find-first #(= ["meta" "currency"] (:nfc_path %)) (:fields invoices))]
                (is (some? meta-fld))
                (is (=? {:nfc_path      ["meta" "currency"]
                         :database_type "text"
                         :base_type     "type/Text"}
                        curr-fld)))
              ;; Standard view and materialized view SQL definitions
              (is (= "view" (:table_type v-ent)))
              (is (str/includes? (str/lower-case (or (:view_definition v-ent) "")) "enterprise"))
              (is (= "materialized_view" (:table_type mv-tot)))
              (is (str/includes? (str/lower-case (or (:view_definition mv-tot) "")) "lifetime_cents"))))
          (testing "Stage 1B Postgres analyze populates fingerprints and sets has_fingerprints=true"
            (binding [warehouses-rest.api/*analyze-async* false]
              (mt/user-http-request :crowberto :post 200 (format "database/%d/analyze" db-id)))
            (is (pos? @fingerprint-calls))
            (let [cat     (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))
                  tenants (m/find-first #(= "tenants" (:name %)) (:tables cat))
                  plan-f  (m/find-first #(= "plan" (:name %)) (:fields tenants))]
              (is (true? (:has_fingerprints cat)))
              (is (= 2 (get-in plan-f [:fingerprint :global :distinct-count]))))))))))

(deftest warehouse-driver-stage-1a-mappers-test
  (testing "driver.s/normalize-table-type preserves and normalizes physical relation types"
    (is (= "table" (driver.s/normalize-table-type "BASE TABLE")))
    (is (= "view" (driver.s/normalize-table-type "LATE BINDING VIEW")))
    (is (= "materialized_view" (driver.s/normalize-table-type "MATERIALIZED VIEW")))
    (is (= "dynamic_table" (driver.s/normalize-table-type "DYNAMIC TABLE")))
    (is (= "external_table" (driver.s/normalize-table-type "EXTERNAL TABLE")))
    (is (= "foreign_table" (driver.s/normalize-table-type "FOREIGN TABLE"))))
  (testing "Snowflake catalog and unenforced constraint mappers"
    (is (= ["TO_DATE(created_at)" "tenant_id"]
           (snowflake/parse-snowflake-clustering-key "LINEAR(TO_DATE(created_at), \"tenant_id\")")))
    (let [enriched (snowflake/merge-snowflake-catalog-info
                    #{(driver.s/with-normalized-table-type {:schema "ANALYTICS", :name "FCT_EVENTS", :type "DYNAMIC TABLE"})
                      (driver.s/with-normalized-table-type {:schema "ANALYTICS", :name "V_ACTIVE", :type "VIEW"})}
                    [{:table_schema   "ANALYTICS"
                      :table_name     "FCT_EVENTS"
                      :table_type     "DYNAMIC TABLE"
                      :row_count      1200
                      :bytes          98304
                      :clustering_key "LINEAR(tenant_id, event_date)"
                      :last_altered   "2026-12-01T10:15:30Z"}]
                    [{:table_schema    "ANALYTICS"
                      :table_name      "V_ACTIVE"
                      :view_definition "SELECT * FROM FCT_EVENTS WHERE ACTIVE = TRUE"}])
          by-name  (m/index-by :name enriched)]
      (is (=? {:table_type          "dynamic_table"
               :estimated_row_count 1200
               :estimated_bytes     98304
               :clustering_columns  ["tenant_id" "event_date"]}
              (get by-name "FCT_EVENTS")))
      (is (some? (:table_last_altered_at (get by-name "FCT_EVENTS"))))
      (is (=? {:table_type      "view"
               :view_definition "SELECT * FROM FCT_EVENTS WHERE ACTIVE = TRUE"}
              (get by-name "V_ACTIVE"))))
    (let [constraints (snowflake/snowflake-show-keys->constraints
                       [{:schema_name "ANALYTICS", :table_name "FCT_EVENTS", :column_name "TENANT_ID"
                         :key_sequence 1, :constraint_name "PK_EVENTS", :rely "true"}
                        {:schema_name "ANALYTICS", :table_name "FCT_EVENTS", :column_name "EVENT_ID"
                         :key_sequence 2, :constraint_name "PK_EVENTS", :rely "true"}]
                       []
                       [{:fk_schema_name "ANALYTICS", :fk_table_name "FCT_EVENTS", :fk_column_name "TENANT_ID"
                         :pk_schema_name "ANALYTICS", :pk_table_name "DIM_TENANTS", :pk_column_name "ID"
                         :key_sequence 1, :fk_name "FK_EVENTS_TENANT", :rely "false"}])]
      (is (= [{:table-schema    "ANALYTICS"
               :table-name      "FCT_EVENTS"
               :name            "PK_EVENTS"
               :constraint-type "primary_key"
               :columns         ["TENANT_ID" "EVENT_ID"]
               :is-enforced     false
               :is-rely         true}
              {:table-schema    "ANALYTICS"
               :table-name      "FCT_EVENTS"
               :name            "FK_EVENTS_TENANT"
               :constraint-type "foreign_key"
               :columns         ["TENANT_ID"]
               :target-schema   "ANALYTICS"
               :target-table    "DIM_TENANTS"
               :target-columns  ["ID"]
               :is-enforced     false
               :is-rely         false}]
             constraints))))
  (testing "BigQuery catalog and unenforced constraint mappers"
    (let [enriched (bigquery/merge-bigquery-catalog-info
                    "analytics"
                    [{:schema "analytics", :name "events", :table_type "table", :database_require_filter true}
                     {:schema "analytics", :name "v_events", :table_type "view", :database_require_filter false}]
                    {:view-rows          [{:table_name "v_events", :view_definition "SELECT * FROM analytics.events"}]
                     :matview-rows       []
                     :layout-column-rows [{:table_name "events", :column_name "event_date", :is_partitioning_column "YES"}
                                          {:table_name "events", :column_name "user_id", :clustering_ordinal_position 2}
                                          {:table_name "events", :column_name "tenant_id", :clustering_ordinal_position 1}]
                     :storage-rows       [{:table_name                 "events"
                                           :total_rows                 5000
                                           :total_logical_bytes        204800
                                           :storage_last_modified_time "2026-12-05T00:00:00Z"}]})
          by-name  (m/index-by :name enriched)]
      (is (=? {:table_type              "table"
               :database_require_filter true
               :partition_by            "event_date"
               :clustering_columns      ["tenant_id" "user_id"]
               :estimated_row_count     5000
               :estimated_bytes         204800}
              (get by-name "events")))
      (is (=? {:table_type      "view"
               :view_definition "SELECT * FROM analytics.events"}
              (get by-name "v_events"))))
    (is (= [{:table-schema    "analytics"
             :table-name      "events"
             :name            "pk_events"
             :constraint-type "primary_key"
             :columns         ["event_id"]
             :is-enforced     false}]
           (bigquery/bigquery-constraint-rows->entries
            [{:table_schema    "analytics"
              :table_name      "events"
              :constraint_name "pk_events"
              :constraint_type "PRIMARY KEY"
              :enforced        "NO"
              :column_name     "event_id"
              :ordinal_position 1}]
            []))))
  (testing "ClickHouse system.tables and unenforced MergeTree PK constraint mappers"
    (let [enriched (clickhouse/merge-clickhouse-system-tables
                    #{{:schema "default", :name "events", :table_type "table"}
                      {:schema "default", :name "mv_daily", :table_type "view"}}
                    [{:database                   "default"
                      :name                       "events"
                      :engine                     "MergeTree"
                      :partition_key              "toYYYYMM(ts)"
                      :sorting_key                "tenant_id, ts"
                      :total_rows                 1000
                      :total_bytes                65536
                      :metadata_modification_time "2026-12-02T12:00:00Z"}
                     {:database  "default"
                      :name      "mv_daily"
                      :engine    "MaterializedView"
                      :as_select "SELECT tenant_id, count() FROM default.events GROUP BY tenant_id"}])
          by-name  (m/index-by :name enriched)]
      (is (=? {:table_type          "table"
               :partition_by        "toYYYYMM(ts)"
               :clustering_columns  ["tenant_id" "ts"]
               :estimated_row_count 1000
               :estimated_bytes     65536}
              (get by-name "events")))
      (is (=? {:table_type      "materialized_view"
               :view_definition "SELECT tenant_id, count() FROM default.events GROUP BY tenant_id"}
              (get by-name "mv_daily"))))
    (is (= [{:table-schema    "default"
             :table-name      "events"
             :constraint-type "primary_key"
             :columns         ["tenant_id" "ts"]
             :is-enforced     false}
            {:table-schema    "default"
             :table-name      "events"
             :name            "chk_positive"
             :constraint-type "check"
             :columns         []
             :check-clause    "amount >= 0"
             :is-enforced     true}]
           (clickhouse/clickhouse-constraint-rows->entries
            [{:database "default", :name "events", :primary_key "(tenant_id, ts)"}]
            [{:database "default", :table "events", :name "chk_positive", :expression "amount >= 0"}]))))
  (testing "Redshift svv_table_info and Postgres pg_constraint mappers"
    (let [rs (redshift/merge-redshift-catalog-info
              [{:schema "public", :name "sales", :table_type "table"}]
              []
              [{:schema "public", :table "sales", :size 12, :distkey "customer_id", :sortkey1 "sale_date", :tbl_rows 900}])]
      (is (=? [{:estimated_bytes    (* 12 1024 1024)
                :clustering_columns ["customer_id" "sale_date"]}]
              rs)))
    (is (= [{:table-schema    "public"
             :table-name      "orders"
             :name            "orders_pkey"
             :constraint-type "primary_key"
             :columns         ["tenant_id" "id"]
             :is-enforced     true}]
           (vec (postgres/postgres-constraint-rows->entries
                 [{:table_schema "public"
                   :table_name   "orders"
                   :name         "orders_pkey"
                   :contype      "p"
                   :columns_str  (str "tenant_id" (char 31) "id")}]))))))

(deftest postgres-stage-1b-engine-internals-zero-scan-test
  (emb-pg/with-system [sys {::emb-pg/db-server {::emb-pg/port 0}}]
    (let [{::emb-pg/keys [port jdbc-url]} (::emb-pg/db-server sys)
          conn-spec                       {:connection-uri jdbc-url}
          fingerprint-calls               (atom 0)]
      (doseq [sql ["CREATE SCHEMA analytics"
                   "CREATE TYPE analytics.plan_tier AS ENUM ('starter', 'growth', 'enterprise')"
                   "CREATE TABLE analytics.customers (
                      id BIGINT PRIMARY KEY,
                      email TEXT NOT NULL,
                      tier analytics.plan_tier NOT NULL DEFAULT 'starter',
                      region TEXT,
                      balance_cents BIGINT NOT NULL DEFAULT 0
                    )"
                   "INSERT INTO analytics.customers (id, email, tier, region, balance_cents) VALUES
                      (1, 'a@acme.test', 'growth', 'us', 1500),
                      (2, 'b@acme.test', 'growth', 'us', 2500),
                      (3, 'c@acme.test', 'enterprise', 'eu', 9900),
                      (4, 'd@acme.test', 'starter', NULL, 0)"
                   "ALTER TABLE analytics.customers ENABLE ROW LEVEL SECURITY"
                   "CREATE POLICY customer_tenant_isolation ON analytics.customers FOR SELECT USING (true)"
                   "ANALYZE analytics.customers"]]
        (jdbc/execute! conn-spec [sql]))
      ;; Execute real read queries and flush stats so pg_stat_user_tables reflects non-zero scan counts
      (dotimes [_ 3]
        (jdbc/query conn-spec ["SELECT id, tier FROM analytics.customers WHERE tier = 'growth'"]))
      (try
        (jdbc/query conn-spec ["SELECT pg_stat_force_next_flush()"])
        (jdbc/query conn-spec ["SELECT 1"])
        (catch Throwable _ nil))
      (mt/with-temp [:model/Database {db-id :id} {:name         "Postgres Stage 1B Internals"
                                                  :engine       :postgres
                                                  :is_full_sync false
                                                  :details      {:host                    "localhost"
                                                                 :port                    port
                                                                 :dbname                  "postgres"
                                                                 :user                    "postgres"
                                                                 :schema-filters-type     "inclusion"
                                                                 :schema-filters-patterns "analytics"}}]
        (with-redefs [fingerprint/fingerprint-fields-for-db!
                      (let [orig fingerprint/fingerprint-fields-for-db!]
                        (fn [& args]
                          (swap! fingerprint-calls inc)
                          (apply orig args)))]
          (testing "Stage 1A sync completes before Stage 1B internals are collected"
            (mt/with-dynamic-fn-redefs [task/schedule-once!     (constantly nil)
                                        quick-task/submit-task! (fn [f] (f))]
              (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)))
            (let [cat (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))]
              (is (nil? (:internals_collected_at cat)))
              (is (nil? (:capabilities cat)))))
          (testing "Stage 1B scan-rows=false collects pg_stats, pg_enum, pg_attrdef, pg_stat_user_tables, and pg_policy with 0 table-scan queries"
            (let [executed-sqls (atom [])
                  orig-query    jdbc/query]
              (with-redefs [jdbc/query (fn [db sql-params & opts]
                                         (when (and (vector? sql-params) (string? (first sql-params)))
                                           (swap! executed-sqls conj (first sql-params)))
                                         (apply orig-query db sql-params opts))]
                (binding [warehouses-rest.api/*analyze-async* false]
                  (mt/user-http-request :crowberto :post 200 (format "database/%d/analyze?scan-rows=false" db-id))))
              (is (= 0 @fingerprint-calls))
              ;; Verify no query scanned user table analytics.customers directly
              (is (not-any? #(re-find #"(?i)\bfrom\s+\"?analytics\"?\.\"?customers\"?" %) @executed-sqls)))
            (let [cat       (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))
                  customers (m/find-first #(= "customers" (:name %)) (:tables cat))
                  fields-by (m/index-by :name (:fields customers))
                  tier-fld  (get fields-by "tier")
                  reg-fld   (get fields-by "region")
                  bal-fld   (get fields-by "balance_cents")]
              (is (false? (:has_fingerprints cat)))
              (is (some? (:internals_collected_at cat)))
              ;; Capability statuses: system catalogs available, uninstalled pg_stat_statements gracefully unavailable
              (is (= "available" (get-in cat [:capabilities :column_stats :status])))
              (is (= "available" (get-in cat [:capabilities :native_enums :status])))
              (is (= "available" (get-in cat [:capabilities :table_usage :status])))
              (is (= "available" (get-in cat [:capabilities :row_access_policies :status])))
              (is (= "unavailable" (get-in cat [:capabilities :query_digest :status])))
              (is (string? (get-in cat [:capabilities :query_digest :reason])))
              ;; Precomputed pg_stats + pg_enum + pg_attrdef on tier, region, and balance_cents
              (is (= ["starter" "growth" "enterprise"]
                     (get-in tier-fld [:column_stats :native_enum_values])))
              (is (str/includes? (or (get-in tier-fld [:column_stats :default_expression]) "") "starter"))
              (is (= 0.0 (double (get-in tier-fld [:column_stats :null_fraction]))))
              (is (= 3.0 (double (get-in tier-fld [:column_stats :distinct_count_estimate]))))
              (is (seq (get-in tier-fld [:column_stats :most_common_values])))
              (is (= 0.25 (double (get-in reg-fld [:column_stats :null_fraction]))))
              (is (= 0 (get-in bal-fld [:column_stats :min_value])))
              (is (= 9900 (get-in bal-fld [:column_stats :max_value])))
              ;; 30d / cumulative usage from pg_stat_user_tables and RLS policy from pg_policy
              (is (pos? (or (get-in customers [:usage :external_read_count_30d]) 0)))
              (is (= 4 (get-in customers [:usage :live_tuple_estimate])))
              (is (= {:has_row_access_policy true
                      :policy_names          ["customer_tenant_isolation"]}
                     (:governance customers)))))
          (testing "Permission-denied system catalog queries degrade to status=unavailable without failing Stage 1B analyze"
            (with-redefs [driver/describe-governance
                          (fn [_driver _database & _opts]
                            (driver.s/collect-capability
                             "SNOWFLAKE.ACCOUNT_USAGE.POLICY_REFERENCES"
                             #(throw (ex-info "SQL access control error: Insufficient privileges to operate on database 'SNOWFLAKE'" {}))))]
              ;; Return the capability map under :capabilities as drivers do
              (with-redefs [driver/describe-governance
                            (fn [_driver _database & _opts]
                              (let [res (driver.s/collect-capability
                                         "pg_policy"
                                         #(throw (ex-info "ERROR: permission denied for table pg_policy" {})))]
                                {:capabilities {"row_access_policies" (:capability res)}
                                 :tables       []}))]
                (binding [warehouses-rest.api/*analyze-async* false]
                  (is (= {:status "ok"}
                         (mt/user-http-request :crowberto :post 200 (format "database/%d/analyze?scan-rows=false" db-id)))))
                (let [cat (mt/user-http-request :crowberto :get 200 (format "database/%d/catalog" db-id))]
                  (is (= {:status      "unavailable"
                          :source_view "pg_policy"
                          :reason      "ERROR: permission denied for table pg_policy"}
                         (get-in cat [:capabilities :row_access_policies]))))))))))))

(deftest warehouse-driver-stage-1b-mappers-and-fallbacks-test
  (testing "collect-capability wraps permission and missing-view errors into status=unavailable"
    (is (= {:capability {:status "available", :source_view "test.view"}
            :rows       [{:x 1}]}
           (driver.s/collect-capability "test.view" (fn [] [{:x 1}]))))
    (let [failed (driver.s/collect-capability
                  "SNOWFLAKE.ACCOUNT_USAGE.ACCESS_HISTORY"
                  (fn [] (throw (ex-info "Insufficient privileges on SNOWFLAKE.ACCOUNT_USAGE" {}))))]
      (is (= {:status      "unavailable"
              :source_view "SNOWFLAKE.ACCOUNT_USAGE.ACCESS_HISTORY"
              :reason      "Insufficient privileges on SNOWFLAKE.ACCOUNT_USAGE"}
             (:capability failed)))
      (is (= [] (:rows failed)))))
  (testing "Postgres pg_stats array parser, negative n_distinct conversion, and pg_stat_statements query digest"
    (is (= ["starter" "with,comma" "with \"quote\""]
           (postgres/parse-pg-array-literal "{starter,\"with,comma\",\"with \\\"quote\\\"\"}" "S")))
    (is (= [10 25 100]
           (postgres/parse-pg-array-literal "{10,25,100}" "N")))
    (let [cols (postgres/postgres-column-stats-rows->entries
                [{:table_schema "public"
                  :table_name   "orders"
                  :column_name  "status"
                  :null_frac    0.05
                  :n_distinct   -0.02
                  :reltuples    1000.0
                  :typcategory  "S"
                  :mcv_text     "{paid,pending}"
                  :mcf_text     "{0.75,0.20}"
                  :hb_text      nil}]
                [{:table_schema       "public"
                  :table_name         "orders"
                  :column_name        "status"
                  :default_expression "'pending'::text"
                  :enum_labels_str    (str "pending" (char 31) "paid" (char 31) "refunded")}])]
      (is (= [{:table-schema            "public"
               :table-name              "orders"
               :column-name             "status"
               :null-fraction           0.05
               :distinct-count-estimate 20.0
               :most-common-values      [{:value "paid", :frequency 0.75}
                                         {:value "pending", :frequency 0.2}]
               :min-value               "paid"
               :max-value               "pending"
               :native-enum-values      ["pending" "paid" "refunded"]
               :default-expression      "'pending'::text"}]
             cols)))
    (let [usage (postgres/postgres-usage-rows->entries
                 [{:table_schema "shop", :table_name "tenants", :read_count 40, :n_live_tup 10}
                  {:table_schema "shop", :table_name "invoices", :read_count 95, :n_live_tup 250}]
                 [{:query "SELECT t.slug, i.total_cents FROM shop.tenants t JOIN shop.invoices i ON i.tenant_id = t.id WHERE t.plan = $1"
                   :calls 18}])]
      (is (=? [{:table-name "invoices"
                :usage      {:external_read_count_30d 95
                             :observed_joins          [{:target_schema   "shop"
                                                        :target_table    "tenants"
                                                        :local_columns   ["tenant_id"]
                                                        :target_columns  ["id"]
                                                        :query_count_30d 18}]}}
               {:table-name "tenants"
                :usage      {:external_read_count_30d 40
                             :observed_filter_columns ["plan"]}}]
              usage))))
  (testing "Snowflake ACCESS_HISTORY lineage/usage and TAG_REFERENCES / POLICY_REFERENCES governance mappers"
    (let [ul (snowflake/snowflake-usage-and-lineage-rows->entries
              "PROD"
              [{:user_name               "DBT_RUNNER"
                :query_start_time        "2026-12-10T08:00:00Z"
                :direct_objects_accessed "[{\"objectName\":\"PROD.RAW.ORDERS\",\"objectDomain\":\"Table\",\"columns\":[{\"columnName\":\"ORDER_ID\"},{\"columnName\":\"AMOUNT\"}]}]"
                :base_objects_accessed   "[]"
                :objects_modified        "[{\"objectName\":\"PROD.MARTS.FCT_ORDERS\",\"objectDomain\":\"Table\"}]"}
               {:user_name               "ANALYST_1"
                :query_start_time        "2026-12-10T09:30:00Z"
                :direct_objects_accessed "[{\"objectName\":\"PROD.MARTS.FCT_ORDERS\",\"objectDomain\":\"Table\",\"columns\":[{\"columnName\":\"AMOUNT\"}]}]"
                :base_objects_accessed   "[]"
                :objects_modified        "[]"}]
              [{:distinct_users 4}])
          by-tbl (m/index-by :table-name ul)]
      (is (=? {:table-schema "RAW"
               :usage        {:external_read_count_30d  1
                              :distinct_query_users_30d 1
                              :observed_read_columns    {"ORDER_ID" 1, "AMOUNT" 1}}
               :lineage      {:upstream_tables   []
                              :downstream_tables ["MARTS.FCT_ORDERS"]}}
              (get by-tbl "ORDERS")))
      (is (=? {:table-schema "MARTS"
               :usage        {:external_read_count_30d  1
                              :distinct_query_users_30d 1}
               :lineage      {:upstream_tables   ["RAW.ORDERS"]
                              :downstream_tables []}}
              (get by-tbl "FCT_ORDERS"))))
    (let [gov (snowflake/snowflake-governance-rows->entries
               [{:domain "TABLE", :object_schema "MARTS", :object_name "FCT_ORDERS", :tag_name "domain", :tag_value "finance"}
                {:domain "COLUMN", :object_schema "MARTS", :object_name "FCT_ORDERS", :column_name "EMAIL", :tag_name "pii", :tag_value "email"}]
               [{:policy_kind "ROW_ACCESS_POLICY", :ref_schema_name "MARTS", :ref_entity_name "FCT_ORDERS", :policy_name "RAP_REGION"}
                {:policy_kind "MASKING_POLICY", :ref_schema_name "MARTS", :ref_entity_name "FCT_ORDERS", :ref_column_name "EMAIL", :policy_name "MASK_EMAIL"}])]
      (is (= {:tables  [{:table-schema "MARTS"
                         :table-name   "FCT_ORDERS"
                         :governance   {:tags                  [{:key "domain", :value "finance"}]
                                        :has_row_access_policy true
                                        :policy_names          ["RAP_REGION"]}}]
              :columns [{:table-schema "MARTS"
                         :table-name   "FCT_ORDERS"
                         :column-name  "EMAIL"
                         :governance   {:tags        [{:key "pii", :value "email"}]
                                        :is_masked   true
                                        :policy_name "MASK_EMAIL"}}]}
             gov))))
  (testing "BigQuery JOBS usage/lineage, PARTITIONS summary, TABLE_OPTIONS labels, and COLUMN_FIELD_PATHS policy_tags"
    (let [stats (bigquery/bigquery-column-stats-rows->entries
                 "analytics"
                 [{:table_name "events", :column_name "ingested_at", :column_default "CURRENT_TIMESTAMP()"}]
                 [{:table_name "events", :partition_count 30, :total_rows 120000, :last_modified_time "2026-12-10T00:00:00Z"}])]
      (is (= [{:table-schema "analytics", :table-name "events", :column-name "ingested_at", :default-expression "CURRENT_TIMESTAMP()"}]
             (:columns stats)))
      (is (=? [{:table-schema "analytics", :table-name "events", :table-stats {:partition_count 30, :partition_rows 120000}}]
              (:tables stats))))
    (let [jobs (bigquery/bigquery-jobs-rows->entries
                "my-proj"
                [{:user_email              "etl@my-proj.iam.gserviceaccount.com"
                  :creation_time           "2026-12-10T06:00:00Z"
                  :referenced_tables_json  "[{\"project_id\":\"my-proj\",\"dataset_id\":\"raw\",\"table_id\":\"clicks\"}]"
                  :destination_table_json  "{\"project_id\":\"my-proj\",\"dataset_id\":\"marts\",\"table_id\":\"daily_clicks\"}"}])]
      (is (=? [{:table-schema "marts"
                :table-name   "daily_clicks"
                :lineage      {:upstream_tables ["raw.clicks"], :downstream_tables []}}
               {:table-schema "raw"
                :table-name   "clicks"
                :usage        {:external_read_count_30d 1, :distinct_query_users_30d 1}
                :lineage      {:upstream_tables [], :downstream_tables ["marts.daily_clicks"]}}]
              jobs)))
    (let [gov (bigquery/bigquery-governance-rows->entries
               "analytics"
               [{:table_name "events", :option_value "[STRUCT(\"team\", \"growth\"), STRUCT(\"env\", \"prod\")]"}]
               [{:table_name "events", :column_name "email", :policy_tags_json "{\"names\":[\"projects/p/locations/us/taxonomies/1/policyTags/pii_email\"]}"}])]
      (is (= {:tables  [{:table-schema "analytics"
                         :table-name   "events"
                         :governance   {:tags [{:key "team", :value "growth"}
                                               {:key "env", :value "prod"}]}}]
              :columns [{:table-schema "analytics"
                         :table-name   "events"
                         :column-name  "email"
                         :governance   {:is_masked   true
                                        :policy_name "projects/p/locations/us/taxonomies/1/policyTags/pii_email"
                                        :policy_tags ["projects/p/locations/us/taxonomies/1/policyTags/pii_email"]}}]}
             gov))))
  (testing "ClickHouse Enum8/Enum16 literals, system.columns compression stats, system.query_log, and system.row_policies"
    (is (= ["free" "pro" "it's"]
           (clickhouse/parse-clickhouse-enum-values "Nullable(Enum8('free' = 1, 'pro' = 2, 'it\\'s' = 3))")))
    (let [stats (clickhouse/clickhouse-stats-rows->entries
                 [{:database "default", :name "events", :engine "MergeTree", :sorting_key "tenant_id, ts", :total_rows 500, :total_bytes 4096}]
                 [{:database "default", :table "events", :name "tier", :type "Enum8('free' = 1, 'pro' = 2)"
                   :default_kind "DEFAULT", :default_expression "'free'", :data_compressed_bytes 128, :data_uncompressed_bytes 512}])]
      (is (= [{:table-schema       "default"
               :table-name         "events"
               :column-name        "tier"
               :native-enum-values ["free" "pro"]
               :default-expression "'free'"
               :compressed-bytes   128
               :uncompressed-bytes 512}]
             (:columns stats))))
    (let [qlog (clickhouse/clickhouse-query-log-rows->entries
                [{:tables     ["default.events" "system.tables"]
                  :columns    ["default.events.tier" "default.events.ts"]
                  :user       "analyst"
                  :event_time "2026-12-10T11:00:00Z"}])]
      (is (=? [{:table-schema "default"
                :table-name   "events"
                :usage        {:external_read_count_30d  1
                               :distinct_query_users_30d 1
                               :observed_read_columns    {"tier" 1, "ts" 1}}}]
              qlog)))
    (is (= [{:table-schema "default"
             :table-name   "events"
             :governance   {:has_row_access_policy true
                            :policy_names          ["tenant_rls"]}}]
           (clickhouse/clickhouse-row-policy-rows->entries
            [{:database "default", :table "events", :short_name "tenant_rls"}]))))
  (testing "Redshift svv_table_info skew/unsorted stats, stl_scan 30d counts, and svv_rls_policy"
    (let [stats (redshift/redshift-stats-rows->entries
                 [{:schema "public", :table "sales", :diststyle "KEY", :distkey "customer_id", :sortkey1 "sale_date"
                   :tbl_rows 5000, :size 24, :skew_rows 1.15, :stats_off 0.0, :unsorted 2.5}]
                 [{:table_schema "public", :table_name "sales", :column_name "currency", :column_default "'USD'::character varying"}])]
      (is (=? [{:table-schema "public", :table-name "sales", :table-stats {:diststyle "KEY", :skew_rows 1.15, :unsorted 2.5}}]
              (:tables stats)))
      (is (= [{:table-schema "public", :table-name "sales", :column-name "currency", :default-expression "'USD'::character varying"}]
             (:columns stats))))
    (is (=? [{:table-schema "public", :table-name "sales", :usage {:external_read_count_30d 19, :distinct_query_users_30d 3}}]
            (redshift/redshift-scan-rows->entries
             [{:table_schema "public", :table_name "sales", :read_count 19, :distinct_users 3, :last_queried_at "2026-12-10T10:00:00Z"}])))
    (is (= [{:table-schema "public", :table-name "sales", :governance {:has_row_access_policy true, :policy_names ["sales_region_rls"]}}]
           (redshift/redshift-rls-rows->entries
            [{:table_schema "public", :table_name "sales", :policy_name "sales_region_rls"}]))))
  (testing "MySQL enum/set parser, MySQL 8 singleton and equi-height JSON histograms, and performance_schema IO waits"
    (is (= ["free" "pro" "it's"]
           (mysql/parse-mysql-enum-or-set-values "enum('free','pro','it''s')")))
    (let [cols (mysql/mysql-column-stats-rows->entries
                [{:table_name "accounts", :column_name "tier", :column_type "enum('free','pro')", :column_default "free"}
                 {:table_name "accounts", :column_name "age", :column_type "int", :column_default nil}]
                [{:table_name "accounts", :column_name "age", :cardinality 45}]
                [{:table_name     "accounts"
                  :column_name    "tier"
                  :histogram_json "{\"histogram-type\":\"singleton\",\"null-values\":0.0,\"buckets\":[[\"base64:type254:ZnJlZQ==\",0.4],[\"base64:type254:cHJv\",1.0]]}"}
                 {:table_name     "accounts"
                  :column_name    "age"
                  :histogram_json "{\"histogram-type\":\"equi-height\",\"null-values\":0.1,\"buckets\":[[18,35,0.5,15],[36,80,0.9,25]]}"}])
          by-col (m/index-by :column-name cols)]
      (is (=? {:column-name             "tier"
               :native-enum-values      ["free" "pro"]
               :default-expression      "free"
               :null-fraction           0.0
               :distinct-count-estimate 2.0
               :most-common-values      [{:value "pro", :frequency 0.6}
                                         {:value "free", :frequency 0.4}]}
              (get by-col "tier")))
      (is (=? {:column-name             "age"
               :null-fraction           0.1
               :distinct-count-estimate 40.0
               :min-value               18
               :max-value               80
               :histogram-bounds        [18 35 80]}
              (get by-col "age"))))
    (is (= [{:table-schema nil, :table-name "accounts", :usage {:external_read_count_30d 320}}]
           (mysql/mysql-io-waits-rows->entries [{:table_name "accounts", :count_read 320}]))))
  (testing "SQL Server partition stats, untrusted checks, MS_Description, index usage stats, masked columns, and security policies"
    (let [stats (sqlserver/sqlserver-stats-rows->entries
                 [{:schema_name "dbo", :table_name "Users", :row_count 200, :used_page_count 16, :reserved_page_count 24}]
                 [{:schema_name "dbo", :table_name "Users", :column_name "Status", :definition "('active')"}]
                 [{:schema_name "dbo", :table_name "Users", :constraint_name "CK_Users_Age", :definition "([Age]>=(0))", :is_not_trusted 1, :column_name "Age"}]
                 [{:schema_name "dbo", :table_name "Users", :column_name nil, :prop_value "Core user directory"}])]
      (is (= [{:table-schema "dbo"
               :table-name   "Users"
               :table-stats  {:row_count                   200
                              :used_page_count             16
                              :reserved_page_count         24
                              :untrusted_check_constraints ["CK_Users_Age"]
                              :ms_description              "Core user directory"}}]
             (:tables stats)))
      (is (= [{:table-schema "dbo", :table-name "Users", :column-name "Age", :check-definitions ["([Age]>=(0))"]}
              {:table-schema "dbo", :table-name "Users", :column-name "Status", :default-expression "('active')"}]
             (:columns stats))))
    (is (=? [{:table-schema "dbo", :table-name "Users", :usage {:external_read_count_30d 84}}]
            (sqlserver/sqlserver-index-usage-rows->entries
             [{:schema_name "dbo", :table_name "Users", :read_count 84, :last_user_seek "2026-12-10T12:00:00Z"}])))
    (is (= {:tables  [{:table-schema "dbo"
                       :table-name   "Users"
                       :governance   {:has_row_access_policy true
                                      :policy_names          ["TenantFilterPolicy"]}}]
            :columns [{:table-schema "dbo"
                       :table-name   "Users"
                       :column-name  "Email"
                       :governance   {:is_masked        true
                                      :masking_function "email()"
                                      :policy_name      "email()"}}]}
           (sqlserver/sqlserver-governance-rows->entries
            [{:schema_name "dbo", :table_name "Users", :column_name "Email", :is_masked 1, :masking_function "email()"}]
            [{:schema_name "dbo", :table_name "Users", :policy_name "TenantFilterPolicy"}]))))
  (testing "Databricks Unity Catalog lineage/governance and MotherDuck/DuckDB ENUM labels"
    (let [lin (databricks/databricks-lineage-and-history-rows->entries
               "main" false
               [{:source_table_full_name "main.raw.events"
                 :target_table_full_name "main.marts.fct_events"
                 :created_by             "job@company.com"
                 :event_time             "2026-12-10T07:00:00Z"}]
               [{:distinct_users 5}])
          gov (databricks/databricks-governance-rows->entries
               false
               [{:catalog_name "main", :schema_name "marts", :table_name "fct_events", :tag_name "certified", :tag_value "true"}]
               [{:catalog_name "main", :schema_name "marts", :table_name "fct_events", :column_name "email", :tag_name "pii", :tag_value "email"}]
               [{:table_catalog "main", :table_schema "marts", :table_name "fct_events", :column_name "email", :mask_name "mask_email"}]
               [{:table_catalog "main", :table_schema "marts", :table_name "fct_events", :filter_name "region_filter"}])]
      (is (=? [{:table-schema "marts", :table-name "fct_events", :lineage {:upstream_tables ["main.raw.events"]}}
               {:table-schema "raw", :table-name "events", :usage {:external_read_count_30d 1}, :lineage {:downstream_tables ["main.marts.fct_events"]}}]
              lin))
      (is (=? {:tables  [{:table-schema "marts", :table-name "fct_events", :governance {:has_row_access_policy true, :policy_names ["region_filter"]}}]
               :columns [{:table-schema "marts", :table-name "fct_events", :column-name "email", :governance {:is_masked true, :policy_name "mask_email"}}]}
              gov)))
    (is (= [{:table-schema       "main"
             :table-name         "subscriptions"
             :column-name        "plan"
             :native-enum-values ["free" "pro" "enterprise"]
             :default-expression "'free'"}]
           (motherduck/motherduck-columns-and-enums->entries
            [{:schema_name "main", :table_name "subscriptions", :column_name "plan", :data_type "plan_enum", :column_default "'free'"}]
            [{:schema_name "main", :type_name "plan_enum", :labels ["free" "pro" "enterprise"]}])))))
