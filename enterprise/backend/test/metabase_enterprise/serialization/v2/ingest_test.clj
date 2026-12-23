(ns metabase-enterprise.serialization.v2.ingest-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- collection-file
  "The text of the file of a Collection with the entity id `id` and the name `collection-name`."
  [id collection-name]
  (serialization/yaml-content {:name        collection-name
                               :entity_id   id
                               :serdes/meta [{:model "Collection" :id id :label "first"}]}))

(defn- ingestion-of
  "Ingests `files`, a map from path to YAML text. Returns `{:keys #{[model ref]}, :errors [...]}`."
  [files]
  (mt/with-temp-dir [dir nil]
    (ts/write-files dir files)
    (let [ingestion (serdes.ingest/ingest-yaml dir)]
      {:keys   (set (serdes.ingest/ingest-list ingestion))
       :errors (serdes.ingest/ingest-errors ingestion)})))

(def ^:private dup-id "duplicate_collection0")
(def ^:private other-id "other_collection_0000")

(deftest ^:parallel distinct-entity-ids-test
  (testing "files with distinct entity ids give no errors"
    (is (= {:keys   #{[:model/Collection dup-id] [:model/Collection other-id]}
            :errors []}
           (ingestion-of {"collections/main/a_good.yaml" (collection-file dup-id "Good")
                          "collections/main/other.yaml"  (collection-file other-id "Other")})))))

(defn- duplicate-files
  "A file at each of `paths`, all with the entity id `dup-id`."
  [paths]
  (into {} (map-indexed (fn [i path] [path (collection-file dup-id (str "Copy " i))])) paths))

(deftest ^:parallel duplicate-entity-id-test
  (let [paths                     ["collections/main/a_good.yaml"
                                   "collections/main/m_copy.yaml"
                                   "collections/main/sub/z_copy.yaml"]
        {:keys [errors] ks :keys} (ingestion-of (assoc (duplicate-files paths)
                                                       "collections/main/other.yaml" (collection-file other-id "Other")))]
    (testing "each file of the entity is an error whose cause names every file of the entity"
      (is (= paths (map (comp :file ex-data) errors)))
      (doseq [e errors]
        (testing (:file (ex-data e))
          (is (serialization/duplicate-entity-error? e))
          (is (every? #(str/includes? (ex-message (ex-cause e)) %) paths)))))
    (testing "the entity's key is left out, and the other entity's key is listed"
      (is (= #{[:model/Collection other-id]} ks)))))

(deftest ^:parallel missing-identity-test
  (testing "files whose entities lack their identity are schema errors, not files of one entity"
    (doseq [[model fields missing-key] [["Collection" {} :entity_id]
                                        ["Database" {} :name]
                                        ["Table" {:db_id "Data" :schema "public"} :name]
                                        ["Table" {:schema "public" :name "orders"} :db_id]
                                        ["Field" {:name "total" :base_type "type/Integer" :database_type "INTEGER"} :table_id]
                                        ["FieldValues" {:type "full" :values []} :field_id]]]
      (testing (str model " without " missing-key)
        (let [paths                     ["a.yaml" "b.yaml"]
              text                      (serialization/yaml-content (assoc fields :serdes/meta [{:model model}]))
              {:keys [errors] ks :keys} (ingestion-of (into {} (map #(vector (str "collections/" %) text)) paths))]
          (is (= #{} ks))
          (is (= (map #(str "collections/" %) paths) (map (comp :file ex-data) errors)))
          (doseq [e errors]
            (is (serialization/schema-error? e))
            (is (contains? (:error (ex-data e)) missing-key))))))))

(deftest ^:parallel duplicate-schemaless-table-test
  (let [paths   ["collections/a.yaml" "collections/b.yaml"]
        table   {:db_id "Data" :name "orders" :serdes/meta [{:model "Table"}]}
        invalid (assoc table :active "x")]
    (is (thrown-with-msg? Exception #":active" (serialization/check-entity :model/Table (dissoc invalid :serdes/meta)))
        "premise: the invalid Table has a schema error outside its identity")
    (doseq [[description tables] {"two files of a Table without a schema"             [table table]
                                  "two files of it, one with an unrelated schema error" [table invalid]}]
      (testing description
        (let [{:keys [errors]} (ingestion-of (zipmap paths (map serialization/yaml-content tables)))]
          (is (= paths (map (comp :file ex-data) errors)))
          (is (every? serialization/duplicate-entity-error? errors)))))))

(deftest ^:parallel many-duplicate-files-test
  (testing "the cause names at most five files, and gives the number of the others"
    (doseq [[letters expected] {"abcde"   "The files %s hold the same entity"
                                "abcdefg" "The files %s and 2 more hold the same entity"}]
      (testing letters
        (let [path-of (fn [letter] (format "collections/main/%s.yaml" letter))
              listed  (str/join ", " (map path-of "abcde"))]
          (is (= (repeat (count letters) (format expected listed))
                 (map (comp ex-message ex-cause) (:errors (ingestion-of (duplicate-files (map path-of letters))))))))))))

(deftest ^:parallel ingest-errors-before-ingest-list-test
  (testing "ingest-errors gives the errors when it is called before ingest-list"
    (let [paths ["collections/main/a_good.yaml" "collections/main/z_copy.yaml"]]
      (mt/with-temp-dir [dir nil]
        (ts/write-files dir (duplicate-files paths))
        (is (= paths (map (comp :file ex-data) (serdes.ingest/ingest-errors (serdes.ingest/ingest-yaml dir)))))))))
