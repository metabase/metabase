(ns metabase.metabot.tools.construct-representations-test
  "Tests for `execute-representations-query` - the representations-format entry point for
  `construct_notebook_query`.

  Covers the happy path (external-query JSON -> resolved MBQL 5 wrapped in structured output),
  unknown table, the `:agent-error?` error-translation contract, and the database-id
  resolution from the query's first-stage `source-table:` (per `repr-plan.md` step 13:
  unknown name, ambiguous name, missing name, mismatched DB component in source-table)."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing use-fixtures]]
   [clojure.walk :as walk]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase.agent-lib.representations.repair :as repr.repair]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.api.common :as api]
   [metabase.driver.impl :as driver.impl]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.test-util :as lib.tu]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.recovery-hints :as v2-hints]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.links :as links]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.metabot.tools.field-stats :as field-stats]
   [metabase.metabot.tools.recovery-hints :as v1-hints]
   [metabase.metabot.tools.resources :as resources]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.slackbot-query :as slackbot-query]
   [metabase.metabot.tools.test-util :as tools.tu]
   [metabase.metabot.tools.util :as metabot.tools.util]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-permissions.impl :as query-perms.impl]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.add-implicit-clauses :as qp.add-implicit-clauses]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.serialization.protocol.mp :as protocol.mp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [metabase.util.log.capture :as log.capture]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private mp
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
               {:id 20 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
               {:id 102 :name "PRODUCT_ID" :table-id 10 :base-type :type/Integer
                :fk-target-field-id 200}
               {:id 200 :name "ID"         :table-id 20 :base-type :type/Integer}
               {:id 201 :name "CATEGORY"   :table-id 20 :base-type :type/Text}]}))

(def ^:private mp-sample-database
  "Mirrors the *real* application DB shape the LLM hits in production: the database name
  is `Sample Database`, but our prompt examples all show `Sample`. Used by the
  database-name-mismatch reproducer."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample Database"}
    :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
               {:id 20 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
               {:id 102 :name "PRODUCT_ID" :table-id 10 :base-type :type/Integer
                :fk-target-field-id 200}
               {:id 200 :name "ID"         :table-id 20 :base-type :type/Integer}
               {:id 201 :name "CATEGORY"   :table-id 20 :base-type :type/Text}]}))

(def ^:private mp-ambiguous
  "Two FKs from ORDERS to PRODUCTS - triggers :ambiguous-fk."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
               {:id 20 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"             :table-id 10 :base-type :type/Integer}
               {:id 102 :name "PRODUCT_ID"     :table-id 10 :base-type :type/Integer
                :fk-target-field-id 200}
               {:id 103 :name "ALT_PRODUCT_ID" :table-id 10 :base-type :type/Integer
                :fk-target-field-id 200}
               {:id 200 :name "ID"             :table-id 20 :base-type :type/Integer}
               {:id 201 :name "CATEGORY"       :table-id 20 :base-type :type/Text}]}))

;; Note: `resolve-database-id-from-first-stage` hits toucan2 to look the database up by
;; name (via the first stage's `source-table[0]` / `source-card`). We stub it directly per
;; fixture so tests don't need a live application DB. Each fixture's stub returns the id
;; matching the bound metadata provider.

(defn- allow-read-check
  ([obj] obj)
  ([entity id] {:model entity :id id})
  ([entity id & _conditions] {:model entity :id id}))

(defn- with-mp-and-stubs! [f]
  ;; the mock fields are not in the app DB, so the column permission filter is stubbed like the read checks
  (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp)
                              construct/resolve-database-id-from-first-stage (fn [_] 1)
                              api/read-check                                  allow-read-check
                              api/query-check                                 allow-read-check
                              entity-details/permission-filter-columns       vec]
    (f)))

(defn- with-ambiguous-mp-and-stubs! [f]
  (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp-ambiguous)
                              construct/resolve-database-id-from-first-stage (fn [_] 1)
                              api/read-check                                  allow-read-check
                              api/query-check                                 allow-read-check]
    (f)))

(def ^:private mp-coerced
  "ORDERS with two columns an admin coerced to a timestamp - UNIX seconds and ISO-8601 text - each
  paired with a plain column of the same `base-type`, so a test can vary the coercion alone.

  Exercises the editor gate's unsuppressed expression type check against coerced columns (the
  #41122 false-positive class that `*suppress-expression-type-check?*` exists for), and the
  temporal-bucket gate, whose whole job is telling a coerced column from a non-temporal one."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"              :table-id 10 :base-type :type/Integer}
               {:id 104 :name "CREATED_AT_UNIX" :table-id 10 :base-type :type/Integer
                :effective-type :type/DateTime :coercion-strategy :Coercion/UNIXSeconds->DateTime}
               {:id 105 :name "STATUS"          :table-id 10 :base-type :type/Text}
               {:id 106 :name "CREATED_AT_ISO"  :table-id 10 :base-type :type/Text
                :effective-type :type/DateTime :coercion-strategy :Coercion/ISO8601->DateTime}]}))

(defn- with-coerced-mp-and-stubs! [f]
  (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp-coerced)
                              construct/resolve-database-id-from-first-stage (fn [_] 1)
                              api/read-check                                  allow-read-check
                              api/query-check                                 allow-read-check]
    (f)))

(def ^:private mp-temporal
  "ORDERS with a plain `:type/DateTime` column, for the temporal-clause round-trip tests."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 102 :name "USER_ID"    :table-id 10 :base-type :type/Integer}
               {:id 103 :name "CREATED_AT" :table-id 10 :base-type :type/DateTime}
               {:id 104 :name "STATUS"     :table-id 10 :base-type :type/Text}]}))

(defn- with-temporal-mp-and-stubs! [f]
  (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp-temporal)
                              construct/resolve-database-id-from-first-stage (fn [_] 1)
                              api/read-check                                  allow-read-check
                              api/query-check                                 allow-read-check]
    (f)))

(defn- query-data
  "Build the keyword-keyed external-query map the tool accepts. Tests author the query as a
  string-keyed map (the form documented in earlier YAML-era tests); we walk-keywordize so the
  call site stays terse and the namespace markers (`lib/type`, `lib/expression-name`, …) are
  preserved by `clojure.core/keyword`."
  [string-keyed-data]
  (walk/keywordize-keys string-keyed-data))

(deftest happy-path-test
  (with-mp-and-stubs!
    (fn []
      (let [result (construct/execute-representations-query
                    (query-data
                     {"lib/type" "mbql/query"
                      "database" "Sample"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                   "aggregation"  [["count" {}]]}]}))
            structured (:structured-output result)
            q (:query structured)]
        (testing "structured-output shape"
          (is (string? (:query-id structured)))
          (is (vector? (:result-columns structured))))
        (testing "query is a valid resolved MBQL 5 query"
          (is (= :mbql/query (:lib/type q)))
          (is (= 1 (:database q)))
          (is (= 10 (get-in q [:stages 0 :source-table])))
          (is (= :count (first (get-in q [:stages 0 :aggregation 0])))))
        (testing "query-json is the final normalized portable representations map"
          (let [exported (:query-json structured)]
            (is (map? exported))
            (testing "exported map is portable/string-keyed, not numeric IDs"
              (is (= "mbql/query" (get exported "lib/type")))
              (is (nil? (get exported "lib/metadata")))
              (is (= ["Sample" "PUBLIC" "ORDERS"]
                     (get-in exported ["stages" 0 "source-table"]))))
            (testing "exported map includes lib-normalized UUIDs that were not present in the LLM input"
              (is (string? (get-in exported ["stages" 0 "aggregation" 0 1 "lib/uuid"]))))
            (testing "idempotency: feeding the exported map back through the tool yields a structurally equal export"
              ;; The exported form is string-keyed; we keywordize it back to the external-query
              ;; shape the tool accepts.
              (let [redo (construct/execute-representations-query
                          (walk/keywordize-keys exported))]
                (is (= exported
                       (get-in redo [:structured-output :query-json])))))))))))

(deftest top-level-and-filter-split-into-separate-filters-end-to-end-test
  (testing "A top-level `and` becomes separate filters in the constructed MBQL 5 query."
    (with-mp-and-stubs!
      (fn []
        (let [q (get-in (construct/execute-representations-query
                         (query-data
                          {"lib/type" "mbql/query"
                           "stages"   [{"lib/type"     "mbql.stage/mbql"
                                        "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                        "filters"      [["and" {}
                                                         [">" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] 100]
                                                         ["between" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "ID"]] 1 10]]]}]}))
                        [:structured-output :query])]
          (is (=? [[:> {} [:field {} pos-int?] 100]
                   [:between {} [:field {} pos-int?] 1 10]]
                  (lib/filters q 0))))))))

(deftest unknown-table-surfaces-agent-error-test
  (with-mp-and-stubs!
    (fn []
      (try
        (construct/execute-representations-query
         (query-data
          {"lib/type" "mbql/query"
           "database" "Sample"
           "stages"   [{"lib/type"     "mbql.stage/mbql"
                        "source-table" ["Sample" "PUBLIC" "DOES_NOT_EXIST"]
                        "aggregation"  [["count" {}]]}]}))
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)]
            (is (true? (:agent-error? d)))
            (is (= :unknown-table (:error d)))))))))

(deftest null-schema-resolves-to-a-queryable-table-test
  (testing "a null schema is filled in from the tables by that name the user can query, or left alone"
    (mt/with-temp [:model/Database db         {:name           (str "Analytics " (random-uuid))
                                               :engine         :h2
                                               :default_schema "clean"}
                   :model/Table    user-table {:name "user" :schema "lever_data" :db_id (:id db)}
                   :model/Field    _          {:name "email" :table_id (:id user-table) :base_type :type/Text}
                   :model/Table    raw-orders {:name "orders" :schema "raw" :db_id (:id db)}
                   :model/Field    _          {:name "status" :table_id (:id raw-orders) :base_type :type/Text}
                   :model/Table    _          {:name "orders" :schema "clean" :db_id (:id db)}
                   :model/Table    _          {:name "events" :schema "raw" :db_id (:id db)}
                   :model/Table    events     {:name "events" :schema "staging" :db_id (:id db)}
                   :model/Field    _          {:name "kind" :table_id (:id events) :base_type :type/Text}
                   :model/Table    _          {:name "items" :schema nil :db_id (:id db)}
                   :model/Table    _          {:name "items" :schema "clean" :db_id (:id db)}
                   :model/Table    _          {:name "secrets" :schema "raw" :db_id (:id db) :data_layer :hidden}]
      (let [db-name   (:name db)
            construct (fn [source-table & [breakout-field]]
                        (try
                          (-> (construct/execute-representations-query
                               (query-data
                                {"lib/type" "mbql/query"
                                 "stages"   [(cond-> {"lib/type"     "mbql.stage/mbql"
                                                      "source-table" (into [db-name] source-table)
                                                      "aggregation"  [["count" {}]]}
                                               breakout-field
                                               (assoc "breakout" [["field" {} (into [db-name] breakout-field)]]))]}))
                              (get-in [:structured-output :query-json "stages" 0])
                              (select-keys ["source-table" "breakout"]))
                          (catch clojure.lang.ExceptionInfo e
                            (:error (ex-data e)))))]
        (is (=? {:lone       {"source-table" [db-name "lever_data" "user"]
                              "breakout"     [["field" {} [db-name "lever_data" "user" "email"]]]}
                 :quoted-tbl {"source-table" [db-name "lever_data" "user"]
                              "breakout"     [["field" {} [db-name "lever_data" "user" "email"]]]}
                 :quoted-sch {"source-table" [db-name "lever_data" "user"]
                              "breakout"     [["field" {} [db-name "lever_data" "user" "email"]]]}
                 :default    {"source-table" [db-name "clean" "orders"]}
                 :named-only :unknown-table
                 :conflict   :unknown-table
                 :ambiguous  :unknown-table
                 :schemaless {"source-table" [db-name nil "items"]}
                 :hidden     :unknown-table
                 :no-perms   :unknown-table}
                (mt/with-current-user (mt/user->id :crowberto)
                  {:lone       (construct [nil "user"] [nil "user" "email"])
                   :quoted-tbl (construct [nil "user"] [nil "\"user\"" "email"])
                   :quoted-sch (construct [nil "user"] ["\"lever_data\"" "\"user\"" "email"])
                   :default    (construct [nil "orders"])
                   :named-only (construct ["staging" "events"] [nil "events" "kind"])
                   :conflict   (construct ["raw" "orders"] [nil "orders" "status"])
                   :ambiguous  (construct [nil "events"])
                   :schemaless (construct [nil "items"])
                   :hidden     (construct [nil "secrets"])
                   :no-perms   (mt/with-no-data-perms-for-all-users!
                                 (mt/with-current-user (mt/user->id :rasta)
                                   (construct [nil "user"])))})))))))

(deftest null-schema-fill-in-covers-every-fk-slot-test
  (testing "every FK slot is filled in, quoted segments included, and other vectors are left alone"
    (mt/with-temp [:model/Database db {:name (str "Analytics " (random-uuid)) :engine :h2}
                   :model/Table    _  {:name "user" :schema "lever_data" :db_id (:id db)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (:name db)
              null-fk [db-name nil "user"]
              filled  [db-name "lever_data" "user"]
              quoted  (str "\"" db-name "\"")]
          (is (= {"stages" [{"source-table" filled
                             "breakout"     [["field" {"source-field" (conj filled "id")} (conj filled "email")]
                                             ["field" (conj filled "email")]
                                             ["field" {} [quoted "lever_data" "user" "email"]]]
                             "filters"      [["=" {} ["field" {} "email"] null-fk]]}
                            ;; The schema is filled in but the quotes stay: only the schema slot is rewritten.
                            {"source-table" [db-name "lever_data" "\"user\""]}]}
                 (#'construct/fill-in-null-schemas
                  (lib-be/application-database-metadata-provider (:id db))
                  {"stages" [{"source-table" null-fk
                              "breakout"     [["field" {"source-field" (conj null-fk "id")} (conj null-fk "email")]
                                              ["field" (conj null-fk "email")]
                                              ["field" {} [quoted nil "user" "email"]]]
                              "filters"      [["=" {} ["field" {} "email"] null-fk]]}
                             {"source-table" [db-name nil "\"user\""]}]}))))))))

(defn- metadata-lookup-failures []
  (let [message    "SELECT private_metadata failed: connection unavailable"
        root-cause (RuntimeException. message)]
    {"Toucan"         (ex-info message {:toucan2/context-trace []})
     "nested Toucan"  (ex-info message {} (ex-info message {:toucan2/context-trace nil} root-cause))
     "JDBC"           (SQLException. message)
     "nested JDBC"    (ex-info message {} (RuntimeException. message (SQLException. message root-cause)))
     "declared JDBC"  (ex-info message {:error :unknown-field :toucan2/context-trace []}
                               (SQLException. message))
     "unknown code"   (ex-info message {:error :not-a-pipeline-error :toucan2/context-trace []})
     "Malli data"     (ex-info message {:error {:type :invalid-type} :toucan2/context-trace []})}))

(def ^:private orders-id-query
  {:lib/type "mbql/query"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table ["Sample" "PUBLIC" "ORDERS"]
               :fields       [["field" {} ["Sample" "PUBLIC" "ORDERS" "ID"]]]}]})

(deftest stage-key-whitespace-test
  (let [query (assoc-in orders-id-query [:stages 0 (keyword "limit ")] 3)]
    (testing "Whitespace around a known key is repaired"
      (with-mp-and-stubs!
        (fn []
          (is (= 3 (-> (construct/execute-representations-query query)
                       :structured-output :query lib/current-limit))))))
    (testing "Metabot receives a teaching error when two keys resolve to the same name"
      (let [entries (tools/entries [construct/construct-notebook-query-tool])
            outcome (tools.runtime/invoke entries
                                          {:profile-id :nlq
                                           :metabot    nil
                                           :user-scope #{"agent:notebook:create"}
                                           :tool-names (set (keys entries))}
                                          "construct_notebook_query"
                                          {:query       (assoc-in query [:stages 0 :limit] 10)
                                           :title       "Order IDs"
                                           :description "IDs of orders."})]
        (is (= {:class :recoverable, :code :metabase.metabot.tools.recoverable.pipeline/conflicting-stage-keys}
               (:error outcome)))
        (is (str/includes? (:output outcome) "\"limit \""))
        (is (str/includes? (:output outcome) "Keep only \"limit\""))))))

(deftest export-validation-failures-are-internal-errors-test
  (with-mp-and-stubs!
    (fn []
      (let [export-query (mt/original-fn #'repr.resolve/export-query)]
        (mt/with-dynamic-fn-redefs [repr.resolve/export-query
                                    (fn [& args]
                                      (assoc-in (apply export-query args) ["stages" 0 "filters"] {"op" ">"}))]
          (let [caught (try
                         (tools/with-pipeline-errors
                           (construct/execute-representations-query orders-id-query))
                         (catch Throwable e e))
                entries (tools/entries [construct/construct-notebook-query-tool])
                outcome (tools.runtime/invoke entries
                                              {:profile-id :nlq :metabot nil
                                               :user-scope #{"agent:notebook:create"}
                                               :tool-names (set (keys entries))}
                                              "construct_notebook_query"
                                              {:query orders-id-query
                                               :title "Order IDs" :description "IDs of orders."})]
            (is (nil? (:error (ex-data caught))))
            (is (= :unrecoverable (:class (tools.error/classify caught))))
            (is (= test-util/internal-failure outcome))))))))

(deftest metadata-lookup-failures-propagate-test
  (with-mp-and-stubs!
    (fn []
      (doseq [[label failure] (metadata-lookup-failures)]
        (testing label
          (mt/with-dynamic-fn-redefs [lib.metadata.protocols/metadatas-for-table (fn [& _] (throw failure))]
            (let [caught (try
                           (construct/execute-representations-query orders-id-query)
                           (catch Throwable e e))]
              (is (identical? failure caught))
              (is (nil? (:agent-error? (ex-data caught))))
              (is (nil? (:status-code (ex-data caught)))))))))))

(deftest metadata-validation-errors-are-agent-input-errors-test
  (with-mp-and-stubs!
    (fn []
      (let [failure (ex-info "Unknown field" {:error :unknown-field})]
        (mt/with-dynamic-fn-redefs [lib.metadata.protocols/metadatas-for-table (fn [& _] (throw failure))]
          (let [caught (try
                         (construct/execute-representations-query orders-id-query)
                         (catch clojure.lang.ExceptionInfo e e))]
            (is (= {:error :unknown-field :agent-error? true :status-code 400} (ex-data caught)))
            (is (= "Unknown field" (ex-message caught)))
            (is (identical? failure (ex-cause caught)))))))))

(deftest ^:parallel authored-errors-in-toucan-scopes-test
  (doseq [[status database-error?] [[nil false] [500 true]]
          data [{:error :unknown-field} {:agent-error? true}]]
    (is (= database-error?
           (construct/database-error?
            (ex-info "Failure" (assoc data :status-code status :toucan2/context-trace [])))))))

(deftest ^:parallel database-errors-with-client-status-test
  (doseq [[label cause] (metadata-lookup-failures)
          status-code [400 403]]
    (testing label
      (let [e (ex-info "Lookup failed" {:status-code status-code} cause)]
        (is (false? (construct/database-error? e)))
        (is (true? (construct/database-error? e {:ignore-status? true}))))))
  (doseq [data [{:status-code 400} {:agent-error? true} {:error :unknown-field}]]
    (is (false? (construct/database-error?
                 (ex-info "Invalid input" {:status-code 400}
                          (ex-info "Validation detail" (assoc data :toucan2/context-trace [])))
                 {:ignore-status? true}))))
  (is (false? (construct/database-error? (ex-info "Bad input" {:status-code 400}) {:ignore-status? true}))))

(deftest declared-errors-in-toucan-scopes-are-recoverable-test
  (with-mp-and-stubs!
    (fn []
      (doseq [status-code [nil 400]
              agent-error? [false true]]
        (mt/with-dynamic-fn-redefs [lib.metadata.protocols/metadatas-for-table
                                    (fn [& _]
                                      (t2/with-connection [_conn]
                                        (throw (ex-info "Representations query has an invalid structure."
                                                        (cond-> {:error :invalid-representations-query}
                                                          status-code (assoc :status-code status-code)
                                                          agent-error? (assoc :agent-error? true))))))]
          (let [caught (try
                         (construct/execute-representations-query orders-id-query)
                         (catch clojure.lang.ExceptionInfo e e))
                entries (tools/entries [construct/construct-notebook-query-tool])
                outcome (tools.runtime/invoke entries
                                              {:profile-id :nlq :metabot nil
                                               :user-scope #{"agent:notebook:create"}
                                               :tool-names (set (keys entries))}
                                              "construct_notebook_query"
                                              {:query orders-id-query
                                               :title "Order IDs" :description "IDs of orders."})]
            (is (contains? (ex-data caught) :toucan2/context-trace))
            (is (=? {:agent-error? true :status-code 400 :error :invalid-representations-query}
                    (ex-data caught)))
            (is (= {:output "Representations query has an invalid structure."
                    :error {:class :recoverable
                            :code :metabase.metabot.tools.recoverable.pipeline/invalid-representations-query}}
                   outcome))
            (is (nil? (#'agent/terminal-error-message {} [{:type :tool-output :result outcome}] 0)))))))))

(deftest metadata-lookup-failures-are-internal-errors-test
  (with-mp-and-stubs!
    (fn []
      (doseq [[label failure] (metadata-lookup-failures)]
        (testing label
          (mt/with-dynamic-fn-redefs [lib.metadata.protocols/metadatas-for-table (fn [& _] (throw failure))]
            (let [entries (tools/entries [construct/construct-notebook-query-tool])
                  outcome (tools.runtime/invoke entries
                                                {:profile-id :nlq :metabot nil
                                                 :user-scope #{"agent:notebook:create"}
                                                 :tool-names (set (keys entries))}
                                                "construct_notebook_query"
                                                {:query orders-id-query
                                                 :title "Order IDs" :description "IDs of orders."})]
              (is (= test-util/internal-failure outcome)))))))))

(deftest implicit-join-happy-path-test
  (testing "cross-table breakout gets auto-wired with a :source-field after repair"
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["count" {}]]
                                     "breakout"     [["field" {}
                                                      ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]]]}]}))
              q (get-in result [:structured-output :query])
              breakout-field (get-in q [:stages 0 :breakout 0])
              field-opts (second breakout-field)]
          (testing "field-id is resolved to PRODUCTS.CATEGORY (201)"
            (is (= 201 (nth breakout-field 2))))
          (testing "source-field is populated with ORDERS.PRODUCT_ID (102)"
            (is (= 102 (:source-field field-opts)))))))))

