(ns metabase-enterprise.serialization.v2.ingest-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.models.card-test]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase-enterprise.serialization.v2.ingest :as ingest]
   [metabase-enterprise.serialization.v2.load :as load]
   [metabase-enterprise.serialization.v2.storage :as storage]
   [metabase-enterprise.serialization.v2.storage.files :as storage.files]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

(deftest basic-ingest-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "the_label" "fake")
    (io/make-parents dump-dir "collections" "other" "fake")
    (spit (io/file dump-dir "settings.yaml")
          (yaml/generate-string {:some-key    "with string value"
                                 :another-key 7
                                 :blank-key   nil}))
    (spit (io/file dump-dir "collections" "the_label" "the_label.yaml")
          (yaml/generate-string {:some "made up" :data "here" :entity_id "1234567890abcdefABCDE" :slug "the_label"
                                 :serdes/meta [{:model "Collection"}]}))
    (spit (io/file dump-dir "collections" "other" "other.yaml")
          (yaml/generate-string {:some "other" :data "in this one" :entity_id "0987654321zyxwvuABCDE"
                                 :serdes/meta [{:model "Collection"}]}))
    (let [ingestable (ingest/ingest-yaml dump-dir)
          expected   {[:model/Collection "1234567890abcdefABCDE"] {:some        "made up"
                                                                   :data        "here"
                                                                   :entity_id   "1234567890abcdefABCDE"
                                                                   :slug        "the_label"
                                                                   :serdes/meta [{:model "Collection"}]}
                      [:model/Collection "0987654321zyxwvuABCDE"] {:some        "other"
                                                                   :data        "in this one"
                                                                   :entity_id   "0987654321zyxwvuABCDE"
                                                                   :serdes/meta [{:model "Collection"}]}
                      [:model/Setting "some-key"]                 {:serdes/meta [{:model "Setting"}]
                                                                   :key         "some-key"
                                                                   :value       "with string value"}
                      [:model/Setting "another-key"]              {:serdes/meta [{:model "Setting"}] :key "another-key" :value 7}
                      [:model/Setting "blank-key"]                {:serdes/meta [{:model "Setting"}] :key "blank-key" :value nil}}]
      (testing "ingest-list returns key of every entity"
        (is (= (set (keys expected))
               (set (ingest/ingest-list ingestable)))))
      (testing "batched reads in any order are correct"
        (let [ks (shuffle (into [] cat (repeat 3 (keys expected))))]
          (is (= (mapv expected ks)
                 (ingest/ingest-many ingestable ks)))))
      (testing "missing key reads as nil"
        (is (= [nil] (ingest/ingest-many ingestable [[:model/Collection "missingmissingmissing0"]]))))
      (testing "ingested pairs each key with its entity"
        (is (= expected
               (into {} (ingest/ingested ingestable (keys expected)))))))))

(deftest ingest-skips-ineligible-files-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "fake")
    (io/make-parents dump-dir "not-a-legal-dir" "fake")
    (let [entity-yaml (yaml/generate-string {:some "data" :entity_id "1234567890abcdefABCDE"
                                             :serdes/meta [{:model "Collection"}]})]
      (spit (io/file dump-dir "collections" "in.yaml") entity-yaml)
      (spit (io/file dump-dir "collections" ".dotfile.yaml") "{{{ not yaml")
      (spit (io/file dump-dir "not-a-legal-dir" "out.yaml") entity-yaml)
      (spit (io/file dump-dir "top-level.yaml") entity-yaml)
      (spit (io/file dump-dir "collections" "not-yaml.txt") entity-yaml))
    (let [ingestable (ingest/ingest-yaml dump-dir)]
      (testing "only yaml files under legal top-level paths are ingested, without errors"
        (is (= [[:model/Collection "1234567890abcdefABCDE"]]
               (vec (ingest/ingest-list ingestable))))
        (is (empty? (ingest/ingest-errors ingestable)))))))

(deftest ingest-records-parse-errors-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "fake")
    (spit (io/file dump-dir "collections" "broken.yaml") "foo: [unclosed")
    (spit (io/file dump-dir "collections" "fine.yaml")
          (yaml/generate-string {:entity_id "1234567890abcdefABCDE" :serdes/meta [{:model "Collection"}]}))
    (let [ingestable (ingest/ingest-yaml dump-dir)]
      (is (= [[:model/Collection "1234567890abcdefABCDE"]]
             (vec (ingest/ingest-list ingestable))))
      (is (= [{:file "broken.yaml"}]
             (map ex-data (ingest/ingest-errors ingestable)))))))

