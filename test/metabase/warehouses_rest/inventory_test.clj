(ns metabase.warehouses-rest.inventory-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.warehouses-rest.inventory :as inventory]))

(set! *warn-on-reflection* true)

(def ^:private events
  [{:name "id", :base_type :type/BigInteger}
   {:name "user_id", :base_type :type/BigInteger}
   {:name "created_at", :base_type :type/DateTime}])

(def ^:private events-v2
  (conj events {:name "device_os", :base_type :type/Text}))

(def ^:private users
  [{:name "id", :base_type :type/BigInteger}
   {:name "email", :base_type :type/Text}])

(defn- table [schema table-name fields]
  {:schema schema, :name table-name, :fields fields})

(defn- texts [names & [max-runs]]
  (map :text (inventory/mine-templates names (or max-runs 8))))

(deftest ^:parallel mine-templates-test
  (testing "numbers"
    (is (= ["shard_{00..15}_audit [n=16]"]
           (texts (for [i (range 16)] (format "shard_%02d_audit" i)))))
    (is (= ["shard{1..12} [n=12]"]
           (texts (for [i (range 1 13)] (str "shard" i))))))
  (testing "one name is not a template"
    (is (= ["orders_2024" "users"]
           (texts ["users" "orders_2024"]))))
  (testing "values that are not consecutive are written as runs, so every name can be recovered"
    (is (= ["s_{1..2,5} [n=3]"]
           (texts ["s_1" "s_2" "s_5"]))))
  (testing "above max-runs the template says that it has gaps"
    (is (= ["s_{1..9} [n=5, with gaps]"]
           (texts ["s_1" "s_3" "s_5" "s_7" "s_9"] 3))))
  (testing "zero-padded numbers of different widths are not put in one range"
    (is (= ["s_{01..02} [n=2]" "s_{100..101} [n=2]"]
           (texts ["s_01" "s_02" "s_100" "s_101"]))))
  (testing "dates"
    (is (= ["events_{YYYY}_{MM}_{DD} [2025-12-30..2026-01-02, n=4]"]
           (texts ["events_2025_12_30" "events_2025_12_31" "events_2026_01_01" "events_2026_01_02"])))
    (is (= ["events_{YYYY}{MM} [2025-11..2026-02, n=4]"]
           (texts ["events_202511" "events_202512" "events_202601" "events_202602"])))
    (is (= ["e_{YYYY}-{MM} [2025-01, 2025-03, n=2]"]
           (texts ["e_2025-01" "e_2025-03"]))))
  (testing "two slots: n smaller than the product of the slots means gaps"
    (is (= ["s{1..2}_p{1..2} [n=4]"]
           (texts ["s1_p1" "s1_p2" "s2_p1" "s2_p2"])))
    (is (= ["s{1..2}_p{1..2} [n=3, with gaps]"]
           (texts ["s1_p1" "s1_p2" "s2_p1"]))))
  (testing "UUIDs and hex strings"
    (is (= ["tmp_{0a1b2c3d|ffee0011} [n=2]"]
           (texts ["tmp_0a1b2c3d" "tmp_ffee0011"])))
    (is (= ["tmp_{HEX8} [n=3, with gaps]"]
           (texts ["tmp_0a1b2c3d" "tmp_ffee0011" "tmp_12ab34cd"] 2))))
  (testing "templates of shards that differ in one word are merged when the rest is the same"
    (is (= ["ev_{eu|us}_{1..2} [n=4]"]
           (texts ["ev_eu_1" "ev_eu_2" "ev_us_1" "ev_us_2"])))
    (is (= ["events_{eu|us}_{YYYY}_{MM}_{DD} [2026-01-01..2026-01-02, n=4]"]
           (texts ["events_eu_2026_01_01" "events_eu_2026_01_02" "events_us_2026_01_01" "events_us_2026_01_02"])))
    (is (= ["ev_eu_{1..2} [n=2]" "ev_us_{1..3} [n=3]"]
           (texts ["ev_eu_1" "ev_eu_2" "ev_us_1" "ev_us_2" "ev_us_3"]))))
  (testing "single tables that differ in one word are not merged"
    (is (= ["orders_eu" "orders_us"]
           (texts ["orders_eu" "orders_us"])))
    (is (= ["dim_billing_address" "dim_shipping_address"]
           (texts ["dim_billing_address" "dim_shipping_address"])))
    (is (= ["accounts" "users"]
           (texts ["users" "accounts"])))))

