(ns metabase.lib.named-references-test
  (:require
   #?@(:clj  ([metabase.util.malli.fn :as mu.fn])
       :cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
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
  (testing "a clause with no options map"
    (is (=? {:errors [{:path [:stages 0 :aggregation 0 1], :message "end of input"}]}
            (error #(->query {:stages [{:source-table orders
                                        :aggregation  [[:count]]}]})))))
  (testing "every message is a string, also the ones that Lib's schemas translate when they are shown"
    (let [{:keys [errors]} (error #(->query {:stages [{:source-table orders
                                                       :aggregation  [[:summ {} (field :type/Float "total")]]}]}))]
      (is (=? [{:path [:stages 0 :aggregation 0], :message "not a known MBQL clause"}
               {:path [:stages 0 :aggregation 0], :message string?}]
              errors)))))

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
                                                  :snippet-id   1}}}]]]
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
