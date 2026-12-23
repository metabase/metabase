(ns metabase-enterprise.table-remapping.sql-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.sql :as table-remapping.sql]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- driver-loadable?
  "Whether the driver `engine` is on the classpath of this test run."
  [engine]
  (try
    (driver/the-initialized-driver engine)
    true
    (catch Throwable _
      false)))

(defn- rewritten
  "`sql` on `database`, in which the tables `copies`, `[schema table]` pairs, are copied to `ws.<schema>__<table>`."
  [{:keys [engine] :as database} copies sql]
  (let [copies (into {} (for [[schema table] copies]
                          [{:schema schema :table table}
                           {:schema "ws" :table (str schema "__" table)}]))]
    (table-remapping.sql/rewrite-sql engine sql (table-remapping.sql/table-replacements engine database copies))))

(defn- tables-read
  "The `[schema table]` of each table that `sql` reads once it is rewritten as [[rewritten]] does."
  [{:keys [engine] :as database} copies sql]
  (mapv (juxt :schema :table)
        (sql-tools/referenced-tables-raw engine (rewritten database copies sql))))

(deftest sql-that-does-not-parse-is-refused-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot parse"
                                  (rewritten database [["public" "orders"]] "SELECT FROM WHERE ((")))]
      (is (= qp.error-type/qp (:type (ex-data e)))))))

(deftest name-without-schema-is-in-default-schema-test
  (doseq [[engine default details] [[:postgres "public" {}]
                                    [:redshift "public" {}]
                                    [:sqlserver "dbo" {:db "appdata"}]
                                    [:clickhouse "appdata" {:dbname "appdata"}]]
          :when (driver-loadable? engine)]
    (testing engine
      (mt/with-temp [:model/Database database {:engine engine :details details :default_schema default}]
        (let [tables-read #(tables-read database [[default "orders"]] %)
              copy        ["ws" (str default "__orders")]]
          (is (= [copy] (tables-read "SELECT orders.id FROM orders")))
          (is (= [copy] (tables-read (str "SELECT id FROM " default ".orders"))))
          (is (= [["sales" "orders"]] (tables-read "SELECT orders.id FROM sales.orders")))
          (is (= [] (tables-read "WITH orders AS (SELECT 1 AS id) SELECT id FROM orders"))))))))

(deftest name-without-schema-that-may-be-copied-table-is-refused-test
  (mt/with-temp [:model/Database {db-id :id :as database} {:engine :postgres :default_schema "public"}]
    (let [tables-read #(tables-read database [["sales" "orders"]] %)]
      (testing "the query names no table without its schema"
        (is (= [["ws" "sales__orders"]] (tables-read "SELECT orders.id FROM sales.orders")))
        (is (= [["archive" "orders"]] (tables-read "SELECT orders.id FROM archive.orders")))
        (is (= [[nil "people"]] (tables-read "SELECT orders.id FROM people AS orders"))))
      (testing "the query names a table without its schema, and no table of that name is known in the default schema"
        (doseq [sql ["SELECT id FROM orders" "SELECT id FROM ORDERS"
                     "SELECT 1 WHERE EXISTS (SELECT 1 FROM \"orders\")"]]
          (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"orders without its schema.*sales\.orders"
                                        (tables-read sql)))]
            (is (= qp.error-type/invalid-query (:type (ex-data e)))))))
      (testing "the default schema has a table of that name"
        (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "orders" :active true}]
          (is (= [[nil "orders"]] (tables-read "SELECT id FROM orders")))))
      (testing "a table of the default schema whose name differs in case is another table"
        (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "Orders" :active true}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (tables-read "SELECT id FROM orders")))))
      (testing "a table of the default schema that is gone does not count"
        (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "orders" :active false}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (tables-read "SELECT id FROM orders"))))))
    (testing "a copied table of the default schema comes before one of another schema"
      (is (= [["ws" "public__orders"]]
             (tables-read database [["sales" "orders"] ["public" "orders"]] "SELECT id FROM orders"))))))

