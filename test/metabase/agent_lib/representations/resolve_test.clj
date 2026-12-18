(ns metabase.agent-lib.representations.resolve-test
  "Tests for the repr → canonical-MBQL resolver.

  Strategy: for each MVP operation type (`filters`, `aggregation`, `breakout`, `order-by`,
  `limit`, `fields`, `joins`), feed a parsed representations-form map through the resolver and
  assert that the output is:

    * a valid MBQL 5 query per `lib.schema/query`;
    * with numeric FK ids in the correct places (table, field, source-table);
    * with `:lib/uuid` stamped on every clause;
    * with known enum values (temporal unit, strategy) keywordized.

  Test inputs are expressed as Clojure data structures with string keys — the exact shape
  `repr/parse-yaml` would return — rather than as YAML strings. Parser-level concerns are
  covered by `metabase.agent-lib.representations-test`; this suite focuses on resolution."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.agent-lib.representations :as repr]
   [metabase.agent-lib.representations.repair :as repr.repair]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.test-util :as lib.tu]
   [metabase.serialization.protocol.mp :as protocol.mp]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; Fixture metadata provider
;;; ============================================================

(def ^:private mock-metadata
  "Base warehouse shape shared by the fixture providers. Fixtures needing extra content
  (cards, measures) `assoc` onto this and build their own flat provider — deliberately NOT
  the 2-arity composing form of [[lib.tu/mock-metadata-provider]]: a composed provider
  satisfies `cached-metadata-provider?`, which makes the resolver treat the application DB
  as authoritative for table lookups. With this fixture's `db-id 1`, that resolves ORDERS
  against whatever real database happens to have id 1 in the test-run's app DB instead of
  the mock."
  {:database {:id 1 :name "Sample" :dbms-version {:flavor "PostgreSQL"} :engine :postgres}
   :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
              {:id 11 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
   :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
              {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
              {:id 102 :name "CREATED_AT" :table-id 10 :base-type :type/DateTime}
              {:id 103 :name "PRODUCT_ID" :table-id 10 :base-type :type/Integer}
              {:id 110 :name "ID"         :table-id 11 :base-type :type/Integer}
              {:id 111 :name "CATEGORY"   :table-id 11 :base-type :type/Text}]})

(def ^:private mp
  (lib.tu/mock-metadata-provider mock-metadata))

(defn- schema-valid? [query]
  (nil? (mr/explain ::lib.schema/query query)))

;;; ============================================================
;;; Simple aggregation + breakout
;;; ============================================================

(deftest aggregation-breakout-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "aggregation"  [["count" {}]]
                             "breakout"     [["field" {"temporal-unit" "month"}
                                              ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]}]}
        q      (repr.resolve/resolve-query mp parsed)]
    (testing "shape of output"
      (is (= :mbql/query (:lib/type q)))
      (is (= 1 (:database q)))
      (is (= 1 (count (:stages q)))))
    (testing "source-table resolved to numeric id"
      (is (= 10 (get-in q [:stages 0 :source-table]))))
    (testing "aggregation is keywordized, has lib/uuid"
      (let [[head opts] (get-in q [:stages 0 :aggregation 0])]
        (is (= :count head))
        (is (uuid? (parse-uuid (:lib/uuid opts))))))
    (testing "breakout field resolved + temporal-unit keywordized"
      (let [[head opts id] (get-in q [:stages 0 :breakout 0])]
        (is (= :field head))
        (is (= 102 id))
        (is (= :month (:temporal-unit opts)))))
    (testing "query passes lib.schema/query"
      (is (schema-valid? q)))))

(deftest export-query-round-trip-shape-test
  (testing "resolved numeric MBQL 5 exports back to the portable string-keyed representations form"
    (let [parsed  {"lib/type" "mbql/query"
                   "database" "Sample"
                   "stages"   [{"lib/type"     "mbql.stage/mbql"
                                "source-table" ["Sample" "PUBLIC" "ORDERS"]
                                "aggregation"  [["count" {}]]
                                "breakout"     [["field" {"temporal-unit" "month"}
                                                 ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]}]}
          q       (repr.resolve/resolve-query mp parsed)
          exported (repr.resolve/export-query mp q)]
      (is (= "mbql/query" (get exported "lib/type")))
      (is (= "Sample" (get exported "database")))
      (is (nil? (get exported "lib/metadata")))
      (is (= ["Sample" "PUBLIC" "ORDERS"]
             (get-in exported ["stages" 0 "source-table"])))
      (is (= ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]
             (get-in exported ["stages" 0 "breakout" 0 2])))
      (is (string? (get-in exported ["stages" 0 "aggregation" 0 1 "lib/uuid"])))
      (is (= exported (repr/validate-query exported))))))

