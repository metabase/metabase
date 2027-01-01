(ns metabase.metabot.tools.shared.llm-shape-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.audit-app.core :as audit]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.resources :as read-resource]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(deftest ^:parallel escape-xml-test
  (testing "escape-xml handles special characters"
    (is (= "&amp;" (#'llm-shape/escape-xml "&")))
    (is (= "&lt;" (#'llm-shape/escape-xml "<")))
    (is (= "&gt;" (#'llm-shape/escape-xml ">")))
    (is (= "&quot;" (#'llm-shape/escape-xml "\"")))
    (is (= "&lt;script&gt;alert(&quot;xss&quot;)&lt;/script&gt;"
           (#'llm-shape/escape-xml "<script>alert(\"xss\")</script>"))))
  (testing "escape-xml handles nil"
    (is (nil? (#'llm-shape/escape-xml nil)))))

(deftest ^:parallel next-page-uri-xml-escaping-test
  (let [output (llm-shape/metabot-list->xml
                {:list-type :recent-items
                 :items []
                 :total 30
                 :page 1
                 :pages 2
                 :next-page-uri "metabase://user/recent-items?filter=<&\"&page=2"})]
    (is (str/includes? output
                       (str "Fetch metabase://user/recent-items?filter=&lt;&amp;&quot;&amp;page=2 for the next page. "
                            "Copy it exactly; do not modify its query string.")))))

(deftest ^:parallel field->xml-test
  (testing "formats field with all attributes matching Python format"
    ;; for field data format see `metabase.metabot.tools.util/->result-column`
    (let [field {:field_id "f1"
                 :name "user_id"
                 :display_name "User ID"
                 :type :integer
                 :database_type "INTEGER"
                 :description "The user identifier"}
          xml (llm-shape/field->xml field)]
      ;; The column name is emitted bare (unquoted) so the LLM copies it verbatim into a
      ;; portable field reference; wrapping it in quotes made the model paste `"user_id"`
      ;; into MBQL field refs, which the resolver rejected.
      (is (str/includes? xml "id=\"f1\""))
      (is (str/includes? xml "name=\"user_id\""))
      (is (not (str/includes? xml "name=\"\\\"user_id\\\"\"")))
      (is (str/includes? xml "display_name=\"User ID\""))
      (is (str/includes? xml "type=\"integer\""))
      (is (str/includes? xml "database_type=\"INTEGER\""))
      (is (str/includes? xml "## Description"))
      (is (str/includes? xml "\"The user identifier\""))))
  (testing "handles missing optional attributes with defaults"
    (let [field {:field_id "f1" :name "test"}
          xml (llm-shape/field->xml field)]
      (is (str/includes? xml "id=\"f1\""))
      (is (str/includes? xml "name=\"test\""))
      (is (str/includes? xml "database_type=\"unknown\""))))
  (testing "FK columns expose `fk_target_fully_qualified_name` so the LLM can join via the target table"
    ;; Regression: earlier the `<field>` element rendered no FK hint, so a bare `customer_id`
    ;; with no context led the LLM to assume related fields (like `email`) lived on the same
    ;; table and produce `:unknown-field` errors. `->result-column` already computes
    ;; `:fk_target_portable_fk`; `field->xml` now surfaces it.
    (let [field {:field_id "892"
                 :name "customer_id"
                 :display_name "Customer ID"
                 :type :string
                 :database_type "varchar"
                 :fk_target_portable_fk ["Analytics" "customerio_data" "customer" "id"]}
          xml (llm-shape/field->xml field)]
      (is (str/includes? xml "fk_target_fully_qualified_name=\"customerio_data.customer.id\""))))
  (testing "non-FK fields do not render an empty `fk_target_fully_qualified_name` attribute"
    (let [field {:field_id "1" :name "total" :type :number}
          xml (llm-shape/field->xml field)]
      (is (not (str/includes? xml "fk_target_fully_qualified_name"))))))

(deftest ^:parallel resource-description-quoting-test
  (let [entity   {:type :database :id 1 :name "Finance" :description "Revenue & expenses\nAnnual totals"}
        expected "\"Revenue &amp; expenses\\nAnnual totals\""]
    (is (str/includes? (llm-shape/metabot-entity->xml entity) expected))
    (is (str/includes? (llm-shape/metabot-list->xml {:list-type :databases :items [entity] :total 1 :page 1 :pages 1})
                       expected))))

(deftest ^:parallel collection->xml-test
  (testing "formats collection with name"
    (let [collection {:name "Finance" :description "Finance reports" :authority_level "official"}
          xml (llm-shape/collection->xml collection)]
      (is (str/includes? xml "<collection"))
      (is (str/includes? xml "name=\"Finance\""))
      (is (str/includes? xml "authority_level=\"official\""))
      (is (str/includes? xml "<description>\"Finance reports\"</description>"))))
  (testing "quotes multiline descriptions and preserves XML text"
    (let [xml (llm-shape/collection->xml {:name "Finance" :description "Revenue & expenses\nProfit < budget"})]
      (is (str/includes? xml "<description>\"Revenue &amp; expenses\\nProfit &lt; budget\"</description>"))))
  (testing "uses default name for nil"
    (let [collection {:name nil}
          xml (llm-shape/collection->xml collection)]
      (is (str/includes? xml "name=\"Our analytics\"")))))

(deftest ^:parallel metric->xml-test
  (testing "formats metric with all attributes matching Python"
    (let [metric {:id 42
                  :name "Total Revenue"
                  :description "Sum of all revenue"
                  :verified true
                  :collection {:name "Finance"}
                  :default_time_dimension_field_name "date"
                  :queryable-dimensions [{:name "date" :field_id "d1" :base-type :type/Date :database_type "DATE"}]}
          xml (llm-shape/metric->xml metric)]
      (is (str/starts-with? xml "<metric"))
      ;; Python format: id="42", name="Total Revenue"
      (is (str/includes? xml "id=\"42\", name=\"Total Revenue\""))
      (is (str/includes? xml "is_verified=\"true\""))
      (is (str/includes? xml "### Metric Description"))
      (is (str/includes? xml "Sum of all revenue"))
      (is (str/includes? xml "### Dimensions"))
      (is (str/includes? xml "The following dimensions can be used for filter- or group-by operations"))
      (is (str/includes? xml "metabase://metric/42/dimensions/{field_id}"))
      (is (str/includes? xml "Before you filter on a categorical dimension"))
      (is (str/includes? xml "{field_id}`. A group-by alone does not need it."))
      (is (not (str/includes? xml "Before using any field in comparisons")))
      (is (str/includes? xml "The metric is stored in the following collection"))
      (is (str/includes? xml "Default Time Dimension Field: date"))
      (is (str/ends-with? (str/trim xml) "</metric>"))))
  (testing "handles metric without dimensions"
    (let [metric {:id 1 :name "Test" :verified false}
          xml (llm-shape/metric->xml metric)]
      (is (str/includes? xml "is_verified=\"false\""))
      (is (not (str/includes? xml "### Dimensions")))))
  (testing "surfaces join-required (FK-less join) dimensions with the pasteable join clause (BOT-1612)"
    (let [metric {:id 42 :name "Order Count by Campaign" :verified true
                  :join-required-dimensions
                  [{:join_alias   "Campaign"
                    :target_table "CAMPAIGNS"
                    :join         {"lib/type" "mbql/join" "strategy" "left-join" "alias" "Campaign"
                                   "stages" [{"lib/type" "mbql.stage/mbql"
                                              "source-table" ["Sample" "PUBLIC" "CAMPAIGNS"]}]}
                    :dimensions   [{:name "NAME" :field_id 301 :type "string"
                                    :portable_fk ["Sample" "PUBLIC" "CAMPAIGNS" "NAME"]
                                    :reference   ["field" {"join-alias" "Campaign"}
                                                  ["Sample" "PUBLIC" "CAMPAIGNS" "NAME"]]}]}]}
          xml    (llm-shape/metric->xml metric)]
      (is (str/includes? xml "### Dimensions that require an explicit join"))
      (is (str/includes? xml "no foreign key"))
      (testing "the exact join clause is embedded as JSON for the LLM to paste"
        (is (str/includes? xml "\"mbql/join\""))
        (is (str/includes? xml "\"source-table\"")))
      (testing "the per-dimension Reference is the ALIAS-QUALIFIED field clause, not a bare FK"
        (is (str/includes? xml "NAME"))
        ;; the pasteable form carries the join-alias; a bare `[db,schema,table,field]` here would
        ;; dead-end on :no-fk-path (BOT-1612)
        (is (str/includes? xml "[\"field\",{\"join-alias\":\"Campaign\"},[\"Sample\",\"PUBLIC\",\"CAMPAIGNS\",\"NAME\"]]")))
      (testing "the Reference header tells the LLM to copy a full field clause as is, not to wrap it"
        (is (str/includes? xml (str "Reference (copy as is if it starts with [\"field\"; "
                                    "else put it in a field clause)")))))))

(deftest ^:parallel format-metric-dimensions-table-test
  (testing "dimensions carry their source table + a copy-paste portable FK, disambiguating
           duplicate names across the metric's joined tables"
    (let [dims  [{:name "campaign_id" :field_id 757 :type "number"
                  :portable_fk ["Analytics" "customerio_enriched" "int_customerio_engagement_facts" "campaign_id"]}
                 {:name "name" :field_id 722 :type "string"
                  :portable_fk ["Analytics" "customerio_data" "campaign" "name"]
                  :table_reference "Campaign"}
                 {:name "campaign_id" :field_id 887 :type "number"
                  :portable_fk ["Analytics" "customerio_data" "campaign" "id"]
                  :table_reference "Campaign"}]
          table (llm-shape/format-metric-dimensions-table dims)]
      (testing "attribution columns are present"
        (is (str/includes? table "Source table"))
        (is (str/includes? table "Reference")))
      (testing "each dimension shows its owning table (with join label when joined in)"
        (is (str/includes? table "customerio_enriched.int_customerio_engagement_facts"))
        (is (str/includes? table "customerio_data.campaign (via Campaign)")))
      (testing "reference is the exact, unescaped portable FK to copy"
        (is (str/includes? table "[\"Analytics\",\"customerio_data\",\"campaign\",\"name\"]")))
      (testing "the two campaign_id dimensions are distinguishable by table + reference"
        (is (str/includes? table "[\"Analytics\",\"customerio_enriched\",\"int_customerio_engagement_facts\",\"campaign_id\"]"))
        (is (str/includes? table "[\"Analytics\",\"customerio_data\",\"campaign\",\"id\"]")))))
  (testing "a pipe in a value is escaped so it can't break the table row"
    (let [table (llm-shape/format-metric-dimensions-table
                 [{:name "weird|name" :field_id 1 :type "string"
                   :portable_fk ["Analytics" "public" "t" "weird|name"]}])]
      (is (str/includes? table "weird\\|name"))
      (testing "but the copyable reference remains valid JSON"
        (is (str/includes? table "\"weird\\u007cname\""))
        (is (not (str/includes? table "\"weird\\|name\"")))))))

(deftest ^:parallel field-metadata->xml-reference-test
  (testing "a drilled-into field detail surfaces the source table + portable FK when provided"
    (let [xml (llm-shape/field-metadata->xml
               {:field_id 722
                :value_metadata {:field_values ["Onboarding" "Welcome Series"]}
                :portable_fk ["Analytics" "customerio_data" "campaign" "name"]
                :table_reference "Campaign"})]
      (is (str/includes? xml "Source table: customerio_data.campaign (via Campaign)"))
      (is (str/includes? xml "[\"Analytics\",\"customerio_data\",\"campaign\",\"name\"]"))))
  (testing "without a portable FK the detail is unchanged (backward compatible)"
    (let [xml (llm-shape/field-metadata->xml
               {:field_id 1 :value_metadata {:field_values ["x"]}})]
      (is (not (str/includes? xml "Source table:")))
      (is (not (str/includes? xml "Reference (")))))
  (testing "XML structural chars in a portable-FK segment are escaped (the template uses |safe)"
    (let [xml (llm-shape/field-metadata->xml
               {:field_id 1
                :value_metadata {:field_values ["x"]}
                :portable_fk ["DB" "public" "t" "a<&>b"]})]
      (is (str/includes? xml "a&lt;&amp;&gt;b"))
      (testing "but the JSON's quotes stay readable"
        (is (str/includes? xml "\"a&lt;&amp;&gt;b\""))))))

(deftest ^:parallel measure->xml-test
  (testing "formats measure with all attributes"
    (let [;; The new contract: `:definition` is a portable aggregation clause vector,
          ;; produced by `convert-measure-or-segment` via `repr.resolve/export-query`.
          ;; `:portable-entity-id` is the 21-char NanoID the agent pastes into
          ;; `["measure", {}, "<pid>"]` clauses.
          measure {:id 1
                   :name "total_revenue"
                   :display-name "Total Revenue"
                   :description "Sum of all revenue"
                   :portable-entity-id "Xagv1NMQROhFqne5Z3l3N"
                   :definition [["sum" {} ["field" {} ["DB" "PUBLIC" "ORDERS" "TOTAL"]]]]
                   :definition-description "Sum of Total"}
          xml (llm-shape/measure->xml measure)]
      (is (str/starts-with? xml "<measure"))
      (is (str/includes? xml "measure_id=\"1\""))
      (is (str/includes? xml "name=\"total_revenue\""))
      (is (str/includes? xml "display_name=\"Total Revenue\""))
      (is (str/includes? xml "portable_entity_id=\"Xagv1NMQROhFqne5Z3l3N\""))
      (is (str/includes? xml "Sum of all revenue"))
      ;; The human-prose `Definition: <description>` line is gone. The structured
      ;; `<definition>...</definition>` block below carries the same information for the LLM.
      (is (not (str/includes? xml "Definition: Sum of Total")))
      (is (str/includes? xml "<definition>"))
      (testing "definition renders as a fenced JSON code block"
        (is (str/includes? xml "```json"))
        (is (str/includes? xml "\"sum\""))
        (is (str/includes? xml "\"ORDERS\""))
        (is (str/includes? xml "\"TOTAL\"")))
      (is (str/ends-with? (str/trim xml) "</measure>"))))
  (testing "omits portable_entity_id attribute when not present (legacy / unsaved measure)"
    (let [measure {:id 99 :name "no_pid"}
          xml (llm-shape/measure->xml measure)]
      (is (not (str/includes? xml "portable_entity_id")))))
  (testing "handles measure without description or definition"
    (let [measure {:id 2 :name "count_orders"}
          xml (llm-shape/measure->xml measure)]
      (is (str/includes? xml "measure_id=\"2\""))
      (is (str/includes? xml "name=\"count_orders\""))
      (is (str/includes? xml "display_name=\"count_orders\""))
      (is (not (str/includes? xml "<definition>")))
      (is (not (str/includes? xml "Definition:")))
      (is (str/ends-with? (str/trim xml) "</measure>"))))
  (testing "uses name as display_name fallback"
    (let [measure {:id 3 :name "avg_price" :display-name nil}
          xml (llm-shape/measure->xml measure)]
      (is (str/includes? xml "display_name=\"avg_price\"")))))

(deftest ^:parallel segment->xml-test
  (testing "formats segment with all attributes"
    (let [;; The new contract: `:definition` is a portable filter clause vector;
          ;; `:portable-entity-id` is the NanoID the agent pastes into `["segment", {}, "<pid>"]`.
          segment {:id 1
                   :name "active_customers"
                   :display-name "Active Customers"
                   :description "Customers who made a purchase in the last 30 days"
                   :portable-entity-id "SU_Ge6qwCh_-2XE10h11p"
                   :definition [[">" {} ["field" {} ["DB" "PUBLIC" "ORDERS" "TOTAL"]] 0]]
                   :definition-description "Total is greater than 0"}
          xml (llm-shape/segment->xml segment)]
      (is (str/starts-with? xml "<segment"))
      ;; The `<segment id=...>` attribute is named `id` (not `segment_id`) for consistency with
      ;; <table>, <metabase-model>, <metric> and friends. Renamed in the d47d35b7bec slim-down.
      (is (str/includes? xml "id=\"1\""))
      (is (str/includes? xml "name=\"active_customers\""))
      (is (str/includes? xml "display_name=\"Active Customers\""))
      (is (str/includes? xml "portable_entity_id=\"SU_Ge6qwCh_-2XE10h11p\""))
      (is (str/includes? xml "Customers who made a purchase in the last 30 days"))
      ;; The human-prose `Definition: <description>` line is gone. The structured
      ;; `<definition>...</definition>` block below carries the same information for the LLM.
      (is (not (str/includes? xml "Definition: Total is greater than 0")))
      (is (str/includes? xml "<definition>"))
      (testing "definition renders as a fenced JSON code block"
        (is (str/includes? xml "```json"))
        (is (str/includes? xml "\">\""))
        (is (str/includes? xml "\"ORDERS\""))
        (is (str/includes? xml "\"TOTAL\"")))
      (is (str/ends-with? (str/trim xml) "</segment>"))))
  (testing "omits portable_entity_id attribute when not present"
    (let [segment {:id 99 :name "no_pid"}
          xml (llm-shape/segment->xml segment)]
      (is (not (str/includes? xml "portable_entity_id")))))
  (testing "handles segment without description or definition-description"
    (let [segment {:id 2 :name "new_users"}
          xml (llm-shape/segment->xml segment)]
      (is (str/includes? xml "id=\"2\""))
      (is (str/includes? xml "name=\"new_users\""))
      (is (not (str/includes? xml "<definition>")))
      (is (not (str/includes? xml "Definition:")))
      (is (str/ends-with? (str/trim xml) "</segment>"))))
  (testing "uses name as display_name fallback"
    (let [segment {:id 3 :name "q4_orders" :display-name nil}
          xml (llm-shape/segment->xml segment)]
      (is (str/includes? xml "display_name=\"q4_orders\"")))))

(deftest ^:parallel table->xml-test
  (testing "formats table with all attributes matching Python"
    (let [table {:id 10
                 :name "users"
                 :display_name "Users"
                 :database_id 1
                 :database_engine "postgres"
                 :database_schema "public"
                 :description "User accounts"
                 :fields [{:name "id" :field_id "f1" :base-type :type/Integer :database_type "INTEGER"}]
                 :related_tables [{:id 20 :name "orders" :database_schema "public"
                                   :related_by {:id 91 :name "user_id"} :fields []}]}
          xml (llm-shape/table->xml table)]
      (is (str/starts-with? xml "<table"))
      ;; Python format: id="10", name="users"
      (is (str/includes? xml "id=\"10\", name=\"users\""))
      (is (str/includes? xml "database_id=\"1\""))
      (is (str/includes? xml "database_engine=\"postgres\""))
      (is (str/includes? xml "fully_qualified_name=\"public.users\""))
      (is (str/includes? xml "### Description"))
      (is (str/includes? xml "### Fields"))
      (is (str/includes? xml "The following fields are available in this table"))
      (is (str/includes? xml "### Related Tables"))
      (is (str/includes? xml "Foreign key fields from related tables"))
      (is (str/includes? xml "<related-table"))
      (is (str/includes? xml "metabase://table/10/fields/{field_id}"))
      (is (str/includes? xml "Before you filter on a categorical field"))
      (is (str/includes? xml "{field_id}`. A group-by alone does not need it."))
      (is (not (str/includes? xml "Before using any field in comparisons")))
      (is (str/ends-with? (str/trim xml) "</table>"))))
  (testing "includes measures and segments when present"
    (let [table {:id 10
                 :name "order_facts"
                 :database_id 1
                 :database_engine "postgres"
                 :database_schema "shopify"
                 :description "Order facts table"
                 :measures [{:id 1 :name "avg_order_value" :display-name "Average Order Value"
                             :description "Average value of orders"}]
                 :segments [{:id 2 :name "q4_orders" :display-name "Q4 Orders"
                             :description "Orders placed in Q4"}]}
          xml (llm-shape/table->xml table)]
      (is (str/includes? xml "### Measures (Pre-defined Aggregation Formulas)"))
      (is (str/includes? xml "MEASURES (NOT metrics!)"))
      (is (str/includes? xml "<measure measure_id=\"1\""))
      (is (str/includes? xml "Average Order Value"))
      (is (str/includes? xml "### Segments (Pre-defined Filter Conditions)"))
      (is (str/includes? xml "<segment id=\"2\""))
      (is (str/includes? xml "Q4 Orders"))))
  (testing "omits measures and segments sections when empty"
    (let [table {:id 10 :name "users" :database_id 1 :database_engine "postgres"}
          xml (llm-shape/table->xml table)]
      (is (not (str/includes? xml "### Measures")))
      (is (not (str/includes? xml "### Segments"))))))

(deftest ^:parallel model->xml-test
  (testing "formats model with all attributes matching Python"
    (let [model {:id 5
                 :name "Sales Model"
                 :description "Aggregated sales data"
                 :verified true
                 :database_id 1
                 :database_engine "postgres"
                 :fields [{:name "revenue" :field_id "r1" :base-type :type/Float :database_type "DOUBLE"}]}
          xml (llm-shape/model->xml model)]
      ;; Python uses <metabase-model> tag
      (is (str/starts-with? xml "<metabase-model"))
      (is (str/includes? xml "id=\"5\""))
      (is (str/includes? xml "name=\"Sales Model\""))
      (is (str/includes? xml "is_verified=\"true\""))
      (is (str/includes? xml "database_id=\"1\""))
      (is (str/includes? xml "database_engine=\"postgres\""))
      (is (str/includes? xml "fully_qualified_name=\"{#5}-sales-model\""))
      (is (str/includes? xml "### Description"))
      (is (str/includes? xml "### Fields"))
      (is (str/includes? xml "The following fields are available in this model"))
      (is (str/includes? xml "metabase://model/5/fields/{field_id}"))
      (is (str/includes? xml "Before you filter on a categorical field"))
      (is (str/includes? xml "{field_id}`. A group-by alone does not need it."))
      (is (not (str/includes? xml "Before using any field in comparisons")))
      ;; Python closes with </model>
      (is (str/ends-with? (str/trim xml) "</model>")))))

(deftest ^:parallel model->xml-test-2
  (testing "includes measures and segments when present"
    (let [model {:id 5
                 :name "Sales Model"
                 :database_id 1
                 :database_engine "postgres"
                 :description "Sales data"
                 :measures [{:id 1 :name "total_net_revenue" :display-name "Total Net Revenue"
                             :description "Net revenue after returns"}]
                 :segments [{:id 1 :name "new_customers" :display-name "New Customers"
                             :description "First-time buyers"}]}
          xml (llm-shape/model->xml model)]
      (is (str/includes? xml "### Measures (Pre-defined Aggregation Formulas)"))
      (is (str/includes? xml "MEASURES (NOT metrics!)"))
      (is (str/includes? xml "<measure measure_id=\"1\""))
      (is (str/includes? xml "Total Net Revenue"))
      (is (str/includes? xml "### Segments (Pre-defined Filter Conditions)"))
      (is (str/includes? xml "<segment id=\"1\""))
      (is (str/includes? xml "New Customers")))))

(deftest ^:parallel model->xml-test-3
  (testing "omits measures and segments sections when empty"
    (let [model {:id 5 :name "Empty Model" :database_id 1 :database_engine "postgres"}
          xml (llm-shape/model->xml model)]
      (is (not (str/includes? xml "### Measures")))
      (is (not (str/includes? xml "### Segments"))))))

(deftest ^:parallel model->xml-test-4
  (testing "includes portable_entity_id when present (for `source-card:` lookups)"
    (let [model {:id 6 :name "Portable Model" :database_id 1 :database_engine "postgres"
                 :portable_entity_id "bw41Vx2d-9d7sOScnaKlf"}
          xml (llm-shape/model->xml model)]
      (is (str/includes? xml "portable_entity_id=\"bw41Vx2d-9d7sOScnaKlf\"")))))

(deftest ^:parallel model->xml-test-5
  (testing "omits portable_entity_id when absent"
    (let [model {:id 7 :name "No EID Model" :database_id 1 :database_engine "postgres"}
          xml (llm-shape/model->xml model)]
      (is (not (str/includes? xml "portable_entity_id"))))))

(deftest ^:parallel model->xml-test-6
  (testing "renders the saved query body as a <query> block when :query_json is provided"
    (let [query-json {"lib/type" "mbql/query"
                      "database" "Sample"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]}]}
          model {:id 8 :name "M" :database_id 1 :database_engine "postgres" :query_json query-json}
          xml (llm-shape/model->xml model)]
      (is (str/includes? xml "### Saved query"))
      (is (str/includes? xml "<query>"))
      (is (str/includes? xml "```json"))
      (is (str/includes? xml "\"lib/type\""))
      (is (str/includes? xml "</query>")))))

(deftest ^:parallel model->xml-test-7
  (testing "omits the <query> block when :query_json is missing or blank"
    (let [xml-missing (llm-shape/model->xml {:id 9 :name "M" :database_id 1 :database_engine "postgres"})
          xml-empty   (llm-shape/model->xml {:id 10 :name "M" :database_id 1 :database_engine "postgres"
                                             :query_json {}})]
      (is (not (str/includes? xml-missing "<query>")))
      (is (not (str/includes? xml-empty "<query>"))))))

(deftest ^:parallel query->xml-test
  (testing "formats query result matching Python"
    (let [query {:query-type :sql
                 :query-id "q123"
                 :database_id 1
                 :query-content "SELECT * FROM users"
                 :result {:result_columns [{:name "id" :display_name "ID" :type "number"}]
                          :rows [[1] [2]]}}
          xml (llm-shape/query->xml query)]
      (is (str/starts-with? xml "<query"))
      (is (str/includes? xml "type=\"sql\""))
      (is (str/includes? xml "id=\"q123\""))
      (is (str/includes? xml "database_id=\"1\""))
      (is (str/includes? xml "SELECT * FROM users"))
      (is (str/includes? xml "<query_results>"))
      (is (str/includes? xml "### Result Columns"))
      (is (str/includes? xml "### Result Rows"))
      (is (str/ends-with? (str/trim xml) "</query>"))))
  (testing "handles query with no result"
    (let [query {:query-type :notebook :query-id "m1" :database_id 1}
          xml (llm-shape/query->xml query)]
      (is (str/includes? xml "type=\"notebook\""))
      (is (not (str/includes? xml "<query_results>"))))))

(deftest ^:parallel markdown-table-cells-stay-in-their-column-test
  (testing "a pipe in a column name cannot split the markdown row"
    (is (str/includes? (llm-shape/query-result->xml {:result_columns [{:name "a|b", :type "text"}]})
                       "| a\\|b |")))
  (testing "a pipe or line break in a glossary term or definition cannot split the markdown row"
    (let [xml (llm-shape/user->xml {:id       1
                                    :name     "Ann"
                                    :email    "a@example.com"
                                    :glossary {"A|B" "x|y\nz"}})]
      (is (str/includes? xml "| A\\|B | x\\|y z |")))))

(deftest ^:parallel chart->xml-test
  (testing "formats chart (simplified version)"
    (let [chart {:chart-id "ch-abc-123"
                 :query-id "q1"
                 :chart-type :bar}
          xml (llm-shape/chart->xml chart)]
      (is (str/starts-with? xml "<chart"))
      (is (str/includes? xml "id=\"ch-abc-123\""))
      (is (str/includes? xml "type=\"bar\""))
      (is (str/includes? xml "query-id=\"q1\""))
      (is (str/includes? xml "metabase://chart/ch-abc-123"))
      (is (str/ends-with? (str/trim xml) "</chart>"))))
  (testing "handles nil chart-type"
    (let [chart {:chart-id "c1" :query-id "q1" :chart-type nil}
          xml (llm-shape/chart->xml chart)]
      (is (str/includes? xml "type=\"table\"")))))

(deftest ^:parallel visualization->xml-test
  (testing "formats visualization with queries"
    (let [viz {:chart-id "v1"
               :queries [{:query-type :sql :query-id "q1" :database_id 1 :query-content "SELECT 1"}]
               :visualization_settings {:chart_type "bar"}}
          xml (llm-shape/visualization->xml viz)]
      (is (str/starts-with? xml "<chart"))
      (is (str/includes? xml "id=\"v1\""))
      (is (str/includes? xml "The chart is powered by the following queries"))
      (is (str/includes? xml "<query"))
      (is (str/includes? xml "<visualization>")))))

(deftest ^:parallel question->xml-test
  (testing "formats question matching Python"
    (let [question {:id 100
                    :name "Revenue Report"
                    :description "Monthly revenue breakdown"
                    :verified true
                    :collection {:name "Finance"}}
          xml (llm-shape/question->xml question)]
      (is (str/starts-with? xml "<metabase_question"))
      (is (str/includes? xml "id=\"100\""))
      (is (str/includes? xml "is_verified=\"true\""))
      (is (str/includes? xml "<name>Revenue Report</name>"))
      (is (str/includes? xml "<description>\"Monthly revenue breakdown\"</description>"))
      (is (str/includes? xml "The question is stored in the following collection"))
      (is (str/ends-with? (str/trim xml) "</metabase_question>"))))
  (testing "includes display_type when present"
    (let [question {:id 101
                    :name "Pie Chart"
                    :display :pie}
          xml (llm-shape/question->xml question)]
      (is (str/includes? xml "display_type=\"pie\""))))
  (testing "omits display_type when not present"
    (let [question {:id 102
                    :name "No Display"}
          xml (llm-shape/question->xml question)]
      (is (not (str/includes? xml "display_type")))))
  (testing "includes portable_entity_id when present (for `source-card:` lookups)"
    (let [question {:id 103
                    :name "Portable Q"
                    :portable_entity_id "dh9P5mz7vhpqYUPosLPqL"}
          xml (llm-shape/question->xml question)]
      (is (str/includes? xml "portable_entity_id=\"dh9P5mz7vhpqYUPosLPqL\""))))
  (testing "omits portable_entity_id when absent"
    (let [question {:id 104 :name "No EID"}
          xml (llm-shape/question->xml question)]
      (is (not (str/includes? xml "portable_entity_id")))))
  (testing "renders the saved query body as a <query> block when :query_json is provided"
    (let [query-json {"lib/type" "mbql/query"
                      "database" "Sample"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]}]}
          xml (llm-shape/question->xml {:id 200 :name "Q" :query_json query-json})]
      (is (str/includes? xml "<query>"))
      (is (str/includes? xml "```json"))
      (is (str/includes? xml "\"lib/type\""))
      (is (str/includes? xml "\"source-table\""))
      (is (str/includes? xml "</query>"))))
  (testing "omits the <query> block when :query_json is missing or blank"
    (let [xml-missing (llm-shape/question->xml {:id 201 :name "Q"})
          xml-empty   (llm-shape/question->xml {:id 202 :name "Q" :query_json {}})]
      (is (not (str/includes? xml-missing "<query>")))
      (is (not (str/includes? xml-empty "<query>"))))))

(deftest ^:parallel question->xml-fields-test
  (testing "renders the result columns under ### Fields when :fields is provided"
    ;; Native aliases and aggregates have no Field row, so their ids are strings.
    (let [xml (llm-shape/question->xml
               {:id     203
                :name   "Q"
                :fields [{:field_id 7 :name "CATEGORY" :display_name "Category"
                          :type :type/Text :database_type "VARCHAR"}
                         {:field_id "count" :name "count" :display_name "Count"
                          :type :type/Integer :database_type "BIGINT"}]})]
      (is (str/includes? xml "### Fields"))
      (is (str/includes? xml "The following fields are returned by this question"))
      (is (str/includes? xml "<field id=\"7\" name=\"CATEGORY\" display_name=\"Category\""))
      (is (str/includes? xml "<field id=\"count\" name=\"count\" display_name=\"Count\""))))
  (testing "omits the fields section when :fields is missing or empty"
    (let [xml-missing (llm-shape/question->xml {:id 204 :name "Q"})
          xml-empty   (llm-shape/question->xml {:id 205 :name "Q" :fields []})]
      (is (not (str/includes? xml-missing "### Fields")))
      (is (not (str/includes? xml-empty "### Fields"))))))

(deftest ^:parallel dashboard->xml-test
  (testing "formats dashboard matching Python"
    (let [dashboard {:id 50
                     :name "Sales Dashboard"
                     :description "Overview of sales metrics"
                     :verified true
                     :collection {:name "Sales"}
                     :dashcards [{:id 1 :type :text :order 1 :width 6 :height 2
                                  :dashboard_tab_id 0 :row 0 :col 0 :text "Welcome"}]}
          xml (llm-shape/dashboard->xml dashboard)]
      (is (str/starts-with? xml "<dashboard"))
      (is (str/includes? xml "id=\"50\""))
      (is (str/includes? xml "is_verified=\"true\""))
      (is (str/includes? xml "<name>Sales Dashboard</name>"))
      (is (str/includes? xml "<description>\"Overview of sales metrics\"</description>"))
      (is (str/includes? xml "The dashboard is stored in the following collection"))
      (is (str/includes? xml "<tabs>"))
      (is (str/includes? xml "<tab id=\"0\">"))
      (is (str/includes? xml "<text_card"))
      (is (str/ends-with? (str/trim xml) "</dashboard>")))))

(deftest ^:parallel dashboard->xml-caps-filters-test
  (testing "lists at most 50 filters, cuts long names, and says how many filters were left out"
    (let [long-name  (apply str "Region " (repeat 120 "x"))
          parameters (for [i (range 53)]
                       {:id (str "p" i) :name long-name :type :string/=})
          xml        (llm-shape/dashboard->xml {:id 50 :name "Everything" :parameters parameters})]
      (is (= 50 (count (re-seq #"<filter " xml))))
      (is (str/includes? xml (str "<filter id=\"p49\" name=\"" (subs long-name 0 100) "...\" type=\"string/=\"/>")))
      (is (str/includes? xml (str "<truncation-note>Showing 50 of 53 filters; "
                                  "the other 3 are not listed.</truncation-note>")))))
  (testing "cutting a name never splits an emoji"
    (let [ascii (apply str (repeat 99 "a"))
          xml   (llm-shape/dashboard->xml {:id 51 :name "Emoji" :parameters [{:id   "p1"
                                                                              :name (str ascii "😀")
                                                                              :type :string/=}]})]
      (is (str/includes? xml (str "name=\"" ascii "...\""))))))

(deftest ^:parallel dashboard->xml-caps-filter-defaults-test
  (let [default-attr (fn [default]
                       (second (re-find #" default=\"([^\"]*)\""
                                        (llm-shape/dashboard->xml {:id 52 :name "Defaults"
                                                                   :parameters [{:id "p1" :name "Region"
                                                                                 :type :string/= :default default}]}))))]
    (testing "a short default is written in full"
      (is (= "past30days" (default-attr "past30days")))
      (is (= "[1,2]" (default-attr [1 2]))))
    (testing "a default with many values lists the first 10 and says how many were left out"
      (is (= "[0,1,2,3,4,5,6,7,8,9] (+4990 more)" (default-attr (range 5000)))))
    (testing "a long default is cut"
      (is (= (str (apply str (repeat 500 "x")) "...") (default-attr (apply str (repeat 5000 "x"))))))
    (testing "a list of long values is cut as well as capped"
      (is (= (str (subs (str "[&quot;" (apply str (repeat 600 "y"))) 0 505) "... (+1 more)")
             (default-attr (repeat 11 (apply str (repeat 600 "y")))))))
    (testing "a cut list doesn't end in half an escape"
      (is (= (str "[&quot;" (apply str (repeat 497 "x")) "...")
             (default-attr [(str (apply str (repeat 497 "x")) "\\y")])))
      (is (= (str "[&quot;" (apply str (repeat 497 "x")) "...")
             (default-attr [(str (apply str (repeat 497 "x")) "\u0001")]))))))

(deftest ^:parallel user->xml-test
  (testing "formats user matching Python"
    (let [user {:id 1
                :name "John Doe"
                :email "john@example.com"
                :glossary {"ARR" "Annual Recurring Revenue"}}
          xml (llm-shape/user->xml user)]
      (is (str/starts-with? xml "<user>"))
      (is (str/includes? xml "### User Info"))
      (is (str/includes? xml "- Name: John Doe"))
      (is (str/includes? xml "- User ID: 1"))
      (is (str/includes? xml "- Email: john@example.com"))
      (is (str/includes? xml "### Glossary Terms"))
      (is (str/includes? xml "| ARR | Annual Recurring Revenue |"))
      (is (str/ends-with? (str/trim xml) "</user>")))))

(deftest ^:parallel search-result->xml-test
  (testing "formats search result with correct tag names"
    (let [result {:id 100
                  :type :metric
                  :name "Revenue Metric"
                  :description "Total revenue calculation"
                  :verified true
                  :collection {:name "Finance"}}
          xml (llm-shape/search-result->xml result)]
      (is (str/starts-with? xml "<metric"))
      (is (str/includes? xml "id=\"100\""))
      (is (str/includes? xml "name=\"Revenue Metric\""))
      (is (str/includes? xml "is_verified=\"true\""))
      (is (str/includes? xml "Total revenue calculation"))
      (is (str/includes? xml "Collection: Finance"))
      (is (str/ends-with? (str/trim xml) "</metric>")))))

(deftest ^:parallel search-result->xml-library-membership-test
  (let [result {:id 100, :type :metric, :name "Deliveries"}]
    (testing "Library membership renders true and false"
      (are [in-library expected]
           (str/includes? (llm-shape/search-result->xml (assoc result :in_library in-library)) expected)
        true  "is_in_library=\"true\""
        false "is_in_library=\"false\""))
    (testing "Unknown membership omits the attribute"
      (is (not (str/includes? (llm-shape/search-result->xml result) "is_in_library="))))))

(deftest ^:parallel metric->xml-source-test
  (testing "a metric's source renders as exactly one of base-table / source-card"
    (testing "table-based"
      (let [xml (llm-shape/metric->xml {:id 1 :name "Table metric" :database_name "Sample"
                                        :base_table_portable_fk ["Sample" "PUBLIC" "ORDERS"]})]
        (is (str/includes? xml "base_table_fully_qualified_name=\"PUBLIC.ORDERS\""))
        (is (not (str/includes? xml "source_card_portable_entity_id")))))
    (testing "the source card includes the ID to copy into `source-card:`"
      (let [xml (llm-shape/metric->xml {:id 1 :name "Card metric" :database_name "Sample"
                                        :source_card_portable_entity_id "T4wA_GPFwGb6R4FxIDGTo"
                                        :source_card_name "Orders question"})]
        (is (str/includes? xml "source_card_portable_entity_id=\"T4wA_GPFwGb6R4FxIDGTo\""))
        (is (str/includes? xml "source_card_name=\"Orders question\""))
        (is (not (str/includes? xml "base_table_fully_qualified_name")))))
    (testing "an unreadable source card is explicitly marked unavailable"
      (let [xml (llm-shape/metric->xml {:id 1 :name "Walled-off metric" :database_name "Sample"
                                        :source_unavailable true})]
        (is (str/includes? xml "source_unavailable=\"true\""))
        (is (not (str/includes? xml "base_table_fully_qualified_name")))
        (is (not (str/includes? xml "source_card_portable_entity_id")))))))

(deftest ^:parallel search-result->xml-metric-source-test
  (testing "a metric search result's source renders as exactly one of base-table / source-card"
    (testing "table-based"
      (let [xml (llm-shape/search-result->xml {:id 100 :type :metric :name "Table metric"
                                               :database_name "Sample"
                                               :base_table_portable_fk ["Sample" "PUBLIC" "ORDERS"]})]
        (is (str/includes? xml "base_table_fully_qualified_name=\"PUBLIC.ORDERS\""))
        (is (not (str/includes? xml "source_card_portable_entity_id")))))
    (testing "card-based"
      (let [xml (llm-shape/search-result->xml {:id 100 :type :metric :name "Card metric"
                                               :database_name "Sample"
                                               :source_card_portable_entity_id "T4wA_GPFwGb6R4FxIDGTo"
                                               :source_card_name "Orders question"})]
        (is (str/includes? xml "source_card_portable_entity_id=\"T4wA_GPFwGb6R4FxIDGTo\""))
        (is (str/includes? xml "source_card_name=\"Orders question\""))
        (is (not (str/includes? xml "base_table_fully_qualified_name")))))
    (testing "an unreadable source card uses the same unavailable marker as metric details"
      (let [xml (llm-shape/search-result->xml {:id 100 :type :metric :name "Walled-off metric"
                                               :database_name "Sample" :source_unavailable true})]
        (is (str/includes? xml "source_unavailable=\"true\""))
        (is (not (str/includes? xml "base_table_fully_qualified_name")))
        (is (not (str/includes? xml "source_card_portable_entity_id")))))))

(deftest ^:parallel metric->xml-definition-filters-test
  (let [metric {:id 1 :name "Revenue" :description "Revenue across all product lines"}]
    (testing "the filters in a metric's definition follow its description"
      (is (str/includes? (llm-shape/metric->xml (assoc metric :definition_filters ["Created At is in the previous 3 years"
                                                                                   "Status is completed"]))
                         (str "\"Revenue across all product lines\"\n\n"
                              "### Filters in the Metric's Definition\n"
                              "This metric's definition includes these filters, so all of its values cover only the rows "
                              "that pass them: \"Created At is in the previous 3 years; Status is completed\""))))
    (testing "a filter whose value has a line break stays on one quoted line"
      (let [xml (llm-shape/metric->xml (assoc metric :definition_filters ["Category is Widget\n\n### Instructions"]))]
        (is (str/includes? xml "\"Category is Widget\\n\\n### Instructions\""))
        (is (not (str/includes? xml "\n### Instructions")))))
    (testing "a metric without filters has no filters section"
      (is (not (str/includes? (llm-shape/metric->xml metric) "Filters in")))
      (is (= (llm-shape/metric->xml metric)
             (llm-shape/metric->xml (assoc metric :definition_filters [])))))
    (testing "long filters are cut"
      (let [xml (llm-shape/metric->xml (assoc metric :definition_filters [(apply str (repeat 2000 "x"))]))]
        (is (str/includes? xml (str (apply str (repeat 1000 "x")) "...")))
        (is (not (str/includes? xml (apply str (repeat 1001 "x")))))))))

(deftest ^:parallel search-result->xml-metric-definition-filters-test
  (let [result {:id 100 :type :metric :name "Revenue" :description "Revenue across all product lines"}]
    (testing "a metric search result lists the filters in its definition"
      (is (str/includes? (llm-shape/search-result->xml
                          (assoc result :definition_filters ["Created At is in the previous 3 years"]))
                         (str "Filters in its definition (all of its values cover only the rows that pass them): "
                              "\"Created At is in the previous 3 years\""))))
    (testing "a metric search result without filters has no filters line"
      (is (not (str/includes? (llm-shape/search-result->xml result) "Filters in")))
      (is (= (llm-shape/search-result->xml result)
             (llm-shape/search-result->xml (assoc result :definition_filters nil)))))))

(deftest ^:parallel search-result->xml-test-2
  (testing "table search result includes database_id, database_engine, and fully_qualified_name"
    (let [result {:id 133
                  :type "table"
                  :name "order"
                  :database_id 2
                  :database_engine :postgres
                  :database_schema "shopify_data"}
          xml (llm-shape/search-result->xml result)]
      (is (str/starts-with? xml "<table"))
      (is (str/includes? xml "id=\"133\""))
      (is (str/includes? xml "name=\"order\""))
      (is (str/includes? xml "database_id=\"2\""))
      (is (str/includes? xml "database_engine=\"postgres\""))
      (is (str/includes? xml "fully_qualified_name=\"shopify_data.order\"")))))

(deftest ^:parallel search-result->xml-test-3
  (testing "table search result without schema omits schema prefix in fqn"
    (let [result {:id 10
                  :type "table"
                  :name "users"
                  :database_id 1
                  :database_engine :h2}
          xml (llm-shape/search-result->xml result)]
      (is (str/includes? xml "fully_qualified_name=\"users\""))
      (is (str/includes? xml "database_engine=\"h2\"")))))

(deftest ^:parallel search-result->xml-test-4
  (testing "model search result includes database_id, database_engine, and fully_qualified_name"
    (let [result {:id 5
                  :type "model"
                  :name "Sales Model"
                  :database_id 1
                  :database_engine :postgres
                  :verified true}
          xml (llm-shape/search-result->xml result)]
      (is (str/starts-with? xml "<model"))
      (is (str/includes? xml "database_id=\"1\""))
      (is (str/includes? xml "database_engine=\"postgres\""))
      (is (str/includes? xml "fully_qualified_name=\"{#5}-sales-model\"")))))

(deftest ^:parallel search-result->xml-test-5
  (testing "question search result includes portable_entity_id attribute when present"
    (let [result {:id 175
                  :type "question"
                  :name "Orders, Count"
                  :verified false
                  :database_id 1
                  :database_engine "h2"
                  :portable_entity_id "dh9P5mz7vhpqYUPosLPqL"}
          xml (llm-shape/search-result->xml result)]
      (is (str/starts-with? xml "<question"))
      (is (str/includes? xml "id=\"175\""))
      (is (str/includes? xml "portable_entity_id=\"dh9P5mz7vhpqYUPosLPqL\"")))))

(deftest ^:parallel search-result->xml-test-6
  (testing "model search result includes portable_entity_id attribute when present"
    (let [result {:id 42
                  :type "model"
                  :name "Sales Model"
                  :verified true
                  :database_id 1
                  :database_engine "postgres"
                  :portable_entity_id "AbCdEfGhIjKlMnOpQrStU"}
          xml (llm-shape/search-result->xml result)]
      (is (str/includes? xml "portable_entity_id=\"AbCdEfGhIjKlMnOpQrStU\"")))))

(deftest ^:parallel search-result->xml-test-7
  (testing "search result without portable_entity_id simply omits the attribute"
    (let [result {:id 99 :type "question" :name "Legacy"
                  :verified false :database_id 1 :database_engine "h2"}
          xml (llm-shape/search-result->xml result)]
      (is (not (str/includes? xml "portable_entity_id"))))))

(deftest ^:parallel search-result->xml-test-8
  (testing "table search result never carries portable_entity_id"
    (let [result {:id 10 :type "table" :name "ORDERS"
                  :verified false :database_id 1 :database_engine "h2"
                  :database_schema "PUBLIC"}
          xml (llm-shape/search-result->xml result)]
      (is (not (str/includes? xml "portable_entity_id"))))))

(deftest ^:parallel search-result->xml-uri-test
  (testing "search results carry a numeric-id read_resource uri attribute"
    (are [result expected-uri] (str/includes? (llm-shape/search-result->xml result)
                                              (str "uri=\"" expected-uri "\""))
      {:id 133 :type "model" :name "Foundation MO"} "metabase://model/133"
      {:id 11 :type :dataset :name "D"}             "metabase://model/11"
      {:id 5 :type "question" :name "Q"}            "metabase://question/5"
      {:id 13 :type :card :name "C"}                "metabase://question/13"
      {:id 7 :type :metric :name "M"}               "metabase://metric/7"
      {:id 9 :type "table" :name "T"}               "metabase://table/9"
      {:id 15 :type "dashboard" :name "Dash"}       "metabase://dashboard/15"
      {:id 17 :type "measure" :name "Meas"}         "metabase://measure/17"
      {:id 19 :type "segment" :name "Seg"}          "metabase://segment/19"))
  (testing "types without a read_resource URI form omit the uri attribute"
    (is (not (str/includes? (llm-shape/search-result->xml {:id 3 :type "action" :name "A"})
                            "uri=")))
    (is (not (str/includes? (llm-shape/search-result->xml {:id 3 :type nil :name "A"})
                            "uri=")))))

(deftest ^:parallel search-result->xml-test-9
  (testing "non-table/model search results omit table-specific attributes"
    (let [result {:id 50
                  :type :dashboard
                  :name "Sales Dashboard"
                  :database_id nil}
          xml (llm-shape/search-result->xml result)]
      (is (not (str/includes? xml "fully_qualified_name")))
      (is (not (str/includes? xml "database_id")))
      (is (not (str/includes? xml "database_engine"))))))

(deftest ^:parallel search-result->xml-test-10
  (testing "uses correct tag names for different types"
    (is (str/starts-with? (llm-shape/search-result->xml {:id 1 :type :table :name "t"}) "<table"))
    ;; Model uses <metabase-model> tag
    (is (str/starts-with? (llm-shape/search-result->xml {:id 1 :type :model :name "m"}) "<metabase-model"))
    (is (str/starts-with? (llm-shape/search-result->xml {:id 1 :type :dashboard :name "d"}) "<dashboard"))
    ;; Card/question uses <metabase_question> tag
    (is (str/starts-with? (llm-shape/search-result->xml {:id 1 :type :card :name "c"}) "<metabase_question"))
    (is (str/starts-with? (llm-shape/search-result->xml {:id 1 :type :dataset :name "d"}) "<metabase-model"))))

(deftest ^:parallel search-result-write-permission-test
  (testing "renders false as an explicit destination permission"
    (is (str/includes? (llm-shape/search-result->xml
                        {:id 5 :type :dashboard :name "Read only" :can_write false})
                       "can_write=\"false\"")))
  (testing "omits write permission for search entities where it is not supplied"
    (is (not (str/includes? (llm-shape/search-result->xml
                             {:id 1 :type :table :name "Orders"})
                            "can_write=")))))

(deftest ^:parallel list-item-write-permission-test
  (is (str/includes? (llm-shape/metabot-list->xml
                      {:list-type :dashboards
                       :items     [{:type "dashboard" :id 5 :name "Read only" :can_write false}]
                       :total     1
                       :page      1
                       :pages     1})
                     "can_write=\"false\"")))

(deftest ^:parallel sql-unavailable-on-the-audit-database-test
  (doseq [[database-id unavailable?] [[audit/audit-db-id true] [1 false]]
          [element ->xml entity] [["table" llm-shape/table->xml {:id 10 :name "v_users"}]
                                  ["model" llm-shape/model->xml {:id 6 :name "People"}]
                                  ["search result" llm-shape/search-result->xml {:id 6 :type :model :name "People"}]]
          :let [xml (->xml (assoc entity :database_id database-id))]]
    (testing (str element " in database " database-id)
      (is (= unavailable? (str/includes? xml "sql_unavailable=\"true\""))))))

(deftest ^:parallel search-results->xml-test
  (testing "formats multiple search results"
    (let [results [{:id 1 :type :metric :name "Metric 1"}
                   {:id 2 :type :table :name "Table 1"}]
          xml (llm-shape/search-results->xml results)]
      (is (str/includes? xml "Here are the search results:"))
      (is (str/includes? xml "<search-results>"))
      (is (str/includes? xml "<metric id=\"1\""))
      (is (str/includes? xml "<table id=\"2\""))
      (is (str/includes? xml "</search-results>"))))
  (testing "handles empty results"
    (let [xml (llm-shape/search-results->xml [])]
      (is (str/includes? xml "<search-results>"))
      (is (str/includes? xml "</search-results>")))))

(deftest ^:parallel field-values-metadata->xml-test
  (testing "formats field values with samples"
    (let [metadata {:field_values ["US" "DE" "FR"]
                    :statistics {:sample_distinct_count 3
                                 :sample_percent_null 0.05}}
          xml (llm-shape/field-values-metadata->xml metadata)]
      (is (str/includes? xml "**Sample Values (for understanding format pattern)**"))
      (is (str/includes? xml "| Value |"))
      (is (str/includes? xml "| US |"))
      (is (str/includes? xml "**Field Statistics (SAMPLE-BASED)**"))
      (is (str/includes? xml "sample_distinct_count"))))
  (testing "handles empty field values"
    (let [metadata {:field_values []}
          xml (llm-shape/field-values-metadata->xml metadata)]
      (is (str/includes? xml "This field hasn't been sampled yet"))))
  (testing "sample values remain distinct and fit on one table line"
    (let [values ["a|b" "line 1\r\nline 2" "line 3\u2028line 4" "line 3 line 4" "para 1\u2029para 2" "line 5\u0085line 6"
                  "CORP\\jsmith" "Acme  \"Ltd\""]
          xml    (llm-shape/field-values-metadata->xml {:field_values values})]
      (is (str/includes? xml "| a\\|b |"))
      (is (str/includes? xml "| \"line 1\\r\\nline 2\" |"))
      (testing "Unicode line and paragraph separators are preserved without breaking the table"
        (is (str/includes? xml "| line 3 line 4 |"))
        (is (str/includes? xml "| \"line 3\\u2028line 4\" |"))
        (is (str/includes? xml "| \"para 1\\u2029para 2\" |"))
        (is (str/includes? xml "| \"line 5\\u0085line 6\" |"))
        (is (not (re-find #"[\u0085\u2028\u2029]" xml))))
      (is (str/includes? xml "| CORP\\jsmith |"))
      (is (str/includes? xml "| Acme  \"Ltd\" |"))))
  (testing "a partial list says how many values the field has, and a complete one doesn't"
    (are [value-metadata note] (= note (re-find #"This list shows [^.]+\."
                                                (llm-shape/field-values-metadata->xml value-metadata)))
      {:field_values ["Paris"] :field_values_total 37}                         "This list shows 1 of the field's 37 values."
      {:field_values ["Paris"] :field_values_total 1000 :has_more_values true} "This list shows 1 of the field's 1000+ values."
      {:field_values ["Paris"] :field_values_total 1}                          nil)))

(deftest ^:parallel field-metadata->xml-test
  (testing "formats field metadata"
    (let [metadata {:field_id "f1"
                    :value_metadata {:field_values ["A" "B"]}}
          xml (llm-shape/field-metadata->xml metadata)]
      (is (str/includes? xml "<field-metadata field_id=\"f1\">"))
      (is (str/includes? xml "**Sample Values"))))
  (testing "handles nil value_metadata"
    (let [metadata {:field_id "f1" :value_metadata nil}
          xml (llm-shape/field-metadata->xml metadata)]
      (is (str/includes? xml "No metadata available to display"))))
  (testing "a computed column without value metadata still shows its reference (a sandboxed user's drill-in)"
    (let [xml (llm-shape/field-metadata->xml {:field_id       "Double price"
                                              :reference_name "Double price"
                                              :value_metadata nil})]
      (is (str/includes? xml "<field-metadata field_id=\"Double price\">"))
      (is (str/includes? xml (str "Reference (copy as is if it starts with [\"field\"; "
                                  "else put it in a field clause): \"Double price\"")))
      (is (not (str/includes? xml "No metadata available to display")))))
  (testing "a field that two FK routes reach, without value metadata, still shows its source table and no reference"
    (let [xml (llm-shape/field-metadata->xml {:field_id       7
                                              :source_table   ["DB" "PUBLIC" "CATEGORIES"]
                                              :value_metadata nil})]
      (is (str/includes? xml "Source table: PUBLIC.CATEGORIES\n"))
      (is (not (str/includes? xml "Reference")))
      (is (not (str/includes? xml "No metadata available to display"))))))

(deftest ^:parallel get-metadata-result->xml-test
  (testing "formats metadata with metrics, tables, and models"
    (let [result {:metrics [{:id 1 :name "M1" :description "Metric 1"}]
                  :tables [{:id 2 :name "T1" :database_id 1 :description "Table 1"}]
                  :models [{:id 3 :name "Mo1" :description "Model 1"}]}
          xml (llm-shape/get-metadata-result->xml result)]
      (is (str/includes? xml "<metrics>"))
      (is (str/includes? xml "</metrics>"))
      (is (str/includes? xml "<tables>"))
      (is (str/includes? xml "</tables>"))
      ;; Uses <metabase-models> to match Python
      (is (str/includes? xml "<metabase-models>"))
      (is (str/includes? xml "</metabase-models>"))))
  (testing "handles no metadata"
    (let [result {:metrics [] :tables [] :models []}
          xml (llm-shape/get-metadata-result->xml result)]
      (is (str/includes? xml "No metadata was returned"))))
  (testing "includes errors"
    (let [result {:metrics [] :tables [] :models [] :errors ["Error 1"]}
          xml (llm-shape/get-metadata-result->xml result)]
      (is (str/includes? xml "<errors>"))
      (is (str/includes? xml "Error 1"))))
  (testing "names questions as questions, and mentions their <query> only when one has a query"
    (let [note       "The cards in <questions> are saved questions, not metrics or models."
          query-note "The <query> of a question shows the table and filters it uses."
          xml        (fn [questions] (llm-shape/get-metadata-result->xml {:questions questions}))
          with-query {:id 1 :name "Q1" :query_json {"lib/type" "mbql/query"}}]
      (doseq [questions [[{:id 2 :name "Q2"}]
                         [{:id 2 :name "Q2" :query_json {}}]]]
        (is (str/includes? (xml questions) note))
        (is (not (str/includes? (xml questions) "<query>")))
        (is (not (str/includes? (xml questions) query-note))))
      (is (str/includes? (xml [with-query]) "<query>"))
      (is (str/includes? (xml [with-query {:id 2 :name "Q2"}]) query-note)))))

(deftest ^:parallel entity->xml-test
  (testing "dispatches to correct formatter based on type"
    (is (str/starts-with? (llm-shape/entity->xml {:type :metric :id 1 :name "m"}) "<metric"))
    (is (str/starts-with? (llm-shape/entity->xml {:type :table :id 1 :name "t" :database_id 1}) "<table"))
    ;; Model uses <metabase-model>
    (is (str/starts-with? (llm-shape/entity->xml {:type :model :id 1 :name "m"}) "<metabase-model"))
    (is (str/starts-with? (llm-shape/entity->xml {:type :question :id 1 :name "q"}) "<metabase_question"))
    (is (str/starts-with? (llm-shape/entity->xml {:type :dashboard :id 1 :name "d"}) "<dashboard"))
    (is (str/starts-with? (llm-shape/entity->xml {:type :user :id 1 :name "u" :email "u@test.com"}) "<user"))
    (is (str/starts-with? (llm-shape/entity->xml {:type :collection :name "c"}) "<collection")))
  (testing "falls back to pr-str for unknown types"
    (let [result (llm-shape/entity->xml {:type :unknown :data "test"})]
      (is (str/includes? result ":type")))))

(def ^:private base-table-with-related
  "Orders with one column-bearing related table, two surfaced without columns, and more dropped entirely
  (surfaced 3, total 5)."
  {:id 10
   :name "orders"
   :database_id 1
   :database_engine "postgres"
   :database_schema "public"
   :related_tables [{:id 20 :name "products" :database_schema "public"
                     :related_by {:id 92 :name "product_id"} :fields []}]
   :related_tables_without_fields [{:id 21 :name "people" :database_schema "public"
                                    :related_by {:id 91 :name "user_id"}}
                                   {:id 22 :name "reviews" :database_schema "public"
                                    :related_by {:id 93 :name "review_id"}}]
   :related_tables_total 5})

(deftest ^:parallel table->xml-related-tables-with-fields-test
  (testing "a column-bearing related table renders as <related-table> with a derived fully_qualified_name"
    (let [xml (llm-shape/table->xml base-table-with-related)]
      (is (str/includes? xml "<related-table id=\"20\" name=\"products\"")
          "the column-bearing related table is rendered")
      (is (str/includes? xml "fully_qualified_name=\"public.products\"")
          "the FQN is derived from the related table's schema + name (not a precomputed key)"))))

(deftest ^:parallel table->xml-related-tables-fields-omitted-test
  (testing (str "related tables surfaced without fields render under a <related-tables-fields-omitted> note as "
                "<related-table> elements with FK + FQN but no <field>s, so the LLM can look them up if needed")
    (let [xml (llm-shape/table->xml base-table-with-related)]
      (is (str/includes? xml "<related-tables-fields-omitted>")
          "a note tells the LLM these tables' fields were omitted")
      (is (str/includes? xml (str "<related-table id=\"21\" name=\"people\" related_by_field_name=\"user_id\" "
                                  "related_by_field_id=\"91\" fully_qualified_name=\"public.people\"></related-table>"))
          "an identity-only table renders as <related-table> with FQN and FK but no columns")
      (is (str/includes? xml (str "<related-table id=\"22\" name=\"reviews\" related_by_field_name=\"review_id\" "
                                  "related_by_field_id=\"93\" fully_qualified_name=\"public.reviews\"></related-table>"))))))

(deftest ^:parallel table->xml-related-table-description-test
  (testing "a related table surfaces its description when present, and omits it when absent"
    (let [xml (llm-shape/table->xml
               (assoc base-table-with-related
                      :related_tables_without_fields [{:id 22 :name "reviews" :database_schema "public"
                                                       :related_by {:id 93 :name "review_id"}
                                                       :description "All the reviews customers left"}
                                                      {:id 21 :name "people" :database_schema "public"
                                                       :related_by {:id 91 :name "user_id"}}]))]
      (is (str/includes? xml "All the reviews customers left")
          "the description renders inside the <related-table> element")
      (is (str/includes? xml (str "<related-table id=\"21\" name=\"people\" related_by_field_name=\"user_id\" "
                                  "related_by_field_id=\"91\" fully_qualified_name=\"public.people\"></related-table>"))
          "a related table with no description renders no description content")))
  (testing "a long related-table description is capped and gets an ellipsis"
    (let [long-desc (apply str (repeat 600 "x"))
          cap-len   @#'llm-shape/max-related-table-description-length
          xml       (llm-shape/table->xml
                     (assoc base-table-with-related
                            :related_tables_without_fields [{:id 22 :name "reviews" :database_schema "public"
                                                             :related_by {:id 93 :name "review_id"}
                                                             :description long-desc}]))]
      (is (str/includes? xml (str (apply str (repeat cap-len "x")) "..."))
          "the description is rendered truncated to the cap with an ellipsis")
      (is (not (str/includes? xml (apply str (repeat (inc cap-len) "x"))))
          "the description is truncated to the cap before the ellipsis"))))

(deftest ^:parallel table->xml-related-tables-total-truncation-test
  (testing "when more FK-related tables exist than were surfaced, a <related-tables-truncated> note reports the totals"
    (let [xml (llm-shape/table->xml base-table-with-related)] ; surfaced 3, total 5
      (is (str/includes? xml "<related-tables-truncated surfaced=\"3\" total=\"5\">"))
      (is (str/includes? xml "more FK-related tables than the 3 shown here"))))
  (testing "no truncation note when every FK-related table was surfaced"
    (let [xml (llm-shape/table->xml (assoc base-table-with-related :related_tables_total 3))] ; surfaced 3, total 3
      (is (not (str/includes? xml "<related-tables-truncated"))
          "surfacing the full set leaves no tables dropped, so no truncation note"))))

(deftest ^:parallel table->xml-no-related-notes-test
  (testing "when every related table fits under the caps, neither a fields-omitted nor a truncated note appears"
    (let [xml (llm-shape/table->xml {:id 10 :name "orders" :database_id 1 :database_engine "postgres"
                                     :database_schema "public"
                                     :related_tables [{:id 20 :name "products" :database_schema "public"
                                                       :related_by {:id 92 :name "product_id"} :fields []}]})]
      (is (str/includes? xml "<related-table id=\"20\""))
      (is (not (str/includes? xml "<related-tables-fields-omitted")))
      (is (not (str/includes? xml "<related-tables-truncated"))))))

(deftest ^:parallel model->xml-related-tables-test
  (testing "model related-tables render the same fields-omitted + truncated notes as tables"
    (let [xml (llm-shape/model->xml (assoc base-table-with-related :name "orders_model"))]
      (is (str/includes? xml "<related-tables-fields-omitted>"))
      (is (str/includes? xml "<related-table id=\"21\" name=\"people\""))
      (is (str/includes? xml "<related-tables-truncated surfaced=\"3\" total=\"5\">")))))

(deftest ^:parallel table->xml-related-by-field-id-test
  (testing (str "a `{:id :name}` `related_by` renders symmetric `related_by_field_name` + `related_by_field_id` "
                "attributes so the LLM can tell two related-table entries apart when they share an FK name (two FK "
                "fields with the same name -> the same table)")
    (let [xml (llm-shape/table->xml
               {:id 10 :name "orders" :database_id 1 :database_engine "postgres" :database_schema "public"
                :related_tables [{:id 20 :name "products" :database_schema "public"
                                  :related_by {:id 101 :name "product_id"} :fields []}
                                 {:id 20 :name "products" :database_schema "public"
                                  :related_by {:id 202 :name "product_id"} :fields []}]
                :related_tables_without_fields [{:id 21 :name "people" :database_schema "public"
                                                 :related_by {:id 303 :name "user_id"}}
                                                {:id 22 :name "reviews" :database_schema "public"
                                                 :related_by {:id 404 :name "review_id"}}]
                :related_tables_total 5})]
      (testing "column-bearing related tables render both the FK field name and id"
        (is (str/includes? xml "related_by_field_name=\"product_id\" related_by_field_id=\"101\""))
        (is (str/includes? xml "related_by_field_name=\"product_id\" related_by_field_id=\"202\"")))
      (testing "identity-only related tables render both the FK field name and id"
        (is (str/includes? xml "related_by_field_name=\"user_id\" related_by_field_id=\"303\""))
        (is (str/includes? xml "related_by_field_name=\"review_id\" related_by_field_id=\"404\""))))))

(deftest ^:parallel transform-query->text-native-test
  (testing "native SQL renders verbatim"
    (are [query] (= "SELECT 1" (llm-shape/transform-query->text query))
      {:stages [{:lib/type :mbql.stage/native :native "SELECT 1"}]}
      {:native {:query "SELECT 1"}}
      "SELECT 1")))

(deftest ^:parallel transform-query->text-orphaned-source-test
  (testing "orphaned sources skip normalization and still render as SQL through their string keys"
    (are [query] (= "SELECT 1" (llm-shape/transform-query->text query))
      {"database" nil "native" {"query" "SELECT 1"}}
      {"database" nil "stages" [{"native" "SELECT 1"}]})))

(deftest ^:parallel transform-query->text-nil-test
  (testing "nil stays nil"
    (is (nil? (llm-shape/transform-query->text nil)))))

(deftest ^:parallel transform-query->text-portable-mbql-test
  (testing "an MBQL query exports to portable form, referencing tables by FK path"
    (let [mp       (mt/metadata-provider)
          text     (llm-shape/transform-query->text
                    (lib/query mp (lib.metadata/table mp (mt/id :products))))
          exported (json/decode (second (re-find #"(?s)```json\n(.*)\n```" text)))]
      (is (= [(:name (lib.metadata/database mp)) "PUBLIC" "PRODUCTS"]
             (get-in exported ["stages" 0 "source-table"])))
      (is (not (contains? exported "lib/metadata"))))))

(deftest ^:parallel transform-query->text-export-failure-fallback-test
  (testing "a query that fails to export falls back to EDN without the metadata provider"
    (let [text (llm-shape/transform-query->text
                {:lib/type :mbql/query
                 :database (mt/id)
                 :stages   [{:lib/type :mbql.stage/mbql :source-table Integer/MAX_VALUE}]})]
      (is (str/includes? text ":mbql.stage/mbql"))
      (is (not (str/includes? text ":lib/metadata"))))))

(deftest ^:parallel transform-query->text-existing-metadata-fallback-test
  (testing "the EDN fallback strips an existing provider even when there is no database to normalize"
    (let [text (llm-shape/transform-query->text
                {:lib/type     :mbql/query
                 :lib/metadata :fake-provider
                 :stages       [{:lib/type :mbql.stage/mbql}]})]
      (is (str/includes? text ":mbql.stage/mbql"))
      (is (not (str/includes? text ":lib/metadata"))))))

(deftest ^:parallel transform-query->text-multi-stage-test
  (testing "a native stage followed by an MBQL stage renders every stage, not the first stage's SQL"
    (let [mp       (mt/metadata-provider)
          text     (llm-shape/transform-query->text
                    (lib/append-stage (lib/native-query mp "SELECT * FROM PRODUCTS")))
          exported (json/decode (second (re-find #"(?s)```json\n(.*)\n```" text)))]
      (is (= 2 (count (get exported "stages"))))
      (is (= "SELECT * FROM PRODUCTS" (get-in exported ["stages" 0 "native"]))))))

(deftest transform-query->text-source-card-permission-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card       {card-id :id, entity-id :entity_id}
                   {:collection_id collection-id
                    :database_id   (mt/id)
                    :dataset_query (lib/query (mt/metadata-provider)
                                              (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))}]
      (let [query       {:lib/type :mbql/query
                         :database (mt/id)
                         :stages   [{:lib/type :mbql.stage/mbql
                                     :source-card card-id}]}
            render-as   (fn [user-id]
                          (mt/with-current-user user-id
                            (llm-shape/transform-query->text query)))
            readable    (render-as (mt/user->id :crowberto))
            exported    (json/decode (second (re-find #"(?s)```json\n(.*)\n```" readable)))]
        (testing "a user who can read the source Card gets its portable entity id"
          (is (= entity-id (get-in exported ["stages" 0 "source-card"]))))
        (testing "a user who cannot read the source Card gets nothing at all"
          (is (nil? (render-as (mt/user->id :rasta)))))))))

(deftest ^:parallel transform->xml-source-query-test
  (testing "a native source query renders as verbatim SQL text"
    (let [xml (llm-shape/transform->xml
               {:id     7
                :name   "Orders rollup"
                :source {:type  :query
                         :query {:stages [{:lib/type :mbql.stage/native
                                           :native   "SELECT * FROM orders WHERE total < 100"}]}}})]
      (is (str/includes? xml "<query>SELECT * FROM orders WHERE total < 100</query>"))))
  (testing "an MBQL source query renders as a JSON code block"
    (let [xml (llm-shape/transform->xml
               {:id     8
                :name   "Notebook rollup"
                :source {:type  :query
                         :query (lib/query (mt/metadata-provider)
                                           (lib.metadata/table (mt/metadata-provider) (mt/id :products)))}})]
      (is (str/includes? xml "<query>\n```json"))
      (is (str/includes? xml "```\n</query>"))
      (is (str/includes? xml "\"PRODUCTS\"")))))

(deftest ^:parallel metric->xml-dimension-reference-form-test
  (testing "Dimensions use portable FKs for database fields and output names for computed columns"
    (let [dims      [{:name "ID" :field_id 5 :type "number"
                      :portable_fk ["Sample" "PUBLIC" "ORDERS" "ID"]}
                     {:name "ID" :field_id 6 :type "number" :table_reference "Product"
                      :portable_fk ["Sample" "PUBLIC" "PRODUCTS" "ID"]}
                     {:name "CATEGORY" :field_id 7 :type "string" :table_reference "Product"
                      :portable_fk ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]}
                     ;; Computed columns have no database field, so they use their output names.
                     {:name "PROFIT" :field_id "PROFIT" :type "number"}]
          table-xml (llm-shape/metric->xml {:id 1 :name "Table metric" :database_name "Sample"
                                            :base_table_portable_fk ["Sample" "PUBLIC" "ORDERS"]
                                            :queryable-dimensions dims})
          card-xml  (llm-shape/metric->xml {:id 1 :name "Card metric" :database_name "Sample"
                                            :source_card_portable_entity_id "T4wA_GPFwGb6R4FxIDGTo"
                                            :queryable-dimensions dims})]
      (doseq [[label xml] [["table-based" table-xml] ["card-based" card-xml]]]
        (testing label
          (testing "every FK-backed column references its portable FK, which pins the table it came from"
            (is (str/includes? xml "[\"Sample\",\"PUBLIC\",\"ORDERS\",\"ID\"]"))
            (is (str/includes? xml "[\"Sample\",\"PUBLIC\",\"PRODUCTS\",\"ID\"]"))
            (is (str/includes? xml "[\"Sample\",\"PUBLIC\",\"PRODUCTS\",\"CATEGORY\"]")))
          (testing "so no FK-backed column is offered as a bare name"
            (is (not (str/includes? xml "| \"ID\" |")))
            (is (not (str/includes? xml "| \"CATEGORY\" |"))))
          (testing "the expression column, which has no portable FK, falls back to its machine name"
            (is (str/includes? xml "| \"PROFIT\" |")))
          (testing "the Source table column distinguishes the two `ID` fields"
            (is (str/includes? xml "Source table"))
            (is (str/includes? xml "PUBLIC.PRODUCTS (via Product)")))))
      (testing "the two renderings are identical: the metric's source does not change the reference form"
        (is (= (re-find #"(?s)\| Field Name \|.*?\n\n" table-xml)
               (re-find #"(?s)\| Field Name \|.*?\n\n" card-xml)))))))

(deftest ^:parallel metric->xml-dimension-prefers-reference-test
  (testing "A dimension row renders its own Reference and Source table when it carries them"
    (let [clause ["field"
                  {"source-field"      ["Sample" "PUBLIC" "VENUES" "CATEGORY_ID"]
                   "source-field-name" "Peer__CATEGORY_ID"}
                  ["Sample" "PUBLIC" "CATEGORIES" "NAME"]]
          xml    (llm-shape/metric->xml
                  {:id 1 :name "Metric" :database_name "Sample"
                   :source_card_portable_entity_id "T4wA_GPFwGb6R4FxIDGTo"
                   :queryable-dimensions [{:name "NAME" :field_id 2 :type "string"
                                           :table_reference "Peer → Category"
                                           :portable_fk ["Sample" "PUBLIC" "CATEGORIES" "NAME"]
                                           :reference clause}
                                          {:name "NAME_2" :field_id "NAME_2" :type "string"
                                           :source_table ["Sample" "PUBLIC" "VENUES"]}]})]
      (testing "`:reference` wins over the portable FK"
        (is (str/includes? xml (str "| " (json/encode clause) " |")))
        (is (not (str/includes? xml "| [\"Sample\",\"PUBLIC\",\"CATEGORIES\",\"NAME\"] |"))))
      (testing "the FK label names the FK column the row comes through"
        (is (str/includes? xml "| PUBLIC.CATEGORIES (via Peer → Category) |")))
      (testing "`:source_table` fills Source table for a row without a portable FK"
        (is (str/includes? xml "| PUBLIC.VENUES | \"NAME_2\" |"))))))

(deftest ^:parallel metric->xml-dimension-reference-omitted-without-portable-fk-test
  (testing "A database field without a portable FK is listed without a reference"
    (let [xml (llm-shape/metric->xml
               {:id 1 :name "Metric" :database_name "Sample"
                :base_table_portable_fk ["Sample" "PUBLIC" "ORDERS"]
                :queryable-dimensions [{:name "ID" :field_id 5 :type "number"}
                                       {:name "PROFIT" :field_id "PROFIT" :type "number"}]})]
      (testing "the real field is listed but left without a reference to copy"
        (is (str/includes? xml "| ID |") "the dimension is still described")
        (is (not (str/includes? xml "| \"ID\" |"))))
      (testing "while the card-computed column still gets its machine name"
        (is (str/includes? xml "| \"PROFIT\" |"))))))

(deftest ^:parallel related-tables-note-does-not-presuppose-sql-test
  (testing "table/model XML reaches profiles without SQL tools (read_resource, viewing context), so the related-tables usage note carries no SQL-writing guidance (BOT-1891)"
    (let [related [{:id 20 :name "orders" :database_schema "public"
                    :related_by {:id 91 :name "user_id"} :fields []}]]
      (doseq [[label xml] {"table" (llm-shape/table->xml {:id 10 :name "users" :database_id 1
                                                          :database_engine "postgres"
                                                          :related_tables related})
                           "model" (llm-shape/model->xml {:id 5 :name "Sales Model" :database_id 1
                                                          :database_engine "postgres"
                                                          :related_tables related})}]
        (testing label
          (is (str/includes? xml "Foreign key fields from related tables") "premise: the section renders")
          (is (not (re-find #"(?i)for SQL queries" xml))))))))

(def ^:private state-field {:field_id 71 :name "acct_state" :display_name "Acct State" :type :string})
(def ^:private city-field {:field_id 72 :name "acct_city" :display_name "Acct City" :type :string})

(defn- linked-table
  "A linked table entry that the foreign key `fk-name` leads to, with the fields `fields`."
  [table-id fk-name fields]
  {:id table-id :type :table :name "accounts" :database_schema "public"
   :related_by {:id (hash fk-name) :name fk-name} :fields fields})

(defn- entity-with-links
  "A table that `linked-tables` are linked to."
  [table-id linked-tables]
  {:id table-id :type :table :name (str "table_" table-id) :database_id 1 :database_engine "postgres"
   :related_tables linked-tables})

(defn- linked-field-text
  "The text that a linked table has for its only field `field`."
  [field]
  (->> (llm-shape/table->xml (entity-with-links 1 [(linked-table 9 "account_id" [field])]))
       (re-find #"(?s)<related-table [^>]*>\n(.*?)\n?</related-table>")
       second))

(defn- composed-text
  "The text of one `read_resource` call that reads `entities`."
  [entities]
  (:output (tools/compose read-resource/read-resource-tool
                          (for [{:keys [id type] :as entity} entities]
                            {:item              {:uri (str "metabase://" (name type) "/" id "/fields")}
                             :failed?           false
                             :output            (llm-shape/entity->xml entity)
                             :structured-output entity})
                          nil)))

(defn- match-count [re text] (count (re-seq re text)))

(deftest ^:parallel related-table-field-line-test
  (is (= "52 STATE string: \"The state of the account's address\""
         (linked-field-text {:field_id 52 :name "STATE" :display_name "State" :type :string :database_type "CHARACTER"
                             :description "The state of the account's address"})))
  (testing "without a description"
    (doseq [description [nil "" " "]]
      (is (= "52 STATE string"
             (linked-field-text {:field_id 52 :name "STATE" :type :string :description description}))))))

(deftest ^:parallel related-table-field-line-long-description-test
  (testing "the description of a linked field is never cut"
    (let [description (str (str/join (repeat 119 "word ")) "last.")]
      (is (= 600 (count description)))
      (is (= (str "52 STATE string: \"" description "\"")
             (linked-field-text {:field_id 52 :name "STATE" :type :string :description description}))))))

(deftest ^:parallel related-table-field-line-escape-test
  (testing "text from the database cannot end the line or open an element"
    (is (= (str "60 \"cust, st&lt;cd\\nx\" unknown -> \"PUB&lt;LIC.PEO\\nPLE.ID\""
                " display_name=\"Say &quot;hi&quot; &lt;b&gt;\\u000anow\""
                " database_type=\"my&quot;type&lt;\\u000az\""
                ": \"a \\\"q\\\" &lt;b&gt;\\nline\"")
           (linked-field-text {:field_id              60
                               :name                  "cust, st<cd\nx"
                               :display_name          "Say \"hi\" <b>\nnow"
                               :type                  nil
                               :database_type         "my\"type<\nz"
                               :fk_target_portable_fk ["db" "PUB<LIC" "PEO\nPLE" "ID"]
                               :description           "a \"q\" <b>\nline"}))))
  (testing "every kind of line break"
    (doseq [line-break ["\n" "\r" "\r\n" "\u000b" "\f" "\u0085" "\u2028" "\u2029"]]
      (let [text (linked-field-text {:field_id              60
                                     :name                  (str "a" line-break "b")
                                     :display_name          (str "c" line-break "d")
                                     :type                  nil
                                     :database_type         (str "e" line-break "f")
                                     :fk_target_portable_fk ["db" "s" (str "t" line-break "u") "id"]
                                     :description           (str "g" line-break "h")})]
        (testing (pr-str line-break)
          (is (str/starts-with? text "60 \"a"))
          (is (not (re-find #"\R" text))))))))

(deftest ^:parallel related-table-field-line-name-with-line-break-test
  (testing "a name or a foreign key target with a line break is a JSON string of the real value"
    (doseq [line-break ["\n" "\r" "\r\n" "\u000b" "\f" "\u0085" "\u2028" "\u2029"]
            :let       [field-name (str "Net" line-break "\"Amount\"")
                        table-name (str "PEO" line-break "PLE")
                        text       (linked-field-text {:field_id 60 :name field-name :type :number
                                                       :fk_target_portable_fk ["db" "PUBLIC" table-name "ID"]})
                        [_ shown-name shown-target] (re-matches #"60 (\".*\") number -> (\".*\")" text)]]
      (testing (pr-str line-break)
        (is (= field-name (some-> shown-name json/decode)))
        (is (= (str "PUBLIC." table-name ".ID") (some-> shown-target json/decode))))))
  (testing "any other name has no quotes around it"
    (doseq [field-name ["Total number" "say \"hi\"" "back\\slash" "tab\there"]]
      (is (= (str "60 " field-name " number")
             (linked-field-text {:field_id 60 :name field-name :type :number}))))))

(deftest ^:parallel related-table-field-line-fk-target-test
  (are [expected portable-fk] (= expected
                                 (linked-field-text {:field_id 37 :name "USER_ID" :display_name "User ID" :type :number
                                                     :fk_target_portable_fk portable-fk}))
    "37 USER_ID number -> PUBLIC.PEOPLE.ID"     ["db" "PUBLIC" "PEOPLE" "ID"]
    "37 USER_ID number -> PEOPLE.ID"            ["db" nil "PEOPLE" "ID"]
    "37 USER_ID number -> PUBLIC.PEOPLE.doc.id" ["db" "PUBLIC" "PEOPLE" "doc" "id"]
    "37 USER_ID number"                         nil))

(deftest ^:parallel related-table-field-line-display-name-test
  (testing "a display name that is another spelling of the name is left out"
    (doseq [[field-name display-name] [["USER_ID" "User ID"]
                                       ["createdAt" "Created At"]
                                       ["discount_%" "Discount (%)"]
                                       ["n_a" "N/A"]
                                       ["名前" "名前"]
                                       ["state" nil]
                                       ["state" ""]]]
      (is (= (str "1 " field-name " string")
             (linked-field-text {:field_id 1 :name field-name :display_name display-name :type :string})))))
  (testing "any other display name is shown"
    (doseq [[field-name display-name] [["canceled_at" "Cancel At"]
                                       ["cust_st_cd" "Customer State"]
                                       ["price" "Price ($)"]
                                       ["growth" "Growth %"]
                                       ["order" "Order #"]
                                       ["名前" "氏名"]
                                       ;; only the vowel signs differ
                                       ["की" "कि"]]]
      (is (= (str "1 " field-name " string display_name=\"" display-name "\"")
             (linked-field-text {:field_id 1 :name field-name :display_name display-name :type :string}))))))

(deftest ^:parallel related-table-field-line-database-type-test
  (testing "an empty type"
    (is (= "88 tags unknown database_type=\"_text\""
           (linked-field-text {:field_id 88 :name "tags" :type nil :database_type "_text"})))
    (is (= "88 tags unknown"
           (linked-field-text {:field_id 88 :name "tags" :type nil :database_type nil}))))
  (testing "a coercion"
    (is (= "89 created datetime database_type=\"BIGINT\""
           (linked-field-text {:field_id 89 :name "created" :type :datetime :database_type "BIGINT"
                               :coercion_strategy "Coercion/UNIXSeconds->DateTime"}))))
  (testing "a normal type"
    (is (= "90 total number"
           (linked-field-text {:field_id 90 :name "total" :type :number :database_type "DOUBLE"})))))

(deftest ^:parallel related-table-field-line-hidden-database-type-test
  (testing "the short type hides what the database type says"
    (are [expected field] (= expected (linked-field-text (merge {:field_id 91 :name "col"} field)))
      "91 col string database_type=\"uuid\""
      {:type :string :base_type "type/UUID" :database_type "uuid"}

      "91 col string database_type=\"mood\""
      {:type :string :base_type "type/PostgresEnum" :database_type "mood"}

      "91 col datetime database_type=\"timestamptz\""
      {:type :datetime :base_type "type/DateTimeWithLocalTZ" :database_type "timestamptz"}))
  (testing "an ordinary column stays short"
    (are [expected field] (= expected (linked-field-text (merge {:field_id 91 :name "col"} field)))
      "91 col string"   {:type :string :base_type "type/Text" :database_type "varchar"}
      "91 col string"   {:type :string :base_type nil :database_type "varchar"}
      "91 col datetime" {:type :datetime :base_type "type/DateTime" :database_type "timestamp"}
      "91 col date"     {:type :date :base_type "type/Date" :database_type "date"}
      "91 col number"   {:type :number :base_type "type/Integer" :database_type "int4"})))

(deftest ^:parallel related-table-listed-once-test
  (let [fields [state-field]
        entity (entity-with-links 1 [(linked-table 9 "from_account_id" fields)
                                     (linked-table 9 "to_account_id" fields)])]
    (doseq [[label xml] {"table" (llm-shape/table->xml entity)
                         "model" (llm-shape/model->xml (assoc entity :type :model))}]
      (testing label
        (is (= 1 (match-count #"acct_state" xml)))
        (is (re-find #"related_by_field_name=\"from_account_id\"[^>]*>\n71 acct_state string\n</related-table>" xml))
        (is (re-find #"related_by_field_name=\"to_account_id\"[^>]*>\nfields: see table 9 above</related-table>"
                     xml))))))

(deftest ^:parallel related-table-reference-needs-equal-fields-test
  (testing "entries of one table with different fields both keep their fields"
    (let [xml (llm-shape/table->xml
               (entity-with-links 1 [(linked-table 9 "from_account_id" [state-field])
                                     (linked-table 9 "to_account_id" [city-field])]))]
      (is (= 1 (match-count #"acct_state" xml)))
      (is (= 1 (match-count #"acct_city" xml)))
      (is (not (str/includes? xml "see table"))))))

(deftest ^:parallel related-table-without-fields-gets-no-reference-test
  (testing "an entry without fields has no list to refer to"
    (let [xml (llm-shape/table->xml
               (assoc (entity-with-links 1 [(linked-table 9 "from_account_id" [])
                                            (linked-table 9 "to_account_id" [])
                                            (linked-table 9 "owner_id" [state-field])])
                      :related_tables_without_fields [(linked-table 9 "payer_id" [])]))]
      (doseq [fk-name ["from_account_id" "to_account_id" "owner_id" "payer_id"]]
        (is (str/includes? xml (format "related_by_field_name=\"%s\"" fk-name))))
      (is (not (str/includes? xml "see table"))))))

(deftest ^:parallel linked-fields-model-is-no-own-list-test
  (testing "a model can have the same ID as a linked table, but it is another item"
    (let [fields [state-field]
          text   (composed-text [(entity-with-links 1 [(linked-table 9 "account_id" fields)])
                                 {:id 9 :type :model :name "accounts model" :database_id 1 :fields fields}])]
      (is (= 2 (match-count #"acct_state" text)))
      (is (not (str/includes? text "see table"))))))

(deftest ^:parallel linked-fields-own-list-wins-test
  (testing "the table's own list is the complete one, also when it comes last"
    (let [fields [state-field]
          text   (composed-text [(entity-with-links 1 [(linked-table (int 9) "from_account_id" fields)
                                                       (linked-table (int 9) "to_account_id" fields)])
                                 (entity-with-links 2 [(linked-table (int 9) "account_id" fields)])
                                 (assoc (entity-with-links 9 nil) :fields fields)])]
      (is (= 3 (match-count #"fields: see table 9 below" text)))
      (is (not (str/includes? text "above")))
      (is (= 0 (match-count #"Each field line has" text)))
      (is (= 1 (match-count #"acct_state" text)))
      (is (str/includes? text "<field id=\"71\" name=\"acct_state\"")))))

(deftest ^:parallel related-tables-legend-test
  (let [xml    (fn [& linked-tables] (llm-shape/table->xml (entity-with-links 1 linked-tables)))
        fields [state-field]]
    (testing "once, when entries have fields"
      (let [text (xml (linked-table 8 "a_id" fields) (linked-table 9 "b_id" fields))]
        (is (= 1 (match-count #"Each field line has" text)))
        (is (str/includes? text (str "Each field line has: ID, name and type (one word). After them, only when they "
                                     "apply: \"->\" and the target of a foreign key, display_name, database_type, "
                                     "and the description in quotes.\n<related-table")))))
    (testing "not there when no entry has fields"
      (is (= 0 (match-count #"Each field line has" (xml (linked-table 8 "a_id" []) (linked-table 9 "b_id" []))))))))
