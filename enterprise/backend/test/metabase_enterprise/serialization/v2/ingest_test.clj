(ns metabase-enterprise.serialization.v2.ingest-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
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
    (doseq [[path text] files
            :let        [file (io/file dir path)]]
      (io/make-parents file)
      (spit file text))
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

(deftest ^:parallel duplicate-entity-id-test
  (doseq [[message paths] {"two files of one entity"   ["collections/main/a_good.yaml"
                                                        "collections/main/z_copy.yaml"]
                           "three files of one entity" ["collections/main/a_good.yaml"
                                                        "collections/main/m_copy.yaml"
                                                        "collections/main/z_copy.yaml"]}]
    (testing message
      (let [{:keys [errors] ks :keys} (ingestion-of (into {"collections/main/other.yaml" (collection-file other-id "Other")}
                                                          (map-indexed (fn [i path] [path (collection-file dup-id (str "Copy " i))]))
                                                          paths))]
        (testing "each file of the entity is a read error that names every file of the entity"
          (is (= (set paths) (set (map (comp :file ex-data) errors))))
          (is (= (count paths) (count errors)))
          (doseq [e errors]
            (testing (:file (ex-data e))
              (is (serialization/read-error? e))
              (is (every? #(str/includes? (ex-message (ex-cause e)) %) paths)))))
        (testing "the entity's key is left out, and the other entity's key is listed"
          (is (= #{[:model/Collection other-id]} ks)))))))