;;; ============================================================
;;; filters / limit / order-by
;;; ============================================================

(deftest filters-limit-orderby-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "filters"      [[">" {}
                                              ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                              100]]
                             "aggregation"  [["sum" {}
                                              ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]]
                             "order-by"     [["desc" {}
                                              ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]]
                             "limit"        50}]}
        q      (repr.resolve/resolve-query mp parsed)
        st0    (get-in q [:stages 0])]
    (testing "filter clause"
      (let [[op _opts lhs rhs] (get-in st0 [:filters 0])]
        (is (= :> op))
        (is (= :field (first lhs)))
        (is (= 101 (last lhs)))
        (is (= 100 rhs))))
    (testing "sum aggregation on a field"
      (let [[op _opts arg] (get-in st0 [:aggregation 0])]
        (is (= :sum op))
        (is (= :field (first arg)))
        (is (= 101 (last arg)))))
    (testing "order-by desc on CREATED_AT"
      (let [[op _opts arg] (get-in st0 [:order-by 0])]
        (is (= :desc op))
        (is (= 102 (last arg)))))
    (testing "limit"
      (is (= 50 (:limit st0))))
    (testing "query passes lib.schema/query"
      (is (schema-valid? q)))))

;;; ============================================================
;;; :absolute-datetime literal validation (fail-fast for the agent)
;;; ============================================================

(defn- resolve-absolute-datetime
  "Resolve a query whose only filter is `[= CREATED_AT [absolute-datetime <literal> <unit>]]` and
  return the (still-string) literal at position 2 of the resolved `:absolute-datetime` clause."
  [literal unit]
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "filters"      [["=" {}
                                              ["field" {"temporal-unit" "month"}
                                               ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
                                              ["absolute-datetime" {} literal unit]]]}]}
        q      (repr.resolve/resolve-query mp parsed)]
    (nth (get-in q [:stages 0 :filters 0 3]) 2)))

(deftest validate-absolute-datetime-literals-accepts-all-formats-test
  (testing "every valid :absolute-datetime string shape passes validation and is left as a string"
    (doseq [[literal unit] [["2024-01-15"                "day"]
                            ["2024-01-15T10:30:00"       "default"]
                            ["2024-01-15T10:30:00+02:00" "default"]
                            ["2024"                      "year"]
                            ["2024-03"                   "month"]]]
      (testing (str literal " / " unit)
        ;; validation does not coerce — the string survives for the QP to parse at execution time
        (is (= literal (resolve-absolute-datetime literal unit)))))))

(deftest invalid-datetime-without-unit-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "filters"      [["=" {}
                                              ["field" {} ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]
                                              ["absolute-datetime" {} "unknown date"]]]}]}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid temporal literal .*unknown date"
                          (repr.resolve/resolve-query mp (repr.repair/repair mp parsed))))))

(deftest validate-absolute-datetime-literals-rejects-invalid-test
  (testing "a structurally-ISO but out-of-range literal fails fast with an agent-facing error"
    (let [ex (try (resolve-absolute-datetime "2024-13-45" "day") nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"Invalid temporal literal" (ex-message ex)))
      (is (true? (:agent-error? (ex-data ex)))))))

;;; ============================================================
;;; bare temporal literals: validation follows the compared column's type
;;; ============================================================

