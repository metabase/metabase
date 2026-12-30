(ns metabase.source-swap.native-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.analytics.prometheus-test :as prometheus-test]
   [metabase.lib.core :as lib]
   [metabase.lib.parameters.parse :as lib.params.parse]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.source-swap.native :as source-swap.native]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.test :as mt]))

(def ^:private metadata-provider-with-cards
  (lib.tu/mock-metadata-provider meta/metadata-provider
                                 {:cards [{:id 1 :name "Card 1" :database-id (meta/id)}
                                          {:id 2 :name "Card 2" :database-id (meta/id)}
                                          {:id 3 :name "Card 3" :database-id (meta/id)}]}))

;;; ----------------------------------------- swap-card-in-native-query (pure) ------------------------------------------

(deftest ^:parallel swap-card-in-native-query-basic-test
  (let [mp metadata-provider-with-cards]
    (testing "Simple card tag replacement"
      (let [query  (-> (lib/native-query mp "SELECT * FROM {{#1}}")
                       (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM {{#2}}"
               (lib/raw-native-query result)))
        (is (=? [{:name "#2", :card-id 2}]
                (lib/template-tags result)))))
    (testing "Multiple card tags, only matching one is replaced"
      (let [query  (-> (lib/native-query mp "SELECT * FROM {{#1}} JOIN {{#3}} ON 1=1")
                       (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}
                                                "#3" {:type :card :card-id 3 :name "#3" :display-name "#3"}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM {{#2}} JOIN {{#3}} ON 1=1"
               (lib/raw-native-query result)))
        (is (=? [{:name "#2", :card-id 2}
                 {:name "#3", :card-id 3}]
                (lib/template-tags result)))))))

(deftest ^:parallel swap-card-in-native-query-with-field-filters-test
  (testing "Card tag with field filter tags present"
    (let [mp     metadata-provider-with-cards
          query  (-> (lib/native-query mp "SELECT * FROM {{#1}} WHERE {{created_at}}")
                     (lib/with-template-tags {"#1"         {:type :card :card-id 1 :name "#1" :display-name "#1"}
                                              "created_at" {:type :dimension :name "created_at" :display-name "Created At" :widget-type :date/single}}))
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (= "SELECT * FROM {{#2}} WHERE {{created_at}}"
             (lib/raw-native-query result)))
      (is (=? [{:name "#2", :card-id 2}
               {:name "created_at"}]
              (lib/template-tags result))))))

(deftest ^:parallel swap-card-in-native-query-with-optional-clauses-test
  (let [mp metadata-provider-with-cards]
    (testing "Card tag with optional clause containing field filter"
      (let [query  (-> (lib/native-query mp "SELECT * FROM {{#1}} [[WHERE {{created_at}}]]")
                       (lib/with-template-tags {"#1"         {:type :card :card-id 1 :name "#1" :display-name "#1"}
                                                "created_at" {:type :dimension :name "created_at" :display-name "Created At" :widget-type :date/single}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM {{#2}} [[WHERE {{created_at}}]]"
               (lib/raw-native-query result)))
        (is (=? [{:name "#2", :card-id 2}
                 {:name "created_at"}]
                (lib/template-tags result)))))
    (testing "Card tag inside optional clause"
      (let [query  (-> (lib/native-query mp "SELECT * FROM foo [[JOIN {{#1}} ON 1=1]]")
                       (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM foo [[JOIN {{#2}} ON 1=1]]"
               (lib/raw-native-query result)))
        (is (=? [{:name "#2", :card-id 2}]
                (lib/template-tags result)))))))

(deftest ^:parallel swap-card-in-native-query-comment-test
  (let [mp metadata-provider-with-cards]
    (testing "Card tag inside a line comment should NOT be replaced"
      (let [query  (-> (lib/native-query mp "SELECT * FROM {{#1}}\n-- old: {{#1}}")
                       (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM {{#2}}\n-- old: {{#1}}"
               (lib/raw-native-query result))
            "The tag in the comment should be left alone")))
    (testing "Card tag inside a block comment should NOT be replaced"
      (let [query  (-> (lib/native-query mp "SELECT * FROM {{#1}} /* see also {{#1}} */")
                       (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}}))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
        (is (= "SELECT * FROM {{#2}} /* see also {{#1}} */"
               (lib/raw-native-query result))
            "The tag in the block comment should be left alone")))))

(deftest ^:parallel swap-card-in-native-query-string-literal-test
  (testing "Card tag inside a SQL string literal is also replaced (parser does not distinguish string literals)"
    (let [mp     metadata-provider-with-cards
          query  (-> (lib/native-query mp "SELECT * FROM {{#1}} WHERE col = '{{#1}}'")
                     (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}}))
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (= "SELECT * FROM {{#2}} WHERE col = '{{#2}}'"
             (lib/raw-native-query result))
          "Both tags are replaced since the parser treats string literal tags as params too"))))

(deftest ^:parallel swap-card-in-native-query-multiple-cards-test
  (testing "Multiple different card tags, replace only the target"
    (let [mp     metadata-provider-with-cards
          query  (-> (lib/native-query mp "SELECT a.* FROM {{#1}} a JOIN {{#3}} b ON a.id = b.id JOIN {{#1}} c ON a.id = c.id")
                     (lib/with-template-tags {"#1" {:type :card :card-id 1 :name "#1" :display-name "#1"}
                                              "#3" {:type :card :card-id 3 :name "#3" :display-name "#3"}}))
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (= "SELECT a.* FROM {{#2}} a JOIN {{#3}} b ON a.id = b.id JOIN {{#2}} c ON a.id = c.id"
             (lib/raw-native-query result)))
      (is (=? [{:name "#2", :card-id 2}
               {:name "#3", :card-id 3}]
              (lib/template-tags result))))))

;;; ------------------------------------------------ Native Query Card Reference Tests ------------------------------------------------
;;; These tests cover card→card replacement specifically in native SQL queries using {{#id}} syntax

(deftest ^:parallel swap-native-card-ref-with-whitespace-test
  (testing "Card reference with whitespace ({{ #1 }}) is replaced correctly"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM {{ #1 }} WHERE x > 1")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "{{#2}}"))
      (is (not (str/includes? (lib/raw-native-query result) "#1"))))))

(deftest ^:parallel swap-native-card-ref-multiple-test
  (testing "Multiple card references to the same card are all replaced"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM {{#1}} a JOIN {{#1}} b ON a.id = b.id")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (= 2 (count (re-seq #"\{\{#2\}\}" (lib/raw-native-query result)))))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

(deftest ^:parallel swap-native-card-ref-in-cte-test
  (testing "Card reference in CTE is replaced correctly"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "WITH base AS {{#1}} SELECT * FROM base WHERE x > 1")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "WITH base AS {{#2}}"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

(deftest ^:parallel swap-native-card-ref-with-alias-test
  (testing "Card reference with alias ({{#1}} AS t) is replaced correctly"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT t.* FROM {{#1}} AS t WHERE t.x > 1")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "{{#2}} AS t"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

(deftest ^:parallel swap-native-card-ref-preserves-other-params-test
  (testing "Other template params are preserved when replacing card reference"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM {{#1}} WHERE status = {{status}} AND total > {{min_total}}")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "{{#2}}"))
      (is (str/includes? (lib/raw-native-query result) "{{status}}"))
      (is (str/includes? (lib/raw-native-query result) "{{min_total}}"))
      (let [tag-names (into #{} (map :name) (lib/template-tags result))]
        (is (contains? tag-names "status"))
        (is (contains? tag-names "min_total"))))))

(deftest ^:parallel swap-native-card-ref-different-cards-test
  (testing "Only the specified card reference is replaced, others are preserved"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM {{#1}} a JOIN {{#3}} b ON a.id = b.id")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "{{#2}}"))
      (is (str/includes? (lib/raw-native-query result) "{{#3}}"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

(deftest ^:parallel swap-native-card-ref-in-subquery-test
  (testing "Card reference in subquery is replaced correctly"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM orders WHERE product_id IN (SELECT id FROM {{#1}})")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "FROM {{#2}}"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

(deftest ^:parallel swap-native-card-ref-in-optional-clause-test
  (testing "Card reference inside optional clause [[...{{#1}}...]] is replaced correctly"
    (let [mp     metadata-provider-with-cards
          query  (lib/native-query mp "SELECT * FROM orders WHERE 1=1 [[AND product_id IN (SELECT id FROM {{#1}})]]\n")
          result (source-swap.native/swap-source-in-native-stages query [:card 1] [:card 2])]
      (is (str/includes? (lib/raw-native-query result) "{{#2}}"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1}}"))))))

;;; ------------------------------------------------ Native Query Table→Table Tests ------------------------------------------------
;;; These tests cover table→table replacement in native SQL queries using sql-tools

(deftest ^:parallel replace-table-in-native-sql-basic-test
  (testing "Basic table rename in native SQL"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (not (str/includes? result "ORDERS "))))))

(deftest ^:parallel replace-table-in-native-sql-with-template-tags-test
  (testing "Table rename preserves template tags"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS WHERE status = {{status}}"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (str/includes? result "{{status}}")))))

(defn- replace-table-by-regenerating
  "Call [[source-swap.native/replace-table-in-native-sql]] with [[sql-tools/swap-tables]] stubbed to refuse."
  [driver sql old-table new-table]
  (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (constantly {:reason "refused" :detail "by the test"})]
    (#'source-swap.native/replace-table-in-native-sql driver sql old-table new-table)))

(deftest ^:parallel replace-table-in-place-keeps-optional-clauses-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "[[optional]] clauses stay as written when the tables are renamed in place"
      (doseq [[sql expected] [["SELECT * FROM orders WHERE 1=1 [[AND category IN ({{cat}})]]"
                               "SELECT * FROM orders_v2 WHERE 1=1 [[AND category IN ({{cat}})]]"]
                              ["SELECT * FROM orders WHERE true [[AND created_at >= ({{start}})]]"
                               "SELECT * FROM orders_v2 WHERE true [[AND created_at >= ({{start}})]]"]]]
        (is (= expected (#'source-swap.native/replace-table-in-native-sql :postgres sql "orders" "orders_v2"))
            sql)))))

(deftest replace-table-by-regenerating-keeps-optional-clauses-on-both-sqlglot-backends-test
  (testing "[[optional]] clauses survive the regenerated rename on both backends (QUE-985)"
    (doseq [[sql expected] [["SELECT * FROM orders WHERE 1=1 [[AND category IN ({{cat}})]]"
                             "SELECT * FROM orders_v2 WHERE 1 = 1 [[ AND category IN ({{cat}}) ]]"]
                            ["SELECT * FROM orders WHERE true [[AND created_at >= ({{start}})]]"
                             "SELECT * FROM orders_v2 WHERE TRUE [[ AND created_at >= ({{start}}) ]]"]]
            backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= expected (replace-table-by-regenerating :postgres sql "orders" "orders_v2"))
            [backend sql])))))

(deftest ^:parallel replace-table-in-native-sql-keeps-sql-as-written-test
  (testing "Only the table names change: optional clauses and formatting stay as written (#83274, #83273)"
    (let [sql      (str "WITH signed_up_users AS (\n"
                        "    SELECT\n"
                        "    DISTINCT users.*\n"
                        "FROM\n"
                        "    users\n"
                        "    JOIN states ON users.state_id = states.id\n"
                        "    WHERE\n"
                        "    users.deactivated_at is null\n"
                        "    AND users.created_at >= '01-01-2023' [[ and {{signed_up_in}}]]\n"
                        "    [[ and {{state}}]]\n"
                        "    [[ and users.cohort = {{cohort}} ]]\n"
                        ")\n"
                        "SELECT count(DISTINCT id) AS count -- users\n"
                        "FROM signed_up_users s")
          expected (-> sql
                       (str/replace "users." "users_with_extras.")
                       (str/replace "    users\n" "    users_with_extras\n"))]
      (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
        (is (= expected
               (#'source-swap.native/replace-table-in-native-sql :postgres sql "users" "users_with_extras")))))))

(deftest ^:parallel replace-table-in-native-sql-regenerates-when-in-place-rename-is-refused-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "A reference that cannot be renamed in place is renamed by regenerating the SQL"
      (let [sql (str "SELECT * FROM (SELECT `ds.orders`.`id` FROM `ds.orders`\n"
                     "[[WHERE `ds.orders`.`id` = {{id}}]]\n"
                     "LIMIT 10) AS `source`")]
        (is (=? {:reason some?}
                (sql-tools/swap-tables :bigquery-cloud-sdk
                                       (:sql (#'source-swap.native/sql->placeholders sql))
                                       {{:schema "ds" :table "orders"} {:schema "ds" :table "orders_v2"}}
                                       {:alias? false})))
        (is (= (str "SELECT * FROM (SELECT `ds.orders_v2`.`id` FROM `ds.orders_v2` "
                    "[[ WHERE `ds.orders_v2`.`id` = {{id}} ]] LIMIT 10) AS `source`")
               (#'source-swap.native/replace-table-in-native-sql
                :bigquery-cloud-sdk sql {:schema "ds" :table "orders"} {:schema "ds" :table "orders_v2"})))))))

(deftest ^:parallel replace-table-in-native-sql-regenerates-when-in-place-rename-throws-test
  (testing "When the in-place rename throws, the SQL is regenerated"
    (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (fn [& _] (throw (ex-info "Parser error" {})))]
      (is (= "SELECT * FROM orders_v2 WHERE 1 = 1 [[ AND orders_v2.status = {{s}} ]]"
             (#'source-swap.native/replace-table-in-native-sql
              :postgres "SELECT * FROM orders WHERE 1=1 [[AND orders.status = {{s}}]]" "orders" "orders_v2"))))))

(defn- metric-value
  "The value of the series of `metric` with `labels` in `system`, or 0 when it has none."
  [system metric labels]
  (or (mt/metric-value system metric labels) 0))

;; Not ^:parallel: `with-prometheus-system!` redefs a process-global var.
(deftest replace-table-in-native-sql-in-place-metrics-test
  (testing "A table swap renamed in place counts one replacement and no failures"
    (mt/with-prometheus-system! [_ system]
      (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
        (#'source-swap.native/replace-table-in-native-sql :postgres "SELECT * FROM orders" "orders" "orders_v2"))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/native-table-replacements
                                                   {:driver :postgres})))
      (is (prometheus-test/approx= 1 (prometheus-test/counter-total system :metabase-source-swap/native-table-replacements)))
      (is (prometheus-test/approx= 0 (prometheus-test/counter-total system :metabase-source-swap/in-place-rename-failures)))
      (is (prometheus-test/approx= 0 (prometheus-test/counter-total system :metabase-source-swap/regenerating-rename-failures))))))

(deftest replace-table-in-native-sql-in-place-refused-metrics-test
  (testing "A refused in-place rename is counted by driver and reason"
    (mt/with-prometheus-system! [_ system]
      (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
        (#'source-swap.native/replace-table-in-native-sql
         :bigquery-cloud-sdk "SELECT * FROM (SELECT `ds.orders`.`id` FROM `ds.orders`) AS `source`"
         {:schema "ds" :table "orders"} {:schema "ds" :table "orders_v2"}))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/native-table-replacements
                                                   {:driver :bigquery-cloud-sdk})))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/in-place-rename-failures
                                                   {:driver :bigquery-cloud-sdk :reason "reference-not-located"})))
      (is (prometheus-test/approx= 1 (prometheus-test/counter-total system :metabase-source-swap/in-place-rename-failures)))
      (is (prometheus-test/approx= 0 (prometheus-test/counter-total system :metabase-source-swap/regenerating-rename-failures))))))

(deftest replace-table-in-native-sql-in-place-throws-metrics-test
  (testing "An in-place rename that throws is counted with reason exception"
    (mt/with-prometheus-system! [_ system]
      (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (fn [& _] (throw (ex-info "Parser error" {})))]
        (#'source-swap.native/replace-table-in-native-sql :postgres "SELECT * FROM orders" "orders" "orders_v2"))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/native-table-replacements
                                                   {:driver :postgres})))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/in-place-rename-failures
                                                   {:driver :postgres :reason "exception"})))
      (is (prometheus-test/approx= 1 (prometheus-test/counter-total system :metabase-source-swap/in-place-rename-failures)))
      (is (prometheus-test/approx= 0 (prometheus-test/counter-total system :metabase-source-swap/regenerating-rename-failures))))))

(deftest replace-table-in-native-sql-regenerating-fails-metrics-test
  (testing "A failed rename by regenerating the SQL is counted and rethrown"
    (mt/with-prometheus-system! [_ system]
      (mt/with-dynamic-fn-redefs [sql-tools/swap-tables   (constantly {:reason "ambiguous-table-name" :detail "orders"})
                                  sql-tools/replace-names (fn [& _] (throw (ex-info "Parser error" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Parser error$"
                              (#'source-swap.native/replace-table-in-native-sql
                               :postgres "SELECT * FROM orders" "orders" "orders_v2"))))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/native-table-replacements
                                                   {:driver :postgres})))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/in-place-rename-failures
                                                   {:driver :postgres :reason "ambiguous-table-name"})))
      (is (prometheus-test/approx= 1 (metric-value system :metabase-source-swap/regenerating-rename-failures
                                                   {:driver :postgres})))
      (is (prometheus-test/approx= 1 (prometheus-test/counter-total system :metabase-source-swap/regenerating-rename-failures))))))

(deftest ^:parallel replace-table-in-native-sql-with-optional-clause-test
  (testing "Table rename works with optional clauses"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS WHERE 1=1 [[AND status = {{status}}]]"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (str/includes? result "[["))
      (is (str/includes? result "]]"))
      (is (str/includes? result "{{status}}")))))

(deftest ^:parallel replace-table-in-native-sql-table-in-optional-test
  (testing "Table inside optional clause is renamed"
    ;; Note: [[...]] must contain at least one {{param}} per Metabase parser rules
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS WHERE 1=1 [[AND product_id IN (SELECT id FROM PRODUCTS WHERE cat = {{cat}})]]"
                                                                   "PRODUCTS" "NEW_PRODUCTS")]
      (is (str/includes? result "NEW_PRODUCTS"))
      (is (not (str/includes? result "FROM PRODUCTS"))))))

(deftest ^:parallel replace-table-in-native-sql-with-join-test
  (testing "Table rename in JOIN"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS o JOIN PRODUCTS p ON o.product_id = p.id"
                                                                   "PRODUCTS" "NEW_PRODUCTS")]
      (is (str/includes? result "NEW_PRODUCTS"))
      (is (str/includes? result "ORDERS")))))

(deftest ^:parallel replace-table-in-native-sql-with-cte-test
  (testing "Table inside CTE is renamed"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "WITH recent AS (SELECT * FROM ORDERS WHERE created > '2024-01-01') SELECT * FROM recent"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (str/includes? result "recent")))))

(deftest ^:parallel replace-table-in-native-sql-multiple-tags-test
  (testing "Table rename with multiple template tags"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS WHERE status = {{status}} AND total > {{min_total}}"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (str/includes? result "{{status}}"))
      (is (str/includes? result "{{min_total}}")))))

(deftest ^:parallel replace-table-in-native-sql-nested-optionals-test
  (testing "Table rename with nested optional clauses"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS WHERE 1=1 [[AND total > {{min}} [[AND status = {{status}}]]]]"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      (is (str/includes? result "[["))
      (is (str/includes? result "{{min}}"))
      (is (str/includes? result "{{status}}")))))

(deftest ^:parallel replace-table-in-native-sql-comment-with-bracket-markers-test
  (testing "SQL comments containing bracket markers are not modified"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM\n-- /*]]*/ \nORDERS LIMIT 5"
                                                                   "ORDERS" "NEW_ORDERS")]
      (is (str/includes? result "NEW_ORDERS"))
      ;; sqlglot regenerates comments rather than preserving their source text, and versions differ on how they
      ;; escape a comment-terminator-like sequence inside comment content (sqlglot >=30.17 inserts spaces, e.g.
      ;; "/*]]*/" -> "/* / *]]* / */", to keep the regenerated SQL valid). A plain substring check for "]]" would
      ;; pass even if the marker leaked out of the comment into live SQL, so this checks it's still bracketed by
      ;; some /* ... */ span instead.
      (is (re-find #"(?s)/\*.*?\]\].*?\*/" result)
          "Bracket marker should stay inside a comment, not leak into executable SQL"))))

;;; ------------------------------------------------ Schema-Qualified Native SQL Tests ------------------------------------------------

(deftest ^:parallel replace-table-in-native-sql-schema-qualified-test
  (testing "Schema-qualified table reference is matched and renamed"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM PUBLIC.ORDERS"
                                                                   {:schema "PUBLIC" :table "ORDERS"}
                                                                   {:schema "PUBLIC" :table "NEW_ORDERS"})]
      (is (str/includes? result "NEW_ORDERS"))
      (is (not (str/includes? result "ORDERS ")))))
  (testing "Cross-schema rename: PUBLIC.ORDERS → ANALYTICS.NEW_ORDERS"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM PUBLIC.ORDERS"
                                                                   {:schema "PUBLIC" :table "ORDERS"}
                                                                   {:schema "ANALYTICS" :table "NEW_ORDERS"})]
      (is (str/includes? result "ANALYTICS"))
      (is (str/includes? result "NEW_ORDERS"))
      (is (not (str/includes? result "PUBLIC")))))
  (testing "Unqualified SQL still matches when old-table has schema"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS"
                                                                   {:schema "PUBLIC" :table "ORDERS"}
                                                                   {:schema "PUBLIC" :table "NEW_ORDERS"})]
      (is (str/includes? result "NEW_ORDERS"))))
  (testing "Schema-qualified table→card clears the schema (no PUBLIC.{{#card}} in output)"
    ;; Just a plain string — replace-table-in-native-sql infers schema clearing
    ;; because old-table has a schema and new-table doesn't
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM PUBLIC.ORDERS"
                                                                   {:schema "PUBLIC" :table "ORDERS"}
                                                                   "{{#123-my-card}}")]
      (is (str/includes? result "{{#123-my-card}}"))
      (is (not (str/includes? result "PUBLIC.{{"))
          "Schema must be cleared, not left as PUBLIC.{{#card}}")
      (is (not (str/includes? result "PUBLIC")))))
  (testing "Card reference must not be quoted in SQL output"
    (let [result (#'source-swap.native/replace-table-in-native-sql :h2
                                                                   "SELECT * FROM ORDERS"
                                                                   {:table "ORDERS"}
                                                                   "{{#123-my-card}}")]
      (is (= "SELECT * FROM {{#123-my-card}} AS ORDERS" result)
          "Card reference should not be wrapped in double quotes"))))

;;; ------------------------------------------------ table→table for native queries ------------------------------------------------

(deftest ^:parallel replace-table-in-native-query-test
  (testing "table→table: SQL table reference is updated"
    (let [query  (lib/native-query meta/metadata-provider "SELECT * FROM PRODUCTS")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:table (meta/id :orders)])]
      (is (str/includes? (lib/raw-native-query result) "ORDERS"))
      (is (not (str/includes? (lib/raw-native-query result) "PRODUCTS"))))))

(deftest ^:parallel replace-table-in-native-query-test-2
  (testing "table→table: template tags are preserved"
    (let [query  (lib/native-query meta/metadata-provider "SELECT * FROM PRODUCTS WHERE category = {{category}}")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:table (meta/id :orders)])]
      (is (str/includes? (lib/raw-native-query result) "ORDERS"))
      (is (not (str/includes? (lib/raw-native-query result) "PRODUCTS")))
      (is (str/includes? (lib/raw-native-query result) "{{category}}")))))

(deftest ^:parallel replace-table-in-native-query-test-3
  (testing "table→table: only the target table is renamed in a JOIN"
    (let [query  (lib/native-query meta/metadata-provider "SELECT o.*, p.title FROM ORDERS o JOIN PRODUCTS p ON o.product_id = p.id")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :orders)]
                                                                  [:table (meta/id :reviews)])]
      (is (str/includes? (lib/raw-native-query result) "REVIEWS"))
      (is (str/includes? (lib/raw-native-query result) "PRODUCTS"))
      (is (not (str/includes? (lib/raw-native-query result) "ORDERS"))))))

(deftest ^:parallel replace-table-in-native-query-test-4
  (testing "table→table: schema-qualified SQL reference is replaced"
    (let [query  (lib/native-query meta/metadata-provider "SELECT * FROM PUBLIC.PRODUCTS")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:table (meta/id :orders)])]
      (is (str/includes? (lib/raw-native-query result) "ORDERS"))
      (is (not (str/includes? (lib/raw-native-query result) "PRODUCTS"))))))

;;; ------------------------------------------------ table→card for native queries ------------------------------------------------

(deftest ^:parallel replace-table-with-card-in-native-test
  (testing "table→card: SQL gets card template tag"
    (let [query  (lib/native-query metadata-provider-with-cards "SELECT * FROM PRODUCTS")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:card 1])]
      (is (= "SELECT * FROM {{#1-card-1}} AS PRODUCTS" (lib/raw-native-query result)))
      (is (=? [{:name "#1-card-1", :card-id 1}]
              (lib/template-tags result))))))

(deftest ^:parallel replace-table-with-card-in-native-test-2
  (testing "table→card: existing template tags are preserved"
    (let [query  (lib/native-query metadata-provider-with-cards "SELECT * FROM PRODUCTS WHERE category = {{category}}")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:card 1])]
      (is (str/includes? (lib/raw-native-query result) "{{#1-card-1}}"))
      (is (str/includes? (lib/raw-native-query result) "{{category}}"))
      (is (=? [{:name "category"}
               {:name "#1-card-1", :card-id 1}]
              (lib/template-tags result))))))