(deftest ^:parallel tables-with-different-columns-are-not-merged-test
  (let [{:keys [inventory entries]} (inventory/inventory
                                     "db"
                                     [(table "public" "events_2026_01" events)
                                      (table "public" "events_2026_02" events)
                                      (table "public" "events_2026_03" events-v2)])]
    (is (= 2 entries))
    (is (= (str "# DATABASE: db (1 schemas, 3 physical tables -> 2 logical entries)\n"
                "\n"
                "# === SCHEMAS ===\n"
                "public:\n"
                "  events_2026_03 (id:BigInteger, user_id:BigInteger, created_at:DateTime, device_os:Text)\n"
                "  events_{YYYY}_{MM} [2026-01..2026-02, n=2] (id:BigInteger, user_id:BigInteger, created_at:DateTime)")
           inventory))))

(defn- tenant [schema & {:keys [shards days v2? extra?] :or {shards 4, days 3}}]
  (concat [(table schema "users" users)
           (table schema "accounts" [{:name "id", :base_type :type/Integer}])
           (table schema "plans" [{:name "code", :base_type :type/Text}])
           (table schema "roles" [{:name "role", :base_type :type/Text}])
           (table schema "teams" [{:name "team", :base_type :type/Text}])]
          (for [i (range shards)] (table schema (format "shard_%02d" i) events))
          (for [i (range days)] (table schema (format "events_2026_01_%02d" (inc i)) events))
          (when v2? [(table schema "events_v2" events-v2)])
          (when extra? [(table schema "invoices" users)])))