(def ^:private created-at ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"])
(def ^:private total      ["Sample" "PUBLIC" "ORDERS" "TOTAL"])
(def ^:private category   ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"])

(def ^:private coerced-mp
  "[[mock-metadata]] plus `TS_TEXT`, an ISO-8601 text column an admin coerced to a datetime — the
  shape in which `:base-type` and `:effective-type` legitimately disagree."
  (lib.tu/mock-metadata-provider
   (update mock-metadata :fields conj
           {:id 112 :name "TS_TEXT" :table-id 10 :base-type :type/Text
            :effective-type :type/DateTime :coercion-strategy :Coercion/ISO8601->DateTime})))

(defn- resolve-stage
  "Resolve a single-stage query over `table` carrying `stage-keys`, returning the resolved stage."
  [table stage-keys]
  (-> (repr.resolve/resolve-query mp {"lib/type" "mbql/query"
                                      "database" "Sample"
                                      "stages"   [(assoc stage-keys
                                                         "lib/type"     "mbql.stage/mbql"
                                                         "source-table" ["Sample" "PUBLIC" table])]})
      (get-in [:stages 0])))

(defn- resolve-error
  "The `:error` [[resolve-stage]] throws for `stage-keys`, or `nil` when the stage resolves cleanly."
  [table stage-keys]
  (try (resolve-stage table stage-keys) nil
       (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))

(deftest validate-temporal-literals-leaves-a-text-between-alone-test
  (testing "date-shaped bounds on a text column are a legal range, not malformed dates"
    (let [clause (-> (resolve-stage "PRODUCTS"
                                    {"filters" [["between" {} ["field" {} category]
                                                 "2024-01-01 batch A" "2024-06-01 batch Z"]]})
                     (get-in [:filters 0]))]
      (is (= :between (nth clause 0)))
      (is (= ["2024-01-01 batch A" "2024-06-01 batch Z"] (subvec clause 3))))))

(deftest validate-temporal-literals-rejects-a-bad-between-bound-test
  (testing "a bound compared to a temporal column is still checked"
    (is (= :invalid-temporal-literal
           (resolve-error "ORDERS" {"filters" [["between" {} ["field" {} created-at]
                                                "2024-13-45" "2024-12-31"]]})))))

(deftest validate-temporal-literals-checks-a-between-on-an-untyped-ref-test
  (testing "an `expression` ref carries no type here, which is no reason to stop checking its bounds"
    (is (= :invalid-temporal-literal
           (resolve-error "ORDERS"
                          {"expressions" [["datetime-add" {"lib/expression-name" "Shifted"}
                                           ["field" {} created-at] 3 "day"]]
                           "filters"     [["between" {} ["expression" {} "Shifted"]
                                           "2024-13-45" "2024-12-31"]]})))))

(deftest validate-temporal-literals-ignores-a-model-authored-base-type-test
  (testing "the metadata provider is authoritative — a wrong stamp does not excuse a bad literal"
    ;; CREATED_AT is :type/DateTime in the provider, and the QP resolves it from there too;
    ;; `annotate-field-types` leaves a ref that already carries `:base-type` alone.
    (is (= :invalid-temporal-literal
           (resolve-error "ORDERS" {"filters" [["between" {} ["field" {"base-type" "type/Text"} created-at]
                                                "2024-13-45" "2024-12-31"]]})))))

(deftest validate-temporal-literals-rejects-a-bad-literal-on-a-temporal-comparison-test
  (testing "a bare literal compared to a temporal ref is checked, whatever the comparison head"
    (doseq [clause [["="  {} ["field" {"temporal-unit" "month"} created-at] "2024-13-45"]
                    [">=" {} ["field" {} created-at] "2024-13-45"]
                    ["in" {} ["field" {} created-at] "2024-13-45" "2024-02-01"]]]
      (testing (pr-str clause)
        (is (= :invalid-temporal-literal (resolve-error "ORDERS" {"filters" [clause]})))))))

(deftest validate-temporal-literals-skips-a-known-non-temporal-comparison-test
  (testing "a date-shaped string compared to a text column is a text comparison"
    (is (nil? (resolve-error "PRODUCTS" {"filters" [["=" {} ["field" {} category]
                                                     "2024-01-01 batch A"]]}))))
  (testing "a temporal operand elsewhere in the clause does not make this literal a date"
    ;; `=` takes any number of operands with no pairwise type check, so a temporal one can sit
    ;; beside a text one. Rejecting here would be the very defect this pass was fixed for.
    (is (nil? (resolve-error "PRODUCTS" {"filters" [["=" {} ["field" {} category]
                                                     ["field" {} created-at]
                                                     "2024-01-01 batch A"]]})))))

(deftest validate-temporal-literals-descends-past-an-inert-comparison-test
  (testing "a comparison that is not itself checkable must not swallow a nested one that is"
    ;; the operand test has to live in the *pattern*: with a head-only pattern this outer `=` matches,
    ;; `match-many` stops descending, and the nested comparison's literal is never seen.
    (is (= :invalid-temporal-literal
           (resolve-error "ORDERS"
                          {"filters" [["=" {} ["field" {} total]
                                       ["case" {} [[[">=" {} ["field" {} created-at] "2024-13-45"] 1]]
                                        0]]]})))))

(deftest operand-temporality-types-a-coerced-column-test
  (testing "a `year` bucket does not make a coerced column look like text — the provider is read"
    (is (= :temporal
           (#'repr.resolve/operand-temporality
            coerced-mp
            [:field {:temporal-unit :year :base-type :type/Text :effective-type :type/DateTime} 112]))))
  (testing "a cross-stage ref carries the storage type and the coercion result, and is temporal"
    ;; the pair a coerced column resolves to is not a contradiction: the coercion result is the
    ;; type the QP compares a literal against, so one temporal member is enough.
    (is (= :temporal
           (#'repr.resolve/operand-temporality
            coerced-mp
            [:field {:base-type :type/Text :effective-type :type/DateTime} "TS_TEXT"]))))
  (testing "an operand nothing here can type stays distinguishable from one typed as not temporal"
    (is (= :unknown     (#'repr.resolve/operand-temporality coerced-mp [:expression {} "Shifted"])))
    (is (= :non-temporal (#'repr.resolve/operand-temporality coerced-mp [:field {} 111])))))

;;; ============================================================
;;; fields (projection)
;;; ============================================================

(deftest fields-projection-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "fields"       [["field" {} ["Sample" "PUBLIC" "ORDERS" "ID"]]
                                             ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]]}]}
        q      (repr.resolve/resolve-query mp parsed)
        fs     (get-in q [:stages 0 :fields])]
    (is (= 2 (count fs)))
    (is (= #{100 101} (set (map last fs))))
    (is (every? #(= :field (first %)) fs))
    (is (schema-valid? q))))

;;; ============================================================
;;; Explicit join
;;; ============================================================

(deftest explicit-join-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "joins"        [{"alias"      "Products"
                                              "strategy"   "left-join"
                                              "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                             "source-table" ["Sample" "PUBLIC" "PRODUCTS"]}]
                                              "conditions" [["=" {}
                                                             ["field" {}
                                                              ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]]
                                                             ["field" {"join-alias" "Products"}
                                                              ["Sample" "PUBLIC" "PRODUCTS" "ID"]]]]}]
                             "aggregation"  [["count" {}]]
                             "breakout"     [["field" {"join-alias" "Products"}
                                              ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]]]}]}
        q      (repr.resolve/resolve-query mp parsed)
        st0    (get-in q [:stages 0])
        join   (get-in st0 [:joins 0])]
    (testing "join has alias + strategy keywordized"
      (is (= "Products" (:alias join)))
      (is (= :left-join (:strategy join))))
    (testing "join stages resolved"
      (is (= 11 (get-in join [:stages 0 :source-table]))))
    (testing "condition fields resolved to numeric ids"
      (let [[_ _ lhs rhs] (get-in join [:conditions 0])]
        (is (= 103 (last lhs)))
        (is (= 110 (last rhs)))
        (is (= "Products" (:join-alias (second rhs))))))
    (testing "breakout field from joined table uses join-alias"
      (let [[_ opts id] (get-in st0 [:breakout 0])]
        (is (= 111 id))
        (is (= "Products" (:join-alias opts)))))
    (testing "query passes lib.schema/query"
      (is (schema-valid? q)))))

;;; ============================================================
;;; Error paths: resolver surface errors
;;; ============================================================

(deftest unknown-table-error-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "NOPE"]
                             "aggregation"  [["count" {}]]}]}]
    (try
      (repr.resolve/resolve-query mp parsed)
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (is (= :unknown-table (:error (ex-data e))))))))

