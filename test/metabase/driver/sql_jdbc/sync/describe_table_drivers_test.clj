(ns ^:mb/driver-tests metabase.driver.sql-jdbc.sync.describe-table-drivers-test
  "The tests from [[metabase.driver.sql-jdbc.sync.describe-table-test]] that exercise database drivers."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.mysql-test :as mysql-test]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql-jdbc.sync.describe-table-test :as describe-table-test]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.timeseries-test.util :as tqpt]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- uses-default-describe-table? [driver]
  (and (identical? (get-method driver/describe-table :sql-jdbc) (get-method driver/describe-table driver))
       (not (driver.u/supports? driver :describe-fields nil))))

(defn- uses-default-describe-fields? [driver]
  (and (identical? (get-method driver/describe-fields :sql-jdbc) (get-method driver/describe-fields driver))
       (driver.u/supports? driver :describe-fields nil)))

(defn- sql-jdbc-drivers-using-default-describe-table-or-fields-impl
  "All SQL JDBC drivers that use the default SQL JDBC implementation of `describe-table`, or `describe-fields`."
  []
  (set
   (filter
    (fn [driver]
      (or (uses-default-describe-table? driver)
          (uses-default-describe-fields? driver)))
    (descendants driver/hierarchy :sql-jdbc))))

(deftest ^:parallel describe-table-test
  (mt/test-driver :h2
    (assert (uses-default-describe-table? :h2)
            "Make sure H2 uses the default `describe-table` implementation")
    (is (= {:name "VENUES"
            :fields
            #{{:name                       "ID"
               :database-type              "BIGINT"
               :base-type                  :type/BigInteger
               :database-position          0
               :pk?                        true
               :database-required          false
               :database-is-auto-increment true
               :database-is-generated      false
               :database-is-nullable       false
               :jdbc-type                  java.sql.Types/BIGINT
               :json-unfolding             false}
              {:name                       "NAME"
               :database-type              "CHARACTER VARYING"
               :base-type                  :type/Text
               :database-position          1
               :database-required          false
               :database-is-auto-increment false
               :database-is-generated      false
               :database-is-nullable       true
               :jdbc-type                  java.sql.Types/VARCHAR
               :json-unfolding             false}
              {:name                       "CATEGORY_ID"
               :database-type              "INTEGER"
               :base-type                  :type/Integer
               :database-position          2
               :database-required          false
               :database-is-auto-increment false
               :database-is-generated      false
               :database-is-nullable       true
               :jdbc-type                  java.sql.Types/INTEGER
               :json-unfolding             false}
              {:name                       "LATITUDE"
               :database-type              "DOUBLE PRECISION"
               :base-type                  :type/Float
               :database-position          3
               :database-required          false
               :database-is-auto-increment false
               :database-is-generated      false
               :database-is-nullable       true
               :jdbc-type                  java.sql.Types/FLOAT
               :json-unfolding             false}
              {:name                       "LONGITUDE"
               :database-type              "DOUBLE PRECISION"
               :base-type                  :type/Float
               :database-position          4
               :database-required          false
               :database-is-auto-increment false
               :database-is-generated      false
               :database-is-nullable       true
               :jdbc-type                  java.sql.Types/FLOAT
               :json-unfolding             false}
              {:name                       "PRICE"
               :database-type              "INTEGER"
               :base-type                  :type/Integer
               :database-position          5
               :database-required          false
               :database-is-auto-increment false
               :database-is-generated      false
               :database-is-nullable       true
               :jdbc-type                  java.sql.Types/INTEGER
               :json-unfolding             false}}}
           (driver/describe-table :h2 (lib.metadata/database (mt/metadata-provider)) {:name "VENUES"})))))

(defn- describe-fields-for-table [db table]
  (let [driver (driver.u/database->driver db)
        db     (driver.u/ensure-lib-database db)]
    (sort-by :database-position
             (if (driver.u/supports? driver :describe-fields db)
               (vec (m/mapply driver/describe-fields
                              driver
                              db
                              (cond-> {:table-names [(:name table)]}
                                (:schema table) (assoc :schema-names [(:schema table)]))))
               (:fields (driver/describe-table driver db table))))))