(deftest names-of-copied-tables-that-differ-only-in-case-are-refused-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (doseq [[what copies sqls]
            [["a table of the default schema, and one of another schema"
              [["public" "Orders"] ["sales" "orders"]]
              ["SELECT * FROM orders" "SELECT * FROM Orders" "SELECT * FROM ORDERS" "SELECT * FROM \"orders\""]]
             ["the same, with the cases swapped"
              [["public" "orders"] ["sales" "Orders"]]
              ["SELECT * FROM \"Orders\"" "SELECT * FROM ORDERS"]]
             ["two tables of the default schema"
              [["public" "orders"] ["public" "Orders"]]
              ["SELECT * FROM ORDERS" "SELECT * FROM orders"]]]]
      (testing what
        (doseq [sql sqls]
          (testing sql
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema" (rewritten database copies sql)))))
        (testing "with its schema, each is its own copy"
          (doseq [[schema table] copies]
            (is (= (format "SELECT * FROM \"ws\".\"%s__%s\"" schema table)
                   (rewritten database copies (format "SELECT * FROM \"%s\".\"%s\"" schema table))))))))))

(deftest table-name-differing-only-in-case-from-copied-one-is-not-rewritten-test
  (testing "Orders is copied, and orders is another table, which Metabase may not know"
    (doseq [[engine default sqls]
            [[:postgres "public" ["SELECT * FROM orders" "SELECT * FROM Orders" "SELECT * FROM public.orders"
                                  "SELECT * FROM public.Orders" "SELECT * FROM \"orders\""]]
             [:clickhouse "default" ["SELECT * FROM orders" "SELECT * FROM default.orders" "SELECT * FROM ORDERS"
                                     "SELECT * FROM \"orders\""]]]
            :when (driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema default}]
          (doseq [sql sqls]
            (is (= sql (rewritten database [[default "Orders"]] sql))))
          (testing "the copied table is still replaced"
            (doseq [table ["\"Orders\"" (str default ".\"Orders\"")]]
              (is (= (format "SELECT * FROM \"ws\".\"%s__Orders\"" default)
                     (str/replace (rewritten database [[default "Orders"]] (str "SELECT * FROM " table))
                                  " ws." " \"ws\".")))))))))
  (testing "where case does not always decide, a name in another case is still the copied table"
    (doseq [engine [:redshift :sqlserver]
            :when  (driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema "dbo"}]
          (is (str/includes? (rewritten database [["dbo" "Orders"]] "SELECT * FROM dbo.orders") "dbo__Orders")))))))

(deftest copied-table-of-default-schema-written-in-another-case-is-refused-test
  (testing "on SQL Server and Redshift, dbo and DBO are one schema, so a known table dbo.kpi may be the copied DBO.kpi"
    (doseq [[engine default recorded] [[:redshift "public" "Public"] [:sqlserver "dbo" "DBO"]]
            :when (driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema default}
                       :model/Table    _        {:db_id (:id database) :schema default :name "kpi" :active true}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (rewritten database [[recorded "kpi"]] "SELECT * FROM kpi"))))))))

(deftest name-without-schema-runs-when-warehouse-looks-only-in-default-schema-test
  (when (driver-loadable? :clickhouse)
    (mt/with-temp [:model/Database database {:engine :clickhouse :details {:dbname "appdata"} :default_schema "appdata"}]
      (let [rewritten (fn [database sql]
                        (rewritten database [["sales" "orders"] ["appdata" "people"]] sql))
            refused?  (fn [database]
                        (try
                          (rewritten database "SELECT orders.id FROM orders")
                          false
                          (catch clojure.lang.ExceptionInfo e
                            (= qp.error-type/invalid-query (:type (ex-data e))))))]
        (testing "a copied table of another schema is not what the name means, also when Metabase knows no other table"
          (is (= "SELECT orders.id FROM orders" (rewritten database "SELECT orders.id FROM orders"))))
        (testing "the copied tables are still replaced"
          (is (= "SELECT * FROM \"ws\".\"sales__orders\"" (rewritten database "SELECT * FROM sales.orders")))
          (is (= "SELECT * FROM \"ws\".\"appdata__people\"" (rewritten database "SELECT * FROM people"))))
        (testing "the name is refused when it is not certain which schema the connection uses"
          (are [changes] (refused? (merge database changes))
            {:default_schema nil}
            ;; sync has not run since the connection changed
            {:default_schema "elsewhere"}
            {:details {:dbname "elsewhere"}}
            ;; the connection does not use this older spelling
            {:details {:db "appdata"}}
            {:details {:dbname "appdata" :additional-options "database=sales"}}))
        (testing "a transform runs on the write connection"
          (mt/with-premium-features #{:writable-connection}
            (let [database (assoc database :write_data_details {:dbname "sales"})]
              (is (not (refused? database)))
              (is (driver.conn/with-transform-connection (refused? database))))))
        (testing "a name that differs only in case from a copied table of the default schema is refused"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (table-remapping.sql/rewrite-sql
                                 :clickhouse "SELECT * FROM orders"
                                 (table-remapping.sql/table-replacements
                                  :clickhouse database
                                  {{:schema "appdata" :table "Orders"} {:schema "ws" :table "a"}
                                   {:schema "sales" :table "orders"}   {:schema "ws" :table "b"}})))))))))

(deftest column-qualifiers-follow-copy-however-query-names-table-test
  (doseq [[engine default] [[:h2 "PUBLIC"] [:postgres "public"]]]
    (testing engine
      (mt/with-temp [:model/Database database {:engine engine :default_schema default}]
        (let [rewritten #(rewritten database [[default "kpi"]] %)
              copy      (str "\"" default "__kpi\"")]
          (testing "the copy is quoted: its names are stored as the warehouse has them"
            (is (= (format "SELECT %1$s.v FROM \"ws\".%1$s" copy)
                   (rewritten (format "SELECT \"kpi\".v FROM \"%s\".\"kpi\"" default))
                   (rewritten (format "SELECT kpi.v FROM %s.kpi" default))
                   (rewritten "SELECT kpi.v FROM kpi"))))
          (testing "with and without the schema in one statement"
            (is (= (format "SELECT %1$s.v FROM \"ws\".%1$s UNION ALL SELECT %1$s.v FROM \"ws\".%1$s" copy)
                   (rewritten (format "SELECT kpi.v FROM %s.kpi UNION ALL SELECT kpi.v FROM kpi" default))))))))))
