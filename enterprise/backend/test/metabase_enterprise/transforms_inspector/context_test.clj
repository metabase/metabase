(ns metabase-enterprise.transforms-inspector.context-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.context :as context]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------------- Private fn access --------------------------------------------------

(def ^:private normalize-column-name   @#'context/normalize-column-name)
(def ^:private parse-joined-column-name @#'context/parse-joined-column-name)
(def ^:private match-columns-by-name    @#'context/match-columns-by-name)

;;; -------------------------------------------------- normalize-column-name --------------------------------------------------

(deftest ^:parallel normalize-column-name-test
  (testing "lowercases"
    (is (= "userid" (normalize-column-name "UserId")))
    (is (= "total" (normalize-column-name "TOTAL"))))
  (testing "strips underscores and hyphens"
    (is (= "userid" (normalize-column-name "user_id")))
    (is (= "userid" (normalize-column-name "user-id")))
    (is (= "userid" (normalize-column-name "User_Id")))
    (is (= "userid" (normalize-column-name "USER-ID"))))
  (testing "nil returns nil"
    (is (nil? (normalize-column-name nil)))))

;;; -------------------------------------------------- parse-joined-column-name --------------------------------------------------

(deftest ^:parallel parse-joined-column-name-test
  (testing "parses Alias__field pattern"
    (is (= {:alias "Products" :field-name "price"}
           (parse-joined-column-name "Products__price")))
    (is (= {:alias "Users" :field-name "created_at"}
           (parse-joined-column-name "Users__created_at"))))
  (testing "parses multi-word alias"
    (is (= {:alias "My_Table" :field-name "col"}
           (parse-joined-column-name "My_Table__col"))))
  (testing "returns nil for non-joined names"
    (is (nil? (parse-joined-column-name "price")))
    (is (nil? (parse-joined-column-name "products_price")))
    (is (nil? (parse-joined-column-name nil)))))

;;; -------------------------------------------------- match-columns-by-name --------------------------------------------------

(deftest ^:parallel match-columns-by-name-basic-test
  (let [sources [{:table_id 1 :table_name "orders"
                  :fields [{:name "id" :id 10} {:name "total" :id 11} {:name "product_id" :id 12}]}
                 {:table_id 2 :table_name "products"
                  :fields [{:name "id" :id 20} {:name "price" :id 21} {:name "category" :id 22}]}]
        join-structure [{:alias "Products" :source-table 2}]]
    (testing "matches joined column by Alias__field pattern"
      (let [target {:table_id 3 :table_name "result"
                    :fields [{:name "Products__price" :id 30}]}
            matches (seq (match-columns-by-name sources target join-structure))]
        (is (some? matches))
        (let [m (first matches)]
          (is (= "Products__price" (:name (:output-field m))))
          (is (= 2 (:source-table-id (first (:input-columns m))))))))
    (testing "matches plain column by name"
      (let [target {:table_id 3 :table_name "result"
                    :fields [{:name "total" :id 31}]}
            matches (seq (match-columns-by-name sources target join-structure))]
        (is (some? matches))
        (is (= "total" (:name (:output-field (first matches)))))
        (is (= 1 (:source-table-id (first (:input-columns (first matches))))))))
    (testing "no match for unrecognized columns"
      (let [target {:table_id 3 :table_name "result"
                    :fields [{:name "xyz_unknown" :id 40}]}]
        (is (empty? (match-columns-by-name sources target join-structure)))))))

(deftest ^:parallel match-columns-by-name-case-insensitive-test
  (let [sources [{:table_id 1 :table_name "t1"
                  :fields [{:name "USER_ID" :id 10}]}]
        join-structure []]
    (testing "matches case-insensitively (ignoring underscores/hyphens)"
      (let [target {:table_id 2 :table_name "t2"
                    :fields [{:name "user-id" :id 20}]}
            matches (seq (match-columns-by-name sources target join-structure))]
        (is (some? matches))
        (is (= "user-id" (:name (:output-field (first matches)))))))))

(deftest ^:parallel match-columns-by-name-multiple-sources-test
  (let [sources [{:table_id 1 :table_name "orders"
                  :fields [{:name "total" :id 10}]}
                 {:table_id 2 :table_name "products"
                  :fields [{:name "total" :id 20}]}]
        join-structure []]
    (testing "when same column name exists in multiple sources, both appear as input-columns"
      (let [target {:table_id 3 :table_name "result"
                    :fields [{:name "total" :id 30}]}
            matches (seq (match-columns-by-name sources target join-structure))
            m (first matches)]
        (is (some? m))
        (is (= 2 (count (:input-columns m))))))))

;;; -------------------------------------------------- extract-sources --------------------------------------------------

(defn- simple-orders-query
  "Build a simple query against the orders table."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :orders)))))

