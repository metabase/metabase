(ns metabase-enterprise.serialization.corpus-test
  "Tests of the SerDes endpoints over the files of `test_resources/serialization`:

  - `import_export`, an export with every model and every value its schema takes. Importing it into an empty app DB and
    exporting that gives the same files.
  - `lint/files`, files with every mistake that the lint reports, next to those of `import_export`, and
    `lint/findings.edn`, what it reports.
  - `normalize/input`, files in every form that normalization changes, and `normalize/output`, the normalized ones.
  - `export.edn`, the files of `import_export` that an export with each of its parameters takes, or its error.
  - `refused/files`, files that the import refuses with other checks than those of the lint, and `refused/errors.edn`,
    what it logs about them.
  - `older/input`, files in formats that only older releases export, written by hand, and `older/output`, what an export
    adds after importing them next to those of `import_export`.

  [[regenerate!]] makes all but `older/input` and `refused` again from the schemas of the models."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util.corpus :as corpus]
   [metabase-enterprise.serialization.test-util.entities :as entities]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.lib-be.json-schema :as json-schema]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.compress :as u.compress]
   [metabase.util.json :as json])
  (:import
   (com.github.erosb.jsonsKema FormatValidationPolicy JsonParser SchemaLoader Validator ValidatorConfig)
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

(defn- post-bytes
  "The response to the bytes `archive` that `user` sends to the SerDes `endpoint`."
  [user status endpoint archive]
  (mt/user-http-request user :post status (str "ee/serialization/" endpoint)
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file archive}))

(defn- post-archive
  "The response to `files` sent to the SerDes `endpoint` as an archive."
  [status endpoint files]
  (post-bytes :crowberto status endpoint
              (u.compress/tgz-bytes
               (into {} (map (fn [[path text]] [(str "corpus/" path) (.getBytes ^String text "UTF-8")])) files))))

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

