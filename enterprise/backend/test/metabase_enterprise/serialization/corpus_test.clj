(ns metabase-enterprise.serialization.corpus-test
  "Tests of the SerDes endpoints over the files of `test_resources/serialization`:

  - `import_export`, an export with every model and every value its schema takes. Importing it into an empty app DB and
    exporting that gives the same files.
  - `lint/files`, files with every mistake that the lint reports, next to those of `import_export`, and
    `lint/findings.edn`, what it reports.
  - `normalize/input`, files in every form that normalization changes, and `normalize/output`, the normalized ones.
  - `older/input`, files in formats that only older releases export, written by hand, and `older/output`, what an export
    adds after importing them next to those of `import_export`.

  [[regenerate!]] makes all but `older/input` again from the schemas of the models."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util.corpus :as corpus]
   [metabase-enterprise.serialization.test-util.entities :as entities]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.compress :as u.compress]
   [metabase.util.json :as json])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private corpus-dir "test_resources/serialization")

(defn- read-files
  "The text of each file under the directory `dir` of the corpus, by relative path."
  [dir]
  (let [root (io/file corpus-dir dir)]
    (into (sorted-map)
          (for [^File file (file-seq root)
                :when      (.isFile file)]
            [(str/replace (str (.relativize (.toPath root) (.toPath file))) "\\" "/") (slurp file)]))))

(defn- post-archive
  "The response to `files` sent to the SerDes `endpoint` as an archive."
  [status endpoint files]
  (mt/user-http-request :crowberto :post status (str "ee/serialization/" endpoint)
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file (u.compress/tgz-bytes
                                (into {} (map (fn [[path text]] [(str "corpus/" path) (.getBytes ^String text "UTF-8")])) files))}))

(defn- unpacked
  "The text of each file of the `archive` of a response, but its log, by path under its one directory."
  [archive]
  (into (sorted-map)
        (for [[path content] (u.compress/untgz-files archive)
              :let           [path (subs path (inc (str/index-of path "/")))]
              :when          (not= path "export.log")]
          [path (String. ^bytes content "UTF-8")])))

