(ns ^:synchronized metabase-enterprise.data-apps.generate.schema-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.generate.schema :as generate.schema]
   [metabase-enterprise.data-apps.generate.schema.http-action :as schemas.http-action]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]))

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(defn- table
  [id table-key field-keys]
  {:type   "table"
   :key    table-key
   :id     id
   :name   table-key
   :fields (into (sorted-map)
                 (map-indexed (fn [i field-key]
                                (let [field-id (+ (* 100 id) i)]
                                  [field-key {:type    "column"
                                              :key     field-key
                                              :id      field-id
                                              :name    field-key
                                              :slug    field-key
                                              :jsType  "number"
                                              :fieldId field-id
                                              :tableId id}])))
                 field-keys)})

(defn- metric
  "A metric on `table`, with a dimension for each of its fields."
  [id metric-key {table-id :id, :keys [fields]}]
  {:type       "metric"
   :key        metric-key
   :id         id
   :name       metric-key
   :columns    [{:type "column" :name "count" :jsType "number"}]
   :dimensions (into (sorted-map)
                     (for [[field-key {:keys [fieldId]}] fields]
                       [field-key {:type    "column"
                                   :key     field-key
                                   :id      (str fieldId)
                                   :name    field-key
                                   :jsType  "number"
                                   :fieldId fieldId
                                   :tableId table-id}]))})

(defn- typescript
  [items]
  (generate.schema/render-typescript
   (generate.schema/create-schema items {:generated-at "2026-11-03T00:00:00Z"
                                         :instance-url "http://localhost:3000"})))