(defn- joined-orders-products-query
  "Build a LEFT JOIN query between orders and products."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (-> (lib/join-clause
                       (lib.metadata/table mp (mt/id :products))
                       [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                               (-> (lib.metadata/field mp (mt/id :products :id))
                                   (lib/with-join-alias "Products")))])
                      (lib/with-join-alias "Products")
                      (lib/with-join-fields :all))))))

(defn- native-orders-query
  "Build a native-only MBQL 5 query selecting from the orders table."
  []
  (lib/native-query (mt/metadata-provider) "SELECT * FROM ORDERS"))

(deftest extract-sources-mbql-test
  (testing "MBQL: extracts source table from simple query"
    (let [transform {:source {:type :query :query (simple-orders-query)}
                     :name   "test"}
          sources   (context/extract-sources transform)]
      (is (seq sources))
      (is (= 1 (count sources)))
      (let [s (first sources)]
        (is (= (mt/id :orders) (:table-id s)))
        (is (string? (:table-name s)))
        (is (= (mt/id) (:db-id s)))))))

(deftest ^:parallel ^:mb/driver-tests extract-sources-mbql-with-joins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "MBQL: extracts multiple source tables from joined query"
      (let [transform {:source {:type :query :query (joined-orders-products-query)}
                       :name   "test"}
            sources   (context/extract-sources transform)
            table-ids (set (map :table-id sources))]
        (is (>= (count sources) 2))
        (is (contains? table-ids (mt/id :orders)))
        (is (contains? table-ids (mt/id :products)))))))

(deftest extract-sources-native-test
  (testing "Native: extracts source tables from SQL query"
    (let [transform {:source {:type :query :query (native-orders-query)}
                     :name   "test"}
          sources   (context/extract-sources transform)]
      (is (seq sources))
      (is (= (mt/id :orders) (:table-id (first sources))))
      (is (= (mt/id) (:db-id (first sources)))))))

(deftest extract-sources-native-with-joins-test
  (testing "Native: extracts multiple source tables from SQL with JOIN"
    (let [transform {:source {:type :query
                              :query (lib/native-query (mt/metadata-provider)
                                                       "SELECT * FROM ORDERS JOIN PRODUCTS ON ORDERS.PRODUCT_ID = PRODUCTS.ID")}
                     :name   "test"}
          sources   (context/extract-sources transform)
          table-ids (set (map :table-id sources))]
      (is (>= (count sources) 2))
      (is (contains? table-ids (mt/id :orders)))
      (is (contains? table-ids (mt/id :products))))))

(deftest extract-sources-python-test
  (testing "Python: extracts source tables from source-tables vec"
    (let [transform {:source {:type           :python
                              :source-tables  [{:alias "orders" :table_id (mt/id :orders)}]
                              :source-database (mt/id)
                              :body           "pass"}
                     :name   "test"}
          sources   (context/extract-sources transform)]
      (is (seq sources))
      (is (= (mt/id :orders) (:table-id (first sources))))
      (is (= (mt/id) (:db-id (first sources)))))))

(deftest extract-sources-python-multiple-tables-test
  (testing "Python: extracts multiple source tables"
    (let [transform {:source {:type           :python
                              :source-tables  [{:alias "orders"   :table_id (mt/id :orders)}
                                               {:alias "products" :table_id (mt/id :products)}]
                              :source-database (mt/id)
                              :body           "pass"}
                     :name   "test"}
          sources   (context/extract-sources transform)
          table-ids (set (map :table-id sources))]
      (is (= 2 (count sources)))
      (is (contains? table-ids (mt/id :orders)))
      (is (contains? table-ids (mt/id :products))))))

