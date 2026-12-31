(ns ^:mb/driver-tests metabase.driver-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.classloader.core :as classloader]
   [metabase.driver :as driver]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.test :as qp]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.test :as mt]
   [metabase.test.data.env :as tx.env]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.quick-task :as quick-task]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(driver/register! ::test-driver, :abstract? true)

(defmethod driver/database-supports? [::test-driver :metadata/key-constraints] [_driver _feature db] (= (:name db) "dummy"))

(deftest ^:parallel database-supports?-test
  (is (driver/database-supports? ::test-driver :metadata/key-constraints {:name "dummy"}))
  (is (not (driver/database-supports? ::test-driver :metadata/key-constraints {:name "not-dummy"})))
  (is (not (driver/database-supports? ::test-driver :expressions {:name "dummy"})))
  (is (thrown-with-msg?
       java.lang.Exception
       #"Invalid driver feature: .*"
       (driver/database-supports? ::test-driver :some-made-up-thing {:name "dummy"}))))

(deftest the-driver-test
  (testing (str "calling `the-driver` should set the context classloader if the driver is not registered yet,"
                "important because driver plugin code exists there but not elsewhere")
    (.setContextClassLoader (Thread/currentThread) (ClassLoader/getSystemClassLoader))
    (with-redefs [driver.impl/hierarchy (make-hierarchy)] ;; To simulate :h2 not being registed yet.
      (driver/the-driver :h2))
    (is (= @classloader/shared-context-classloader
           (.getContextClassLoader (Thread/currentThread))))))

(deftest ^:parallel available?-test
  (mt/with-dynamic-fn-redefs [driver.impl/concrete? (constantly true)]
    (is (driver/available? ::test-driver))
    (is (driver/available? "metabase.driver-test/test-driver")
        "`driver/available?` should work for if `driver` is a string -- see #10135")))

(deftest ^:parallel unique-connection-property-test
  ;; abnormal usage here; we are not using the regular mt/test-driver or mt/test-drivers, because those involve
  ;; initializing the driver and test data namespaces, which don't necessarily exist for all drivers (ex:
  ;; googleanalytics), and besides which, we don't actually need sample data or test extensions for this test itself

  ;; so instead, just iterate through all drivers currently set to test by the environment, and check their
  ;; connection-properties; between all the different CI driver runs, this should cover everything
  (letfn [(count-named-props [props]
            ;; Recursively count all properties with :name, including within groups
            (reduce (fn [acc prop]
                      (cond
                        (= :group (:type prop))
                        (+ acc (count-named-props (:fields prop)))

                        (:name prop)
                        (inc acc)

                        :else
                        acc))
                    0
                    props))]
    (doseq [d (tx.env/test-drivers)]
      (testing (str d " has entirely unique connection property names")
        (let [props           (driver/connection-properties d)
              props-by-name   (driver.u/collect-all-props-by-name props)
              total-props     (count-named-props props)]
          ;; If there are duplicate names, some will be overwritten in the map
          ;; so the map size will be less than the total count of named properties
          (is (= total-props (count props-by-name))
              (format "Property(s) with duplicate name: %d total properties but only %d unique names in %s"
                      total-props (count props-by-name) d)))))))