(deftest ingest-skips-entities-too-new-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "fake")
    (doseq [[file entity] {"current.yaml" {:entity_id "currentcurrentcurrent" :serdes/meta [{:model "CardTest"}]}
                           "newer.yaml"   {:entity_id   "newernewernewernewer0"
                                           :serdes/meta [{:model "CardTest" :schema_version 1}]}
                           "future.yaml"  {:entity_id   "futurefuturefuture000"
                                           :serdes/meta [{:model "FutureTest" :schema_version 1}]}
                           "unknown.yaml" {:entity_id "unknownunknownunknown" :serdes/meta [{:model "FutureTest"}]}
                           "string.yaml"  {:entity_id   "stringstringstring000"
                                           :serdes/meta [{:model "CardTest" :schema_version "1"}]}}]
      (spit (io/file dump-dir "collections" file) (yaml/generate-string entity)))
    (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization.v2.ingest :warn]]
      (let [ingestable (ingest/ingest-yaml dump-dir)]
        (testing "an entity of a newer schema version than its model's is skipped, as is a versioned one of an unknown
                  model; an unversioned one of a known model is not"
          (is (= [[:model/CardTest "currentcurrentcurrent"]]
                 (vec (ingest/ingest-list ingestable)))))
        (testing "an unversioned entity of an unknown model, and one whose schema version is not a number, are errors"
          (is (= #{{:file "unknown.yaml"} {:file "string.yaml"}}
                 (set (map ex-data (ingest/ingest-errors ingestable))))))
        (testing "a warning names each skipped file by its path, its model and both versions"
          (is (= #{(str "Skipping \"collections/newer.yaml\": it is \"CardTest\" schema version 1, "
                        "and this Metabase reads up to 0")
                   (str "Skipping \"collections/future.yaml\": it is \"FutureTest\" schema version 1, "
                        "and this Metabase reads up to 0")}
                 (into #{} (comp (map :message) (filter #(str/starts-with? % "Skipping"))) (messages)))))))))

(deftest ingest-refuses-entity-made-too-new-after-listing-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "fake")
    (let [file       (io/file dump-dir "collections" "test.yaml")
          entity     {:entity_id "currentcurrentcurrent" :serdes/meta [{:model "CardTest"}]}
          _          (spit file (yaml/generate-string entity))
          ingestable (ingest/ingest-yaml dump-dir)
          ks         (vec (ingest/ingest-list ingestable))]
      (testing "an entity listed at its model's version loads"
        (is (=? [{:entity_id "currentcurrentcurrent"}] (ingest/ingest-many ingestable ks))))
      (testing "an entity whose file changed to a newer schema version after the listing is refused, naming the file"
        (spit file (yaml/generate-string (assoc entity :serdes/meta [{:model "CardTest" :schema_version 1}])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unable to ingest file"
                              (ingest/ingest-many ingestable ks)))
        (is (= "test.yaml changed during the import to a schema version newer than this Metabase reads"
               (try (ingest/ingest-many ingestable ks)
                    (catch Exception e (ex-message (ex-cause e))))))))))

(deftest import-refuses-invalid-schema-version-naming-file-test
  (mt/with-premium-features #{:serialization}
    (mt/with-temp [:model/Collection coll {:name "Versions"}
                   :model/Card       card {:name "Versioned card" :collection_id (:id coll)}
                   :model/CardTest   _    {:card_id (:id card) :name "Versioned test"}]
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (storage/store! (serialization/with-export-transaction
                          (into [] (extract/extract {:targets       [["Collection" (:id coll)]]
                                                     :no-settings   true
                                                     :no-data-model true})))
                        (storage.files/file-writer dump-dir))
        (let [file     (first (filter #(= "versioned_test.yaml" (.getName ^java.io.File %)) (file-seq (io/file dump-dir))))
              original (slurp file)
              failure  (fn [version]
                         (spit file (cond-> original
                                      version (str/replace "- model: CardTest\n"
                                                           (str "- model: CardTest\n  schema_version: " version "\n"))))
                         (try
                           (load/load-metabase! (ingest/ingest-yaml dump-dir) :reindex? false)
                           nil
                           (catch Exception e
                             (str/join "\n" (keep ex-message (take-while some? (iterate ex-cause e)))))))]
          (testing "a file with no schema version loads"
            (is (nil? (failure nil))))
          (testing "a file whose schema version is not a positive integer fails the import, naming the file"
            (are [version] (str/includes? (str (failure version)) "versioned_test.yaml")
              "\"1\""
              "0"
              "null")))))))

(def ^:private plugin-files
  "The resource files a custom viz plugin's YAML lists."
  ["metabase-plugin.json" "dist/index.js" "dist/assets/icon.svg"])

(deftest shared-top-level-paths-test
  (is (true? (serialization/entity-file-path? "custom_viz_plugins/thumbs/custom_viz_plugin.yaml")))
  (is (false? (serialization/entity-file-path? "custom_viz_plugins/thumbs/deploy/config.yaml"))))

(deftest read-resources-test
  (let [app-entity    {:serdes/meta [{:model "DataApp" :id "x"}] :path "dist/index.js"}
        plugin-entity {:serdes/meta [{:model "CustomVizPlugin" :id "x"}]
                       :files plugin-files}
        files         {"metabase-plugin.json" "{\"name\": \"x\", \"icon\": \"icon.svg\"}"
                       "dist/index.js"        "{}"
                       "dist/assets/icon.svg" "<svg/>"}
        app-result    (serialization/read-resources app-entity files)
        plugin-result (serialization/read-resources plugin-entity files)]
    (is (= {"dist/index.js" "{}"} (:serdes/resources app-result)))
    (is (= files (:serdes/resources plugin-result)))
    (testing "entities without resources are unchanged"
      (let [entity {:serdes/meta [{:model "Card" :id "x"}]}]
        (is (identical? entity (serialization/read-resources entity files)))))))

(deftest declared-resource-paths-test
  (let [files  {"dist/assets/extra.svg" "<svg/>"}
        entity {:serdes/meta [{:model "CustomVizPlugin" :id "x"}]
                :files ["dist/assets/extra.svg"]}]
    (testing "only YAML-declared files are read, without reading a manifest"
      (is (= files (:serdes/resources (serialization/read-resources entity files)))))
    (testing "files must be a list, rather than a scalar or map"
      (doseq [value ["dist/index.js" 42 false {"path" "dist/index.js"}]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CustomVizPlugin files must be a list of paths"
                              (serialization/read-resources (assoc entity :files value) files)))))
    (testing "invalid entries are named in the error"
      (doseq [value [42 nil {}]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid resource file path:"
                              (serialization/read-resources (assoc entity :files [value]) files)))))
    (testing "declared paths cannot escape the entity directory"
      (doseq [path ["../outside" "/absolute" "dist/../outside"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid resource file path"
                              (serialization/read-resources (assoc entity :files [path]) files)))))))