(deftest ambiguous-field-recovery-hint-test
  (with-mp-and-stubs!
    (fn []
      (let [ambiguous-mp (lib.tu/mock-metadata-provider
                          {:database (lib.metadata/database mp)
                           :tables   [(lib.metadata/table mp 10)]
                           :fields   (conj (vec (lib.metadata/fields mp 10))
                                           (assoc (lib.metadata/field mp 101) :id 103))})]
        (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (constantly ambiguous-mp)]
          (let [e (try
                    (construct/execute-representations-query
                     (query-data {"lib/type" "mbql/query"
                                  "stages" [{"source-table" ["Sample" "PUBLIC" "ORDERS"]
                                             "fields" [["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]}]})
                     {:recovery-hint v1-hints/recovery-hint})
                    (catch clojure.lang.ExceptionInfo e e))]
            (is (=? {:error :ambiguous-field :agent-error? true} (ex-data e)))
            (is (str/ends-with? (ex-message e)
                                (str "The field name matches more than one column in this table, "
                                     "so it cannot be referenced by name. "
                                     "Tell the user about the ambiguous column name.")))))))))

(deftest implicit-join-ambiguous-surfaces-agent-error-test
  (with-ambiguous-mp-and-stubs!
    (fn []
      (try
        (construct/execute-representations-query
         (query-data
          {"lib/type" "mbql/query"
           "database" "Sample"
           "stages"   [{"lib/type"     "mbql.stage/mbql"
                        "source-table" ["Sample" "PUBLIC" "ORDERS"]
                        "aggregation"  [["count" {}]]
                        "breakout"     [["field" {}
                                         ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]]]}]}))
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (let [d   (ex-data e)
                msg (ex-message e)]
            (is (true? (:agent-error? d)))
            (is (= :ambiguous-fk (:error d)))
            (testing "diagnostic names the source table and points at `source-field`"
              (is (re-find #"ORDERS" msg))
              (is (re-find #"source-field" msg)))
            (testing "FK column names are NOT enumerated (S1 info-leak parity)"
              (is (not (re-find #"PRODUCT_ID" msg))))))))))

(deftest llm-writes-wrong-db-name-in-source-table-fails-loudly-test
  (testing (str "Post step-14-follow-up, database identity is derived from the first stage's\n"
                "`source-table:` FK (first element = db name). If the LLM writes\n"
                "`source-table: [Sample, PUBLIC, ORDERS]` against an instance whose DB is named\n"
                "`Sample Database`, the lookup fails fast with a clear `:unknown-database`\n"
                "`:agent-error?`. The LLM gets a useful nudge in the error message; the prompt\n"
                "change to use the canonical name from search / `read_resource` is the real long-term fix.")
    ;; This fixture's MP-name is "Sample Database". We DON'T stub `resolve-database-id-from-first-stage`
    ;; here - we want the actual function to run against `name = "Sample"` and observe the
    ;; not-found behaviour.
    (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp-sample-database)
                                construct/resolve-database-id-from-first-stage
                                (fn [parsed]
                                  (let [db-name (get-in parsed ["stages" 0 "source-table" 0])]
                                    (if (= db-name "Sample Database")
                                      1
                                      (throw (ex-info (str "Unknown database: `" db-name "`.")
                                                      {:agent-error? true
                                                       :status-code  400
                                                       :error        :unknown-database
                                                       :database     db-name})))))]
      (let [query (query-data
                   {"lib/type" "mbql/query"
                    "stages"   [{"lib/type"     "mbql.stage/mbql"
                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                 "aggregation"  [["count" {}]]}]})]
        (try
          (construct/execute-representations-query query)
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (testing "surfaces as :agent-error? with :unknown-database"
                (is (true? (:agent-error? d)))
                (is (= :unknown-database (:error d)))
                (is (= "Sample" (:database d))))
              (testing "error message includes the offending name"
                (is (re-find #"Sample" (ex-message e)))))))))))

(deftest llm-orders-by-inline-aggregation-reproducer-test
  (testing (str "Reproducer: when the LLM writes `order-by` by re-stating the aggregation\n"
                "expression inline (`[desc, {}, [sum, {}, [field, {}, FK]]]`) instead of using\n"
                "an aggregation reference, the repair pass rewrites it to one. The inline form\n"
                "is valid MBQL 5, but legacy MBQL allows only a ref in `:order-by`, so a query\n"
                "converted to legacy MBQL would fail to load. Triggered by the natural-language\n"
                "request 'total revenue per product category' - the LLM adds a sort by\n"
                "revenue desc and writes the order-by inline.")
    (with-mp-and-stubs!
      (fn []
        (let [query (query-data
                     {"lib/type" "mbql/query"
                      "database" "Sample"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                   "aggregation"  [["sum" {}
                                                    ["field" {}
                                                     ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]]
                                   "breakout"     [["field" {}
                                                    ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]]]
                                   "order-by"     [["desc" {}
                                                    ["sum" {}
                                                     ["field" {}
                                                      ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]]]}]})
              ;; The inline form is valid MBQL 5, so the construct call succeeds either way; what
              ;; matters is that the repair pass replaced it with an aggregation reference.
              result   (try
                         (construct/execute-representations-query query)
                         (catch clojure.lang.ExceptionInfo e e))]
          (testing "the pipeline produces a runnable query (not just an apparently-resolved one)"
            (is (not (instance? clojure.lang.ExceptionInfo result))
                (str "Pipeline failed with: "
                     (when (instance? clojure.lang.ExceptionInfo result)
                       (pr-str {:msg (ex-message result) :data (ex-data result)}))))
            (when-not (instance? clojure.lang.ExceptionInfo result)
              (let [q        (get-in result [:structured-output :query])
                    agg-uuid (get-in q [:stages 0 :aggregation 0 1 :lib/uuid])]
                (testing "order-by refers to the stage's aggregation, not an inline copy of it"
                  (is (string? agg-uuid))
                  (is (=? [[:desc {} [:aggregation {} agg-uuid]]]
                          (get-in q [:stages 0 :order-by]))))))))))))

;;; ============================================================
;;; Step-14-follow-up contract: database identity from `stages[0]`
;;; ============================================================

(deftest resolve-database-id-missing-source-in-first-stage-test
  (testing "first stage with neither `source-table:` nor `source-card:` surfaces :missing-source-in-first-stage"
    (try
      (construct/resolve-database-id-from-first-stage
       {"lib/type" "mbql/query"
        "stages"   [{"lib/type" "mbql.stage/mbql"
                     "aggregation" [["count" {}]]}]})
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (true? (:agent-error? d)))
          (is (= :missing-source-in-first-stage (:error d))))))))

(deftest resolve-database-id-non-string-source-card-test
  (testing "`source-card:` that isn't a string is ignored and we fall through to missing-source"
    (try
      (construct/resolve-database-id-from-first-stage
       {"lib/type" "mbql/query"
        "stages"   [{"lib/type"    "mbql.stage/mbql"
                     "source-card" 42}]})
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (let [d (ex-data e)]
          (is (true? (:agent-error? d)))
          (is (= :missing-source-in-first-stage (:error d))))))))

(deftest resolve-database-id-metabase-uri-in-source-table-test
  (testing (str "When the LLM writes `source-table: metabase://<type>/<id>` (confusing the\n"
                "`metabase://...` URIs it sees in entity references with a query source handle),\n"
                "we emit a directive `:uri-in-source-table` `:agent-error?` with a type-aware\n"
                "recovery hint rather than the generic `:missing-source-in-first-stage`.")
    (testing "metric URI - hint explains metric-as-aggregation pattern"
      (try
        (construct/resolve-database-id-from-first-stage
         {"lib/type" "mbql/query"
          "stages"   [{"lib/type"     "mbql.stage/mbql"
                       "source-table" "metabase://metric/76"}]})
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)]
            (is (true? (:agent-error? d)))
            (is (= :uri-in-source-table (:error d)))
            (is (= "metric" (:entity-type d)))
            (is (= "76" (:entity-id d)))
            (is (= "metabase://metric/76" (:source-table d)))
            (testing "the recovery sentence is the caller's, so the throw carries only the facts to build it"
              (is (= "`source-table:` does not accept URIs like `metabase://metric/76`." (ex-message e)))
              (is (re-find #"aggregation" (v1-hints/recovery-hint d))
                  "v1's table points at aggregation-clause recovery")
              (is (re-find #"base_table_fully_qualified_name" (v1-hints/recovery-hint d))
                  "v1's table names the attribute the LLM looks up on the metric")
              (is (re-find #"aggregation" (message/render (v2-hints/recovery-hint d)))
                  "v2's table points at aggregation-clause recovery too, in its own vocabulary"))))))
    (testing "question / model URI - hint points at `source-card:`"
      (doseq [t ["question" "model" "card"]]
        (try
          (construct/resolve-database-id-from-first-stage
           {"lib/type" "mbql/query"
            "stages"   [{"lib/type"     "mbql.stage/mbql"
                         "source-table" (str "metabase://" t "/9")}]})
          (is false (str "expected throw for " t))
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :uri-in-source-table (:error d)))
              (is (= t (:entity-type d)))
              (is (re-find #"source-card" (v1-hints/recovery-hint d))
                  (str "v1 hint for " t " points at source-card:"))
              (is (re-find #"source-card" (message/render (v2-hints/recovery-hint d)))
                  (str "v2 hint for " t " points at source-card:")))))))
    (testing "table URI - hint points at portable FK form"
      (try
        (construct/resolve-database-id-from-first-stage
         {"lib/type" "mbql/query"
          "stages"   [{"lib/type"     "mbql.stage/mbql"
                       "source-table" "metabase://table/42"}]})
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)]
            (is (= :uri-in-source-table (:error d)))
            (is (= "table" (:entity-type d)))
            (is (re-find #"portable FK" (v1-hints/recovery-hint d)))
            (is (re-find #"numeric table id" (message/render (v2-hints/recovery-hint d))))))))))

(deftest execute-representations-query-unknown-db-in-source-table-test
  (testing (str "Post step-14-follow-up the first stage's `source-table[0]` is the sole source\n"
                "of truth for the application database. A DB name that doesn't match any app\n"
                "DB surfaces `:unknown-database` at the `resolve-database-id-from-first-stage`\n"
                "step, reflagged `:agent-error?` for the LLM.")
    ;; No with-mp-and-stubs! - we want the DB-name-not-found path to trigger.
    (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp)
                                construct/resolve-database-id-from-first-stage
                                (fn [parsed]
                                  (let [db-name (get-in parsed ["stages" 0 "source-table" 0])]
                                    (if (= db-name "Sample")
                                      1
                                      (throw (ex-info (str "Unknown database: `" db-name "`.")
                                                      {:agent-error? true
                                                       :status-code  400
                                                       :error        :unknown-database
                                                       :database     db-name})))))]
      (try
        (construct/execute-representations-query
         (query-data
          {"lib/type" "mbql/query"
           "stages"   [{"lib/type"     "mbql.stage/mbql"
                        "source-table" ["OtherDB" "PUBLIC" "ORDERS"]
                        "aggregation"  [["count" {}]]}]}))
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (let [d (ex-data e)]
            (is (true? (:agent-error? d)))
            (is (= :unknown-database (:error d)))
            (is (re-find #"OtherDB" (ex-message e)))))))))

;;; ============================================================
;;; Step-8 contract: multi-stage queries
;;; ============================================================

(deftest multi-stage-post-aggregation-filter-end-to-end-test
  (testing (str "Two-stage query: aggregate orders by product id in stage 0, filter where\n"
                "`count > 10` in stage 1. The stage-1 filter references the aggregation output\n"
                "by string name (`count`) without `base-type` - a recurring LLM mistake -\n"
                "and the cross-stage field-type inference pass (per `repr-plan.md` step 8)\n"
                "silently fills it in so the resolver + lib/query accept the query.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["count" {}]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "filters"  [[">" {} ["field" {} "count"] 10]]}]}))
              q (get-in result [:structured-output :query])]
          (testing "two-stage shape preserved"
            (is (= 2 (count (:stages q))))
            (is (= 10 (get-in q [:stages 0 :source-table])))
            (is (nil? (get-in q [:stages 1 :source-table]))))
          (testing "stage-1 filter resolved into a real `:>` clause whose field carries types"
            (let [filter-clause (get-in q [:stages 1 :filters 0])
                  field-clause  (nth filter-clause 2)
                  field-opts    (nth field-clause 1)]
              (is (= :> (first filter-clause)))
              (is (= :field (first field-clause)))
              (is (= "count" (nth field-clause 2)))
              (is (= :type/Integer (:base-type field-opts)))
              (is (= :type/Integer (:effective-type field-opts)))))
          (testing "result-columns reflect the post-filter stage's output"
            (is (= #{"PRODUCT_ID" "count"}
                   (set (mapv :name (get-in result [:structured-output :result-columns])))))))))))

(deftest multi-stage-respects-explicit-base-type-test
  (testing (str "If the LLM happens to write `base-type` on a cross-stage ref already, repair\n"
                "leaves it alone. Confirms the inference pass is additive, not overwriting.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["count" {}]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "filters"  [[">" {} ["field" {"base-type" "type/Integer"} "count"] 10]]}]}))
              q (get-in result [:structured-output :query])
              field-opts (get-in q [:stages 1 :filters 0 2 1])]
          (is (= :type/Integer (:base-type field-opts))))))))

(deftest multi-stage-three-stage-chain-test
  (testing (str "A three-stage query: aggregate \u2192 filter (stage 1, references `count`) \u2192\n"
                "order-by (stage 2, references `count` again). Verifies that the cross-stage\n"
                "inference pass walks all stages, not just stage 1.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["count" {}]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "filters"  [[">" {} ["field" {} "count"] 10]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "order-by" [["desc" {} ["field" {} "count"]]]}]}))
              q (get-in result [:structured-output :query])]
          (is (= 3 (count (:stages q))))
          (testing "stage 1's cross-stage filter ref carries inferred base-type"
            (is (= :type/Integer (get-in q [:stages 1 :filters 0 2 1 :base-type]))))
          (testing "stage 2's cross-stage order-by ref also carries inferred base-type"
            (is (= :type/Integer (get-in q [:stages 2 :order-by 0 2 1 :base-type])))))))))

(deftest multi-stage-unknown-cross-stage-column-surfaces-error-test
  (testing (str "If the LLM references a column name that the previous stage doesn't produce,\n"
                "the cross-stage assert pass raises an :agent-error? naming the column and\n"
                "listing the valid ones, rather than passing a typeless ref through into a\n"
                "non-runnable query (BOT-1442).")
    (with-mp-and-stubs!
      (fn []
        (let [e (try
                  (construct/execute-representations-query
                   (query-data
                    {"lib/type" "mbql/query"
                     "database" "Sample"
                     "stages"   [{"lib/type"     "mbql.stage/mbql"
                                  "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                  "aggregation"  [["count" {}]]
                                  "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}
                                 {"lib/type" "mbql.stage/mbql"
                                  "filters"  [[">" {} ["field" {} "no_such_column"] 10]]}]}))
                  nil (catch clojure.lang.ExceptionInfo ex ex))]
          (is (some? e))
          (let [d (ex-data e)]
            (is (true? (:agent-error? d)))
            (is (= :unresolved-cross-stage-field (:error d)))
            (is (contains? (set (:available d)) "count"))
            (is (re-find #"no_such_column" (ex-message e)))))))))

(deftest multi-stage-aggregation-display-name-recovered-end-to-end-test
  (testing (str "BOT-1442 (Cynthia): a stage-1 breakout that references a previous stage's\n"
                "aggregation column by its UI display label (`Max of Doubled`) instead of the\n"
                "machine name (`max`) is recovered end-to-end: the tool succeeds, the ref is\n"
                "rewritten to `max` with a stamped base-type, and the resolved query is runnable.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "expressions"  {"Doubled" ["*" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] 2]}
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]
                                     "aggregation"  [["max" {} ["expression" {} "Doubled"]]]}
                                    {"lib/type"    "mbql.stage/mbql"
                                     "breakout"    [["field" {} "Max of Doubled"]]
                                     "aggregation" [["count" {}]]}]}))
              q             (get-in result [:structured-output :query])
              stage1-bo     (get-in q [:stages 1 :breakout 0])]
          (testing "the display label was rewritten to the aggregation's machine name"
            (is (= "max" (nth stage1-bo 2))))
          (testing "the recovered ref carries a base-type (schema-valid, runnable)"
            (is (some? (:base-type (nth stage1-bo 1))))
            (is (nil? (#'construct/query-not-runnable-explanation q)))))))))

;;; ============================================================
;;; Expression-editor diagnostics gate (post-resolve, mirrors FE `diagnose-expression`)
;;; ============================================================

(defn- editor-rejection
  "Run `query` through the tool and return the thrown ExceptionInfo, or nil on success."
  [string-keyed-query]
  (try
    (construct/execute-representations-query (query-data string-keyed-query))
    nil
    (catch clojure.lang.ExceptionInfo ex ex)))

(deftest offset-in-custom-column-surfaces-error-end-to-end-test
  (testing (str "BOT-1442 sibling: an `offset` in a custom column surfaces a loud, retryable\n"
                "agent-error through the tool, instead of building a query the editor silently\n"
                "can't run. The resolved query schema rejects any aggregation/window clause in\n"
                "`:expressions`, so this is caught by the canRun-mirror gate, whose message\n"
                "points the LLM at the misplaced-`offset` cause.")
    (with-mp-and-stubs!
      (fn []
        (doseq [exprs [{"Prev" ["offset" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] -1]}
                       ;; offset nested inside a larger expression is caught too
                       {"Delta" ["-" {}
                                 ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                 ["offset" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] -1]]}]]
          (let [e (editor-rejection
                   {"lib/type" "mbql/query"
                    "database" "Sample"
                    "stages"   [{"lib/type"     "mbql.stage/mbql"
                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                 "expressions"  exprs
                                 "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}]})]
            (is (some? e))
            (is (true? (:agent-error? (ex-data e))))
            (is (= :query-not-runnable (:error (ex-data e))))
            (is (re-find #"`offset` cannot be custom columns" (ex-message e)))
            (is (str/includes? (ex-message e) "Failing paths: stages[0].expressions[0]:"))
            (is (re-find #"non-aggregation expression" (ex-message e)))))))))

(deftest editor-gate-offset-in-filter-surfaces-error-end-to-end-test
  (testing (str "An `offset` anywhere inside a `filters:` clause surfaces an\n"
                ":expression-editor-rejection agent-error - the editor rejects OFFSET in\n"
                "custom filters even though the query schema accepts it.")
    (with-mp-and-stubs!
      (fn []
        (let [e (editor-rejection
                 {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "filters"      [[">" {}
                                                ["offset" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] -1]
                                                10]]}]})]
          (is (some? e))
          (is (true? (:agent-error? (ex-data e))))
          (is (= :expression-editor-rejection (:error (ex-data e))))
          (is (= :filter (:mode (ex-data e))))
          (is (re-find #"OFFSET is not supported in custom filters" (ex-message e))))))))

(deftest aggregation-without-aggregation-function-explained-test
  (testing "an aggregation with no aggregation function in it is explained, with how to fix it"
    (with-mp-and-stubs!
      (fn []
        (let [e (editor-rejection
                 {"lib/type" "mbql/query"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "aggregation"  [["+" {} 1 2]]}]})]
          (is (= :query-not-runnable (:error (ex-data e))))
          (is (str/ends-with? (ex-message e)
                              (str ": Aggregations should contain at least one aggregation function. Wrap the "
                                   "calculation in one, such as `sum` or `count`, or move a per-row calculation "
                                   "to `expressions:`."))))))))

(deftest editor-rejection-between-message-test
  (with-mp-and-stubs!
    (fn []
      (let [e (editor-rejection
               {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "filters"      [["between" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                              1 true]]}]})]
        (is (= :expression-editor-rejection (:error (ex-data e))))
        (is (= (str "The query builder's expression editor rejects a `filters:` clause in stage 0: "
                    "Types are incompatible. The query would build but could not be visualized or saved "
                    "- rewrite the offending clause.")
               (ex-message e)))))))

(deftest editor-gate-offset-nested-in-aggregation-function-surfaces-error-end-to-end-test
  (testing (str "A window function embedded *inside* an aggregation function\n"
                "(`sum(offset(...))`) surfaces an :expression-editor-rejection agent-error -\n"
                "only the outer position (`offset(sum(...))`) is supported.")
    (with-mp-and-stubs!
      (fn []
        (let [e (editor-rejection
                 {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "aggregation"  [["sum" {}
                                                ["offset" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] -1]]]
                               "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}]})]
          (is (some? e))
          (is (true? (:agent-error? (ex-data e))))
          (is (= :expression-editor-rejection (:error (ex-data e))))
          (is (= :aggregation (:mode (ex-data e)))))))))

(deftest editor-gate-offset-in-supported-positions-passes-end-to-end-test
  (testing "`offset` in its supported positions does NOT trigger the editor gate"
    (with-mp-and-stubs!
      (fn []
        (testing "at the top of an aggregation (`offset(sum(...), -1)`)"
          (is (some? (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["offset" {}
                                                      ["sum" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]
                                                      -1]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}]})))))
        (testing "inside an `order-by`"
          (is (some? (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "order-by"     [["asc" {}
                                                      ["offset" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] -1]]]}]})))))))))

(deftest editor-gate-coerced-column-expression-passes-end-to-end-test
  (testing (str "The editor gate's unsuppressed type check does not false-positive on a\n"
                "coerced column: an expression that uses the column per its effective-type\n"
                "(`get-month` on a UNIX-seconds -> DateTime coercion) builds successfully.")
    (with-coerced-mp-and-stubs!
      (fn []
        (is (some? (construct/execute-representations-query
                    (query-data
                     {"lib/type" "mbql/query"
                      "database" "Sample"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                   "expressions"  {"Created Month" ["get-month" {}
                                                                    ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT_UNIX"]]]}}]}))))))))

(deftest editor-gate-type-incompatible-expression-surfaces-error-end-to-end-test
  (testing (str "The editor gate type-checks expressions (which the canRun-mirror schema gate\n"
                "suppresses): a non-boolean clause in `filters:` surfaces an\n"
                ":expression-editor-rejection agent-error.")
    (with-mp-and-stubs!
      (fn []
        (let [e (editor-rejection
                 {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "filters"      [["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]}]})]
          (is (some? e))
          (is (true? (:agent-error? (ex-data e))))
          (is (= :expression-editor-rejection (:error (ex-data e))))
          (is (= :filter (:mode (ex-data e))))
          (testing "no text column is involved, so there is no cast hint"
            (is (not (str/includes? (ex-message e) "text column")))
            (is (not (str/includes? (ex-message e) "[\"integer\"")))))))))

(deftest query-not-runnable-explanation-gate-test
  (testing (str "The runnability backstop returns nil for a runnable resolved query and a\n"
                "non-nil Malli explanation for one whose breakout field ref is missing its\n"
                "base-type (the BOT-1442 schema invalidity that disables the editor's run/save).")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["count" {}]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}]}))
              good (get-in result [:structured-output :query])
              ;; Corrupt a breakout field ref into a string-named ref with no base-type - the
              ;; exact shape that resolves structurally yet makes Lib.canRun false.
              bad  (assoc-in good [:stages 0 :breakout 0] [:field {} "PRODUCT_ID"])]
          (is (nil? (#'construct/query-not-runnable-explanation good)))
          (is (str/includes? (#'construct/query-not-runnable-explanation bad)
                             "stages[0].breakout[0][1].base-type: a field reference by name is missing `base-type`")))))))

;;; ============================================================
;;; Step-9 contract: expressions (custom columns)
;;; ============================================================

(deftest expression-map-shape-end-to-end-test
  (testing (str "The LLM-friendly `expressions: {Name: clause, …}` map shape is normalised\n"
                "to the canonical sequential MBQL 5 form with `lib/expression-name` stamped,\n"
                "and the resolved query carries the expression in its MBQL 5.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "expressions"  {"Doubled" ["*" {}
                                                                ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                                                2]}
                                     "aggregation"  [["sum" {} ["expression" {} "Doubled"]]]}]}))
              q      (get-in result [:structured-output :query])
              exprs  (get-in q [:stages 0 :expressions])]
          (is (vector? exprs))
          (is (= 1 (count exprs)))
          (let [[op opts] (first exprs)]
            (is (= :* op))
            (is (= "Doubled" (:lib/expression-name opts))))
          (testing "expression is referenced in aggregation"
            (let [agg (get-in q [:stages 0 :aggregation 0])]
              (is (= :sum (first agg)))
              (is (= :expression (first (nth agg 2))))
              (is (= "Doubled" (nth (nth agg 2) 2))))))))))

(deftest expression-sequential-shape-end-to-end-test
  (testing (str "Canonical sequential `expressions:` form with `lib/expression-name`\n"
                "already in options also works end-to-end.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "expressions"  [["+" {"lib/expression-name" "Plus10"}
                                                      ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                                      10]]
                                     "aggregation"  [["sum" {} ["expression" {} "Plus10"]]]}]}))
              q      (get-in result [:structured-output :query])
              exprs  (get-in q [:stages 0 :expressions])]
          (is (= 1 (count exprs)))
          (is (= "Plus10" (get-in (first exprs) [1 :lib/expression-name]))))))))

(deftest expression-in-breakout-end-to-end-test
  (testing "Expression can be referenced in `breakout:` - MBQL 5 accepts `[:expression ... name]` as a grouping key."
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "expressions"  {"HalfTotal" ["/" {}
                                                                  ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                                                  2]}
                                     "breakout"     [["expression" {} "HalfTotal"]]
                                     "aggregation"  [["count" {}]]}]}))
              q      (get-in result [:structured-output :query])
              b      (get-in q [:stages 0 :breakout 0])]
          (is (= :expression (first b)))
          (is (= "HalfTotal" (nth b 2))))))))

;;; ============================================================
;;; Step-10 contract: aggregation references via 0-based integer index
;;; ============================================================

(deftest bare-aggregation-clause-test
  (with-mp-and-stubs!
    (fn []
      (doseq [ordered? [false true]]
        (testing (str "single count aggregation, sorting enabled: " ordered?)
          (let [stage  (cond-> {"source-table" ["Sample" "PUBLIC" "ORDERS"]
                                "aggregation"  ["count" {}]}
                         ordered? (assoc "order-by" [["desc" {} ["aggregation" {} 0]]]))
                result (construct/execute-representations-query
                        (query-data {"lib/type" "mbql/query", "stages" [stage]}))
                query  (get-in result [:structured-output :query])
                aggs   (get-in query [:stages 0 :aggregation])]
            (is (mr/validate :metabase.lib.schema/query query))
            (is (= [:count] (mapv first aggs)))
            (when ordered?
              (is (= (get-in aggs [0 1 :lib/uuid])
                     (get-in query [:stages 0 :order-by 0 2 2]))))))))))

(deftest invalid-aggregation-entry-surfaces-agent-error-test
  (with-mp-and-stubs!
    (fn []
      (try
        (tools/handle construct/construct-notebook-query-tool
                      {:query (query-data {"lib/type" "mbql/query"
                                           "stages" [{"source-table" ["Sample" "PUBLIC" "ORDERS"]
                                                      "aggregation"  [["count" {}] 42]
                                                      "order-by"     [["desc" {} ["aggregation" {} 0]]]}]})}
                      {})
        (is false "Invalid aggregation entries should throw an exception")
        (catch clojure.lang.ExceptionInfo e
          (is (true? (:agent-error? (ex-data e))))
          (is (= 400 (:status-code (ex-data e))))
          (is (= {:class    :recoverable
                  :code     :metabase.metabot.tools.recoverable.pipeline/invalid-representations-query
                  :message  "Representations query has an invalid structure."
                  :recovery [{:uses #{}
                              :text (str "Invalid at stages[0].aggregation[1]: should be a vector, "
                                         "clause must be [operator-string, options-map, \u2026args]. "
                                         "Fix the named paths.")}]}
                 (select-keys (tools.error/classify e) [:class :code :message :recovery]))))))))

(deftest aggregation-ref-integer-index-in-order-by-end-to-end-test
  (testing (str "`[aggregation, {}, <index>]` in order-by is resolved to the canonical\n"
                "UUID-keyed MBQL 5 form, and the resolved query validates via lib/query.")
    (with-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "aggregation"  [["sum" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]
                                                     ["count" {}]]
                                     "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]
                                     "order-by"     [["desc" {} ["aggregation" {} 0]]]}]}))
              q      (get-in result [:structured-output :query])
              sum-agg (get-in q [:stages 0 :aggregation 0])
              order-ref (get-in q [:stages 0 :order-by 0 2])
              agg-uuid (get-in sum-agg [1 :lib/uuid])]
          (testing "target aggregation carries a lib/uuid string"
            (is (string? agg-uuid)))
          (testing "order-by ref is :aggregation with matching uuid string and types"
            (is (= :aggregation (first order-ref)))
            (is (= agg-uuid (nth order-ref 2)))
            (is (some? (get-in order-ref [1 :base-type])))))))))

(deftest aggregation-ref-out-of-range-surfaces-agent-error-end-to-end-test
  (testing "out-of-range integer agg-ref returns an agent-error with clear message"
    (with-mp-and-stubs!
      (fn []
        (try
          (construct/execute-representations-query
           (query-data
            {"lib/type" "mbql/query"
             "database" "Sample"
             "stages"   [{"lib/type"     "mbql.stage/mbql"
                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                          "aggregation"  [["count" {}]]
                          "order-by"     [["desc" {} ["aggregation" {} 7]]]}]}))
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (true? (:agent-error? d)))
              (is (= :aggregation-ref-out-of-range (:error d)))
              (is (re-find #"count at 0" (ex-message e))))))))))

;;; ============================================================
;;; source-card end-to-end (repr-plan step 11)
;;; ============================================================

(def ^:private card-entity-id
  "A valid 21-char NanoID - matches `serdes/entity-id?` regex so `import-mbql` actually picks
  up the `source-card` branch."
  "aBc123_456DefGhI789_K")

(def ^:private mp-with-card
  "Same warehouse shape as `mp` plus a saved-question Card whose result-metadata carries the
  column types the repair pass needs for field-reference inference."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
               {:id 20 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
               {:id 102 :name "PRODUCT_ID" :table-id 10 :base-type :type/Integer
                :fk-target-field-id 200}
               {:id 200 :name "ID"         :table-id 20 :base-type :type/Integer}
               {:id 201 :name "CATEGORY"   :table-id 20 :base-type :type/Text}]
    :cards    [{:id            500
                :name          "Saved Orders"
                :database-id   1
                :type          :question
                :entity-id     card-entity-id
                :dataset-query {:lib/type :mbql/query
                                :database 1
                                :stages   [{:lib/type     :mbql.stage/mbql
                                            :source-table 10}]}
                :result-metadata [{:name "ID"    :base-type :type/Integer}
                                  {:name "TOTAL" :base-type :type/Float}]}]}))

(defn- stub-content-store
  "Stands in for the app-DB store over a mock metadata provider, serving `row` by entity id and
  by numeric id. It answers from `row` rather than delegating to
  [[metabase.serialization.protocol.mp/unchecked-app-db-content-store]], so code that bypassed the store could not
  satisfy these tests by reaching the serdes resolver directly."
  [row]
  (reify protocol.mp/ContentStore
    (card-by-entity-id    [_ eid] (when (= eid (:entity_id row)) row))
    (measure-by-entity-id [_ _] nil)
    (segment-by-entity-id [_ _] nil)
    (card-by-id           [_ id] (when (= id (:id row)) row))
    (measure-by-id        [_ _] nil)
    (segment-by-id        [_ _] nil)))

(defn- with-card-mp-and-stubs! [f]
  (with-redefs [lib-be/application-database-metadata-provider (fn [_] mp-with-card)
                construct/resolve-database-id-from-first-stage (fn [_] 1)
                construct/permission-aware-content-store        (stub-content-store
                                                                 {:id 500 :database_id 1 :entity_id card-entity-id})
                api/read-check                                  allow-read-check
                api/query-check                                 allow-read-check]
    (f)))

(deftest source-card-end-to-end-test
  (testing "`source-card: <entity_id>` resolves to the card's numeric id and field references\nget their base-type stamped from the card's result-metadata"
    (with-card-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"    "mbql.stage/mbql"
                                     "source-card" card-entity-id
                                     "fields"      [["field" {} "TOTAL"]]
                                     "limit"       5}]}))
              q         (get-in result [:structured-output :query])
              stage     (get-in q [:stages 0])
              field-ref (get-in stage [:fields 0])]
          (testing "source-card resolved to numeric id"
            (is (= 500 (:source-card stage))))
          (testing "no leftover source-table"
            (is (not (contains? stage :source-table))))
          (testing "field reference kept the string name and got types from the card"
            (is (= :field (first field-ref)))
            (is (= "TOTAL" (nth field-ref 2)))
            (is (= :type/Float (get-in field-ref [1 :base-type]))))
          (testing "query-json exports the final numeric source-card back to its portable entity_id"
            (let [exported (get-in result [:structured-output :query-json])]
              (is (= card-entity-id
                     (get-in exported ["stages" 0 "source-card"]))))))))))

(deftest source-card-multi-stage-cross-stage-ref-end-to-end-test
  (testing
   (str "Regression (BOT-1604): a two-stage query whose FIRST stage sources from a\n"
        "`source-card:` (not `source-table:`), aggregating and breaking out on the card's own\n"
        "columns, with a SECOND stage that filters on the aggregation output by cross-stage\n"
        "name (`count`). `infer-cross-stage-field-types*` mini-resolves stage 0 to learn its\n"
        "returned columns' types, but stage 0's own `source-card` field refs (`ID` in the\n"
        "breakout) only get their `base-type` from `infer-source-card-field-types*` - if that\n"
        "pass runs AFTER the cross-stage pass, the mini-resolve of stage 0 fails\n"
        "schema-validation on its own untyped refs, is silently swallowed, and stage 1's\n"
        "`count` ref is left without `base-type` - failing the final `lib.schema/query`\n"
        "validation (\"missing required key\") every time, regardless of how the LLM retries.")
    (with-card-mp-and-stubs!
      (fn []
        (let [result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"    "mbql.stage/mbql"
                                     "source-card" card-entity-id
                                     "aggregation" [["count" {}]]
                                     "breakout"    [["field" {} "ID"]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "filters"  [[">" {} ["field" {} "count"] 10]]}]}))
              q             (get-in result [:structured-output :query])
              filter-clause (get-in q [:stages 1 :filters 0])
              field-clause  (nth filter-clause 2)]
          (testing "two-stage shape preserved, stage 0 keeps source-card"
            (is (= 2 (count (:stages q))))
            (is (= 500 (get-in q [:stages 0 :source-card]))))
          (testing "stage-1 cross-stage `count` ref resolved with an inferred base-type"
            (is (= :> (first filter-clause)))
            (is (= :field (first field-clause)))
            (is (= "count" (nth field-clause 2)))
            (is (= :type/Integer (get-in field-clause [1 :base-type])))))))))

(deftest source-card-unknown-entity-id-surfaces-agent-error-test
  (testing "a valid-shaped entity_id that does not resolve to any card returns :unknown-card with :agent-error? true"
    (with-card-mp-and-stubs!
      (fn []
        (try
          (construct/execute-representations-query
           (query-data
            {"lib/type" "mbql/query"
             "database" "Sample"
             ;; 21-char NanoID-shape so the serdes resolver actually dispatches on the
             ;; `source-card` branch; stub returns nil for this id so we exercise the
             ;; :unknown-card ex-info path.
             "stages"   [{"lib/type"    "mbql.stage/mbql"
                          "source-card" "zzzNotAReal0EntityId_"
                          "fields"      [["field" {"base-type" "type/Float"} "TOTAL"]]}]}))
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (true? (:agent-error? d)))
              (is (= :unknown-card (:error d))))))))))

(deftest source-card-schema-rejects-non-string-value-test
  (testing "`source-card:` must be a string entity_id; integer and other types are rejected at validation"
    (with-card-mp-and-stubs!
      (fn []
        (try
          (construct/execute-representations-query
           (query-data
            {"lib/type" "mbql/query"
             "database" "Sample"
             "stages"   [{"lib/type"    "mbql.stage/mbql"
                          "source-card" 500
                          "fields"      [["field" {"base-type" "type/Float"} "TOTAL"]]}]}))
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (is (true? (:agent-error? (ex-data e))))))))))

;;; ============================================================
;;; Quoted source-card column names are canonicalised before type inference (BOT-1587)
;;; ============================================================

(deftest source-card-quoted-column-name-canonicalized-test
  (testing
   (str "Regression (BOT-1587): the LLM sometimes references a `source-card:` column by a name\n"
        "that doesn't EXACTLY match a column the card returns - it quotes the name the way it\n"
        "would a SQL identifier, e.g. `[\"field\" {} \"\\\"TOTAL\\\"\"]` instead of\n"
        "`[\"field\" {} \"TOTAL\"]`. Without canonicalisation the `infer-source-card-field-types*`\n"
        "repair pass can't match a column, leaves `base-type` off, and (since `resolve-query`\n"
        "only transforms and production runs with Malli instrumentation off) the typeless\n"
        "string-named ref is stored on the card - then the FE crashes computing display info\n"
        "(`unable to determine the type of [\"field\" {} \"\\\"TOTAL\\\"\"]`).\n\n"
        "The repair pass now strips surrounding double-quotes when that makes the name match a\n"
        "real column, rewrites the ref to the canonical name, and stamps `base-type`.")
    (let [quoted-name "\"TOTAL\""              ; the literal value the LLM emitted: TOTAL wrapped in quotes
          query       (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"    "mbql.stage/mbql"
                                     "source-card" card-entity-id
                                     ;; quoted name in both a filter and the field selection
                                     "filters"     [["=" {} ["field" {} quoted-name] 100]]
                                     "fields"      [["field" {} quoted-name]]}]})]
      (with-card-mp-and-stubs!
        (fn []
          ;; No throw under default instrumentation - the canonicalised ref is now schema-valid.
          (let [result        (construct/execute-representations-query query)
                q             (get-in result [:structured-output :query])
                fields-ref    (get-in q [:stages 0 :fields 0])
                filter-clause (get-in q [:stages 0 :filters 0])
                filter-ref    (nth filter-clause 2)
                exported      (get-in result [:structured-output :query-json])
                exported-ref  (get-in exported ["stages" 0 "fields" 0])]
            (testing "field-selection ref: quotes stripped + base-type stamped"
              (is (= :field (first fields-ref)))
              (is (= "TOTAL" (nth fields-ref 2)) "surrounding double-quotes stripped to the canonical name")
              (is (= :type/Float (get-in fields-ref [1 :base-type]))))
            (testing "filter ref: same canonicalisation applies to nested clauses"
              (is (= "TOTAL" (nth filter-ref 2)))
              (is (= :type/Float (get-in filter-ref [1 :base-type]))))
            (testing "exported query-json carries the canonical name and base-type"
              (is (= "TOTAL" (nth exported-ref 2)))
              (is (= "type/Float" (get-in exported-ref [1 "base-type"]))))))))))