(deftest ^:parallel describe-fields-shared-attributes-test
  (testing "common metadata attributes"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (is (=?
           [[0 false true (driver/database-supports? driver/*driver* :metabase.driver.sql-jdbc.sync.describe-table-test/describe-pks (mt/db))]
            [1 false false false]
            [2 false false false]
            [3 false false false]
            [4 false false false]
            [5 false false false]]
           (sort-by
            :first
            (map (juxt :database-position
                       :database-required
                       :database-is-auto-increment
                       (comp boolean :pk?))
                 (describe-fields-for-table (mt/db) (t2/select-one :model/Table :id (mt/id :venues))))))))))

(deftest ^:parallel describe-fields-shared-attributes-test-2
  (testing "common metadata attributes"
    (mt/test-drivers (mt/normal-drivers-without-feature :actions)
      (is (=?
           [[0 (driver/database-supports? driver/*driver* :metabase.driver.sql-jdbc.sync.describe-table-test/describe-pks (mt/db))]
            [1 false]
            [2 false]
            [3 false]
            [4 false]
            [5 false]]
           (sort-by
            :first
            (map (juxt :database-position (comp boolean :pk?))
                 (describe-fields-for-table (mt/db) (t2/select-one :model/Table :id (mt/id :venues))))))))))

(deftest ^:parallel database-types-fallback-test
  (mt/test-drivers (apply disj (sql-jdbc-drivers-using-default-describe-table-or-fields-impl)
                          (tqpt/timeseries-drivers))
    (let [org-result-set-seq (mt/original-fn #'jdbc/result-set-seq)]
      (mt/with-dynamic-fn-redefs [jdbc/result-set-seq (fn [& args]
                                                        (map #(dissoc % :type_name) (apply org-result-set-seq args)))]
        (is (= #{{:name "longitude"   :base-type :type/Float}
                 {:name "category_id" :base-type :type/Integer}
                 {:name "price"       :base-type :type/Integer}
                 {:name "latitude"    :base-type :type/Float}
                 {:name "name"        :base-type :type/Text}
                 {:name "id"          :base-type :type/Integer}}
               (->> (describe-fields-for-table (mt/db) (t2/select-one :model/Table :id (mt/id :venues)))
                    (map (fn [{:keys [name base-type]}]
                           {:name      (u/lower-case-en name)
                            :base-type (if (or
                                             ; H2 DBs returns the ID as BigInt, Oracle as Decimal, snowflake number
                                            (isa? base-type :type/Integer)
                                            (isa? base-type :type/Decimal)
                                            (and (not (isa? base-type :type/Float)) (isa? base-type :type/Number)))
                                         :type/Integer
                                         base-type)}))
                    set)))))))

(deftest calculated-semantic-type-test
  (mt/test-drivers (apply disj (sql-jdbc-drivers-using-default-describe-table-or-fields-impl)
                          (tqpt/timeseries-drivers))
    (with-redefs [sql-jdbc.sync.interface/column->semantic-type (fn [_driver _database-type column-name]
                                                                  (when (= (u/lower-case-en column-name) "longitude")
                                                                    :type/Longitude))]
      (is (= [["longitude" :type/Longitude]]
             (->> (describe-fields-for-table (mt/db) (t2/select-one :model/Table :id (mt/id :venues)))
                  (filter :semantic-type)
                  (map (juxt (comp u/lower-case-en :name) :semantic-type))))))))

(deftest ^:parallel get-table-pks-test
  ;; FIXME: this should works for all sql drivers
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (sql-jdbc.execute/do-with-connection-with-options
     driver/*driver*
     (mt/id)
     nil
     (fn [conn]
       (is (= ["id"]
              (sql-jdbc.describe-table/get-table-pks driver/*driver* conn "test-data" (t2/select-one :model/Table :id (mt/id :venues)))))))))

;;; ------------------------------------------- Tests for netsed field columns --------------------------------------------

(deftest ^:parallel json-details-only-test
  (testing "fields with base-type=type/JSON should have visibility-type=details-only, unlike other fields."
    (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
      (when-not (mysql/mariadb? (mt/db))
        (mt/dataset json
          (let [table (t2/select-one :model/Table :id (mt/id :json))]
            (sql-jdbc.execute/do-with-connection-with-options
             driver/*driver*
             (mt/id)
             nil
             (fn [^java.sql.Connection conn]
               (let [fields     (sql-jdbc.describe-table/describe-table-fields driver/*driver* conn table nil)
                     json-field (first (filter #(= (:name %) "json_bit") fields))
                     text-field (first (filter #(= (:name %) "bloop") fields))]
                 (is (= :details-only
                        (:visibility-type json-field)))
                 (is (nil? (:visibility-type text-field))))))))))))

(defn- json-semantic-type []
  (when (driver/database-supports? driver/*driver* :metabase.driver.sql-jdbc.sync.describe-table-test/serialized-json-semantic-type (mt/db))
    :type/SerializedJSON))

(deftest ^:parallel nested-field-column-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (mt/dataset json
      (when-not (mysql/mariadb? (mt/db))
        (testing "Nested field column listing"
          (is (= [:type/JSON (json-semantic-type)]
                 (->> (sql-jdbc.sync/describe-table driver/*driver*
                                                    (lib.metadata/database (mt/metadata-provider))
                                                    (t2/select-one :model/Table :id (mt/id "json")))
                      :fields
                      (filter #(= (:name %) "json_bit"))
                      first
                      ((juxt :base-type :semantic-type)))))
          (is (= #{{:name "json_bit → 1234123412314"
                    :database-type "timestamp"
                    :base-type :type/DateTime
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "1234123412314"]}
                   {:name "json_bit → boop"
                    :database-type "timestamp"
                    :base-type :type/DateTime
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "boop"]}
                   {:name "json_bit → genres"
                    :database-type "text"
                    :base-type :type/Array
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "genres"]}
                   {:name "json_bit → 1234"
                    :database-type "decimal"
                    :base-type :type/Integer
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "1234"]}
                   {:name "json_bit → doop"
                    :database-type "text"
                    :base-type :type/Text
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "doop"]}
                   {:name "json_bit → noop"
                    :database-type "timestamp"
                    :base-type :type/DateTime
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "noop"]}
                   {:name "json_bit → zoop"
                    :database-type "timestamp"
                    :base-type :type/DateTime
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "zoop"]}
                   {:name "json_bit → published"
                    :database-type "text"
                    :base-type :type/Text
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "published"]}
                   {:name "json_bit → title"
                    :database-type "text"
                    :base-type :type/Text
                    :database-position 0
                    :json-unfolding false
                    :visibility-type :normal
                    :nfc-path [:json_bit "title"]}}
                 (sql-jdbc.sync/describe-nested-field-columns
                  driver/*driver*
                  (lib.metadata/database (mt/metadata-provider))
                  (t2/select-one :model/Table :id (mt/id "json"))))))))))

(deftest json-columns-with-values-are-not-object-test
  (testing "able sync a db with jsonb columns where value is an array or a string #44459"
    (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns :metabase.driver.sql-jdbc.sync.describe-table-test/json-arrays-and-scalars)
      (mt/dataset (mt/dataset-definition
                   "naked_json"
                   [["json_table"
                     [{:field-name "array_col" :base-type :type/JSON}
                      {:field-name "string_col" :base-type :type/JSON}]
                     [["[1, 2, 3]" "\"just-a-string-in-a-json-column\""]]]])
        (testing "there should be no nested fields"
          (is (= #{} (sql-jdbc.sync/describe-nested-field-columns
                      driver/*driver*
                      (lib.metadata/database (mt/metadata-provider))
                      {:name "json_table" :id (mt/id "json_table")}))))
        (sync/sync-database! (mt/id))
        (is (=? (if (mysql/mariadb? (mt/db))
                  #{{:name "id"
                     :base_type :type/Integer}
                    {:name "array_col"
                     :base_type :type/Text}
                    {:name "string_col"
                     :base_type :type/Text}}
                  #{{:name "id"
                     :base_type :type/Integer}
                    {:name "array_col"
                     :base_type :type/JSON}
                    {:name "string_col"
                     :base_type :type/JSON}})
                (t2/select-fn-set #(select-keys % [:name :base_type])
                                  :model/Field :table_id (mt/id "json_table"))))))))

(deftest ^:parallel describe-big-nested-field-columns-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (mt/dataset describe-table-test/big-json
      (when-not (mysql/mariadb? (mt/db))
        (testing "limit if huge. limit it and yell warning (#23635)"
          (is (= sql-jdbc.describe-table/max-nested-field-columns
                 (count
                  (sql-jdbc.sync/describe-nested-field-columns
                   driver/*driver*
                   (lib.metadata/database (mt/metadata-provider))
                   (t2/select-one :model/Table :id (mt/id "big_json_table"))))))
          (mt/with-log-messages-for-level [messages :warn]
            (sql-jdbc.sync/describe-nested-field-columns
             driver/*driver*
             (lib.metadata/database (mt/metadata-provider))
             (t2/select-one :model/Table :id (mt/id "big_json_table")))
            ;; not only the first message: ClickHouse logs an unrelated warning before this one
            (is (some #(str/includes? (:message %) "More nested field columns detected than maximum.")
                      (messages)))))))))

(deftest ^:parallel big-nested-field-column-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (mt/dataset json
      (when-not (mysql/mariadb? (mt/db))
        (testing "Nested field column listing, but big"
          (is (= sql-jdbc.describe-table/max-nested-field-columns
                 (count (sql-jdbc.sync/describe-nested-field-columns
                         driver/*driver*
                         (lib.metadata/database (mt/metadata-provider))
                         (t2/select-one :model/Table :id (mt/id "big_json")))))))))))

(deftest long-json-sample-json-query-test
  (testing "Long JSON values should be omitted from the sample for describe-table (#45163)"
    (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
      (when-not (mysql/mariadb? (mt/db))
        (mt/with-temporary-setting-values [sql-jdbc.describe-table/nested-field-columns-value-length-limit
                                           (dec (count (json/encode {:b (apply str (repeat 10 "y"))})))]
          (mt/dataset describe-table-test/long-json
            (sync/sync-database! (mt/id) {:scan :schema})
            (let [jdbc-spec   (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                  table       (t2/select-one :model/Table :db_id (mt/id) :name "long_json_table")
                  json-fields (t2/select :model/Field :table_id (:id table) :name [:in ["short_json" "long_json"]])
                  pks         ["id"]
                  sample      (fn []
                                (let [rows (#'sql-jdbc.describe-table/sample-json-reducible-query driver/*driver* jdbc-spec table json-fields pks)]
                                  (into #{} (map #(update-vals % json/decode)) rows)))]
              (is (= #{{:short_json {"a" "x"}, :long_json {"a" "x"}}
                       {:short_json {"b" "y"}, :long_json nil}}
                     (sample)))
              (testing "If driver.sql/json-field-length is not implemented for the driver don't omit the long value"
                (letfn [(registered-dispatch-value [driver]
                          ;; remove-method needs the registered dispatch value. A child such as
                          ;; :motherduck can inherit its method from :postgres. Search the driver
                          ;; and then its parents, returning nil if no method is registered there.
                          (loop [dispatch-values [driver]]
                            (when (seq dispatch-values)
                              (or (m/find-first #(contains? (methods driver.sql/json-field-length) %) dispatch-values)
                                  (recur (into [] (mapcat #(parents driver/hierarchy %)) dispatch-values))))))
                        (do-with-removed-method [thunk]
                          (if-let [dispatch-value (registered-dispatch-value driver/*driver*)]
                            (let [original-method (get-method driver.sql/json-field-length dispatch-value)]
                              (remove-method driver.sql/json-field-length dispatch-value)
                              (try
                                (thunk)
                                (finally
                                  (defmethod driver.sql/json-field-length dispatch-value [driver field]
                                    (original-method driver field)))))
                            (thunk)))]
                  ;; a driver with its own sample query, such as ClickHouse, does not use `json-field-length`
                  (when (registered-dispatch-value driver/*driver*)
                    (do-with-removed-method
                     (fn []
                       (is (= #{{:short_json {"a" "x"}, :long_json {"a" "x"}}
                                {:short_json {"b" "y"}, :long_json {"b" "yyyyyyyyyy"}}}
                              (sample))))))))
              (testing "The resulting synced fields exclude the field that corresponds to the long value"
                (is (= #{"id"
                         "short_json"
                         "long_json"
                         "short_json → a"
                         "short_json → b"
                         "long_json → a"} ; note there is no "long_json → b" because it was excluded from the sample
                       (t2/select-fn-set :name :model/Field :table_id (:id table), :active true)))))))))))

(deftest json-unwrapping-bigint-and-boolean
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (when-not (mysql/mariadb? (mt/db))
      (mt/dataset describe-table-test/json-unwrap-bigint-and-boolean
        (sync/sync-database! (mt/id))
        (testing "Fields marked as :type/SerializedJSON are fingerprinted that way"
          (is (= #{{:name "id", :base_type :type/Integer, :semantic_type :type/PK}
                   {:name "jsoncol", :base_type :type/JSON, :semantic_type (json-semantic-type)}
                   {:name "jsoncol → myint", :base_type :type/Number, :semantic_type nil}
                   {:name "jsoncol → mybool", :base_type :type/Boolean, :semantic_type nil}}
                 (mysql-test/db->fields (mt/db)))))
        (testing "Nested field columns are correct"
          (is (= #{{:name              "jsoncol → mybool"
                    :database-type     "boolean"
                    :base-type         :type/Boolean
                    :database-position 0
                    :json-unfolding    false
                    :visibility-type   :normal
                    :nfc-path          [:jsoncol "mybool"]}
                   {:name              "jsoncol → myint"
                    :database-type     "decimal"
                    :base-type         :type/Number
                    :database-position 0
                    :json-unfolding    false
                    :visibility-type   :normal
                    :nfc-path          [:jsoncol "myint"]}}
                 (sql-jdbc.sync/describe-nested-field-columns
                  driver/*driver*
                  (lib.metadata/database (mt/metadata-provider))
                  (t2/select-one :model/Table :id (mt/id "bigint-and-bool-table"))))))))))

;; Tests for composite pks are in driver specific ns
;; metabase.driver.postgres-test/sync-json-with-composite-pks-test
;; metabase.driver.mysql-test/sync-json-with-composite-pks-test

(deftest json-fetch-last-on-table-with-ids-test
  (mt/test-drivers (mt/normal-drivers-with-feature :nested-field-columns)
    (let [original-get-table-pks sql-jdbc.describe-table/get-table-pks]
      ;; all table defined by `mt/defdataset` will have an pk column my default
      ;; so we need a little trick to test case that a table doesn't have a pk
      (with-redefs [sql-jdbc.describe-table/get-table-pks      (fn [driver conn db-name-or-nil table]
                                                                 (condp = (:name table)
                                                                   "json_without_pk"
                                                                   []

                                                                   (original-get-table-pks driver conn db-name-or-nil table)))
                    table-rows-sample/nested-field-sample-limit 4]
        (mt/dataset describe-table-test/json-int-turn-string
          (when-not (mysql/mariadb? (mt/db))
            (sync/sync-database! (mt/id))
            (testing "if table has an pk, we fetch both first and last rows thus detect the change in type"
              (is (= [{:name              "json_col → int_turn_string"
                       :database-type     "text"
                       :base-type         :type/Text
                       :database-position 0
                       :json-unfolding    false
                       :visibility-type   :normal
                       :nfc-path          [:json_col "int_turn_string"]}]
                     (into [] (sql-jdbc.sync/describe-nested-field-columns
                               driver/*driver*
                               (lib.metadata/database (mt/metadata-provider))
                               (t2/select-one :model/Table :db_id (mt/id) :name "json_with_pk")))))
              (testing "if table doesn't have pk, we fail to detect the change in type but it still syncable"
                (is (= [{:name              "json_col → int_turn_string"
                         :database-type     "decimal"
                         :base-type         :type/Integer
                         :database-position 0
                         :json-unfolding    false
                         :visibility-type   :normal
                         :nfc-path          [:json_col "int_turn_string"]}]
                       (into [] (sql-jdbc.sync/describe-nested-field-columns
                                 driver/*driver*
                                 (lib.metadata/database (mt/metadata-provider))
                                 (t2/select-one :model/Table :db_id (mt/id) :name "json_without_pk")))))))))))))

(defn- describe-table-indexes
  [table]
  (let [database (mt/db)
        driver driver/*driver*
        lowercase-value (fn [index]
                          (update index :value #(if (string? %)
                                                  (u/lower-case-en %)
                                                  (map u/lower-case-en %))))]
    (if (driver/database-supports? driver :describe-indexes database)
      (into #{}
            (comp
             (map (fn [{:keys [field-name]}] {:type :normal-column-index :value field-name}))
             (map lowercase-value))
            (driver/describe-indexes driver (driver.u/ensure-lib-database database) {:table-names [(:name table)]}))
      (into #{}
            (map lowercase-value)
            (driver/describe-table-indexes driver (driver.u/ensure-lib-database database) table)))))

(deftest describe-table-indexes-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+features [:index-info]})
    (mt/with-temp-test-data
      [["single_index"
        [{:field-name "indexed" :indexed? true :base-type :type/Integer}
         {:field-name "not-indexed" :indexed? false :base-type :type/Integer}]
        [[1 2]]]
       ["composite_index"
        [{:field-name "first" :indexed? false :base-type :type/Integer}
         {:field-name "second" :indexed? false :base-type :type/Integer}]
        [[1 2]]]]
      (testing "single column indexes are synced correctly"
        (is (= #{{:type :normal-column-index :value "id"}
                 {:type :normal-column-index :value "indexed"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :single_index))))))
      (testing "for composite indexes, we only care about the 1st column"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/create-index-sql driver/*driver* "composite_index" ["first" "second"]))
        (sync/sync-database! (mt/id))
        (is (= #{{:type :normal-column-index :value "id"}
                 {:type :normal-column-index :value "first"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :composite_index)))))))))

(defmethod driver/database-supports? [::driver/driver ::unique-index]
  [_driver _feature _database]
  true)

(doseq [driver [:h2 :sqlite :sqlserver]]
  (defmethod driver/database-supports? [driver ::unique-index]
    [_driver _feature _database]
    false))

(deftest describe-table-indexes-unique-index-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+features [:index-info ::unique-index]})
    (mt/with-temp-test-data
      [["unique_index"
        [{:field-name "column" :indexed? false :base-type :type/Integer}]
        [[1 2]]]]
      (testing "unique index"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/create-index-sql driver/*driver* "unique_index" ["column"] {:method "hash"}))
        (is (= #{{:type :normal-column-index :value "id"}
                 {:type :normal-column-index :value "column"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :unique_index)))))))))

(deftest describe-table-indexes-hashed-index-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+features [:index-info]})
    (mt/with-temp-test-data
      [["hashed_index"
        [{:field-name "column" :indexed? false :base-type :type/Integer}]
        [[1 2]]]]
      (testing "hashed index"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/create-index-sql driver/*driver* "hashed_index" ["column"] {:unique? true}))
        (is (= #{{:type :normal-column-index :value "id"}
                 {:type :normal-column-index :value "column"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :hashed_index)))))))))

(defmethod driver/database-supports? [::driver/driver ::clustered-index]
  [_driver _feature _database]
  false)

(defmethod driver/database-supports? [:postgres ::clustered-index]
  [_driver _feature _database]
  true)

(deftest describe-table-indexes-clustered-index-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+features [:index-info ::clustered-index]})
    (mt/with-temp-test-data
      [["clustered_index"
        [{:field-name "column" :indexed? false :base-type :type/Integer}]
        [[1 2]]]]
      (testing "clustered index"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/create-index-sql driver/*driver* "clustered_index" ["column"]))
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       "CLUSTER clustered_index USING idx_clustered_index_column;")
        (is (= #{{:type :normal-column-index :value "id"}
                 {:type :normal-column-index :value "column"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :clustered_index)))))))))

;; FIXME: sqlsever supports conditional index too, but the sqlserver jdbc does not return filter_condition
;; for those indexes so we can't filter those out.
(defmethod driver/database-supports? [::driver/driver ::conditional-index]
  [_driver _feature _database]
  false)

(defmethod driver/database-supports? [:postgres ::conditional-index]
  [_driver _feature _database]
  true)

(deftest describe-table-indexes-conditional-index-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+features [:index-info ::conditional-index]})
    (mt/with-temp-test-data
      [["conditional_index"
        [{:field-name "column" :indexed? false :base-type :type/Integer}]
        [[1 2]]]]
      (testing "conditional index are ignored"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/create-index-sql driver/*driver* "conditional_index" ["column"] {:condition "id > 2"}))
        (is (= #{{:type :normal-column-index :value "id"}}
               (describe-table-indexes (t2/select-one :model/Table :id (mt/id :conditional_index)))))))))

(deftest ^:parallel describe-fields-are-sorted-test
  (mt/test-drivers (mt/normal-drivers-with-feature :describe-fields)
    (let [returned-fields (into [] (driver/describe-fields driver/*driver* (lib.metadata/database (mt/metadata-provider))))
          sorted-fields (sort-by (juxt :table-schema :table-name :database-position) returned-fields)]
      (is (= sorted-fields
             returned-fields)))))

(deftest describe-view-fields
  (mt/test-drivers (set/union (mt/normal-drivers-with-feature :metabase.driver.sql-jdbc.sync.describe-table-test/describe-materialized-view-fields :test/dynamic-dataset-loading)
                              (mt/normal-drivers-with-feature :metabase.driver.sql-jdbc.sync.describe-table-test/describe-view-fields :test/dynamic-dataset-loading))
    (mt/with-temp-test-data [["orders"
                              [{:field-name "user_id", :base-type :type/Integer}
                               {:field-name "product_id", :base-type :type/Integer}
                               {:field-name "subtotal", :base-type :type/Float}
                               {:field-name "tax", :base-type :type/Float}
                               {:field-name "total", :base-type :type/Float}
                               {:field-name "discount", :base-type :type/Float}
                               {:field-name "created_at", :base-type :type/DateTimeWithTZ}
                               {:field-name "quantity", :base-type :type/Integer}]
                              [[1 14 37.65 2.07 39.72 nil #t "2019-02-11T21:40:27.892Z" 2]]]]
      (doseq [materialized? (cond-> []
                              (driver/database-supports? driver/*driver* :metabase.driver.sql-jdbc.sync.describe-table-test/describe-view-fields nil)
                              (conj false)
                              (driver/database-supports? driver/*driver* :metabase.driver.sql-jdbc.sync.describe-table-test/describe-materialized-view-fields nil)
                              (conj true))
              :let [view-name (if materialized? "orders_m" "orders_v")
                    table-name "orders"]]
        (try
          (testing (if materialized? "Materialized View" "View")
            (tx/drop-view! driver/*driver* (mt/db) view-name {:materialized? materialized?})
            (tx/create-view-of-table! driver/*driver* (mt/db) view-name table-name {:materialized? materialized?})
            (sync/sync-database! (mt/id) {:scan :schema})
            (let [orders-id (:id (tx/metabase-instance (tx/map->TableDefinition {:table-name table-name}) (mt/db)))
                  view-instance (tx/metabase-instance (tx/map->TableDefinition {:table-name view-name}) (mt/db))
                  orders-m-id (:id view-instance)
                  non-view-fields (t2/select-fn-vec
                                   (juxt (comp u/lower-case-en :name) :base_type :database_position)
                                   :model/Field
                                   :table_id orders-id
                                   {:order-by [:database_position]})
                  view-fields (t2/select-fn-vec
                               (juxt (comp u/lower-case-en :name) :base_type :database_position)
                               :model/Field
                               :table_id orders-m-id
                               {:order-by [:database_position]})]
              (is (contains? (into #{} (map :name) (:tables (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))))
                             (:name view-instance)))
              (is (some? orders-m-id))
              (is (some? orders-id))
              (is (= 9 (count view-fields)))
              (is (= non-view-fields view-fields))))
          (catch Exception e
            (is (nil? e) "This should not happen")
            (log/error e "Exception occurred."))
          (finally
            (tx/drop-view! driver/*driver* (mt/db) view-name {:materialized? materialized?})))))))
