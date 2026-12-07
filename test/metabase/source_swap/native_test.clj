(ns metabase.source-swap.native-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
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

(defn- rename-in-place
  "The rename as it runs: in place when `sql-tools/swap-tables` can do it."
  [driver sql old new]
  (#'source-swap.native/replace-table-in-native-sql driver sql old new))

(defn- rename-regenerated
  "The rename with `sql-tools/swap-tables` refusing, so the SQL is regenerated."
  [driver sql old new]
  (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (constantly nil)]
    (#'source-swap.native/replace-table-in-native-sql driver sql old new)))

(defn- renames
  "The rename in place and regenerated, each as the SQL or the refusal message."
  [driver sql old new]
  (let [run #(try (% driver sql old new) (catch clojure.lang.ExceptionInfo e (ex-message e)))]
    {:in-place (run rename-in-place) :regenerated (run rename-regenerated)}))

(def ^:private unplaceable "Cannot keep the optional clauses of this SQL in place.")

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

(deftest replace-table-keeps-optional-clauses-on-both-sqlglot-backends-test
  (testing "the comment markers that hold [[optional]] clauses survive the rename on both backends (QUE-985)"
    (doseq [[sql in-place regenerated] [["SELECT * FROM orders WHERE 1=1 [[AND category IN ({{cat}})]]"
                                         "SELECT * FROM orders_v2 WHERE 1=1 [[AND category IN ({{cat}})]]"
                                         "SELECT * FROM orders_v2 WHERE 1 = 1 [[ AND category IN ({{cat}}) ]]"]
                                        ["SELECT * FROM orders WHERE true [[AND created_at >= ({{start}})]]"
                                         "SELECT * FROM orders_v2 WHERE true [[AND created_at >= ({{start}})]]"
                                         "SELECT * FROM orders_v2 WHERE TRUE [[ AND created_at >= ({{start}}) ]]"]]
            backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= {:in-place in-place :regenerated regenerated} (renames :postgres sql "orders" "orders_v2"))
            [backend sql])))))

(deftest ^:parallel replace-table-falls-back-when-in-place-rename-throws-test
  (testing "When the in-place swap throws, the rename falls back to regenerating the SQL"
    (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (fn [& _] (throw (ex-info "Parser error" {})))]
      (is (= "SELECT * FROM orders_v2 WHERE 1 = 1 [[ AND orders_v2.status = {{s}} ]]"
             (rename-in-place :postgres "SELECT * FROM orders WHERE 1=1 [[AND orders.status = {{s}}]]"
                              "orders" "orders_v2"))))))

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

(deftest ^:parallel replace-table-in-native-sql-optional-clause-on-own-line-test
  (testing "An optional clause on its own line keeps its AND inside the brackets"
    (let [result (#'source-swap.native/replace-table-in-native-sql
                  :postgres
                  (str "SELECT * FROM users\n"
                       "WHERE users.deactivated_at IS NULL\n"
                       "  AND users.created_at >= '2023-01-01' [[ AND {{signed_up_in}} ]]\n"
                       "  [[ AND {{state}} ]]\n"
                       "  [[ AND users.cohort = {{cohort}} ]]")
                  "users" "users_with_extras")]
      (is (str/includes? result "users_with_extras"))
      (is (not (re-find #"(?i)AND\s*\[\[" result))
          "No AND should be moved in front of an optional clause")
      (is (re-find #"(?i)\[\[\s*AND \{\{signed_up_in\}\}\s*\]\]" result))
      (is (re-find #"(?i)\[\[\s*AND \{\{state\}\}\s*\]\]" result))
      (is (re-find #"(?i)\[\[\s*AND users_with_extras\.cohort = \{\{cohort\}\}\s*\]\]" result)))))

(deftest ^:parallel replace-table-in-native-sql-optional-clause-after-line-comment-test
  (testing "An optional clause after a line ending in a comment keeps the clause out of the comment"
    (let [result (#'source-swap.native/replace-table-in-native-sql
                  :postgres
                  "SELECT * FROM users WHERE users.id > 0 -- note\n  [[ AND users.cohort = {{cohort}} ]]"
                  "users" "users_with_extras")]
      (is (str/includes? result "users_with_extras"))
      (is (str/includes? result "{{cohort}}"))
      (is (not (re-find #"(?s)/\*[^*]*\{\{cohort\}\}" result))
          "The parameter must stay outside any comment"))))

(deftest ^:parallel replace-table-in-native-sql-optional-clause-after-keyword-test
  (testing "A clause that leads with its operand and ends with its operator keeps both inside the brackets"
    (is (= {:in-place    "SELECT * FROM users_with_extras\nWHERE\n[[ {{x}} AND ]] users_with_extras.id > 0"
            :regenerated "SELECT * FROM users_with_extras WHERE [[ {{x}} AND ]] users_with_extras.id > 0"}
           (renames :postgres "SELECT * FROM users\nWHERE\n[[ {{x}} AND ]] users.id > 0" "users" "users_with_extras")))
    (is (= {:in-place    "SELECT * FROM users_with_extras\nWHERE (\n  [[ users_with_extras.a = {{a}} OR ]]\n  users_with_extras.b = 1\n)"
            :regenerated "SELECT * FROM users_with_extras WHERE ([[ users_with_extras.a = {{a}} OR ]] users_with_extras.b = 1)"}
           (renames :postgres "SELECT * FROM users\nWHERE (\n  [[ users.a = {{a}} OR ]]\n  users.b = 1\n)"
                    "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-select-item-test
  (testing "An optional SELECT item keeps its comma inside the brackets"
    (is (= {:in-place    "SELECT\n  [[ {{extra}}, ]]\n  users_with_extras.id\nFROM users_with_extras"
            :regenerated "SELECT [[ {{extra}} , ]] users_with_extras.id FROM users_with_extras"}
           (renames :postgres "SELECT\n  [[ {{extra}}, ]]\n  users.id\nFROM users" "users" "users_with_extras")))
    (is (= {:in-place    "SELECT users_with_extras.id\n  [[ , {{extra}} ]]\nFROM users_with_extras"
            :regenerated "SELECT users_with_extras.id [[, {{extra}} ]] FROM users_with_extras"}
           (renames :postgres "SELECT users.id\n  [[ , {{extra}} ]]\nFROM users" "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-keyword-clause-test
  (testing "An optional LIMIT on its own line stays inside the brackets"
    (is (= {:in-place    "SELECT * FROM users_with_extras\nORDER BY users_with_extras.id\n[[ LIMIT {{n}} ]]"
            :regenerated "SELECT * FROM users_with_extras ORDER BY users_with_extras.id [[ LIMIT {{n}} ]]"}
           (renames :postgres "SELECT * FROM users\nORDER BY users.id\n[[ LIMIT {{n}} ]]" "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-clause-closed-on-own-line-test
  (testing "An optional clause closed on a later line, after a comment, ends before the next AND"
    (is (= {:in-place    (str "SELECT * FROM users_with_extras\nWHERE users_with_extras.a = 1\n"
                              "  [[ AND users_with_extras.b = {{b}} -- by b\n  ]]\n  AND users_with_extras.c = 3")
            :regenerated (str "SELECT * FROM users_with_extras WHERE users_with_extras.a = 1 "
                              "[[ AND users_with_extras.b = {{b}} ]] /* by b */ AND users_with_extras.c = 3")}
           (renames :postgres "SELECT * FROM users\nWHERE users.a = 1\n  [[ AND users.b = {{b}} -- by b\n  ]]\n  AND users.c = 3"
                    "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-clause-nested-test
  (testing "Nested optional clauses on their own lines each keep their AND"
    (is (= {:in-place    "SELECT * FROM users_with_extras WHERE 1=1\n  [[ AND users_with_extras.a > {{a}}\n     [[ AND users_with_extras.b = {{b}} ]] ]]"
            :regenerated "SELECT * FROM users_with_extras WHERE 1 = 1 [[ AND users_with_extras.a > {{a}} [[ AND users_with_extras.b = {{b}} ]] ]]"}
           (renames :postgres "SELECT * FROM users WHERE 1=1\n  [[ AND users.a > {{a}}\n     [[ AND users.b = {{b}} ]] ]]"
                    "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-default-value-test
  (testing "An optional clause that comments out a default value is renamed in place, and refused regenerated"
    (is (= {:in-place    "SELECT * FROM users_with_extras\nWHERE users_with_extras.plan = [[ {{plan}} --]] 'free'"
            :regenerated unplaceable}
           (renames :postgres "SELECT * FROM users\nWHERE users.plan = [[ {{plan}} --]] 'free'" "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-unplaceable-optional-clause-test
  (testing "An optional clause the generator would move a bracket of is refused instead of regenerated wrongly"
    (is (= {:in-place    "SELECT * FROM users_with_extras\nWHERE\n  [[ lower(users_with_extras.plan) = {{plan}} AND ]]\n  users_with_extras.id > 0"
            :regenerated unplaceable}
           (renames :postgres "SELECT * FROM users\nWHERE\n  [[ lower(users.plan) = {{plan}} AND ]]\n  users.id > 0"
                    "users" "users_with_extras")))))

(deftest ^:parallel replace-table-in-native-sql-optional-where-after-quoted-path-test
  (testing "An optional WHERE after a BigQuery quoted path keeps its opening bracket"
    (is (= "SELECT * FROM `ds.orders_v2` [[ WHERE `ds.orders_v2`.`id` = {{id}} ]]"
           (#'source-swap.native/replace-table-in-native-sql
            :bigquery-cloud-sdk "SELECT * FROM `ds.orders`\n[[WHERE `ds.orders`.id = {{id}}]]"
            {:schema "ds" :table "orders"} {:schema "ds" :table "orders_v2"})))))

(deftest ^:parallel replace-table-in-native-sql-optional-join-after-using-test
  (testing "An optional JOIN after a JOIN ... USING leaves the earlier join outside the brackets"
    (is (= {:in-place    "SELECT * FROM orders_v2 JOIN people USING (id)\n[[JOIN items ON items.order_id = orders_v2.id AND {{f}}]]"
            :regenerated "SELECT * FROM orders_v2 JOIN people USING (id) [[ JOIN items ON items.order_id = orders_v2.id AND {{f}} ]]"}
           (renames :postgres "SELECT * FROM orders JOIN people USING (id)\n[[JOIN items ON items.order_id = orders.id AND {{f}}]]"
                    "orders" "orders_v2")))))

(deftest ^:parallel replace-table-in-native-sql-optional-join-in-parens-test
  (testing "An optional JOIN inside a parenthesised join keeps both brackets inside the parentheses"
    (is (= {:in-place    "SELECT * FROM (orders_v2 [[JOIN people ON people.id = orders_v2.user_id AND {{f}}]])"
            :regenerated "SELECT * FROM (orders_v2 [[ JOIN people ON people.id = orders_v2.user_id AND {{f}} ]])"}
           (renames :postgres "SELECT * FROM (orders [[JOIN people ON people.id = orders.user_id AND {{f}}]])"
                    "orders" "orders_v2")))))

(deftest ^:parallel replace-table-in-native-sql-optional-group-by-after-typed-literal-test
  (testing "An optional GROUP BY after a typed literal stays out of the literal's CAST"
    (is (= {:in-place    "SELECT orders_v2.id FROM orders_v2 WHERE orders_v2.created_at > timestamp '2020-01-01'\n[[GROUP BY orders_v2.id, {{g}}]]"
            :regenerated "SELECT orders_v2.id FROM orders_v2 WHERE orders_v2.created_at > CAST('2020-01-01' AS TIMESTAMP) [[ GROUP BY orders_v2.id, {{g}} ]]"}
           (renames :postgres "SELECT orders.id FROM orders WHERE orders.created_at > timestamp '2020-01-01'\n[[GROUP BY orders.id, {{g}}]]"
                    "orders" "orders_v2")))))

(deftest ^:parallel replace-table-in-native-sql-optional-having-test
  (testing "An optional HAVING keeps its opening bracket before the keyword"
    (is (= {:in-place    "SELECT orders_v2.user_id, count(*) FROM orders_v2 GROUP BY 1\n[[HAVING count(*) > {{n}}]]"
            :regenerated "SELECT orders_v2.user_id, COUNT(*) FROM orders_v2 GROUP BY 1 [[ HAVING COUNT(*) > {{n}} ]]"}
           (renames :postgres "SELECT orders.user_id, count(*) FROM orders GROUP BY 1\n[[HAVING count(*) > {{n}}]]"
                    "orders" "orders_v2")))))

(deftest ^:parallel replace-table-in-native-sql-optional-clause-without-parameter-refused-test
  (testing "A rewrite that leaves an optional clause without its parameter is refused"
    (is (= {:in-place "SELECT * FROM orders_v2\n[[LIMIT {{n}}, 10]]" :regenerated unplaceable}
           (renames :mysql "SELECT * FROM orders\n[[LIMIT {{n}}, 10]]" "orders" "orders_v2")))))

(deftest replace-table-in-native-sql-repeated-marker-refused-test
  (testing "A regeneration that prints an end marker twice is refused"
    (binding [sql-tools.settings/*parser-backend-override* :sqlglot]
      (is (= {:in-place    "SELECT (SELECT TOP 5 a, b FROM t_v2 [[ORDER BY b DESC, {{c0}}]] FOR JSON PATH) AS j FROM x"
              :regenerated unplaceable}
             (renames :sqlserver "SELECT (SELECT TOP 5 a, b FROM t [[ORDER BY b DESC, {{c0}}]] FOR JSON PATH) AS j FROM x"
                      "t" "t_v2"))))))

(deftest replace-table-in-native-sql-parameter-moved-into-literal-refused-test
  (testing "A rewrite that moves a parameter into a string literal is refused"
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= {:in-place    "SELECT DATE_TRUNC({{unit}}, orders_v2.created_at) FROM orders_v2\n[[WHERE orders_v2.id = {{id}}]]"
                :regenerated "Cannot rename the tables of this SQL without moving a parameter into a string literal."}
               (renames :postgres "SELECT DATE_TRUNC({{unit}}, orders.created_at) FROM orders\n[[WHERE orders.id = {{id}}]]"
                        "orders" "orders_v2"))
            (str backend))))))

(deftest ^:parallel replace-table-in-native-sql-parameter-already-in-literal-test
  (testing "A parameter the user wrote inside a string literal is kept there"
    (is (= {:in-place    "SELECT * FROM orders_v2 WHERE orders_v2.code = '{{code}}'"
            :regenerated "SELECT * FROM orders_v2 WHERE orders_v2.code = '{{code}}'"}
           (renames :postgres "SELECT * FROM orders WHERE orders.code = '{{code}}'" "orders" "orders_v2")))))

(deftest ^:parallel replace-table-in-native-sql-long-literal-test
  (testing "A long string literal does not make the rename slow"
    (let [xs  (apply str (repeat 100000 \x))
          sql (str "SELECT * FROM orders WHERE orders.a = '" xs "'\n[[ AND orders.b = {{b}} ]]")]
      (is (= {:in-place    (str "SELECT * FROM orders_v2 WHERE orders_v2.a = '" xs "'\n[[ AND orders_v2.b = {{b}} ]]")
              :regenerated (str "SELECT * FROM orders_v2 WHERE orders_v2.a = '" xs "' [[ AND orders_v2.b = {{b}} ]]")}
             (deref (future (renames :postgres sql "orders" "orders_v2")) 10000 ::timeout))))))

(deftest ^:parallel replace-table-in-native-sql-in-place-marker-lost-test
  (testing "In place, a result that lost a bracket marker falls back to the regeneration"
    (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (constantly {:sql "SELECT * FROM orders_v2\nWHERE orders_v2.id = __MB_0__"})]
      (is (= "SELECT * FROM orders_v2 [[ WHERE orders_v2.id = {{id}} ]]"
             (rename-in-place :postgres "SELECT * FROM orders\n[[WHERE orders.id = {{id}}]]" "orders" "orders_v2"))))))

(deftest ^:parallel replace-table-in-native-sql-in-place-brackets-broken-test
  (testing "In place, a result whose brackets do not parse falls back to the regeneration"
    (mt/with-dynamic-fn-redefs [sql-tools/swap-tables (constantly {:sql (str "SELECT * FROM orders_v2\n/*__MB_OPT_START__*/"
                                                                             "WHERE orders_v2.id = 1/*__MB_OPT_END__*/")})]
      (is (= "SELECT * FROM orders_v2 [[ WHERE orders_v2.id = {{id}} ]]"
             (rename-in-place :postgres "SELECT * FROM orders\n[[WHERE orders.id = {{id}}]]" "orders" "orders_v2"))))))

(deftest ^:parallel replace-table-in-native-sql-new-name-breaks-brackets-refused-test
  (testing "A new name holding `]]` that breaks the brackets is refused"
    (is (= {:in-place unplaceable :regenerated unplaceable}
           (renames :postgres "SELECT * FROM orders [[WHERE orders.id = {{id}}]]" "orders" "orders]]x")))))

(deftest replace-table-in-native-sql-in-place-refused-test
  (let [old {:schema "ds" :table "orders"}
        new {:schema "ds" :table "orders_v2"}]
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (testing "In place, a quoted path in a subquery without an optional clause is renamed"
          (is (= "SELECT * FROM (SELECT `ds.orders_v2`.`id` FROM `ds.orders_v2` LIMIT 10) AS `source`"
                 (rename-in-place :bigquery-cloud-sdk
                                  "SELECT * FROM (SELECT `ds.orders`.`id` FROM `ds.orders`\nLIMIT 10) AS `source`"
                                  old new))
              (str backend)))
        (testing "In place, an optional ORDER BY after a quoted path in a subquery is refused"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Cannot keep the optional clauses of this SQL in place\."
               (rename-in-place :bigquery-cloud-sdk
                                "SELECT * FROM (SELECT `ds.orders`.`id` FROM `ds.orders`\n[[ORDER BY `ds.orders`.`id`, {{c}}]]\nLIMIT 10) AS `source`"
                                old new))
              (str backend)))))))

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
      (is (= "SELECT * FROM {{#123-my-card}}" result)
          "Card reference should not be wrapped in double quotes"))))

;;; A table spec with a schema names only the references with no schema or with that schema; a reference whose
;;; schema comes from a template tag is left alone.

(deftest replace-table-in-native-sql-other-schema-test
  (testing "A table of the same name in another schema is not renamed"
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= {:in-place    "SELECT p.title FROM other.products p JOIN public.orders o ON o.pid = p.id"
                :regenerated "SELECT p.title FROM other.products AS p JOIN public.orders AS o ON o.pid = p.id"}
               (renames :postgres "SELECT p.title FROM other.products p JOIN public.orders o ON o.pid = p.id"
                        {:schema "public" :table "products"} {:schema "public" :table "products_v2"}))
            backend)))))

(deftest replace-table-in-native-sql-snippet-schema-test
  (testing "A reference whose schema is a snippet keeps the snippet and is not renamed"
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= {:in-place    "SELECT p.title FROM {{snippet: sch}}.products p WHERE p.id = 1"
                :regenerated "SELECT p.title FROM {{snippet: sch}}.products AS p WHERE p.id = 1"}
               (renames :postgres "SELECT p.title FROM {{snippet: sch}}.products p WHERE p.id = 1"
                        {:schema "public" :table "products"} {:schema "public" :table "products_v2"}))
            backend)))))

(deftest replace-table-in-native-sql-snippet-schema-in-optional-clause-test
  (testing "A snippet-qualified reference inside an optional JOIN with another parameter is not renamed"
    (doseq [backend [:sqlglot :sqlglot-java]]
      (binding [sql-tools.settings/*parser-backend-override* backend]
        (is (= {:in-place    (str "SELECT * FROM orders\n[[LEFT JOIN {{snippet: sch}}.products p "
                                  "ON p.id = orders.product_id AND p.category = {{cat}}]]")
                :regenerated (str "SELECT * FROM orders [[ LEFT JOIN {{snippet: sch}}.products AS p "
                                  "ON p.id = orders.product_id AND p.category = {{cat}} ]]")}
               (renames :postgres
                        "SELECT * FROM orders\n[[LEFT JOIN {{snippet: sch}}.products p ON p.id = orders.product_id AND p.category = {{cat}}]]"
                        {:schema "public" :table "products"} {:schema "public" :table "products_v2"}))
            backend)))))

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
      (is (str/includes? (lib/raw-native-query result) "{{#1-card-1}}"))
      (is (not (str/includes? (lib/raw-native-query result) "PRODUCTS")))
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
      (is (str/includes? (lib/raw-native-query result) "{{#1-card-1}}"))
      (is (not (str/includes? (lib/raw-native-query result) "PUBLIC.{{")))
      (is (not (str/includes? (lib/raw-native-query result) "PRODUCTS"))))))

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