(deftest ^:parallel schemas-test
  (let [tables (concat (mapcat #(tenant (format "tenant_%03d" %)) (range 1 41))
                       (tenant "tenant_041" :v2? true)
                       (tenant "tenant_042" :v2? true :extra? true)
                       (tenant "tenant_043" :days 1)
                       [(table "legacy" "old_orders" users)
                        (table nil "loose" users)])
        result (inventory/inventory "warehouse" tables)]
    (is (= (str "# DATABASE: warehouse (45 schemas, 519 physical tables -> 12 logical entries)\n"
                "\n"
                "# === COLUMN SIGNATURES ===\n"
                "@cols_events: id:BigInteger, user_id:BigInteger, created_at:DateTime\n"
                "@cols_users: id:BigInteger, email:Text\n"
                "\n"
                "# === BASE SCHEMAS ===\n"
                "@base_tenant:\n"
                "  accounts (id:Integer)\n"
                "  events_{YYYY}_{MM}_{DD} [2026-01-01..2026-01-03, n=3] (@cols_events)\n"
                "  plans (code:Text)\n"
                "  roles (role:Text)\n"
                "  shard_{00..03} [n=4] (@cols_events)\n"
                "  teams (team:Text)\n"
                "  users (@cols_users)\n"
                "\n"
                "# === SCHEMAS ===\n"
                "(no schema):\n"
                "  loose (@cols_users)\n"
                "legacy:\n"
                "  old_orders (@cols_users)\n"
                "tenant_{001..040} [n=40]: == @base_tenant\n"
                "tenant_041: @base_tenant\n"
                "  + events_v2 (id:BigInteger, user_id:BigInteger, created_at:DateTime, device_os:Text)\n"
                "tenant_043: @base_tenant\n"
                "  + events_2026_01_01 (@cols_events)\n"
                "  - events_{YYYY}_{MM}_{DD} [2026-01-01..2026-01-03, n=3]\n"
                "tenant_042: tenant_041\n"
                "  + invoices (@cols_users)")
           (:inventory result)))
    (is (=? {:schemas 45, :tables 519, :entries 12, :signatures_folded false, :truncated false}
            result))
    (testing "the same tables in another order give the same text"
      (is (= result (inventory/inventory "warehouse" (shuffle tables)))))
    (testing "a schema with a different number of tables in a template is not a duplicate"
      (is (not (str/includes? (:inventory result) "tenant_{001..043}"))))))

(deftest ^:parallel max-tokens-test
  (let [tables (for [i (range 200)]
                 (table "public" (str (char (+ 97 (mod i 26))) "_table_" (apply str (repeat i "x"))) events))]
    (testing "column types are left out first"
      (let [result (inventory/inventory "db" [(table "a" "t" events) (table "b" "u" events-v2)] :max-tokens 45)]
        (is (=? {:signatures_folded true, :truncated false} result))
        (is (str/includes? (:inventory result) "t (3 cols: id, user_id, created_at)"))
        (is (str/includes? (:inventory result) "u (4 cols: id, user_id, created_at, ...)"))))
    (testing "then the longest schemas are folded to one line, and every schema stays in the text"
      (let [result (inventory/inventory "db" (concat tables [(table "zz" "last" users)]) :max-tokens 500)]
        (is (=? {:signatures_folded true, :schemas_folded 1, :truncated false, :tables 201} result))
        (is (re-find #"(?m)^public:\n  200 table lines: a_table_, a_table_x+, a_table_x+, \.\.\. \(\+197 more\)$"
                     (:inventory result)))
        (is (str/ends-with? (:inventory result) "zz:\n  last (2 cols: id, email)"))))
    (testing "a text that fits has no folded schema"
      (is (=? {:schemas_folded 0} (inventory/inventory "db" tables))))
    (testing "then lines are cut"
      (let [result (inventory/inventory "db"
                                        (for [i (range 300)]
                                          (table (format "schema_%s" (apply str (repeat (inc i) "y"))) "t" events))
                                        :max-tokens 500)]
        (is (=? {:signatures_folded true, :schemas_folded 0, :truncated true} result))
        (is (<= (:estimated_tokens result) 500))
        (is (re-find #"# TRUNCATED: \d+ more lines do not fit in max_tokens$" (:inventory result)))))))

(deftest ^:parallel empty-database-test
  (is (=? {:inventory "# DATABASE: db (0 schemas, 0 physical tables -> 0 logical entries)"
           :schemas   0
           :tables    0
           :entries   0}
          (inventory/inventory "db" []))))

(deftest ^:parallel structure-test
  (let [users   (fn [schema]
                  {:schema schema, :name "users", :estimated_row_count 10
                   :entity_type :entity/UserTable, :data_layer :final
                   :fields [{:name "id", :base_type :type/BigInteger, :semantic_type :type/PK, :database_is_pk true}
                            {:name "email", :base_type :type/Text}]})
        event   (fn [schema day]
                  {:schema schema, :name (format "events_202601%02d" day), :estimated_row_count 100
                   :fields [{:name "id", :base_type :type/BigInteger}
                            {:name "user_id", :base_type :type/BigInteger, :semantic_type :type/FK
                             :fk_target {:table_id 1, :schema schema, :table "users", :field "id"}}]})
        ;; ids 1 to 6 are in t_1 (users, then the events), 7 to 12 in t_2, and so on
        tables  (map-indexed
                 (fn [i table] (assoc table :id (inc i)))
                 (concat (for [schema ["t_1" "t_2" "t_3" "t_4"]
                               table  (cons (users schema) (map #(event schema %) (range 1 6)))]
                           table)
                         [(table "other" "notes" [{:name "body", :base_type :type/Text}])]))
        result  (inventory/inventory "db" tables :structure? true)]
    (testing "without :structure? there is no structure"
      (is (not (contains? (inventory/inventory "db" tables) :structure))))
    (testing "one group for the schemas with the same tables, one family for each line of the text"
      (is (=? {:schema_groups [{:schemas  ["other"]
                                :families [{:template "notes", :tables 1, :members [{:schema "other", :name "notes"}]
                                            :copies [], :columns [{:name "body", :base_type "Text"}]}]}
                               {:schemas  ["t_1" "t_2" "t_3" "t_4"]
                                :families [{:template       "events_{YYYY}{MM}{DD} [2026-01-01..2026-01-05, n=5]"
                                            :tables         5
                                            :members        [{:id 2, :schema "t_1", :name "events_20260101"}
                                                             {:id 4, :schema "t_1", :name "events_20260103"}
                                                             {:id 6, :schema "t_1", :name "events_20260105"}]
                                            :copies         [{:id 14, :schema "t_3", :name "events_20260101"}
                                                             {:id 20, :schema "t_4", :name "events_20260101"}]
                                            :estimated_rows 500
                                            :columns        [{:name "id", :base_type "BigInteger"}
                                                             {:name "user_id", :base_type "BigInteger", :semantic_type "FK"
                                                              :fk_target {:schema "t_1", :table "users", :field "id"}}]}
                                           {:template       "users"
                                            :tables         1
                                            :members        [{:id 1, :schema "t_1", :name "users"}]
                                            :estimated_rows 10
                                            :entity_type    "entity/UserTable"
                                            :data_layer     "final"
                                            :columns        [{:name "id", :base_type "BigInteger", :semantic_type "PK", :pk true
                                                              :database_is_pk true}
                                                             {:name "email", :base_type "Text"}]}]}]}
              (:structure result))))
    (testing "a column has :database_is_pk only when the database declares it the primary key, and :pk_enforced when known"
      (let [columns (fn [fields]
                      (-> (inventory/inventory "db" [{:schema "s", :name "t", :fields fields}] :structure? true)
                          (get-in [:structure :schema_groups 0 :families 0 :columns])))]
        (is (= [{:name "id", :base_type "BigInteger", :semantic_type "PK", :pk true}
                {:name "code", :base_type "Text", :pk true, :database_is_pk true}
                {:name "strict_id", :base_type "Integer", :pk true, :database_is_pk true, :pk_enforced true}
                {:name "soft_id", :base_type "Integer", :pk true, :database_is_pk true, :pk_enforced false}
                {:name "note", :base_type "Text"}]
               (columns [{:name "id", :base_type :type/BigInteger, :semantic_type :type/PK, :database_is_pk false}
                         {:name "code", :base_type :type/Text, :database_is_pk true}
                         {:name "strict_id", :base_type :type/Integer, :database_is_pk true, :pk_enforced true}
                         {:name "soft_id", :base_type :type/Integer, :database_is_pk true, :pk_enforced false}
                         {:name "note", :base_type :type/Text, :database_is_pk nil}])))))
    (testing "a family carries :table_type, summed :estimated_bytes, and :database_require_filter when present"
      (let [family (-> (inventory/inventory
                        "db"
                        [{:schema "s", :name "events_2026_01", :table_type "table", :estimated_bytes 1024
                          :database_require_filter true, :fields events}
                         {:schema "s", :name "events_2026_02", :table_type "table", :estimated_bytes 2048
                          :database_require_filter true, :fields events}]
                        :structure? true)
                       (get-in [:structure :schema_groups 0 :families 0]))]
        (is (=? {:table_type              "table"
                 :estimated_bytes         3072
                 :database_require_filter true}
                family))))
    (testing "the families of the structure are the entries of the text"
      (is (= (:entries result)
             (count (mapcat :families (:schema_groups (:structure result)))))))
    (testing "tables with different columns are never one family, also when their names differ in one word"
      (let [tables [(table "marts" "dim_campaigns" [{:name "campaign_id", :base_type :type/Integer}])
                    (table "marts" "dim_customers" [{:name "customer_id", :base_type :type/Integer}])
                    (table "marts" "dim_employees" [{:name "employee_id", :base_type :type/Integer}])]
            result (inventory/inventory "db" tables :structure? true)]
        (is (= ["dim_campaigns" "dim_customers" "dim_employees"]
               (map :template (:families (first (:schema_groups (:structure result)))))))
        (is (= (:entries result)
               (count (mapcat :families (:schema_groups (:structure result))))))))
    (testing "single tables with the same columns whose names differ in one word are separate families"
      (let [hub    [{:name "hk", :base_type :type/Text}
                    {:name "bk", :base_type :type/Text}
                    {:name "load_dts", :base_type :type/DateTime}
                    {:name "record_source", :base_type :type/Text}]
            fct    [{:name "order_id", :base_type :type/Integer}
                    {:name "amount", :base_type :type/Decimal}]
            tables [(table "vault" "hub_agency" hub)
                    (table "vault" "hub_landlord" hub)
                    (table "vault" "hub_tenant" hub)
                    (table "vault" "fct_orders_live" fct)
                    (table "vault" "fct_orders_archive" fct)]
            result (inventory/inventory "db" tables :structure? true)]
        (is (= 5 (:entries result)))
        (is (= (str "# DATABASE: db (1 schemas, 5 physical tables -> 5 logical entries)\n"
                    "\n"
                    "# === COLUMN SIGNATURES ===\n"
                    "@cols_fct_orders_archive: order_id:Integer, amount:Decimal\n"
                    "@cols_hub_agency: hk:Text, bk:Text, load_dts:DateTime, record_source:Text\n"
                    "\n"
                    "# === SCHEMAS ===\n"
                    "vault:\n"
                    "  fct_orders_archive (@cols_fct_orders_archive)\n"
                    "  fct_orders_live (@cols_fct_orders_archive)\n"
                    "  hub_agency (@cols_hub_agency)\n"
                    "  hub_landlord (@cols_hub_agency)\n"
                    "  hub_tenant (@cols_hub_agency)")
               (:inventory result)))
        (is (= [["fct_orders_archive" 1] ["fct_orders_live" 1] ["hub_agency" 1] ["hub_landlord" 1] ["hub_tenant" 1]]
               (map (juxt :template :tables) (:families (first (:schema_groups (:structure result)))))))))
    (testing "schema names that differ in one word are written out"
      (let [fields [{:name "id", :base_type :type/Integer}]
            result (inventory/inventory "db" [(table "staging_finance" "t" fields) (table "staging_sales" "t" fields)])]
        (is (str/includes? (:inventory result) "\nstaging_finance, staging_sales:\n"))))))
