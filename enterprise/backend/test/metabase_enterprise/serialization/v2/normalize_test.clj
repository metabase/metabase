(ns metabase-enterprise.serialization.v2.normalize-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [flatland.ordered.map :refer [ordered-map]]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.normalize :as v2.normalize]
   [metabase-enterprise.serialization.v2.round-trip-test :as round-trip-test]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- reordered
  "`x` with the keys of every map in it in reverse order."
  [x]
  (cond
    (map? x)        (into (ordered-map) (map (fn [[k v]] [k (reordered v)])) (reverse (seq x)))
    (sequential? x) (mapv reordered x)
    :else           x))

(deftest normalize-dir-export-test
  (ts/with-random-dump-dir [dump-dir "serdes-normalize-"]
    (ts/with-random-dump-dir [reordered-dir "serdes-normalize-reordered-"]
      (mt/with-premium-features #{:serialization :data-apps :transforms-basic :transforms-python :custom-viz
                                  :snippet-collections :library :official-collections}
        (mt/with-empty-h2-app-db!
          (round-trip-test/load-extract! round-trip-test/source-dir dump-dir))
        (let [counts                 #(mapv t2/count [:model/Collection :model/Card :model/Dashboard :model/Database])
              before                 (counts)
              {:keys [status files]} (v2.normalize/normalize-dir (io/file dump-dir))]
          (testing "the files of an export come back byte for byte, and nothing is written to the app DB"
            (is (= :passed status))
            (is (< 100 (count files)))
            (doseq [{:keys [path content]} files]
              (testing path
                (is (= (slurp (io/file dump-dir path)) content))))
            (is (= before (counts))))
          (testing "an entity file with its keys in another order comes back as the export wrote it"
            (doseq [{:keys [path content]} files
                    :let [file (io/file reordered-dir path)]]
              (io/make-parents file)
              (spit file (cond-> content
                           (serialization/entity-file-path? path) (-> yaml/parse-string reordered yaml/generate-string))))
            (is (< 100 (count (remove #(= (:content %) (slurp (io/file reordered-dir (:path %)))) files))))
            (doseq [{:keys [path content]} (:files (v2.normalize/normalize-dir (io/file reordered-dir)))]
              (testing path
                (is (= (slurp (io/file dump-dir path)) content))))))))))