(deftest ingest-one-reads-resources-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (let [plugin-dir (io/file dump-dir "custom_viz_plugins" "thumbs")
          icon       "<svg xmlns=\"http://www.w3.org/2000/svg\"><title>Thumbs up – 👍</title></svg>"]
      (.mkdirs plugin-dir)
      (spit (io/file plugin-dir "custom_viz_plugin.yaml")
            (yaml/generate-string {:identifier "thumbs"
                                   :files plugin-files
                                   :serdes/meta [{:model "CustomVizPlugin"}]}))
      (spit (io/file plugin-dir "metabase-plugin.json") "{\"name\": \"thumbs\", \"icon\": \"icon.svg\"}")
      (io/make-parents (io/file plugin-dir "dist" "assets" "icon.svg"))
      (spit (io/file plugin-dir "dist" "assets" "icon.svg") icon)
      (let [ingested (first (ingest/ingest-many (ingest/ingest-yaml dump-dir) [[:model/CustomVizPlugin "thumbs"]]))]
        (is (= icon (get-in ingested [:serdes/resources "dist/assets/icon.svg"])) "a declared file is read as UTF-8")
        (is (contains? (:serdes/resources ingested) "dist/index.js") "missing resources retain their keys")
        (is (nil? (get-in ingested [:serdes/resources "dist/index.js"])))
        (testing "the stored entity is the YAML as written"
          (is (= {:identifier "thumbs"
                  :files plugin-files
                  :serdes/meta [{:model "CustomVizPlugin"}]}
                 (serialization/storable (dissoc ingested :serdes/resources)))))))))

(deftest keyword-reconstruction-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (io/make-parents dump-dir "collections" "cards" "fake")
    (spit (io/file dump-dir "collections" "cards" "some_card.yaml")
          (yaml/generate-string {:visualization_settings
                                 {:column_settings {"[\"name\",\"sum\"]" {:number_style "currency"}}}
                                 :entity_id   "1234567890abcdefABCDE"
                                 :serdes/meta [{:model "Card"}]}))
    (let [ingestable (ingest/ingest-yaml dump-dir)]
      (testing "file as read in reconstructs keywords only where legal"
        (is (= [{:visualization_settings {:column_settings {"[\"name\",\"sum\"]" {:number_style "currency"}}}
                 :entity_id              "1234567890abcdefABCDE"
                 :serdes/meta            [{:model "Card"}]}]
               (ingest/ingest-many ingestable [[:model/Card "1234567890abcdefABCDE"]])))))))