(deftest unknown-field-error-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Sample"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "breakout"     [["field" {} ["Sample" "PUBLIC" "ORDERS" "NOPE"]]]
                             "aggregation"  [["count" {}]]}]}]
    (try
      (repr.resolve/resolve-query mp parsed)
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (is (= :unknown-field (:error (ex-data e))))))))

(deftest database-mismatch-error-test
  (let [parsed {"lib/type" "mbql/query"
                "database" "Wrong"
                "stages"   [{"lib/type"     "mbql.stage/mbql"
                             "source-table" ["Sample" "PUBLIC" "ORDERS"]
                             "aggregation"  [["count" {}]]}]}]
    (try
      (repr.resolve/resolve-query mp parsed)
      (is false "expected throw")
      (catch clojure.lang.ExceptionInfo e
        (is (= :unknown-database (:error (ex-data e))))))))

;;; ============================================================
;;; Extended source-field variants (step 12)
;;;
;;; The resolver itself does no special handling: `source-field-name` and
;;; `source-field-join-alias` are plain strings that pass through `import-mbql` untouched and
;;; are keywordized by `lib.normalize`. Documented here so a future change to either layer
;;; that breaks the propagation is caught by a single explicit test.
;;; ============================================================

(deftest extended-source-field-variants-pass-through-test
  (testing "source-field-name (multi-stage previous-stage column ref) is preserved as a string"
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                              {"lib/type" "mbql.stage/mbql"
                               "fields"   [["field"
                                            {"base-type"         "type/Text"
                                             "source-field-name" "PRODUCT_ID"}
                                            "CATEGORY"]]}]}
          out (repr.resolve/resolve-query mp parsed)
          field-clause (get-in out [:stages 1 :fields 0])
          opts         (nth field-clause 1)]
      (is (schema-valid? out))
      (is (= "PRODUCT_ID" (:source-field-name opts)))
      (is (= "CATEGORY" (nth field-clause 2))
          "the field clause's third slot stays the cross-stage column name (a string)")))
  (testing "source-field-join-alias (FK column lives on an explicitly-joined table) is preserved as a string"
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "joins"        [{"lib/type"   "mbql/join"
                                                "alias"      "Orders_A"
                                                "strategy"   "left-join"
                                                "stages"     [{"lib/type"     "mbql.stage/mbql"
                                                               "source-table" ["Sample" "PUBLIC" "ORDERS"]}]
                                                "conditions" [["=" {}
                                                               ["field" {}
                                                                ["Sample" "PUBLIC" "ORDERS" "ID"]]
                                                               ["field" {"join-alias" "Orders_A"}
                                                                ["Sample" "PUBLIC" "ORDERS" "ID"]]]]}]
                               "fields"       [["field"
                                                {"source-field"            ["Sample" "PUBLIC" "ORDERS" "PRODUCT_ID"]
                                                 "source-field-join-alias" "Orders_A"}
                                                ["Sample" "PUBLIC" "PRODUCTS" "CATEGORY"]]]}]}
          out (repr.resolve/resolve-query mp parsed)
          field-clause (get-in out [:stages 0 :fields 0])
          opts         (nth field-clause 1)]
      (is (schema-valid? out))
      (is (= "Orders_A" (:source-field-join-alias opts)))
      (is (= 103 (:source-field opts))
          "the portable `source-field` FK is still resolved to its numeric id alongside the alias"))))

