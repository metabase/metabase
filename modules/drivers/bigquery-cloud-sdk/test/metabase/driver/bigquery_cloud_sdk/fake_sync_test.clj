(ns ^:mb/driver-tests metabase.driver.bigquery-cloud-sdk.fake-sync-test
  "Tests that fake sync, which writes the Tables and Fields of a test dataset from its definition, writes what a real
  sync of BigQuery does."
  (:require
   [clojure.test :refer :all]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.bigquery-cloud-sdk :as bigquery.tx]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.test.data.impl.get-or-create :as test.get-or-create]
   [metabase.test.data.interface :as tx]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private ignored-table-columns
  [:id :db_id :created_at :updated_at :entity_id])

(def ^:private ignored-field-columns
  [:id :table_id :created_at :updated_at :entity_id :last_analyzed])

(defn- synced-metadata
  "The Tables of `db` that are named in `table-names`, and their Fields, keyed by name and without the columns that
  differ between any two Databases. Fields refer to other Fields by `[table-name field-name]`."
  [db table-names]
  (let [tables             (t2/select :model/Table :db_id (:id db) :name [:in table-names])
        fields             (t2/select :model/Field :table_id [:in (map :id tables)])
        table-id->name     (into {} (map (juxt :id :name)) tables)
        field-key          (fn [field]
                             [(table-id->name (:table_id field)) (:name field)])
        field-id->key      (into {} (map (juxt :id field-key)) fields)
        comparable-table   (fn [table]
                             (apply dissoc table ignored-table-columns))
        comparable-field   (fn [field]
                             (-> (apply dissoc field ignored-field-columns)
                                 (update :fk_target_field_id field-id->key)
                                 (update :parent_id field-id->key)))]
    {:tables (into (sorted-map) (map (juxt :name comparable-table)) tables)
     :fields (into (sorted-map) (map (juxt field-key comparable-field)) fields)}))

(defn- real-sync!
  "Sync `db` the way a test Database is synced for a driver without fake sync."
  [dbdef db]
  (sync/sync-database! (:id db) {:scan :schema})
  (#'test.get-or-create/add-extra-metadata! dbdef db)
  (#'test.get-or-create/add-foreign-key-relationships! :bigquery-cloud-sdk dbdef db))

(defn- fake-sync!
  "Write the Tables and Fields of `db` the way they are written for a driver with fake sync."
  [dbdef db]
  (#'test.get-or-create/fake-sync-database! :bigquery-cloud-sdk dbdef db :schema)
  (#'test.get-or-create/add-foreign-key-relationships! :bigquery-cloud-sdk dbdef db))

(deftest fake-sync-matches-real-sync-test
  (mt/test-driver :bigquery-cloud-sdk
    ;; `tupac-sightings` has foreign keys and `attempted-murders` has a column of each temporal type.
    (doseq [dataset [defs/tupac-sightings defs/attempted-murders]]
      (let [dbdef       (tx/get-dataset-definition dataset)
            details     (tx/dbdef->connection-details :bigquery-cloud-sdk :db dbdef)
            ;; A shared dataset can hold tables that other tests left behind, and a real sync finds those too.
            table-names (@#'test.get-or-create/dbdef->fake-sync-rows :bigquery-cloud-sdk 0 dbdef)
            table-names (mapv (comp :name :table-row) table-names)]
        (testing (:database-name dbdef)
          (mt/dataset dataset
            ;; load the dataset, if this is the first test to use it
            (mt/id)
            (mt/with-temp [:model/Database real {:engine  :bigquery-cloud-sdk
                                                 :details details}
                           :model/Database fake {:engine  :bigquery-cloud-sdk
                                                 :details details}]
              (real-sync! dbdef real)
              (fake-sync! dbdef fake)
              (let [real-metadata (synced-metadata real table-names)
                    fake-metadata (synced-metadata fake table-names)]
                (is (= (count (:table-definitions dbdef))
                       (count (:tables real-metadata))))
                (is (= (:tables real-metadata)
                       (:tables fake-metadata)))
                (is (= (:fields real-metadata)
                       (:fields fake-metadata)))))))))))

(def ^:private rows-test-definition
  (tx/dataset-definition
   "fake-sync-rows"
   [["bird-count"
     [{:field-name "seen_at"
       :base-type  :type/DateTimeWithTZ}
      {:field-name "count"
       :base-type  :type/BigInteger}
      {:field-name "weight"
       :base-type  :type/Float}
      {:field-name "site_id"
       :base-type  :type/Integer
       :fk         :sites}
      {:field-name "notes"
       :base-type  {:native "JSON"}}]
     []]
    ["sites"
     [{:field-name "name"
       :base-type  :type/Text}]
     []]]
   {:static true}))

(deftest ^:parallel fake-sync-rows-test
  (mt/test-driver :bigquery-cloud-sdk
    (let [rows                  (@#'test.get-or-create/dbdef->fake-sync-rows :bigquery-cloud-sdk 123 rows-test-definition)
          [bird-count sites]    rows
          field                 (fn [table-rows field-name]
                                  (-> (filter #(= (:name %) field-name) (:field-rows table-rows))
                                      first
                                      (select-keys [:database_type :base_type :semantic_type :has_field_values
                                                    :database_partitioned :position])))]
      (testing "a table is in the BigQuery dataset of its definition, under its name alone"
        (is (=? {:db_id                   123
                 :schema                  (bigquery.tx/test-dataset-id rows-test-definition)
                 :name                    "bird_count"
                 :database_require_filter false}
                (:table-row bird-count)))
        (is (= "sites"
               (:name (:table-row sites)))))
      (testing "BigQuery reports no keys, so sync marks neither the `id` column nor a foreign key"
        (is (= {:database_type        "INTEGER"
                :base_type            :type/Integer
                :semantic_type        nil
                :has_field_values     :auto-list
                :database_partitioned false
                :position             0}
               (field bird-count "id")))
        (is (= {:database_type        "INTEGER"
                :base_type            :type/Integer
                :semantic_type        nil
                :has_field_values     :auto-list
                :database_partitioned false
                :position             4}
               (field bird-count "site_id"))))
      (testing "a base type is the one sync derives from the BigQuery type of the column"
        (is (=? {:database_type "TIMESTAMP"
                 :base_type     :type/DateTimeWithLocalTZ}
                (field bird-count "seen_at")))
        (is (=? {:database_type "INTEGER"
                 :base_type     :type/Integer}
                (field bird-count "count")))
        (is (=? {:database_type "JSON"
                 :base_type     :type/JSON}
                (field bird-count "notes"))))
      (testing "temporal and float columns cannot be lists"
        (is (nil? (:has_field_values (field bird-count "seen_at"))))
        (is (nil? (:has_field_values (field bird-count "weight"))))
        (is (= :auto-list
               (:has_field_values (field sites "name"))))))))

(deftest ^:parallel fake-sync-dataset?-test
  (mt/test-driver :bigquery-cloud-sdk
    (testing "a dataset with nested or repeated columns gets a real sync"
      (is (false? (tx/fake-sync-dataset? :bigquery-cloud-sdk (tx/get-dataset-definition defs/geographical-tips)))))
    (testing "other datasets get a fake sync"
      (is (true? (tx/fake-sync-dataset? :bigquery-cloud-sdk (tx/get-dataset-definition defs/test-data))))
      (is (true? (tx/fake-sync-dataset? :bigquery-cloud-sdk rows-test-definition))))))
