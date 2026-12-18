(ns metabase.lib.named-references-test
  (:require
   #?@(:clj  ([metabase.util.malli.fn :as mu.fn])
       :cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.date-time :as lib.date-time]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.named-references :as lib.named-references]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.malli.registry :as mr]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(def ^:private database
  {:lib/type :metadata/database
   :id       1
   :engine   :postgres
   :features #{:left-join :nested-queries :expressions :basic-aggregations}})

(def ^:private orders ["public" "orders"])

(def ^:private products ["public" "products"])

(defn- field
  ([base-type column-name]
   (field base-type column-name nil))
  ([base-type column-name opts]
   [:field (assoc opts :base-type base-type) column-name]))

(def ^:private products-join
  {:alias      "p"
   :stages     [{:source-table products}]
   :conditions [[:= {}
                 (field :type/Integer "product_id")
                 (field :type/Integer "id" {:join-alias "p"})]]})

(defn- ->query
  ([named-query]
   (lib.named-references/named-references->query named-query database))
  ([named-query metadata]
   (lib.named-references/named-references->query named-query database metadata)))

(defn- error
  "The `ex-data` of the exception that `thunk` throws, with its message, or nil when it throws nothing."
  [thunk]
  (try
    (thunk)
    nil
    (catch #?(:clj Throwable :cljs :default) e
      (assoc (ex-data e) :message (ex-message e)))))

(defn- error-paths
  "The path of each of the `:errors` of the exception that `thunk` throws."
  [thunk]
  (mapv :path (:errors (error thunk))))

(defn- tables
  "The shim tables of `query`, as `[id schema name]`."
  [query]
  (map (juxt :id :schema :name) (lib.metadata/tables query)))

(defn- columns
  "The shim columns of a table of `query`, as `[name base-type]`."
  [query table-id]
  (map (juxt :name :base-type) (lib.metadata/fields query table-id)))

(deftest ^:parallel tables-test
  (let [query (->query {:stages [{:source-table orders
                                  :joins        [products-join
                                                 {:alias      "o"
                                                  :stages     [{:source-table orders}]
                                                  :conditions [[:= {}
                                                                (field :type/Integer "id")
                                                                (field :type/Integer "parent_id" {:join-alias "o"})]]}]}]})]
    (testing "the result is a regular MBQL 5 query"
      (is (nil? (mr/explain ::lib.schema/query query)))
      (is (=? {:lib/type :mbql/query
               :database 1
               :stages   [{:lib/type :mbql.stage/mbql}]}
              query)))
    (testing "each distinct [schema table] pair gets one Table ID, and the ID goes where the pair was"
      (is (=? {:stages [{:source-table 1
                         :joins        [{:alias "p", :stages [{:source-table 2}]}
                                        {:alias "o", :stages [{:source-table 1}]}]}]}
              query))
      (is (= [[1 "public" "orders"]
              [2 "public" "products"]]
             (tables query))))
    (testing "the database is the one that was passed in"
      (is (=? {:id 1, :engine :postgres, :features #{:left-join :nested-queries :expressions :basic-aggregations}}
              (lib.metadata/database query))))))

(deftest ^:parallel columns-test
  (testing "a table gets one column for each distinct name that the query uses, with its type, and a placeholder"
    (let [query (->query {:stages [{:source-table orders
                                    :joins        [products-join]
                                    :aggregation  [[:sum {} (field :type/Float "total")]]
                                    :breakout     [(field :type/Text "category" {:join-alias "p"})
                                                   (field :type/DateTime "created_at" {:temporal-unit :month})]
                                    :filters      [[:> {} (field :type/Float "total") 100]]}]})]
      (is (= #{["product_id" :type/Integer]
               ["total" :type/Float]
               ["created_at" :type/DateTime]
               ["__columns_not_known__" :type/*]}
             (set (columns query 1))))
      (is (= #{["id" :type/Integer]
               ["category" :type/Text]
               ["__columns_not_known__" :type/*]}
             (set (columns query 2)))))))

(deftest ^:parallel column-table-test
  (testing "a ref in the stage of a join belongs to the table of the join"
    (let [query (->query {:stages [{:source-table orders
                                    :aggregation  [[:count {}]]
                                    :joins        [(assoc-in products-join [:stages 0 :filters]
                                                             [[:= {} (field :type/Text "category") "Widget"]])]}]})]
      (is (= #{["id" :type/Integer]
               ["category" :type/Text]
               ["__columns_not_known__" :type/*]}
             (set (columns query 2))))))
  (testing "a ref in a later stage names a column of the previous stage, and adds no column to a table"
    (let [query (->query {:stages [{:source-table orders
                                    :aggregation  [[:sum {:name "revenue"} (field :type/Float "total")]]
                                    :breakout     [(field :type/Text "status")]}
                                   {:filters [[:> {} (field :type/Float "revenue") 1000]]}]})]
      (is (= #{["total" :type/Float]
               ["status" :type/Text]
               ["__columns_not_known__" :type/*]}
             (set (columns query 1))))))
  (testing "a ref to a join with more than one stage names a column of the last stage of the join"
    (let [query (->query {:stages [{:source-table orders
                                    :aggregation  [[:count {}]]
                                    :breakout     [(field :type/Integer "n" {:join-alias "r"})]
                                    :joins        [{:alias      "r"
                                                    :stages     [{:source-table ["public" "reviews"]
                                                                  :aggregation  [[:count {:name "n"}]]
                                                                  :breakout     [(field :type/Integer "product_id")]}
                                                                 {:filters [[:> {} (field :type/Integer "n") 5]]}]
                                                    :conditions [[:= {}
                                                                  (field :type/Integer "product_id")
                                                                  (field :type/Integer "product_id" {:join-alias "r"})]]}]}]})]
      (is (= [[1 "public" "orders"]
              [2 "public" "reviews"]]
             (tables query)))
      (is (= #{["product_id" :type/Integer]
               ["__columns_not_known__" :type/*]}
             (set (columns query 1))
             (set (columns query 2)))))))

(deftest ^:parallel json-test
  (testing "a query parsed from JSON, with string keys and no :lib/type or :lib/uuid, gives the same query"
    (let [from-json (->query {"stages" [{"source-table" ["public" "orders"]
                                         "joins"        [{"alias"      "p"
                                                          "strategy"   "left-join"
                                                          "stages"     [{"source-table" ["public" "products"]}]
                                                          "conditions" [["=" {}
                                                                         ["field" {"base-type" "type/Integer"} "product_id"]
                                                                         ["field" {"base-type" "type/Integer", "join-alias" "p"} "id"]]]}]
                                         "aggregation"  [["sum" {} ["field" {"base-type" "type/Float"} "total"]]]
                                         "breakout"     [["field" {"base-type" "type/DateTime", "temporal-unit" "month"} "created_at"]]}]})]
      (is (nil? (mr/explain ::lib.schema/query from-json)))
      (is (=? {:stages [{:source-table 1
                         :joins        [{:alias      "p"
                                         :strategy   :left-join
                                         :stages     [{:source-table 2}]
                                         :conditions [[:= {}
                                                       [:field {:base-type :type/Integer} "product_id"]
                                                       [:field {:base-type :type/Integer, :join-alias "p"} "id"]]]}]
                         :aggregation  [[:sum {} [:field {:base-type :type/Float} "total"]]]
                         :breakout     [[:field {:base-type :type/DateTime, :temporal-unit :month} "created_at"]]}]}
              from-json))
      (is (= #{["product_id" :type/Integer]
               ["total" :type/Float]
               ["created_at" :type/DateTime]
               ["__columns_not_known__" :type/*]}
             (set (columns from-json 1)))))))

(deftest ^:parallel invalid-query-test
  (testing "a table has to be a [schema table] pair"
    (doseq [table [5 "orders" ["orders"] ["public" "orders" "extra"] ["public" ""]]]
      (testing (pr-str table)
        (is (=? {:type    ::lib.named-references/invalid-query
                 :message #".*Invalid query with named references.*\[schema, table\] pair.*"}
                (error #(->query {:stages [{:source-table table}]})))))))
  (testing "in the stage of a join too"
    (is (=? {:type   ::lib.named-references/invalid-query
             :errors [{:path [:stages 0 :joins 0 :stages 0 :source-table]}]}
            (error #(->query {:stages [{:source-table orders
                                        :joins        [(assoc-in products-join [:stages 0 :source-table] 2)]}]})))))
  (testing "a query needs stages"
    (is (=? {:type   ::lib.named-references/invalid-query
             :errors [{:path [:stages], :message "missing required key"}]}
            (error #(->query {:source-table orders})))))
  (testing "a :base-type that is not a type: Lib throws while it normalizes the query"
    (is (=? {:type    ::lib.named-references/invalid-query
             :message #".*Invalid MBQL 5 query.*Not a valid base type.*"}
            (error #(->query {:stages [{:source-table orders
                                        :fields       [[:field {:base-type "type/Nope"} "id"]]}]})))))
  (testing "once the tables are IDs, the query has to be valid MBQL 5"
    (is (=? {:type    ::lib.named-references/invalid-query
             :message #".*Invalid MBQL 5 query.*"
             :errors  [{:path [:stages 0 :fields 0 1 :base-type], :message "missing required key"}]}
            (error #(->query {:stages [{:source-table orders
                                        :fields       [[:field {} "id"]]}]}))))))

(deftest ^:parallel schema-errors-test
  (testing "a query that does not match a schema: each mistake has the path to it, and the message lists them all"
    (is (=? {:type    ::lib.named-references/invalid-query
             :message (str "Invalid MBQL 5 query: stages[0].filters[0][2][1].base-type: missing required key;"
                           " stages[0].limit: should be a non-negative int")
             :errors  [{:path [:stages 0 :filters 0 2 1 :base-type], :message "missing required key"}
                       {:path [:stages 0 :limit], :message "should be a non-negative int"}]}
            (error #(->query {:stages [{:source-table orders
                                        :filters      [[:> {} [:field {} "total"] 100]]
                                        :limit        "ten"}]})))))
  (testing "a clause with no options map: Malli's \"end of input\" is said so that it goes with the path"
    (is (=? {:errors [{:path [:stages 0 :aggregation 0 1], :message "missing: the list ends before this element"}]}
            (error #(->query {:stages [{:source-table orders
                                        :aggregation  [[:count]]}]})))))
  (testing (str "an element that is not valid at its place in a list: Malli's \"input remaining\" is said so that it"
                " goes with the path, and it does not say that the list should end there. A second stage is allowed.")
    (is (= [{:path    [:stages 1]
             :message "Only the initial stage of a query can have a :source-table or :source-card"}
            {:path    [:stages 1]
             :message "not expected at this place: it is not valid here, or the list has too many elements"}]
           (:errors (error #(->query {:stages [{:source-table orders}
                                               {:source-table products}]}))))))
  (testing "a Lib schema that names what it expects, as in \"Valid :sum clause\": the message says that the value is not one"
    (is (= [{:path [:stages 0 :aggregation 0], :message "not a valid :sum clause"}]
           (:errors (error #(->query {:stages [{:source-table orders
                                                :aggregation  [[:sum {}
                                                                (field :type/Float "total")
                                                                (field :type/Float "tax")]]}]}))))))
  (testing "a mistake that Lib's schema reports once for each of its branches is listed once"
    (is (= [{:path [:stages 0 :fields 0], :message "invalid tuple size 4, expected 3"}]
           (:errors (error #(->query {:stages [{:source-table orders
                                                :fields       [[:field {:base-type :type/Integer} "id" "extra"]]}]}))))))
  (testing "every message is a string, also the ones that Lib's schemas translate when they are shown"
    (let [{:keys [errors]} (error #(->query {:stages [{:source-table orders
                                                       :aggregation  [[:summ {} (field :type/Float "total")]]}]}))]
      (is (=? [{:path [:stages 0 :aggregation 0], :message "not a known MBQL clause"}
               {:path [:stages 0 :aggregation 0], :message string?}]
              errors)))))

(deftest ^:parallel stage-with-no-source-test
  (testing "a first stage with no :source-table is an MBQL stage with no source, not a stage of no type"
    (doseq [stage [{} {:aggregation [[:count {}]]}]]
      (testing (pr-str stage)
        (is (= [{:path    [:stages 0]
                 :message "Initial MBQL stage must have either :source-table or :source-card (but not both)"}]
               (:errors (error #(->query {:stages [stage]}))))))))
  (testing "the same in the stage of a join"
    (is (=? {:errors [{:path [:stages 0 :joins 0 :stages 0], :message #"Initial MBQL stage must have.*"}]}
            (error #(->query {:stages [{:source-table orders
                                        :joins        [(assoc products-join :stages [{}])]}]})))))
  (testing "a native stage keeps the type that Lib works out for it"
    (is (=? {:stages [{:lib/type :mbql.stage/native, :native "SELECT 1"}]}
            (->query {:stages [{:native "SELECT 1"}]})))))

(deftest ^:parallel mistake-in-variable-length-clause-test
  (testing (str "Lib leaves a clause with a variable number of arguments as it was written when it has a mistake."
                " The error is about the mistake, and not about a :lib/uuid that normalization did not add.")
    (doseq [[what filter-clause errors]
            [["an argument too few"
              [:= {} (field :type/Float "total")]
              [{:path [:stages 0 :filters 0 3], :message "missing: the list ends before this element"}]]
             ["an argument too few, in a query from JSON: the clause inside it is not a mistake"
              ["=" {} ["field" {"base-type" "type/Float"} "total"]]
              [{:path [:stages 0 :filters 0 3], :message "missing: the list ends before this element"}]]
             ["an option with a value of the wrong type"
              ["contains" {"case-sensitive" "no"} ["field" {"base-type" "type/Text"} "note"] "x"]
              [{:path [:stages 0 :filters 0 1 :case-sensitive], :message "should be a boolean"}]]
             ["a mistake in a clause inside it"
              ["and" {}
               [">" {} ["field" {"base-type" "type/Float"} "total"] 1]
               ["=" {} ["fild" {"base-type" "type/Float"} "total"] 2]]
              [{:path [:stages 0 :filters 0 3 2], :message "not a known MBQL clause"}]]
             ["a :lib/uuid that is not a string"
              ["=" {"lib/uuid" 5} ["field" {"base-type" "type/Float"} "total"] 1]
              [{:path [:stages 0 :filters 0 1 :lib/uuid], :message "should be a string"}]]]]
      (testing what
        (is (= errors
               (:errors (error #(->query {:stages [{:source-table orders
                                                    :filters      [filter-clause]}]})))))))))

(deftest ^:parallel added-nils-test
  (testing "normalization puts nil where an argument is missing or is not MBQL, and a nil is valid: still an error"
    (doseq [[what stage path]
            [["a clause with a fixed number of arguments, and one too few"
              {:aggregation [[:sum {}]]}
              [:stages 0 :aggregation 0 2]]
             ["the same in a query from JSON"
              {"filters" [["between" {} ["field" {"base-type" "type/Float"} "total"] 1]]}
              [:stages 0 :filters 0 4]]
             ["an argument that is a list and not a clause"
              {:filters [[:> {} (field :type/Float "total") [1 2]]]}
              [:stages 0 :filters 0 3]]]]
      (testing what
        (is (=? {:type    ::lib.named-references/invalid-query
                 :message #"Invalid MBQL 5 query: .*Lib read it as null"
                 :errors  [{:path    path
                            :message "this is missing, or it is not a value that MBQL has: Lib read it as null"}]}
                (error #(->query {:stages [(assoc stage :source-table orders)]})))))))
  (testing "a nil that the query was written with is not an error"
    (is (=? {:stages [{:filters [[:= {} [:field {} "status"] nil]]}]}
            (->query {:stages [{:source-table orders
                                :filters      [[:= {} (field :type/Text "status") nil]]}]}))))
  (testing "with a nil that was written and one that was not, the error lists only the one that was not"
    (is (= [[:stages 0 :aggregation 0 2]]
           (error-paths #(->query {:stages [{:source-table orders
                                             :filters      [[:= {} (field :type/Text "status") nil]]
                                             :aggregation  [[:sum {}]]}]}))))))

(deftest ^:parallel added-nil-beside-removed-nil-test
  (testing "sanity check: Lib reads a nil options map as an empty one, so normalization removes that nil"
    (is (=? {:stages [{:aggregation [[:count {}]]}]}
            (->query {:stages [{"source-table" ["public" "orders"]
                                "aggregation"  [["count" nil]]}]}))))
  (testing "an added nil is an error, also when normalization removes a nil that the query was written with"
    (doseq [[what stage]
            [["a nil options map"
              {"aggregation" [["sum" {}] ["count" nil]]}]
             ["a nil in an order-by entry that is written twice: Lib removes the second entry"
              {"aggregation" [["sum" {}]]
               "breakout"    [["field" {"base-type" "type/Text"} "status"]]
               "order-by"    [["asc" {} ["coalesce" {} ["field" {"base-type" "type/Text"} "status"] nil]]
                              ["asc" {} ["coalesce" {} ["field" {"base-type" "type/Text"} "status"] nil]]]}]]]
      (testing what
        (is (= [[:stages 0 :aggregation 0 2]]
               (error-paths #(->query {:stages [(assoc stage "source-table" ["public" "orders"])]}))))))))

(deftest ^:parallel moved-nil-test
  (testing "a nil that was written is not an error when normalization moves it"
    (testing "a clause with no options map gets one, which moves its arguments up by one"
      (is (=? {:stages [{:filters [[:= {} [:field {} "status"] nil]]}]}
              (->query {:stages [{:source-table orders
                                  :filters      [["=" ["field" {"base-type" "type/Text"} "status"] nil]]}]})))
      (testing "also inside another clause with no options map"
        (is (=? {:stages [{:filters [[:and {}
                                      [:= {} [:field {} "status"] nil]
                                      [:> {} [:field {} "total"] 1]]]}]}
                (->query {:stages [{:source-table orders
                                    :filters      [["and"
                                                    ["=" ["field" {"base-type" "type/Text"} "status"] nil]
                                                    [">" ["field" {"base-type" "type/Float"} "total"] 1]]]}]})))))
    (testing "an order-by entry that is written twice is removed, which moves the entries after it"
      (let [status ["field" {"base-type" "type/Text"} "status"]]
        (is (=? {:stages [{:order-by [[:asc {} [:field {} "status"]]
                                      [:asc {} [:coalesce {} [:field {} "status"] nil]]]}]}
                (->query {:stages [{:source-table orders
                                    :order-by     [["asc" {} status]
                                                   ["asc" {} status]
                                                   ["asc" {} ["coalesce" {} status nil]]]}]})))))
    (testing "the map of template tags becomes a list"
      (is (=? {:stages [{:template-tags [{:name "x", :default ["a" nil]}]}]}
              (->query {:stages [{"native"        "SELECT {{x}}"
                                  "template-tags" {"x" {"name"         "x"
                                                        "display-name" "X"
                                                        "type"         "text"
                                                        "default"      ["a" nil]}}}]})))))
  (testing "an added nil has the path that it would have in the query as it was written"
    (doseq [[what filter-clause path]
            [["a clause with no options map, and an argument too few"
              ["between" ["field" {"base-type" "type/Float"} "total"] 1]
              [:stages 0 :filters 0 3]]
             ["options that are written as a list: the error is about them, and not about the argument after them"
              ["=" [] ["field" {"base-type" "type/Float"} "total"] 1]
              [:stages 0 :filters 0 1]]]]
      (testing what
        (is (= [path]
               (error-paths #(->query {:stages [{:source-table orders
                                                 :filters      [filter-clause]}]}))))))))

(deftest ^:parallel native-params-are-not-clauses-test
  (let [native-stage {"native" "SELECT ?, ?", "params" ["date" "2024-01-01"]}
        total        ["field" {"base-type" "type/Integer"} "total"]]
    (testing "sanity check: native params whose first element is the name of a clause are left as they are"
      (is (=? {:stages [{:lib/type :mbql.stage/native, :params ["date" "2024-01-01"]}
                        {:lib/type :mbql.stage/mbql}]}
              (->query {:stages [native-stage {"filters" [["=" {} total 1]]}]}))))
    (testing "with a mistake in another stage, the error is about the mistake, and not about the params"
      (is (= [[:stages 1 :filters 0 3]]
             (error-paths #(->query {:stages [native-stage {"filters" [["=" {} total]]}]})))))))

(deftest ^:parallel conflicting-types-test
  (testing "two refs to one column cannot disagree about its type"
    (is (=? {:type       ::lib.named-references/invalid-query
             :message    #".*Column \"total\" of table \[\"public\" \"orders\"\] has more than one :base-type.*"
             :table      ["public" "orders"]
             :column     "total"
             :base-types #{:type/Float :type/Integer}}
            (error #(->query {:stages [{:source-table orders
                                        :fields       [(field :type/Float "total")]
                                        :filters      [[:> {} (field :type/Integer "total") 1]]}]})))))
  #?(:clj
     (testing "also when schemas are not enforced, as in production: nothing else realizes the columns"
       (binding [mu.fn/*enforce* false]
         (is (=? {:type ::lib.named-references/invalid-query, :column "total"}
                 (error #(->query {:stages [{:source-table orders
                                             :fields       [(field :type/Float "total")]
                                             :filters      [[:> {} (field :type/Integer "total") 1]]}]})))))))
  (testing "the same name in two tables is two columns"
    (is (some? (->query {:stages [{:source-table orders
                                   :fields       [(field :type/Integer "id")
                                                  (field :type/BigInteger "id" {:join-alias "p"})]
                                   :joins        [(assoc-in products-join [:conditions 0 3]
                                                            (field :type/BigInteger "id" {:join-alias "p"}))]}]})))))

(deftest ^:parallel query->named-references-test
  (let [named-query {:stages [{:source-table orders
                               :joins        [products-join]
                               :aggregation  [[:sum {} (field :type/Float "total")]]
                               :breakout     [(field :type/Text "category" {:join-alias "p"})]}
                              {:filters [[:> {} (field :type/Float "sum") 100]]}]}
        back        (lib.named-references/query->named-references (->query named-query))]
    (testing "the tables are [schema table] pairs again, in a stage and in the stage of a join"
      (is (=? {:lib/type :mbql/query
               :stages   [{:lib/type     :mbql.stage/mbql
                           :source-table orders
                           :joins        [{:alias "p", :stages [{:source-table products}]}]
                           :aggregation  [[:sum {:lib/uuid string?} [:field {:base-type :type/Float} "total"]]]}
                          {:source-table (symbol "nil #_\"key is not present.\"")}]}
              back)))
    (testing "the database and the metadata provider that the pre-pass added are gone"
      (is (not (contains? back :database)))
      (is (not (contains? back :lib/metadata))))
    (testing "the result is MBQL with named references: the pre-pass takes it, and gives the same query again"
      (is (= back
             (lib.named-references/query->named-references (->query back)))))
    (testing "a query from JSON comes back normalized"
      (is (=? {:stages [{:source-table orders
                         :breakout     [[:field {:base-type :type/DateTime, :temporal-unit :month} "created_at"]]}]}
              (lib.named-references/query->named-references
               (->query {"stages" [{"source-table" ["public" "orders"]
                                    "breakout"     [["field"
                                                     {"base-type" "type/DateTime", "temporal-unit" "month"}
                                                     "created_at"]]}]})))))))

(deftest ^:parallel missing-metadata-test
  (testing "a query that needs metadata it does not carry is rejected, and the error says what is missing"
    (doseq [[what needs message stage]
            [["binning" :column-min-max #".*Binning column \"total\" needs its minimum and maximum.*"
              {:source-table orders
               :aggregation  [[:count {}]]
               :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]
             ["an implicit join" :foreign-key-target #".*needs the target of the foreign key.*"
              {:source-table orders
               :fields       [(field :type/Text "category" {:source-field 5})]}]
             ["a field ID" :column #".*refers to a column by ID.*"
              {:source-table orders
               :fields       [[:field {} 12]]}]
             ["a field ID in a join condition" :column #".*refers to a column by ID.*"
              {:source-table orders
               :joins        [(assoc-in products-join [:conditions 0 2] [:field {} 12])]}]
             ["a source card" :card #".*:source-card 3 needs the definition of that card.*"
              {:source-card 3}]
             ["a metric" :metric #".*needs the definition of that metric.*"
              {:source-table orders
               :aggregation  [[:metric {} 7]]}]
             ["a segment" :segment #".*needs the definition of that segment.*"
              {:source-table orders
               :filters      [[:segment {} 7]]}]
             ["a measure" :measure #".*needs the definition of that measure.*"
              {:source-table orders
               :aggregation  [[:measure {} 7]]}]
             ["a snippet" :snippet #".*needs the definition of a snippet.*"
              {:lib/type      :mbql.stage/native
               :native        "SELECT * FROM orders WHERE {{snippet: recent}}"
               :template-tags {"snippet: recent" {:type         :snippet
                                                  :name         "snippet: recent"
                                                  :display-name "Snippet: Recent"
                                                  :snippet-name "recent"
                                                  :snippet-id   1}}}]
             ["a card in a template tag" :card #".*Template tag \"#3\" needs the definition of a card.*"
              {:lib/type      :mbql.stage/native
               :native        "SELECT * FROM {{#3}}"
               :template-tags {"#3" {:type         :card
                                     :name         "#3"
                                     :display-name "#3"
                                     :card-id      3}}}]
             ["a field filter template tag, whose column Lib drops when it is a name ref" :column
              #".*Template tag \"status\" filters on a column.*"
              {:lib/type      :mbql.stage/native
               :native        "SELECT * FROM orders WHERE {{status}}"
               :template-tags {"status" {:type         :dimension
                                         :name         "status"
                                         :display-name "Status"
                                         :widget-type  :category
                                         :dimension    (field :type/Text "status")}}}]
             ["a temporal unit template tag" :column #".*Template tag \"unit\" filters on a column.*"
              {:lib/type      :mbql.stage/native
               :native        "SELECT {{unit}} FROM orders"
               :template-tags {"unit" {:type         :temporal-unit
                                       :name         "unit"
                                       :display-name "Unit"
                                       :dimension    (field :type/DateTime "created_at")}}}]]]
      (testing what
        (is (=? {:type    ::lib.named-references/missing-metadata
                 :needs   needs
                 :message message}
                (error #(->query {:stages [stage]}))))))))

(def ^:private orders-fields
  [{:table "orders", :name "id", :base-type :type/Integer}
   {:table "orders", :name "product_id", :base-type :type/Integer}
   {:table "orders", :name "total", :base-type :type/Float}])

(deftest ^:parallel metadata-columns-test
  (testing "a table whose columns the metadata lists gets those columns, and no placeholder"
    (let [query (->query {:stages [{:source-table orders
                                    :joins        [products-join]
                                    :filters      [[:> {} (field :type/Float "total") 100]]}]}
                         {:fields orders-fields})]
      (is (= [["id" :type/Integer]
              ["product_id" :type/Integer]
              ["total" :type/Float]]
             (columns query 1)))
      (testing "a table that it does not list keeps the columns that the query names, and the placeholder"
        (is (= #{["id" :type/Integer]
                 ["__columns_not_known__" :type/*]}
               (set (columns query 2)))))))
  (testing "a field that lists no :base-type gets the one from the query, or :type/* when the query does not name it"
    (let [query (->query {:stages [{:source-table orders
                                    :fields       [(field :type/Float "total")]}]}
                         {:fields [{:table "orders", :name "id"}
                                   {:table "orders", :name "total"}]})]
      (is (= [["id" :type/*]
              ["total" :type/Float]]
             (columns query 1))))))

(deftest ^:parallel metadata-json-test
  (testing "metadata parsed from JSON: string keys, in kebab-case or snake_case, with the other keys of Lib metadata"
    (let [query (->query {:stages [{:source-table orders}]}
                         {"tables" [{"name" "orders", "schema" "public", "display_name" "Orders"}]
                          "fields" [{"table" "orders", "name" "id", "base_type" "type/Integer"}
                                    {"table"         "orders"
                                     "name"          "total"
                                     "base-type"     "type/Float"
                                     "database_type" "float8"
                                     "fingerprint"   {"type" {"type/Number" {"min" 0, "max" 200}}}}]})]
      (is (=? {:id 1, :name "orders", :schema "public", :display-name "Orders"}
              (lib.metadata/table query 1)))
      (is (=? [{:name "id", :base-type :type/Integer, :effective-type :type/Integer, :table-id 1}
               {:name          "total"
                :base-type     :type/Float
                :database-type "float8"
                :fingerprint   {:type {:type/Number {:min 0, :max 200}}}}]
              (lib.metadata/fields query 1))))))

(deftest ^:parallel metadata-schema-test
  (let [named-query {:stages [{:source-table orders}]}]
    (testing "an entry with no :schema is about the table of that name in every schema"
      (is (= [["id" :type/Integer]]
             (columns (->query named-query {:fields [{:table "orders", :name "id", :base-type :type/Integer}]}) 1))))
    (testing "an entry with a :schema is about the table in that schema"
      (is (= [["id" :type/Integer]]
             (columns (->query named-query
                               {:fields [{:table "orders", :schema "public", :name "id", :base-type :type/Integer}
                                         {:table "orders", :schema "sales", :name "amount", :base-type :type/Float}]})
                      1)))
      (is (= [["__columns_not_known__" :type/*]]
             (columns (->query named-query
                               {:fields [{:table "orders", :schema "sales", :name "amount", :base-type :type/Float}]})
                      1))))))

(deftest ^:parallel metadata-checks-columns-test
  (testing "for a table whose columns the metadata lists, the names and the types of the refs are checked again"
    (is (=? {:type    ::lib.named-references/invalid-query
             :table   ["public" "orders"]
             :column  "totl"
             :columns ["id" "product_id" "total"]
             :message #".*Column \"totl\" is not a column of table \[\"public\" \"orders\"\] in the metadata.*"}
            (error #(->query {:stages [{:source-table orders
                                        :aggregation  [[:sum {} (field :type/Float "totl")]]}]}
                             {:fields orders-fields}))))
    (is (=? {:type       ::lib.named-references/invalid-query
             :table      ["public" "orders"]
             :column     "total"
             :base-types #{:type/Float :type/Integer}
             :message    #".*has :base-type :type/Float in the metadata, and a ref gives it :type/Integer.*"}
            (error #(->query {:stages [{:source-table orders
                                        :aggregation  [[:sum {} (field :type/Integer "total")]]}]}
                             {:fields orders-fields}))))))

(deftest ^:parallel invalid-metadata-test
  (let [named-query {:stages [{:source-table orders}]}]
    (doseq [[what metadata path]
            [["fields that are not a list" {:fields {:table "orders"}} [:fields]]
             ["a field with no table" {:fields [{:name "id"}]} [:fields 0 :table]]
             ["a key that Lib column metadata does not have" {:fields [{:table "orders", :name "id", :bogus 1}]} [:bogus]]
             ["a key that Lib table metadata does not have" {:tables [{:name "orders", :bogus 1}]} [:bogus]]]]
      (testing what
        (is (=? {:type ::lib.named-references/invalid-metadata, :errors [{:path path}]}
                (error #(->query named-query metadata))))))
    (testing "a :base-type that is not a type"
      (is (=? {:type    ::lib.named-references/invalid-metadata
               :message #".*Invalid metadata for column \"id\" of table \[\"public\" \"orders\"\].*Not a valid base type.*"}
              (error #(->query named-query {:fields [{:table "orders", :name "id", :base-type "type/Nope"}]})))))
    (testing "a column that is listed twice"
      (is (=? {:type    ::lib.named-references/invalid-metadata
               :column  "id"
               :message #".*lists column \"id\" of table \[\"public\" \"orders\"\] more than once.*"}
              (error #(->query named-query {:fields [{:table "orders", :name "id"}
                                                     {:table "orders", :name "id"}]})))))))

(deftest ^:parallel metadata-binning-test
  (let [named-query {:stages [{:source-table orders
                               :aggregation  [[:count {}]]
                               :breakout     [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]}]
    (testing "binning needs the minimum and the maximum of the column, which the metadata can give as its fingerprint"
      (is (some? (->query named-query
                          {:fields [{:table       "orders"
                                     :name        "total"
                                     :base-type   :type/Float
                                     :fingerprint {:type {:type/Number {:min 0, :max 200}}}}]}))))
    (testing "listing the column is not enough"
      (is (=? {:type ::lib.named-references/missing-metadata, :needs :column-min-max}
              (error #(->query named-query {:fields orders-fields})))))))

(deftest ^:parallel binning-settings-test
  (testing "the default binning strategy reads the number of bins from a setting, and a query with named references comes
           with no settings: its metadata provider has the defaults of Metabase for binning, and no other setting"
    (let [query (->query {:stages [{:source-table orders}]})]
      (is (= 8
             (lib.metadata/setting query :breakout-bins-num)))
      (is (= 10.0
             (lib.metadata/setting query :breakout-bin-width)))
      (is (nil? (lib.metadata/setting query :start-of-week)))
      (is (nil? (lib.metadata/setting query :report-timezone))))))

(deftest ^:parallel settings-test
  (let [named-query {:stages [{:source-table orders}]}
        ->query     (fn [settings]
                      (lib.named-references/named-references->query named-query database nil settings))]
    (testing "the metadata provider of the query answers with the settings that the pre-pass is given"
      (let [query (->query {:start-of-week :monday, :report-timezone "America/New_York"})]
        (is (= :monday
               (lib.metadata/setting query :start-of-week)))
        (is (= "America/New_York"
               (lib.metadata/setting query :report-timezone)))
        (testing "and Lib takes the start of the week from there"
          (is (= {:start-of-week :monday}
                 (lib.date-time/config query))))
        (testing "the defaults for binning are still there"
          (is (= 8
                 (lib.metadata/setting query :breakout-bins-num))))))
    (testing "without a start of the week, Lib takes Sunday"
      (is (= {:start-of-week :sunday}
             (lib.date-time/config (->query nil))
             (lib.date-time/config (->query {:report-timezone "UTC"})))))
    (testing "two queries with other settings are not the same query"
      (is (= (->query {:start-of-week :monday})
             (->query {:start-of-week :monday})))
      (is (not= (->query {:start-of-week :monday})
                (->query {:start-of-week :tuesday}))))))

(deftest ^:parallel metadata-binning-join-column-test
  (testing "binning a column of a join needs the fingerprint of that column, not of a column of that name in another table"
    (let [named-query    {:stages [{:source-table orders
                                    :joins        [products-join]
                                    :aggregation  [[:count {}]]
                                    :breakout     [(field :type/Float "total" {:join-alias "p"
                                                                               :binning    {:strategy :num-bins, :num-bins 10}})]}]}
          total          {:name        "total"
                          :base-type   :type/Float
                          :fingerprint {:type {:type/Number {:min 0, :max 200}}}}
          orders-total   (assoc total :table "orders")
          products-total (assoc total :table "products")]
      (testing "sanity check: with the fingerprint on the column of the joined table, the pre-pass takes the query"
        (is (some? (->query named-query {:fields [{:table "products", :name "id", :base-type :type/Integer}
                                                  products-total]}))))
      (is (=? {:type ::lib.named-references/missing-metadata, :needs :column-min-max}
              (error #(->query named-query {:fields (conj (pop orders-fields) orders-total)})))))))

(deftest ^:parallel binning-later-stage-test
  (testing "a binned ref that reads from a stage is left to the query processor, which knows what that stage returns"
    (is (some? (->query {:stages [{:source-table orders
                                   :fields       [(field :type/Float "total")]}
                                  {:aggregation [[:count {}]]
                                   :breakout    [(field :type/Float "total" {:binning {:strategy :num-bins, :num-bins 10}})]}]}
                        {:fields [{:table       "orders"
                                   :name        "total"
                                   :base-type   :type/Float
                                   :fingerprint {:type {:type/Number {:min 0, :max 200}}}}]})))))

(deftest ^:parallel join-alias-test
  (let [named-query (fn [join-alias]
                      {:stages [{:source-table orders
                                 :fields       [(field :type/Integer "id")]
                                 :joins        [(assoc-in products-join [:conditions 0 3]
                                                          (field :type/Integer "id" {:join-alias join-alias}))]}]})]
    (testing "sanity check: the condition of a join names its own join"
      (is (some? (->query (named-query "p")))))
    (testing "a join condition that names a join that does not exist is an error: Lib would read a column of the source"
      (is (=? {:type       ::lib.named-references/invalid-query
               :join-alias "pp"
               :message    #".*Join \"p\" refers to a column of join \"pp\".*"}
              (error #(->query (named-query "pp"))))))
    (testing "a join condition can name another join of its stage"
      (is (some? (->query (update-in (named-query "p") [:stages 0 :joins] conj
                                     {:alias      "r"
                                      :stages     [{:source-table ["public" "reviews"]}]
                                      :conditions [[:= {}
                                                    (field :type/Integer "id" {:join-alias "p"})
                                                    (field :type/Integer "product_id" {:join-alias "r"})]]})))))))

(defn- orders-join
  "A join `o` from `products` to `orders`, whose one stage is `join-stage` on `orders`, and which returns `fields`."
  [join-stage fields]
  {:alias      "o"
   :stages     [(assoc join-stage :source-table orders)]
   :conditions [[:= {}
                 (field :type/Integer "id")
                 (field :type/Integer "product_id" {:join-alias "o"})]]
   :fields     fields})

(deftest ^:parallel join-stage-output-columns-test
  (testing "a ref to a column that the one stage of a join makes itself is not a ref to a column of the join's table"
    (doseq [[what join] [["an aggregation"
                          (orders-join {:aggregation [[:count {}]]
                                        :breakout    [(field :type/Integer "product_id")]}
                                       [(field :type/Integer "count" {:join-alias "o"})])]
                         ["an expression"
                          (orders-join {:expressions [[:* {:lib/expression-name "double"} (field :type/Float "total") 2]]
                                        :fields      [(field :type/Integer "product_id") [:expression {} "double"]]}
                                       [(field :type/Float "double" {:join-alias "o"})])]]]
      (testing what
        (let [query (->query {:stages [{:source-table products
                                        :joins        [join]
                                        :fields       [(field :type/Integer "id")]}]}
                             {:fields orders-fields})]
          (testing "the metadata lists the columns of the join's table, and the column is not one of them"
            (is (= [["id" :type/Integer]
                    ["product_id" :type/Integer]
                    ["total" :type/Float]]
                   (columns query 2))))))))
  (testing "an aggregation of a join stage with the name of a column of the join's table has its own type"
    (let [query (->query {:stages [{:source-table products
                                    :joins        [(orders-join {:aggregation [[:sum {:name "total"} (field :type/Float "total")]]
                                                                 :breakout    [(field :type/Integer "product_id")]}
                                                                [(field :type/Decimal "total" {:join-alias "o"})])]
                                    :fields       [(field :type/Integer "id")]}]})]
      (is (= #{["product_id" :type/Integer]
               ["total" :type/Float]
               ["__columns_not_known__" :type/*]}
             (set (columns query 2)))))))

(defn- with-implicit-fields
  "Give the first stage of `query` the `:fields` that the query processor would: every column of its table that the
  metadata knows."
  [query]
  (update-in query [:stages 0]
             (fn [{:keys [source-table], :as stage}]
               (assoc stage
                      :fields                    (vec (for [column (lib.metadata/fields query source-table)]
                                                        [:field
                                                         {:lib/uuid (str (random-uuid)), :base-type (:base-type column)}
                                                         (:id column)]))
                      :qp/added-implicit-fields? true))))

(deftest ^:parallel select-all-when-columns-unknown-test
  (let [query (with-implicit-fields
                (->query {:stages [{:source-table orders
                                    :filters      [[:> {} (field :type/Float "total") 100]]}]}))]
    (testing "sanity check: the implicit :fields are the column that the query names, and the placeholder"
      (is (=? [[:field {} pos-int?]
               [:field {} pos-int?]]
              (get-in query [:stages 0 :fields]))))
    (testing "implicit :fields from a table whose columns are not known are dropped"
      (is (=? {:stages [{:source-table              1
                         :filters                   [[:> {} [:field {} "total"] 100]]
                         :fields                    (symbol "nil #_\"key is not present.\"")
                         :qp/added-implicit-fields? (symbol "nil #_\"key is not present.\"")}]}
              (lib.named-references/select-all-when-columns-unknown query))))
    (testing ":fields that the query lists are left alone"
      (let [query (->query {:stages [{:source-table orders
                                      :fields       [(field :type/Float "total")]}]})]
        (is (= query
               (lib.named-references/select-all-when-columns-unknown query)))))
    (testing "a stage that refers to the placeholder column some other way needs the list of columns"
      (is (=? {:type    ::lib.named-references/missing-metadata
               :needs   :column-list
               :table   ["public" "orders"]
               :message #".*needs the list of columns of table \[\"public\" \"orders\"\].*"}
              (error #(lib.named-references/select-all-when-columns-unknown
                       (update-in query [:stages 0] dissoc :qp/added-implicit-fields?))))))))