;;; ============================================================
;;; annotate-field-types — base-type / effective-type stamping
;;; ============================================================

(def ^:private mp-with-effective-type
  "Provider that has a field whose effective-type differs from its base-type."
  (lib.tu/mock-metadata-provider
   {:database {:id 1 :name "Sample" :dbms-version {:flavor "PostgreSQL"} :engine :postgres}
    :tables   [{:id 10 :name "ORDERS"   :schema "PUBLIC" :db-id 1}
               {:id 11 :name "PRODUCTS" :schema "PUBLIC" :db-id 1}]
    :fields   [{:id 100 :name "ID"         :table-id 10 :base-type :type/Integer}
               {:id 101 :name "TOTAL"      :table-id 10 :base-type :type/Float}
               {:id 102 :name "CREATED_AT" :table-id 10 :base-type :type/DateTime}
               {:id 103 :name "PRODUCT_ID" :table-id 10 :base-type :type/Integer
                :fk-target-field-id 110}
               {:id 104 :name "UNIX_TS" :table-id 10
                :base-type :type/Integer :effective-type :type/Temporal}
               {:id 110 :name "ID"         :table-id 11 :base-type :type/Integer}
               {:id 111 :name "CATEGORY"   :table-id 11 :base-type :type/Text}]}))

(deftest annotate-field-types-effective-type-test
  (testing "when a field has :effective-type it is also stamped on the clause"
    ;; UNIX_TS is stored as Integer but coerced to Temporal — a real pattern for Unix timestamps.
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "filters"      [["=" {}
                                                ["field" {}
                                                 ["Sample" "PUBLIC" "ORDERS" "UNIX_TS"]]
                                                0]]}]}
          q     (repr.resolve/resolve-query mp-with-effective-type parsed)
          [_ _ field-clause] (get-in q [:stages 0 :filters 0])
          opts  (nth field-clause 1)]
      (is (= 104 (nth field-clause 2)))
      (is (= :type/Integer  (:base-type opts)))
      (is (= :type/Temporal (:effective-type opts))))))

