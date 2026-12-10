(ns metabase.sync.metadata-sync.send-test
  (:require
   [clojure.test :refer :all]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.send :as send]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- add-tables!
  "Add Tables, each `[schema name field-names]`, to the Database with `db-id`, and return their ids by name."
  [db-id tables]
  (into {}
        (for [[table-schema table-name field-names] tables]
          (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :schema table-schema :name table-name
                                                                :active true})]
            (doseq [[i field-name] (map-indexed vector field-names)]
              (t2/insert! :model/Field {:table_id table-id :name field-name :base_type :type/Text
                                        :database_type "TEXT" :position i :database_position i}))
            [table-name table-id]))))

(defn- field-id [table-id field-name]
  (t2/select-one-pk :model/Field :table_id table-id :name field-name))

(def ^:private some-tables
  [[nil "loose" ["a"]]
   ["PUBLIC" "orders" ["id" "total" "user_id"]]
   ["PUBLIC" "people" ["id" "name"]]
   ["SALES" "leads" ["id" "email"]]])

(defn- add-links-and-stats!
  "Give the Tables with `tables` ids an FK from orders.user_id to people.id, a row count on orders and field values on
  orders.total."
  [tables]
  (t2/update! :model/Field :id (field-id (tables "orders") "user_id")
              {:fk_target_field_id (field-id (tables "people") "id")})
  (t2/update! :model/Table :id (tables "orders") {:estimated_row_count 3})
  (t2/update! :model/Field :id (field-id (tables "orders") "total") {:has_field_values :list})
  (t2/insert! :model/FieldValues {:field_id (field-id (tables "orders") "total") :type :full :values ["1" "2"]}))

(defn- through-json [x]
  (json/decode+kw (json/encode x)))

(defn- answer!
  "The answer to a request for the h2 Database named `database-name`, with `more` keys, through JSON both ways."
  ([database-name]
   (answer! database-name {}))
  ([database-name more]
   (through-json (send/changes-response! (through-json (merge {:database             database-name
                                                               :engine               "h2"
                                                               :receiver_database_id 1
                                                               :receiver_instance_id "receiver"
                                                               :format_versions      [wire/format-version]}
                                                              more))))))