(deftest ^:parallel replace-table-with-card-in-native-test-3
  (testing "table→card: schema-qualified SQL gets card ref without schema prefix"
    (let [query  (lib/native-query metadata-provider-with-cards "SELECT * FROM PUBLIC.PRODUCTS")
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:table (meta/id :products)]
                                                                  [:card 1])]
      (is (= "SELECT * FROM {{#1-card-1}} AS PRODUCTS" (lib/raw-native-query result))))))

;;; ------------------------------------------------ card→table for native queries ------------------------------------------------

(deftest ^:parallel replace-card-with-table-in-native-subquery-test
  (doseq [sql-template ["SELECT * FROM %s"
                        "SELECT target.* FROM %s AS target"
                        "SELECT * FROM {{#3}} AS source JOIN %s AS target ON source.ID = target.ID"
                        "WITH source AS %s SELECT * FROM source"
                        "SELECT * FROM {{#3}} [[JOIN %s AS target ON target.ID = {{id}}]]"]]
    (testing sql-template
      (let [query (lib/native-query metadata-provider-with-cards (format sql-template "{{#1-card-1}}"))
            result (source-swap.native/swap-source-in-native-stages query [:card 1] [:table (meta/id :orders)])]
        (is (= (format sql-template "(SELECT * FROM \"PUBLIC\".\"ORDERS\")")
               (lib/raw-native-query result)))))))