(deftest annotate-field-types-idempotent-test
  (testing "clauses that already carry :base-type are not overwritten"
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "filters"      [["=" {"base-type" "type/Text"}
                                                ["field" {} ["Sample" "PUBLIC" "ORDERS" "TOTAL"]]
                                                "x"]]}]}
          q   (repr.resolve/resolve-query mp-with-effective-type parsed)
          ;; TOTAL is :type/Float in the provider, but the LLM authored :type/Text — we must
          ;; not clobber it.
          [_ _ field-clause] (get-in q [:stages 0 :filters 0])
          opts (nth field-clause 1)]
      ;; The outer `=` opts had "base-type" authored on it (wrong place structurally, but the
      ;; point is the inner field clause itself has no authored base-type, so it should get
      ;; the Float from the provider.
      (is (= :type/Float (:base-type opts))
          "inner field clause still gets provider type when it has none"))))

;;; ============================================================
;;; annotate-metric-and-measure-ref-types — effective-type stamping
;;; ============================================================

(def ^:private metric-entity-id "MetricRevenue_0000001")

(def ^:private measure-entity-id "MeasureRevenue_000001")

(def ^:private datetime-metric-entity-id "MetricLatest_00000001")

(def ^:private revenue-definition
  "A `sum(TOTAL)` definition query, shared by the fixture metric card and measure."
  (-> (lib/query mp (lib.metadata/table mp 10))
      (lib/aggregate (lib/sum (lib.metadata/field mp 101)))))

(def ^:private mp-with-metric
  "The base fixture warehouse plus a metric card and a measure, both summing ORDERS.TOTAL.
  A flat provider (see [[mock-metadata]] for why not the composing form)."
  (lib.tu/mock-metadata-provider
   (assoc mock-metadata
          :cards    [{:id            900
                      :name          "Revenue"
                      :database-id   1
                      :table-id      10
                      :type          :metric
                      :entity-id     metric-entity-id
                      :dataset-query revenue-definition}
                     {:id            901
                      :name          "No Aggregation"
                      :database-id   1
                      :table-id      10
                      :type          :metric
                      :dataset-query (lib/query mp (lib.metadata/table mp 10))}
                     {:id            902
                      :name          "Latest Order"
                      :database-id   1
                      :table-id      10
                      :type          :metric
                      :entity-id     datetime-metric-entity-id
                      :dataset-query (-> (lib/query mp (lib.metadata/table mp 10))
                                         (lib/aggregate (lib/max (lib.metadata/field mp 102))))}]
          :measures [{:lib/type   :metadata/measure
                      :id         77
                      :name       "Revenue measure"
                      :table-id   10
                      :definition revenue-definition}])))

(def ^:private metric-content-store
  (reify protocol.mp/ContentStore
    (card-by-entity-id    [_ eid] (get {metric-entity-id          {:id 900 :database_id 1}
                                        datetime-metric-entity-id {:id 902 :database_id 1}}
                                       eid))
    (measure-by-entity-id [_ eid] (when (= eid measure-entity-id) {:id 77 :table_id 10}))
    (segment-by-entity-id [_ _] nil)
    (card-by-id           [_ id] (get {900 {:id 900 :database_id 1 :entity_id metric-entity-id}
                                       902 {:id 902 :database_id 1 :entity_id datetime-metric-entity-id}}
                                      id))
    (measure-by-id        [_ _] nil)
    (segment-by-id        [_ _] nil)))