(deftest ^:parallel supports-schemas-matches-describe-database-test
  (mt/test-drivers (mt/normal-drivers)
    (if (driver/database-supports? driver/*driver* :schemas (mt/db))
      (testing "`describe-database` should return schemas with tables if the database supports schemas"
        (is (some? (->> (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))
                        :tables
                        (into [])
                        (some :schema)))))
      (testing "`describe-database` should not return schemas with tables if the database doesn't support schemas"
        (is (nil? (->> (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))
                       :tables
                       (into [])
                       (some :schema))))))))

(defn- basic-db-definition [database-name]
  (tx/map->DatabaseDefinition
   {:database-name     database-name
    :table-definitions [{:table-name        "baz"
                         :field-definitions [{:field-name "foo", :base-type :type/Text}]
                         :rows              [["bar"]]}]}))

(doseq [driver [:redshift :snowflake :vertica :presto-jdbc :oracle]]
  (defmethod driver/database-supports? [driver :test/cannot-destroy-db]
    [_driver _feature _database]
    true))

(deftest can-connect-with-destroy-db-test
  (testing "driver/can-connect? should fail or throw after destroying a database"
    (mt/test-drivers (set/difference (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
                                     (mt/normal-drivers-with-feature :test/creates-db-on-connect))
      (let [database-name (mt/random-name)
            dbdef         (basic-db-definition database-name)]
        (mt/dataset dbdef
          (let [db (mt/db)
                details (tx/dbdef->connection-details driver/*driver* :db dbdef)]
            (testing "can-connect? should return true before deleting the database"
              (is (true? (binding [driver.settings/*allow-testing-h2-connections* true]
                           (driver/can-connect? driver/*driver* details)))))
            ;; release db resources like connection pools so we don't have to wait to finish syncing before destroying the db
            (driver/notify-database-updated driver/*driver* (driver.u/lib-database (:id db)))
            (testing "after deleting a database, can-connect? should return false or throw an exception"
              (let [;; in the case of some cloud databases, the test database is never created, and can't or shouldn't be destroyed.
                    ;; so fake it by changing the database details
                    details (if (driver/database-supports? driver/*driver* :test/cannot-destroy-db (mt/db))
                              (merge details (tx/bad-connection-details driver/*driver*))
                              ;; otherwise destroy the db and use the original details
                              (do
                                (tx/destroy-db! driver/*driver* dbdef)
                                details))]
                (is (false? (try
                              (binding [driver.settings/*allow-testing-h2-connections* true]
                                (driver/can-connect? driver/*driver* details))
                              (catch Exception _
                                false))))))
            ;; clean up the database
            (t2/delete! :model/Database :id (u/the-id db))))))))

(deftest check-can-connect-before-sync-test
  (testing "Database sync should short-circuit and fail if the database at the connection has been deleted (metabase#7526)"
    (mt/test-drivers (set/difference (mt/normal-drivers-with-feature :test/dynamic-dataset-loading)
                                     (mt/normal-drivers-with-feature :test/creates-db-on-connect))
      (let [database-name (mt/random-name)
            dbdef         (basic-db-definition database-name)]
        (mt/dataset dbdef
          (let [db (mt/db)
                cant-sync-logged? (fn []
                                    (mt/with-log-messages-for-level [messages :warn]
                                      (#'task.sync-databases/sync-and-analyze-database*! (u/the-id db))
                                      (some?
                                       (some
                                        (fn [{:keys [level message]}]
                                          (and (= level :warn)
                                               (re-matches #"^Cannot sync Database ([\s\S]+): ([\s\S]+)" message)))
                                        (messages)))))]
            (testing "sense checks before deleting the database"
              (testing "sense check 1: sync-and-analyze-database! should not log a warning"
                (is (false? (cant-sync-logged?))))
              (testing "sense check 2: triggering the sync via the POST /api/database/:id/sync_schema endpoint should succeed"
                ;; run the endpoint's sync synchronously: if it is still running in the background, its connection
                ;; can hold the database and make the destroy below fail
                (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f] (f))]
                  (is (= {:status "ok"}
                         (mt/user-http-request :crowberto :post 200 (str "/database/" (u/the-id db) "/sync_schema")))))))
            ;; release db resources like connection pools so we don't have to wait to finish syncing before destroying the db
            (driver/notify-database-updated driver/*driver* (driver.u/lib-database (:id db)))
            ;; destroy the db
            (if (driver/database-supports? driver/*driver* :test/cannot-destroy-db (mt/db))
              ;; in the case of some cloud databases, the test database is never created, and can't or shouldn't be destroyed.
              ;; so fake it by changing the database details
              (let [details     (:details (mt/db))
                    new-details (merge details (tx/bad-connection-details driver/*driver*))]
                (t2/update! :model/Database :id (u/the-id db) {:details new-details}))
              ;; otherwise destroy the db and use the original details
              (tx/destroy-db! driver/*driver* dbdef))
            (testing "after deleting a database, sync should fail"
              (testing "1: sync-and-analyze-database! should log a warning and fail early"
                (is (true? (cant-sync-logged?))))
              (testing "2: triggering the sync via the POST /api/database/:id/sync_schema endpoint should fail"
                (mt/user-http-request :crowberto :post 422 (str "/database/" (u/the-id db) "/sync_schema"))))
            ;; clean up the database
            (t2/delete! :model/Database :id (u/the-id db))))))))

(deftest ^:parallel supports-table-privileges-matches-implementations-test
  (mt/test-drivers (mt/normal-drivers-with-feature :table-privileges)
    (is (some? (driver/current-user-table-privileges driver/*driver* (lib.metadata/database (mt/metadata-provider)))))))

(deftest ^:parallel mongo-prettify-native-form-test
  (mt/test-driver :mongo
    (let [query [{"$group"   {"_id" {"created_at" {"$let" {"vars" {"parts" {"$dateToParts" {"timezone" "UTC"
                                                                                            "date"     "$created_at"}}}
                                                           "in"   {"$dateFromParts" {"timezone" "UTC"
                                                                                     "year"     "$$parts.year"
                                                                                     "month"    "$$parts.month"
                                                                                     "day"      "$$parts.day"}}}}}
                              "sum" {"$sum" "$tax"}}}
                 {"$sort"    {"_id" 1}}
                 {"$project" {"_id"        false
                              "created_at" "$_id.created_at"
                              "sum"        true}}]
          formatted-query (driver/prettify-native-form :mongo query)]
      (testing "Formatting a mongo query returns a JSON-like string"
        (is (= (str/join "\n"
                         ["["
                          "  {"
                          "    \"$group\": {"
                          "      \"_id\": {"
                          "        \"created_at\": {"
                          "          \"$let\": {"
                          "            \"vars\": {"
                          "              \"parts\": {"
                          "                \"$dateToParts\": {"
                          "                  \"timezone\": \"UTC\","
                          "                  \"date\": \"$created_at\""
                          "                }"
                          "              }"
                          "            },"
                          "            \"in\": {"
                          "              \"$dateFromParts\": {"
                          "                \"timezone\": \"UTC\","
                          "                \"year\": \"$$parts.year\","
                          "                \"month\": \"$$parts.month\","
                          "                \"day\": \"$$parts.day\""
                          "              }"
                          "            }"
                          "          }"
                          "        }"
                          "      },"
                          "      \"sum\": {"
                          "        \"$sum\": \"$tax\""
                          "      }"
                          "    }"
                          "  },"
                          "  {"
                          "    \"$sort\": {"
                          "      \"_id\": 1"
                          "    }"
                          "  },"
                          "  {"
                          "    \"$project\": {"
                          "      \"_id\": false,"
                          "      \"created_at\": \"$_id.created_at\","
                          "      \"sum\": true"
                          "    }"
                          "  }"
                          "]"])
               formatted-query)))
      (testing "The formatted JSON-like string is equivalent to the query"
        (is (= query (json/decode formatted-query))))
      ;; TODO(qnkhuat): do we really need to handle case where wrong driver is passed?
      (let [;; This is a mongodb query, but if you pass in the wrong driver it will attempt the format
            ;; This is a corner case since the system should always be using the right driver
            weird-formatted-query (driver/prettify-native-form :postgres (json/encode query))]
        (testing "The wrong formatter will change the format..."
          (is (not= query weird-formatted-query)))
        (testing "...but the resulting data is still the same"
          ;; Bottom line - Use the right driver, but if you use the wrong
          ;; one it should be harmless but annoying
          (is (= query
                 (json/decode weird-formatted-query))))))))

(deftest ^:parallel prettify-native-form-executable-test
  (mt/test-drivers
    (set (filter (partial get-method driver/prettify-native-form) (mt/normal-drivers)))
    (is (=? {:status :completed}
            (qp/process-query {:database (mt/id)
                               :type     :native
                               :native   (-> (qp.compile/compile (mt/mbql-query orders {:limit 1}))
                                             (update :query (partial driver/prettify-native-form driver/*driver*)))})))))

(deftest ^:parallel table-exists-test
  (testing "Make sure checking for table existence works"
    (mt/test-drivers (mt/normal-drivers-with-feature :metadata/table-existence-check)
      (let [venues-table (t2/select-one :model/Table :id (mt/id :venues))
            fake-table {:name "fake_table_xyz123" :schema (:schema venues-table)}]
        (is (driver/table-exists? driver/*driver* (lib.metadata/database (mt/metadata-provider)) venues-table)
            (str "Driver " driver/*driver* " should detect that venues table exists"))
        (is (not (driver/table-exists? driver/*driver* (lib.metadata/database (mt/metadata-provider)) fake-table))
            (str "Driver " driver/*driver* " should detect that fake table doesn't exist"))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; Begin tests for `describe-*` methods used in sync
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- describe-fields-for-table [db table]
  (sort-by :database-position
           (if (driver/database-supports? driver/*driver* :describe-fields db)
             (mapv #(dissoc % :table-name :table-schema)
                   (driver/describe-fields driver/*driver* (driver.u/ensure-lib-database db)
                                           :schema-names [(:schema table)]
                                           :table-names [(:name table)]))
             (:fields (driver/describe-table driver/*driver* (driver.u/ensure-lib-database db) table)))))

(deftest ^:parallel describe-fields-or-table-test
  (testing "test `describe-fields` or `describe-table` returns some basic metadata"
    (mt/test-drivers (mt/normal-drivers)
      (mt/dataset daily-bird-counts
        (let [table (t2/select-one :model/Table :id (mt/id :bird-count))
              fmt   #(ddl.i/format-name driver/*driver* %)]
          (is (=? [{:name              (fmt "id")
                    :database-type     string?
                    :database-position 0
                    :base-type         #(isa? % :type/Number)}
                   {:name              (fmt "date")
                    :database-type     string?
                    :database-position 1
                    :base-type         #(isa? % :type/Temporal)}
                   {:name              (fmt "count")
                    :database-type     string?
                    :database-position 2
                    :base-type         #(isa? % :type/Number)}]
                  (describe-fields-for-table (mt/db) table))))))))

(deftest ^:parallel describe-fields-returns-nullability-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading :test/create-table-without-data)
    (mt/dataset nullable-db
      (let [table   (t2/select-one :model/Table :id (mt/id :nullable))
            fields  (describe-fields-for-table (mt/db) table)
            [a b c] (->> ["a" "b" "c"]
                         (map #(ddl.i/format-name driver/*driver* %))
                         (map (u/index-by :name fields)))]
        ;; this test only properties of the field-meta returned by the driver, not whether it syncs, for that see sync_metadata/fields_test.clj
        (if (driver/database-supports? driver/*driver* :describe-is-nullable (mt/db))
          (testing ":database-is-nullable should be provided"
            (is (= [false true false] (mapv :database-is-nullable [a b c]))))
          (testing ":database-is-nullable should remain unspecified"
            (is (= [nil nil nil] (mapv :database-is-nullable [a b c])))))))))

(deftest ^:parallel describe-fields-returns-default-expr-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading :test/create-table-without-data)
    (mt/dataset default-expr-db
      (let [table (t2/select-one :model/Table :id (mt/id :default_expr))
            fields (describe-fields-for-table (mt/db) table)
            [a b c] (->> ["a" "b" "c"]
                         (map #(ddl.i/format-name driver/*driver* %))
                         (map (u/index-by :name fields)))]
        ;; this test only properties of the field-meta returned by the driver, not whether it syncs, for that see sync_metadata/fields_test.clj
        (if (driver/database-supports? driver/*driver* :describe-default-expr (mt/db))
          (testing ":database-default should be provided"
            ;; SQL Server likes to add some parens
            (is (=? [nil #"\(*42\)*" nil] (mapv :database-default [a b c]))))
          (testing ":database-default should remain unspecified"
            (is (= [nil nil nil] (mapv :database-default [a b c])))))))))

(deftest ^:parallel describe-fields-returns-is-generated-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/dynamic-dataset-loading :test/create-table-without-data)
    (mt/dataset generated-column-db
      (let [table (t2/select-one :model/Table :id (mt/id :generated_column))
            fields (describe-fields-for-table (mt/db) table)
            [a b c] (->> ["a" "b" "c"]
                         (map #(ddl.i/format-name driver/*driver* %))
                         (map (u/index-by :name fields)))]
        ;; this test only properties of the field-meta returned by the driver, not whether it syncs, for that see
        ;; sync_metadata/fields_test.clj
        (if (driver/database-supports? driver/*driver* :describe-is-generated (mt/db))
          (testing ":database-is-generated should be provided"
            (is (= [false true false] (mapv :database-is-generated [a b c]))))
          (testing ":database-is-generated should remain unspecified"
            (is (= [nil nil nil] (mapv :database-is-generated [a b c])))))))))

(deftest ^:parallel describe-table-fks-test
  (testing "`describe-fks` should be usable in the way we used to use the old `describe-table-fks` method"
    (mt/test-drivers (mt/normal-drivers-with-feature :metadata/key-constraints)
      (let [orders   (t2/select-one [:model/Table :name :schema] :id (mt/id :orders))
            products (t2/select-one [:model/Table :name :schema] :id (mt/id :products))
            people   (t2/select-one [:model/Table :name :schema] :id (mt/id :people))
            fmt      (partial ddl.i/format-name driver/*driver*)]
        (is (= #{{:fk-table-schema (:schema orders)
                  :fk-table-name   (:name orders)
                  :fk-column-name  (fmt "user_id")
                  :pk-table-schema (:schema people)
                  :pk-table-name   (:name people)
                  :pk-column-name  (fmt "id")}
                 {:fk-table-schema (:schema orders)
                  :fk-table-name   (:name orders)
                  :fk-column-name  (fmt "product_id")
                  :pk-table-schema (:schema products)
                  :pk-table-name   (:name products)
                  :pk-column-name  (fmt "id")}}
               (into #{}
                     (driver/describe-fks
                      driver/*driver*
                      (lib.metadata/database (mt/metadata-provider))
                      {:schema-names (when (:schema orders)
                                       #{(:schema orders)})
                       :table-names #{(:name orders)}}))))))))

(deftest ^:parallel describe-fks-test
  (testing `driver/describe-fks
    (mt/test-drivers (mt/normal-drivers-with-feature :metadata/key-constraints)
      (let [db            (lib.metadata/database (mt/metadata-provider))
            fmt           (partial ddl.i/format-name driver/*driver*)
            orders        (t2/select-one :model/Table :id (mt/id :orders))
            products      (t2/select-one :model/Table :id (mt/id :products))
            people        (t2/select-one :model/Table :id (mt/id :people))
            entire-db-fks (driver/describe-fks driver/*driver* (driver.u/ensure-lib-database db))
            schema-db-fks (driver/describe-fks driver/*driver* (driver.u/ensure-lib-database db)
                                               :schema-names (when (:schema orders) [(:schema orders)]))
            table-db-fks  (driver/describe-fks driver/*driver* (driver.u/ensure-lib-database db)
                                               :schema-names (when (:schema orders) [(:schema orders)])
                                               :table-names [(:name orders)])]
        (doseq [[description orders-fks]
                {"describe-fks results for entire DB includes the orders table FKs"
                 (into #{}
                       (filter (fn [x]
                                 (and (= (:fk-table-name x) (:name orders))
                                      (= (:fk-table-schema x) (:schema orders)))))
                       entire-db-fks)
                 "describe-fks results for a schema includes the orders table FKs"
                 (into #{}
                       (filter (fn [x]
                                 (and (= (:fk-table-name x) (:name orders))
                                      (= (:fk-table-schema x) (:schema orders)))))
                       schema-db-fks)
                 "describe-fks results for a table includes the orders table FKs"
                 (into #{} table-db-fks)}]
          (testing description
            (is (= #{{:fk-column-name  (fmt "user_id")
                      :fk-table-name   (:name orders)
                      :fk-table-schema (:schema orders)
                      :pk-column-name  (fmt "id")
                      :pk-table-name   (:name people)
                      :pk-table-schema (:schema people)}
                     {:fk-column-name  (fmt "product_id")
                      :fk-table-name   (:name orders)
                      :fk-table-schema (:schema orders)
                      :pk-column-name  (fmt "id")
                      :pk-table-name   (:name products)
                      :pk-table-schema (:schema products)}}
                   orders-fks))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;; End tests for `describe-*` methods used in sync
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(deftest ^:parallel data-editing-requires-describe-features-test
  (testing "Drivers supporting :actions/data-editing must support relevant describe-X features"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (testing "describe-default-expr feature"
        (is (driver/database-supports? driver/*driver* :describe-default-expr (mt/db))
            (str driver/*driver* " must support :describe-default-expr to support :actions/data-editing")))
      (testing "describe-is-generated feature"
        (is (driver/database-supports? driver/*driver* :describe-is-generated (mt/db))
            (str driver/*driver* " must support :describe-is-generated to support :actions/data-editing")))
      (testing "describe-is-nullable feature"
        (is (driver/database-supports? driver/*driver* :describe-is-nullable (mt/db))
            (str driver/*driver* " must support :describe-is-nullable to support :actions/data-editing"))))))

(deftest query-driver-success-metrics-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "the number of successful and failed queries should be tracked correctly"
      (let [success-query (assoc-in (mt/mbql-query venues) [:middleware :userland-query?] true)
            failure-query (assoc-in (mt/native-query {:query "bad query"})
                                    [:middleware :userland-query?] true)]
        (mt/with-prometheus-system! [_ system]
          (qp/process-query success-query)
          (try
            (qp/process-query failure-query)
            (catch Exception _))
          (qp/process-query success-query)
          (try
            (qp/process-query failure-query)
            (catch Exception _))
          (qp/process-query success-query)
          (is (= 3.0 (mt/metric-value system :metabase-query-processor/query {:driver driver/*driver* :status "success" :is-stats false})))
          (is (= 2.0 (mt/metric-value system :metabase-query-processor/query {:driver driver/*driver* :status "failure" :is-stats false}))))))))

(deftest python-transform-drivers-multimethods-support
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/python)
    (let [driver driver/*driver*]
      (is (get-method driver/create-table! driver))
      (is (get-method driver/table-name-length-limit driver))
      (is (get-method driver/drop-table! driver))
      (is (let [should-be-supported-by-all #{:type/Number :type/Text :type/Date :type/DateTime :type/DateTimeWithTZ :type/Boolean}]
            (and (get-method driver/type->database-type driver)
                 (every? #(driver/type->database-type driver %) should-be-supported-by-all))))
      (is (get-method driver/insert-from-source! [driver :jsonl-file])))))

(driver/register! ::mock-no-deps-driver, :abstract? true)

(defn- select-all-on-connection [conn table max-rows]
  (driver/query-on-connection driver/*driver* conn [(str "SELECT * FROM " table) []] {:max-rows max-rows}))

(deftest transform-testing-temp-table-lifecycle-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/testing)
    (let [table (driver/temp-table-name driver/*driver*)]
      (driver/do-with-test-connection
       driver/*driver*
       (lib.metadata/database (mt/metadata-provider))
       (fn [conn]
         (driver/execute-on-connection! driver/*driver* conn
                                        (driver/compile-create-temp-table
                                         driver/*driver*
                                         {:table table
                                          :query {:query "SELECT id FROM (SELECT 1 AS id UNION ALL SELECT 2 AS id) AS t" :params []}}))
         (testing "the temp table is readable on the connection that created it"
           (is (= 2 (count (:rows (select-all-on-connection conn table 10))))))
         (testing "max-rows caps the rows returned"
           (is (= 1 (count (:rows (select-all-on-connection conn table 1))))))
         (testing "the answer names its columns, each with the warehouse's own type"
           ;; Engines differ on how they fold an unquoted identifier, so compare the name case-aside.
           (let [columns (:columns (select-all-on-connection conn table 10))]
             (is (= ["id"] (mapv (comp u/lower-case-en :name) columns)))
             (is (every? (comp seq :database_type) columns) (pr-str columns))))
         (testing "the columns are reported even when no row comes back"
           (let [{:keys [rows columns]} (driver/query-on-connection
                                         driver/*driver* conn
                                         [(str "SELECT * FROM " table " WHERE 1 = 0") []] {:max-rows 1})]
             (is (= [] rows))
             (is (= ["id"] (mapv (comp u/lower-case-en :name) columns)))))
         (driver/execute-on-connection! driver/*driver* conn (driver/compile-drop-temp-table driver/*driver* table))
         (testing "dropping a temp table that no longer exists succeeds"
           (is (some? (driver/execute-on-connection! driver/*driver* conn
                                                     (driver/compile-drop-temp-table driver/*driver* table)))))
         (testing "the dropped temp table is gone"
           (is (thrown? Exception (select-all-on-connection conn table 10)))))))))

(deftest ^:parallel deps-ignores-invalid-drivers-test
  (is (= #{}
         (driver/native-query-deps ::mock-no-deps-driver nil nil))))

(driver/register! ::mock-deps-driver, :abstract? true)

(defmethod driver/database-supports? [::mock-deps-driver :dependencies/native]
  [_driver _feature _database]
  true)

(deftest ^:parallel deps-flags-when-supported-driver-is-not-covered-test
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Database that supports :dependencies/native does not provide an implementation of driver/native-query-deps"
       (driver/native-query-deps ::mock-deps-driver nil nil))))

(deftest ^:parallel table-statistics-default-test
  (testing "a driver with no statistics of its own knows nothing, and does not support the feature"
    (is (= {} (driver/table-statistics :h2 nil {:id 1 :name "t"} [{:id 2 :name "f"}] {:max-cost :metadata})))
    (is (false? (driver/database-supports? :h2 :table-statistics nil)))))

(deftest ^:parallel table-statistics-fingerprint-schema-test
  (testing "a fingerprint of the distinct count and the nil fraction only"
    (is (mr/validate ::driver/table-statistics.result
                     {:fields {12 {:fingerprint {} :origin {:source :catalog :kind :exact}}}}))
    (doseq [fingerprint [{:global {:distinct-count 51} :type {:type/Number {:min 1.0}}}
                         {:type {:type/Text {:average-length 3.0}}}
                         {:global {:distinct-count 51 :min 1}}]]
      (is (not (mr/validate ::driver/table-statistics.result
                            {:fields {12 {:fingerprint fingerprint :origin {:source :catalog :kind :exact}}}}))
          (pr-str fingerprint)))))

(deftest ^:parallel table-statistics-schemas-test
  (testing "the options: the cost the caller accepts, the parts it wants, and the most values of a list"
    (is (mr/validate ::driver/table-statistics.options {:max-cost :metadata}))
    (is (mr/validate ::driver/table-statistics.options
                     {:max-cost :scan :want #{:values :fingerprint} :values-limit 1000}))
    (is (not (mr/validate ::driver/table-statistics.options {:max-cost :all})))
    (is (not (mr/validate ::driver/table-statistics.options {})))
    (is (not (mr/validate ::driver/table-statistics.options {:max-cost :metadata :values-limit 0}))))
  (testing "the answer: what the driver knows, each part with its origin"
    (is (mr/validate ::driver/table-statistics.result {}))
    (is (mr/validate ::driver/table-statistics.result
                     {:row-count {:value 48211094 :origin {:source :catalog :kind :estimate}}
                      :fields    {12 {:fingerprint {:global {:distinct-count 51 :nil% 0.0}}
                                      :values      {:complete? true :declared? true :values ["AK" "AL"]}
                                      :origin      {:source       :catalog
                                                    :kind         :sampled
                                                    :collected-at "2026-11-23T02:10:00Z"}
                                      :parts       {:values {:source :catalog :kind :exact}}}}}))
    (testing "a fingerprint in the shape of a fingerprint"
      (is (not (mr/validate ::driver/table-statistics.result
                            {:fields {12 {:fingerprint {:global {:distinct-count "51"}}
                                          :origin      {:source :catalog :kind :exact}}}}))))
    (testing "values only when the driver says whether they are complete"
      (is (not (mr/validate ::driver/table-statistics.result
                            {:fields {12 {:values {:values ["AK"]}
                                          :origin {:source :catalog :kind :exact}}}}))))
    (testing "by Field id"
      (is (not (mr/validate ::driver/table-statistics.result
                            {:fields {0 {:fingerprint {:global {:distinct-count 51}}
                                         :origin      {:source :catalog :kind :exact}}}}))))
    (testing "a time with seconds, as the stored origin of a fingerprint takes it"
      (doseq [collected-at ["2026-11-23T02:10Z" "2026-13-01T00:00:00Z"]]
        (is (not (mr/validate ::driver/table-statistics.result
                              {:fields {12 {:fingerprint {:global {:distinct-count 51}}
                                            :origin      {:source :catalog :kind :exact :collected-at collected-at}}}})))))
    (testing "each field answer has an origin, and a row count has one too and is not negative"
      (is (not (mr/validate ::driver/table-statistics.result
                            {:fields {12 {:fingerprint {:global {:distinct-count 51}}}}})))
      (is (not (mr/validate ::driver/table-statistics.result {:row-count {:value 5 :kind :estimate}})))
      (is (not (mr/validate ::driver/table-statistics.result
                            {:row-count {:value -1 :origin {:source :catalog :kind :estimate}}}))))
    (testing "every map is closed: a key the schema does not name is refused"
      (doseq [answer [{:row-count {:value 5 :origin {:source :catalog :kind :estimate}} :rows 5}
                      {:row-count {:value 5 :origin {:source :catalog :kind :estimate} :exact? false}}
                      {:row-count {:value 5 :origin {:source :catalog :kind :estimate :table "t"}}}
                      {:fields {12 {:fingerprint {:global {:distinct-count 51}}
                                    :origin      {:source :catalog :kind :exact}
                                    :histogram   []}}}
                      {:fields {12 {:values {:complete? true :values ["AK"] :sorted? true}
                                    :origin {:source :catalog :kind :exact}}}}
                      {:fields {12 {:fingerprint {:global {:distinct-count 51}}
                                    :origin      {:source :catalog :kind :exact}
                                    :parts       {:global.distinct-count {:source :catalog :kind :exact :n 1}}}}}]]
        (is (not (mr/validate ::driver/table-statistics.result answer)) (pr-str answer)))))
  (testing "the options are closed: a key the schema does not name is refused"
    (is (not (mr/validate ::driver/table-statistics.options {:max-cost :metadata :timeout 5})))))

(deftest ^:parallel table-statistics-wants?-test
  (testing "no parts named asks for all; otherwise only the parts named"
    (is (true? (driver/table-statistics-wants? nil :fingerprint)))
    (is (true? (driver/table-statistics-wants? #{} :row-count)))
    (is (true? (driver/table-statistics-wants? #{:fingerprint :values} :fingerprint)))
    (is (false? (driver/table-statistics-wants? #{:values} :fingerprint)))))

(deftest ^:parallel table-statistics-field-answers-test
  (let [origin {:source :catalog :kind :sampled}
        fields [{:id 1 :name "a"}
                {:id 2 :name "b"}
                {:id 3 :name "c"}
                {:id 4 :name "d"}
                {:id 5 :name "a" :nfc_path ["j" "a"]}
                {:id 6 :name "z"}]
        stats  {"a" {:distinct 3 :nil% 0.5}
                "b" {:distinct nil :nil% 0.0}
                "c" {:nil% nil}
                "d" {:skip? true}}
        answer (driver/table-statistics-field-answers
                fields
                stats
                (fn [{:keys [distinct nil% skip?]}]
                  (when-not skip?
                    {:global (cond-> {}
                               nil%     (assoc :nil% nil%)
                               distinct (assoc :distinct-count distinct))}))
                origin)]
    (testing "each field whose column has statistics gets the fingerprint of them, with the origin"
      (is (= {1 {:fingerprint {:global {:distinct-count 3 :nil% 0.5}} :origin origin}
              2 {:fingerprint {:global {:nil% 0.0}} :origin origin}}
             answer)))
    (testing "the result is a valid :fields of an answer"
      (is (mr/validate ::driver/table-statistics.result {:fields answer})))
    (testing "nothing for an empty fingerprint (3), no fingerprint (4), a nested JSON field (5), or no statistics (6)"
      (is (= #{1 2} (set (keys answer)))))))