(defn- batch-keys
  "The `[schema name]` of each Table in the batches of `kind` in `response`, in order."
  [kind response]
  (into []
        (comp (filter (comp #{kind} :type))
              (mapcat :tables)
              (map (juxt :schema :name)))
        (:batches response)))

(defn- types [response]
  (mapv :type (:batches response)))

(deftest first-answer-test
  (mt/with-temp [:model/Database {db-id :id db-name :name} {:initial_sync_status "complete"
                                                            :timezone            "UTC"
                                                            :dbms_version        {:flavor "H2"}}]
    (add-links-and-stats! (add-tables! db-id some-tables))
    (let [response (answer! db-name)]
      (testing "the answer is valid, of this format version"
        (is (mr/validate ::wire/response response))
        (is (= wire/format-version (:format_version response))))
      (testing "a request with no `known` gets the database values, then every Table, and there is more"
        (is (= ["database" "tables"] (types response)))
        (is (true? (:more response))))
      (testing "the database batch holds the database values and their hash"
        (is (= {:type         "database"
                :hash         (wire/database-hash {:timezone "UTC" :dbms_version {:flavor "H2"}})
                :timezone     "UTC"
                :dbms_version {:flavor "H2"}}
               (first (:batches response)))))
      (testing "the tables are every Table, in key order: a nil schema first, over the whole Database"
        (is (= [[nil "loose"] ["PUBLIC" "orders"] ["PUBLIC" "people"] ["SALES" "leads"]]
               (batch-keys "tables" response)))
        (is (= [{:from nil :to nil}] (:covers (second (:batches response)))))))))

(deftest database-values-are-sent-when-they-differ-test
  (mt/with-temp [:model/Database {db-name :name} {:initial_sync_status "complete" :timezone "UTC"}]
    (testing "a Database with no Tables gets one answer, with only its values, and no more"
      (is (= {:batches [{:type "database" :hash (wire/database-hash {:timezone "UTC"}) :timezone "UTC"}]
              :more    false}
             (select-keys (answer! db-name) [:batches :more]))))
    (testing "a receiver with the same values gets none"
      (is (= {:batches [] :more false}
             (select-keys (answer! db-name {:known {:database (wire/database-hash {:timezone "UTC"})}})
                          [:batches :more]))))))

(deftest what-is-never-sent-test
  (mt/with-temp [:model/Database {db-id :id db-name :name} {:initial_sync_status "complete"}]
    (add-tables! db-id (conj some-tables ["mb__isolation_abc" "PUBLIC__orders" ["id"]]))
    (t2/update! :model/Table :db_id db-id :name "loose" {:active false})
    (testing "an inactive Table and a Table in a workspace's scratch schema are not sent"
      (is (= [["PUBLIC" "orders"] ["PUBLIC" "people"] ["SALES" "leads"]]
             (batch-keys "tables" (answer! db-name)))))
    (testing "a schema filter limits the Tables"
      (is (= [["SALES" "leads"]]
             (batch-keys "tables" (answer! db-name {:schema_filters {:type "inclusion" :patterns "SALES"}})))))))

(defn- error-data! [database-name more]
  (try
    (send/changes-response! (u/remove-nils (merge {:database database-name :engine "h2" :receiver_database_id 1
                                                   :receiver_instance_id "receiver"
                                                   :format_versions [wire/format-version]}
                                                  more)))
    nil
    (catch ExceptionInfo e
      (select-keys (ex-data e) [:status-code :error-code]))))

(deftest database-errors-test
  (testing "a name that no Database has"
    (is (= {:status-code 404 :error-code "metadata-sync-database-not-found"} (error-data! (mt/random-name) {}))))
  (testing "a stub Database does not count"
    (mt/with-temp [:model/Database {stub-name :name} {:is_stub true :initial_sync_status "complete"}]
      (is (= {:status-code 404 :error-code "metadata-sync-database-not-found"} (error-data! stub-name {})))))
  (testing "the audit Database does not count"
    (mt/with-temp [:model/Database {audit-name :name} {:is_audit true :initial_sync_status "complete"}]
      (is (= {:status-code 404 :error-code "metadata-sync-database-not-found"} (error-data! audit-name {})))))
  (testing "a Database with the name and another engine does not count"
    (mt/with-temp [:model/Database {database-name :name} {:initial_sync_status "complete"}]
      (is (= {:status-code 404 :error-code "metadata-sync-database-not-found"}
             (error-data! database-name {:engine "postgres"})))))
  (testing "several Databases with the name and engine"
    (let [database-name (mt/random-name)]
      (mt/with-temp [:model/Database _ {:name database-name :initial_sync_status "complete"}
                     :model/Database _ {:name database-name :initial_sync_status "complete"}]
        (is (= {:status-code 409 :error-code "metadata-sync-database-ambiguous"} (error-data! database-name {}))))))
  (testing "a Database whose first sync is not complete"
    (doseq [status ["incomplete" "aborted"]]
      (mt/with-temp [:model/Database {database-name :name} {:initial_sync_status status}]
        (is (= {:status-code 422 :error-code "metadata-sync-database-not-ready"} (error-data! database-name {})))))))

(deftest database-name-matches-exactly-test
  (mt/with-temp [:model/Database database {:name "Bird Sightings" :initial_sync_status "complete"}]
    (testing "a Database whose name differs in case is not the one asked for, also when the app DB's collation says so"
      (mt/with-dynamic-fn-redefs [sync.db/databases-named (fn [_database-name] [database])]
        (is (= {:status-code 404 :error-code "metadata-sync-database-not-found"} (error-data! "bird sightings" {})))
        (is (nil? (error-data! "Bird Sightings" {})))))))

(deftest defective-duplicates-are-not-sent-test
  (mt/with-temp [:model/Database {db-id :id db-name :name} {:initial_sync_status "complete"}]
    (let [{twin "orders_twin"} (add-tables! db-id [["PUBLIC" "orders" ["id"]] ["PUBLIC" "orders_twin" ["id"]]])]
      ;; a legacy duplicate has the key of another Table; H2's unique index refuses that, so only the flag is set here
      (t2/query-one {:update (t2/table-name :model/Table) :set {:is_defective_duplicate true} :where [:= :id twin]})
      (testing "a Table marked as a defective duplicate is not sent, so a key is sent once"
        (is (= [["PUBLIC" "orders"]] (batch-keys "tables" (answer! db-name))))))))

(deftest answer-names-its-database-test
  (mt/with-temp [:model/Database {db-id :id db-name :name} {:initial_sync_status "complete"}]
    (add-tables! db-id some-tables)
    (testing "the answer names the Database of its request, by name and engine"
      (is (= [db-name "h2"] ((juxt :database :engine) (answer! db-name)))))))

(deftest format-versions-of-the-request-test
  (mt/with-temp [:model/Database {db-name :name} {:initial_sync_status "complete"}]
    (testing "a request that names the format versions its receiver reads gets an answer in one of them"
      (is (= wire/format-version (:format_version (answer! db-name {:format_versions [wire/format-version 99]})))))
    (testing "a request whose receiver reads no version this sender writes, as a receiver of version 1, is refused"
      (is (= {:status-code 400 :error-code "metadata-sync-format-version-not-read"}
             (error-data! db-name {:format_versions [1]}))))))