(defn- collect-clauses [q tag]
  (match/match-all (:stages q)
    [#{tag} #'map? & _] &match))

(defn- yoy-growth-parsed
  "Portable query computing `(agg - offset(agg, -12)) / offset(agg, -12)` by month, where
  `agg` is a `[\"metric\" ...]` or `[\"measure\" ...]` ref — the notebook shape for
  year-over-year growth of a saved metric/measure."
  [agg-ref]
  (let [off ["offset" {} agg-ref -12]]
    {"lib/type" "mbql/query"
     "database" "Sample"
     "stages"   [{"lib/type"     "mbql.stage/mbql"
                  "source-table" ["Sample" "PUBLIC" "ORDERS"]
                  "aggregation"  [agg-ref
                                  off
                                  ["/" {} ["-" {} agg-ref off] off]]
                  "breakout"     [["field" {"temporal-unit" "month"}
                                   ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]}]}))

(deftest metric-refs-carry-effective-type-test
  (testing "resolved :metric refs are stamped with :effective-type from the metric's definition"
    (let [parsed (yoy-growth-parsed ["metric" {} metric-entity-id])
          q      (repr.resolve/resolve-query mp-with-metric parsed metric-content-store)
          refs   (collect-clauses q :metric)]
      (is (= 5 (count refs)))
      (is (every? #(= :type/Float (:effective-type (nth % 1))) refs))
      (testing "so metric + offset growth arithmetic passes the expression-editor gate"
        (is (= q (repr.repair/assert-editor-accepts-expressions! q))))
      (testing "and the query is still schema-valid"
        (is (schema-valid? q))))))

(deftest measure-refs-carry-effective-type-test
  (testing "resolved :measure refs are stamped with :effective-type from the measure's definition"
    (let [parsed (yoy-growth-parsed ["measure" {} measure-entity-id])
          q      (repr.resolve/resolve-query mp-with-metric parsed metric-content-store)
          refs   (collect-clauses q :measure)]
      (is (= 5 (count refs)))
      (is (every? #(= :type/Float (:effective-type (nth % 1))) refs))
      (testing "so measure + offset growth arithmetic passes the expression-editor gate"
        (is (= q (repr.repair/assert-editor-accepts-expressions! q))))
      (testing "and the query is still schema-valid"
        (is (schema-valid? q))))))

(deftest non-numeric-metric-arithmetic-rejected-test
  (testing "stamping uses the metric's real type: a datetime metric (max of a datetime field)
            in numeric arithmetic is stamped :type/DateTime and rejected by the expression-editor
            gate, just as the FE editor rejects it for FE-authored typed refs"
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "aggregation"  [["/" {}
                                                ["metric" {} datetime-metric-entity-id]
                                                100]]}]}
          q      (repr.resolve/resolve-query mp-with-metric parsed metric-content-store)
          refs   (collect-clauses q :metric)]
      (is (= 1 (count refs)))
      (is (= :type/DateTime (:effective-type (nth (first refs) 1))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"/ expects a number"
                            (repr.repair/assert-editor-accepts-expressions! q))))))

(deftest editor-errors-use-query-stage-metadata-test
  (let [parsed {"lib/type" "mbql/query"
                "stages" [{"lib/type" "mbql.stage/mbql"
                           "source-table" ["Sample" "PUBLIC" "ORDERS"]}
                          {"lib/type" "mbql.stage/mbql"
                           "aggregation" [["count" {}]]
                           "filters" [[">" {} ["aggregation" {} 0] 10]]}
                          {"lib/type" "mbql.stage/mbql"
                           "filters" [[">" {} ["offset" {} ["field" {} "count"] -1] 1]]}]}
        repaired (repr.repair/repair mp parsed)
        query    (with-meta (repr.resolve/resolve-query mp repaired) (meta repaired))
        error    (try
                   (repr.repair/assert-editor-accepts-expressions! query)
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (= 4 (lib/stage-count query)))
    (is (= :expression-editor-rejection (:error (ex-data error))))
    (is (= 2 (:stage (ex-data error))))
    (is (re-find #"rejects a `filters:` clause in stage 2:" (ex-message error)))))

(deftest annotate-metric-ref-types-leaves-hard-cases-untouched-test
  (let [agg-query (fn [agg]
                    {:lib/type     :mbql/query
                     :lib/metadata mp-with-metric
                     :database     1
                     :stages       [{:lib/type     :mbql.stage/mbql
                                     :source-table 10
                                     :aggregation  [agg]}]})]
    (testing "a metric id unknown to the metadata provider is left untouched"
      (let [q (agg-query [:metric {:lib/uuid (str (random-uuid))} 424242])]
        (is (= q (#'repr.resolve/annotate-metric-and-measure-ref-types q)))))
    (testing "a metric whose definition has no aggregation (`lib/type-of` falls back to :type/*)
              is not stamped, so flat arithmetic over the ref keeps passing the gate via the
              untyped-ref-to-number coercion — the FE's `ref-method :metadata/metric` skips
              stamping there too"
      (let [q  (agg-query [:/ {:lib/uuid (str (random-uuid))}
                           [:metric {:lib/uuid (str (random-uuid))} 901]
                           100])
            q' (#'repr.resolve/annotate-metric-and-measure-ref-types q)]
        (is (= q q'))
        (is (= q' (repr.repair/assert-editor-accepts-expressions! q')))))
    (testing "a ref that already carries :effective-type keeps its authored value"
      (let [q (agg-query [:metric {:lib/uuid       (str (random-uuid))
                                   :effective-type :type/Integer} 900])]
        (is (= q (#'repr.resolve/annotate-metric-and-measure-ref-types q)))))))

;;; ============================================================
;;; try-export-query: structured + native + nil/error fallback
;;; ============================================================

(deftest try-export-query-structured-test
  (testing "structured MBQL 5 exports to a portable repr-form map with portable FKs and string keys"
    (let [parsed {"lib/type" "mbql/query"
                  "database" "Sample"
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" ["Sample" "PUBLIC" "ORDERS"]
                               "aggregation"  [["count" {}]]
                               "breakout"     [["field" {"temporal-unit" "month"}
                                                ["Sample" "PUBLIC" "ORDERS" "CREATED_AT"]]]}]}
          q        (repr.resolve/resolve-query mp parsed)
          exported (repr.resolve/try-export-query mp q protocol.mp/unchecked-app-db-content-store)]
      (is (map? exported))
      (is (= "mbql/query" (get exported "lib/type")))
      (is (= "Sample" (get exported "database")))
      (is (= ["Sample" "PUBLIC" "ORDERS"]
             (get-in exported ["stages" 0 "source-table"])))
      (is (not (contains? exported :lib/metadata))
          "the metadata-provider handle never leaks to the LLM-facing payload")
      (is (not (contains? exported "lib/metadata"))))))

(deftest try-export-query-nil-and-error-fallback-test
  (testing "nil / blank input returns nil so the caller can omit the field"
    (is (nil? (repr.resolve/try-export-query mp nil protocol.mp/unchecked-app-db-content-store)))
    (is (nil? (repr.resolve/try-export-query mp {} protocol.mp/unchecked-app-db-content-store)))
    (is (nil? (repr.resolve/try-export-query nil {:lib/type :mbql/query :database 1 :stages []}
                                             protocol.mp/unchecked-app-db-content-store))))
  (testing "export errors are swallowed and surface as nil (the caller falls back gracefully)"
    ;; A query map with a numeric field id that doesn't exist in the metadata-provider
    ;; will throw inside `export-mbql`; we want the helper to return nil rather than
    ;; tearing down the whole LLM context-building flow.
    (let [bogus {:lib/type :mbql/query
                 :database 1
                 :stages   [{:lib/type     :mbql.stage/mbql
                             :source-table 99999}]}]
      (is (nil? (repr.resolve/try-export-query mp bogus protocol.mp/unchecked-app-db-content-store))))))

(def ^:private source-card-export-query
  {:lib/type :mbql/query
   :database 1
   :stages   [{:lib/type :mbql.stage/mbql
               :source-card 900}]})

(defn- recording-export-content-store [calls]
  (reify protocol.mp/ContentStore
    (card-by-entity-id    [_ _] nil)
    (measure-by-entity-id [_ _] nil)
    (segment-by-entity-id [_ _] nil)
    (card-by-id           [_ id]
      (swap! calls conj id)
      {:id id :database_id 1 :entity_id metric-entity-id})
    (measure-by-id        [_ _] nil)
    (segment-by-id        [_ _] nil)))

(deftest export-query-3-arity-threads-content-store-test
  (testing "export-query uses its explicit content store for source-card export"
    (let [calls    (atom [])
          store    (recording-export-content-store calls)
          exported (repr.resolve/export-query mp-with-metric source-card-export-query store)]
      (is (= metric-entity-id (get-in exported ["stages" 0 "source-card"])))
      (is (= [900] @calls)))))

(deftest try-export-query-3-arity-threads-content-store-test
  (testing "try-export-query uses its explicit content store for source-card export"
    (let [calls    (atom [])
          store    (recording-export-content-store calls)
          exported (repr.resolve/try-export-query mp-with-metric source-card-export-query store)]
      (is (= metric-entity-id (get-in exported ["stages" 0 "source-card"])))
      (is (= [900] @calls)))))