(deftest ^:parallel replace-card-with-table-in-native-test
  (testing "card→table: card ref becomes a subquery"
    (let [query  (-> (lib/native-query meta/metadata-provider "SELECT * FROM {{#1-card-1}}")
                     (lib/with-template-tags {"#1-card-1" {:type :card :card-id 1 :name "#1-card-1" :display-name "#1-card-1"}}))
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:card 1]
                                                                  [:table (meta/id :orders)])]
      (is (str/includes? (lib/raw-native-query result) "ORDERS"))
      (is (not (str/includes? (lib/raw-native-query result) "{{#1")))
      (is (empty? (filter #(= (:card-id %) 1) (vals (lib/template-tags result))))))))

(deftest ^:parallel replace-card-with-table-in-native-test-2
  (testing "card→table: other template tags are preserved"
    (let [query  (-> (lib/native-query meta/metadata-provider "SELECT * FROM {{#1-card-1}} WHERE status = {{status}}")
                     (lib/with-template-tags {"#1-card-1" {:type :card :card-id 1 :name "#1-card-1" :display-name "#1-card-1"}}))
          result (source-swap.native/swap-source-in-native-stages query
                                                                  [:card 1]
                                                                  [:table (meta/id :orders)])]
      (is (str/includes? (lib/raw-native-query result) "ORDERS"))
      (is (str/includes? (lib/raw-native-query result) "{{status}}"))
      (is (=? [{:name "status", :type :text, :card-id (symbol "nil #_\"key is not present.\"")}]
              (lib/template-tags result))))))

;;; ------------------------------------------------ Table Tag Tests ------------------------------------------------

(deftest ^:parallel swap-table-to-table-with-table-tag-test
  (testing "swap-source table → table: {{table}} tag's :table-id is updated"
    (let [query  (-> (lib/native-query meta/metadata-provider "SELECT * FROM {{my_table}}")
                     (lib/with-template-tags {"my_table" {:type :table :table-id 1 :name "my_table" :display-name "My Table"}}))
          result (#'source-swap.native/update-table-tags-for-table-swap
                  (lib/template-tags query)
                  1 2)]
      (is (=? [{:name "my_table", :table-id 2}]
              result)))))

(deftest ^:parallel swap-table-to-card-with-table-tag-test
  (testing "swap-source table → card: {{my_table}} becomes {{#card-id-slug}}"
    (let [sql "SELECT * FROM {{my_table}}"
          tags [{:type :table :table-id 1 :name "my_table" :display-name "My Table"}]
          {:keys [sql template-tags]} (#'source-swap.native/update-table-tags-for-card-swap sql tags 1 2 "New Card")]
      ;; SQL should have card reference
      (is (str/includes? sql "{{#2-new-card}}"))
      (is (not (str/includes? sql "{{my_table}}")))
      ;; Template tag should be :type :card now; old table tag should be gone
      (is (=? [{:name "#2-new-card", :type :card, :card-id 2}]
              template-tags)))))

(deftest ^:parallel swap-table-to-card-preserves-required-flag-test
  (testing "swap-source table → card: :required flag is preserved"
    (let [sql  "SELECT * FROM {{my_table}}"
          tags [{:type         :table
                 :table-id     1
                 :name         "my_table"
                 :display-name "My Table"
                 :required     true
                 :default      "fallback"}]]
      ;; :required and :default should be preserved
      (is (=? [{:name "#2-new-card", :required true, :default "fallback"}]
              (:template-tags (#'source-swap.native/update-table-tags-for-card-swap sql tags 1 2 "New Card")))))))

;;; ------------------------------------------------ Dimension Tag Tests ------------------------------------------------

(deftest ^:parallel update-dimension-tags-test
  (testing "dimension tag field ref is remapped to new table's field"
    (let [query  (lib/native-query meta/metadata-provider "SELECT 1")
          tags   [{:type         :dimension
                   :name         "filter"
                   :display-name "Filter"
                   :widget-type  :number/=
                   :field-id     (meta/id :products :id)}]
          result (#'source-swap.native/update-dimension-tags query tags (meta/id :products) (meta/id :orders))]
      (is (=? [{:name "filter", :field-id (meta/id :orders :id)}]
              result)))))

(deftest ^:parallel update-dimension-tags-no-match-test
  (testing "dimension tag left unchanged when no matching field on new table"
    (let [query     (lib/native-query meta/metadata-provider "SELECT 1")
          field-id  (meta/id :products :ean)
          tags      [{:type         :dimension
                      :name         "filter"
                      :display-name "Filter"
                      :widget-type  :number/=
                      :field-id     field-id}]
          ;; Orders table doesn't have an EAN field
          result    (#'source-swap.native/update-dimension-tags query tags (meta/id :products) (meta/id :orders))]
      ;; Should be unchanged since no matching field
      (is (=? [{:name "filter", :field-id field-id}]
              result)))))

(deftest replace-table-renames-column-qualifiers-test
  (testing "columns qualified with replaced table name follow rename"
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (let [result (#'source-swap.native/replace-table-in-native-sql
                      :postgres
                      "SELECT DISTINCT users.* FROM users JOIN states ON users.state_id = states.id WHERE users.created_at >= '01-01-2023' [[ and users.cohort = {{cohort}} ]]"
                      {:table "users" :schema "public"}
                      {:table "users_with_extras" :schema "public"})]
          (is (not (re-find #"(?<![_.\w])users\." result)) backend)
          (is (str/includes? result "users_with_extras.state_id") backend)
          (is (str/includes? result "users_with_extras.cohort") backend))))))

(deftest ^:parallel replace-table-leaves-sql-without-a-reference-to-the-table-as-written-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "SQL in which no reference to the old table is found is not regenerated"
      (let [sql "SELECT *\nFROM {{my_table}}\nWHERE 1=1 [[AND a = {{a}}]]\n[[AND b = {{b}}]]"]
        (is (= sql (#'source-swap.native/replace-table-in-native-sql :postgres sql "orders" "t2")))))))

(deftest ^:parallel replace-table-renames-qualifiers-of-oracle-partitioned-table-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "On Oracle, the qualifiers of a table read with a PARTITION or SUBPARTITION clause are renamed in place"
      (doseq [clause ["PARTITION" "SUBPARTITION"]]
        (is (= (str "SELECT T2.id FROM T2 " clause " (p1) WHERE T2.status = 'x' [[AND T2.total > {{t}}]]")
               (#'source-swap.native/replace-table-in-native-sql
                :oracle
                (str "SELECT orders.id FROM orders " clause " (p1) "
                     "WHERE orders.status = 'x' [[AND orders.total > {{t}}]]")
                "ORDERS"
                "T2"))
            clause)))))

(deftest ^:parallel replace-table-keeps-double-quoted-text-ending-in-braces-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "Double-quoted text ending in }} stays as written"
      (is (= "SELECT id FROM t2 WHERE name = \"a}}\" OR name = \"b\""
             (#'source-swap.native/replace-table-in-native-sql
              :mysql "SELECT id FROM orders WHERE name = \"a}}\" OR name = \"b\"" "orders" "t2"))))))

(deftest ^:parallel replace-table-keeps-optional-clause-end-after-bracketed-name-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "A bracket-quoted new name at the end of an optional clause stays inside the clause"
      (doseq [[sql last-text] [["SELECT id FROM x WHERE 1=1 [[AND {{v}} = 1 UNION ALL SELECT id FROM orders]]"
                                #(str/ends-with? (str/trimr %) "dbo.[Orders V2]")]
                               ["SELECT id FROM x WHERE 1=1 [[AND {{v}} = 1 AND id IN (SELECT id FROM orders) ]]"
                                #(str/ends-with? (str/trimr %) "dbo.[Orders V2])")]]]
        (is (=? ["SELECT id FROM x WHERE 1=1 " {:args ["AND " {:k "v"} last-text]}]
                (lib.params.parse/parse
                 (#'source-swap.native/replace-table-in-native-sql
                  :sqlserver sql {:schema "dbo" :table "orders"} {:schema "dbo" :table "Orders V2"})))
            sql)))))

(deftest ^:parallel replace-table-with-card-leaves-card-reference-unquoted-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "A table-to-card swap writes the card reference without the dialect's identifier quotes"
      (doseq [driver [:postgres :mysql :bigquery-cloud-sdk :sqlserver :sparksql]]
        (is (=? ["SELECT id FROM " {:k "#1-foo"} " AS orders WHERE id < 3"]
                (lib.params.parse/parse
                 (#'source-swap.native/replace-table-in-native-sql
                  driver "SELECT id FROM orders WHERE id < 3" "orders" "{{#1-foo}}")))
            driver)))))

(deftest ^:parallel replace-table-with-card-keeps-column-qualifiers-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "A table-to-card swap aliases the card reference so column qualifiers naming the table still resolve"
      (doseq [[driver sql expected]
              [[:postgres "SELECT orders.id FROM orders" "SELECT orders.id FROM {{#1-foo}} AS orders"]
               [:postgres "SELECT public.orders.id FROM public.orders" "SELECT orders.id FROM {{#1-foo}} AS orders"]
               [:mysql "SELECT orders.id FROM orders" "SELECT orders.id FROM {{#1-foo}} AS orders"]
               [:oracle "SELECT orders.id FROM orders" "SELECT orders.id FROM {{#1-foo}} orders"]
               [:postgres "SELECT o.id FROM orders o" "SELECT o.id FROM {{#1-foo}} o"]]]
        (is (= expected
               (#'source-swap.native/replace-table-in-native-sql
                driver sql (cond-> {:table "orders"} (str/includes? sql "public.") (assoc :schema "public"))
                "{{#1-foo}}"))
            [driver sql])))))

(deftest replace-table-with-card-by-regenerating-leaves-card-reference-unquoted-test
  (binding [sql-tools.settings/*parser-backend-override* (sql-tools/sqlglot-backend)]
    (testing "A regenerated table-to-card swap writes the card reference without the dialect's identifier quotes"
      (doseq [driver [:postgres :mysql :bigquery-cloud-sdk :sqlserver :sparksql]]
        (is (=? ["SELECT id FROM " {:k "#1-foo"} " WHERE id < 3"]
                (lib.params.parse/parse
                 (replace-table-by-regenerating driver "SELECT id FROM orders WHERE id < 3" "orders" "{{#1-foo}}")))
            driver)))))
