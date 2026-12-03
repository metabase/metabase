(ns ^:mb/driver-tests metabase.driver.clickhouse-map-unfolding-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver.clickhouse :as clickhouse]
   [metabase.driver.clickhouse-introspection :as clickhouse-introspection]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.clickhouse]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel unfolded-map-value-type-test
  (are [database-type expected] (= expected (clickhouse-introspection/unfolded-map-value-type database-type))
    "Map(String, String)"                           "String"
    "Map(String, UInt64)"                           "UInt64"
    "Map(LowCardinality(String), Float64)"          "Float64"
    "Map(String, DateTime64(3, 'UTC'))"             "DateTime64(3, 'UTC')"
    ;; the value type has no LowCardinality or Nullable
    "Map(String, Nullable(String))"                 "String"
    "Map(String, LowCardinality(String))"           "String"
    "Map(String, LowCardinality(Nullable(String)))" "String"
    "Map(String, Nullable(Array(Int32)))"           nil
    ;; keys that are not strings
    "Map(UInt8, String)"                            nil
    ;; values that cannot be NULL, or that have more than one value
    "Map(String, Array(Int32))"                     nil
    "Map(String, Map(String, Int32))"               nil
    "Map(String, Tuple(a Int32))"                   nil
    ;; the geo types are tuples and arrays
    "Map(String, Point)"                            nil
    "Map(String, Ring)"                             nil
    "Map(String, LineString)"                       nil
    "Map(String, MultiLineString)"                  nil
    "Map(String, Polygon)"                          nil
    "Map(String, MultiPolygon)"                     nil
    ;; not a map
    "String"                                        nil
    nil                                             nil))

(mt/defdataset map_unfolding_test
  [["placeholder"
    [{:field-name "i", :base-type {:native "Int32"}}]
    []]])

