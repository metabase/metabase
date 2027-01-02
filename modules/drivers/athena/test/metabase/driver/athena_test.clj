(ns ^:mb/driver-tests metabase.driver.athena-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.athena-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.athena :as athena]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.date-time-zone-functions-test :as qp-test.date-time-zone-functions-test]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection DatabaseMetaData ResultSet ResultSetMetaData SQLException)))

(set! *warn-on-reflection* true)

(def ^:private nested-schema
  [{:_col0 "key\tint\t"}
   {:_col0 "data\tstruct<name:string>\t"}])

(def ^:private flat-schema-columns
  [{:column_name "id", :type_name  "string"}
   {:column_name "ts", :type_name "string"}])

(def ^:private upper-case-schema-columns
  [{:column_name "id", :type_name "string"}
   {:column_name "ts", :type_name "STRING"}])

(defn- empty-metadata-result-set []
  (reify ResultSet
    (getMetaData [_]
      (reify ResultSetMetaData
        (getColumnCount [_] 0)))
    (next [_] false)
    (close [_])))

(deftest ^:parallel get-columns-literal-patterns-test
  (doseq [[schema table expected-schema expected-table]
          [[nil nil nil nil]
           ["database" "birds" "database" "birds"]
           ["database_name" "birds_seen" "database\\_name" "birds\\_seen"]
           ["db%name" "birds\\seen" "db\\%name" "birds\\\\seen"]]]
    (let [called   (atom nil)
          metadata (reify DatabaseMetaData
                     (getSearchStringEscape [_] "\\")
                     (getColumns [_ catalog schema-pattern table-pattern column-pattern]
                       (reset! called [catalog schema-pattern table-pattern column-pattern])
                       (empty-metadata-result-set)))]
      (is (empty? (#'athena/get-columns metadata "AwsDataCatalog" schema table)))
      (is (= ["AwsDataCatalog" expected-schema expected-table nil] @called)))))

(deftest ^:parallel get-tables-literal-schema-test
  (doseq [[schema expected] [[nil nil] ["database_name%" "database!_name!%"]]]
    (let [called   (atom nil)
          metadata (reify DatabaseMetaData
                     (getSearchStringEscape [_] "!")
                     (getTables [_ catalog schema-pattern table-pattern types]
                       (reset! called [catalog schema-pattern table-pattern (vec types)])
                       (empty-metadata-result-set)))]
      (is (empty? (#'athena/get-tables metadata schema "AwsDataCatalog")))
      (is (= ["AwsDataCatalog" expected "%" ["TABLE" "VIEW"]] @called)))))

(driver/register! ::metadata-test :parent :athena)

(defmethod sql-jdbc.execute/do-with-connection-with-options ::metadata-test
  [_driver {:keys [connection]} _options f]
  (f connection))

(deftest ^:parallel fast-active-tables-uses-configured-database-test
  (testing "when dbname is set, table discovery reads that database and does not list schemas"
    (let [schemas-called (atom false)
          tables-called  (atom nil)
          metadata       (reify DatabaseMetaData
                           (getSchemas [_ _catalog _pattern]
                             (reset! schemas-called true)
                             (empty-metadata-result-set))
                           (getSchemas [_]
                             (reset! schemas-called true)
                             (empty-metadata-result-set)))]
      (mt/with-dynamic-fn-redefs [athena/get-tables
                                  (fn [_metadata schema catalog]
                                    (reset! tables-called [schema catalog])
                                    [{:table_name "orders" :remarks "Order table"}
                                     {:table_name "users" :remarks ""}])]
        (is (= #{{:name "orders" :schema nil :description "Order table"}
                 {:name "users" :schema nil :description nil}}
               (#'athena/fast-active-tables :athena metadata {:catalog "AwsDataCatalog"
                                                              :dbname  "database_name"} nil)))
        (is (false? @schemas-called))
        (is (= ["database_name" "AwsDataCatalog"] @tables-called)))))
  (testing "when dbname is blank, schema listing still runs"
    (doseq [[catalog expected]
            [["AwsDataCatalog" [:catalog "AwsDataCatalog" "%"]]
             [nil [:all]]
             ["" [:catalog "" "%"]]]]
      (let [called   (atom nil)
            metadata (reify DatabaseMetaData
                       (getSchemas [_ catalog-arg pattern]
                         (reset! called [:catalog catalog-arg pattern])
                         (empty-metadata-result-set))
                       (getSchemas [_]
                         (reset! called [:all])
                         (empty-metadata-result-set)))]
        (is (= #{} (#'athena/fast-active-tables :athena metadata {:catalog catalog} nil)))
        (is (= expected @called))))))

(defn- schemas-result-set
  "A `.getSchemas` result with one row for each `[schema catalog]` pair."
  [schemas]
  (let [remaining (atom (cons nil schemas))]
    (reify ResultSet
      (getMetaData [_]
        (reify ResultSetMetaData
          (getColumnCount [_] 2)
          (getColumnLabel [_ i] (case i 1 "TABLE_SCHEM" 2 "TABLE_CATALOG"))))
      (next [_] (some? (first (swap! remaining rest))))
      (^Object getObject [_ ^int i] (nth (first @remaining) (dec i)))
      (close [_]))))

(deftest ^:parallel fast-active-tables-empty-dbname-keeps-schemas-test
  (let [metadata (reify DatabaseMetaData
                   (getSchemas [_ _catalog _pattern]
                     (schemas-result-set [["raptors" "AwsDataCatalog"] ["songbirds" "AwsDataCatalog"]])))]
    (mt/with-dynamic-fn-redefs [athena/get-tables (constantly [{:table_name "sightings" :remarks nil}])]
      (doseq [dbname [nil ""]]
        (testing (str "each table has the schema that it came from, dbname=" (pr-str dbname))
          (is (= #{{:name "sightings" :schema "raptors" :description nil}
                   {:name "sightings" :schema "songbirds" :description nil}}
                 (#'athena/fast-active-tables :athena metadata {:catalog "AwsDataCatalog" :dbname dbname} nil))))))))

(deftest ^:parallel fast-active-tables-failing-catalog-throws-test
  (let [details          {:catalog "AwsDataCatalog" :dbname "raptors"}
        failing-metadata (reify DatabaseMetaData
                           (getSchemas [_ _catalog _pattern]
                             (throw (SQLException. "MetadataException"))))]
    (testing "when the configured database has tables, a failing schema listing does not matter"
      (mt/with-dynamic-fn-redefs [athena/get-tables (constantly [{:table_name "sightings" :remarks nil}])]
        (is (= #{{:name "sightings" :schema nil :description nil}}
               (#'athena/fast-active-tables :athena failing-metadata details nil)))))
    ;; for a MetadataException, the JDBC driver throws from `.getSchemas` but returns no rows from `.getTables`
    (mt/with-dynamic-fn-redefs [athena/get-tables (constantly [])]
      (testing "a configured database that does not exist has no tables"
        (is (= #{}
               (#'athena/fast-active-tables :athena
                                            (reify DatabaseMetaData
                                              (getSchemas [_ _catalog _pattern]
                                                (schemas-result-set [["songbirds" "AwsDataCatalog"]])))
                                            details
                                            nil))))
      (testing "a failing catalog throws, so that sync does not deactivate every table"
        (is (thrown-with-msg? SQLException #"MetadataException"
                              (#'athena/fast-active-tables :athena failing-metadata details nil)))))))

(deftest ^:parallel fast-active-tables-lists-schemas-of-catalog-test
  (testing "without dbname, returns the tables of every schema of the catalog, and of no other catalog"
    (let [metadata (reify DatabaseMetaData
                     (getSchemas [_ _catalog _pattern]
                       (schemas-result-set [["raptors" "AwsDataCatalog"]
                                            ["songbirds" "AwsDataCatalog"]
                                            ["seabirds" "OtherCatalog"]])))
          tables   {["raptors" "AwsDataCatalog"]   [{:table_name "sightings" :remarks "Raptor sightings"}
                                                    {:table_name "nests" :remarks ""}]
                    ["songbirds" "AwsDataCatalog"] [{:table_name "sightings" :remarks nil}]}]
      (mt/with-dynamic-fn-redefs [athena/get-tables (fn [_metadata schema catalog]
                                                      (get tables [schema catalog]
                                                           [{:table_name "unexpected" :remarks nil}]))]
        (is (= #{{:name "sightings" :schema "raptors" :description "Raptor sightings"}
                 {:name "nests" :schema "raptors" :description nil}
                 {:name "sightings" :schema "songbirds" :description nil}}
               (#'athena/fast-active-tables :athena metadata {:catalog "AwsDataCatalog"} nil)))))))

(deftest ^:parallel fast-active-tables-schema-filter-test
  (let [schemas ["sales" "sales_eu" "marketing" "my-db" "_tmp"]]
    (doseq [[inclusion exclusion expected-schemas lists-schemas?]
            [;; plain names are read directly
             ["sales"                nil      ["sales"]                               false]
             ["sales_eu"             nil      ["sales_eu"]                            false]
             [" sales , marketing "  nil      ["sales" "marketing"]                   false]
             ["sales,sales"          nil      ["sales"]                               false]
             ["my-db,_tmp"           nil      ["my-db" "_tmp"]                        false]
             ;; everything else needs the schema listing
             ["sales*"               nil      ["sales" "sales_eu"]                    true]
             ["marketing,sales*"     nil      ["sales" "sales_eu" "marketing"]        true]
             ["Sales"                nil      []                                      true]
             [""                     nil      schemas                                 true]
             [nil                    "sales"  ["sales_eu" "marketing" "my-db" "_tmp"] true]
             [nil                    "sales*" ["marketing" "my-db" "_tmp"]            true]
             [nil                    nil      schemas                                 true]]]
      (testing (str "inclusion=" (pr-str inclusion) ", exclusion=" (pr-str exclusion))
        (let [listed?  (atom false)
              metadata (reify DatabaseMetaData
                         (getSchemas [_ _catalog _pattern]
                           (reset! listed? true)
                           (schemas-result-set (for [schema schemas] [schema "AwsDataCatalog"]))))]
          ;; Athena ignores the case of the names that it looks up
          (mt/with-dynamic-fn-redefs [athena/get-tables (fn [_metadata schema _catalog]
                                                          (when (some #{(u/lower-case-en schema)} schemas)
                                                            [{:table_name "orders" :remarks nil}]))]
            (is (= (set (for [schema expected-schemas]
                          {:name "orders" :schema schema :description nil}))
                   (#'athena/fast-active-tables :athena metadata {:catalog "AwsDataCatalog"}
                                                [inclusion exclusion])))
            (is (= lists-schemas? @listed?))))))))

(deftest ^:parallel fast-active-tables-dbname-ignores-schema-filter-test
  (testing "dbname takes precedence over the schema filter, and its tables have no schema"
    (mt/with-dynamic-fn-redefs [athena/get-tables (fn [_metadata schema _catalog]
                                                    [{:table_name (str schema "_table") :remarks nil}])]
      (doseq [filter-patterns [["marketing" nil] ["marketing*" nil] [nil "sales"]]]
        (testing (pr-str filter-patterns)
          (is (= #{{:name "sales_table" :schema nil :description nil}}
                 (#'athena/fast-active-tables :athena
                                              (reify DatabaseMetaData)
                                              {:catalog "AwsDataCatalog" :dbname "sales"}
                                              filter-patterns))))))))

(deftest ^:parallel fast-active-tables-schema-filter-failing-catalog-throws-test
  (let [details          {:catalog "AwsDataCatalog"}
        filter-patterns  ["sales,marketing" nil]
        failing-metadata (reify DatabaseMetaData
                           (getSchemas [_ _catalog _pattern]
                             (throw (SQLException. "MetadataException"))))]
    (testing "when every named schema has tables, a failing schema listing does not matter"
      (mt/with-dynamic-fn-redefs [athena/get-tables (constantly [{:table_name "orders" :remarks nil}])]
        (is (= #{{:name "orders" :schema "sales" :description nil}
                 {:name "orders" :schema "marketing" :description nil}}
               (#'athena/fast-active-tables :athena failing-metadata details filter-patterns)))))
    (testing "when one named schema has no tables, a failing catalog throws, so that sync does not deactivate its tables"
      (mt/with-dynamic-fn-redefs [athena/get-tables (fn [_metadata schema _catalog]
                                                      (when (= "sales" schema)
                                                        [{:table_name "orders" :remarks nil}]))]
        (is (thrown-with-msg? SQLException #"MetadataException"
                              (#'athena/fast-active-tables :athena failing-metadata details filter-patterns)))))))

(deftest ^:parallel schema-filters-are-not-jdbc-properties-test
  (let [spec (sql-jdbc.conn/connection-details->spec :athena {:region                  "us-west-2"
                                                              :access_key              "abc123"
                                                              :schema-filters-type     "inclusion"
                                                              :schema-filters-patterns "sales"})]
    (is (not-any? #(contains? spec %) [:schema-filters-type :schema-filters-patterns :database]))))

(deftest ^:parallel describe-database-catalog-test
  (doseq [[catalog dbname connection-catalog expected-catalog]
          [[nil "database_name" "AwsDataCatalog" "AwsDataCatalog"]
           ["" "database_name" "AwsDataCatalog" "AwsDataCatalog"]
           [" " "database_name" "CustomCatalog" "CustomCatalog"]
           ["ConfiguredCatalog" "database_name" "AwsDataCatalog" "ConfiguredCatalog"]
           [nil nil "AwsDataCatalog" nil]
           ["AwsDataCatalog" nil "CustomCatalog" "AwsDataCatalog"]]]
    (testing (str "catalog=" (pr-str catalog) ", dbname=" (pr-str dbname))
      (let [called (atom nil)
            conn   (reify Connection
                     (getMetaData [_] nil)
                     (getCatalog [_] connection-catalog))]
        (mt/with-dynamic-fn-redefs [driver.conn/effective-details
                                    (constantly {:catalog catalog :dbname dbname})
                                    athena/fast-active-tables
                                    (fn [_driver _metadata details _filter-patterns]
                                      (reset! called details)
                                      #{})]
          (is (= {:tables #{}}
                 (driver/describe-database* ::metadata-test {:connection conn})))
          (is (= expected-catalog (:catalog @called)))
          (is (= dbname (:dbname @called))))))))

(deftest ^:parallel describe-database-schema-filter-catalog-test
  (testing "a blank catalog is filled from the connection only when the filter names its schemas"
    (doseq [[patterns expected-catalog] [["sales" "AwsDataCatalog"]
                                         ["sales*" nil]]]
      (testing (pr-str patterns)
        (let [called  (atom nil)
              details {:schema-filters-type "inclusion" :schema-filters-patterns patterns}
              conn    (reify Connection
                        (getMetaData [_] nil)
                        (getCatalog [_] "AwsDataCatalog"))]
          (mt/with-dynamic-fn-redefs [driver.conn/effective-details (constantly details)
                                      athena/fast-active-tables     (fn [_driver _metadata details filter-patterns]
                                                                      (reset! called [(:catalog details) filter-patterns])
                                                                      #{})]
            (is (= {:tables #{}}
                   (driver/describe-database* ::metadata-test {:connection conn})))
            (is (= [expected-catalog [patterns nil]] @called))))))))

(deftest ^:parallel describe-table-catalog-test
  (doseq [[catalog dbname connection-catalog expected]
          [[nil "database_name" "AwsDataCatalog" "AwsDataCatalog"]
           ["" "database_name" "AwsDataCatalog" "AwsDataCatalog"]
           [" " "database_name" "AwsDataCatalog" "AwsDataCatalog"]
           [nil "database_name" "CustomCatalog" "CustomCatalog"]
           ["ConfiguredCatalog" "database_name" "CustomCatalog" "ConfiguredCatalog"]
           [nil nil "AwsDataCatalog" nil]
           [nil "" "AwsDataCatalog" nil]]]
    (testing (str "catalog=" (pr-str catalog) ", dbname=" (pr-str dbname))
      (let [called (atom nil)
            conn   (reify Connection
                     (getMetaData [_] nil)
                     (getCatalog [_] connection-catalog))]
        (mt/with-dynamic-fn-redefs [driver.conn/effective-details
                                    (constantly {:catalog catalog :dbname dbname})
                                    athena/describe-table-fields
                                    (fn [_metadata _database _driver _table catalog dbname]
                                      (reset! called [catalog dbname])
                                      #{})]
          (driver/describe-table ::metadata-test {:connection conn} {:name "birds_seen" :schema nil})
          (is (= [expected dbname] @called)))))))

(deftest ^:parallel sync-test
  (testing "sync with nested fields"
    (mt/with-dynamic-fn-redefs [athena/run-query (constantly nested-schema)]
      (is (= #{{:name              "key"
                :base-type         :type/Integer
                :database-type     "int"
                :database-position 0}
               {:name              "data"
                :base-type         :type/Dictionary
                :database-type     "struct"
                #_#_:nested-fields     #{{:name "name", :base-type :type/Text, :database-type "string", :database-position 1}},
                :database-position 1}}
             (#'athena/describe-table-fields-with-nested-fields "test" "test" "test")))))
  (testing "sync without nested fields"
    (is (= #{{:name "id", :base-type :type/Text, :database-type "string", :database-position 0}
             {:name "ts", :base-type :type/Text, :database-type "string", :database-position 1}}
           (#'athena/describe-table-fields-without-nested-fields :athena "test" "test" flat-schema-columns))))
  (testing "sync with upper-case letters in types (#68325)"
    (is (= #{{:name "id", :base-type :type/Text, :database-type "string", :database-position 0}
             {:name "ts", :base-type :type/Text, :database-type "STRING", :database-position 1}}
           (#'athena/describe-table-fields-without-nested-fields :athena "test" "test" upper-case-schema-columns)))))

;; the partition section format comes from Hive's DESCRIBE formatter; see
;; `PARTITION_TRANSFORM_SPEC_SCHEMA` in
;; https://github.com/apache/hive/blob/1cb455bbb6753e548e1435f4345b4e0d4644bf9f/ql/src/java/org/apache/hadoop/hive/ql/ddl/table/info/desc/DescTableDesc.java#L43
(def ^:private iceberg-partitioned-schema
  "DESCRIBE output for an Iceberg table partitioned by `identity(weather_id)` and
  `identity(temporal_key)`. Unlike Hive tables, where the partition section repeats the columns
  with their real types, Iceberg lists the partition transform (e.g. `identity`) in the type
  column."
  [{:_col0 "weather_id\tstring\t"}
   {:_col0 "subcounty_id\tstring\t"}
   {:_col0 "weight\tfloat\t"}
   {:_col0 "unused_index\tint\t"}
   {:_col0 "temporal_key\tstring\t"}
   {:_col0 "# Partition Transform Information\t\t"}
   {:_col0 "# col_name\ttransform_type\t"}
   {:_col0 "weather_id\tidentity\t"}
   {:_col0 "temporal_key\tidentity\t"}])

(def ^:private hive-partitioned-schema
  "The same table as a Hive-style partitioned table: the partition section repeats the partition
  columns with their real types."
  [{:_col0 "weather_id\tstring\t"}
   {:_col0 "subcounty_id\tstring\t"}
   {:_col0 "weight\tfloat\t"}
   {:_col0 "unused_index\tint\t"}
   {:_col0 "temporal_key\tstring\t"}
   {:_col0 "# Partition Information\t\t"}
   {:_col0 "# col_name\tdata_type\tcomment"}
   {:_col0 "weather_id\tstring\t"}
   {:_col0 "temporal_key\tstring\t"}])

(deftest ^:parallel describe-iceberg-partitioned-table-test
  (let [expected-fields #{{:name "weather_id", :base-type :type/Text, :database-type "string", :database-position 0}
                          {:name "subcounty_id", :base-type :type/Text, :database-type "string", :database-position 1}
                          {:name "weight", :base-type :type/Float, :database-type "float", :database-position 2}
                          {:name "unused_index", :base-type :type/Integer, :database-type "int", :database-position 3}
                          {:name "temporal_key", :base-type :type/Text, :database-type "string", :database-position 4}}]
    (testing "Iceberg partition transform rows in DESCRIBE output shouldn't create duplicate Fields (#75579)"
      (mt/with-dynamic-fn-redefs [athena/run-query (constantly iceberg-partitioned-schema)]
        (is (= expected-fields
               (#'athena/describe-table-fields-with-nested-fields "test" "test" "test")))))
    (testing "partition columns repeated Hive-style with their real types are only synced once"
      (mt/with-dynamic-fn-redefs [athena/run-query (constantly hive-partitioned-schema)]
        (is (= expected-fields
               (#'athena/describe-table-fields-with-nested-fields "test" "test" "test")))))
    (testing "repeated partition rows are dropped even if the partition section marker is missing"
      (mt/with-dynamic-fn-redefs [athena/run-query (constantly [{:_col0 "weather_id\tstring\t"}
                                                                {:_col0 "subcounty_id\tstring\t"}
                                                                {:_col0 "weight\tfloat\t"}
                                                                {:_col0 "unused_index\tint\t"}
                                                                {:_col0 "temporal_key\tstring\t"}
                                                                {:_col0 "weather_id\tidentity\t"}
                                                                {:_col0 "temporal_key\tidentity\t"}])]
        (is (= expected-fields
               (#'athena/describe-table-fields-with-nested-fields "test" "test" "test")))))))

(deftest ^:parallel describe-unknown-database-type-test
  (testing "unknown database types should fall back to :type/* instead of a nil base type (#75579)"
    (mt/with-dynamic-fn-redefs [athena/run-query (constantly [{:_col0 "id\tint\t"}
                                                              {:_col0 "hll\thyperloglog\t"}])]
      (is (= #{{:name "id", :base-type :type/Integer, :database-type "int", :database-position 0}
               {:name "hll", :base-type :type/*, :database-type "hyperloglog", :database-position 1}}
             (#'athena/describe-table-fields-with-nested-fields "test" "test" "test"))))))

(deftest ^:parallel describe-table-fields-with-nested-fields-test
  (driver/with-driver :athena
    (is (= #{{:name "id",          :base-type :type/Integer, :database-type "int",    :database-position 0}
             {:name "name",        :base-type :type/Text,    :database-type "string", :database-position 1}
             {:name "category_id", :base-type :type/Integer, :database-type "int",    :database-position 2}
             {:name "latitude",    :base-type :type/Float,   :database-type "double", :database-position 3}
             {:name "longitude",   :base-type :type/Float,   :database-type "double", :database-position 4}
             {:name "price",       :base-type :type/Integer, :database-type "int",    :database-position 5}}
           (#'athena/describe-table-fields-with-nested-fields (lib.metadata/database (mt/metadata-provider)) "v3_test_data" "venues")))))

(deftest ^:parallel endpoint-test
  (testing "AWS Endpoint URL"
    (are [region endpoint] (= endpoint
                              (#'athena/endpoint-for-region region))
      "us-east-1"      "//athena.us-east-1.amazonaws.com:443"
      "us-west-2"      "//athena.us-west-2.amazonaws.com:443"
      "cn-north-1"     "//athena.cn-north-1.amazonaws.com.cn:443"
      "cn-northwest-1" "//athena.cn-northwest-1.amazonaws.com.cn:443")))

(deftest ^:parallel connection-hosts-test
  (are [details expected] (= expected (driver/connection-hosts :athena details))
    {:region "us-east-1"}
    ["athena.us-east-1.amazonaws.com"]

    {:region "cn-north-1"}
    ["athena.cn-north-1.amazonaws.com.cn"]

    {:region "us-east-1" :hostname "athena.internal.example"}
    ["athena.internal.example"]))

(deftest ^:parallel athena-subname-uses-hostname-test
  (mt/test-driver :athena
    (doseq [[test-desc details exp-subname]
            [["the subname uses the region when the hostname is missing"
              {:region "us-east-1"}
              "//athena.us-east-1.amazonaws.com:443"]
             ["the subname uses the region when the hostname is nil"
              {:region "us-east-1" :hostname nil}
              "//athena.us-east-1.amazonaws.com:443"]
             ["the subname uses the region when the hostname is empty"
              {:region "us-east-1" :hostname ""}
              "//athena.us-east-1.amazonaws.com:443"]
             ["the subname uses the hostname as is when it is provided"
              {:region "us-east-1" :hostname "athena.us-west-1.amazonaws.com"}
              "//athena.us-west-1.amazonaws.com:443"]
             ["the subname uses cn when the region is in china"
              {:region "cn-north-1"}
              "//athena.cn-north-1.amazonaws.com.cn:443"]]]
      (testing test-desc
        (is (= exp-subname
               (->> details
                    (sql-jdbc.conn/connection-details->spec driver/*driver*)
                    :subname)))))))

(deftest ^:parallel data-source-name-test
  (are [details expected] (= expected
                             (sql-jdbc.conn/data-source-name :athena details))
    {:catalog "birds"}                                             "birds"
    {:catalog "birds", :s3_staging_dir "s3://metabase-metabirbs/"} "birds"
    {:catalog "", :s3_staging_dir "s3://metabase-metabirbs/"}      "metabase_metabirbs_"
    {:s3_staging_dir "s3://metabase-metabirbs/"}                   "metabase_metabirbs_"
    {:s3_staging_dir "s3://metabase-metabirbs/toucans/"}           "metabase_metabirbs_toucans_"
    {:s3_staging_dir ""}                                           nil
    {}                                                             nil))

(deftest ^:synchronized read-time-and-timestamp-with-time-zone-columns-test
  ;; The 3.3.0 Athena jdbc driver returns timestamp not as java.sql.Types/VARCHAR but is using dedicated temporal types.
  ;; The class that represents temporal value is java.sql.Timestamp. Hence the read-column-thunk implementation uses
  ;; `qp.timezone/results-timezone-id` to convert returned value into appropriate timezone.
  (mt/test-driver :athena
    (testing "We should return TIME and TIMESTAMP WITH TIME ZONE columns correctly"
      ;; these both come back as `java.sql.type/VARCHAR` for some wacko reason from the JDBC driver, so let's make sure
      ;; we have code in place to work around that.
      (let [timestamp-tz [:raw "timestamp '2022-11-16 04:21:00 US/Pacific'"]
            time         [:raw "time '5:03:00'"]
            [sql & args] (sql.qp/format-honeysql :athena {:select [[timestamp-tz :timestamp-tz]
                                                                   [time :time]]})
            _            (assert (empty? args))
            query        (-> (mt/native-query {:query sql, :params args})
                             (assoc-in [:middleware :format-rows?] false))]
        (mt/with-native-query-testing-context query
          (mt/with-results-timezone-id "America/Los_Angeles"
            (let [[ts t]
                  (mt/first-row (qp/process-query query))]
              (is (#{#t "2022-11-16T04:21:00.000-08:00[America/Los_Angeles]"
                     #t "2022-11-16T04:21:00.000-08:00[US/Pacific]"}
                   ts))
              (is (= #t "05:03"
                     t)))))))))

(deftest ^:synchronized set-time-and-timestamp-with-time-zone-test
  ;; The 3.3.0 Athena jdbc driver returns timestamp not as java.sql.Types/VARCHAR but is using dedicated temporal types.
  ;; The class that represents temporal value is java.sql.Timestamp. Hence the read-column-thunk implementation uses
  ;; `qp.timezone/results-timezone-id` to convert returned value into appropriate timezone.
  (mt/test-driver :athena
    (testing "We should be able to handle TIME and TIMESTAMP WITH TIME ZONE parameters correctly"
      (let [timestamp-tz #t "2022-11-16T04:21:00.000-08:00[America/Los_Angeles]"
            time         #t "05:03"
            [sql & args] (sql.qp/format-honeysql :athena {:select [[timestamp-tz :timestamp-tz]
                                                                   [time :time]]})
            _            (assert (empty? args))
            query        (-> (mt/native-query {:query sql, :params args})
                             (assoc-in [:middleware :format-rows?] false))]
        (mt/with-native-query-testing-context query
          (is (= [#t "2022-11-16T04:21:00.000-08:00[America/Los_Angeles]" #t "05:03"]
                 (mt/with-results-timezone-id "America/Los_Angeles"
                   (mt/first-row (qp/process-query query))))))))))

(deftest ^:parallel add-interval-to-timestamp-with-time-zone-test
  (mt/test-driver :athena
    (testing "Should be able to use `add-interval-honeysql-form` on a timestamp with time zone (https://github.com/dacort/metabase-athena-driver/issues/115)"
      ;; Even tho Athena doesn't let you store a TIMESTAMP WITH TIME ZONE, you can still use it as a literal...
      ;;
      ;; apparently you can't cast a TIMESTAMP WITH TIME ZONE to a regular TIMESTAMP. So make sure we're not trying to
      ;; do that cast. This only applies to Athena v3! I think we're currently testing against v2. When we upgrade this
      ;; should ensure things continue to work.
      (let [literal      [:raw "timestamp '2022-11-16 04:21:00 US/Pacific'"]
            [sql & args] (sql.qp/format-honeysql :athena
                                                 {:select [[(sql.qp/add-interval-honeysql-form :athena literal 1 :day)
                                                            :t]]})
            query        (mt/native-query {:query sql, :params args})]
        (mt/with-native-query-testing-context query
          (is (= ["2022-11-17T12:21:00Z"]
                 (mt/first-row (qp/process-query query)))))))))

(deftest ^:parallel hard-coded-iam-credential-handling
  (testing "When not hosted"
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
      (testing "Specifying access-key will not use credential chain"
        (is (not (contains?
                  (sql-jdbc.conn/connection-details->spec :athena {:region "us-west-2" :access_key "abc123"})
                  :AwsCredentialsProviderClass))))
      (testing "Not specifying access-key will use credential chain"
        (is (contains?
             (sql-jdbc.conn/connection-details->spec :athena {:region "us-west-2"})
             :CredentialsProvider)))))
  (testing "When hosted"
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (testing "Specifying access-key will not use credential chain"
        (is (not (contains?
                  (sql-jdbc.conn/connection-details->spec :athena {:region "us-west-2" :access_key "abc123"})
                  :AwsCredentialsProviderClass))))
      (testing "Not specifying access-key will still not use credential chain"
        (is (not (contains?
                  (sql-jdbc.conn/connection-details->spec :athena {:region "us-west-2"})
                  :AwsCredentialsProviderClass)))))))

(deftest ^:parallel page-test
  (testing ":page clause places OFFSET *before* LIMIT"
    (is (= [["SELECT"
             "  \"default\".\"categories\".\"id\" AS \"id\""
             "FROM"
             "  \"default\".\"categories\""
             "ORDER BY"
             "  \"default\".\"categories\".\"id\" ASC OFFSET 10"
             "LIMIT"
             "  5"]]
           (-> (sql.qp/format-honeysql :athena
                                       (sql.qp/apply-top-level-clause :athena :page
                                                                      {:select   [[:default.categories.id "id"]]
                                                                       :from     [:default.categories]
                                                                       :order-by [[:default.categories.id :asc]]}
                                                                      {:page {:page  3
                                                                              :items 5}}))
               (update 0 #(str/split-lines (driver/prettify-native-form :athena %))))))))

(defn- query->native! [query]
  (let [check-sql-fn (fn [_driver _conn sql _params _canceled-chan]
                       (throw (ex-info "DONE" {:sql sql})))]
    (mt/with-dynamic-fn-redefs [sql-jdbc.execute/statement-or-prepared-statement check-sql-fn]
      (try
        (qp/process-query query)
        (catch Throwable e
          (or (-> e ex-data :sql)
              e))))))

;; TODO: If we are extending remove remark functionality to other drivers, we should consider making this
;;       test (1) general, so other drivers can use it and (2) parallel. That would require making
;;       `sql-jdbc.execute/statement-or-prepared-statement` dynamic so it can be temporarily modified using `binding`
;;       instead of `mt/with-dynamic-fn-redefs` in [[query->native!]].
;; TODO: If that is the case, also the solution should be generalized, taking into account existing functionality
;;       for removing remark in other drivers, eg. bigquery. Generalization could be accomplished with help
;;       of [[metabase.driver.sql-jdbc.execute/inject-remark]].
(deftest remove-remark-test
  (mt/test-driver
    :athena
    (let [mock-provider
          (fn [should-include-hash?]
            (let [db (merge meta/database
                            {:id      1
                             :engine  :athena
                             :details (merge (:details (mt/db))
                                             {:include-user-id-and-hash should-include-hash?})})]
              (lib.tu/mock-metadata-provider
               {:database db
                :tables   [(merge (meta/table-metadata :venues)
                                  {:name   "venues"
                                   :id     1
                                   :db-id  1
                                   :schema (get-in db [:details :dataset-filters-patterns])})]
                :fields   [(merge (meta/field-metadata :venues :id)
                                  {:table-id  1
                                   :name      "id"
                                   :base-type :type/Integer})
                           (merge (meta/field-metadata :venues :name)
                                  {:table-id  1
                                   :name      "name"
                                   :base-type :type/Text})]})))
          query {:database 1
                 :type     :query
                 :query    {:source-table 1
                            :limit        1}
                 :info     {:executed-by 1000
                            :query-hash  (byte-array [1 2 3 4])}}]
      (testing "Baseline: Query starts with remark"
        (mt/with-metadata-provider (mock-provider true)
          (let [result (query->native! query)]
            (is (string? result))
            (is (str/starts-with? result "-- Metabase::")))))
      (testing "Query starts with select instead of a remark"
        (mt/with-metadata-provider (mock-provider false)
          (let [result (query->native! query)]
            (is (string? result))
            (is (str/starts-with? result "SELECT"))))))))

(deftest describe-table-works-without-get-table-metadata-permission-test
  (testing "`describe-table` works if the AWS user's IAM policy doesn't include athena:GetTableMetadata permissions"
    (mt/test-driver :athena
      (mt/dataset airports
        (let [catalog "AwsDataCatalog" ; The bug only happens when :catalog is not nil
              details (assoc (:details (mt/db))
                             ;; these credentials are for a user that doesn't have athena:GetTableMetadata permissions
                             :access_key (tx/db-test-env-var-or-throw :athena :without-get-table-metadata-access-key)
                             :secret_key (tx/db-test-env-var-or-throw :athena :without-get-table-metadata-secret-key)
                             :catalog catalog)]
          (mt/with-temp [:model/Database db {:engine :athena, :details details}]
            (sync/sync-database! (:id db) {:scan :schema})
            (let [table (t2/select-one :model/Table :db_id (:id db) :name "airport")]
              (testing "Check that .getColumns returns no results, meaning the athena JDBC driver still has a bug"
                ;; If this test fails and .getColumns returns results, the athena JDBC driver has been fixed and we can
                ;; undo the changes in https://github.com/metabase/metabase/pull/44032
                (is (empty? (sql-jdbc.execute/do-with-connection-with-options
                             :athena
                             (driver.u/ensure-lib-database db)
                             nil
                             (fn [^java.sql.Connection conn]
                               (let [metadata (.getMetaData conn)]
                                 (#'athena/get-columns metadata catalog (:schema table) (:name table))))))))
              (testing "`describe-table` returns the fields anyway"
                (is (not-empty (:fields (driver/describe-table :athena (driver.u/ensure-lib-database db) table)))))
              (testing "sync gives the table its fields"
                (is (pos? (t2/count :model/Field :table_id (:id table), :active true)))))))))))

(deftest ^:parallel describe-table-falls-back-to-describe-on-duplicate-jdbc-columns-test
  (testing "`describe-table-fields` uses DESCRIBE if the JDBC driver returns duplicate column names (#58441, GHY-3273)"
    (mt/test-driver :athena
      (mt/dataset airports
        (let [db                 (mt/db)
              table              (t2/select-one :model/Table :db_id (:id db) :name "airport")
              get-columns-called (volatile! false)]
          (mt/with-dynamic-fn-redefs [athena/get-columns (fn [& _]
                                                           (vreset! get-columns-called true)
                                                           [{:column_name "c" :type_name "bigint"}
                                                            {:column_name "c" :type_name "string"}])]
            (is (= #{{:database-position 0, :name "id", :database-type "int", :base-type :type/Integer}
                     {:database-position 1, :name "name", :database-type "string", :base-type :type/Text}
                     {:database-position 2, :name "code", :database-type "string", :base-type :type/Text}
                     {:database-position 3, :name "latitude", :database-type "double", :base-type :type/Float}
                     {:database-position 4, :name "longitude", :database-type "double", :base-type :type/Float}
                     {:database-position 5, :name "municipality_id", :database-type "int", :base-type :type/Integer}}
                   (:fields (driver/describe-table :athena (driver.u/ensure-lib-database db) table))))
            (is (true? @get-columns-called))))))))

(defn- column [table-name column-name]
  {:table_name table-name, :column_name column-name, :type_name "int"})

(defn- field [table-name field-name position]
  {:table-schema      "s"
   :table-name        table-name
   :name              field-name
   :database-type     "int"
   :base-type         :type/Integer
   :database-position position})

(defn- describe-fields-with-fake-athena
  "Runs `describe-fields` for schema `s` against a fake Athena and returns the result of `reduce-fn`. The `.getColumns`
  call for the schema returns `columns`, and throws when `fail-after` rows were read. `reads` counts the rows read."
  [columns & {:keys [fail-after reads reduce-fn] :or {reads (atom 0), reduce-fn #(into [] %)}}]
  (let [remaining (atom columns)
        row       (atom nil)
        rs        (reify ResultSet
                    (next [_]
                      (when (= fail-after @reads)
                        (throw (java.sql.SQLException. "Rate exceeded")))
                      (reset! row (first @remaining))
                      (swap! remaining rest)
                      (when @row
                        (swap! reads inc))
                      (some? @row))
                    (^String getString [_ ^String column-label]
                      (get @row (keyword (u/lower-case-en column-label))))
                    (close [_]))
        metadata  (reify DatabaseMetaData
                    (getSearchStringEscape [_] "!")
                    (getColumns [_ _catalog _schema-pattern _table-pattern _column-pattern] rs))
        conn      (reify Connection
                    (getMetaData [_] metadata)
                    (getCatalog [_] "AwsDataCatalog"))]
    (mt/with-dynamic-fn-redefs [driver.conn/effective-details (constantly {})
                                athena/sync-tables            (fn [& _]
                                                                (for [table-name (distinct (map :table_name columns))]
                                                                  {:name table-name, :schema "s"}))
                                athena/get-columns            (fn [_metadata _catalog _schema table-name]
                                                                (filter #(= table-name (:table_name %)) columns))]
      (reduce-fn (driver/describe-fields ::metadata-test {:connection conn} :schema-names ["s"])))))

(deftest ^:parallel describe-fields-get-columns-error-test
  (testing "if reading the `getColumns` result for the schema fails, every table still gets its fields once"
    (is (= [(field "t1" "id" 0)
            (field "t2" "id" 0)
            (field "t3" "id" 0)]
           (describe-fields-with-fake-athena [(column "t1" "id")
                                              (column "t2" "id")
                                              (column "t3" "id")]
                                             :fail-after 2)))))

(deftest ^:parallel describe-fields-out-of-order-columns-test
  (testing "if `getColumns` returns the columns of a table in two parts, only the first part is returned"
    (is (= [(field "t1" "a" 0)
            (field "t2" "a" 0)]
           (describe-fields-with-fake-athena [(column "t1" "a")
                                              (column "t2" "a")
                                              (column "t1" "b")])))))

(deftest ^:parallel describe-fields-one-table-at-a-time-test
  (testing "a table's fields are returned when the table is complete, before the next tables are read"
    (let [reads          (atom 0)
          reads-at-field (atom [])]
      (describe-fields-with-fake-athena [(column "t1" "a")
                                         (column "t1" "b")
                                         (column "t2" "a")
                                         (column "t2" "b")
                                         (column "t3" "a")]
                                        :reads     reads
                                        :reduce-fn (partial run! #(swap! reads-at-field conj [(:table-name %) @reads])))
      ;; `t1` is returned after its rows and the first `t2` row are read, and before the rest
      (is (= [["t1" 3] ["t1" 3] ["t2" 5] ["t2" 5] ["t3" 5]]
             @reads-at-field)))))

(deftest ^:parallel describe-fields-matches-describe-table-test
  (mt/test-driver :athena
    (let [db     (driver.u/ensure-lib-database (mt/db))
          tables (t2/select :model/Table :db_id (mt/id), :active true)]
      (testing "`describe-fields` returns the same fields as `describe-table` for each table"
        (is (= (into #{}
                     (for [table tables
                           field (:fields (driver/describe-table :athena db table))]
                       (assoc field :table-schema (:schema table), :table-name (:name table))))
               (into #{} (driver/describe-fields :athena db)))))
      (testing "for one table, `describe-fields` returns the same fields as `describe-table`"
        (doseq [table tables]
          (testing (:name table)
            (is (= (into #{}
                         (map #(assoc % :table-schema (:schema table), :table-name (:name table)))
                         (:fields (driver/describe-table :athena db table)))
                   (into #{} (driver/describe-fields :athena db
                                                     :schema-names [(:schema table)]
                                                     :table-names  [(:name table)]))))))))))

(deftest describe-fields-without-dbname-test
  (mt/test-driver :athena
    (testing "without `dbname` and `catalog`, `describe-fields` returns the fields of the schema with the schema set"
      (let [schema   (:dbname (:details (mt/db)))
            expected (into #{}
                           (map #(assoc % :table-schema schema))
                           (driver/describe-fields :athena (driver.u/ensure-lib-database (mt/db))))]
        (mt/with-temp [:model/Database db {:engine  :athena
                                           :details (-> (:details (mt/db))
                                                        (dissoc :dbname :catalog))}]
          (t2/insert! :model/Table (for [table (t2/select :model/Table :db_id (mt/id), :active true)]
                                     {:db_id (:id db), :schema schema, :name (:name table), :active true}))
          (testing "with and without `schema-names`"
            (is (= expected
                   (into #{} (driver/describe-fields :athena (driver.u/ensure-lib-database db)
                                                     :schema-names [schema]))
                   (into #{} (driver/describe-fields :athena (driver.u/ensure-lib-database db)))))))))))

(deftest ^:parallel describe-fields-table-error-test
  (mt/test-driver :athena
    (testing "an error in one table's fields skips only that table"
      (let [columns->fields (mt/original-fn #'athena/columns->fields)]
        (mt/with-dynamic-fn-redefs [athena/columns->fields (fn [database driver schema table-name columns]
                                                             (when (= "venues" table-name)
                                                               (throw (ex-info "Cannot read table" {})))
                                                             (columns->fields
                                                              database driver schema table-name columns))]
          (let [table-names (into #{}
                                  (map :table-name)
                                  (driver/describe-fields :athena (driver.u/ensure-lib-database (mt/db))))]
            (is (contains? table-names "users"))
            (is (not (contains? table-names "venues")))))))))

(deftest ^:parallel get-columns-ordered-by-table-test
  (mt/test-driver :athena
    (testing "one `getColumns` call for a schema returns the columns of each table together"
      (let [db          (driver.u/ensure-lib-database (mt/db))
            table-names (sql-jdbc.execute/do-with-connection-with-options
                         :athena db nil
                         (fn [^Connection conn]
                           (let [metadata (.getMetaData conn)]
                             (with-open [^ResultSet rs (.getColumns metadata
                                                                    (.getCatalog conn)
                                                                    (#'athena/escape-metadata-pattern
                                                                     metadata
                                                                     (:dbname (:details db)))
                                                                    "%"
                                                                    nil)]
                               (loop [table-names []]
                                 (if (.next rs)
                                   (recur (conj table-names (.getString rs "TABLE_NAME")))
                                   table-names))))))]
        (is (seq table-names))
        (is (= (distinct table-names) (dedupe table-names)))))))

(deftest ^:parallel column-name-with-question-mark-test
  (testing "Column name with a question mark in it should be compiled correctly (#44915)"
    (mt/test-driver :athena
      (let [metadata-provider (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:fields [{:id   (meta/id :venues :name)
                                                                                                      :name "name?"}]})
            query             (-> (lib/query metadata-provider (meta/table-metadata :venues))
                                  (lib/with-fields [(meta/field-metadata :venues :name)])
                                  (lib/filter (lib/= (meta/field-metadata :venues :name) "BBQ"))
                                  (lib/limit 1))
            executed-query    (atom nil)]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/execute-reducible-query (let [orig (mt/original-fn #'sql-jdbc.execute/execute-reducible-query)]
                                                                               (fn [driver query context respond]
                                                                                 (reset! executed-query query)
                                                                                 (orig driver query context respond)))]
          (try
            (qp/process-query query)
            (catch Throwable _))
          (is (= {:query ["SELECT"
                          "  \"PUBLIC\".\"VENUES\".\"name?\" AS \"name?\""
                          "FROM"
                          "  \"PUBLIC\".\"VENUES\""
                          "WHERE"
                          "  \"PUBLIC\".\"VENUES\".\"name?\" = 'BBQ'"
                          "LIMIT"
                          "  1"]
                  :params nil}
                 (let [{sql :native, :keys [params]} (lib/query-stage @executed-query 0)]
                   {:query  (str/split-lines (driver/prettify-native-form :athena sql))
                    :params params}))))))))

(deftest ^:parallel source-column-name-conflict-test
  (testing "A column named `source` should not conflict with the subquery alias (#70224)"
    ;; When a nested query has a column named "source", it conflicts with the subquery alias "source",
    ;; generating SQL like `"source"."source"` which Athena/Trino/Presto interpret as accessing a field
    ;; within a ROW type rather than table.column, causing TYPE_MISMATCH errors.
    (mt/test-driver :athena
      (let [query (mt/mbql-query checkins
                    {:aggregation  [[:count]]
                     :breakout     [[:field "source" {:base-type :type/Text}]]
                     :source-query {:native "select 1 as \"val\", '2' as \"source\""}})
            compiled (-> (qp/compile query)
                         (update :query #(str/split-lines (driver/prettify-native-form :athena %))))]
        ;; The generated SQL must NOT contain `"source"."source"` — this is ambiguous and fails on Athena.
        ;; The column reference should be unambiguous, e.g. by qualifying with a different subquery alias
        ;; or by avoiding the table qualifier when it would collide with the column name.
        (is (not (some #(re-find #"\"source\"\.\"source\"" %) (:query compiled)))
            (str "Generated SQL should not contain ambiguous \"source\".\"source\" reference.\n"
                 "Got:\n"
                 (str/join "\n" (:query compiled))))))))

;;; Athena version of [[metabase.query-processor.date-time-zone-functions-test/datetime-diff-mixed-types-test]]
(deftest ^:parallel datetime-diff-mixed-types-test
  (mt/test-driver :athena
    (testing "datetime-diff can compare `date`, `timestamp`, and `timestamp with time zone` args with Athena"
      (mt/with-temp [:model/Card card (qp.test-util/card-with-source-metadata-for-query
                                       (mt/native-query {:query (str "select"
                                                                     " date '2022-01-01' as d,"
                                                                     " timestamp '2022-01-01 00:00:00.000' as dt,"
                                                                     " with_timezone(timestamp '2022-01-01 00:00:00.000', 'Africa/Lagos') as dt_tz")}))]
        (let [d       [:field "d" {:base-type :type/Date}]
              dt      [:field "dt" {:base-type :type/DateTime}]
              dt_tz   [:field "dt_tz" {:base-type :type/DateTimeWithZoneID}]
              results (mt/process-query
                       {:database (mt/id)
                        :type     :query
                        :query    {:fields   [[:expression "tz,dt"]
                                              [:expression "tz,d"]]
                                   :expressions
                                   {"tz,dt" [:datetime-diff dt_tz dt :second]
                                    "tz,d"  [:datetime-diff dt_tz d :second]}
                                   :source-table (str "card__" (u/the-id card))}})]
          (is (= [3600 3600]
                 (->> results
                      (mt/formatted-rows [int int])
                      first))))))))

;;; Athena version of [[metabase.query-processor.date-time-zone-functions-test/datetime-diff-time-zones-test]]
(mt/defdataset diff-time-zones-athena-cases
  ;; This dataset contains the same set of values as [[diff-time-zones-cases]], but without the time zones.
  ;; It is needed to test `datetime-diff` with Athena, since Athena supports `timestamp with time zone`
  ;; in query expressions but not in a table. [[diff-time-zones-athena-cases-query]] uses this dataset
  ;; to recreate [[diff-time-zones-cases]] for Athena as a query.
  [["times"
    [{:field-name "dt",      :base-type :type/DateTime}
     {:field-name "dt_text", :base-type :type/Text}]
    (for [dt [#t "2022-10-02T00:00:00"
              #t "2022-10-02T01:00:00"
              #t "2022-10-03T00:00:00"
              #t "2022-10-09T00:00:00"
              #t "2022-11-02T00:00:00"
              #t "2023-01-02T00:00:00"
              #t "2023-10-02T00:00:00"]]
      [dt (u.date/format dt)])]])

(def ^:private diff-time-zones-athena-cases-query
  ;; This query recreates [[diff-time-zones-cases]] for Athena from [[diff-time-zones-athena-cases]].
  "with x as (
     select
     with_timezone(dt, 'UTC') as dt
     , concat(dt_text, 'Z') as dt_text -- e.g. 2022-10-02T00:00:00Z
     , 'UTC' as time_zone
   from diff_time_zones_athena_cases.times
   union
   select
     with_timezone(dt, 'Africa/Lagos') as dt
     , concat(dt_text, '+01:00') as dt_text -- e.g. 2022-10-02T00:00:00+01:00
     , 'Africa/Lagos' as time_zone
   from diff_time_zones_athena_cases.times
   )
   select
     a.dt as a_dt_tz
     , a.dt_text as a_dt_tz_text
     , b.dt as b_dt_tz
     , b.dt_text as b_dt_tz_text
   from x a
   join x b on a.dt < b.dt and a.time_zone <> b.time_zone")

(deftest datetime-diff-time-zones-test
  ;; Athena needs special treatment. It supports the `timestamp with time zone` type in query expressions
  ;; but not at rest. Here we create a native query that returns a `timestamp with time zone` type and then
  ;; run another query with `datetime-diff` against it.
  (mt/test-driver :athena
    (mt/dataset diff-time-zones-athena-cases
      (mt/with-temp [:model/Card card (qp.test-util/card-with-source-metadata-for-query
                                       (mt/native-query {:query diff-time-zones-athena-cases-query}))]
        (let [diffs
              (fn [a-str b-str]
                (let [units   [:second :minute :hour :day :week :month :quarter :year]
                      results (mt/process-query
                               {:database (mt/id)
                                :type     :query
                                :query    {:filter [:and
                                                    [:= a-str [:field "a_dt_tz_text" {:base-type :type/Text}]]
                                                    [:= b-str [:field "b_dt_tz_text" {:base-type :type/Text}]]]
                                           :expressions  (into {}
                                                               (for [unit units]
                                                                 [(name unit) [:datetime-diff
                                                                               [:field "a_dt_tz" {:base-type :type/DateTime}]
                                                                               [:field "b_dt_tz" {:base-type :type/DateTime}]
                                                                               unit]]))
                                           :fields       (into [] (for [unit units]
                                                                    [:expression (name unit)]))
                                           :source-table (str "card__" (u/the-id card))}})]
                  (->> results
                       (mt/formatted-rows (repeat (count units) int))
                       first
                       (zipmap units))))]
          (qp-test.date-time-zone-functions-test/run-datetime-diff-time-zone-tests! diffs))))))

(deftest ^:parallel database-supports-schemas-test
  (doseq [[schemas-supported? details] [[true? {}]
                                        [true? {:dbname nil}]
                                        [true? {:dbname ""}]
                                        [true? {:schema-filters-type "inclusion" :schema-filters-patterns "db_name"}]
                                        [false? {:dbname "db_name"}]]]
    (is (schemas-supported? (driver/database-supports? :athena :schemas {:lib/type :metadata/database
                                                                         :id       1
                                                                         :details  details})))))

(deftest ^:parallel athena-describe-database
  (mt/test-driver :athena
    (testing "when the dbname is specified describe-database only returns tables from that database and does not include the schema"
      (is (= {:tables #{{:name "users", :schema nil, :description nil}
                        {:name "venues", :schema nil, :description nil}
                        {:name "categories", :schema nil, :description nil}
                        {:name "checkins", :schema nil, :description nil}
                        {:name "orders", :schema nil, :description nil}
                        {:name "people", :schema nil, :description nil}
                        {:name "products", :schema nil, :description nil}
                        {:name "reviews", :schema nil, :description nil}}}
             (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider))))))
    (testing "when the dbname is not specified describe-database returns tables from all databases and does include the schema"
      (mt/with-temp [:model/Database db {:engine :athena,
                                         :details (dissoc (:details (mt/db)) :dbname)}]
        (let [tables (driver/describe-database driver/*driver* (driver.u/ensure-lib-database db))
              ;; athena CI has many (possibly changing) databases so we'll just filter for a few
              filter-dbs #{"v3_test_data" "airports" "db_router_data" "db_routed_data" "diff_time_zones_athena_cases"}
              filtered-tables {:tables (set (filter (comp filter-dbs :schema) (:tables tables)))}]
          (is (= {:tables #{{:name "venues", :schema "v3_test_data", :description nil}
                            {:name "users", :schema "v3_test_data", :description nil}
                            {:name "categories", :schema "v3_test_data", :description nil}
                            {:name "people", :schema "v3_test_data", :description nil}
                            {:name "reviews", :schema "v3_test_data", :description nil}
                            {:name "checkins", :schema "v3_test_data", :description nil}
                            {:name "products", :schema "v3_test_data", :description nil}
                            {:name "orders", :schema "v3_test_data", :description nil}
                            {:name "continent", :schema "airports", :description nil}
                            {:name "country", :schema "airports", :description nil}
                            {:name "region", :schema "airports", :description nil}
                            {:name "airport", :schema "airports", :description nil}
                            {:name "municipality", :schema "airports", :description nil}
                            {:name "t", :schema "db_routed_data", :description nil}
                            {:name "t", :schema "db_router_data", :description nil}
                            {:name "times", :schema "diff_time_zones_athena_cases", :description nil}}}
                 filtered-tables)))))
    (testing "without a dbname, describe-database only returns tables from the databases in the schema filter"
      (doseq [patterns ["db_routed_data,db_router_data" "db_routed_dat*,db_router_dat*"]]
        (testing (pr-str patterns)
          (mt/with-temp [:model/Database db {:engine  :athena
                                             :details (-> (:details (mt/db))
                                                          (dissoc :dbname)
                                                          (assoc :schema-filters-type     "inclusion"
                                                                 :schema-filters-patterns patterns))}]
            (is (= {:tables #{{:name "t", :schema "db_routed_data", :description nil}
                              {:name "t", :schema "db_router_data", :description nil}}}
                   (driver/describe-database driver/*driver* (driver.u/ensure-lib-database db))))))))))

(deftest ^:parallel regex-text-parameters-in-native-template-tags-test
  (testing "Text parameters should be compiled inline (#33878)"
    (driver/with-driver :athena
      (letfn [(query-with-param [parameter-value]
                {:lib/type     :mbql/query
                 :lib/metadata meta/metadata-provider
                 :database     (meta/id)
                 :stages       [{:lib/type      :mbql.stage/native
                                 :template-tags {"category_name" {:name         "category_name"
                                                                  :display-name "Category name"
                                                                  :type         :text
                                                                  :required     true}}
                                 :native        "SELECT * FROM categories WHERE regexp_like(name, {{category_name}})"}]
                 :parameters   [{:type   :text
                                 :target [:variable [:template-tag "category_name"]]
                                 :value  parameter-value}]})]
        (are [parameter-value expected] (=? {:query expected}
                                            (qp.compile/compile (query-with-param parameter-value)))
          "^(?!.*\btrial_text\b).*$"
          "SELECT * FROM categories WHERE regexp_like(name, '^(?!.*\btrial_text\b).*$')"

          ;; should escape single quotes
          "'); OR 1 = 1 --"
          "SELECT * FROM categories WHERE regexp_like(name, '''); OR 1 = 1 --')")))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:hostname "a;b" :region "us-east-1" :s3_staging_dir "s3://b/"}
                   {:region "us-east-1;b" :s3_staging_dir "s3://b/"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :athena details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

;;; IAM authentication manual testing procedure

;; IAM authentication is one of those features that we get for free from the
;; underlying Athena JDBC driver, but it's not something we can test in CI
;; because it depends on metadata that's present on the EC2 node but not present
;; on the CI runner. In order to test IAM authentication, you have to spin up
;; EC2 nodes yourself and test manually unfortunately.

;; Create an IAM role that has access to all the "athena:*" actions
;; as well as "s3:PutObject", "s3:GetObject", "s3:AbortMultipartUpload",
;; "s3:ListBucket", "s3:GetBucketLocation" on resource: "*".

;; Ensure you have a bucket for test results. It should be in the same region
;; you're running your EC2 node.

;; Start an EC2 node that's at least a t2.medium with the IAM instance profile
;; you just created. SSH in (with -L 3000:localhost:3000).

;; $ apt update && sudo apt install -y openjdk-21-jre-headless
;; $ wcurl https://downloads.metabase.com/latest/metabase.jar
;; $ java -jar metabase.jar

;; Log into http://localhost:3000 and add an Athena database with the region and
;; the bucket but with the access key and secret key left empty. If the IAM role
;; is set up correctly, you should be able to hit "Test connection" and succeed.

;;; Assuming roles

;; https://docs.aws.amazon.com/sdkref/latest/guide/feature-assume-role-credentials.html

;; The Athena JDBC driver also supports using the machine's IAM role (A) to
;; assume a different role (B) where A does not have access to Athena but B does
;; and A has access to assume role B.

;; Role A needs access to the "sts:AssumeRole" action with the resource set to
;; the ARN of role B, like "arn:aws:iam::488208231899:role/phil-athena-role"

;; On the EC2 node you'll need to create a credential profiles file containing
;; something like:

;; [profile athena-role]
;; credential_source = Ec2InstanceMetadata
;; role_arn = arn:aws:iam::488208231899:role/athena-role

;; The documentation is not clear about this, but you have to point set the
;; AWS_CREDENTIAL_PROFILES_FILE env var to point to the credentials profile file
;; before it'll be used. Finally you'll need the following as additional options:

;; CredentialsProvider=ProfileCredentials;ProfileName=athena-role;