(defn- exported-entities
  "Returns export name -> `[type id]` of each table and metric that `ts` exports."
  [ts]
  (into {}
        (for [[_ export-name entity-type id] (re-seq #"(?m)^export const (\S+) = \{\n  type: \"(\w+)\",\n  id: (\d+),$" ts)]
          [export-name [entity-type (parse-long id)]])))

(deftest tables-and-metrics-are-exported-by-name-test
  (let [orders (table 1 "orders" ["createdAt" "total"])
        people (table 2 "people" ["name"])
        ts     (typescript {:tables  [orders people]
                            :metrics [(metric 7 "revenue" orders)]})]
    (testing "an app can import a single table or metric, so the bundler leaves out the ones it doesn't import"
      (is (str/includes? ts "\nexport const orders = {\n"))
      (is (str/includes? ts "\nexport const people = {\n"))
      (is (str/includes? ts "\nexport const revenue = {\n")))
    (testing "a metric's dimensions are a call the bundler may drop, given the table itself rather than a property of it"
      (is (str/includes? ts "orders: /* @__PURE__ */ pickFields(orders, [ \"createdAt\", \"total\" ])"))
      (is (not (str/includes? ts "pickFields(orders.fields"))))
    (testing "an app importing `schema` reads its tables and metrics under the same keys as before"
      (is (str/includes? ts (str "\n} as const;\n\n"
                                 "export const schema = {\n"
                                 "  schemaVersion: 4,\n"
                                 "  generatedAt: \"2026-11-03T00:00:00Z\",\n"
                                 "  metabase: {\n"
                                 "    instanceUrl: \"http://localhost:3000\"\n"
                                 "  },\n"
                                 "  tables: {\n"
                                 "    orders,\n"
                                 "    people\n"
                                 "  },\n"
                                 "  metrics: {\n"
                                 "    revenue\n"
                                 "  },\n"
                                 "  httpActions: { }\n"
                                 "} as const;\n"))))
    (testing "tables are declared before the metrics that read them"
      (is (< (str/index-of ts "export const orders")
             (str/index-of ts "export const revenue")
             (str/index-of ts "export const schema"))))))

(deftest export-names-are-unique-identifiers-test
  (let [ts (typescript {:tables  [(table 1 "orders" ["total"])
                                  (table 2 "default" ["total"])
                                  (table 3 "2024Sales" ["total"])
                                  (table 4 "schema" ["total"])
                                  (table 5 "注文" ["total"])
                                  (table 6 "orders(old)" ["total"])
                                  (table 9 "orders[old]" ["total"])]
                        :metrics [(metric 7 "orders" (table 1 "orders" ["total"]))
                                  (metric 8 "pickFields" (table 1 "orders" ["total"]))]})]
    (doseq [[entity-key export-name] [["orders"      "orders"]
                                      ["default"     "tableDefault_2"]
                                      ["2024Sales"   "table2024Sales_3"]
                                      ["schema"      "tableSchema_4"]
                                      ["注文"          "table_5"]
                                      ["orders(old)" "tableOrdersold_6"]
                                      ["orders[old]" "tableOrdersold_9"]]]
      (testing (str "table " entity-key)
        (is (str/includes? ts (str "\nexport const " export-name " = {\n")))
        (is (re-find (re-pattern (str "\n    "
                                      (if (= entity-key export-name)
                                        export-name
                                        (str "\"?\\Q" entity-key "\\E\"?: " export-name))
                                      "[,\n]"))
                     ts))))
    (testing "a metric whose key a table already uses is exported under another name"
      (is (str/includes? ts "\nexport const metricOrders_7 = {\n"))
      (is (str/includes? ts "\n    orders: metricOrders_7")))
    (testing "a metric can't take the name of the module's own helper"
      (is (str/includes? ts "\nexport const metricPickFields_8 = {\n"))
      (is (str/includes? ts "\n    pickFields: metricPickFields_8")))))

(deftest export-names-are-javascript-identifiers-test
  (let [orders   (table 1 "a\u2E2Fb" ["total"])
        exported (exported-entities (typescript {:tables  [orders]
                                                 :metrics [(metric 7 "a\u2E2Fc" orders)]}))]
    (testing "U+2E2F, a letter to Java but never part of a JavaScript identifier, is left out of export names"
      (is (= #{["table" 1] ["metric" 7]} (set (vals exported))))
      (is (= [] (filter #(str/includes? % "\u2E2F") (keys exported)))))))

(deftest export-names-keep-their-entity-test
  (letfn [(moved-names [before after]
            (let [before (exported-entities (typescript before))
                  after  (exported-entities (typescript after))]
              {:before (select-keys before (keys after))
               :after  (select-keys after (keys before))}))]
    (testing "removing a table doesn't give its export name to a table whose key differs only in punctuation"
      (let [{:keys [before after]} (moved-names {:tables [(table 1 "customer'sOrders" ["total"])
                                                          (table 2 "customers'Orders" ["total"])]}
                                                {:tables [(table 2 "customers'Orders" ["total"])]})]
        (is (= before after))))
    (testing "adding a table doesn't take the export name of a table already exported under it"
      (let [{:keys [before after]} (moved-names {:tables [(table 1 "table2024" ["total"])]}
                                                {:tables [(table 2 "2024" ["total"])
                                                          (table 1 "table2024" ["total"])]})]
        (is (= before after))))
    (testing "removing a table doesn't give its export name to a table whose fallback name it was"
      (let [{:keys [before after]} (moved-names {:tables [(table 1 "table2024" ["total"])
                                                          (table 2 "2024" ["total"])]}
                                                {:tables [(table 2 "2024" ["total"])]})]
        (is (= before after))))))

(defn- http-action
  "An HTTP action named `action-name` with the `http_action` definition `definition`."
  ([id action-name]
   (http-action id action-name {:request {:method "GET" :url "https://example.com"}}))
  ([id action-name definition]
   {:id          id
    :entity_id   (format "httpAction%011d" id)
    :name        action-name
    :type        :http_action
    :http_action definition}))

(deftest ts-types-test
  (let [action (http-action 12 "everyType"
                            {:parameters [{:slug "title" :type "string" :max_length 120}
                                          {:slug "deal_id" :type "integer" :required true :min 1}
                                          {:slug "discount_pct" :type "number" :max 50}
                                          {:slug "urgent" :type "boolean" :default false}
                                          {:slug "due_on" :type "date"}
                                          {:slug "due_at" :type "datetime"}
                                          {:slug "priority" :type "enum" :required true :values ["low" "normal" "high"]}
                                          {:slug "source" :type "string" :hidden true :default "metabase"}]
                             :secrets    ["crm_token"]
                             :request    {:method  "POST"
                                          :url     "https://crm.example.com/deals/{{params.deal_id}}"
                                          :headers {:Authorization "Bearer {{secrets.crm_token}}"}}
                             :response   {:error_message "error.message"
                                          :result        {:request_id {:path "id" :type "string"}
                                                          :count      "integer"
                                                          :ratio      "number"
                                                          :approved   "boolean"
                                                          :payload    {:path "data" :type "json"}
                                                          :status     {:type "enum" :values ["approved" "pending"]}}}})
        schema (schemas.http-action/http-action-schema action)]
    (testing (str "each parameter and result field has the type of its value: integers and numbers are numbers, dates "
                  "are ISO strings, an enum keeps its values and `json` is unknown; a required parameter is the only one "
                  "marked required, and a hidden one, which the caller can't set, isn't there")
      (is (= {:parameters [["title"        {:type "string"   :jsType "string"}]
                           ["deal_id"      {:type "integer"  :jsType "number" :required true}]
                           ["discount_pct" {:type "number"   :jsType "number"}]
                           ["urgent"       {:type "boolean"  :jsType "boolean"}]
                           ["due_on"       {:type "date"     :jsType "string"}]
                           ["due_at"       {:type "datetime" :jsType "string"}]
                           ["priority"     {:type "enum"     :jsType "string" :required true
                                            :values ["low" "normal" "high"]}]]
              :result     [["request_id" {:type "string"  :jsType "string"}]
                           ["count"      {:type "integer" :jsType "number"}]
                           ["ratio"      {:type "number"  :jsType "number"}]
                           ["approved"   {:type "boolean" :jsType "boolean"}]
                           ["payload"    {:type "json"    :jsType "unknown"}]
                           ["status"     {:type "enum"    :jsType "string" :values ["approved" "pending"]}]]}
             (update-vals (select-keys schema [:parameters :result]) vec))))
    (let [ts (typescript {:tables [] :metrics [] :http-actions [schema]})]
      (testing "the TypeScript of the action is a constant of that schema"
        (is (str/includes? ts (str "export const everyType = {\n"
                                   "  type: \"http-action\",\n"
                                   "  entityId: \"httpAction00000000012\",\n"
                                   "  name: \"everyType\",\n"
                                   "  parameters: {\n")))
        (is (str/includes? ts (str "    priority: {\n"
                                   "      type: \"enum\",\n"
                                   "      jsType: \"string\",\n"
                                   "      required: true,\n"
                                   "      values: [ \"low\", \"normal\", \"high\" ]\n"
                                   "    }\n"
                                   "  },\n"
                                   "  result: {\n"
                                   "    request_id: {\n"
                                   "      type: \"string\",\n"
                                   "      jsType: \"string\"\n"
                                   "    },\n"))))
      (testing "`schema` holds the action under `httpActions`, after the tables and metrics"
        (is (str/includes? ts "  metrics: { },\n  httpActions: {\n    everyType\n  }\n} as const;\n"))))))

(deftest list-parameter-schema-test
  (let [action (http-action 13 "tagIssues"
                            {:parameters [{:slug "ids" :type "list" :items {:type "integer" :min 1} :min_items 1
                                           :max_items 50 :required true}
                                          {:slug "kinds" :type "list" :items {:type "enum" :values ["bug" "task"]}}]
                             :request    {:method "GET" :url "https://example.com"}})
        schema (schemas.http-action/http-action-schema action)]
    (testing "a list parameter is typed by its items, without the limits, and its keys keep their order"
      (let [{:strs [ids kinds]} (:parameters schema)]
        (is (= [[:type "list"]
                [:items {:type "integer" :jsType "number"}]
                [:required true]]
               (seq ids)))
        (is (= [[:type "list"]
                [:items {:type "enum" :jsType "string" :values ["bug" "task"]}]]
               (seq kinds)))
        (is (= [[:type "integer"] [:jsType "number"]] (seq (:items ids))))
        (is (= [[:type "enum"] [:jsType "string"] [:values ["bug" "task"]]] (seq (:items kinds))))))
    (testing "the generated TypeScript holds them"
      (let [ts (typescript {:tables [] :metrics [] :http-actions [schema]})]
        (is (str/includes? ts (str "    ids: {\n"
                                   "      type: \"list\",\n"
                                   "      items: {\n"
                                   "        type: \"integer\",\n"
                                   "        jsType: \"number\"\n"
                                   "      },\n"
                                   "      required: true\n"
                                   "    },\n"
                                   "    kinds: {\n"
                                   "      type: \"list\",\n"
                                   "      items: {\n"
                                   "        type: \"enum\",\n"
                                   "        jsType: \"string\",\n"
                                   "        values: [ \"bug\", \"task\" ]\n"
                                   "      }\n"
                                   "    }\n")))))))

(deftest http-action-export-names-test
  (let [ts (typescript {:tables       [(table 1 "orders" ["total"])]
                        :metrics      []
                        :http-actions (map schemas.http-action/http-action-schema
                                           [(http-action 2 "requestDiscount")
                                            (http-action 3 "orders")
                                            (http-action 4 "delete")
                                            (http-action 5 "schema")])})]
    (testing "an action is exported under its name, which is its key under `httpActions`"
      (is (str/includes? ts "\nexport const requestDiscount = {\n"))
      (is (str/includes? ts "\n    requestDiscount,\n")))
    (doseq [[action-name export-name] [["orders" "httpActionOrders_3"]
                                       ["delete" "httpActionDelete_4"]
                                       ["schema" "httpActionSchema_5"]]]
      (testing (str "an action named " action-name ", which a table, JavaScript or the module already declares, is "
                    "exported under another name and keeps its key")
        (is (str/includes? ts (str "\nexport const " export-name " = {\n")))
        (is (re-find (re-pattern (str "\n    " action-name ": " export-name "[,\n]")) ts))))))

(deftest graphql-action-schema-test
  (testing "a graphql body changes nothing in an action's schema: the response defaults it gives add no result field"
    (let [schema (fn [body]
                   (schemas.http-action/http-action-schema
                    (http-action 31 "teamIssues"
                                 {:parameters [{:slug "team" :type "string" :required true}]
                                  :request    {:method "POST" :url "https://tracker.example.com/graphql" :body body}
                                  :response   {:result {:issues {:path "data.issues" :type "json"}}}})))]
      (is (= (schema {:type "json" :content {:query "{ issues }" :variables {:team "{{params.team}}"}}})
             (schema {:type "graphql" :query "{ issues }" :variables {:team "{{params.team}}"}}))))))

(def ^:private catalog
  "A provider whose template caches its result for 300 seconds."
  {:id        "catalog"
   :name      "Catalog"
   :icon      "list"
   :templates [{:id          "list_items"
                :name        "List items"
                :description "The items of the catalog"
                :request     {:method "GET" :url "https://catalog.example.com/items"}
                :response    {:result {:items {:path "items" :type "json"}} :cache {:ttl_seconds 300}}}]})

(deftest http-action-cache-entry-test
  (let [cached     (http-action 41 "listDeals" {:request  {:method "GET" :url "https://crm.example.com/deals"}
                                                :response {:result {:deals {:path "deals" :type "json"}}
                                                           :cache  {:ttl_seconds 300}}})
        uncached   (http-action 42 "listNotes" {:request  {:method "GET" :url "https://crm.example.com/notes"}
                                                :response {:result {:notes {:path "notes" :type "json"}}}})
        lowered    {:id                   43
                    :entity_id            "httpAction00000000043"
                    :name                 "listItems"
                    :type                 :http_action_provider
                    :http_action_provider {:template "catalog/list_items" :cache {:ttl_seconds 60}}}
        ts         (fn [action]
                     (typescript {:tables       []
                                  :metrics      []
                                  :http-actions [(schemas.http-action/http-action-schema action)]}))
        cache-tail (fn [ttl]
                     (str "  },\n"
                          "  cache: {\n"
                          "    ttlSeconds: " ttl "\n"
                          "  }\n"
                          "} as const;\n"))]
    (testing "an action that caches its result says for how long after its result, and nothing of its request"
      (is (str/includes? (ts cached) (str "      jsType: \"unknown\"\n    }\n" (cache-tail 300))))
      (is (not (str/includes? (ts cached) "crm.example.com"))))
    (testing "one that doesn't has no cache"
      (is (not (contains? (schemas.http-action/http-action-schema uncached) :cache)))
      (is (not (str/includes? (ts uncached) "cache"))))
    (testing "a template action says the TTL it lowers its template's to"
      (with-redefs [providers/extra-providers [catalog]]
        (is (= {:ttlSeconds 60} (:cache (schemas.http-action/http-action-schema lowered))))
        (is (str/includes? (ts lowered) (cache-tail 60)))))))

(def ^:private status-type
  "The schema of a filter of the Linear templates by the type of a project status, one of Linear's."
  {:type   "enum"
   :jsType "string"
   :values ["backlog" "planned" "started" "paused" "completed" "canceled"]})

(deftest linear-templates-schema-test
  (testing "a Linear template types a page: its nodes as any JSON, whether a next page follows, and the cursor to it;
            and its filters"
    (doseq [[id template-ref parameters]
            [[51 "linear/list_projects" {"first"            {:type "integer" :jsType "number"}
                                         "after"            {:type "string" :jsType "string"}
                                         "include_archived" {:type "boolean" :jsType "boolean"}
                                         "status_type"      status-type}]
             [52 "linear/list_project_updates" {"first"               {:type "integer" :jsType "number"}
                                                "after"               {:type "string" :jsType "string"}
                                                "project_id"          {:type "string" :jsType "string"}
                                                "project_status_type" status-type}]
             [53 "linear/list_issues" {"first"               {:type "integer" :jsType "number"}
                                       "after"               {:type "string" :jsType "string"}
                                       "include_archived"    {:type "boolean" :jsType "boolean"}
                                       "project_id"          {:type "string" :jsType "string"}
                                       "project_status_type" status-type}]]]
      (testing template-ref
        (let [schema (schemas.http-action/http-action-schema
                      {:id                   id
                       :entity_id            (format "httpAction%011d" id)
                       :name                 "linearPage"
                       :type                 :http_action_provider
                       :http_action_provider {:template template-ref}})]
          (is (= parameters (into {} (:parameters schema))))
          (is (= {"nodes"         {:type "json" :jsType "unknown"}
                  "has_next_page" {:type "boolean" :jsType "boolean"}
                  "end_cursor"    {:type "string" :jsType "string"}}
                 (into {} (:result schema))))
          (is (= {:ttlSeconds 300} (:cache schema))))))))

(deftest template-action-resolved-test
  (let [action {:id                   21
                :entity_id            "httpAction00000000021"
                :name                 "fileBugReport"
                :type                 :http_action_provider
                :http_action_provider {:template   "github/create_issue"
                                       :config     {:owner "metabase" :repo "support"}
                                       :parameters {:title {:max_length 120}
                                                    :body  {:hidden true :default "Reported from the Ops app"}}}}
        ts     (typescript {:tables       []
                            :metrics      []
                            :http-actions [(schemas.http-action/http-action-schema action)]})]
    (testing (str "a template action has the parameters and result its template resolves to, narrowed by the action: "
                  "a parameter it hides isn't there")
      (is (str/includes? ts (str "export const fileBugReport = {\n"
                                 "  type: \"http-action\",\n"
                                 "  entityId: \"httpAction00000000021\",\n"
                                 "  name: \"fileBugReport\",\n"
                                 "  parameters: {\n"
                                 "    title: {\n"
                                 "      type: \"string\",\n"
                                 "      jsType: \"string\",\n"
                                 "      required: true\n"
                                 "    }\n"
                                 "  },\n"
                                 "  result: {\n"
                                 "    number: {\n"
                                 "      type: \"integer\",\n"
                                 "      jsType: \"number\"\n"
                                 "    },\n"
                                 "    url: {\n"
                                 "      type: \"string\",\n"
                                 "      jsType: \"string\"\n"
                                 "    }\n"
                                 "  }\n"
                                 "} as const;\n"))))
    (testing "under `httpActions`"
      (is (str/includes? ts "  httpActions: {\n    fileBugReport\n  }\n} as const;\n")))))