(defmacro ^:private do-in-empty-app-db
  "Evaluates `body` in an empty app DB, with the features that every exported model needs."
  [& body]
  `(do-with-features
    (search.tu/with-index-disabled
      (mt/with-empty-h2-app-db!
        ~@body))))

(defn- import-files!
  "The log of the import of `files`, which leaves out those that fail with `params`."
  [files & [params]]
  (slurp (io/input-stream (post-archive 200 (str "import?reindex=false" params) files))))

(defn- export-files
  "The files of an export with `params`."
  [params]
  (unpacked (apply mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                   (mapcat identity (merge {:field_values true} params)))))

(defn- round-trip!
  "The files of the export of an empty app DB that `files` were imported into."
  [files]
  (do-in-empty-app-db
   (import-files! files)
   (export-files {})))

(defn- error-counts
  "How often each error of `detail`, the parsed detail of a schema error, occurs, by its message after the keys that lead
  to it, without the positions in lists."
  [detail]
  (letfn [(messages [path x]
            (cond
              (map? x)        (mapcat (fn [[k v]] (messages (conj path k) v)) x)
              (sequential? x) (mapcat #(messages path %) x)
              (some? x)       [(str (str/join "." path) ": " x)]))]
    (into (sorted-map) (frequencies (messages [] detail)))))

(defn- schema-finding
  "`result`, the lint result of a schema error, with the [[error-counts]] of its detail, which its message repeats."
  [result]
  (-> result
      (update :detail (comp error-counts json/decode))
      (update :message #(first (str/split % #": " 2)))))

(defn- findings
  "What the lint reports for `files`, by the path of the file."
  [files]
  (do-with-features
   (->> (:results (post-archive 200 "lint" files))
        (map (fn [{:keys [rule_id] :as result}]
               (cond-> (into (sorted-map) result)
                 (= "schema-error" rule_id) schema-finding)))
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

(defn- export-results
  "For each of `params`, the parameters of an export, the paths of the files it takes, or the message of its error."
  [params]
  (into {}
        (for [params params]
          [params (let [response (apply mt/user-http-request-full-response :crowberto :post "ee/serialization/export" {}
                                        (mapcat identity (merge {:settings false} params)))]
                    (if (= 200 (:status response))
                      (into (sorted-set) (keys (unpacked (:body response))))
                      (let [body (:body response)]
                        (or (:errors body) (:message body) body))))])))

(defn- read-edn [file]
  (edn/read-string (slurp (io/file corpus-dir file))))

(deftest import-export-corpus-test
  (let [files (read-files "import_export")]
    (do-in-empty-app-db
     (import-files! files)
     (testing "importing the corpus into an empty app DB and exporting it gives the same files"
       (check-files files (export-files {})))
     (testing "an export takes the files that its parameters select, as a full export writes them"
       (let [expected (read-edn "export.edn")]
         (doseq [[params result] (export-results (keys expected))]
           (testing params
             (is (= (get expected params) result)))))
       (let [params {:collection "library_0000000000000"}]
         (is (= {} (into {} (remove (set files)) (export-files params)))))))))

(deftest import-over-other-files-test
  (let [files (read-files "import_export")]
    (doseq [[message earlier] {"files with only the keys that the schemas require" (corpus/minimal-files files)
                               "files with the values of other entities"           (corpus/swapped-files files)}]
      (testing (str "importing the corpus over " message " gives the same files")
        (check-files files (do-in-empty-app-db
                            (import-files! earlier)
                            (import-files! files)
                            (export-files {})))))))

(deftest import-with-broken-files-test
  (testing "an import with `continue_on_error` leaves out the files that it refuses, and takes the rest"
    (let [files   (read-files "import_export")
          errors  (read-edn "refused/errors.edn")
          broken  (into {}
                        (remove (fn [[path]]
                                  (or (str/includes? path "/cyclic/")
                                      (str/includes? path "/dimension_"))))
                        (read-files "lint/files"))
          refused (read-files "refused/files")]
      (is (= (set (keys errors)) (set (keys refused))))
      (do-in-empty-app-db
       (let [log (import-files! (merge files refused) "&continue_on_error=true")]
         (doseq [[path error] errors]
           (testing path
             (is (str/includes? log error)))))
       (check-files files (export-files {}))
       (testing "those that the lint reports too"
         (import-files! (merge files broken) "&continue_on_error=true")
         (is (= #{} (set/difference (set (vals files)) (set (vals (export-files {}))))))))))
  (testing "an import without it takes nothing"
    (do-in-empty-app-db
     (let [before (export-files {})]
       (post-archive 500 "import?reindex=false" (merge (read-files "import_export") (read-files "refused/files")))
       (is (= before (export-files {})))))))

(deftest refused-requests-test
  (let [endpoints ["export" "import" "lint" "normalize"]]
    (testing "only an admin can use the endpoints"
      (do-with-features
       (doseq [endpoint endpoints]
         (is (= "You don't have permissions to do that."
                (post-bytes :rasta 403 endpoint (byte-array 0)))))))
    (testing "the endpoints need the feature"
      (mt/with-premium-features #{}
        (doseq [endpoint endpoints]
          (post-bytes :crowberto 402 endpoint (byte-array 0)))))
    (testing "a file that is not an archive is refused"
      (do-with-features
       (doseq [endpoint (rest endpoints)]
         (post-bytes :crowberto 422 endpoint (.getBytes "text" "UTF-8")))))))

(deftest lint-corpus-test
  (let [valid (read-files "import_export")]
    (testing "an export has no findings"
      (is (= {} (findings valid))))
    (testing "every mistake is reported"
      (let [expected (read-edn "lint/findings.edn")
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
  ;; Blank env vars: the older settings file sets `site-name`, and the test reads `site-url`.
  (mt/with-temp-env-var-value! [mb-site-name "" mb-site-url ""]
    (let [valid  (read-files "import_export")
          older  (read-files "older/input")
          output (read-files "older/output")]
      (testing "files of older releases have no findings"
        (is (= {} (findings (merge valid older)))))
      (testing "files of older releases are imported, and exported in the current format"
        (check-files output (round-trip-older! valid older)))
      (testing "files of older releases import the same once normalized"
        (check-files output (round-trip-older! valid (normalized older))))
      (testing "settings this release retired are skipped, even one whose name normalizes to a live setting"
        (is (= {:site-name "Older Site", :site-url nil}
               (do-in-empty-app-db
                (import-files! (merge valid older))
                {:site-name (setting/get :site-name)
                 :site-url  (setting/get :site-url)}))))
      (testing "an import that turned on the removed Agent API says what replaces it"
        (is (=? [{:level   :warn
                  :message #"Skipping Setting deprecated-agent-api-enabled\?: .*Use the MCP server instead\."}]
                (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization.v2.load :warn]]
                  (do-in-empty-app-db (import-files! (merge valid older)))
                  (filter #(re-find #"Agent API" (:message %)) (messages))))))
      (testing "a Database file with connection details is imported without their low-level keys"
        (is (=? {:details                     {:host                        "localhost"
                                               :port                        5432
                                               :dbname                      "older"
                                               :let-user-control-scheduling true}
                 :metadata_sync_schedule      "0 10 * * * ? *"
                 :cache_field_values_schedule "0 0 16 * * ? *"}
                (do-in-empty-app-db
                 (import-files! (merge valid older))
                 (some #(when (= "Older Database" (:name %))
                          (update % :details select-keys [:host :port :dbname :let-user-control-scheduling :subname
                                                          :classname :connection-uri :INIT]))
                       (:data (mt/user-http-request :crowberto :get 200 "database"))))))))))

(defn- json-schema-validator
  "A function of an entity that returns the error of `json-schema` for it, or nil."
  [json-schema]
  (let [validator (Validator/create (.load (SchemaLoader. ^String (json/encode json-schema)))
                                    (ValidatorConfig. FormatValidationPolicy/ALWAYS))]
    (fn [entity]
      (some-> (.validate validator (.parse (JsonParser. ^String (json/encode entity)))) str))))

(deftest ^:parallel json-schema-corpus-test
  (testing "the JSON Schema of each model accepts its exported files, and no undeclared key"
    (let [entities (group-by serialization.entity/model-of
                             (for [[path text] (read-files "import_export")
                                   :when       (serialization/entity-file-path? path)]
                               (serialization/parse-entity-yaml text)))]
      (doseq [[model entities] entities
              :let             [error-of (json-schema-validator (json-schema/make-schema (serialization.spec/schema model)))]]
        (testing model
          (doseq [entity entities]
            (is (nil? (error-of entity))))
          (is (some? (error-of (assoc (first entities) :undeclared 1)))))))))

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

(defn- write-results! [results]
  (spit (io/file corpus-dir "export.edn")
        (str "{"
             (str/join "\n\n " (for [[params result] (sort-by (comp pr-str key) results)]
                                 (str (pr-str params) "\n "
                                      (if (set? result)
                                        (str "#{" (str/join "\n   " (map pr-str result)) "}")
                                        (pr-str result)))))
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
    ;; Blank, as in [[older-corpus-test]]: the older settings file sets `site-name`.
    (mt/with-temp-env-var-value! [mb-site-name ""]
      (write-files! "older/output" (round-trip-older! valid (read-files "older/input"))))
    (write-results! (do-in-empty-app-db
                     (import-files! valid)
                     (export-results (keys (read-edn "export.edn")))))
    unreported))

(defn regenerate!
  "Writes the corpus again, after a change to a schema or to `metabase-enterprise.serialization.test-util.*`, and returns
  the paths of the malformed files that the lint accepts, for you to explain or fix. Takes about 15 minutes. Review the
  diff of the files: it is what the change does to exports, the lint and normalization."
  []
  (let [cases (entities/cases)]
    (write-corpus! (corpus/import-files cases) (corpus/lint-files cases) (corpus/normalize-files cases))))