(defn- do-with-events-table!
  "Create a table `table-name` with `Map` columns in the `map_unfolding_test` dataset, with JSON unfolding `unfold?` for
  the database, sync it, and call `f` with the synced table."
  [table-name unfold? f]
  (mt/dataset map_unfolding_test
    (let [db    (mt/db)
          exec! #(metabase.test.data.clickhouse/exec-statements % (:details db))]
      (exec! [(str "DROP TABLE IF EXISTS map_unfolding_test." table-name)
              (str "CREATE TABLE map_unfolding_test." table-name " (id UInt32, attrs Map(String, String), "
                   "counts Map(String, UInt64), tags Map(String, Array(String)), labels Map(String, LowCardinality(String)), "
                   "scores Map(String, Nullable(Float64))) ENGINE = MergeTree ORDER BY id")
              (str "INSERT INTO map_unfolding_test." table-name " VALUES "
                   "(1, {'plan': 'pro', 'os': 'mac'}, {'clicks': 3}, {'a': ['x']}, {'env': 'prod'}, {'s': 1.5}), "
                   "(2, {'plan': 'free'}, {'clicks': 5, 'views': 2}, {}, {'env': 'dev'}, {'s': NULL}), "
                   "(3, {'plan': 'pro', 'it''s': 'q', 'a\\\\''b': 'r'}, {}, {}, {}, {})")])
      (try
        (mt/with-temp-vals-in-db :model/Database (:id db) {:details (assoc (:details db) :json-unfolding unfold?)}
          (sync/sync-database! (:id db))
          (f (t2/select-one :model/Table :db_id (:id db) :name table-name)))
        (finally
          (exec! [(str "DROP TABLE IF EXISTS map_unfolding_test." table-name)]))))))

(defn- fields
  "The name, base type and visibility of each active field of `table`."
  [table]
  (t2/select-fn->fn :name (juxt :base_type :visibility_type) :model/Field :table_id (:id table) :active true))

(deftest ^:synchronized map-unfolding-test
  (mt/test-driver :clickhouse
    (do-with-events-table!
     "events" true
     (fn [table]
       (testing "sync makes a field for each key of a map with string keys, and the map is a hidden JSON field"
         (is (= {"id"              [:type/Integer :normal]
                 "attrs"           [:type/JSON :details-only]
                 "attrs → plan"    [:type/Text :normal]
                 "attrs → os"      [:type/Text :normal]
                 "attrs → it's"    [:type/Text :normal]
                 "attrs → a\\'b"   [:type/Text :normal]
                 "counts"          [:type/JSON :details-only]
                 "counts → clicks" [:type/BigInteger :normal]
                 "counts → views"  [:type/BigInteger :normal]
                 ;; a map of arrays is not unfolded
                 "tags"            [:type/Dictionary :normal]
                 "labels"          [:type/JSON :details-only]
                 "labels → env"    [:type/Text :normal]
                 "scores"          [:type/JSON :details-only]
                 "scores → s"      [:type/Float :normal]}
                (fields table))))
       (testing "a key has the type of the map values"
         (is (= [:type/BigInteger]
                (->> (sql-jdbc.sync/describe-nested-field-columns
                      :clickhouse (lib.metadata/database (mt/metadata-provider)) table)
                     (filter #(= ["counts" "clicks"] (:nfc-path %)))
                     (map :base-type)))))
       (let [mp    (mt/metadata-provider)
             field (fn [field-name]
                     (lib.metadata/field mp (t2/select-one-pk :model/Field :table_id (:id table) :name field-name)))
             query (lib/query mp (lib.metadata/table mp (:id table)))
             rows  #(mt/rows (qp/process-query %))]
         (testing "group by a key and sum another"
           (is (= [["free" 5] ["pro" 3]]
                  (mt/formatted-rows [str int]
                                     (qp/process-query
                                      (-> query
                                          (lib/breakout (field "attrs → plan"))
                                          (lib/aggregate (lib/sum (field "counts → clicks")))))))))
         (testing "a row without the key gives NULL, not the default value of the type"
           (is (= [[1] [3]]
                  (rows (-> query
                            (lib/with-fields [(field "id")])
                            (lib/filter (lib/is-null (field "counts → views")))
                            (lib/order-by (field "id")))))))
         (testing "a map of LowCardinality values"
           (is (= [[1]]
                  (rows (-> query
                            (lib/with-fields [(field "id")])
                            (lib/filter (lib/= (field "labels → env") "prod")))))))
         (testing "a map of Nullable values: a NULL value and a missing key both give NULL"
           (is (= [[1 1.5] [2 nil] [3 nil]]
                  (mt/formatted-rows [int identity]
                                     (qp/process-query
                                      (-> query
                                          (lib/with-fields [(field "id") (field "scores → s")])
                                          (lib/order-by (field "id"))))))))
         (testing "a key with a quote"
           (is (= [[3]]
                  (rows (-> query
                            (lib/with-fields [(field "id")])
                            (lib/filter (lib/= (field "attrs → it's") "q")))))))
         (testing "a key with a backslash and a quote"
           (is (= [[1 nil] [2 nil] [3 "r"]]
                  (rows (-> query
                            (lib/with-fields [(field "id") (field "attrs → a\\'b")])
                            (lib/order-by (field "id"))))))
           (is (= [[3]]
                  (rows (-> query
                            (lib/with-fields [(field "id")])
                            (lib/filter (lib/= (field "attrs → a\\'b") "r")))))))
         (testing "a field filter in a native query"
           (doseq [[field-name value expected] [["attrs → plan" "pro" [[2]]]
                                                ["attrs → a\\'b" "r" [[1]]]]]
             (testing field-name
               (is (= expected
                      (mt/formatted-rows [int]
                                         (qp/process-query
                                          {:database   (mt/id)
                                           :type       :native
                                           :native     {:query         (str "SELECT count(*) FROM map_unfolding_test."
                                                                            (:name table) " WHERE {{f}}")
                                                        :template-tags {"f" {:name         "f"
                                                                             :display-name "f"
                                                                             :id           "f"
                                                                             :type         :dimension
                                                                             :widget-type  :category
                                                                             :dimension    [:field (:id (field field-name)) nil]}}}
                                           :parameters [{:type   :category
                                                         :target [:dimension [:template-tag "f"]]
                                                         :value  [value]}]})))))))
         (testing "a field filter with an alias in a native query: the alias replaces the SQL of the key and its args"
           (is (= [[2]]
                  (mt/formatted-rows [int]
                                     (qp/process-query
                                      {:database   (mt/id)
                                       :type       :native
                                       :native     {:query         (str "SELECT count(*) FROM (SELECT attrs['plan'] AS plan"
                                                                        " FROM map_unfolding_test." (:name table)
                                                                        ") AS sub WHERE {{f}}")
                                                    :template-tags {"f" {:name         "f"
                                                                         :display-name "f"
                                                                         :id           "f"
                                                                         :type         :dimension
                                                                         :widget-type  :category
                                                                         :alias        "sub.plan"
                                                                         :dimension    [:field (:id (field "attrs → plan")) nil]}}}
                                       :parameters [{:type   :category
                                                     :target [:dimension [:template-tag "f"]]
                                                     :value  ["pro"]}]})))))
         (testing "in a nested query"
           (is (= [["pro" 2]]
                  (rows (-> query
                            (lib/breakout (field "attrs → plan"))
                            (lib/aggregate (lib/count))
                            lib/append-stage
                            (as-> q (lib/filter q (lib/= (first (lib/filterable-columns q)) "pro")))))))))
       (testing "a key of a sensitive map"
         (let [field-id #(t2/select-one-pk :model/Field :table_id (:id table) :name %)]
           (mt/with-temp-vals-in-db :model/Field (field-id "attrs") {:visibility_type :sensitive}
             (let [mp (mt/metadata-provider)]
               (is (= [["free" 1] ["pro" 2]]
                      (mt/formatted-rows [str int]
                                         (qp/process-query
                                          (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                              (lib/breakout (lib.metadata/field mp (field-id "attrs → plan")))
                                              (lib/aggregate (lib/count))))))))))))))
  (testing "with JSON unfolding off, maps are not unfolded"
    (mt/test-driver :clickhouse
      (do-with-events-table!
       "events_not_unfolded" false
       (fn [table]
         (is (= {"id"     [:type/Integer :normal]
                 "attrs"  [:type/JSON :normal]
                 "counts" [:type/JSON :normal]
                 "tags"   [:type/Dictionary :normal]
                 "labels" [:type/JSON :normal]
                 "scores" [:type/JSON :normal]}
                (fields table))))))))

(deftest ^:synchronized map-unfolding-toggle-test
  (mt/test-driver :clickhouse
    (testing "with \"Unfold JSON\" off for a map, its keys are not fields"
      (do-with-events-table!
       "events_toggle" true
       (fn [table]
         (let [field-id #(t2/select-one-pk :model/Field :table_id (:id table) :name %)]
           (mt/with-temp-vals-in-db :model/Field (field-id "attrs") {:json_unfolding false}
             (sync/sync-table! table)
             (is (= ["counts → clicks" "counts → views" "labels → env" "scores → s"]
                    (sort (filter #(str/includes? % " → ") (keys (fields table)))))))))))))

(deftest ^:synchronized map-unfolding-database-toggle-test
  (mt/test-driver :clickhouse
    (testing "turning JSON unfolding off for the database retires the keys of maps, and turning it on again restores them"
      (do-with-events-table!
       "events_db_toggle" true
       (fn [table]
         (let [db       (t2/select-one :model/Database :id (:db_id table))
               key-ids  #(t2/select-fn-set :id :model/Field
                                           :table_id (:id table)
                                           :active   true
                                           :name     [:like "% → %"])
               sync-db! (fn [unfold?]
                          (t2/update! :model/Database :id (:id db) {:details (assoc (:details db) :json-unfolding unfold?)})
                          (sync/sync-database! (:id db)))
               ids      (key-ids)]
           (is (= 8 (count ids)))
           (sync-db! false)
           (is (empty? (key-ids)))
           (sync-db! true)
           (testing "the keys come back as the same fields"
             (is (= ids (key-ids))))
           (is (= {"id"              [:type/Integer :normal]
                   "attrs"           [:type/JSON :details-only]
                   "attrs → plan"    [:type/Text :normal]
                   "attrs → os"      [:type/Text :normal]
                   "attrs → it's"    [:type/Text :normal]
                   "attrs → a\\'b"   [:type/Text :normal]
                   "counts"          [:type/JSON :details-only]
                   "counts → clicks" [:type/BigInteger :normal]
                   "counts → views"  [:type/BigInteger :normal]
                   "tags"            [:type/Dictionary :normal]
                   "labels"          [:type/JSON :details-only]
                   "labels → env"    [:type/Text :normal]
                   "scores"          [:type/JSON :details-only]
                   "scores → s"      [:type/Float :normal]}
                  (fields table)))))))))

(deftest ^:synchronized map-key-position-test
  (mt/test-driver :clickhouse
    (testing "the fields of the keys of a map have the position of the map, so they are next to it and not first"
      (do-with-events-table!
       "events_position" true
       (fn [table]
         (let [positions #(t2/select-fn->fn :name :database_position :model/Field :table_id (:id table) :active true)
               expected  {"id"              0
                          "attrs"           1
                          "attrs → plan"    1
                          "attrs → os"      1
                          "attrs → it's"    1
                          "attrs → a\\'b"   1
                          "counts"          2
                          "counts → clicks" 2
                          "counts → views"  2
                          "tags"            3
                          "labels"          4
                          "labels → env"    4
                          "scores"          5
                          "scores → s"      5}]
           (is (= expected (positions)))
           (testing "and sync moves the fields of the keys that an earlier sync put at position 0"
             (t2/update! :model/Field {:table_id (:id table) :name [:like "% → %"]} {:database_position 0 :position 0})
             (sync/sync-table! table)
             (is (= expected (positions))))))))))

(deftest ^:synchronized sensitive-map-resync-test
  (mt/test-driver :clickhouse
    (testing "a map that a user sets to \"Do not include\" stays sensitive after sync"
      (do-with-events-table!
       "events_sensitive" true
       (fn [table]
         (let [field-id (t2/select-one-pk :model/Field :table_id (:id table) :name "attrs")]
           (try
             (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:visibility_type :sensitive})
             (sync/sync-table! table)
             (is (= [:type/JSON :sensitive]
                    (get (fields table) "attrs")))
             (testing "and its keys are not fields, as they would show its values"
               (is (= ["counts → clicks" "counts → views" "labels → env" "scores → s"]
                      (sort (filter #(str/includes? % " → ") (keys (fields table)))))))
             (finally
               (t2/delete! :model/FieldUserSettings :field_id field-id)))))))))

(deftest ^:synchronized sensitive-map-upgrade-test
  (mt/test-driver :clickhouse
    (testing "a map that was \"Do not include\" before maps were unfolded does not get fields for its keys"
      (do-with-events-table!
       "events_sensitive_upgrade" true
       (fn [table]
         (let [field-id (t2/select-one-pk :model/Field :table_id (:id table) :name "attrs")]
           (try
             ;; the map as it was before: a `type/Dictionary` field, hidden by a user, with no fields for its keys
             (t2/update! :model/Field :id field-id {:base_type      :type/Dictionary
                                                    :effective_type :type/Dictionary
                                                    :json_unfolding false})
             (t2/delete! :model/Field :table_id (:id table) :name [:like "attrs → %"])
             (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:visibility_type :sensitive})
             (sync/sync-table! table)
             (is (= [:type/JSON :sensitive]
                    (get (fields table) "attrs")))
             (is (= ["counts → clicks" "counts → views" "labels → env" "scores → s"]
                    (sort (filter #(str/includes? % " → ") (keys (fields table))))))
             (finally
               (t2/delete! :model/FieldUserSettings :field_id field-id)))))))))

(deftest ^:synchronized map-sample-failure-test
  (mt/test-driver :clickhouse
    (testing "when the sample of the keys of a map fails, sync keeps the fields of the keys"
      (do-with-events-table!
       "events_sample_failure" true
       (fn [table]
         (let [key-names #(set (filter (fn [field-name] (str/includes? field-name " → ")) (keys (fields table))))
               before    (key-names)
               sample    (mt/original-fn #'clickhouse/sampled-map-keys)]
           (is (= 8 (count before)))
           (mt/with-dynamic-fn-redefs [clickhouse/sampled-map-keys (fn [driver conn table-identifier pk-identifiers column]
                                                                     (if (= "attrs" column)
                                                                       (throw (ex-info "Timeout" {}))
                                                                       (sample driver conn table-identifier pk-identifiers column)))]
             (sync/sync-table! table))
           (is (= before (key-names)))))))))

(deftest ^:synchronized map-key-date-field-filter-test
  (mt/test-driver :clickhouse
    (testing "a date field filter in a native query on a key of a map of dates"
      (mt/dataset map_unfolding_test
        (let [db    (mt/db)
              exec! #(metabase.test.data.clickhouse/exec-statements % (:details db))]
          (exec! ["DROP TABLE IF EXISTS map_unfolding_test.visits"
                  (str "CREATE TABLE map_unfolding_test.visits (id UInt32, seen Map(String, DateTime)) "
                       "ENGINE = MergeTree ORDER BY id")
                  (str "INSERT INTO map_unfolding_test.visits VALUES "
                       "(1, {'home': '2024-01-15 10:00:00'}), (2, {'home': '2024-02-03 10:00:00'}), (3, {})")])
          (try
            (mt/with-temp-vals-in-db :model/Database (:id db) {:details (assoc (:details db) :json-unfolding true)}
              (sync/sync-database! (:id db))
              (let [table-id (t2/select-one-pk :model/Table :db_id (:id db) :name "visits")
                    field-id (t2/select-one-pk :model/Field :table_id table-id :name "seen → home")
                    ids      (fn [widget-type value]
                               (mt/rows
                                (qp/process-query
                                 {:database   (:id db)
                                  :type       :native
                                  :native     {:query         "SELECT id FROM map_unfolding_test.visits WHERE {{f}} ORDER BY id"
                                               :template-tags {"f" {:name         "f"
                                                                    :display-name "f"
                                                                    :id           "f"
                                                                    :type         :dimension
                                                                    :widget-type  widget-type
                                                                    :dimension    [:field field-id nil]}}}
                                  :parameters [{:type   widget-type
                                                :target [:dimension [:template-tag "f"]]
                                                :value  value}]})))]
                (testing "a range"
                  (is (= [[1]]
                         (ids :date/range "2024-01-01~2024-01-31"))))
                (testing "a single date"
                  (is (= [[2]]
                         (ids :date/single "2024-02-03"))))))
            (finally
              (exec! ["DROP TABLE IF EXISTS map_unfolding_test.visits"]))))))))