(defmacro ^:private do-with-features
  "Evaluates `body` with the features that every exported model needs."
  [& body]
  `(mt/with-premium-features #{:serialization :transforms-basic :transforms-python :writable-connection :data-apps
                               :custom-viz :data-testing :library :snippet-collections :database-routing}
     ~@body))

(defn- round-trip!
  "The files of the export of an empty app DB that `files` were imported into."
  [files]
  (do-with-features
   (search.tu/with-index-disabled
     (mt/with-empty-h2-app-db!
       (post-archive 200 "import?reindex=false" files)
       (unpacked (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {} :field_values true))))))

(defn- findings
  "What the lint reports for `files`, by the path of the file, with the detail of a schema error parsed."
  [files]
  (do-with-features
   (->> (:results (post-archive 200 "lint" files))
        (map (fn [{:keys [rule_id detail] :as result}]
               (cond-> (into (sorted-map) result)
                 (= "schema-error" rule_id) (assoc :detail (json/decode detail)))))
        (group-by :file)
        (into (sorted-map) (map (fn [[file results]] [file (mapv #(dissoc % :file) results)]))))))

(defn- normalized [files]
  (do-with-features (unpacked (post-archive 200 "normalize" files))))

(defn- round-trip-older!
  "The files that importing the files `older` next to the files `valid` adds to an export."
  [valid older]
  (apply dissoc (round-trip! (merge valid older)) (keys valid)))

(defn- check-files
  "Checks that the files `actual` are those of `expected`."
  [expected actual]
  (is (= (set (keys expected)) (set (keys actual))))
  (doseq [[path text] expected
          :when       (contains? actual path)]
    (testing path
      (is (= text (get actual path))))))

(deftest import-export-corpus-test
  (testing "importing the corpus into an empty app DB and exporting it gives the same files"
    (let [files (read-files "import_export")]
      (check-files files (round-trip! files)))))

(deftest lint-corpus-test
  (let [valid (read-files "import_export")]
    (testing "an export has no findings"
      (is (= {} (findings valid))))
    (testing "every mistake is reported"
      (let [expected (edn/read-string (slurp (io/file corpus-dir "lint/findings.edn")))
            actual   (findings (merge valid (read-files "lint/files")))]
        (is (= (set (keys expected)) (set (keys actual))))
        (doseq [[file results] expected]
          (testing file
            (is (= results (get actual file)))))))))

(deftest normalize-corpus-test
  (let [output (read-files "normalize/output")]
    (testing "every form of a file is normalized to the one that an export writes"
      (check-files output (normalized (read-files "normalize/input"))))
    (testing "normalized files stay as they are"
      (check-files output (normalized output))
      (let [exported (read-files "import_export")]
        (check-files exported (normalized exported))))))

(deftest older-corpus-test
  (let [valid  (read-files "import_export")
        older  (read-files "older/input")
        output (read-files "older/output")]
    (testing "files of older releases have no findings"
      (is (= {} (findings (merge valid older)))))
    (testing "files of older releases are imported, and exported in the current format"
      (check-files output (round-trip-older! valid older)))
    (testing "files of older releases import the same once normalized"
      (check-files output (round-trip-older! valid (normalized older))))))

(defn- keys-by-model
  "The set of the keys of the entities in `files`, nested ones included, by model."
  [files]
  (letfn [(add [by-model model entity]
            (reduce-kv (fn [by-model k child] (reduce #(add %1 child %2) by-model (filter map? (get entity k))))
                       (update by-model model (fnil into #{}) (keys entity))
                       (serialization.spec/children model)))]
    (reduce (fn [by-model [path text]]
              (if (serialization/entity-file-path? path)
                (let [entity (serialization/parse-entity-yaml text)]
                  (add by-model (serialization.entity/model-of entity) entity))
                by-model))
            {}
            files)))

(def ^:private models-not-exported
  "The models that an export through the API leaves out."
  #{:model/Metabot :model/MetabotPrompt :model/OsiAiContext})

(def ^:private keys-without-values
  "The keys that only the built-in rows hold, and those that the generator gives no value."
  {:model/Action       #{:public_uuid}
   :model/Collection   #{:archive_operation_id}
   :model/TransformJob #{:built_in_type}
   :model/TransformTag #{:built_in_type}})

(def ^:private keys-not-exported
  "The keys that an export through the API never writes though their models declare them, since it leaves out the rows
  that hold them, such as archived and personal Collections."
  {:model/Card        #{:database_id}
   :model/Collection  #{:archived :personal_owner_id}
   :model/Database    #{:is_audit :router_database_id}
   :model/Field       #{:dimensions}
   :model/FieldValues #{:hash_key}})

(deftest ^:parallel corpus-covers-every-key-test
  (let [exported (keys-by-model (read-files "import_export"))
        input    (keys-by-model (read-files "normalize/input"))]
    (doseq [model (distinct (mapcat #(tree-seq some? (comp vals serialization.spec/children) %)
                                    (disj (set serdes.models/exported-models) :model/Setting)))
            :let  [ks          (disj (set (serialization.entity/external-keys model)) :serdes/meta :serdes/resources)
                   no-values   (get keys-without-values model #{})
                   import-only (set (for [[k transform] (serialization.spec/transforms model)
                                          :when         (not (:export transform))]
                                      (:as transform k)))]]
      (testing (str model " -- add the missing keys with `regenerate!`")
        (is (= no-values (set/difference ks (get input model))))
        (when-not (models-not-exported model)
          (is (= (into (disj no-values :built_in_type) (get keys-not-exported model))
                 (set/difference ks import-only (get exported model)))))))))

(defn- write-files! [dir files]
  (let [root (io/file corpus-dir dir)]
    (run! #(io/delete-file % true) (reverse (file-seq root)))
    (doseq [[path text] files]
      (doto (io/file root path) io/make-parents (spit text)))))

(defn- write-findings! [results-by-file]
  (spit (io/file corpus-dir "lint/findings.edn")
        (str "{"
             (str/join "\n\n " (for [[file results] results-by-file]
                                 (str (pr-str file) "\n [" (str/join "\n  " (map pr-str results)) "]")))
             "}\n")))

(defn- write-corpus!
  "Writes the files of the corpus made of the files `imported`, `broken` and `input`, and returns the paths of those of
  `broken` that the lint reports nothing for, which it leaves out."
  [imported broken input]
  (let [valid      (round-trip! imported)
        by-file    (findings (merge valid broken))
        unreported (into (sorted-set)
                         (remove #(or (contains? by-file %) (not (str/ends-with? % ".yaml"))))
                         (keys broken))]
    (when (< (count valid) (count imported))
      (throw (ex-info "The import of the corpus failed, see the log" {:imported (count imported), :exported (count valid)})))
    (write-files! "import_export" valid)
    (write-files! "lint/files" (apply dissoc broken unreported))
    (write-findings! by-file)
    (write-files! "normalize/input" input)
    (write-files! "normalize/output" (normalized input))
    (write-files! "older/output" (round-trip-older! valid (read-files "older/input")))
    unreported))

(defn regenerate!
  "Writes the corpus again, after a change to a schema or to `metabase-enterprise.serialization.test-util.*`, and returns
  the paths of the malformed files that the lint accepts, for you to explain or fix. Takes about 15 minutes. Review the
  diff of the files: it is what the change does to exports, the lint and normalization."
  []
  (let [cases (entities/cases)]
    (write-corpus! (corpus/import-files cases) (corpus/lint-files cases) (corpus/normalize-files cases))))