;;; -------------------------------------------------- build-context integration --------------------------------------------------

(deftest build-context-mbql-sources-test
  (testing "build-context extracts source tables from MBQL query"
    (let [transform {:id     1
                     :source {:type :query
                              :query (simple-orders-query)}
                     :target {:schema "nonexistent" :name "nonexistent_table" :type "table"}
                     :name   "test"}
          ctx (context/build-context transform)]
      (is (= :mbql (:source-type ctx)))
      (is (seq (:sources ctx)))
      (is (= (mt/id :orders) (:table_id (first (:sources ctx)))))
      (testing "source fields are populated"
        (is (seq (:fields (first (:sources ctx)))))))))

(deftest build-context-not-run-test
  (testing "build-context returns nil target when target table doesn't exist"
    (let [transform {:id     1
                     :source {:type :query
                              :query (simple-orders-query)}
                     :target {:schema "nonexistent" :name "nonexistent_table" :type "table"}
                     :name   "test"}
          ctx (context/build-context transform)]
      (is (nil? (:target ctx)))
      (is (false? (:has-column-matches? ctx))))))

(deftest ^:parallel ^:mb/driver-tests build-context-with-joins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "build-context extracts join structure from MBQL query with LEFT JOIN"
      (let [transform {:id     1
                       :source {:type :query
                                :query (joined-orders-products-query)}
                       :target {:schema "nonexistent" :name "nonexistent_table" :type "table"}
                       :name   "test"}
            ctx (context/build-context transform)]
        (is (true? (:has-joins? ctx)))
        (is (= 1 (count (:join-structure (:mbql-context ctx)))))
        (let [join (first (:join-structure (:mbql-context ctx)))]
          (is (= :left-join (:strategy join)))
          (is (= "Products" (:alias join)))
          (is (= (mt/id :products) (:source-table join))))
        (testing "visited-fields includes join fields"
          (is (seq (get-in ctx [:visited-fields :all]))))
        (testing "multiple source tables detected"
          (is (>= (count (:sources ctx)) 2)))))))

(deftest ^:parallel build-context-native-refused-joins-test
  (mt/test-driver :h2
    (testing "a native comma join under WHERE keeps its joins without step queries, and matches columns"
      (let [products-table (t2/select-one :model/Table :id (mt/id :products))
            transform      {:id     1
                            :source {:type  :query
                                     :query (lib/native-query
                                             (mt/metadata-provider)
                                             "SELECT p.* FROM ORDERS o, PRODUCTS p WHERE p.ID = o.PRODUCT_ID")}
                            :target {:schema (:schema products-table)
                                     :name   (:name products-table)
                                     :type   "table"}
                            :name   "test"}
            ctx            (context/build-context transform)]
        (is (=? {:has-joins?          true
                 :has-column-matches? true
                 :native-context      {:from-count-sql nil
                                       :join-structure [{:strategy :cross-join, :alias "P", :step-sql nil}]}}
                ctx))))))

(deftest ^:parallel ^:mb/driver-tests build-context-column-matches-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "build-context populates column-matches when target exists"
      ;; Use products table as a fake target to avoid running a transform
      (let [products-table (t2/select-one :model/Table :id (mt/id :products))
            transform {:id     1
                       :source {:type :query
                                :query (joined-orders-products-query)}
                       :target {:schema (:schema products-table)
                                :name   (:name products-table)
                                :type   "table"}
                       :name   "test"}
            ctx (context/build-context transform)]
        (is (some? (:target ctx)))
        (is (true? (:has-column-matches? ctx)))
        (is (seq (:column-matches ctx)))
        (testing "column matches have expected structure"
          (let [m (first (:column-matches ctx))]
            (is (map? (:output-field m)))
            (is (string? (:name (:output-field m))))
            (is (seq (:input-columns m)))))))))
