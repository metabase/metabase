(ns metabase-enterprise.serialization.v2.normalize-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.normalize :as v2.normalize]
   [metabase-enterprise.serialization.v2.round-trip-test :as round-trip-test]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest normalize-matches-import-and-export-test
  (ts/with-random-dump-dir [dump-dir "serdes-normalize-"]
    (mt/with-premium-features #{:serialization :data-apps :transforms-basic :transforms-python :custom-viz
                                :snippet-collections :library :official-collections}
      (mt/with-empty-h2-app-db!
        (round-trip-test/load-extract! round-trip-test/source-dir dump-dir))
      (testing "the entities are those an export writes once an import loads them into an empty instance"
        (let [ingestion                 (v2.ingest/ingest-yaml round-trip-test/source-dir)
              ks                        (filterv #(v2.ingest/ingest-path ingestion %) (v2.ingest/ingest-list ingestion))
              {:keys [entities errors]} (serialization/normalize-all ks
                                                                     #(v2.ingest/ingest-many ingestion %))]
          (is (= [] errors))
          (is (< 100 (count entities)))
          (doseq [[resolved entity] entities
                  :let [path       (serialization/yaml-file-path resolved)
                        ^File file       (io/file dump-dir path)]]
            (testing path
              (is (= (when (.exists file) (slurp file))
                     (serialization/entity-yaml entity)))))))
      (testing "the files of an export stay as they are, and nothing is written to the app DB"
        (let [counts                  #(mapv t2/count [:model/Collection :model/Card :model/Dashboard :model/Database])
              before                  (counts)
              {:keys [results files]} (v2.normalize/normalize-dir (io/file dump-dir))]
          (is (= [] results))
          (is (< 100 (count files)))
          (doseq [{:keys [source path content]} files]
            (testing path
              (is (= source path))
              (when (string? content)
                (is (= (slurp (io/file dump-dir path)) content)))))
          (is (= before (counts))))))))
