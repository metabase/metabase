;; This main test here is like an inside-out e2e test.
;;
;; It starts with an export, which it loads and then exports again.
;; By comparing the export both before and after, we can find unwanted divergences.
;; If the tests fail, and the in-memory data diffs are unclear, the relevant YAML files are also written
;; to dev/serialization_deltas, where you can diff them using the tool of your choice.
;;
;; There is also a coverage test, which checks if our fixture is missing any models, or have old cruft.
;;
;; If [[baseline-completeness-test]] reports missing models, start with their tests in v2.extract-test,
;; adding an extraction test if needed. Use [[add-to-baseline!]] to dump those fixtures into
;; test_resources/serialization_baseline while the test database is bound.
;;
;; Rerun the completeness test and review the dump against the existing fixtures. Clean up discrepancies
;; such as changed database sync status by hand, or use [[update-baseline!]] to normalize the baseline.
;; To remove fixtures for models that are no longer exported, use [[update-baseline!]].
(ns metabase-enterprise.serialization.v2.round-trip-test
  (:require
   [clojure.data :as data]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase-enterprise.serialization.v2.ingest :as ingest]
   [metabase-enterprise.serialization.v2.load :as load]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase-enterprise.serialization.v2.storage :as storage]
   [metabase-enterprise.serialization.v2.storage.files :as storage.files]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.log :as log]
   [metabase.util.match :as match]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2])
  (:import
   (java.io File)
   (java.nio.file Files Path StandardCopyOption)
   (java.nio.file.attribute FileAttribute)
   (java.util Arrays)))

(set! *warn-on-reflection* true)

(def ^File source-dir (io/as-file (io/resource "serialization_baseline")))

(def ^File dev-inspect-dir (io/as-file (File. "dev/serialization_deltas")))

(def ignored-fields
  ;; Is worth considering when adding entries here, whether they shouldn't just be skipped in extraction.
  #{:cache_field_values_schedule
    :metadata_sync_schedule
    ;; instance-specific build version, no longer serialized (GHY-4013). Legacy baseline fixtures still
    ;; carry it, which exercises that such exports still import cleanly now that it's skipped.
    :metabase_version
    ;; Card schema version, no longer serialized since the column was renamed for a downgrade; legacy baseline
    ;; fixtures still carry it, which exercises that such exports still import
    :card_schema
    ;; sync state, no longer serialized; legacy baseline fixtures still carry it
    :dbms_version
    :initial_sync_status
    ;; result_metadata is non-deterministic for dashboard/document cards because the Card before-update hook
    ;; re-computes it without :verified-result-metadata? set. Fixing this properly requires making serdes
    ;; load set :verified-result-metadata? on Card updates, which is not straightforward.
    :result_metadata})

(defn- strip-base-path [base file]
  (str/replace-first file (str base File/separator) ""))