(deftest source-card-correct-column-name-stamps-base-type-test
  (testing
   (str "Control for `source-card-quoted-column-name-canonicalized-test`: the identical query\n"
        "with the *exact* column name `TOTAL` (no surrounding quotes) resolves cleanly and the\n"
        "exported field ref carries `base-type` from the card's result-metadata. Confirms the\n"
        "canonicalisation pass leaves already-correct names untouched.")
    (with-card-mp-and-stubs!
      (fn []
        (let [result    (construct/execute-representations-query
                         (query-data
                          {"lib/type" "mbql/query"
                           "database" "Sample"
                           "stages"   [{"lib/type"    "mbql.stage/mbql"
                                        "source-card" card-entity-id
                                        "filters"     [["=" {} ["field" {} "TOTAL"] 100]]
                                        "fields"      [["field" {} "TOTAL"]]}]}))
              exported  (get-in result [:structured-output :query-json])
              field-ref (get-in exported ["stages" 0 "fields" 0])
              opts      (nth field-ref 1)]
          (is (= "TOTAL" (nth field-ref 2)))
          (is (= "type/Float" (get opts "base-type"))))))))

;;; ============================================================
;;; Numeric-id dialect — accepted on the MCP v2 surface, rejected on the default (v1) surface
;;; ============================================================

