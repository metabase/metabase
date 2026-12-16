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
   [toucan2.core :as t2])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- reordered
  "`x` with the keys of every map in it in reverse order."
  [x]
  (cond
    (map? x)        (into (ordered-map) (map (fn [[k v]] [k (reordered v)])) (reverse (seq x)))
    (sequential? x) (mapv reordered x)
    :else           x))

(defn- file-contents
  "The `{path content}` of the files under `dir`."
  [dir]
  (let [root (.toPath (io/file dir))]
    (into {}
          (comp (filter #(.isFile ^File %))
                (map (fn [^File file] [(str (.relativize root (.toPath file))) (slurp file)])))
          (file-seq (io/file dir)))))

(deftest normalize-dir-export-test
  (ts/with-random-dump-dir [dump-dir "serdes-normalize-"]
    (mt/with-premium-features #{:serialization :data-apps :transforms-basic :transforms-python :custom-viz
                                :snippet-collections :library :official-collections}
      (mt/with-empty-h2-app-db!
        (round-trip-test/load-extract! round-trip-test/source-dir dump-dir))
      (let [exported   (file-contents dump-dir)
            counts     #(mapv t2/count [:model/Collection :model/Card :model/Dashboard :model/Database])
            before     (counts)
            normalize! #(v2.normalize/normalize-dir! (io/file dump-dir))]
        (is (< 100 (count exported)))
        (testing "the files of an export stay byte for byte, and nothing is written to the app DB"
          (normalize!)
          (is (= exported (file-contents dump-dir)))
          (is (= before (counts))))
        (testing "the files with their keys in another order become what the export wrote"
          (doseq [[path content] exported
                  :when (serialization/entity-file-path? path)]
            (spit (io/file dump-dir path) (-> content yaml/parse-string reordered yaml/generate-string)))
          (is (not= exported (file-contents dump-dir)))
          (normalize!)
          (is (= exported (file-contents dump-dir))))))))
