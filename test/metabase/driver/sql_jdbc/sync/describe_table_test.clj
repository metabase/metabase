(ns metabase.driver.sql-jdbc.sync.describe-table-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(deftest describe-auto-increment-on-non-pk-field-test
  (testing "a non-pk field with auto-increment should be have metabase_field.database_is_auto_increment=true"
    (one-off-dbs/with-blank-db
      (doseq [statement [;; H2 needs that 'guest' user for QP purposes. Set that up
                         "CREATE USER IF NOT EXISTS GUEST PASSWORD 'guest';"
                         ;; Keep DB open until we say otherwise :)
                         "SET DB_CLOSE_DELAY -1;"
                         ;; create table & load data
                         "DROP TABLE IF EXISTS \"birds\";"
                         "CREATE TABLE \"employee_counter\" (\"id\" INTEGER AUTO_INCREMENT PRIMARY KEY, \"count\" INTEGER AUTO_INCREMENT, \"rank\" INTEGER NOT NULL)"
                         "GRANT ALL ON \"employee_counter\" TO GUEST;"]]
        (jdbc/execute! one-off-dbs/*conn* [statement]))
      (sync/sync-database! (mt/id))
      (is (= {:fields #{{:base-type                  :type/Integer
                         :database-is-auto-increment true
                         :database-is-generated      false
                         :database-is-nullable       false
                         :database-position          0
                         :database-required          false
                         :database-type              "INTEGER"
                         :jdbc-type                  java.sql.Types/INTEGER
                         :name                       "id"
                         :pk?                        true
                         :json-unfolding             false}
                        {:base-type                  :type/Integer
                         :database-is-auto-increment true
                         :database-is-generated      false
                         :database-is-nullable       false
                         :database-position          1
                         :database-required          false
                         :database-type              "INTEGER"
                         :jdbc-type                  java.sql.Types/INTEGER
                         :name                       "count"
                         :json-unfolding             false}
                        {:base-type                  :type/Integer
                         :database-is-auto-increment false
                         :database-is-generated      false
                         :database-is-nullable       false
                         :database-position          2
                         :database-required          true
                         :database-type              "INTEGER"
                         :jdbc-type                  java.sql.Types/INTEGER
                         :name                       "rank"
                         :json-unfolding             false}}
              :name "employee_counter"}
             (sql-jdbc.describe-table/describe-table :h2 (lib.metadata/database (mt/metadata-provider)) {:name "employee_counter"}))))))

(defmethod driver/database-supports? [::driver/driver ::describe-pks]
  [driver _feature database]
  ;; This is a decent proxy for drivers that set the `pk?` metadata field.
  (driver/database-supports? driver :metadata/key-constraints database))

;; These drivers set the `:pk?` field even though they do no support key-constriants
(doseq [driver [:mongo :sqlite]]
  (defmethod driver/database-supports? [driver ::describe-pks]
    [_driver _feature _database]
    true))

(deftest ^:parallel type-by-parsing-string
  (testing "type-by-parsing-string"
    (are [v expected] (= expected
                         (#'sql-jdbc.describe-table/type-by-parsing-string v))
      "bleh"                           java.lang.String
      "2017-01-13T17:09:42.411"        java.time.LocalDateTime
      "2012-04-23 18:44:43.511000000"  java.time.LocalDateTime
      "2012-04-23 18:44:43.5110000000" java.lang.String
      11111                            java.lang.Long)))

(deftest ^:parallel row->types-test
  (testing "none object rows ignored properly in JSON row->types (#21752, #44459)"
    (let [arr-row    {:bob (json/encode [:bob :cob :dob 123 "blob"])}
          obj-row    {:zlob (json/encode {:blob Long/MAX_VALUE})}
          string-row {:naked (json/encode "string")}]
      (is (= {} (#'sql-jdbc.describe-table/json-map->types string-row)))
      (is (= {} (#'sql-jdbc.describe-table/json-map->types arr-row)))
      (is (= {[:zlob "blob"] java.lang.Long} (#'sql-jdbc.describe-table/json-map->types obj-row)))))
  (testing "JSON json-map->types handles bigint OK (#22732)"
    (let [int-row   {:zlob (json/encode {"blob" (inc (bigint Long/MAX_VALUE))})}
          float-row {:zlob "{\"blob\": 12345678901234567890.12345678901234567890}"}]
      (is (= {[:zlob "blob"] clojure.lang.BigInt} (#'sql-jdbc.describe-table/json-map->types int-row)))
      ;; no idea how to force it to use BigDecimal here
      (is (= {[:zlob "blob"] Double} (#'sql-jdbc.describe-table/json-map->types float-row))))))

(deftest ^:parallel json-array-and-number-merge-to-text-test
  (testing "JSON arrays and numbers at one path merge to text whatever the row order (#59381)"
    (let [merged-types (fn [json-strings]
                         (transduce (map #(#'sql-jdbc.describe-table/json-map->types {:col %}))
                                    #'sql-jdbc.describe-table/describe-json-rf
                                    json-strings))
          arr          "{\"field\": [1]}"
          num          "{\"field\": 1}"]
      (doseq [rows [[arr arr num num]
                    [num num arr arr]
                    [arr num arr num]]]
        (is (= {[:col "field"] String}
               (merged-types rows)))))))

(deftest ^:parallel key-limit-test
  (testing "we don't read too many keys even from long jsons"
    (let [data (into {} (for [i (range (* 2 @#'sql-jdbc.describe-table/max-nested-field-columns))]
                          [(str "key" i) i]))]
      ;; inc the limit since we go 1 over the limit, see comment in `json->types`
      (is (= (inc @#'sql-jdbc.describe-table/max-nested-field-columns)
             (count (#'sql-jdbc.describe-table/json-map->types {:k (json/encode data)})))))))

(deftest ^:parallel describe-nested-field-columns-test
  (testing "json-map->types"
    (let [row   {:bob (json/encode {:dobbs {:robbs 123} :cobbs [1 2 3]})}
          types {[:bob "cobbs"] clojure.lang.PersistentVector
                 [:bob "dobbs" "robbs"] java.lang.Long}]
      (is (= types (#'sql-jdbc.describe-table/json-map->types row)))))
  (testing "JSON json-map->types handles bigint that comes in and gets interpreted as Java bigint OK (#22732)"
    (let [int-row   {:zlob (json/encode {"blob" (java.math.BigInteger. "123124124312134235234235345344324352")})}]
      (is (= #{{:name              "zlob → blob"
                :database-type     "decimal"
                :base-type         :type/BigInteger
                :database-position 0
                :json-unfolding    false
                :visibility-type   :normal
                :nfc-path          [:zlob "blob"]}}
             (-> int-row
                 (#'sql-jdbc.describe-table/json-map->types)
                 (#'sql-jdbc.describe-table/field-types->fields)))))))

;; A driver turns this off when it does not give JSON columns the `:type/SerializedJSON` semantic type.
(defmethod driver/database-supports? [::driver/driver ::serialized-json-semantic-type]
  [_driver _feature _database]
  true)

;; A driver turns this off when its JSON columns cannot hold JSON arrays and scalars.
(defmethod driver/database-supports? [::driver/driver ::json-arrays-and-scalars]
  [_driver _feature _database]
  true)

(mt/defdataset big-json
  [["big_json_table"
    [{:field-name "big_json" :base-type :type/JSON}]
    [[(json/encode (into {} (for [x (range 300)] [x :dobbs])))]]]])

(mt/defdataset long-json
  [["long_json_table"
    ;; `short_json` and `long_json` have the same schema
    ;; in the first row, both have an "a" key.
    ;; in the second row, both have a "b" key, except `long_json` has a longer value.
    [{:field-name "short_json", :base-type :type/JSON}
     {:field-name "long_json",  :base-type :type/JSON}]
    [[(json/encode {:a "x"}) (json/encode {:a "x"})]
     [(json/encode {:b "y"}) (json/encode {:b (apply str (repeat 10 "y"))})]]]])

(mt/defdataset json-unwrap-bigint-and-boolean
  "Used for testing mysql json value unwrapping"
  [["bigint-and-bool-table"
    [{:field-name "jsoncol" :base-type :type/JSON}]
    [["{\"mybool\":true, \"myint\":1234567890123456789}"]
     ["{\"mybool\":false,\"myint\":12345678901234567890}"]
     ["{\"mybool\":true, \"myint\":123}"]]]])

(mt/defdataset json-int-turn-string
  "Used for testing mysql json value unwrapping"
  [["json_without_pk"
    [{:field-name "json_col" :base-type :type/JSON}]
    [["{\"int_turn_string\":1}"]
     ["{\"int_turn_string\":2}"]
     ["{\"int_turn_string\":3}"]
     ["{\"int_turn_string\":4}"]
     ["{\"int_turn_string\":5}"]
     ;; last row turn to a string
     ["{\"int_turn_string\":\"6\"}"]]]
   ["json_with_pk"
    [{:field-name "json_col" :base-type :type/JSON}]
    [["{\"int_turn_string\":1}"]
     ["{\"int_turn_string\":2}"]
     ["{\"int_turn_string\":3}"]
     ["{\"int_turn_string\":4}"]
     ["{\"int_turn_string\":5}"]
     ;; last row turn to a string
     ["{\"int_turn_string\":\"6\"}"]]]])

(defmethod driver/database-supports? [::driver/driver ::describe-materialized-view-fields]
  [_driver _feature _database]
  true)

(defmethod driver/database-supports? [::driver/driver ::describe-view-fields]
  [_driver _feature _database]
  true)

(doseq [driver [:presto-jdbc
                :h2 ;; TODO
                :druid-jdbc]]
  (defmethod driver/database-supports? [driver ::describe-view-fields]
    [_driver _feature _database]
    false))

(doseq [driver [:oracle ;; TODO Insufficient privileges
                :h2 ;; TODO
                :snowflake ;; Requires enterprise account
                :presto-jdbc
                :druid-jdbc
                :mysql
                :sqlserver
                :mongo
                :sparksql
                :sqlite
                :athena
                :starburst
                :vertica]]
  (defmethod driver/database-supports? [driver ::describe-materialized-view-fields]
    [_driver _feature _database]
    false))

(deftest ^:parallel describe-fks-with-jdbc-metadata-test
  (testing "Make sure the fallback default JDBC-metadata-based implementation of `describe-fks` works correctly"
    (are [options] (= #{{:fk-table-schema "PUBLIC"
                         :fk-table-name   "ORDERS"
                         :fk-column-name  "USER_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "PEOPLE"
                         :pk-column-name  "ID"}
                        {:fk-table-schema "PUBLIC"
                         :fk-table-name   "CHECKINS"
                         :fk-column-name  "VENUE_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "VENUES"
                         :pk-column-name  "ID"}
                        {:fk-table-schema "PUBLIC"
                         :fk-table-name   "ORDERS"
                         :fk-column-name  "PRODUCT_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "PRODUCTS"
                         :pk-column-name  "ID"}
                        {:fk-table-schema "PUBLIC"
                         :fk-table-name   "VENUES"
                         :fk-column-name  "CATEGORY_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "CATEGORIES"
                         :pk-column-name  "ID"}
                        {:fk-table-schema "PUBLIC"
                         :fk-table-name   "REVIEWS"
                         :fk-column-name  "PRODUCT_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "PRODUCTS"
                         :pk-column-name  "ID"}
                        {:fk-table-schema "PUBLIC"
                         :fk-table-name   "CHECKINS"
                         :fk-column-name  "USER_ID"
                         :pk-table-schema "PUBLIC"
                         :pk-table-name   "USERS"
                         :pk-column-name  "ID"}}
                      (into
                       #{}
                       (#'sql-jdbc.describe-table/describe-fks-with-jdbc-metadata
                        :h2
                        (lib.metadata/database (mt/metadata-provider))
                        options)))
      {}
      {:schema-names ["PUBLIC"]}
      {:schema-names ["PUBLIC" "PUBLIC2"]})
    (testing "Filter by schema/table name that does not exist, should return nothing"
      (are [options] (= #{}
                        (into
                         #{}
                         (#'sql-jdbc.describe-table/describe-fks-with-jdbc-metadata
                          :h2
                          (lib.metadata/database (mt/metadata-provider))
                          options)))
        {:schema-names ["PUBLIC2"]}
        {:schema-names ["PUBLIC2"], :table-names ["CHECKINS"]}
        {:table-names ["CHECKINS2"]}))
    (testing "Filter by table name"
      (is (= #{{:fk-table-schema "PUBLIC"
                :fk-table-name   "CHECKINS"
                :fk-column-name  "VENUE_ID"
                :pk-table-schema "PUBLIC"
                :pk-table-name   "VENUES"
                :pk-column-name  "ID"}
               {:fk-table-schema "PUBLIC"
                :fk-table-name   "CHECKINS"
                :fk-column-name  "USER_ID"
                :pk-table-schema "PUBLIC"
                :pk-table-name   "USERS"
                :pk-column-name  "ID"}}
             (into
              #{}
              (#'sql-jdbc.describe-table/describe-fks-with-jdbc-metadata
               :h2
               (lib.metadata/database (mt/metadata-provider))
               {:table-names ["CHECKINS"]})))))))