(defmacro ^:private with-v2-surface
  "Run `body` with numeric ids accepted, the way
  `metabase.mcp.v2.common/execute-representations-query` binds it for the v2 dialect."
  [& body]
  `(binding [repr.resolve/*numeric-ids-allowed?* true]
     ~@body))

(deftest numeric-ids-rejected-on-default-surface-test
  (testing "the v1 surface keeps the portable-only contract: a numeric field id is a teaching error"
    (with-mp-and-stubs!
      (fn []
        (try
          (construct/execute-representations-query
           (query-data
            {"lib/type" "mbql/query"
             "stages"   [{"lib/type"     "mbql.stage/mbql"
                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                          "filters"      [["=" {} ["field" {} 100] 0]]}]}))
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (true? (:agent-error? d)))
              (is (= :numeric-field-id (:error d))))))))))

(deftest numeric-source-rejected-on-default-surface-test
  (testing "the v1 surface does not recognize a numeric source-table as a source at all"
    (try
      (construct/resolve-database-id-from-first-stage
       {"lib/type" "mbql/query"
        "stages"   [{"lib/type" "mbql.stage/mbql" "source-table" 10}]})
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (is (= :missing-source-in-first-stage (:error (ex-data e))))))))

(deftest numeric-ids-resolve-on-v2-surface-test
  (testing "on the MCP v2 surface a fully numeric query body resolves like the portable one"
    (with-mp-and-stubs!
      (fn []
        (with-v2-surface
          (let [result (construct/execute-representations-query
                        (query-data
                         {"lib/type" "mbql/query"
                          "stages"   [{"lib/type"     "mbql.stage/mbql"
                                       "source-table" 10
                                       "aggregation"  [["count" {}]]
                                       "filters"      [[">" {} ["field" {} 101] 0]]}]}))
                q      (get-in result [:structured-output :query])]
            (is (= :mbql/query (:lib/type q)))
            (is (= 1 (:database q)))
            (is (= 10 (get-in q [:stages 0 :source-table])))
            (testing "the numeric field ref survives resolution and gets its base-type stamped"
              (let [filter-ref (nth (get-in q [:stages 0 :filters 0]) 2)]
                (is (= [:field 101] [(first filter-ref) (nth filter-ref 2)]))
                (is (= :type/Float (get-in filter-ref [1 :base-type])))))))))))

(deftest numeric-implicit-join-resolves-on-v2-surface-test
  (testing "repair auto-wires `source-field` for a numeric field ref on an FK-related table"
    (with-mp-and-stubs!
      (fn []
        (with-v2-surface
          (let [result (construct/execute-representations-query
                        (query-data
                         {"lib/type" "mbql/query"
                          "stages"   [{"lib/type"     "mbql.stage/mbql"
                                       "source-table" 10
                                       "aggregation"  [["count" {}]]
                                       "breakout"     [["field" {} 201]]}]}))
                q            (get-in result [:structured-output :query])
                breakout-ref (get-in q [:stages 0 :breakout 0])]
            (is (= 201 (nth breakout-ref 2)))
            (is (= 102 (get-in breakout-ref [1 :source-field]))
                "the FK column from ORDERS to PRODUCTS is filled in, same as for a portable ref")))))))

(deftest with-recovery-hint-preserves-original-as-cause-test
  (testing (str "`with-recovery-hint` rebuilds the ex-info with the ORIGINAL exception as its\n"
                "cause, so the throw-site stack trace survives — not the original's own cause,\n"
                "which would drop the frame where the agent error was actually raised.")
    (let [original (ex-info "boom" {:agent-error? true :error :unknown-database})
          hinted   (#'construct/with-recovery-hint original (constantly "do the thing"))]
      (testing "message carries the hint"
        (is (= "boom\ndo the thing" (ex-message hinted))))
      (testing "the original exception is the direct cause (not its cause, which is nil here)"
        (is (identical? original (ex-cause hinted)))))))

(defn- with-recording-query-check!
  "Run `f`, recording every `[model id]` pair passed to `api/query-check`. Returns the set of
  `:model/Table` ids that were checked."
  [f]
  (let [checked (atom [])
        record  (fn ([obj] obj)
                  ([entity id] (swap! checked conj [entity id]) {:model entity :id id})
                  ([entity id & _] (swap! checked conj [entity id]) {:model entity :id id}))]
    (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_] mp)
                                construct/resolve-database-id-from-first-stage (fn [_] 1)
                                api/read-check  record
                                api/query-check record]
      (f))
    (into #{} (comp (filter (fn [[m _]] (= m :model/Table))) (map second)) @checked)))

(deftest numeric-field-ref-permission-checks-fk-target-table-test
  (testing (str "a bare numeric field ref on an FK-related table is permission-checked on that\n"
                "table before repair — the numeric surface must not bypass the check the portable\n"
                "form gets. Without collecting the numeric field id, `api/query-check` would never\n"
                "see the FK-target table, and a sandboxed user could break out by an id on a table\n"
                "they have no data perms for.")
    (with-v2-surface
      (let [tables (with-recording-query-check!
                     (fn []
                       (construct/execute-representations-query
                        (query-data
                         {"lib/type" "mbql/query"
                          "stages"   [{"lib/type"     "mbql.stage/mbql"
                                       "source-table" 10
                                       "aggregation"  [["count" {}]]
                                       "breakout"     [["field" {} 201]]}]}))))]
        (testing "the source table (ORDERS, 10) is checked"
          (is (contains? tables 10)))
        (testing "the FK-target table the numeric field lives on (PRODUCTS, 20) is checked"
          (is (contains? tables 20)))))))

(deftest numeric-field-ref-permission-check-blocks-forbidden-fk-target-test
  (testing (str "when data perms on the FK-target table are denied, the numeric field ref surfaces\n"
                "the 403 during the pre-repair check — the query never reaches repair's implicit-join\n"
                "auto-wire, so no `source-field` path for the forbidden table is exported to the agent.")
    (with-v2-surface
      (let [deny-table-20 (fn deny
                            ([obj] obj)
                            ([entity id] (deny entity id nil))
                            ([entity id & _]
                             (if (and (= entity :model/Table) (= id 20))
                               (throw (ex-info "You don't have permissions to do that." {:status-code 403}))
                               {:model entity :id id})))]
        (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_] mp)
                                    construct/resolve-database-id-from-first-stage (fn [_] 1)
                                    api/read-check  deny-table-20
                                    api/query-check deny-table-20]
          (try
            (construct/execute-representations-query
             (query-data
              {"lib/type" "mbql/query"
               "stages"   [{"lib/type"     "mbql.stage/mbql"
                            "source-table" 10
                            "aggregation"  [["count" {}]]
                            "breakout"     [["field" {} 201]]}]}))
            (is false "expected a throw, got a resolved query (permission bypass)")
            (catch clojure.lang.ExceptionInfo e
              ;; Numeric refs collapse a query-check denial to the same not-found a missing id
              ;; gets, so the status cannot be used to probe for tables. What this test guards is
              ;; unchanged: the denial stops resolution before repair's implicit-join auto-wire.
              (is (= 400 (:status-code (ex-data e))))
              (is (= :unknown-table-id (:error (ex-data e)))))))))))

;;; ----- numeric `source-card:` -----------------------------------------------------------

(defn- numeric-card-source
  "A v2-dialect first stage sourcing `card-id` by bare numeric id."
  [card-id]
  {"lib/type" "mbql/query"
   "stages"   [{"lib/type" "mbql.stage/mbql" "source-card" card-id}]})

(defn- with-stubbed-card!
  "Run `f` with `metabot.db/card` serving only card 500, and `api/read-check` bound to
  `read-check`. Stubs the model lookup rather than the content store: the numeric
  `source-card` branch resolves the database id straight off the card row, before any
  metadata provider or resolver exists."
  [read-check f]
  (mt/with-dynamic-fn-redefs [metabot.db/card (fn [id] (when (= id 500) {:id 500 :database_id 1}))
                              api/read-check  read-check]
    (f)))

(deftest numeric-source-card-resolves-database-id-test
  (testing "on the v2 surface a bare numeric `source-card:` resolves to the card's database id"
    (with-v2-surface
      (with-stubbed-card! allow-read-check
        (fn []
          (is (= 1 (construct/resolve-database-id-from-first-stage (numeric-card-source 500)))))))))

(deftest numeric-source-card-is-read-checked-test
  (testing "the numeric `source-card:` branch read-checks the card it resolves"
    (with-v2-surface
      (let [checked (atom [])]
        (with-stubbed-card! (fn [obj] (swap! checked conj obj) obj)
          (fn []
            (construct/resolve-database-id-from-first-stage (numeric-card-source 500))))
        (is (= [{:id 500 :database_id 1}] @checked)
            "the resolved card row is handed to api/read-check")))))

(deftest numeric-source-card-denied-never-yields-database-id-test
  (testing "a numeric `source-card:` the user cannot read never yields the database id"
    (with-v2-surface
      (with-stubbed-card! (fn [_] (throw (ex-info "You don't have permissions to do that."
                                                  {:status-code 403})))
        (fn []
          (try
            (construct/resolve-database-id-from-first-stage (numeric-card-source 500))
            (is false "expected a throw, got a resolved database id (permission bypass)")
            (catch clojure.lang.ExceptionInfo e
              ;; Collapsed to not-found, not 403: an unreadable card and an absent one must be
              ;; indistinguishable, or the status code probes for hidden cards. The check still
              ;; runs — that is what this test guards.
              (is (= :unknown-card-id (:error (ex-data e)))))))))))

(deftest numeric-source-card-read-checked-without-current-user-test
  (testing (str "the read check does not depend on `api/*current-user-id*` being bound.\n"
                "A user-less caller must fail closed like any other: guarding the check on a\n"
                "bound user makes the numeric branch fail OPEN, while its portable sibling\n"
                "(`tools.u/get-card-by-entity-id`) read-checks unconditionally.")
    (with-v2-surface
      (binding [api/*current-user-id* nil]
        (with-stubbed-card! (fn [_] (throw (ex-info "You don't have permissions to do that."
                                                    {:status-code 403})))
          (fn []
            (try
              (construct/resolve-database-id-from-first-stage (numeric-card-source 500))
              (is false "expected a throw, got a resolved database id (permission bypass)")
              (catch clojure.lang.ExceptionInfo e
                ;; The point here is that the check RUNS with no bound user; the denial is
                ;; collapsed to not-found like every other one.
                (is (= :unknown-card-id (:error (ex-data e))))))))))))

(deftest numeric-source-card-unknown-id-surfaces-agent-error-test
  (testing (str "a numeric `source-card:` naming no card surfaces `:unknown-card-id`, not a 404 — "
                "the numeric-specific key, since a numeric miss and a portable-entity_id miss want "
                "different recovery advice")
    (with-v2-surface
      (with-stubbed-card! allow-read-check
        (fn []
          (try
            (construct/resolve-database-id-from-first-stage (numeric-card-source 999))
            (is false "expected throw")
            (catch clojure.lang.ExceptionInfo e
              (let [d (ex-data e)]
                (is (true? (:agent-error? d)))
                (is (= :unknown-card-id (:error d)))
                (is (= 999 (:card-id d)))))))))))

;;; ----- numeric `source-table:` that resolves to nothing ----------------------------------

(deftest numeric-source-table-unknown-id-surfaces-agent-error-test
  (testing (str "a numeric `source-table:` naming no active table surfaces `:unknown-table-id`,\n"
                "distinct from the portable form's `:unknown-table` — the two want different\n"
                "recovery vocabulary, so the keys must not be collapsed.")
    (with-v2-surface
      (mt/with-dynamic-fn-redefs [metabot.db/readable-active-table-database-id (fn [_] nil)]
        (try
          (construct/resolve-database-id-from-first-stage
           {"lib/type" "mbql/query"
            "stages"   [{"lib/type" "mbql.stage/mbql" "source-table" 999}]})
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (true? (:agent-error? d)))
              (is (= :unknown-table-id (:error d)))
              (is (= 999 (:table-id d)))
              (testing "the id renders without locale digit grouping"
                (is (str/includes? (ex-message e) "999"))))))))))

;;; ----- recovery-hint passthrough ---------------------------------------------------------

(deftest with-recovery-hint-passthrough-test
  (testing "an error is returned unchanged when there is no hint to add"
    (let [original (ex-info "boom" {:agent-error? true :error :unknown-database})]
      (testing "no recovery-hint function at all"
        (is (identical? original (#'construct/with-recovery-hint original nil))))
      (testing "a recovery-hint function with nothing to say about this error"
        (is (identical? original (#'construct/with-recovery-hint original (constantly nil))))))))

(deftest portable-dialect-still-resolves-on-v2-surface-test
  (testing "surface isolation: the identical portable query resolves under both surfaces"
    (with-mp-and-stubs!
      (fn []
        (let [q  (query-data
                  {"lib/type" "mbql/query"
                   "stages"   [{"lib/type"     "mbql.stage/mbql"
                                "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                "aggregation"  [["count" {}]]}]})
              strip-run-specific #(match/replace-all %
                                    #'map? (dissoc &match :lib/uuid :lib/metadata))
              v1 (get-in (construct/execute-representations-query q) [:structured-output :query])
              v2 (with-v2-surface
                   (get-in (construct/execute-representations-query q) [:structured-output :query]))]
          (is (= 10 (get-in v1 [:stages 0 :source-table])))
          (is (= (strip-run-specific v1) (strip-run-specific v2))))))))

(deftest v2-surface-error-hints-name-v2-tools-test
  (testing "resolution errors under the v2 surface steer to browse_data/search, never read_resource"
    (with-mp-and-stubs!
      (fn []
        (with-v2-surface
          (try
            (construct/execute-representations-query
             (query-data
              {"lib/type" "mbql/query"
               "stages"   [{"lib/type"     "mbql.stage/mbql"
                            "source-table" ["Sample" "PUBLIC" "NOPE"]
                            "aggregation"  [["count" {}]]}]}))
            (is false "expected throw")
            (catch clojure.lang.ExceptionInfo e
              (let [hint (message/render (v2-hints/recovery-hint (ex-data e)))]
                (is (= :unknown-table (:error (ex-data e))))
                (is (re-find #"browse_data" hint))
                (is (not (re-find #"read_resource|metabase://" (str (ex-message e) hint))))))))))))

(deftest numeric-aggregation-index-ref-in-order-by-v2-test
  (testing (str "`[aggregation, {}, <index>]` composes with numeric field refs: the repair pass\n"
                "rewrites it to the canonical UUID-keyed form, so the agent never authors a lib/uuid")
    (with-mp-and-stubs!
      (fn []
        (with-v2-surface
          (let [result    (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" 10
                                          "aggregation"  [["sum" {} ["field" {} 101]]
                                                          ["count" {}]]
                                          "breakout"     [["field" {} 102]]
                                          "order-by"     [["desc" {} ["aggregation" {} 0]]]}]}))
                q         (get-in result [:structured-output :query])
                agg-uuid  (get-in q [:stages 0 :aggregation 0 1 :lib/uuid])
                order-ref (get-in q [:stages 0 :order-by 0 2])]
            (is (string? agg-uuid))
            (is (= :aggregation (first order-ref)))
            (is (= agg-uuid (nth order-ref 2)))))))))

;;; ============================================================
;;; Metric aggregations end-to-end: YoY growth via metric + offset
;;; ============================================================

(def ^:private metric-entity-id
  "A valid 21-char NanoID so `import-mbql` dispatches on the `[\"metric\" ...]` branch."
  "MetricRevenue_0000001")

(def ^:private mp-with-metric
  "ORDERS plus a metric card summing TOTAL. `CREATED_AT` supports the month breakout and the
  trailing time-interval filter."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
               {:id 105 :name "CREATED_AT" :table-id 10 :base-type :type/DateTime}]
    :cards    [{:id            900
                :name          "Revenue"
                :database-id   1
                :table-id      10
                :type          :metric
                :entity-id     metric-entity-id
                :dataset-query {:lib/type :mbql/query
                                :database 1
                                :stages   [{:lib/type     :mbql.stage/mbql
                                            :source-table 10
                                            :aggregation  [[:sum {}
                                                            [:field {:base-type :type/Float} 101]]]}]}}]}))

(defn- with-metric-mp-and-stubs! [f]
  (with-redefs [lib-be/application-database-metadata-provider (fn [_] mp-with-metric)
                construct/resolve-database-id-from-first-stage (fn [_] 1)
                construct/permission-aware-content-store        (stub-content-store
                                                                 {:id 900 :database_id 1 :entity_id metric-entity-id})
                api/read-check                                  allow-read-check
                api/query-check                                 allow-read-check]
    (f)))

(deftest metric-offset-growth-ratio-end-to-end-test
  (testing
   (str "a monthly YoY growth query built from a saved metric - `metric`, `offset(metric, -12)`,\n"
        "and the ratio `(metric - offset) / offset` - resolves to structured output: the metric\n"
        "refs get :effective-type stamped from the metric's definition, so the expression-editor\n"
        "gate accepts the nested arithmetic")
    (with-metric-mp-and-stubs!
      (fn []
        (let [m      ["metric" {} metric-entity-id]
              off    ["offset" {} m -12]
              result (construct/execute-representations-query
                      (query-data
                       {"lib/type" "mbql/query"
                        "database" "Sample"
                        "stages"   [{"lib/type"     "mbql.stage/mbql"
                                     "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                     "filters"      [["time-interval" {}
                                                      ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
                                                      -24 "month"]]
                                     "aggregation"  [m
                                                     off
                                                     ["/" {} ["-" {} m off] off]]
                                     "breakout"     [["field" {"temporal-unit" "month"}
                                                      ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]}
                                    {"lib/type" "mbql.stage/mbql"
                                     "filters"  [["time-interval" {}
                                                  ["field" {} "CREATED_AT"]
                                                  -12 "month"]]}]}))
              structured (:structured-output result)
              q          (:query structured)
              metric-refs (match/match-all (:stages q)
                            [:metric & _] &match)]
          (testing "the tool returns structured output rather than an expression-editor rejection"
            (is (string? (:query-id structured)))
            (is (vector? (:result-columns structured))))
          (testing "every resolved :metric ref carries :effective-type"
            (is (= 5 (count metric-refs)))
            (is (every? #(= :type/Float (:effective-type (nth % 1))) metric-refs)))
          (testing "query-json exports the metric back to its portable entity_id with the stamp"
            (let [exported     (:query-json structured)
                  exported-agg (get-in exported ["stages" 0 "aggregation" 0])]
              (is (= "metric" (nth exported-agg 0)))
              (is (= metric-entity-id (nth exported-agg 2)))
              (is (= "type/Float" (get-in exported-agg [1 "effective-type"])))
              (testing "and the export round-trips: re-running the exported form yields an equal export"
                (let [redo (construct/execute-representations-query (walk/keywordize-keys exported))]
                  (is (= exported (get-in redo [:structured-output :query-json]))))))))))))

;;; ============================================================
;;; Metric explicit-join feedback (BOT-1612)
;;;
;;; A metric on ORDERS explicitly joins CAMPAIGNS (NO foreign key from ORDERS) to reach
;;; CAMPAIGNS.NAME. The fix is feedback-based, not backend-materialization:
;;;   * the metric's /dimensions resource surfaces the joined dims + the exact join clause to
;;;     paste (see entity-details-test / llm-shape-test);
;;;   * a consumer query that INCLUDES that join is honored as-is (no rewrite);
;;;   * a consumer query that OMITS the join gets an actionable `:no-fk-path` error pointing at
;;;     the metric's dimensions resource - it is NOT silently repaired.
;;; ============================================================

(def ^:private metric-eid
  "Valid 21-char NanoID so `import-mbql` picks up the `[:metric …]` branch."
  "Metric123_456DefGhI78")

(def ^:private mock-db-id
  "Must not exist as a `metabase_database` row. `mp-metric` composes two mocks, and a
  `ComposedMetadataProvider` extends `CachedMetadataProvider` — so `protocol.mp/table-candidates`
  treats it as app-DB-backed once the app DB is up and resolves portable FKs against the app DB
  rather than this provider. With db id 1 that found the real Sample Database's ORDERS, which has
  no CAMPAIGN_ID, and the failure surfaced only once another namespace had booted the app DB."
  Integer/MAX_VALUE)

(def ^:private mp-metric-base
  "ORDERS(10) and CAMPAIGNS(30) with NO foreign key between them."
  (lib.tu/mock-metadata-provider
   {:database {:id mock-db-id :name "Sample"}
    :tables   [{:id 10 :name "ORDERS"    :schema "PUBLIC" :db-id mock-db-id}
               {:id 30 :name "CAMPAIGNS" :schema "PUBLIC" :db-id mock-db-id}]
    :fields   [{:id 100 :name "ID"          :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"       :table-id 10 :base-type :type/Float}
               {:id 102 :name "CAMPAIGN_ID" :table-id 10 :base-type :type/Integer} ;; NO :fk-target-field-id
               {:id 300 :name "ID"          :table-id 30 :base-type :type/Integer}
               {:id 301 :name "NAME"        :table-id 30 :base-type :type/Text}]}))

(def ^:private metric-definition
  "Count of ORDERS with an EXPLICIT (no-FK) join to CAMPAIGNS, for storage."
  (-> (lib/query mp-metric-base (lib.metadata/table mp-metric-base 10))
      (lib/join (lib/join-clause (lib.metadata/table mp-metric-base 30)
                                 [(lib/= (lib.metadata/field mp-metric-base 102)
                                         (lib.metadata/field mp-metric-base 300))]))
      (lib/aggregate (lib/count))))

(def ^:private mp-metric
  (lib.tu/mock-metadata-provider
   mp-metric-base
   {:cards [{:id 700 :name "Order Count by Campaign" :type :metric :database-id mock-db-id :table-id 10
             :entity-id metric-eid :dataset-query metric-definition}]}))

(defn- with-joined-metric-mp-and-stubs! [f]
  (with-redefs [lib-be/application-database-metadata-provider (fn [_] mp-metric)
                construct/resolve-database-id-from-first-stage (fn [_] mock-db-id)
                construct/permission-aware-content-store (stub-content-store
                                                          {:id 700 :database_id mock-db-id :entity_id metric-eid})
                api/read-check  allow-read-check
                api/query-check allow-read-check
                ;; `metric-details` gates its base table and every surfaced column on app-db
                ;; Table/sandbox read permissions. The mock provider's table ids have no
                ;; `:model/Table` rows, so those checks are stubbed open to keep this namespace
                ;; app-DB-free (see the fixture note above). That the surfaced dimensions ARE
                ;; permission-filtered is covered against real tables in entity-details-test.
                mi/can-read?                             (constantly true)
                mi/can-query?                            (constantly true)
                metabot.db/table                         (fn [id]
                                                           (-> (t2/instance :model/Table {:id id :can_query true})
                                                               (vary-meta assoc :can_read true)))
                entity-details/permission-filter-columns (fn [cols & _] cols)
                entity-details/verified-review?          (constantly false)]
    (f)))

;; The join clause the metric /dimensions resource hands the LLM (uuid-free), to paste into `joins:`.
(def ^:private advertised-campaigns-join
  {"lib/type"   "mbql/join"
   "fields"     "all"
   "strategy"   "left-join"
   "alias"      "Campaign"
   "conditions" [["=" {}
                  ["field" {"base-type" "type/Integer"} ["Sample" "PUBLIC" "ORDERS" "CAMPAIGN_ID"]]
                  ["field" {"base-type" "type/Integer" "join-alias" "Campaign"}
                   ["Sample" "PUBLIC" "CAMPAIGNS" "ID"]]]]
   "stages"     [{"lib/type" "mbql.stage/mbql" "source-table" ["Sample" "PUBLIC" "CAMPAIGNS"]}]})

(deftest metric-joined-breakout-with-explicit-join-is-honored-test
  (testing (str "A consumer query that INCLUDES the advertised explicit join (metric aggregation on "
                "ORDERS + join to CAMPAIGNS + breakout on CAMPAIGNS.NAME) is honored as-is: the join "
                "stays, the breakout resolves, and the joined column appears in the result columns. "
                "No backend materialization needed (BOT-1612).")
    (with-joined-metric-mp-and-stubs!
      (fn []
        (let [result     (construct/execute-representations-query
                          (query-data
                           {"lib/type" "mbql/query"
                            "database" "Sample"
                            "stages"   [{"lib/type"     "mbql.stage/mbql"
                                         "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                         "joins"        [advertised-campaigns-join]
                                         "aggregation"  [["metric" {} metric-eid]]
                                         "breakout"     [["field" {"join-alias" "Campaign"}
                                                          ["Sample" "PUBLIC" "CAMPAIGNS" "NAME"]]]}]}))
              structured (:structured-output result)
              q          (:query structured)
              joins      (get-in q [:stages 0 :joins])
              breakout   (get-in q [:stages 0 :breakout 0])]
          (testing "the LLM-authored join is preserved (exactly one, targeting CAMPAIGNS)"
            (is (=? [{:stages [{:source-table 30}]}] joins))
            (is (= "Campaign" (:alias (first joins)))))
          (testing "the breakout keeps its join-alias and resolves to CAMPAIGNS.NAME"
            (is (= "Campaign" (get-in breakout [1 :join-alias])))
            (is (= 301 (nth breakout 2))))
          (testing "CAMPAIGNS.NAME is a result column"
            (is (some #(= 301 (:field_id %)) (:result-columns structured)))))))))

(deftest metric-joined-breakout-without-join-errors-actionably-test
  (testing (str "A consumer query that OMITS the join (bare breakout on CAMPAIGNS.NAME) is NOT "
                "silently repaired: it errors :no-fk-path with an actionable message that explains "
                "the explicit join. The `metabase://` metric-dimensions URI is surface-specific "
                "vocabulary, so it lives in the v1 recovery-hint, not the base message (BOT-1612).")
    (with-joined-metric-mp-and-stubs!
      (fn []
        (try
          (construct/execute-representations-query
           (query-data
            {"lib/type" "mbql/query"
             "database" "Sample"
             "stages"   [{"lib/type"     "mbql.stage/mbql"
                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                          "aggregation"  [["metric" {} metric-eid]]
                          "breakout"     [["field" {} ["Sample" "PUBLIC" "CAMPAIGNS" "NAME"]]]}]})
           {:recovery-hint v1-hints/recovery-hint})
          (is false "expected throw")
          (catch clojure.lang.ExceptionInfo e
            (let [d (ex-data e)]
              (is (= :no-fk-path (:error d)))
              (is (:agent-error? d))
              (testing "base message is actionable and surface-neutral: explains the explicit join, no URI"
                (is (str/includes? (ex-message e) "joins:")))
              (testing "the v1 recovery-hint carries the `metabase://` metric-dimensions vocabulary"
                (is (str/includes? (ex-message e) "metabase://metric"))
                (is (str/includes? (v1-hints/recovery-hint d) "metabase://metric"))))))))))

(deftest metric-details-surfaced-artifacts-round-trip-test
  (testing (str "END-TO-END: the join AND the per-dimension reference that `metric-details` surfaces "
                "are pasteable verbatim - a consumer query built from BOTH resolves to CAMPAIGNS.NAME "
                "without :no-fk-path. Guards against surfacing a bare FK reference that dead-ends "
                "(BOT-1612).")
    (with-joined-metric-mp-and-stubs!
      (fn []
        (let [entry        (first (:join-required-dimensions
                                   (entity-details/metric-details
                                    (lib.metadata/card mp-metric 700) mp-metric {:field-values-fn identity})))
              surfaced-join (:join entry)
              name-ref      (:reference (first (filter #(= 301 (:field_id %)) (:dimensions entry))))]
          (testing "the surfaced reference is alias-qualified (NOT a bare portable FK that dead-ends)"
            (is (= "field" (first name-ref)))
            (is (some? (:join_alias entry)))
            (is (= (:join_alias entry) (get (second name-ref) "join-alias"))
                "the reference carries the metric join's alias, so QP re-expansion dedupes at execution")
            (is (= ["Sample" "PUBLIC" "CAMPAIGNS" "NAME"] (nth name-ref 2))))
          (testing "pasting the surfaced join + reference verbatim resolves cleanly"
            (let [result     (construct/execute-representations-query
                              (query-data
                               {"lib/type" "mbql/query"
                                "database" "Sample"
                                "stages"   [{"lib/type"     "mbql.stage/mbql"
                                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                             "joins"        [surfaced-join]
                                             "aggregation"  [["metric" {} metric-eid]]
                                             "breakout"     [name-ref]}]}))
                  structured (:structured-output result)]
              (is (= 1 (count (get-in structured [:query :stages 0 :joins]))))
              (is (some #(= 301 (:field_id %)) (:result-columns structured))
                  "CAMPAIGNS.NAME resolves from the surfaced artifacts"))))))))

(deftest repair-runs-with-refusal-auditing-off-test
  (testing "repair's source-card lookups are best-effort and the query is resolved for real afterwards,
            so a refusal in there must not be audited as an access attempt"
    (let [seen   (atom ::never-called)
          repair (mt/original-fn #'repr.repair/repair)]
      (mt/with-dynamic-fn-redefs
        [repr.repair/repair (fn [& args]
                              (reset! seen shared.content-store/*audit-refusals?*)
                              (apply repair args))]
        (with-mp-and-stubs!
          (fn []
            (construct/execute-representations-query
             (query-data
              {"lib/type" "mbql/query"
               "database" "Sample"
               "stages"   [{"lib/type"     "mbql.stage/mbql"
                            "source-table" ["Sample" "PUBLIC" "ORDERS"]
                            "aggregation"  [["count" {}]]}]})))))
      (is (false? @seen)))))

(defn- frontend-json-wire
  "Run the tool on a single-stage ORDERS query carrying `stage-kvs`, returning `[before wire]`.

  `before` is the MBQL 5 query the tool built; `wire` is that query as [[links/->frontend-query]]
  prepares it for the `/question#` hash, JSON round-tripped."
  [stage-kvs]
  (let [result (construct/execute-representations-query
                (query-data {"lib/type" "mbql/query"
                             "database" "Sample"
                             "stages"   [(merge {"lib/type"     "mbql.stage/mbql"
                                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                                stage-kvs)]}))
        before (get-in result [:structured-output :query])]
    [before (-> before links/->frontend-query json/encode (json/decode true))]))

(defn- stage-clause-counts
  "Per-stage counts of the clause vectors on a query, for comparing a query with its round-trip."
  [query]
  (mapv (fn [stage]
          (into (sorted-map)
                (for [k     [:filters :aggregation :expressions :breakout :order-by :fields :joins]
                      :when (contains? stage k)]
                  [k (count (get stage k))])))
        (:stages query)))

(defn- assert-survives-json-hop! [[before wire]]
  ;; [[links/->frontend-query]] returns a query whose normalization throws as it came in, and the
  ;; query the tool built is MBQL 5 too. Only a query prepared for serialization has no
  ;; `:lib/metadata`, so that check tells the two apart.
  (is (= "mbql/query" (:lib/type wire))
      "->frontend-query did not send the query as MBQL 5")
  (is (not (contains? wire :lib/metadata))
      "->frontend-query sent the query as it came in instead of preparing it for serialization")
  ;; `lib/query` silently drops invalid clauses, so reopening alone does not prove survival.
  (let [after (lib/query mp-temporal (lib/normalize :metabase.lib.schema/query wire))]
    (is (map? after) "did not survive the JSON round-trip")
    (is (= (stage-clause-counts before) (stage-clause-counts after))
        "a clause was silently dropped by the round-trip")
    after))

(deftest conditional-aggregations-with-date-ranges-test
  (with-temporal-mp-and-stubs!
    (fn []
      (doseq [operator ["count-where" "sum-where" "distinct-where" "share"]
              [start-unit end-unit] [["day" "day"] ["default" "default"] ["day" "default"] ["default" "day"]]]
        (testing (str operator " with " start-unit "/" end-unit)
          (let [aggregations (mapv (fn [[label start end]]
                                     (let [predicate ["between" {}
                                                      ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
                                                      ["absolute-datetime" {} start start-unit]
                                                      ["absolute-datetime" {} end end-unit]]]
                                       (cond-> [operator {"display-name" label}]
                                         (contains? #{"sum-where" "distinct-where"} operator)
                                         (conj ["field" {} ["Sample" "PUBLIC" "ORDERS" "USER_ID"]])
                                         true (conj predicate))))
                                   [["Jan 2026" "2026-01-01" "2026-01-31"]
                                    ["Mar 2026" "2026-03-01" "2026-03-31"]])
                [before :as hop] (frontend-json-wire
                                  {"aggregation" aggregations
                                   "breakout" [["field" {} ["Sample" "PUBLIC" "ORDERS" "STATUS"]]]
                                   "order-by" [["desc" {} ["aggregation" {} 0]]]})
                after (assert-survives-json-hop! hop)]
            (is (= ["Jan 2026" "Mar 2026"]
                   (mapv :display-name (take-last 2 (lib/returned-columns before)))))
            (is (= (lib/remove-lib-uuids (lib/aggregations before))
                   (lib/remove-lib-uuids (lib/aggregations after))))))))))

(deftest conditional-date-range-with-column-uuid-test
  (with-temporal-mp-and-stubs!
    (fn []
      (let [[before :as hop] (frontend-json-wire
                              {"aggregation"
                               [["count-where" {}
                                 ["between" {}
                                  ["field" {"lib/uuid" "8b1a3b2c-0000-4000-8000-000000000001"}
                                   ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
                                  ["absolute-datetime" {} "2017-01-01" "day"]
                                  ["absolute-datetime" {} "2017-01-31" "day"]]]]})
            after (assert-survives-json-hop! hop)]
        (is (= (lib/remove-lib-uuids (lib/aggregations before))
               (lib/remove-lib-uuids (lib/aggregations after))))))))

(deftest conditional-aggregations-count-whole-days-test
  (mt/dataset test-data
    (mt/with-test-user :crowberto
      (mt/with-dynamic-fn-redefs [construct/resolve-database-id-from-first-stage (fn [_] (mt/id))]
        (let [db-name (:name (mt/db))
              created-at ["field" {} [db-name "PUBLIC" "ORDERS" "CREATED_AT"]]
              user-id ["field" {} [db-name "PUBLIC" "ORDERS" "USER_ID"]]
              result (fn [stage-kvs]
                       (-> (construct/execute-representations-query
                            (query-data
                             {"lib/type" "mbql/query"
                              "stages" [(merge {"lib/type" "mbql.stage/mbql"
                                                "source-table" [db-name "PUBLIC" "ORDERS"]}
                                               stage-kvs)]}))
                           (get-in [:structured-output :query])
                           qp/process-query mt/rows first))
              total (first (result {"aggregation" [["count" {}]]}))]
          (doseq [[start-unit end-unit] [["day" "day"] ["default" "default"] ["day" "default"] ["default" "day"]]
                  :let [start (fn [literal] ["absolute-datetime" {} literal start-unit])
                        end (fn [literal] ["absolute-datetime" {} literal end-unit])]
                  [predicate expected-count]
                  [[["between" {} created-at (start "2017-01-01") (end "2017-01-31")] 205]
                   [["=" {} created-at (end "2017-01-31")] 8]
                   [["=" {} created-at (start "2017-01-30") (end "2017-01-31")] 14]
                   [["in" {} created-at (start "2017-01-30") (end "2017-01-31")] 14]
                   [["<=" {} created-at (end "2017-01-31")] 949]
                   [[">" {} created-at (start "2017-01-30")] 17819]
                   [["<" {} created-at (end "2017-02-01")] 949]
                   [[">=" {} created-at (start "2017-01-31")] 17819]
                   [["between" {} created-at (start "2017-01-31") ["now" {}]] 17819]
                   [["between" {} created-at (start "2017-01-01") ["absolute-datetime" {} "2017-01-31T12:30:00" "default"]] 203]
                   [["between" {} created-at (start "2017-01-01") ["absolute-datetime" {} "2017-01-31 12:30:00" "default"]] 203]
                   [["between" {} created-at (start "2017-01-01") "2017-01-31 12:30:00"] 203]]]
            (testing (pr-str predicate)
              (let [;; Separate filters let Pass 2.95 handle dates with different units.
                    filter-predicate (if (and (contains? #{"=" "in"} (first predicate)) (> (count predicate) 4))
                                       (into ["or" {}] (map (fn [date] ["=" {} created-at date]) (drop 3 predicate)))
                                       predicate)
                    [filtered-count filtered-sum filtered-distinct]
                    (result {"aggregation" [["count" {}] ["sum" {} user-id] ["distinct" {} user-id]]
                             "filters" [filter-predicate]})
                    [conditional-count conditional-sum conditional-distinct conditional-share]
                    (result {"aggregation" [["count-where" {} predicate]
                                            ["sum-where" {} user-id predicate]
                                            ["distinct-where" {} user-id predicate]
                                            ["share" {} predicate]]})]
                (is (== expected-count filtered-count conditional-count))
                (is (== filtered-sum conditional-sum))
                (is (== filtered-distinct conditional-distinct))
                (is (< (abs (- (double (/ filtered-count total)) (double conditional-share))) 1e-9))))))))))

;; A Metabot-built question reaches the frontend as MBQL 5 JSON inside a base64 `/question#` hash,
;; a hop that turns every keyword into a string. Each temporal clause must normalize back from that
;; JSON, or the frontend drops it and the question answers something else (BOT-2095).
(deftest json-round-trip-temporal-filters-test
  (with-temporal-mp-and-stubs!
    (fn []
      (let [created-at ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
            abs-dt     (fn [literal unit] ["absolute-datetime" {} literal unit])]
        (doseq [[label filter-clause]
                {"bare date range"
                 ["between" {} created-at "2025-01-01" "2025-12-31"]
                 "absolute-datetime literal carrying a bucket"
                 ["=" {} created-at (abs-dt "2025-01-01" "month")]
                 "absolute-datetime literal with the default unit"
                 ["=" {} created-at (abs-dt "2025-01-01" "default")]
                 "absolute-datetime datetime literal with the default unit"
                 [">" {} created-at (abs-dt "2025-01-01T10:30:00" "default")]
                 "absolute-datetime datetime literal bucketed by hour"
                 ["=" {} created-at (abs-dt "2025-01-01T10:00:00" "hour")]
                 "absolute-datetime year-month literal"
                 ["=" {} created-at (abs-dt "2025-01" "month")]
                 "several bucketed literals in one `in`"
                 ["in" {} created-at (abs-dt "2025-01-01" "month") (abs-dt "2025-03-01" "month")]
                 "between with one redundant bucket and `now`"
                 ["between" {} created-at (abs-dt "2025-01-01" "day") "now"]
                 "during"
                 ["during" {} created-at "2025-01-01" "month"]
                 "during with a sub-day unit"
                 ["during" {} created-at "2025-01-01T10:00:00" "hour"]
                 "temporal-extract"
                 ["=" {} ["temporal-extract" {} created-at "day-of-week"] 2]
                 "temporal-extract carrying a week mode"
                 ["=" {} ["temporal-extract" {} created-at "week-of-year-iso"] 2]
                 "temporal-extract with the optional week-mode slot"
                 ["=" {} ["temporal-extract" {} created-at "day-of-week" "iso"] 2]}]
          (testing label
            (assert-survives-json-hop! (frontend-json-wire {"filters"     [filter-clause]
                                                            "aggregation" [["count" {}]]}))))
        (testing "a bucketed literal compared to a custom column"
          (assert-survives-json-hop!
           (frontend-json-wire {"expressions" [["datetime-add" {"lib/expression-name" "Ship Date"} created-at 3 "day"]]
                                "filters"     [["=" {} ["expression" {} "Ship Date"] (abs-dt "2025-01-01" "month")]]
                                "aggregation" [["count" {}]]})))
        (testing "a bucketed literal inside a `case` under `expressions`"
          (assert-survives-json-hop!
           (frontend-json-wire {"expressions" [["case" {"lib/expression-name" "Jan"}
                                                [[["=" {} created-at (abs-dt "2025-01-01" "month")] 1]] 0]]
                                "aggregation" [["count" {}]]})))
        (testing "a post-aggregation filter, which repair moves into a second stage"
          (assert-survives-json-hop!
           (frontend-json-wire {"aggregation" [["max" {} created-at]]
                                "breakout"    [["field" {} ["Sample" "PUBLIC" "ORDERS" "USER_ID"]]]
                                "filters"     [["<" {} ["aggregation" {} 0] (abs-dt "2025-01-01" "month")]]})))))))

;; A bucketed temporal clause that Pass 2.95 cannot hoist reaches the question intact, since the
;; `/question#` hash carries MBQL 5, but the query engine runs some of them wrong by comparing the
;; column with the start of the literal's period. Pass 6 turns each into a retryable agent error
;; (BOT-2095).
(deftest unencodable-temporal-clause-reaches-the-agent-test
  (with-temporal-mp-and-stubs!
    (fn []
      (let [created-at ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
            abs-dt     (fn [literal unit] ["absolute-datetime" {} literal unit])]
        (doseq [[label stage-kvs]
                {"in `count-where`"
                 {"aggregation" [["count-where" {} [">" {} created-at (abs-dt "2025-01-01" "month")]]]}
                 "in a join condition"
                 {"joins"       [{"lib/type"   "mbql/join"
                                  "alias"      "O2"
                                  "stages"     [{"lib/type" "mbql.stage/mbql"
                                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]}]
                                  "conditions" [[">" {} created-at (abs-dt "2025-01-01" "month")]]}]
                  "aggregation" [["count" {}]]}
                 "a `value` clause carrying a unit"
                 {"filters"     [["=" {} created-at
                                  ["value" {"base-type" "type/DateTime" "unit" "day"} "2025-01-01"]]]
                  "aggregation" [["count" {}]]}}]
          (testing label
            (try
              (construct/execute-representations-query
               (query-data {"lib/type" "mbql/query"
                            "database" "Sample"
                            "stages"   [(merge {"lib/type"     "mbql.stage/mbql"
                                                "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                               stage-kvs)]}))
              (is false "expected throw")
              (catch clojure.lang.ExceptionInfo e
                (let [d (ex-data e)]
                  (is (true? (:agent-error? d)))
                  (is (= :unencodable-temporal-clause (:error d))))))))))))

;; Repair moves a bucket onto the ref without knowing the column's type; lib accepts a bucket on a
;; text column, and the QP would then drop it silently on a `field` ref and keep it on an
;; `expression` ref, where it compiles to nonsense. The gate after resolve turns either into an
;; agent-facing error (the pre-hoist shape used to be rejected by the expression editor gate).
(deftest temporal-bucket-on-non-temporal-column-test
  (with-temporal-mp-and-stubs!
    (fn []
      (let [status     ["field" {} ["Sample" "PUBLIC" "ORDERS" "STATUS"]]
            abs-dt     (fn [literal unit] ["absolute-datetime" {} literal unit])
            label-expr ["concat" {"lib/expression-name" "Label"} status "x"]]
        (doseq [[label stage-kvs]
                {"hoisted from a bucketed literal"
                 {"filters"     [["<" {} status (abs-dt "2025-01-01" "month")]]
                  "aggregation" [["count" {}]]}
                 "written by the model"
                 {"filters"     [["=" {} ["field" {"temporal-unit" "month"} ["Sample" "PUBLIC" "ORDERS" "STATUS"]] "2025-01-01"]]
                  "aggregation" [["count" {}]]}
                 "hoisted onto a text custom column"
                 {"expressions" [label-expr]
                  "filters"     [["<" {} ["expression" {} "Label"] (abs-dt "2025-01-01" "month")]]
                  "aggregation" [["count" {}]]}
                 "written by the model onto a text custom column"
                 {"expressions" [label-expr]
                  "filters"     [["=" {} ["expression" {"temporal-unit" "month"} "Label"] "2025-01-01"]]
                  "aggregation" [["count" {}]]}
                 "hoisted onto a text custom column inside an `expressions` definition"
                 {"expressions" [label-expr
                                 ["case" {"lib/expression-name" "Cohort"}
                                  [[["<" {} ["expression" {} "Label"] (abs-dt "2025-01-01" "month")] "a"]] "b"]]
                  "aggregation" [["count" {}]]}
                 ;; an extraction unit stamps the *bucket's* type on `effective-type`, so the gate
                 ;; has to look past it to the column's own type - here still Text
                 "written by the model with the bucket's own type stamped on the ref"
                 {"expressions" [label-expr]
                  "breakout"    [["expression" {"temporal-unit"  "month-of-year"
                                                "effective-type" "type/Integer"} "Label"]]
                  "aggregation" [["count" {}]]}
                 ;; the join condition's left-hand ref belongs to the *parent* stage, so the gate has
                 ;; to type it there - the join's own stage has no `Label`
                 "written by the model onto a text custom column in a join condition"
                 {"expressions" [label-expr]
                  "joins"       [{"lib/type"   "mbql/join"
                                  "alias"      "O2"
                                  "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]}]
                                  "conditions" [["=" {} ["expression" {"temporal-unit" "month"} "Label"]
                                                 ["field" {"join-alias" "O2"} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]]}]
                  "aggregation" [["count" {}]]}}]
          (testing label
            (try
              (construct/execute-representations-query
               (query-data {"lib/type" "mbql/query"
                            "database" "Sample"
                            "stages"   [(merge {"lib/type"     "mbql.stage/mbql"
                                                "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                               stage-kvs)]}))
              (is false "expected throw")
              (catch clojure.lang.ExceptionInfo e
                (let [d (ex-data e)]
                  (is (true? (:agent-error? d)))
                  (is (= :temporal-unit-on-non-temporal-column (:error d))))))))
        (testing "the message names a custom column as such"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"\"Label\" is a Text custom column"
               (construct/execute-representations-query
                (query-data {"lib/type" "mbql/query"
                             "database" "Sample"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                          "expressions"  [label-expr]
                                          "filters"      [["<" {} ["expression" {} "Label"] (abs-dt "2025-01-01" "month")]]
                                          "aggregation"  [["count" {}]]}]}))))
          (is (thrown-with-msg?
               ;; Text, not the `Integer` the extraction bucket stamped on `effective-type`
               clojure.lang.ExceptionInfo #"\"Label\" is a Text custom column"
               (construct/execute-representations-query
                (query-data {"lib/type" "mbql/query"
                             "database" "Sample"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                          "expressions"  [label-expr]
                                          "breakout"     [["expression" {"temporal-unit"  "month-of-year"
                                                                         "effective-type" "type/Integer"} "Label"]]
                                          "aggregation"  [["count" {}]]}]}))))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"\"Status\" is a Text column"
               (construct/execute-representations-query
                (query-data {"lib/type" "mbql/query"
                             "database" "Sample"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                          "filters"      [["<" {} status (abs-dt "2025-01-01" "month")]]
                                          "aggregation"  [["count" {}]]}]}))))))
      ;; The gate is only useful if it leaves working queries alone. Typing an `expression` ref needs
      ;; the ref's stage, and a join condition mixes two of them: this query runs today, and a gate
      ;; that resolved every join ref in the join's own stage would reject it with `No expression
      ;; named "Ship"`.
      (testing "a join condition bucketing a temporal custom column from the parent stage is accepted"
        (let [created-at ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
              result     (construct/execute-representations-query
                          (query-data {"lib/type" "mbql/query"
                                       "database" "Sample"
                                       "stages"   [{"lib/type"     "mbql.stage/mbql"
                                                    "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                                    "expressions"  [["datetime-add" {"lib/expression-name" "Ship"} created-at 3 "day"]]
                                                    "joins"        [{"lib/type"   "mbql/join"
                                                                     "alias"      "O2"
                                                                     "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                                                    "source-table" ["Sample" "PUBLIC" "ORDERS"]}]
                                                                     "conditions" [["=" {}
                                                                                    ["expression" {"temporal-unit" "month"} "Ship"]
                                                                                    ["field" {"join-alias" "O2" "temporal-unit" "month"}
                                                                                     ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]]}]
                                                    "aggregation"  [["count" {}]]}]}))]
          (is (some? (get-in result [:structured-output :query])))))
      ;; The mirror of the Text case above: an extraction unit stamps `:type/Integer` on
      ;; `effective-type` while `base-type` keeps the column's own type. This query runs and answers
      ;; correctly, so reading the stamped type would reject a working query.
      (testing "a `day-of-week` bucket on a temporal custom column carrying the bucket's type is accepted"
        (let [created-at ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
              result     (construct/execute-representations-query
                          (query-data {"lib/type" "mbql/query"
                                       "database" "Sample"
                                       "stages"   [{"lib/type"     "mbql.stage/mbql"
                                                    "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                                    "expressions"  [["datetime-add" {"lib/expression-name" "Ship"} created-at 3 "day"]]
                                                    "breakout"     [["expression" {"temporal-unit"  "day-of-week"
                                                                                   "effective-type" "type/Integer"
                                                                                   "base-type"      "type/DateTime"} "Ship"]]
                                                    "aggregation"  [["count" {}]]}]}))]
          (is (some? (get-in result [:structured-output :query])))))
      ;; `with-temporal-bucket` records the pre-bucket type in `:lib/original-effective-type` and
      ;; stamps the bucketed one on `:effective-type`, so an extraction unit makes a datetime column
      ;; look like an integer. The gate strips the bucket before asking for the type; reading the
      ;; ref's own options instead would reject this legitimate query builder output.
      (testing "a `month-of-year` bucket on a field ref the query builder produced is accepted"
        (let [q0  (lib/query mp-temporal (lib.metadata/table mp-temporal 10))
              col (first (filter #(= 103 (:id %)) (lib/filterable-columns q0)))
              ref (lib/with-temporal-bucket (lib/ref col) :month-of-year)
              q   (lib/filter q0 (lib/= ref 6))]
          (is (= [:type/Integer :type/DateTime]
                 ((juxt :effective-type :lib/original-effective-type) (second ref))))
          (is (= q (repr.repair/assert-temporal-buckets-on-temporal-columns! q))))))))

;; A coerced column's `:effective-type` is its own post-coercion type, not the artifact of an
;; extraction bucket, so the gate has to keep it: strip it and an ISO-8601 timestamp column reads
;; back as `:type/Text`. Pass 2.95 funnels every way of asking "filter this column by year" into the
;; bucketed-ref shape below, so rejecting it left the model with no phrasing that worked - and advice
;; ("bucket a date / datetime column instead") that pointed back at the same column.
(deftest temporal-bucket-on-coerced-column-accepted-test
  (with-coerced-mp-and-stubs!
    (fn []
      (doseq [column ["CREATED_AT_UNIX" "CREATED_AT_ISO"]
              :let   [bare     ["field" {} ["Sample" "PUBLIC" "ORDERS" column]]
                      bucketed ["field" {"temporal-unit" "year"} ["Sample" "PUBLIC" "ORDERS" column]]]
              [shape filters]
              {"a bucketed literal"    [["=" {} bare ["absolute-datetime" {} "2024-01-01" "year"]]]
               "a `during`"            [["during" {} bare "2024-01-01" "year"]]
               "the bucket on the ref" [["=" {} bucketed "2024-01-01"]]
               "a bucketed `between`"  [["between" {} bucketed "2024-01-01" "2024-12-31"]]}]
        (testing (str column " bucketed by year, written as " shape)
          (let [result (construct/execute-representations-query
                        (query-data {"lib/type" "mbql/query"
                                     "database" "Sample"
                                     "stages"   [{"lib/type"     "mbql.stage/mbql"
                                                  "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                                  "filters"      filters
                                                  "aggregation"  [["count" {}]]}]}))]
            (is (some? (get-in result [:structured-output :query])))))))))

;; The pin for the test above: `year` is an extraction unit as well as a truncation one, and what
;; buys a coerced column its bucket is the coercion, not the unit. `ID` and `STATUS` are the
;; uncoerced twins of the two columns accepted above - same `base-type`, no `effective-type`.
(deftest temporal-bucket-by-year-on-non-temporal-column-rejected-test
  (with-coerced-mp-and-stubs!
    (fn []
      (doseq [[column type-name] {"ID" "Integer", "STATUS" "Text"}]
        (testing (str column " bucketed by year")
          (try
            (construct/execute-representations-query
             (query-data {"lib/type" "mbql/query"
                          "database" "Sample"
                          "stages"   [{"lib/type"     "mbql.stage/mbql"
                                       "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                       "filters"      [["=" {} ["field" {"temporal-unit" "year"}
                                                                ["Sample" "PUBLIC" "ORDERS" column]]
                                                        "2024-01-01"]]
                                       "aggregation"  [["count" {}]]}]}))
            (is false "expected throw")
            (catch clojure.lang.ExceptionInfo e
              (let [d (ex-data e)]
                (is (true? (:agent-error? d)))
                (is (= :temporal-unit-on-non-temporal-column (:error d)))
                (is (str/includes? (ex-message e) (str "is a " type-name " column")))))))))))

;;; ============================================================
;;; Metric/source compatibility
;;; ============================================================

(defn- table-source-table-fk [table-id]
  (let [db (t2/select-one-fn :name :model/Database :id (mt/id))
        t  (t2/select-one [:model/Table :schema :name] :id table-id)]
    [db (:schema t) (:name t)]))

(defn- products-source-table-fk [] (table-source-table-fk (mt/id :products)))
(defn- orders-source-table-fk [] (table-source-table-fk (mt/id :orders)))

(defn- metric-query-data [source metric-eid]
  (query-data
   {"lib/type" "mbql/query"
    "stages"   [(merge source
                       {"lib/type"    "mbql.stage/mbql"
                        "aggregation" [["metric" {} metric-eid]]})]}))

(deftest card-based-metric-on-base-table-surfaces-agent-error-test
  (testing "A single-stage card metric requires the card it was defined on"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-eid :entity_id}
                   {:name "Card-based metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "sourcing the base table is rejected, naming the metric and the source it needs"
          (let [e (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"Card-based metric"
                       (construct/execute-representations-query
                        (metric-query-data {"source-table" (products-source-table-fk)} metric-eid))))]
            (is (=? {:agent-error? true, :error :incompatible-metric, :status-code 400}
                    (ex-data e)))
            (is (str/includes? (ex-message e) question-eid)
                "the message names the source card to build the stage on")))
        (testing "sourcing the metric itself is rejected, also when the stage aggregates the metric"
          (let [e (is (thrown? clojure.lang.ExceptionInfo
                               (construct/execute-representations-query
                                (metric-query-data {"source-card" metric-eid} metric-eid))))]
            (is (=? {:error :incompatible-metric} (ex-data e)))
            (is (str/includes? (ex-message e) question-eid))))
        (testing "sourcing the card it was defined on is accepted"
          (let [result (construct/execute-representations-query
                        (metric-query-data {"source-card" question-eid} metric-eid))]
            (is (= question-id (get-in result [:structured-output :query :stages 0 :source-card])))))))))

(deftest table-based-metric-source-compatibility-test
  (testing "A single-stage table metric also works on a card built on that table"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-eid :entity_id}
                   {:name "Table-based metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "on the table it was defined on"
          (is (= (mt/id :products)
                 (-> (construct/execute-representations-query
                      (metric-query-data {"source-table" (products-source-table-fk)} metric-eid))
                     (get-in [:structured-output :query :stages 0 :source-table])))))
        (testing "and on a card that resolves to that table"
          (is (= question-id
                 (-> (construct/execute-representations-query
                      (metric-query-data {"source-card" question-eid} metric-eid))
                     (get-in [:structured-output :query :stages 0 :source-card])))))))))

(deftest multi-stage-table-based-metric-is-pinned-to-source-table-test
  (testing "A multi-stage table metric requires its base table directly"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Multi-stage metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-query {:source-table (mt/id :products)}
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "precondition: the metric is table-based and its table is the one the card reads from"
          (let [mp     (lib-be/application-database-metadata-provider (mt/id))
                metric (lib.metadata/card mp metric-id)]
            (is (nil? (:source-card-id metric)))
            (is (= (mt/id :products) (:table-id metric)))
            (is (= 2 (lib/stage-count (lib/query mp (:dataset-query metric))))
                "and its definition really is multi-stage")
            (is (= (mt/id :products)
                   (:table-id (lib.metadata/card mp question-id))))))
        (testing "on its own table it is accepted, and the query the LLM gets back runs"
          (let [query (-> (construct/execute-representations-query
                           (metric-query-data {"source-table" (products-source-table-fk)} metric-eid))
                          (get-in [:structured-output :query]))]
            (is (= (mt/id :products) (get-in query [:stages 0 :source-table])))
            (is (= [[200]] (mt/rows (qp/process-query query))))))
        (testing "a card over the same table is rejected"
          (let [e (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"Multi-stage metric"
                       (construct/execute-representations-query
                        (metric-query-data {"source-card" question-eid} metric-eid))))]
            (is (=? {:agent-error? true, :error :incompatible-metric} (ex-data e)))
            (is (str/includes? (ex-message e)
                               (str "needs source-table: " (json/encode (products-source-table-fk))))
                "and it is told to use the base table, named as the portable FK to paste")))))))

(deftest multi-stage-card-based-metric-is-pinned-to-base-table-test
  (testing "A multi-stage card metric requires its base table, not its source card"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Multi-stage card metric" :type :metric
                    :table_id (mt/id :products)
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-query {:source-table (str "card__" question-id)}
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "precondition: stage 0 names the card, but the definition is multi-stage"
          (let [mp     (lib-be/application-database-metadata-provider (mt/id))
                metric (lib.metadata/card mp metric-id)]
            (is (= question-id (:source-card-id metric))
                "stage 0 names the card, which is the one source the metric cannot be used on")
            (is (= 2 (lib/stage-count (lib/query mp (:dataset-query metric)))))
            (is (= (mt/id :products) (:table-id metric)))))
        (testing "on its base table it is accepted, and the query the LLM gets back runs"
          (let [query (-> (construct/execute-representations-query
                           (metric-query-data {"source-table" (products-source-table-fk)} metric-eid))
                          (get-in [:structured-output :query]))]
            (is (= (mt/id :products) (get-in query [:stages 0 :source-table])))
            (is (= [[200]] (mt/rows (qp/process-query query)))
                "the query processor accepts the base table as the source")))
        (testing "the source card named by the definition is rejected"
          (let [e (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo #"Multi-stage card metric"
                       (construct/execute-representations-query
                        (metric-query-data {"source-card" question-eid} metric-eid))))]
            (is (=? {:agent-error? true, :error :incompatible-metric} (ex-data e)))
            (is (str/includes? (ex-message e)
                               (str "needs source-table: " (json/encode (products-source-table-fk))))
                "and it is told to use the base table, named as the portable FK to paste")))))))

(deftest multi-stage-card-based-metric-really-does-500-on-its-source-card-test
  (testing "The query processor rejects a multi-stage card metric used on its source card"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id}
                   {:name "Multi-stage card metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-query {:source-table (str "card__" question-id)}
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp    (lib-be/application-database-metadata-provider (mt/id))
              query (-> (lib/query mp (lib.metadata/card mp question-id))
                        (lib/aggregate (lib.metadata/metric mp metric-id)))]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"Incompatible metric"
               (qp/process-query query))))))))

(deftest multi-stage-card-based-metric-with-column-aggregation-executes-on-base-table-test
  (testing "A multi-stage sum metric runs on its base table"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name "Orders question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :orders)}}}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Multi-stage sum metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-query {:source-table (str "card__" question-id)}
                                               :aggregation  [[:sum [:field (mt/id :orders :total) nil]]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp (lib-be/application-database-metadata-provider (mt/id))]
          (is (= {:kind :table, :table-id (mt/id :orders), :bare-table-only? true}
                 (metabot.tools.util/metric-required-source (lib.metadata/card mp metric-id)))))
        (let [query (-> (construct/execute-representations-query
                         (metric-query-data {"source-table" (orders-source-table-fk)} metric-eid))
                        (get-in [:structured-output :query]))
              rows  (mt/rows (qp/process-query query))]
          (is (= 1 (count rows)))
          (is (number? (ffirst rows))
              "the query compiles and returns a number"))))))

(deftest gate-does-not-reject-metrics-that-are-merely-unavailable-test
  (testing "An archived metric on its own source is not a source mismatch"
    (mt/with-temp [:model/Card {metric-eid :entity_id}
                   {:name "Archived metric" :type :metric :archived true
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "it resolves against the table it was defined on"
          (let [result (construct/execute-representations-query
                        (metric-query-data {"source-table" (products-source-table-fk)} metric-eid))]
            (is (= (mt/id :products)
                   (get-in result [:structured-output :query :stages 0 :source-table])))
            (is (= :metric (first (get-in result [:structured-output :query :stages 0 :aggregation 0]))))))))))

(deftest incompatible-metric-message-does-not-disclose-unreadable-source-card-test
  (testing "The error does not reveal an unreadable source card"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Private"}
                   :model/Card {question-id :id, question-eid :entity_id}
                   {:name "Secret question" :type :question :collection_id coll-id
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id}
                   {:name "Metric on secret question" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)
                                               :aggregation  [[:count]]}}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
      (mt/with-current-user (mt/user->id :rasta)
        (let [{msg :message, :keys [usable-sources]}
              (#'construct/incompatible-metric-explanation
               (lib-be/application-database-metadata-provider (mt/id))
               {metric-id {:kind :card, :card-id question-id}})]
          (is (empty? usable-sources)
              "nor its numeric ID")
          (is (str/includes? msg "Metric on secret question")
              "the metric itself is readable to this user, so naming it is fine")
          (is (not (str/includes? msg question-eid))
              "but the source card's portable entity ID must not leak")
          (is (str/includes? msg "do not have access")))))))

(deftest incompatible-metric-message-does-not-disclose-unreadable-metric-name-test
  (testing "The error does not reveal an unreadable metric name"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Private"}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name          "Secret metric"
                    :type          :metric
                    :collection_id coll-id
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)
                                               :aggregation  [[:count]]}}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
      (mt/with-current-user (mt/user->id :rasta)
        (testing "the pipeline refuses an unreadable metric on either source"
          (let [refusal   (fn [source-table]
                            (try
                              (construct/execute-representations-query
                               (metric-query-data {"source-table" source-table} metric-eid))
                              :constructed
                              (catch clojure.lang.ExceptionInfo e
                                {:status  (:status-code (ex-data e))
                                 :error   (:error (ex-data e))
                                 :message (ex-message e)})))
                on-orders (refusal (orders-source-table-fk))]
            (is (=? {:status 403} on-orders))
            (is (= on-orders (refusal (products-source-table-fk)))
                "so the refusal says nothing about which source the metric needs")))
        (let [msg (:message (#'construct/incompatible-metric-explanation
                             (lib-be/application-database-metadata-provider (mt/id))
                             {metric-id {:kind :table, :table-id (mt/id :products), :bare-table-only? false}}))]
          (is (not (str/includes? msg "Secret metric"))
              "the name of a metric this user cannot read must not come back")
          (is (str/includes? msg (str metric-id))
              "it falls back to the numeric ID, which the caller already had"))))))

(deftest incompatible-metric-message-does-not-disclose-unqueryable-base-table-test
  (testing "The error names a required table only when the user may query it"
    (mt/with-temp [:model/Card {metric-id :id}
                   {:name          "Products metric"
                    :type          :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)
                                               :aggregation  [[:count]]}}}]
      (let [mp       (lib-be/application-database-metadata-provider (mt/id))
            required {metric-id {:kind :table, :table-id (mt/id :products), :bare-table-only? true}}]
        (testing "queryable: the portable FK to paste"
          (mt/with-current-user (mt/user->id :rasta)
            (let [{:keys [message usable-sources]} (#'construct/incompatible-metric-explanation mp required)]
              (is (str/includes? message
                                 (str "\"Products metric\" (needs source-table: "
                                      (json/encode (products-source-table-fk)) ")")))
              (is (= {metric-id {:source-table (mt/id :products)}} usable-sources)))))
        (testing "not queryable: no table name"
          ;; Use a fresh permission cache after changing permissions.
          (mt/with-no-data-perms-for-all-users!
            (mt/with-current-user (mt/user->id :rasta)
              (let [{msg :message, :keys [usable-sources]} (#'construct/incompatible-metric-explanation mp required)]
                (is (str/includes? msg "\"Products metric\" (defined on a source you do not have access to)"))
                (is (not (str/includes? msg "PRODUCTS")))
                (is (empty? usable-sources))))))))))

(defn- table-query
  "A Lib query on the test-data table `table-key`."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(defn- card-query
  "A Lib query on the card with `card-id`."
  [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(defn- card-count-query
  "A count query on the card with `card-id`."
  [card-id]
  (lib/aggregate (card-query card-id) (lib/count)))

(defn- field-col
  [table-key field-key]
  (lib.metadata/field (mt/metadata-provider) (mt/id table-key field-key)))

(deftest metric-on-a-model-over-the-model-base-table-test
  (testing "a metric defined on a model and aggregated over the model's base table"
    (mt/with-temp [:model/Card {model-id :id, model-eid :entity_id} {:name          "Orders model"
                                                                     :type          :model
                                                                     :dataset_query (table-query :orders)}
                   :model/Card {metric-id :id, metric-eid :entity_id} {:name          "Order count"
                                                                       :type          :metric
                                                                       :dataset_query (card-count-query model-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "fails in the query processor"
          (let [mp (mt/metadata-provider)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incompatible metric"
                                  (qp/process-query (lib/aggregate (table-query :orders)
                                                                   (lib.metadata/metric mp metric-id)))))))
        (testing "so the tool refuses it with an error the model can act on"
          (is (=? {:class :recoverable
                   :code  :metabase.metabot.tools.recoverable.pipeline/incompatible-metric
                   :text  (str "These metrics cannot be used on this stage's source: \"Order count\" (needs "
                               "source-card: \"" model-eid "\"). "
                               "Either change the stage's "
                               "source-table:/source-card: to the one shown for each metric, or drop the metric "
                               "and express the aggregation directly.")}
                  (test-util/tool-failure construct/construct-notebook-query-tool
                                          {:query (metric-query-data {"source-table" (orders-source-table-fk)}
                                                                     metric-eid)}))))
        (testing "and the query built on the model, as the error says, runs"
          (let [query (-> (construct/execute-representations-query
                           (metric-query-data {"source-card" model-eid} metric-eid))
                          (get-in [:structured-output :query]))]
            (is (= [[18760]] (mt/rows (qp/process-query query))))))))))

(deftest metric-as-source-card-test
  (testing "a metric in `source-card:` on a stage that does not aggregate it"
    (mt/with-temp [:model/Card {metric-id :id, metric-eid :entity_id}
                   {:name          "Big order count"
                    :type          :metric
                    :dataset_query (-> (table-query :orders)
                                       (lib/filter (lib/> (field-col :orders :total) 100))
                                       (lib/aggregate (lib/count)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [on-metric (fn [stage]
                          (query-data {"lib/type" "mbql/query"
                                       "stages"   [(merge {"lib/type"    "mbql.stage/mbql"
                                                           "source-card" metric-eid}
                                                          stage)]}))
              rows      (fn [query-data]
                          (-> (construct/execute-representations-query query-data)
                              (get-in [:structured-output :query])
                              qp/process-query
                              mt/rows))]
          (testing "reads the metric's result in the query processor, so a count is wrong"
            ;; Not `card-query`: Lib builds a metric's query on the metric's own source.
            (is (= [[1]] (mt/rows (qp/process-query {:database (mt/id)
                                                     :type     :query
                                                     :query    {:source-table (str "card__" metric-id)
                                                                :aggregation  [[:count]]}})))))
          (testing "is refused with an error that names the source to use"
            (doseq [stage [{"aggregation" [["count" {}]]}
                           {"aggregation" [["sum" {} ["field" {} "TOTAL"]]]
                            "breakout"    [["field" {"temporal-unit" "month"} "CREATED_AT"]]}
                           {"breakout" [["field" {"temporal-unit" "month"} "CREATED_AT"]]}]]
              (testing (pr-str stage)
                (is (=? {:class :recoverable
                         :code  :metabase.metabot.tools.recoverable.pipeline/metric-as-source-card
                         :text  (str "The metric \"Big order count\" (needs source-table: "
                                     (json/encode (orders-source-table-fk)) ") is in `source-card:`. A metric is "
                                     "an aggregation, not a source: a stage on a metric reads its result, not its "
                                     "rows. Build the stage on the source shown for the metric, and put the metric "
                                     "in the stage's `aggregation:`.\n"
                                     "When you build the stage on the metric's source, reference the metric by its "
                                     "`portable_entity_id`: "
                                     "`aggregation: [[\"metric\", {}, \"<portable_entity_id>\"]]`.")}
                        (test-util/tool-failure construct/construct-notebook-query-tool {:query (on-metric stage)}))))))
          (testing "gives the MCP surface the numeric source"
            (let [e (is (thrown? clojure.lang.ExceptionInfo
                                 (construct/execute-representations-query (on-metric {"aggregation" [["count" {}]]}))))]
              (is (=? {:error          :metric-as-source-card
                       :metric-ids     [metric-id]
                       :usable-sources {metric-id {:source-table (mt/id :orders)}}}
                      (ex-data e)))))
          (testing "says to drop the metric when it has no usable source"
            (is (= {:message        (str "The metric \"Big order count\" (has no usable source) is in "
                                         "`source-card:`. A metric is an aggregation, not a source: a stage on a "
                                         "metric reads its result, not its rows. Drop the metric, and express its "
                                         "aggregation directly on a table or model.")
                    :usable-sources {}}
                   (#'construct/metric-source-card-explanation (mt/metadata-provider) {metric-id nil}))))
          (testing "is accepted when the stage aggregates that metric, which the query processor expands"
            (is (= [[5755]] (rows (on-metric {"aggregation" [["metric" {} metric-eid]]})))))
          (testing "and the query the error asks for gives the same result"
            (is (= [[5755]] (rows (metric-query-data {"source-table" (orders-source-table-fk)} metric-eid))))))))))

(deftest metric-source-check-follows-a-source-card-that-changed-table-test
  (testing "After C1 moves from ORDERS to PRODUCTS, the check follows it as the query processor does"
    (mt/with-temp [:model/Card {c1-id :id}
                   {:name "C1" :type :question :dataset_query (table-query :orders)}
                   :model/Card {c2-id :id, c2-eid :entity_id}
                   {:name "C2" :type :question :table_id (mt/id :orders) :dataset_query (card-query c1-id)}
                   :model/Card {products-metric-eid :entity_id}
                   {:name "Product count" :type :metric
                    :dataset_query (lib/aggregate (table-query :products) (lib/count))}
                   :model/Card {orders-metric-id :id, orders-metric-eid :entity_id}
                   {:name "Order count" :type :metric
                    :dataset_query (lib/aggregate (table-query :orders) (lib/count))}
                   :model/Card {two-stage-id :id, two-stage-eid :entity_id}
                   {:name "Two-stage count" :type :metric :table_id (mt/id :orders)
                    :dataset_query (-> (card-query c1-id) lib/append-stage (lib/aggregate (lib/count)))}]
      (t2/update! :model/Card :id c1-id {:dataset_query (table-query :products)})
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp      (mt/metadata-provider)
              rows    (fn [source metric-eid]
                        (-> (construct/execute-representations-query (metric-query-data source metric-eid))
                            (get-in [:structured-output :query])
                            qp/process-query
                            mt/rows))
              check   (fn [source metric-eid]
                        (try
                          (construct/execute-representations-query (metric-query-data source metric-eid))
                          :accepted
                          (catch clojure.lang.ExceptionInfo e
                            (:error (ex-data e)))))]
          (testing "precondition: C2 and the two-stage metric still store the table C1 had when they were saved"
            (is (= [(mt/id :orders) (mt/id :orders)]
                   (map #(:table-id (lib.metadata/card mp %)) [c2-id two-stage-id]))))
          (testing "on C2, a metric on PRODUCTS is accepted and runs"
            (is (= [[200]] (rows {"source-card" c2-eid} products-metric-eid))))
          (testing "on C2, a metric on ORDERS is refused, as the query processor refuses it"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incompatible metric"
                                  (qp/process-query (lib/aggregate (card-query c2-id)
                                                                   (lib.metadata/metric mp orders-metric-id)))))
            (is (= :incompatible-metric (check {"source-card" c2-eid} orders-metric-eid))))
          (testing "a two-stage metric on C1 is accepted on PRODUCTS and runs"
            (is (= [[200]] (rows {"source-table" (products-source-table-fk)} two-stage-eid))))
          (testing "a two-stage metric on C1 is refused on ORDERS, as the query processor refuses it"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incompatible metric"
                                  (qp/process-query (lib/aggregate (table-query :orders)
                                                                   (lib.metadata/metric mp two-stage-id)))))
            (is (= :incompatible-metric (check {"source-table" (orders-source-table-fk)} two-stage-eid)))))))))

(deftest metric-with-unreadable-definition-is-rejected-on-any-source-test
  (testing "A metric with a blank definition has no usable source"
    (mt/with-temp [:model/Card {metric-id :id}
                   {:name          "Blank metric"
                    :type          :metric
                    :dataset_query (lib/aggregate (table-query :products) (lib/count))}]
      ;; Straight to the table: the model's `:in` transform would not store a blank query.
      (t2/update! (t2/table-name :model/Card) :id metric-id {:dataset_query "{}"})
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp    (lib-be/application-database-metadata-provider (mt/id))
              query (assoc-in (lib/query mp (lib.metadata/table mp (mt/id :products)))
                              [:stages 0 :aggregation]
                              [[:metric {:lib/uuid (str (random-uuid))} metric-id]])]
          (testing "precondition: the definition really is unreadable, though a table is still recorded"
            (is (nil? (metabot.tools.util/metric-required-source (lib.metadata/card mp metric-id))))
            (is (= (mt/id :products) (:table-id (lib.metadata/card mp metric-id)))))
          (testing "it is reported even on the table it records"
            (is (= {metric-id nil} (#'construct/incompatible-metrics mp query))))
          (testing "and the explanation names no source"
            (is (= (str "These metrics cannot be used on this stage's source: \"Blank metric\" (has no usable source). "
                        "Either change the stage's source-table:/source-card: to the one shown for each metric, "
                        "or drop the metric and express the aggregation directly.")
                   (:message (#'construct/incompatible-metric-explanation mp {metric-id nil}))))))))))

(deftest card-based-metric-pinned-to-its-own-card-test
  (testing "A card metric rejects a different card over the same table"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {other-eid :entity_id}
                   {:name "Another products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-eid :entity_id}
                   {:name "Card-based metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [e (is (thrown-with-msg?
                     clojure.lang.ExceptionInfo #"Card-based metric"
                     (construct/execute-representations-query
                      (metric-query-data {"source-card" other-eid} metric-eid))))]
          (is (=? {:agent-error? true, :error :incompatible-metric} (ex-data e))))))))

(deftest fk-dimension-breakout-on-source-card-stage-test
  (testing "A card metric can group by a dimension reached through a foreign key returned by the card"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Orders question" :type :question
                    :dataset_query (table-query :orders)}
                   :model/Card {metric-eid :entity_id}
                   {:name "Card-based metric" :type :metric
                    :dataset_query (card-count-query question-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
              breakout (fn [source fk]
                         (-> (construct/execute-representations-query
                              (query-data
                               {"lib/type" "mbql/query"
                                "stages"   [(merge source
                                                   {"lib/type"    "mbql.stage/mbql"
                                                    "breakout"    [["field" {} fk]]
                                                    "aggregation" [["metric" {} metric-eid]]})]}))
                             (get-in [:structured-output :query])))]
          (testing "an FK-reachable dimension is wired to the FK column on the card's own base table"
            (let [query (breakout {"source-card" question-eid}
                                  [db-name "PUBLIC" "PRODUCTS" "CATEGORY"])]
              (is (=? {:source-field (mt/id :orders :product_id)}
                      (get-in query [:stages 0 :breakout 0 1])))
              (testing "the constructed query runs"
                (is (= [["Doohickey" 3976] ["Gadget" 4939]]
                       (take 2 (mt/rows (qp/process-query query))))))))
          (testing "a column returned by the card needs no implicit join"
            (let [query (breakout {"source-card" question-eid}
                                  [db-name "PUBLIC" "ORDERS" "QUANTITY"])]
              (is (not (contains? (get-in query [:stages 0 :breakout 0 1]) :source-field)))
              (is (= [[0 67] [1 3443]]
                     (take 2 (mt/rows (qp/process-query query))))))))))))

(defn- rendered-dimension-reference
  "The Reference cell that the metric dimensions table shows the LLM for `dim`, decoded from JSON."
  [dim]
  (let [row (last (str/split-lines (llm-shape/format-metric-dimensions-table [dim])))]
    (some-> (re-find #"\|\s*([^|]*?)\s*\|\s*$" row) second not-empty json/decode)))

(defn- group-by-sql
  "The compiled SQL of `query` from its GROUP BY clause on."
  [query]
  (let [sql (:query (qp/compile query))]
    (subs sql (str/index-of sql "GROUP BY"))))

(deftest joined-copy-metric-dimension-breakout-executes-test
  (testing "the Reference listed for a renamed joined copy groups by that copy"
    (mt/with-temp [:model/Card {card-id :id, card-eid :entity_id}
                   {:name "Venues with peer" :type :question :dataset_query (tools.tu/venues-self-join-query)}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Venue count" :type :metric :dataset_query (card-count-query card-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [dims      (:queryable-dimensions (:structured-output (entity-details/get-metric-details
                                                                    {:metric-id          metric-id
                                                                     :with-field-values? false})))
              run       (fn [reference]
                          (try
                            (-> (construct/execute-representations-query
                                 (query-data
                                  {"lib/type" "mbql/query"
                                   "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                "source-card" card-eid
                                                "breakout"    [["field" {} reference]]
                                                "aggregation" [["metric" {} metric-eid]]}]}))
                                (get-in [:structured-output :query]))
                            (catch clojure.lang.ExceptionInfo e
                              (ex-message e))))
              reference (rendered-dimension-reference (m/find-first #(= "Peer → Name" (:display_name %)) dims))
              result    (run reference)]
          (testing "the Reference is the copy's output name"
            (is (= "NAME_2" reference)))
          (testing "the query builds and groups by the joined copy"
            (is (map? result) (str "query failed: " result))
            (when (map? result)
              (is (str/includes? (group-by-sql result) "Peer__NAME"))
              (is (seq (mt/rows (qp/process-query result))))))
          (testing "the Reference of the first copy groups by the first copy, not the joined copy"
            (let [first-copy (m/find-first #(= (mt/id :venues :name) (:field_id %)) dims)
                  result     (run (rendered-dimension-reference first-copy))]
              (is (map? result) (str "query failed: " result))
              (when (map? result)
                (is (str/includes? (group-by-sql result) "\"__mb_source\".\"NAME\""))
                (is (not (str/includes? (group-by-sql result) "Peer__NAME")))
                (is (seq (mt/rows (qp/process-query result))))))))))))

(defn- rendered-dimension-source-table
  "The Source table cell that the metric dimensions table shows the LLM for `dim`."
  [dim]
  (let [row (last (str/split-lines (llm-shape/format-metric-dimensions-table [dim])))]
    (str/trim (nth (str/split row #"\|") 4))))

(defn- reference->field-clause
  "The field clause that the LLM builds from a rendered Reference: a full clause as it is, a path or a name wrapped."
  [reference]
  (if (and (vector? reference) (= "field" (first reference)))
    reference
    ["field" {} reference]))

(deftest duplicate-fk-metric-dimension-rows-execute-test
  (testing "a table reached through two FK columns of a card gives two distinct rows, each with a working Reference"
    (mt/with-temp [:model/Card {card-id :id, card-eid :entity_id}
                   {:name "Venues with peer" :type :question :dataset_query (tools.tu/venues-self-join-query)}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Venue count" :type :metric :dataset_query (card-count-query card-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              dims    (->> (entity-details/get-metric-details {:metric-id          metric-id
                                                               :with-field-values? false})
                           :structured-output
                           :queryable-dimensions
                           (filter #(= [db-name "PUBLIC" "CATEGORIES" "NAME"] (:portable_fk %))))
              run     (fn [dim]
                        (try
                          (-> (construct/execute-representations-query
                               (query-data
                                {"lib/type" "mbql/query"
                                 "stages"   [{"lib/type"    "mbql.stage/mbql"
                                              "source-card" card-eid
                                              "breakout"    [(reference->field-clause
                                                              (rendered-dimension-reference dim))]
                                              "aggregation" [["metric" {} metric-eid]]}]}))
                              (get-in [:structured-output :query]))
                          (catch clojure.lang.ExceptionInfo e
                            (ex-message e))))]
          (testing "both rows stay"
            (is (= 2 (count dims))))
          (testing "each row names the FK column it comes through"
            (is (= #{"PUBLIC.CATEGORIES (via Category)" "PUBLIC.CATEGORIES (via Peer → Category)"}
                   (into #{} (map rendered-dimension-source-table) dims))))
          (testing "each Reference runs and joins through its own FK column"
            (let [results (map run dims)]
              (is (every? map? results) (str "query failed: " (pr-str (remove map? results))))
              (when (every? map? results)
                (is (= #{"\"__mb_source\".\"CATEGORY_ID\"" "\"__mb_source\".\"Peer__CATEGORY_ID\""}
                       (into #{}
                             (map #(second (re-find #"ON (\"__mb_source\"\.\"[^\"]+\") =" (:query (qp/compile %)))))
                             results)))
                (is (every? #(seq (mt/rows (qp/process-query %))) results))))))))))

(deftest duplicate-fk-metric-dimension-drill-in-gives-no-route-test
  (testing "the drill-in on a column that a card reaches through two visible FK columns names no route"
    ;; Both routes share one field ID, so the drill-in cannot know which route the model means. A Reference of one
    ;; route, copied for the other, groups by the wrong column with no error. The dimensions list has a Reference
    ;; per route, see `duplicate-fk-metric-dimension-rows-execute-test`.
    (mt/with-temp [:model/Card {card-id :id}
                   {:name "Venues with peer" :type :question :dataset_query (tools.tu/venues-self-join-query)}
                   :model/Card {metric-id :id}
                   {:name "Venue count" :type :metric :dataset_query (card-count-query card-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [xml (llm-shape/field-metadata->xml
                   (:structured-output (field-stats/field-values {:entity-type "metric"
                                                                  :entity-id   metric-id
                                                                  :field-id    (mt/id :categories :name)
                                                                  :limit       5})))]
          (testing "the drill-in gives no Reference"
            (is (not (str/includes? xml "Reference"))))
          (testing "the drill-in names the table, without an FK column"
            (is (str/includes? xml "Source table: PUBLIC.CATEGORIES\n")))
          (testing "the drill-in still gives the values of the field"
            (is (str/includes? xml (str "<field-metadata field_id=\"" (mt/id :categories :name) "\">")))))))))

(deftest multi-stage-metric-over-model-breakout-executes-test
  (testing "every dimension listed for a multi-stage metric over a model works on the base table it must be used on"
    (mt/with-temp [:model/Card {model-id :id}
                   {:name "Orders model" :type :model
                    :dataset_query (tools.tu/orders-model-query)}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name "Order count" :type :metric
                    :dataset_query (-> (card-query model-id) lib/append-stage (lib/aggregate (lib/count)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              dims    (:queryable-dimensions (:structured-output (entity-details/get-metric-details
                                                                  {:metric-id          metric-id
                                                                   :with-field-values? false})))
              run     (fn [dim]
                        (try
                          (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" [db-name "PUBLIC" "ORDERS"]
                                          "breakout"     [(reference->field-clause
                                                           (rendered-dimension-reference dim))]
                                          "aggregation"  [["metric" {} metric-eid]]}]}))
                          nil
                          (catch clojure.lang.ExceptionInfo e
                            [(:display_name dim) (ex-message e)])))]
          (is (seq dims))
          (is (empty? (keep run dims))))))))

(deftest table-based-metric-breakout-on-a-related-table-column-test
  (testing "a table-based metric broken out by a column one foreign key away runs on the metric's table"
    (mt/with-temp [:model/Card {metric-eid :entity_id} {:name          "Order count"
                                                        :type          :metric
                                                        :dataset_query (lib/aggregate (table-query :orders) (lib/count))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              query   (-> (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"     "mbql.stage/mbql"
                                          "source-table" [db-name "PUBLIC" "ORDERS"]
                                          "breakout"     [["field" {} [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]]
                                          "aggregation"  [["metric" {} metric-eid]]}]}))
                          (get-in [:structured-output :query]))]
          (is (=? {:source-field (mt/id :orders :product_id)}
                  (get-in query [:stages 0 :breakout 0 1])))
          (is (= [["Doohickey" 3976] ["Gadget" 4939] ["Gizmo" 4784] ["Widget" 5061]]
                 (mt/rows (qp/process-query query)))))))))

(deftest card-computed-dimension-by-machine-name-executes-on-source-card-stage-test
  (testing "A computed dimension can be referenced by its output name on the metric source card"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name          "Orders with double total" :type :question
                    :dataset_query (lib/expression (table-query :orders) "double_total" (lib/* (field-col :orders :total) 2))}
                   :model/Card {metric-id :id, metric-eid :entity_id}
                   {:name          "Card-based metric" :type :metric
                    :dataset_query (card-count-query question-id)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [dims (:queryable-dimensions (:structured-output (entity-details/get-metric-details
                                                               {:metric-id          metric-id
                                                                :with-field-values? false})))
              dim  (m/find-first #(= "double_total" (:name %)) dims)]
          (testing "precondition: the dimension is offered by machine name, with no portable FK"
            (is (=? {:field_id "double_total"} dim))
            (is (nil? (:portable_fk dim))))
          (let [query (-> (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"    "mbql.stage/mbql"
                                          "source-card" question-eid
                                          "filters"     [[">" {} ["field" {} (:field_id dim)] 100]]
                                          "aggregation" [["metric" {} metric-eid]]}]}))
                          (get-in [:structured-output :query]))]
            (is (= (mt/rows (qp/process-query (-> (table-query :orders)
                                                  (lib/filter (lib/> (field-col :orders :total) 50))
                                                  (lib/aggregate (lib/count)))))
                   (mt/rows (qp/process-query query)))
                "it filters on the card's computed column: count of orders with total > 50")))))))

(deftest source-card-stage-rejects-unreachable-dimensions-like-source-table-test
  (testing "A card stage rejects a field on an unreachable table"
    (mt/with-temp [:model/Card {question-eid :entity_id}
                   {:name "Reviews question" :type :question
                    :dataset_query (table-query :reviews)}]
      (mt/with-current-user (mt/user->id :crowberto)
        ;; PEOPLE is not reachable from REVIEWS by any foreign key.
        (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
              breakout [["field" {} [db-name "PUBLIC" "PEOPLE" "SOURCE"]]]
              run      (fn [source]
                         (try
                           (construct/execute-representations-query
                            (query-data
                             {"lib/type" "mbql/query"
                              "stages"   [(merge source
                                                 {"lib/type"    "mbql.stage/mbql"
                                                  "breakout"    breakout
                                                  "aggregation" [["count" {}]]})]}))
                           :no-throw
                           (catch clojure.lang.ExceptionInfo e
                             (:error (ex-data e)))))]
          (testing "the source-card stage errors, giving the LLM something it can act on"
            (is (= :no-fk-path (run {"source-card" question-eid}))))
          (testing "exactly as the same reference on a source-table stage does"
            (is (= :no-fk-path (run {"source-table" [db-name "PUBLIC" "REVIEWS"]})))))))))

(deftest aggregating-source-card-implicit-join-executes-test
  (testing "An aggregating card can join through a foreign key returned as a breakout"
    (mt/with-temp [:model/Card {question-eid :entity_id}
                   {:name "Orders count by user" :type :question
                    :dataset_query (-> (table-query :orders)
                                       (lib/aggregate (lib/count))
                                       (lib/breakout (field-col :orders :user_id)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              query   (-> (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"    "mbql.stage/mbql"
                                          "source-card" question-eid
                                          "breakout"    [["field" {} [db-name "PUBLIC" "PEOPLE" "SOURCE"]]]
                                          "aggregation" [["count" {}]]}]}))
                          (get-in [:structured-output :query]))]
          (is (= (mt/id :orders :user_id)
                 (:source-field (get-in query [:stages 0 :breakout 0 1])))
              "wired to the FK column the card actually returns")
          (is (= [["Affiliate" 341] ["Facebook" 354] ["Google" 361] ["Organic" 341] ["Twitter" 349]]
                 (mt/formatted-rows [str int] (qp/process-query query)))
              "the constructed query counts the card's users per source"))))))

(deftest aggregating-source-card-rejects-fk-it-does-not-return-test
  (testing "An omitted foreign key cannot be used for an implicit join"
    (mt/with-temp [:model/Card {question-eid :entity_id}
                   {:name "Orders count by user" :type :question
                    :dataset_query (-> (table-query :orders)
                                       (lib/aggregate (lib/count))
                                       (lib/breakout (field-col :orders :user_id)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              e (is (thrown? clojure.lang.ExceptionInfo
                             (construct/execute-representations-query
                              (query-data
                               {"lib/type" "mbql/query"
                                "stages"   [{"lib/type"    "mbql.stage/mbql"
                                             "source-card" question-eid
                                             "breakout"    [["field" {} [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]]
                                             "aggregation" [["count" {}]]}]}))))]
          (is (=? {:agent-error? true, :error :no-fk-path} (ex-data e)))
          (is (str/includes? (ex-message e) "Orders count by user")
              "and it names the card, not a base table the LLM never mentioned"))))))

(deftest model-with-restricted-fields-names-the-model-test
  (mt/with-temp [:model/Card {model-eid :entity_id}
                 {:name "Orders id and total" :type :model
                  :dataset_query (lib/with-fields (table-query :orders) [(field-col :orders :id) (field-col :orders :total)])}]
    (mt/with-current-user (mt/user->id :crowberto)
      (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
            e       (is (thrown? clojure.lang.ExceptionInfo
                                 (construct/execute-representations-query
                                  (query-data
                                   {"lib/type" "mbql/query"
                                    "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                 "source-card" model-eid
                                                 "breakout"    [["field" {} [db-name "PUBLIC" "ORDERS" "QUANTITY"]]]
                                                 "aggregation" [["count" {}]]}]}))))]
        (is (=? {:error :column-not-returned, :source-card-type "model"} (ex-data e)))
        (is (str/includes? (ex-message e) "The model \"Orders id and total\" reads from that table"))
        (is (not (str/includes? (ex-message e) "saved question")))
        (is (not (str/includes? (ex-message e) "source-table"))
            "a stage built on the model's table instead would lose the model's own filters and joins")))))

(deftest source-card-with-restricted-fields-rejects-column-it-does-not-return-test
  (testing "A card stage rejects an omitted column from a table the card reads"
    (mt/with-temp [:model/Card {question-eid :entity_id}
                   {:name "Orders id and total" :type :question
                    :dataset_query (lib/with-fields (table-query :orders) [(field-col :orders :id) (field-col :orders :total)])}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              query   (fn [fk]
                        (query-data
                         {"lib/type" "mbql/query"
                          "stages"   [{"lib/type"    "mbql.stage/mbql"
                                       "source-card" question-eid
                                       "breakout"    [["field" {} fk]]
                                       "aggregation" [["count" {}]]}]}))
              run!    #(construct/execute-representations-query (query %))]
          (testing (str "an omitted column from a table the card reads is rejected: "
                        "pick a projected column. The generic no-FK-path text would tell the agent to add a "
                        "`joins:` entry joining ORDERS to itself, and `:agent-error?` relays it verbatim.")
            (let [e (is (thrown? clojure.lang.ExceptionInfo
                                 (run! [db-name "PUBLIC" "ORDERS" "QUANTITY"])))]
              (is (=? {:agent-error? true, :error :column-not-returned} (ex-data e)))
              (is (str/includes? (ex-message e) "does not return"))
              (is (not (str/includes? (ex-message e) "source-table")))
              (is (not (str/includes? (ex-message e) "read_resource"))
                  "the shared pipeline's message stays surface-neutral; the lookup advice is each surface's own")
              (testing "and the URI that Metabot's recovery step and the Agent API's hint send the agent to resolves"
                (doseq [advice [(:text (test-util/tool-failure construct/construct-notebook-query-tool
                                                               {:query (query [db-name "PUBLIC" "ORDERS" "QUANTITY"])}
                                                               #{"read_resource"}))
                                (v1-hints/recovery-hint (ex-data e))]
                        :let   [uri (second (re-find #"`(metabase://[^`]+)`" advice))]]
                  (is (str/starts-with? uri "metabase://question/"))
                  (is (str/includes? (:output (test-util/call-tool resources/read-resource-tool {:uris [uri]}))
                                     "TOTAL")
                      (str "the agent is sent to " uri))))
              (is (not (str/includes? (ex-message e) "joins:"))
                  "specifically not told to build a self-join")))
          (testing "while a genuinely unreachable table still gets the no-FK-path advice"
            (let [e (is (thrown? clojure.lang.ExceptionInfo
                                 (run! [db-name "PUBLIC" "PRODUCTS" "CATEGORY"])))]
              (is (=? {:agent-error? true, :error :no-fk-path} (ex-data e)))
              (is (str/includes? (ex-message e) "joins:"))))
          (testing "while a column it does return is left alone and runs"
            (let [query (-> (construct/execute-representations-query
                             (query-data
                              {"lib/type" "mbql/query"
                               "stages"   [{"lib/type"    "mbql.stage/mbql"
                                            "source-card" question-eid
                                            "breakout"    [["field" {} [db-name "PUBLIC" "ORDERS" "TOTAL"]]]}]}))
                            (get-in [:structured-output :query]))]
              (is (not (contains? (get-in query [:stages 0 :breakout 0 1]) :source-field)))
              (is (= 4958 (count (mt/rows (qp/process-query query))))
                  "one row per distinct TOTAL the card returns"))))))))

(deftest native-source-card-stage-leaves-clauses-alone-test
  (testing "A native source card is left unchanged when its fields cannot be inspected"
    (mt/with-temp [:model/Card {question-eid :entity_id}
                   {:name "Native orders" :type :question
                    :dataset_query (mt/native-query {:query "SELECT ID, PRODUCT_ID FROM ORDERS"})}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
              query   (-> (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"    "mbql.stage/mbql"
                                          "source-card" question-eid
                                          "breakout"    [["field" {} [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]]
                                          "aggregation" [["count" {}]]}]}))
                          (get-in [:structured-output :query]))]
          (is (not (contains? (get-in query [:stages 0 :breakout 0 1]) :source-field))
              "no implicit join is guessed for a source we could not inspect"))))))

(deftest source-card-stage-keeps-columns-the-card-already-returns-test
  (testing "A column returned through the source card's own join keeps that join"
    (mt/with-temp [:model/Card {question-id :id, question-eid :entity_id}
                   {:name "Orders joined to Products on quantity" :type :question
                    :dataset_query (lib/join (table-query :orders)
                                             (-> (lib/join-clause (lib.metadata/table (mt/metadata-provider)
                                                                                      (mt/id :products))
                                                                  [(lib/= (field-col :orders :quantity)
                                                                          (field-col :products :id))])
                                                 (lib/with-join-alias "P")
                                                 (lib/with-join-fields :all)))}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name     (t2/select-one-fn :name :model/Database :id (mt/id))
              category-fk [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]
          (testing "precondition: the card's own CATEGORY column is offered under exactly this portable FK"
            (is (=? {:name "P__CATEGORY", :portable_fk category-fk}
                    (->> (:fields (:structured-output (entity-details/get-table-details
                                                       {:entity-type        :question
                                                        :entity-id          question-id
                                                        :with-field-values? false})))
                         (m/find-first #(= "P__CATEGORY" (:name %)))))))
          (let [query (-> (construct/execute-representations-query
                           (query-data
                            {"lib/type" "mbql/query"
                             "stages"   [{"lib/type"    "mbql.stage/mbql"
                                          "source-card" question-eid
                                          "breakout"    [["field" {} category-fk]]
                                          "aggregation" [["count" {}]]}]}))
                          (get-in [:structured-output :query]))]
            (is (not (contains? (get-in query [:stages 0 :breakout 0 1]) :source-field))
                "the clause is left alone")
            (testing "so it answers from the card's join, not the base table's foreign key"
              (is (= [[nil 67] ["Doohickey" 12682] ["Gadget" 2270] ["Gizmo" 3532] ["Widget" 209]]
                     (mt/rows (qp/process-query query)))))))))))

(deftest source-card-stage-keeps-fields-its-explicit-joins-return-test
  (testing "a field returned by an explicit join keeps that join when its reference omits the join alias"
    (mt/with-temp [:model/Card {products-eid :entity_id} {:name          "Products"
                                                          :type          :question
                                                          :dataset_query (table-query :products)}]
      (doseq [card-type [:question :model]]
        (mt/with-temp [:model/Card {orders-eid :entity_id} {:name          "Orders"
                                                            :type          card-type
                                                            :dataset_query (table-query :orders)}]
          (mt/with-current-user (mt/user->id :crowberto)
            (let [db-name (t2/select-one-fn :name :model/Database :id (mt/id))
                  ;; The join condition is not the foreign key, so the explicit join and an implicit one disagree.
                  join    (fn [join-source]
                            {"alias"      "P"
                             "strategy"   "left-join"
                             "stages"     [(assoc join-source "lib/type" "mbql.stage/mbql")]
                             "conditions" [["=" {}
                                            ["field" {} [db-name "PUBLIC" "ORDERS" "QUANTITY"]]
                                            ["field" {"join-alias" "P"} [db-name "PUBLIC" "PRODUCTS" "ID"]]]]})]
              (doseq [[join-label join-source] [["a saved question" {"source-card" products-eid}]
                                                ["a table" {"source-table" [db-name "PUBLIC" "PRODUCTS"]}]]]
                (testing (str "a " (name card-type) " joined to " join-label)
                  (let [query (-> (construct/execute-representations-query
                                   (query-data
                                    {"lib/type" "mbql/query"
                                     "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                  "source-card" orders-eid
                                                  "joins"       [(join join-source)]
                                                  "breakout"    [["field" {} [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]]
                                                  "aggregation" [["count" {}]]}]}))
                                  (get-in [:structured-output :query]))]
                    (is (not (contains? (get-in query [:stages 0 :breakout 0 1]) :source-field)))
                    (is (= [[nil 67] ["Doohickey" 12682] ["Gadget" 2270] ["Gizmo" 3532] ["Widget" 209]]
                           (mt/rows (qp/process-query query))))))))))))))

(deftest source-card-stage-with-explicit-joins-gets-no-implicit-join-repair-test
  (testing "a `source-card:` stage with an explicit join is left as written, and lib resolves its fields"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [native (mt/native-query {:query "SELECT ID, CATEGORY FROM PRODUCTS"})]
        (mt/with-temp [:model/Card {native-eid :entity_id} {:name            "Native products"
                                                            :type            :question
                                                            :dataset_query   native
                                                            :result_metadata (get-in (qp/process-query native)
                                                                                     [:data :cols])}
                       :model/Card {products-eid :entity_id} {:name          "Products"
                                                              :type          :question
                                                              :dataset_query (table-query :products)}]
          (doseq [card-type [:question :model]]
            (mt/with-temp [:model/Card {orders-eid :entity_id} {:name          "Orders"
                                                                :type          card-type
                                                                :dataset_query (table-query :orders)}
                           :model/Card {people-eid :entity_id} {:name          "People"
                                                                :type          card-type
                                                                :dataset_query (table-query :people)}]
              (let [db-name       (t2/select-one-fn :name :model/Database :id (mt/id))
                    column        (fn [table column-name] [db-name "PUBLIC" table column-name])
                    build         (fn [source-eid source-column join-stage]
                                    (let [join {"alias"      "P"
                                                "strategy"   "left-join"
                                                "stages"     [(assoc join-stage "lib/type" "mbql.stage/mbql")]
                                                "conditions" [["=" {}
                                                               ["field" {} source-column]
                                                               ["field" {"join-alias" "P"} (column "PRODUCTS" "ID")]]]}]
                                      (-> (construct/execute-representations-query
                                           (query-data
                                            {"lib/type" "mbql/query"
                                             "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                          "source-card" source-eid
                                                          "joins"       [join]
                                                          "breakout"    [["field" {} (column "PRODUCTS" "CATEGORY")]]
                                                          "aggregation" [["count" {}]]}]}))
                                          (get-in [:structured-output :query]))))
                    source-field? #(contains? (get-in % [:stages 0 :breakout 0 1]) :source-field)]
                (testing (str "orders as a " (name card-type) ", joined to a native question")
                  (let [query (build orders-eid (column "ORDERS" "QUANTITY") {"source-card" native-eid})]
                    (is (not (source-field? query)))
                    (is (= [[nil 67] ["Doohickey" 12682] ["Gadget" 2270] ["Gizmo" 3532] ["Widget" 209]]
                           (mt/rows (qp/process-query query))))))
                (testing (str "people as a " (name card-type) ", joined to a native question")
                  (let [query (build people-eid (column "PEOPLE" "ID") {"source-card" native-eid})]
                    (is (not (source-field? query)))
                    (is (= [[nil 2300] ["Doohickey" 42] ["Gadget" 53] ["Gizmo" 51] ["Widget" 54]]
                           (mt/rows (qp/process-query query))))))
                (doseq [[join-label join-source] [["question" {"source-card" products-eid}]
                                                  ["table" {"source-table" [db-name "PUBLIC" "PRODUCTS"]}]]]
                  (testing (str "orders as a " (name card-type) ", joined to a grouped " join-label)
                    (is (not (source-field? (build orders-eid
                                                   (column "ORDERS" "QUANTITY")
                                                   (assoc join-source
                                                          "breakout"    [["field" {} (column "PRODUCTS" "ID")]]
                                                          "aggregation" [["count" {}]])))))))))))))))

(deftest ^:parallel metric-compatibility-uses-caller-metadata-test
  (let [orders-query   (lib/query mp (lib.metadata/table mp 10))
        products-query (lib/query mp (lib.metadata/table mp 20))
        source-card    {:id 901, :name "Orders source", :type :question, :database-id 1
                        :dataset-query orders-query}
        provider       (lib.tu/merged-mock-metadata-provider mp {:cards [source-card]})
        definition     (-> (lib/query provider (lib.metadata/card provider 901))
                           lib/append-stage
                           (lib/aggregate (lib/count)))
        provider       (lib.tu/merged-mock-metadata-provider
                        provider
                        {:cards [{:id 902, :name "Orders metric", :type :metric, :database-id 1
                                  :dataset-query definition}]})
        other-provider (lib.tu/merged-mock-metadata-provider
                        mp {:cards [(assoc source-card :dataset-query products-query)]})]
    (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (constantly other-provider)]
      (doseq [[table-id expected] [[10 nil]
                                   [20 {902 {:kind :table, :table-id 10, :bare-table-only? true}}]]]
        (testing (str "Compatibility with table " table-id " uses the caller's source card")
          (let [query (-> (lib/query provider (lib.metadata/table provider table-id))
                          (lib/aggregate (lib.metadata/metric provider 902)))]
            (is (= expected (#'construct/incompatible-metrics provider query)))))))))

(deftest gate-checks-only-the-first-stage-test
  (testing "Metric compatibility is checked only in the first stage"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id}
                   {:name "Card-based metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [provider     (lib-be/application-database-metadata-provider (mt/id))
              on-products  (lib/query provider (lib.metadata/table provider (mt/id :products)))
              metric-agg   [[:metric {:lib/uuid (str (random-uuid))} metric-id]]
              first-stage  (assoc-in on-products [:stages 0 :aggregation] metric-agg)
              second-stage (-> on-products
                               lib/append-stage
                               (assoc-in [:stages 1 :aggregation] metric-agg))]
          (testing "precondition: this metric really is incompatible with a products source"
            (is (= [metric-id] (keys (#'construct/incompatible-metrics provider first-stage)))))
          (testing "the same reference one stage later is not reported"
            (is (nil? (#'construct/incompatible-metrics provider second-stage)))))))))

;;; ============================================================
;;; BOT-2222: refs to a grouped join's columns
;;; ============================================================

(defn- smallest-order-query
  "Compares each order's TOTAL with `target` through `ref-alias` (default `First`, a self-join
  returning each product's smallest TOTAL as `min`)."
  [target & {:keys [ref-alias] :or {ref-alias "First"}}]
  (let [orders-col (fn [column] ["field" {} ["Sample" "PUBLIC" "ORDERS" column]])]
    {"lib/type" "mbql/query"
     "database" "Sample"
     "stages"   [{"lib/type"     "mbql.stage/mbql"
                  "source-table" ["Sample" "PUBLIC" "ORDERS"]
                  "joins"        [{"alias"      "First"
                                   "strategy"   "left-join"
                                   "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                  "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                                  "aggregation"  [["min" {} (orders-col "TOTAL")]]
                                                  "breakout"     [(orders-col "PRODUCT_ID")]}]
                                   "conditions" [["=" {}
                                                  (orders-col "PRODUCT_ID")
                                                  ["field" {"join-alias" "First"} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]]}]
                  "expressions"  {"Smallest?" ["=" {} (orders-col "TOTAL") ["field" {"join-alias" ref-alias} target]]}}]}))

(deftest grouped-join-aggregation-by-name-test
  (with-mp-and-stubs!
    (fn []
      (testing "a ref to the grouped join's aggregation by name builds a query with the ref typed"
        (let [result (construct/execute-representations-query (query-data (smallest-order-query "min")))]
          (is (=? [:field {:join-alias "First" :base-type :type/Float} "min"]
                  (get-in result [:structured-output :query :stages 0 :expressions 0 3])))))
      (testing "an unknown name is a retryable agent error"
        (let [e (editor-rejection (smallest-order-query "nope"))]
          (is (=? {:agent-error? true :status-code 400} (ex-data e)))
          (is (str/includes? (ex-message e) "join \"First\" doesn't return \"nope\"")))))))

(deftest ref-through-unknown-join-alias-explained-test
  (testing "a by-name ref through an alias no join has is explained as an unresolved reference"
    (with-mp-and-stubs!
      (fn []
        (let [e (editor-rejection (smallest-order-query "TOTAL" :ref-alias "Nope"))]
          (is (=? {:agent-error? true :error :query-not-runnable :status-code 400} (ex-data e)))
          (is (str/includes? (ex-message e) "could not be resolved")))))))

(deftest nested-expression-unresolved-reference-explained-test
  (with-mp-and-stubs!
    (fn []
      (let [q {"lib/type" "mbql/query"
               "database" "Sample"
               "stages"   [{"lib/type"     "mbql.stage/mbql"
                            "source-table" ["Sample" "PUBLIC" "ORDERS"]
                            "expressions"  {"Broken" ["+" {}
                                                      ["length" {}
                                                       ["replace" {}
                                                        ["substring" {} ["field" {"join-alias" "Nope"} "NAME"] 1 10]
                                                        "-" ""]]
                                                      1]}}]}
            e (editor-rejection q)]
        (is (=? {:agent-error? true, :error :query-not-runnable} (ex-data e)))
        (is (re-find #"Failing paths: [^;]+could not be resolved" (ex-message e)))))))

(deftest path-ref-to-dropped-join-column-rejected-before-sql-test
  (testing "a path ref to a column the grouped join drops fails in repair, not in the database"
    (with-mp-and-stubs!
      (fn []
        (is (= :unresolved-join-alias-field
               (:error (ex-data (editor-rejection (smallest-order-query ["Sample" "PUBLIC" "ORDERS" "ID"]))))))))))

(deftest ^:parallel not-runnable-problem-test
  (let [missing (fn [k] {:type :malli.core/missing-key :in [:stages 0 :breakout 0 1 k]})
        invalid (fn [schema value] {:schema (mc/schema schema) :value value})]
    (are [error re] (re-find re (#'construct/not-runnable-problem error))
      (missing :lib/uuid)                                                   #"could not be resolved"
      (missing :base-type)                                                  #"missing `base-type`"
      (missing :alias)                                                      #"^missing `alias`$"
      (invalid [:fn {:error/message "non-aggregation expression"} any?] 1)  #"cannot be custom columns")
    (testing "an error with no known cause is left to Malli's own message"
      (is (nil? (#'construct/not-runnable-problem (invalid :int "x")))))))

(deftest query-not-runnable-explanation-test
  (let [explain (fn [& errors]
                  (mt/with-dynamic-fn-redefs [mr/explain (constantly {:errors errors})]
                    (#'construct/query-not-runnable-explanation {})))
        missing (fn [k] {:type :malli.core/missing-key :in [:stages 0 k]})
        invalid (fn [k] {:schema (mc/schema :int) :value "x" :in [:stages 0 k]})
        hint    #"\. This usually means a field reference is missing its type"]
    (testing "identical problems are listed once"
      (is (= "stages[0].alias: missing `alias`" (explain (missing :alias) (missing :alias)))))
    (testing "one problem in several places is listed once, with a count of the others"
      (is (str/starts-with? (explain (invalid :a) (invalid :b) (invalid :c))
                            "stages[0].a (and 2 other places): should be an integer.")))
    (testing "a problem in one other place, and one more problem, are counted in the singular"
      (is (str/starts-with? (explain (invalid :a) (invalid :b)) "stages[0].a (and 1 other place): "))
      (is (str/ends-with? (apply explain (map missing [:a :b :c :d])) "; and 1 more problem")))
    (testing "at most three problems are listed, and the rest are counted"
      (is (str/ends-with? (apply explain (map missing [:a :b :c :d :e])) "; and 2 more problems")))
    (testing "problems with a known cause are listed before Malli's own messages"
      (is (str/starts-with? (explain (invalid :a) (invalid :b) (invalid :c) (missing :alias))
                            "stages[0].alias: missing `alias`; stages[0].a (and 2 other places): should be an integer")))
    (testing "Malli's own messages are listed before a guessed cause, however often it repeats"
      (let [untyped (fn [i] {:type :malli.core/missing-key, :in [:stages 0 :filters i 2 1 :base-type]})
            no-join {:schema (mc/schema [:fn {:error/message "no join named \"first\""} any?])
                     :value  1
                     :in     [:stages]}]
        (is (str/starts-with? (apply explain (conj (mapv untyped (range 4)) no-join))
                              (str "stages: no join named \"first\"; "
                                   "stages[0].filters[0][2][1].base-type (and 3 other places): a field reference by name is missing `base-type`")))))
    (testing "the usual causes are added only when no problem has a known cause"
      (is (re-find hint (explain (invalid :a))))
      (is (not (re-find hint (explain (invalid :a) (missing :alias))))))
    (testing "an explanation with no errors falls back to a generic sentence and the usual causes"
      (is (str/starts-with? (explain) "the query does not match the query builder's schema. This usually means")))))

(deftest construct-tools-reject-invalid-filter-literals-test
  (mt/with-current-user (mt/user->id :crowberto)
    (doseq [[field-name value code message]
            [["CREATED_AT" "2024-13-45" :invalid-temporal-literal #"(?s).*2024-13-45.*"]
             ["TOTAL" "abc" :query-preprocessing-failed #"(?s).*unable to parse String.*"]]
            tool [construct/construct-notebook-query-tool
                  slackbot-query/slackbot-construct-notebook-query-tool]]
      (testing (str (type tool) " " field-name)
        (let [db-name (:name (mt/db))
              query   {:lib/type "mbql/query"
                       :stages   [{:lib/type     "mbql.stage/mbql"
                                   :source-table [db-name "PUBLIC" "ORDERS"]
                                   :filters      [["=" {} ["field" {} [db-name "PUBLIC" "ORDERS" field-name]]
                                                   value]]}]}]
          (when (= code :query-preprocessing-failed)
            (let [built (get-in (construct/execute-representations-query query) [:structured-output :query])]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo message (qp/preprocess built)))))
          (is (=? {:class :recoverable
                   :code  (keyword "metabase.metabot.tools.recoverable.pipeline" (name code))
                   :text  message}
                  (test-util/tool-failure tool {:query query :reasoning "filter orders"}))))))))

(deftest preprocessing-check-is-opt-in-test
  (with-mp-and-stubs!
    (fn []
      (let [seen  (atom [])
            query {:lib/type "mbql/query"
                   :stages [{:lib/type "mbql.stage/mbql" :source-table ["Sample" "PUBLIC" "ORDERS"]}]}]
        (mt/with-dynamic-fn-redefs [qp/preprocess (fn [query]
                                                    (swap! seen conj query)
                                                    (lib/limit query 1))]
          (construct/execute-representations-query query)
          (is (empty? @seen))
          (let [built (construct/execute-representations-query query {:preprocess-check? true})]
            (is (= 1 (count @seen)))
            (is (= (first @seen) (get-in built [:structured-output :query])))))))))

(deftest unrecognized-preprocessing-failures-allow-construction-test
  (with-mp-and-stubs!
    (fn []
      (let [query {:lib/type "mbql/query"
                   :stages [{:lib/type "mbql.stage/mbql" :source-table ["Sample" "PUBLIC" "ORDERS"]}]}
            wrap  (fn [cause] (ex-info "Error preprocessing query in middleware: private detail"
                                       {:type :qp :fn #'qp/preprocess} cause))
            forbidden (ex-info "private permission detail" {:status-code 403})]
        (doseq [e [(wrap (ex-info "another wrapper" {:type :invalid-query} forbidden))
                   (ex-info "private setup failure" {})
                   (wrap (RuntimeException. "private programming failure"))
                   (wrap (ex-info "private DB failure" {:type :invalid-query}
                                  (java.sql.SQLException. "private JDBC detail")))
                   (wrap (ex-info "private app DB failure"
                                  {:type :invalid-query :toucan2/context-trace []}))]
                tool [construct/construct-notebook-query-tool
                      slackbot-query/slackbot-construct-notebook-query-tool]]
          (mt/with-dynamic-fn-redefs [qp/preprocess (fn [_] (throw e))]
            (log.capture/with-log-messages-for-level [logs [metabase.metabot.tools.construct :warn]]
              (let [result (test-util/call-tool tool {:query query :reasoning "count orders"})]
                (is (map? (get-in result [:structured-output :query])))
                (is (not (str/includes? (pr-str result) "private"))))
              (is (= [e] (map :e (logs)))))))))))

(deftest preprocessing-rejections-quote-bounded-diagnostics-test
  (with-mp-and-stubs!
    (fn []
      (let [long-diagnostic (str "Bad literal: " (apply str (repeat 400 "\u00e9")))
            boundary-prefix (apply str (repeat 299 "x"))
            query {:lib/type "mbql/query"
                   :stages [{:lib/type "mbql.stage/mbql" :source-table ["Sample" "PUBLIC" "ORDERS"]}]}]
        (doseq [[diagnostic quoted-diagnostic]
                [[long-diagnostic (str "\"" (subs long-diagnostic 0 300) "\"")]
                 ["Bad literal:\n\"abc\"" "\"Bad literal:\\n\\\"abc\\\"\""]
                 [(str boundary-prefix "\n\"tail") (str "\"" boundary-prefix "\\n\"")]]
                error-type [:invalid-query :unsupported-feature]
                tool [construct/construct-notebook-query-tool
                      slackbot-query/slackbot-construct-notebook-query-tool]]
          (mt/with-dynamic-fn-redefs [qp/preprocess (fn [_]
                                                      (throw (ex-info "Error preprocessing query in middleware"
                                                                      {:type :qp :fn #'qp/preprocess}
                                                                      (ex-info diagnostic {:type error-type}))))]
            (let [{:keys [class code text]} (test-util/tool-failure tool {:query query :reasoning "count orders"})]
              (is (= :recoverable class))
              (is (= :metabase.metabot.tools.recoverable.pipeline/query-preprocessing-failed code))
              (is (= (str "Metabase could not prepare this query to run: "
                          quoted-diagnostic "\nFix that part of the query and retry.")
                     text)))))))))

(deftest preprocessing-permission-failure-allows-construction-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [forbidden (ex-info "private permission detail" {:status-code 403})
          query     {:lib/type "mbql/query"
                     :stages [{:lib/type "mbql.stage/mbql"
                               :source-table [(:name (mt/db)) "PUBLIC" "ORDERS"]}]}]
      (mt/with-dynamic-fn-redefs [qp.add-implicit-clauses/add-implicit-clauses (fn [_] (throw forbidden))]
        (is (map? (get-in (construct/execute-representations-query query {:preprocess-check? true})
                          [:structured-output :query])))))))

(deftest construct-tools-reject-misplaced-metrics-test
  (mt/with-current-user (mt/user->id :crowberto)
    (let [mp           (mt/metadata-provider)
          metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :products :price)))))]
      (mt/with-temp [:model/Card {entity-id :entity_id} {:name "Products price"
                                                         :type :metric
                                                         :database_id (mt/id)
                                                         :dataset_query (lib/prepare-for-serialization metric-query)}]
        (doseq [[stages message]
                [[[{:lib/type "mbql.stage/mbql"
                    :source-table [(:name (mt/db)) "PUBLIC" "ORDERS"]}
                   {:lib/type "mbql.stage/mbql"
                    :aggregation [["metric" {} entity-id]]}]
                  #"(?s).*run: A metric is incompatible.*stage's source.*Fix that part.*"]
                 [[{:lib/type "mbql.stage/mbql"
                    :source-table [(:name (mt/db)) "PUBLIC" "PRODUCTS"]
                    :aggregation [["count" {}]]
                    :filters [[">" {} ["metric" {} entity-id] 100]]}]
                  #"(?s).*run: Metabase could not expand a metric reference.*in an aggregation.*Fix that part.*"]]
                tool [construct/construct-notebook-query-tool
                      slackbot-query/slackbot-construct-notebook-query-tool]]
          (is (=? {:class :recoverable
                   :code  :metabase.metabot.tools.recoverable.pipeline/query-preprocessing-failed
                   :text  message}
                  (test-util/tool-failure tool {:query {:lib/type "mbql/query" :stages stages}
                                                :reasoning "use a metric"}))))))))

(deftest structural-validation-locations-end-to-end-test
  (with-mp-and-stubs!
    (fn []
      (doseq [[filters details]
              [[{"op" ">"} "stages[0].filters: invalid type"]
               [[{"op" ">"} {"op" "<"}]
                (str "stages[0].filters[0]: should be a vector, "
                     "clause must be [operator-string, options-map, \u2026args]; "
                     "stages[0].filters[1]: should be a vector, "
                     "clause must be [operator-string, options-map, \u2026args]")]]]
        (let [query (query-data {"lib/type" "mbql/query"
                                 "stages" [{"lib/type" "mbql.stage/mbql"
                                            "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                            "filters" filters}]})
              hint  (str "Invalid at " details ". Fix the named paths.")
              error (try
                      (tools/with-pipeline-errors (construct/execute-representations-query query))
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= (str "Representations query has an invalid structure.\n" hint)
                 (tools.error/recoverable-text (tools.error/classify error) #{}))))))))

(deftest error-locations-after-stage-split-test
  (with-mp-and-stubs!
    (fn []
      (doseq [[stage-kvs error-code expected]
              [[{"filters" {"op" ">"}}
                :invalid-representations-query
                "Invalid at stages[2].filters: invalid type. Fix the named paths."]
               [{"breakout" [{"op" "field"}]}
                :invalid-representations-query
                (str "Invalid at stages[2].breakout[0]: should be a vector, "
                     "clause must be [operator-string, options-map, …args]. Fix the named paths.")]
               [{"expressions" {"Previous" ["offset" {} ["field" {} "count"] -1]}}
                :query-not-runnable
                "Failing paths: stages[2].expressions[0]:"]]]
        (let [query (query-data
                     {"lib/type" "mbql/query"
                      "stages" [{"lib/type" "mbql.stage/mbql"
                                 "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                {"lib/type" "mbql.stage/mbql"
                                 "aggregation" [["count" {}]]
                                 "filters" [[">" {} ["aggregation" {} 0] 10]]}
                                (merge {"lib/type" "mbql.stage/mbql"} stage-kvs)]})
              error (try
                      (tools/with-pipeline-errors (construct/execute-representations-query query))
                      (catch clojure.lang.ExceptionInfo e e))
              classified (tools.error/classify error)]
          (is (= :recoverable (:class classified)))
          (is (= (keyword "metabase.metabot.tools.recoverable.pipeline" (name error-code))
                 (:code classified)))
          (when (contains? stage-kvs "breakout")
            (is (vector? (get-in (ex-data (ex-cause error)) [:humanized "stages" 2 "breakout"]))))
          (is (str/includes? (tools.error/recoverable-text classified #{}) expected)))))))

(deftest diagnostic-stage-numbers-after-split-test
  (with-mp-and-stubs!
    (fn []
      (doseq [split? [false true]
              [stage-kvs error-code expected]
              [[{"aggregation" [["field" {} "count"]]}
                :aggregation-entry-not-aggregation
                "Stage 1 aggregation entry 0 is a `field` clause"]
               [{"filters" [[">" {} ["offset" {} ["field" {} "count"] -1] 1]]}
                :expression-editor-rejection
                "rejects a `filters:` clause in stage 1: OFFSET is not supported in custom filters"]
               [{"joins" [{"alias" "P"
                           "strategy" "left-join"
                           "stages" [{"lib/type" "mbql.stage/mbql"
                                      "source-table" ["Sample" "PUBLIC" "PRODUCTS"]}]
                           "conditions" [["=" {} ["field" {} "PRODUCT_ID"]
                                          ["field" {"join-alias" "P"} ["Sample" "PUBLIC" "PRODUCTS" "ID"]]]]}]
                 "breakout" [["field" {"join-alias" "P"} "NOPE"]]}
                :unresolved-join-alias-field
                "stage 1, join \"P\" doesn't return \"NOPE\""]]]
        (testing (str error-code ", split: " split?)
          (let [query (query-data
                       {"lib/type" "mbql/query"
                        "stages" [(cond-> {"lib/type" "mbql.stage/mbql"
                                           "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                           "aggregation" [["count" {}]]
                                           "breakout" [["field" {} ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]]}
                                    split? (assoc "filters" [[">" {} ["aggregation" {} 0] 10]]))
                                  (merge {"lib/type" "mbql.stage/mbql"} stage-kvs)]})
                error (try
                        (tools/with-pipeline-errors (construct/execute-representations-query query))
                        (catch clojure.lang.ExceptionInfo e e))
                classified (tools.error/classify error)]
            (is (= :recoverable (:class classified)))
            (is (= (keyword "metabase.metabot.tools.recoverable.pipeline" (name error-code))
                   (:code classified)))
            (is (str/includes? (tools.error/recoverable-text classified #{}) expected))))))))

;;; BOT-1482: a text column that holds numbers, used as a number

(def ^:private text-model-entity-id
  "A valid 21-char NanoID for the model card in [[mp-text-model]]."
  "mOd123_456DefGhI789_K")

(defn- mp-text-model
  "A model over CHURNS whose `user_high` column is text that holds numbers, on a database with `features`.

  The column's display name is \"Max No. of Users\", as in the BOT-1482 report. Like a real model
  column, it keeps the id of its table field. \"Users Text\" stands for a model custom column: it has
  no field id."
  [features]
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample" :features features}
    :tables   [{:id 30 :name "CHURNS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 300 :name "ID"        :table-id 30 :base-type :type/Integer}
               {:id 301 :name "ACCOUNT"   :table-id 30 :base-type :type/Text}
               {:id 302 :name "user_high" :table-id 30 :base-type :type/Text
                :display-name "Max No. of Users"}]
    :cards    [{:id              600
                :name            "Enterprise Churns"
                :database-id     1
                :type            :model
                :entity-id       text-model-entity-id
                :dataset-query   {:lib/type :mbql/query
                                  :database 1
                                  :stages   [{:lib/type :mbql.stage/mbql :source-table 30}]}
                :result-metadata [{:name "ID"         :display-name "ID"               :base-type :type/Integer
                                   :id   300          :table-id     30}
                                  {:name "ACCOUNT"    :display-name "Account"          :base-type :type/Text
                                   :id   301          :table-id     30}
                                  {:name "user_high"  :display-name "Max No. of Users" :base-type :type/Text
                                   :id   302          :table-id     30}
                                  {:name "Users Text" :display-name "Users Text"       :base-type :type/Text}]}]}))

(def ^:private cast-features
  #{:expressions/integer :expressions/float})

(defn- with-text-model-mp-and-stubs! [features f]
  (with-redefs [lib-be/application-database-metadata-provider (fn [_] (mp-text-model features))
                construct/resolve-database-id-from-first-stage (fn [_] 1)
                construct/permission-aware-content-store        (stub-content-store
                                                                 {:id 600 :database_id 1 :entity_id text-model-entity-id})
                api/read-check                                  allow-read-check
                api/query-check                                 allow-read-check]
    (f)))

(defn- text-model-query
  "A one-stage query on the text-column model, with `stage-keys` merged into the stage."
  [stage-keys]
  {"lib/type" "mbql/query"
   "stages"   [(merge {"lib/type"    "mbql.stage/mbql"
                       "source-card" text-model-entity-id}
                      stage-keys)]})

(defn- text-table-query
  "A one-stage query on the CHURNS table of [[mp-text-model]], with `stage-keys` merged into the stage."
  [stage-keys]
  {"lib/type" "mbql/query"
   "stages"   [(merge {"lib/type"     "mbql.stage/mbql"
                       "source-table" ["Sample" "PUBLIC" "CHURNS"]}
                      stage-keys)]})

(def ^:private churns-user-high
  "The portable FK of the CHURNS `user_high` text field."
  ["Sample" "PUBLIC" "CHURNS" "user_high"])

(defn- user-tier-case
  "The BOT-1482 range bucketing of `users`, a ref to the text column or a cast of it."
  [users]
  ["case" {} [[["between" {} users 1 100] "1-100"]
              [["between" {} users 101 500] "101-500"]]
   "500+"])

(defn- text-model-rejection! [features stage-keys]
  (with-text-model-mp-and-stubs! features #(editor-rejection (text-model-query stage-keys))))

(defn- text-model-builds! [features stage-keys]
  (with-text-model-mp-and-stubs!
    features
    #(some? (construct/execute-representations-query (query-data (text-model-query stage-keys))))))

(deftest editor-gate-numeric-comparison-on-text-column-hints-cast-test
  (testing "BOT-1482: a rejected comparison of a text column with a number names the column and the cast"
    (doseq [[label stage-keys] {"T1: between in a case, ref by display name"
                                {"expressions" {"User Tier" (user-tier-case ["field" {} "Max No. of Users"])}}

                                "T4: > in a filter"
                                {"filters" [[">" {} ["field" {} "user_high"] 100]]}}]
      (testing label
        (let [e (text-model-rejection! cast-features stage-keys)]
          (is (= :expression-editor-rejection (:error (ex-data e))))
          (is (str/includes? (ex-message e) "\"user_high\""))
          (is (str/includes? (ex-message e) "[\"integer\", {}, <field>]"))
          (is (str/includes? (ex-message e) "[\"float\", {}, <field>]")))))))

(deftest editor-gate-sum-on-text-column-hints-cast-test
  (testing "the sum of a text column is rejected, and the error names the column and the cast"
    (let [e (text-model-rejection! cast-features {"aggregation" [["sum" {} ["field" {} "user_high"]]]})]
      (is (= :expression-editor-rejection (:error (ex-data e))))
      (is (str/includes? (ex-message e) "\"user_high\""))
      (is (str/includes? (ex-message e) "[\"integer\", {}, <field>]")))))

(deftest editor-gate-text-cast-hint-without-cast-features-test
  (testing "without the cast features, the hint names no cast and points to Table Metadata"
    (let [e (text-model-rejection! #{} {"filters" [[">" {} ["field" {} "user_high"] 100]]})]
      (is (= :expression-editor-rejection (:error (ex-data e))))
      (is (str/includes? (ex-message e) "\"user_high\""))
      (is (str/includes? (ex-message e) "Table Metadata"))
      (is (not (str/includes? (ex-message e) "[\"integer\"")))
      (is (not (str/includes? (ex-message e) "[\"float\""))))))

(deftest editor-gate-text-cast-hint-for-field-id-ref-test
  (testing "a text field of a source table, referred to by its portable FK, is named in the cast hint"
    (let [e (with-text-model-mp-and-stubs!
              cast-features
              #(editor-rejection (text-table-query {"filters" [[">" {} ["field" {} churns-user-high] 100]]})))]
      (is (= :expression-editor-rejection (:error (ex-data e))))
      (is (str/includes? (ex-message e) "\"user_high\""))
      (is (str/includes? (ex-message e) "[\"integer\", {}, <field>]")))))

(deftest editor-gate-text-cast-hint-names-each-column-once-test
  (testing "two text columns in one rejected clause are both named, once each"
    ;; `or`, because the repair pass splits a top-level `and` filter into one filter per condition.
    (let [e   (text-model-rejection! cast-features
                                     {"filters" [["or" {}
                                                  [">" {} ["field" {} "user_high"] 100]
                                                  ["<" {} ["field" {} "user_high"] 900]
                                                  [">" {} ["field" {} "ACCOUNT"] 5]]]})
          msg (ex-message e)]
      (is (= :expression-editor-rejection (:error (ex-data e))))
      (is (= 1 (count (re-seq #"\"user_high\"" msg))))
      (is (= 1 (count (re-seq #"\"ACCOUNT\"" msg)))))))

(deftest editor-gate-cast-text-column-builds-test
  (testing "the same bucketing builds when the text column is cast first"
    (doseq [cast-op ["integer" "float"]]
      (testing cast-op
        (is (text-model-builds!
             cast-features
             {"expressions" {"User Tier" (user-tier-case [cast-op {} ["field" {} "user_high"]])}}))))))

(deftest editor-gate-equals-number-on-text-column-builds-test
  (testing "`=` against a number on a text column is not rejected, so no hint is given"
    (is (text-model-builds! cast-features {"filters" [["=" {} ["field" {} "user_high"] 100]]}))))

(deftest editor-gate-max-on-text-column-builds-test
  (testing "`max` of a text column is not rejected"
    (is (text-model-builds! cast-features {"aggregation" [["max" {} ["field" {} "user_high"]]]}))))

(deftest editor-gate-coerced-text-column-gets-no-cast-hint-test
  (testing "ISO-8601 text coerced to a timestamp is not a text column, so a rejection carries no hint"
    (with-coerced-mp-and-stubs!
      (fn []
        (let [e (editor-rejection
                 {"lib/type" "mbql/query"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "filters"      [[">" {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT_ISO"]] 100]]}]})]
          (is (= :expression-editor-rejection (:error (ex-data e))))
          (is (not (str/includes? (ex-message e) "text column"))))))))

;;; BOT-1482: automatic bins on a text column

(defn- rejection-code-and-message
  "Call `f` and return the `:error` code and the message of the exception that it throws.

  Returns `[nil \"\"]` when `f` throws nothing."
  [f]
  (try
    (f)
    [nil ""]
    (catch clojure.lang.ExceptionInfo e
      [(:error (ex-data e)) (str (ex-message e))])))

(defn- text-model-rejection-code-and-message! [features stage-keys]
  (rejection-code-and-message
   #(with-text-model-mp-and-stubs!
      features
      (fn [] (construct/execute-representations-query (query-data (text-model-query stage-keys)))))))

(defn- binned-count [ref]
  {"aggregation" [["count" {}]]
   "breakout"    [ref]})

(def ^:private text-column-bins
  {"num-bins 10 on the column name"
   ["field" {"binning" {"strategy" "num-bins" "num-bins" 10}} "user_high"]

   "default strategy"
   ["field" {"binning" {"strategy" "default"}} "user_high"]

   "num-bins 10 on the display name, as in the live test"
   ["field" {"binning" {"strategy" "num-bins" "num-bins" 10}} "Max No. of Users"]})

(deftest binning-on-text-column-rejected-test
  (testing "BOT-1482: automatic bins on a text column are rejected before the run, with the `case` advice"
    (doseq [[label ref] text-column-bins]
      (testing label
        (testing "on a database with the cast features"
          (let [[code msg] (text-model-rejection-code-and-message! cast-features (binned-count ref))]
            (is (= :binning-on-non-numeric-column code))
            (is (str/includes? msg "\"Max No. of Users\""))
            (is (str/includes? msg "`case`"))
            (testing "the cast goes inside each `case` condition"
              (is (str/includes? msg "[\"<=\", {}, [\"integer\", {}, <field>], 100]")))
            (testing "the message does not invite a cast column to bin (live test, 2 of 2 runs)"
              (is (not (str/includes? msg "wrap it in a cast")))
              (is (not (str/includes? msg "`between`"))))))
        (testing "on a database with `float` only, the example casts with `float`"
          (let [[_ msg] (text-model-rejection-code-and-message! #{:expressions/float} (binned-count ref))]
            (is (str/includes? msg "[\"<=\", {}, [\"float\", {}, <field>], 100]"))
            (is (not (str/includes? msg "[\"integer\"")))))
        (testing "on a database without the cast features"
          (let [[code msg] (text-model-rejection-code-and-message! #{} (binned-count ref))]
            (is (= :binning-on-non-numeric-column code))
            (testing "no `case` advice: the editor gate rejects a `case` that compares text with numbers here"
              (is (not (str/includes? msg "`case`"))))
            (is (str/includes? msg "The query builder cannot convert text to a number on this database."))
            (is (str/includes? msg "String → Integer or String → Float"))
            (is (str/includes? msg "Table Metadata"))
            (is (str/includes? msg "SQL question"))
            (is (not (str/includes? msg "[\"integer\"")))
            (is (not (str/includes? msg "[\"float\"")))))))))

(deftest binning-hint-example-builds-test
  (testing "the `case` example of the bin rejection builds, with the text column in place of <field>"
    (let [users ["integer" {} ["field" {} "user_high"]]]
      (with-text-model-mp-and-stubs!
        cast-features
        #(is (some? (construct/execute-representations-query
                     (query-data (text-model-query
                                  {"expressions" {"Users Range" ["case" {} [[["<=" {} users 100] "1-100"]
                                                                            [["<=" {} users 500] "101-500"]]
                                                                 "Over 500"]}
                                   "aggregation" [["count" {}]]
                                   "breakout"    [["expression" {} "Users Range"]]})))))))))

(deftest binning-on-text-custom-column-of-earlier-stage-test
  (testing "a binned text custom column of an earlier stage gets no `case` advice again, only \"remove `binning`\""
    (let [users      ["integer" {} ["field" {} "user_high"]]
          [code msg] (rejection-code-and-message
                      #(with-text-model-mp-and-stubs!
                         cast-features
                         (fn []
                           (construct/execute-representations-query
                            (query-data
                             {"lib/type" "mbql/query"
                              "stages"   [{"lib/type"    "mbql.stage/mbql"
                                           "source-card" text-model-entity-id
                                           "expressions" {"Users Range" ["case" {} [[["<=" {} users 100] "1-100"]
                                                                                    [["<=" {} users 500] "101-500"]]
                                                                         "Over 500"]}}
                                          {"lib/type"    "mbql.stage/mbql"
                                           "aggregation" [["count" {}]]
                                           "breakout"    [["field" {"binning" {"strategy" "num-bins" "num-bins" 10}}
                                                           "Users Range"]]}]})))))]
      (is (= :binning-on-non-numeric-column code))
      (is (str/includes? msg "\"Users Range\""))
      (is (str/includes? msg "Remove `binning`"))
      (is (not (str/includes? msg "`case`"))))))

(defn- binned-count-builds? [stage]
  (some? (construct/execute-representations-query
          (query-data {"lib/type" "mbql/query"
                       "stages"   [(merge {"lib/type"    "mbql.stage/mbql"
                                           "aggregation" [["count" {}]]}
                                          stage)]}))))

(deftest binning-on-numeric-column-builds-test
  (testing "automatic bins on a numeric column still build"
    (doseq [binning [{"strategy" "num-bins" "num-bins" 10}
                     {"strategy" "default"}]]
      (testing (str binning)
        (testing "on a field-id ref of a source table"
          (with-mp-and-stubs!
            #(is (binned-count-builds?
                  {"source-table" ["Sample" "PUBLIC" "ORDERS"]
                   "breakout"     [["field" {"binning" binning} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]}))))
        (testing "on a by-name ref of a source card"
          (with-card-mp-and-stubs!
            #(is (binned-count-builds?
                  {"source-card" card-entity-id
                   "breakout"    [["field" {"binning" binning} "TOTAL"]]}))))))))

(def ^:private mp-coerced-text-number
  "CHURNS with a text column that an admin coerced to a float."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 30 :name "CHURNS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 300 :name "ID"        :table-id 30 :base-type :type/Integer}
               {:id 302 :name "user_high" :table-id 30 :base-type :type/Text
                :effective-type :type/Float :coercion-strategy :Coercion/String->Float}]}))

(deftest binning-on-coerced-text-column-builds-test
  (testing "a text column coerced to a number is not text, so automatic bins on it build"
    (mt/with-dynamic-fn-redefs [lib-be/application-database-metadata-provider (fn [_db-id] mp-coerced-text-number)
                                construct/resolve-database-id-from-first-stage (fn [_] 1)
                                api/read-check                                  allow-read-check
                                api/query-check                                 allow-read-check]
      (is (binned-count-builds?
           {"source-table" ["Sample" "PUBLIC" "CHURNS"]
            "breakout"     [["field" {"binning" {"strategy" "num-bins" "num-bins" 10}}
                             ["Sample" "PUBLIC" "CHURNS" "user_high"]]]})))))

;;; BOT-1482: automatic bins on a column with no known min and max

(defn- two-stage-query
  "A query with the `stage-0` keys on `source`, and a second stage with the `stage-1` keys."
  [source stage-0 stage-1]
  {"lib/type" "mbql/query"
   "stages"   [(merge {"lib/type" "mbql.stage/mbql"} source stage-0)
               (merge {"lib/type" "mbql.stage/mbql"} stage-1)]})

(def ^:private ten-bins
  {"binning" {"strategy" "num-bins" "num-bins" 10}})

(deftest binning-on-cast-column-of-earlier-stage-rejected-test
  (testing "live test run 4: stage 0 casts the text column, stage 1 bins the cast column, which has no known min and max"
    (let [[code msg] (rejection-code-and-message
                      #(with-text-model-mp-and-stubs!
                         cast-features
                         (fn []
                           (construct/execute-representations-query
                            (query-data
                             (two-stage-query {"source-card" text-model-entity-id}
                                              {"expressions" {"Max Users Int" ["integer" {} ["field" {} "user_high"]]}}
                                              (binned-count ["field" ten-bins "Max Users Int"])))))))]
      (is (= :binning-on-non-numeric-column code))
      (is (str/includes? msg "\"Max Users Int\""))
      (is (str/includes? msg "no known min and max"))
      (is (str/includes? msg "`case`"))
      (testing "the example puts the cast inside each condition"
        (is (str/includes? msg "[\"<=\", {}, [\"integer\", {}, <field>], 100]")))
      (is (not (str/includes? msg "`between`"))))))

(def ^:private orders-total
  ["Sample" "PUBLIC" "ORDERS" "TOTAL"])

(def ^:private total-times-two
  {"expressions" {"Total x2" ["*" {} ["field" {} orders-total] 2]}})

(deftest binning-on-numeric-custom-column-of-earlier-stage-rejected-test
  (testing "a numeric custom column of an earlier stage has no known min and max, so binning it is rejected"
    (let [[code msg] (rejection-code-and-message
                      #(with-mp-and-stubs!
                         (fn []
                           (construct/execute-representations-query
                            (query-data
                             (two-stage-query {"source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                              total-times-two
                                              (binned-count ["field" ten-bins "Total x2"])))))))]
      (is (= :binning-on-non-numeric-column code))
      (is (str/includes? msg "\"Total x2\""))
      (is (str/includes? msg "no known min and max"))
      (testing "on a database without a cast, the `case` example has no cast"
        (is (str/includes? msg "[\"<=\", {}, <field>, 100]"))
        (is (not (str/includes? msg "[\"integer\"")))
        (is (not (str/includes? msg "convert text")))))))

(deftest binning-on-custom-column-bounded-by-a-filter-builds-test
  (testing "a `between` filter in the same stage gives the custom column a min and max, as in the QP"
    (with-mp-and-stubs!
      #(is (some? (construct/execute-representations-query
                   (query-data
                    (two-stage-query {"source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                     total-times-two
                                     (assoc (binned-count ["field" ten-bins "Total x2"])
                                            "filters" [["between" {} ["field" {} "Total x2"] 0 200]])))))))))

(def ^:private total-fingerprint
  {:type {:type/Number {:min 1.0 :max 160.0}}})

(def ^:private model-entity-id
  "A valid 21-char NanoID for the model card in [[mp-fingerprinted]]."
  "fPr123_456DefGhI789_K")

(def ^:private mp-fingerprinted
  "ORDERS with a fingerprinted TOTAL, and a model over ORDERS whose TOTAL column keeps the field id and fingerprint."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample"}
    :tables   [{:id 10 :name "ORDERS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"    :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL" :table-id 10 :base-type :type/Float :fingerprint total-fingerprint}]
    :cards    [{:id              700
                :name            "Orders model"
                :database-id     1
                :type            :model
                :entity-id       model-entity-id
                :dataset-query   {:lib/type :mbql/query
                                  :database 1
                                  :stages   [{:lib/type :mbql.stage/mbql :source-table 10}]}
                :result-metadata [{:name "ID"    :display-name "ID"    :base-type :type/Integer
                                   :id   100     :table-id     10}
                                  {:name "TOTAL" :display-name "Total" :base-type :type/Float
                                   :id   101     :table-id     10      :fingerprint total-fingerprint}]}]}))

(deftest binning-on-fingerprinted-columns-builds-test
  (with-redefs [lib-be/application-database-metadata-provider (fn [_] mp-fingerprinted)
                construct/resolve-database-id-from-first-stage (fn [_] 1)
                construct/permission-aware-content-store        (stub-content-store
                                                                 {:id 700 :database_id 1 :entity_id model-entity-id})
                api/read-check                                  allow-read-check
                api/query-check                                 allow-read-check]
    (testing "a fingerprinted numeric table field"
      (is (binned-count-builds? {"source-table" ["Sample" "PUBLIC" "ORDERS"]
                                 "breakout"     [["field" ten-bins orders-total]]})))
    (testing "a model column backed by a fingerprinted field"
      (is (binned-count-builds? {"source-card" model-entity-id
                                 "breakout"    [["field" ten-bins "TOTAL"]]})))
    (testing "a fingerprinted field of an earlier stage"
      (is (some? (construct/execute-representations-query
                  (query-data
                   (two-stage-query {"source-table" ["Sample" "PUBLIC" "ORDERS"]}
                                    {"filters" [[">" {} ["field" {} orders-total] 1]]}
                                    (binned-count ["field" ten-bins "TOTAL"])))))))))

(deftest binning-on-text-custom-column-without-cast-gives-sql-option-test
  (testing "live test run 4 (SQLite): without a cast, the \"remove `binning`\" advice also names a SQL question"
    (let [stage-0   {"expressions" {"Users Label" ["concat" {} "n" ["field" {} "user_high"]]}}
          rejection (fn [features]
                      (rejection-code-and-message
                       #(with-text-model-mp-and-stubs!
                          features
                          (fn []
                            (construct/execute-representations-query
                             (query-data
                              (two-stage-query {"source-card" text-model-entity-id}
                                               stage-0
                                               (binned-count ["field" ten-bins "Users Label"]))))))))]
      (testing "without the cast features"
        (let [[code msg] (rejection #{})]
          (is (= :binning-on-non-numeric-column code))
          (is (str/includes? msg "Remove `binning`"))
          (is (str/includes? msg "SQL question"))
          (is (not (str/includes? msg "Table Metadata")))))
      (testing "with the cast features, no SQL option"
        (let [[code msg] (rejection cast-features)]
          (is (= :binning-on-non-numeric-column code))
          (is (str/includes? msg "Remove `binning`"))
          (is (not (str/includes? msg "SQL question"))))))))

;;; BOT-1482: `integer` and `float` need their database feature, as in the notebook editor

(defn- cast-in-a-case [cast-op]
  {"expressions" {"User Tier" (user-tier-case [cast-op {} ["field" {} "user_high"]])}})

(defn- cast-in-a-filter [cast-op]
  {"filters" [[">" {} [cast-op {} ["field" {} "user_high"]] 100]]})

(deftest cast-function-without-feature-rejected-test
  (testing "without the feature, `integer` and `float` are rejected as the notebook editor rejects them"
    (doseq [cast-op               ["integer" "float"]
            [label stage-keys-fn] {"in a custom column" cast-in-a-case
                                   "in a filter"        cast-in-a-filter}]
      (testing (str cast-op " " label)
        (let [[code msg] (text-model-rejection-code-and-message! #{} (stage-keys-fn cast-op))]
          (is (= :expression-editor-rejection code))
          (is (str/includes? msg (str "Unsupported function " cast-op)))
          (is (str/includes? msg "Table Metadata"))
          (testing "the message says that the editor cannot edit the clause, not that the query cannot be visualized"
            (is (str/includes? msg "cannot edit this clause"))
            (is (not (str/includes? msg "could not be visualized")))))))))

(deftest cast-function-without-feature-advice-follows-argument-type-test
  (testing "without the feature, the advice for a rejected cast follows the type of the cast's argument"
    ;; `integer`, because the editor's own type check rejects `float` of a number first.
    (testing "a numeric argument: drop the cast or round, and no text advice"
      (let [[code msg] (text-model-rejection-code-and-message!
                        #{} {"filters" [[">" {} ["integer" {} ["field" {} "ID"]] 1]]})]
        (is (= :expression-editor-rejection code))
        (is (str/includes? msg "Unsupported function integer"))
        (is (str/includes? msg "`round`"))
        (is (not (str/includes? msg "text")))
        (is (not (str/includes? msg "Table Metadata")))))
    (doseq [[label stage-keys]
            {"a text custom column of the same stage"
             {"expressions" {"Users Label" ["concat" {} "n" ["field" {} "user_high"]]
                             "Users Num"   ["integer" {} ["expression" {} "Users Label"]]}}

             "a `substring` of a text column"
             {"filters" [[">" {} ["integer" {} ["substring" {} ["field" {} "user_high"] 1 3]] 100]]}}]
      (testing (str label ": the text advice, without Table Metadata, because the argument is not a table field")
        (let [[code msg] (text-model-rejection-code-and-message! #{} stage-keys)]
          (is (= :expression-editor-rejection code))
          (is (str/includes? msg "Unsupported function integer"))
          (is (str/includes? msg "The query builder cannot convert text to a number on this database."))
          (is (str/includes? msg "SQL question"))
          (is (not (str/includes? msg "Table Metadata")))
          (is (not (str/includes? msg "`round`"))))))))

(deftest cast-function-partial-feature-test
  (testing "each cast needs its own feature"
    (let [float-only #{:expressions/float}]
      (testing "`integer` is rejected, and the hint names only the `float` cast"
        (let [[code msg] (text-model-rejection-code-and-message! float-only (cast-in-a-case "integer"))]
          (is (= :expression-editor-rejection code))
          (is (str/includes? msg "Unsupported function integer"))
          (is (str/includes? msg "[\"float\", {}, <field>]"))
          (is (not (str/includes? msg "[\"integer\", {}, <field>]")))))
      (testing "`float` builds"
        (is (text-model-builds! float-only (cast-in-a-case "float")))))))

(deftest no-cast-advice-names-table-metadata-only-for-table-fields-test
  (testing "without the cast features, Table Metadata casting is advised only for a column that comes from a table field"
    (doseq [[label query-fn ref table-field?]
            [["a table field"                           text-table-query ["field" {} churns-user-high] true]
             ["a model column backed by a table field"  text-model-query ["field" {} "user_high"]       true]
             ["a model custom column"                   text-model-query ["field" {} "Users Text"]      false]]]
      (testing label
        (doseq [[gate stage-keys] {"the editor gate" {"filters" [[">" {} ref 100]]}
                                   "the bin gate"    (binned-count (assoc ref 1 {"binning" {"strategy" "default"}}))}]
          (testing gate
            (let [[_ msg] (rejection-code-and-message
                           #(with-text-model-mp-and-stubs!
                              #{}
                              (fn [] (construct/execute-representations-query (query-data (query-fn stage-keys))))))]
              (is (str/includes? msg "The query builder cannot convert text to a number on this database."))
              (is (str/includes? msg "SQL question"))
              (is (= table-field? (str/includes? msg "Table Metadata"))))))))))

(deftest repairs-in-structured-output-test
  (with-mp-and-stubs!
    (fn []
      (let [query (fn [op]
                    (query-data
                     {"lib/type" "mbql/query"
                      "stages"   [{"lib/type"     "mbql.stage/mbql"
                                   "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                   "filters"      [[op {} ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]] 10]]}]}))]
        (testing "the pipeline names the repair passes that changed the query"
          (is (= ["rewrite-operator-name-aliases"]
                 (get-in (construct/execute-representations-query (query "gte")) [:structured-output :repairs]))))
        (testing "a query that follows the prompt contract has an empty list, not a missing key"
          (is (= []
                 (get-in (construct/execute-representations-query (query ">=")) [:structured-output :repairs]))))
        (doseq [tool [construct/construct-notebook-query-tool
                      slackbot-query/slackbot-construct-notebook-query-tool]]
          (testing (str (type tool))
            (let [result (tools/handle tool {:query (query "gte") :reasoning "orders above 10"} {})]
              (testing "the tool result holds the list for the agent_used_tool event"
                (is (= ["rewrite-operator-name-aliases"]
                       (get-in result [:structured-output :repairs]))))
              (testing "the text the model reads does not hold it"
                (is (not (str/includes? (tools/render-text (:output result)) "rewrite-operator-name-aliases")))))))))))

;;; ----- a saved question on tables the user cannot view ----------------------------------

(defn- venues-model-dataset-query
  "A query on VENUES with the custom column `Double`, for a model."
  []
  {:database (mt/id)
   :type     :query
   :query    {:source-table (mt/id :venues)
              :expressions  {"Double" [:* [:field (mt/id :venues :price) nil] 2]}}})

(defn- card-source-data
  "The portable query on the card with entity id `card-eid`, with `stage` merged into its stage."
  ([card-eid]
   (card-source-data card-eid nil))
  ([card-eid stage]
   (query-data {"lib/type" "mbql/query"
                "stages"   [(merge {"lib/type" "mbql.stage/mbql" "source-card" card-eid} stage)]})))

(defn- build-outcome
  "What `construct_notebook_query` gives for `query`: `{:output <text>}` when it builds, or the failure as
  [[test-util/tool-failure]] gives it."
  [query]
  (try
    {:output (pr-str (test-util/call-tool construct/construct-notebook-query-tool {:query query}))}
    (catch Throwable e
      (let [{:keys [class code] :as error} (tools.error/classify e)]
        (cond-> {:class class :code code}
          (= :recoverable class) (assoc :text (tools.error/recoverable-text error #{"search"})))))))

(defn- build-error-data
  "The `ex-data` of the error that [[construct/execute-representations-query]] throws for `query`, or nil when it
  builds."
  [query]
  (try
    (construct/execute-representations-query query)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-data e))))

(defn- qp-refusal
  "The message of the error that the query processor throws for `query`, or nil when the query runs."
  [query]
  (try
    (qp/process-query query)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- rasta-has-view-data?
  [table-key]
  (perms/user-has-permission-for-tables? (perms/user-info (mt/user->id :rasta)) :perms/view-data :unrestricted
                                         {(mt/id table-key) (mt/id)}))

(defn- can-query-table?
  "Whether the current user can build queries on the table `table-key`."
  [table-key]
  (mi/can-query? (t2/hydrate (t2/select-one :model/Table :id (mt/id table-key)) :can_query)))

(defn- result-column-names
  [query]
  (into #{} (map :name) (get-in (construct/execute-representations-query query)
                                [:structured-output :result-columns])))

(defn- check-not-runnable
  "Assert that the build of `query` is refused with a sentence that names `card-name` and none of `column-names`."
  [query card-name column-names]
  (let [outcome (build-outcome query)]
    (is (=? {:class :recoverable
             :code  :metabase.metabot.tools.recoverable.pipeline/card-source-not-runnable}
            outcome))
    (is (str/includes? (str (:text outcome)) card-name))
    (doseq [column-name column-names]
      (is (not (str/includes? (pr-str outcome) column-name)) column-name)))
  (is (=? {:agent-error? true :error :card-source-not-runnable :status-code 403}
          (build-error-data query))))

(deftest source-card-without-data-access-is-refused-test
  (testing "a user who can read a model but has no view-data access to its table cannot build a query on it"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Card {model-id :id model-eid :entity_id} {:name          "Venues model"
                                                                      :type          :model
                                                                      :database_id   (mt/id)
                                                                      :table_id      (mt/id :venues)
                                                                      :dataset_query (venues-model-dataset-query)}]
        (doseq [view-data [:blocked :legacy-no-self-service]]
          (testing (str "view-data " view-data)
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data view-data)
              (mt/with-test-user :rasta
                (is (not (rasta-has-view-data? :venues)) "precondition")
                (is (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id model-id) :can_read))
                    "precondition: the model is readable")
                (check-not-runnable (card-source-data model-eid {"aggregation" [["max" {} ["field" {} "Double"]]]})
                                    "Venues model"
                                    ["Double" "PRICE"])
                (testing "the query processor refuses a query on the model too"
                  (is (re-find #"You do not have permissions to run this query\."
                               (str (qp-refusal {:database (mt/id)
                                                 :type     :query
                                                 :query    {:source-table (str "card__" model-id)}})))))))))))))

(deftest source-card-with-a-saved-pivot-test
  (testing "the card-source check reads a card whose saved query keeps `:pivot`, which only a last stage may hold"
    (let [metadata-provider (mt/metadata-provider)
          grouped           (-> (lib/query metadata-provider (lib.metadata/table metadata-provider (mt/id :venues)))
                                (lib/aggregate (lib/count))
                                (lib/breakout (lib.metadata/field metadata-provider (mt/id :venues :price)))
                                (lib/breakout (lib.metadata/field metadata-provider (mt/id :venues :category_id))))
          [rows columns]    (map (comp :lib/uuid second) (lib/breakouts grouped))
          pivoted           (lib/update-query-stage grouped -1 assoc :pivot {:rows [rows] :columns [columns]})
          query             (fn [card-eid] (card-source-data card-eid {"aggregation" [["count" {}]]}))]
      (mt/with-temp [:model/Card {card-eid :entity_id} {:name          "Pivoted venues"
                                                        :display       :pivot
                                                        :dataset_query pivoted}]
        (testing "a user who can run the card builds a query on it"
          (mt/with-test-user :rasta
            (is (nil? (build-error-data (query card-eid))))))
        (testing "a user blocked from the data under the card is still refused"
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :blocked)
            (mt/with-test-user :rasta
              (is (=? {:agent-error? true :error :card-source-not-runnable :status-code 403}
                      (build-error-data (query card-eid)))))))))))

(deftest source-card-with-a-required-variable-test
  (testing "a query on a SQL card whose required variable has no default is refused as a card that cannot be prepared"
    (let [query (lib/native-query (mt/metadata-provider) "SELECT count(*) AS n FROM venues WHERE price = {{price}}")
          query (lib/with-template-tags query (mapv #(assoc % :type :number :required true)
                                                    (lib/template-tags query)))]
      (mt/with-temp [:model/Card {card-eid :entity_id} {:name "Venues at a price", :dataset_query query}]
        (mt/with-test-user :rasta
          (is (=? {:agent-error? true :error :card-source-preprocessing-failed :status-code 400}
                  (build-error-data (card-source-data card-eid {"aggregation" [["count" {}]]})))))))))

(deftest source-card-on-an-unreadable-question-is-refused-test
  (testing "a user who can read a model but not the question under it cannot build a query on the model"
    (mt/with-temp [:model/Collection {coll-id :id}     {:name "Private"}
                   :model/Card       {question-id :id} {:collection_id coll-id
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :venues)}}}
                   :model/Card       {model-id :id model-eid :entity_id}
                   {:name          "Model on a private question"
                    :type          :model
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)}}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) coll-id)
      (mt/with-test-user :rasta
        (is (rasta-has-view-data? :venues) "precondition: the user has view-data on the table")
        (is (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id model-id) :can_read))
            "precondition: the model is readable")
        (is (not (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id question-id) :can_read)))
            "precondition: the question under it is not")
        (testing "the query processor refuses a query on the model"
          (is (re-find (re-pattern (str "You do not have permissions to view Card " question-id "\\."))
                       (str (qp-refusal {:database (mt/id)
                                         :type     :query
                                         :query    {:source-table (str "card__" model-id)}})))))
        (check-not-runnable (card-source-data model-eid {"aggregation" [["count" {}]]})
                            "Model on a private question"
                            ["NAME" "PRICE"])))))

(deftest table-query-joining-a-blocked-card-is-refused-test
  (testing "a table query that joins a model on a blocked table is refused, though the outer table is queryable"
    (mt/with-temp [:model/Card {model-id :id model-eid :entity_id}
                   {:name          "Categories model"
                    :type          :model
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :categories)}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
        (mt/with-test-user :rasta
          (is (can-query-table? :venues) "precondition: the outer table is queryable")
          (is (not (rasta-has-view-data? :categories)) "precondition")
          (let [venues (table-source-table-fk (mt/id :venues))]
            (check-not-runnable (query-data
                                 {"lib/type" "mbql/query"
                                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                                               "source-table" venues
                                               "joins"        [{"lib/type"   "mbql/join"
                                                                "alias"      "c"
                                                                "stages"     [{"lib/type"    "mbql.stage/mbql"
                                                                               "source-card" model-eid}]
                                                                "conditions" [["=" {}
                                                                               ["field" {} (conj venues "CATEGORY_ID")]
                                                                               ["field" {"join-alias" "c"} "ID"]]]}]
                                               "aggregation"  [["count" {}]]}]})
                                "Categories model"
                                ["NAME"]))
          (testing "the query processor refuses the same join"
            (let [condition [:=
                             [:field (mt/id :venues :category_id) nil]
                             [:field "ID" {:base-type :type/BigInteger :join-alias "c"}]]]
              (is (re-find #"permission"
                           (str (qp-refusal {:database (mt/id)
                                             :type     :query
                                             :query    {:source-table (mt/id :venues)
                                                        :joins        [{:source-table (str "card__" model-id)
                                                                        :alias        "c"
                                                                        :fields       :all
                                                                        :condition    condition}]}})))))))))))

(deftest source-card-with-data-access-builds-test
  (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues model"
                                                     :type          :model
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :venues)
                                                     :dataset_query (venues-model-dataset-query)}]
    (let [query (card-source-data model-eid)]
      (testing "an admin builds the query, and the build preprocesses no card source for the check"
        (mt/with-test-user :crowberto
          (let [calls (atom 0)]
            (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                        (fn [& args]
                                          (swap! calls inc)
                                          (apply (mt/original-fn #'qp.perms/check-query-permissions*) args))]
              (is (contains? (result-column-names query) "Double")))
            (is (= 0 @calls)))))
      (testing "a user with view-data but no create-queries access builds the query, since the card read authorizes it"
        (mt/with-no-data-perms-for-all-users!
          (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (mt/with-test-user :rasta
            (is (rasta-has-view-data? :venues) "precondition")
            (is (not (can-query-table? :venues)) "precondition")
            (let [calls (atom 0)]
              (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                          (fn [& args]
                                            (swap! calls inc)
                                            (apply (mt/original-fn #'qp.perms/check-query-permissions*) args))]
                (is (= #{} (set/difference #{"Double" "NAME"} (result-column-names query)))))
              (is (= 1 @calls) "the card source check ran once"))))))))

(defn- no-fields-model-card
  "A model on the table `table-id`, for a table with no fields, so that the query processor cannot prepare it."
  [table-id]
  {:name          "Empty \"model\""
   :type          :model
   :database_id   (mt/id)
   :table_id      table-id
   :dataset_query {:database (mt/id) :type :query :query {:source-table table-id}}})

(deftest source-card-that-cannot-be-prepared-is-refused-test
  (testing "a non-admin gets a final, declared error for a model whose query cannot be prepared"
    (mt/with-temp [:model/Table {table-id :id}         {:db_id (mt/id) :name "NO_FIELDS_TABLE" :active true}
                   :model/Card  {model-eid :entity_id} (no-fields-model-card table-id)]
      (let [query (card-source-data model-eid)]
        (mt/with-test-user :rasta
          (let [outcome (build-outcome query)]
            (is (=? {:class :recoverable
                     :code  :metabase.metabot.tools.recoverable.pipeline/card-source-preprocessing-failed}
                    outcome))
            (testing "the sentence quotes the card name, says not to retry, and names no table"
              (is (str/includes? (str (:text outcome)) "\"Empty \\\"model\\\"\""))
              (is (str/includes? (str (:text outcome)) "Do not retry"))
              (is (not (str/includes? (pr-str outcome) "NO_FIELDS_TABLE")))))
          (is (=? {:agent-error? true :error :card-source-preprocessing-failed :status-code 400}
                  (build-error-data query))))
        (testing "an admin is not checked, so the build does not change"
          (mt/with-test-user :crowberto
            (is (some? (get-in (construct/execute-representations-query query) [:structured-output :query])))))))))

(deftest source-card-on-an-inactive-table-is-refused-test
  (testing "a non-admin gets a final, declared error for a model on an inactive table, which the query processor refuses"
    (mt/with-temp [:model/Card {model-id :id model-eid :entity_id} {:name          "Venues model"
                                                                    :type          :model
                                                                    :database_id   (mt/id)
                                                                    :table_id      (mt/id :venues)
                                                                    :dataset_query (venues-model-dataset-query)}]
      (mt/with-temp-vals-in-db :model/Table (mt/id :venues) {:active false}
        (mt/with-test-user :rasta
          (is (re-find #"is inactive"
                       (try
                         (qp/process-query {:database (mt/id)
                                            :type     :query
                                            :query    {:source-table (str "card__" model-id)}})
                         ""
                         (catch Exception e
                           (ex-message e))))
              "precondition: the query processor refuses a query on the model")
          (let [query (card-source-data model-eid)]
            (is (=? {:class :recoverable
                     :code  :metabase.metabot.tools.recoverable.pipeline/card-source-preprocessing-failed}
                    (build-outcome query)))
            (is (=? {:agent-error? true :error :card-source-preprocessing-failed :status-code 400}
                    (build-error-data query)))))))))

(deftest source-card-with-nested-queries-disabled-is-refused-test
  (testing "a non-admin gets a final, declared error that says nested queries are disabled"
    (mt/with-temp [:model/Card {model-id :id model-eid :entity_id} {:name          "Venues \"model\""
                                                                    :type          :model
                                                                    :database_id   (mt/id)
                                                                    :table_id      (mt/id :venues)
                                                                    :dataset_query (venues-model-dataset-query)}]
      (mt/with-temp-env-var-value! ["MB_ENABLE_NESTED_QUERIES" "false"]
        (mt/with-test-user :rasta
          (let [mp (lib-be/application-database-metadata-provider (mt/id))
                e  (try
                     (shared.content-store/card-sources-accessible?
                      (lib/query mp {:lib/type :mbql.stage/mbql :source-card model-id}))
                     nil
                     (catch Exception e
                       e))]
            (testing "precondition: preprocessing wraps the refusal in a query processor error"
              (is (=? {:type :qp :fn some?} (ex-data e)))
              (is (= :disabled-feature (:type (ex-data (ex-cause e)))))))
          (let [query   (card-source-data model-eid)
                outcome (build-outcome query)]
            (is (=? {:class :recoverable
                     :code  :metabase.metabot.tools.recoverable.pipeline/card-source-nested-queries-disabled}
                    outcome))
            (testing "the sentence says that nested queries are disabled and quotes the card name"
              (is (str/includes? (str (:text outcome)) "Nested queries are disabled"))
              (is (str/includes? (str (:text outcome)) "\"Venues \\\"model\\\"\""))
              (is (str/includes? (str (:text outcome)) "Do not retry")))
            (is (=? {:agent-error? true :error :card-source-nested-queries-disabled :status-code 400}
                    (build-error-data query)))))
        (testing "an admin is not checked, so the build does not change"
          (mt/with-test-user :crowberto
            (is (some? (get-in (construct/execute-representations-query (card-source-data model-eid))
                               [:structured-output :query])))))))))

(deftest card-source-check-keeps-other-failures-test
  (testing "a failure of the card check that is not the query processor's own refusal is not made a declared error"
    (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues model"
                                                       :type          :model
                                                       :database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (venues-model-dataset-query)}]
      (doseq [[label e] {"an app-DB failure under a query processor error"
                         (ex-info "Error preprocessing query" {:type :qp} (java.sql.SQLException. "Connection lost"))
                         "an error that is not the query processor's"
                         (ex-info "Unexpected" {})}]
        (testing label
          (mt/with-test-user :rasta
            (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible? (fn [_] (throw e))]
              (is (identical? e (try
                                  (construct/execute-representations-query (card-source-data model-eid))
                                  nil
                                  (catch Exception thrown
                                    thrown)))))))))))

(deftest card-source-check-transient-failure-is-not-a-broken-card-test
  (testing "a transient failure inside a preprocessing middleware of the card check does not say that the card cannot run"
    (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues model"
                                                       :type          :model
                                                       :database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (venues-model-dataset-query)}]
      ;; what the JDBC driver throws, with no cause, when the connection pool's checkout queue is full: a native
      ;; sandbox card that has no result metadata runs its query on the warehouse during preprocessing
      (let [transient (ex-info "Too many queries are running. Please try again in a moment."
                               {:type :connection-pool-checkout-queue-full})]
        (mt/with-test-user :rasta
          (mt/with-dynamic-fn-redefs [qp.add-implicit-clauses/add-implicit-clauses (fn [_] (throw transient))]
            (let [query (card-source-data model-eid)]
              (is (=? {:class :unrecoverable :code :internal}
                      (build-outcome query)))
              (is (not (:agent-error? (build-error-data query)))))))))))

(deftest card-source-check-unknown-bare-exception-is-not-a-broken-card-test
  (testing "a bare `Exception` from the permission check is a broken card only when a known permanent refusal threw it"
    (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues model"
                                                       :type          :model
                                                       :database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (venues-model-dataset-query)}]
      (let [query (card-source-data model-eid)]
        (mt/with-test-user :rasta
          (testing "an unknown failure, such as a library that throws a plain `Exception`, stays an internal error"
            (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions*
                                        (fn [_] (throw (Exception. "Temporary failure")))]
              (is (=? {:class :unrecoverable :code :internal}
                      (build-outcome query)))
              (is (thrown-with-msg? Exception #"^Temporary failure$" (build-error-data query)))))
          (doseq [[label throw!] {"a card that was deleted after the read"
                                  #(#'query-perms.impl/found-card {} Integer/MAX_VALUE)
                                  "a driver that cannot load"
                                  #(#'driver.impl/require-driver-ns :metabot-test-driver-that-does-not-exist)
                                  "a driver that does not register after it loads"
                                  #(mt/with-dynamic-fn-redefs [driver.impl/require-driver-ns (fn [& _])]
                                     (driver.impl/load-driver-namespace-if-needed! :metabot-test-driver-that-never-registers))}]
            (testing label
              (is (thrown? Exception (throw!)) "precondition: the function throws")
              (mt/with-dynamic-fn-redefs [qp.perms/check-query-permissions* (fn [_] (throw!))]
                (is (=? {:class :recoverable
                         :code  :metabase.metabot.tools.recoverable.pipeline/card-source-preprocessing-failed}
                        (build-outcome query))))))
          (testing "the driver that does not register throws its own message"
            (is (thrown-with-msg? Exception #"^Driver not registered after loading: "
                                  (mt/with-dynamic-fn-redefs [driver.impl/require-driver-ns (fn [& _])]
                                    (driver.impl/load-driver-namespace-if-needed!
                                     :metabot-test-driver-that-never-registers))))))))))

(defn- exception-from
  "A bare `Exception` whose first stack frame is in the JVM class `class-name`."
  [class-name]
  (doto (Exception. "Failure")
    (.setStackTrace (into-array StackTraceElement [(StackTraceElement. class-name "invoke" "impl.clj" 1)]))))

(deftest permanent-bare-exception-class-names-test
  (testing "a known permanent thrower is matched by the class names its body compiles to"
    (are [class-name] (true? (#'construct/permanent-bare-exception? (exception-from class-name)))
      ;; `defn`
      "metabase.driver.impl$require_driver_ns"
      ;; a closure in the body
      "metabase.driver.impl$require_driver_ns$fn__12"
      ;; `mu/defn` in production
      "metabase.driver.impl$load_driver_namespace_if_needed_BANG_"
      "metabase.driver.impl$load_driver_namespace_if_needed_BANG_$fn__12"
      ;; `mu/defn` with instrumentation, in dev and test
      "metabase.driver.impl$fn__11$load_driver_namespace_if_needed_BANG__AMPERSAND___12"
      "metabase.driver.impl$fn__11$load_driver_namespace_if_needed_BANG__AMPERSAND___12$fn__13"))
  (testing "another function stays an unknown failure"
    (are [class-name] (false? (#'construct/permanent-bare-exception? (exception-from class-name)))
      "metabase.driver.impl$register_BANG_"
      "metabase.driver.impl$require_driver_ns_x"
      "metabase.driver.impl$fn__11$register_BANG__AMPERSAND___12"
      "metabase.driver.implx$require_driver_ns"
      "other.ns$require_driver_ns"))
  (testing "an `ex-info` from a known permanent thrower stays an unknown failure"
    (is (false? (#'construct/permanent-bare-exception?
                 (doto (ex-info "Failure" {})
                   (.setStackTrace (into-array StackTraceElement
                                               [(StackTraceElement. "metabase.driver.impl$require_driver_ns"
                                                                    "invoke" "impl.clj" 1)]))))))))

(deftest card-source-check-permission-failure-is-a-refusal-test
  (testing "a permission failure under a query processor error in the card check is the refusal, not a 500"
    (mt/with-temp [:model/Card {model-eid :entity_id} {:name          "Venues \"model\""
                                                       :type          :model
                                                       :database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (venues-model-dataset-query)}]
      (mt/with-test-user :rasta
        (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible?
                                    (fn [_]
                                      (throw (ex-info "Error preprocessing query" {:type :qp}
                                                      (ex-info "Denied" {:status-code 403}))))]
          (is (=? {:agent-error? true :error :card-source-not-runnable :status-code 403}
                  (build-error-data (card-source-data model-eid))))
          (testing "the sentence quotes the card name"
            (is (str/includes? (str (:text (build-outcome (card-source-data model-eid))))
                               "You can open \"Venues \\\"model\\\"\", but"))))))))

(deftest table-source-skips-the-card-source-check-test
  (testing "a table-sourced build checks no card source"
    (mt/with-test-user :rasta
      (let [calls (atom 0)]
        (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible?
                                    (fn [& args]
                                      (swap! calls inc)
                                      (apply (mt/original-fn #'shared.content-store/card-sources-accessible?) args))]
          (is (some? (get-in (construct/execute-representations-query
                              (query-data {"lib/type" "mbql/query"
                                           "stages"   [{"lib/type"     "mbql.stage/mbql"
                                                        "source-table" (table-source-table-fk (mt/id :venues))
                                                        "aggregation"  [["count" {}]]}]}))
                             [:structured-output :query]))))
        (is (= 0 @calls))))))

(deftest metric-with-data-access-builds-test
  (testing "a user with data access builds a query that aggregates a metric"
    (mt/with-temp [:model/Card {metric-eid :entity_id} {:name          "Venues count"
                                                        :type          :metric
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :venues)
                                                                                   :aggregation  [[:count]]}}}]
      (mt/with-test-user :rasta
        (is (some? (get-in (construct/execute-representations-query
                            (metric-query-data {"source-table" (table-source-table-fk (mt/id :venues))} metric-eid))
                           [:structured-output :query])))))))

(deftest metric-without-data-access-is-refused-test
  (testing "a metric on a blocked table is refused, though the query's source table is queryable"
    (mt/with-temp [:model/Card {metric-eid :entity_id} {:name          "Products count"
                                                        :type          :metric
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :products)
                                                                                   :aggregation  [[:count]]}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
        (mt/with-test-user :rasta
          (is (can-query-table? :orders) "precondition: the source table is queryable")
          (is (not (rasta-has-view-data? :products)) "precondition")
          (check-not-runnable (metric-query-data {"source-table" (orders-source-table-fk)} metric-eid)
                              "Products count"
                              ["PRODUCTS" "CATEGORY"]))))))

(deftest table-metric-on-a-model-with-view-data-builds-test
  (testing "a user with view-data but no create-queries access builds a query that applies a table metric to a model"
    (mt/with-temp [:model/Card {model-id :id model-eid :entity_id}   {:name          "Venues model"
                                                                      :type          :model
                                                                      :database_id   (mt/id)
                                                                      :table_id      (mt/id :venues)
                                                                      :dataset_query (venues-model-dataset-query)}
                   :model/Card {metric-id :id metric-eid :entity_id} {:name          "Venues count"
                                                                      :type          :metric
                                                                      :dataset_query {:database (mt/id)
                                                                                      :type     :query
                                                                                      :query    {:source-table (mt/id :venues)
                                                                                                 :aggregation  [[:count]]}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (mt/with-test-user :rasta
          (is (rasta-has-view-data? :venues) "precondition")
          (is (not (can-query-table? :venues)) "precondition")
          (testing "the query processor refuses the metric alone"
            (is (some? (qp-refusal {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :venues)
                                               :aggregation  [[:metric metric-id]]}}))))
          (testing "the query processor runs the metric on the model"
            (is (= [[100]]
                   (mt/rows (qp/process-query {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table (str "card__" model-id)
                                                          :aggregation  [[:metric metric-id]]}})))))
          (let [calls (atom 0)]
            (mt/with-dynamic-fn-redefs [shared.content-store/card-sources-accessible?
                                        (fn [& args]
                                          (swap! calls inc)
                                          (apply (mt/original-fn #'shared.content-store/card-sources-accessible?) args))]
              (is (=? {:class :ok}
                      (try
                        (construct/execute-representations-query
                         (card-source-data model-eid {"aggregation" [["metric" {} metric-eid]]}))
                        {:class :ok}
                        (catch clojure.lang.ExceptionInfo e
                          (ex-data e))))))
            (is (= 3 @calls) "the model, the metric alone, and the metric on the model")))))))

(deftest metric-as-source-card-with-view-data-test
  (testing "a user with view-data but no create-queries access gets the answers that an admin gets for a metric source"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {metric-id :id metric-eid :entity_id}
                     {:name          "Venues count"
                      :type          :metric
                      :database_id   (mt/id)
                      :table_id      (mt/id :venues)
                      :dataset_query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))}]
        (let [mp              (lib-be/application-database-metadata-provider (mt/id))
              plain           (lib/query mp {:lib/type :mbql.stage/mbql :source-card metric-id})
              self-aggregated (lib/aggregate plain (lib.metadata/metric mp metric-id))
              plain-data      (card-source-data metric-eid)
              self-agg-data   (card-source-data metric-eid {"aggregation" [["metric" {} metric-eid]]})]
          (testing "an admin builds the self-aggregating form, and gets the shape rule for the plain form"
            (mt/with-test-user :crowberto
              (is (nil? (build-error-data self-agg-data)))
              (is (=? {:error :metric-as-source-card} (build-error-data plain-data)))))
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
            (mt/with-test-user :rasta
              (is (not (can-query-table? :venues)) "precondition")
              (testing "the query processor runs both forms"
                (is (= [[100]] (mt/rows (qp/process-query self-aggregated))))
                (is (= [[100]] (mt/rows (qp/process-query plain)))))
              (testing "the build gives the admin's answers"
                (is (nil? (build-error-data self-agg-data)))
                (is (=? {:error :metric-as-source-card} (build-error-data plain-data))))))
          (doseq [view-data [:blocked :legacy-no-self-service]]
            (testing (str "view-data " view-data " still refuses both forms")
              (mt/with-no-data-perms-for-all-users!
                (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data view-data)
                (mt/with-test-user :rasta
                  (is (some? (qp-refusal self-aggregated)) "precondition")
                  (is (some? (qp-refusal plain)) "precondition")
                  (is (=? {:error :card-source-not-runnable :status-code 403} (build-error-data self-agg-data)))
                  (is (=? {:error :card-source-not-runnable :status-code 403} (build-error-data plain-data))))))))))))

(deftest blocked-metric-on-a-model-is-refused-test
  (testing "a metric on a blocked table is refused on a model that the user can run"
    (mt/with-temp [:model/Card {model-eid :entity_id}  {:name          "Orders model"
                                                        :type          :model
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :orders)}}}
                   :model/Card {metric-eid :entity_id} {:name          "Products count"
                                                        :type          :metric
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :products)
                                                                                   :aggregation  [[:count]]}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
        (mt/with-test-user :rasta
          (is (not (rasta-has-view-data? :products)) "precondition")
          (check-not-runnable (card-source-data model-eid {"aggregation" [["metric" {} metric-eid]]})
                              "Products count"
                              ["PRODUCTS" "CATEGORY"]))))))

(deftest model-in-a-metric-ref-on-a-model-is-refused-test
  (testing "a model on a blocked table, named in a metric ref on a model that the user can run, is refused"
    (mt/with-temp [:model/Card {orders-model-eid :entity_id}   {:name          "Orders model"
                                                                :type          :model
                                                                :dataset_query {:database (mt/id)
                                                                                :type     :query
                                                                                :query    {:source-table (mt/id :orders)}}}
                   :model/Card {products-model-eid :entity_id} {:name          "Products model"
                                                                :type          :model
                                                                :dataset_query {:database (mt/id)
                                                                                :type     :query
                                                                                :query    {:source-table (mt/id :products)}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
        (perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
        (mt/with-test-user :rasta
          (is (not (rasta-has-view-data? :products)) "precondition")
          (check-not-runnable (card-source-data orders-model-eid {"aggregation" [["metric" {} products-model-eid]]})
                              "Products model"
                              ["PRODUCTS" "CATEGORY"]))))))

(deftest metric-on-a-model-and-on-a-later-stage-is-refused-test
  (testing "a metric that runs on the model of one stage but also sits in a stage that reads no card is refused"
    (mt/with-temp [:model/Card {model-eid :entity_id}  {:name          "Venues model"
                                                        :type          :model
                                                        :database_id   (mt/id)
                                                        :table_id      (mt/id :venues)
                                                        :dataset_query (venues-model-dataset-query)}
                   :model/Card {metric-eid :entity_id} {:name          "Venues count"
                                                        :type          :metric
                                                        :dataset_query {:database (mt/id)
                                                                        :type     :query
                                                                        :query    {:source-table (mt/id :venues)
                                                                                   :aggregation  [[:count]]}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (mt/with-test-user :rasta
          (is (not (can-query-table? :venues)) "precondition")
          (check-not-runnable (query-data {"lib/type" "mbql/query"
                                           "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                        "source-card" model-eid
                                                        "aggregation" [["metric" {} metric-eid]]}
                                                       {"lib/type"    "mbql.stage/mbql"
                                                        "aggregation" [["metric" {} metric-eid]]}]})
                              "Venues count"
                              ["PRICE"]))))))

(deftest incompatible-metric-on-a-model-keeps-the-refusal-test
  (testing "a table metric that does not fit the model keeps the refusal, though its in-context check throws"
    (mt/with-temp [:model/Card {model-id :id model-eid :entity_id}   {:name          "Venues model"
                                                                      :type          :model
                                                                      :database_id   (mt/id)
                                                                      :table_id      (mt/id :venues)
                                                                      :dataset_query (venues-model-dataset-query)}
                   :model/Card {metric-id :id metric-eid :entity_id} {:name          "Categories count"
                                                                      :type          :metric
                                                                      :dataset_query {:database (mt/id)
                                                                                      :type     :query
                                                                                      :query    {:source-table (mt/id :categories)
                                                                                                 :aggregation  [[:count]]}}}]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (mt/with-test-user :rasta
          (testing "the query processor's check of the metric on the model throws, and is not a permission refusal"
            (let [mp (lib-be/application-database-metadata-provider (mt/id))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Incompatible metric"
                                    (shared.content-store/card-sources-accessible?
                                     (lib/aggregate (lib/query mp (lib.metadata/card mp model-id))
                                                    (lib.metadata/metric mp metric-id)))))))
          (is (=? {:agent-error? true :error :card-source-not-runnable :status-code 403}
                  (build-error-data (card-source-data model-eid {"aggregation" [["metric" {} metric-eid]]})))))))))