(defn fileset
  "Return a set of all the nested filenames within a directory."
  [dir]
  (->> (file-seq dir)
       (filter #(.isFile ^File %))
       (map #(.getPath ^File %))
       (map (partial strip-base-path dir))
       (into (sorted-set))))

(defn read-yaml
  "Reads a YAML file and returns Clojure data, with ignored fields removed."
  [file]
  (match/replace-all (yaml/parse-string (slurp file))
    #'map? (reduce dissoc &match ignored-fields)))

(defn non-empty-diff [diff]
  (when (some identity diff)
    diff))

(defn compare-files
  "Test for differences between two YAML files. Ignores some keys and some key ordering. A resource file beside an
  entity's YAML, such as a plugin's bundle, must match byte for byte."
  [^File file1 ^File file2]
  (if (str/ends-with? (.getName file1) ".yaml")
    (->> (data/diff (read-yaml file1)
                    (read-yaml file2))
         (take 2)
         non-empty-diff)
    (when-not (Arrays/equals (Files/readAllBytes (.toPath file1)) (Files/readAllBytes (.toPath file2)))
      [:resource-file-differs])))

(defn load-extract!
  "Perform a round-trip of loading an existing serialization, then serializing it again."
  [input-dir output-dir]
  (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)]
    (load/load-metabase! (ingest/ingest-yaml input-dir)))
  (-> (extract/extract {:include-field-values true :include-metabot true})
      (storage/store! (storage.files/file-writer output-dir))))

(defn- delete-dir-contents! [^File dir]
  (when (and dir (.exists dir))
    (->> (file-seq dir)
         (remove #{dir})
         reverse
         (run! #(.delete ^File %)))))

(defn- create-files-to-diff!
  "Leave behind artifacts for closer inspection, e.g. via a CLI diff tool"
  [ref-file out-file]
  (let [base-filename (str dev-inspect-dir File/separator (strip-base-path source-dir ref-file))]
    (let [file-path (File. base-filename)
          parent    (.getParentFile file-path)]
      (when parent
        (Files/createDirectories (.toPath parent) (into-array FileAttribute []))))
    (spit (str base-filename ".baseline") (slurp ref-file))
    (spit (str base-filename ".actual") (slurp out-file))))

(defn- temp-dir ^Path [base-path]
  (Files/createTempDirectory base-path (make-array FileAttribute 0)))

(def source-dir-path (strip-base-path (File. (System/getProperty "user.dir")) source-dir))

(def ^:private covered-by-dedicated-round-trip-test?
  "Models that have full export/import coverage in their own round-trip test and so don't need a
  fixture in this shared baseline. OsiAiContext is covered (in-memory + on-disk) by
  metabase-enterprise.serialization.v2.osi-ai-context-test. The models below stay out of the baseline until
  @metabase/representations publishes a schema for them, as the baseline is validated against that package, which
  refuses a model it does not know:
  - ActionTest: metabase-enterprise.data-testing.action-serialization-test;
  - TransformTest: transform-test-round-trip-test and transform-test-expectations-round-trip-test, in
    metabase-enterprise.serialization.v2.e2e-test;
  - CardTest: the card-test round-trip tests, in metabase-enterprise.serialization.v2.e2e-test;
  - SegmentTest: segment-test-round-trip-test, in metabase-enterprise.serialization.v2.e2e-test;
  - MeasureTest: measure-test-round-trip-test, in metabase-enterprise.serialization.v2.e2e-test;
  - DataApp: metabase-enterprise.data-apps.serialization-test;
  - TestSuite: the push and pull tests of metabase-enterprise.data-testing.suite-remote-sync-test;
  - TestFixture: the round-trip, push and pull tests of metabase-enterprise.data-testing.fixture-serialization-test."
  #{:model/ActionTest :model/CardTest :model/DataApp :model/MeasureTest :model/OsiAiContext :model/SegmentTest
    :model/TestFixture :model/TestSuite :model/TransformTest})

(defn add-to-baseline!
  "Export fixtures from the bound test database into the checked-in baseline."
  []
  (storage/store! (into [] (extract/extract {:include-field-values true :include-metabot true}))
                  (storage.files/file-writer source-dir)))

(deftest baseline-completeness-test
  (let [ingestable (ingest/ingest-yaml source-dir)
        resources  (ingest/ingest-list ingestable)
        baselined  (into #{} (map first) resources)
        necessary? (set serdes.models/exported-models)]
    (doseq [m serdes.models/exported-models :when (not (covered-by-dedicated-round-trip-test? m))]
      (is (baselined m) (format "We need to add %s entries to %s" m source-dir-path)))
    (doseq [b baselined]
      (is (necessary? b) (format "We can remove %s files from %s" b source-dir-path)))))

(deftest baseline-comparison-test
  (search.tu/with-index-disabled
    (let [wrote-files? (volatile! false)
          temp-dir     (temp-dir "serialization_test")
          output-dir   (.toFile (.resolve temp-dir "serialization_output"))]
      (try
        (mt/with-empty-h2-app-db!
          (delete-dir-contents! dev-inspect-dir)
          (load-extract! source-dir output-dir)
          (let [source-files  (fileset source-dir)
                output-files  (fileset output-dir)
                missing-files (set/difference source-files output-files)
                added-files   (set/difference output-files source-files)]
            (testing "No files are missing"
              (is (empty? missing-files)))
            (testing "No files have been added"
              (is (empty? added-files)))
            (testing "every file of every model this version exports passes the import check of its model"
              (let [ingestion (ingest/ingest-yaml output-dir)
                    ks        (vec (ingest/ingest-list ingestion))]
                (is (empty? (set/difference (into #{} (remove covered-by-dedicated-round-trip-test?)
                                                  serdes.models/exported-models)
                                            (into #{} (map first) ks))))
                (doseq [[[model :as k] entity] (map vector ks (ingest/ingest-many ingestion ks))]
                  (testing (pr-str k)
                    (is (map? (serialization/check-entity model (serialization/external-entity model entity))))))))
            (testing "File contents\n"
              (doseq [file source-files
                      :let [ref-file (io/file source-dir file)
                            out-file (io/file output-dir file)]
                      :when (.exists out-file)
                      :let [delta (compare-files ref-file out-file)]]
                (is (= nil delta)
                    (str "Content mismatch for file: " (strip-base-path source-dir file)))
                ;; Leave behind files for developers to inspect
                (when (and (.exists dev-inspect-dir) delta)
                  (vreset! wrote-files? true)
                  (create-files-to-diff! ref-file out-file))))
            (when @wrote-files?
              (log/warn "Mismatching files have been written to /dev/serialization_deltas"))))
        (finally
          (delete-dir-contents! output-dir))))))

(deftest baseline-imports-twice-test
  (search.tu/with-index-disabled
    (mt/with-empty-h2-app-db!
      (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)]
        (load/load-metabase! (ingest/ingest-yaml source-dir))
        (testing "the Python transform, whose source names no database, keeps the one of the file"
          (is (some? (t2/select-one-fn :source_database_id :model/Transform :entity_id "g2cRYwopfoL1BW9Y4n3wb"))))
        (testing "the Python library of any path is imported"
          (is (= #{"common.py" "shared.py"} (set (t2/select-fn-vec :path :model/PythonLibrary)))))
        (testing "importing the same files again changes nothing"
          (let [transforms (t2/select-fn-set :source_database_id :model/Transform)]
            (load/load-metabase! (ingest/ingest-yaml source-dir))
            (is (= transforms (t2/select-fn-set :source_database_id :model/Transform)))
            (is (= 2 (t2/count :model/PythonLibrary)))))))))

(deftest baseline-import-over-local-tag-of-same-name-fails-test
  (search.tu/with-index-disabled
    (mt/with-empty-h2-app-db!
      (let [local-id (t2/insert-returning-pk! :model/TransformTag {:name "nightly-refresh"})]
        (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)]
          (testing "the import of a tag named like a local tag fails, naming the tag, and writes nothing"
            (let [error (try
                          (load/load-metabase! (ingest/ingest-yaml source-dir))
                          nil
                          (catch clojure.lang.ExceptionInfo e
                            (some #(when-let [status-code (:status-code (ex-data %))] [status-code (ex-message %)])
                                  (take-while some? (iterate ex-cause e)))))]
              (is (= [400 "A tag with the name 'nightly-refresh' already exists."] error)))
            (is (= [local-id] (t2/select-pks-vec :model/TransformTag :name [:like "nightly-refresh%"])))
            (is (zero? (t2/count :model/Transform)))))))))

(defn- update-baseline!
  "Re-export the existing baseline with the current serializer."
  []
  (let [temp-dir   (temp-dir "serialization_test")
        output-dir (.toFile (.resolve temp-dir "serialization_output"))]
    (mt/with-empty-h2-app-db!
      (load-extract! source-dir output-dir))
    (delete-dir-contents! source-dir)
    (Files/move (.toPath output-dir)
                (.toPath source-dir)
                (into-array [StandardCopyOption/REPLACE_EXISTING]))))

(comment
  ;; Temporarily copy this call into the extraction test as (round-trip-test/add-to-baseline!).
  ;; Place it after the fixture rows are created, inside the test DB binding.
  ;; Run the extraction test once, remove the call, then run baseline-completeness-test
  ;; and baseline-comparison-test before committing the fixture changes.
  (add-to-baseline!)

  ;; After an intentional serialization change, inspect the output of
  ;; baseline-comparison-test, then run this to accept the new output for existing fixtures.
  (update-baseline!))
