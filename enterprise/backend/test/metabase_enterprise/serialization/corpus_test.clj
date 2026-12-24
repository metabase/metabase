(ns metabase-enterprise.serialization.corpus-test
  "Tests of the SerDes endpoints over the files of `test_resources/serialization`:

  - `import_export/input`, an export with every model and every value its schema takes. Importing it into an empty app DB
    and exporting that gives the same files.
  - `lint/input`, files with every mistake that the lint reports, next to those of `import_export`, and
    `lint/findings.edn`, what it reports.
  - `normalize/input`, files in every form that normalization changes, and `normalize/output`, the normalized ones.
  - `refused/input`, files that the import refuses with other checks than those of the lint, and `refused/errors.edn`,
    what it logs about them.
  - `older/input`, files in formats that only older releases export, and `older/output`, what an export
    adds after importing them next to those of `import_export`."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.lib-be.json-schema :as json-schema]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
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
  (slurp (io/input-stream (ts/post-archive 200 (str "import?reindex=false" params) files))))

(defn- export-files
  "The files of an export of everything that an export can take, without its log."
  []
  (dissoc (ts/unpacked (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                             :all_collections true :data_model true :field_values true :settings true))
          "export.log"))

(defn- round-trip!
  "The files of the export of an empty app DB that `files` were imported into."
  [files]
  (do-in-empty-app-db
   (import-files! files)
   (export-files)))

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
   (->> (:results (ts/post-archive 200 "lint" files))
        (map (fn [{:keys [rule_id] :as result}]
               (cond-> (into (sorted-map) result)
                 (= "schema-error" rule_id) schema-finding)))
        (group-by :file)
        (into (sorted-map) (map (fn [[file results]] [file (mapv #(dissoc % :file) results)]))))))

(defn- normalized [files]
  (do-with-features (ts/unpacked (ts/post-archive 200 "normalize" files))))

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

(defn- read-edn [file]
  (edn/read-string (slurp (io/file corpus-dir file))))

(deftest import-export-corpus-test
  (testing "importing the corpus into an empty app DB and exporting it gives the same files"
    (let [files (read-files "import_export/input")]
      (check-files files (round-trip! files)))))

(defn- identity-keys
  "The keys of the identity of the entities of `model`, with those that no version of an entity can do without."
  [model]
  (let [transforms (serialization.spec/transforms model)]
    (into #{:serdes/meta :serdes/resources :entity_id}
          (map #(get-in transforms [% :as] %))
          (serialization.spec/identity-columns model))))

(defn- update-entities
  "`files` with each entity that `f`, a function of a model and all its entities, returns in place of theirs."
  [files f]
  (let [entities (for [[path text] files
                       :when       (serialization/entity-file-path? path)
                       :let        [entity (serialization/parse-entity-yaml text)]]
                   [path (serialization.entity/model-of entity) entity])]
    (into files
          (mapcat (fn [[model entities]]
                    (map (fn [[path] entity] [path (serialization/yaml-content entity)])
                         entities
                         (f model (mapv peek entities)))))
          (group-by second entities))))

(defn- fixed-keys
  "The optional keys of an entity of `model` that an import needs, or whose value it cannot change later: the creator,
  which an import never changes, and those of a few models."
  [model]
  (into #{:creator_id} (get {:model/Channel    #{:active}
                             :model/Collection #{:namespace :type :parent_id}
                             :model/DataApp    #{:collection :version}
                             :model/Database   #{:engine}
                             :model/Dimension  #{:human_readable_field_id}}
                            model)))

(defn- minimal-files
  "`files` with only the keys that the schemas of their entities require."
  [files]
  (letfn [(missing-keys [model entity]
            (try
              (serialization.entity/check-entity model entity)
              nil
              (catch Exception e
                (keys (:error (ex-data e))))))
          (minimal [model entity]
            (loop [ks (into (identity-keys model) (fixed-keys model))]
              (let [smaller (select-keys entity ks)
                    missing (remove ks (missing-keys model smaller))]
                (if (seq missing)
                  (recur (into ks missing))
                  smaller))))]
    (update-entities files (fn [model entities] (map #(minimal model %) entities)))))

(def ^:private unswapped-keys
  "The keys that [[swapped-files]] leaves alone besides [[fixed-keys]]: names, the places of entities, references that
  would make a cycle, and columns that a model sets from others."
  {:model/Action            #{:type :model_id :query :http :implicit :archived :archived_directly}
   :model/Card              #{:type :dashboard_id :document_id :source_card_id :dataset_query :parameters
                              :visualization_settings :result_metadata :archived :archived_directly}
   :model/Collection        #{:slug :is_remote_synced :archived :archived_directly}
   :model/Dashboard         #{:archived :archived_directly}
   :model/Dimension         #{:type}
   :model/Document          #{:archived :archived_directly}
   :model/FieldUserSettings #{:description :semantic_type :fk_target_field_id}
   :model/Table             #{:active :deactivated_at :archived_at :data_authority :data_source :field_order}
   :model/TableUserSettings #{:data_authority :data_source :data_source_set :data_layer :data_layer_set :description
                              :is_published}})

(defn- rename-children
  "`entity`, an entity of `model`, with other entity ids for its children."
  [model entity]
  (let [ids (into [] (comp (mapcat #(get entity %)) (keep :entity_id)) (keys (serialization.spec/children model)))]
    (serialization/parse-entity-yaml
     (reduce (fn [text id] (str/replace text id (str "other" (subs id 5))))
             (serialization/yaml-content entity)
             ids))))

(defn- swapped-files
  "`files` with each entity that holds the values of the next one of its model: an earlier version of the same entities,
  with other values, other children, and values where there are none. Those that others refer to stay as they are."
  [files]
  (letfn [(referenced? [{entity-name :name}]
            (str/ends-with? (str entity-name) "referenced"))
          (swapped [model entity other]
            (let [fixed (-> (identity-keys model)
                            (into [:name :slug :path :collection_id :parent_id :public_uuid])
                            (into (fixed-keys model))
                            (into (unswapped-keys model)))]
              (merge (select-keys entity fixed) (apply dissoc (rename-children model other) fixed))))]
    (update-entities files
                     (fn [model entities]
                       (map (fn [entity other] (if (referenced? entity) entity (swapped model entity other)))
                            entities
                            (concat (rest entities) (take 1 entities)))))))

(deftest import-over-other-files-test
  (let [files (read-files "import_export/input")]
    (doseq [[message earlier] {"files with only the keys that the schemas require" (minimal-files files)
                               "files with the values of other entities"           (swapped-files files)}]
      (testing (str "importing the corpus over " message " gives the same files")
        (check-files files (do-in-empty-app-db
                            (import-files! earlier)
                            (import-files! files)
                            (export-files)))))))

(defn- insert-named!
  "Inserts a Database, a Table and a Channel with each of `names`, all described by their name."
  [names]
  (let [db-ids (mapv #(t2/insert-returning-pk! :model/Database {:name % :description (pr-str %) :engine :postgres :details {}})
                     names)]
    (doseq [entity-name names]
      (t2/insert! :model/Table {:name entity-name :description (pr-str entity-name) :db_id (first db-ids) :active true})
      (t2/insert! :model/Channel {:name        entity-name
                                  :description (pr-str entity-name)
                                  :type        :channel/http
                                  :details     {:url "https://example.com" :method "post" :auth-method "none"}}))))

(deftest names-with-surrounding-whitespace-test
  (testing "names that hold or differ only by surrounding whitespace import as they were exported"
    (doseq [names [["orders "] ["orders" "orders " " orders"]]]
      (testing (pr-str names)
        (let [files (do-in-empty-app-db (insert-named! names) (export-files))]
          (do-in-empty-app-db
           (doseq [message ["into an empty app DB" "over the same entities"]]
             (testing message
               (import-files! files)
               (doseq [model [:model/Database :model/Table :model/Channel]]
                 (testing model
                   (is (= (set (map (juxt identity pr-str) names))
                          (t2/select-fn-set (juxt :name :description) model)))
                   (is (= (count names) (t2/count model)))))
               (check-files files (export-files))))))))))

(deftest import-with-broken-files-test
  (testing "an import with `continue_on_error` leaves out the files that it refuses, and takes the rest"
    (let [files   (read-files "import_export/input")
          errors  (read-edn "refused/errors.edn")
          broken  (into {}
                        (remove (fn [[path]]
                                  (or (str/includes? path "_of_cycle.yaml")
                                      (str/includes? path "___dimension.yaml"))))
                        (read-files "lint/input"))
          refused (read-files "refused/input")]
      (is (= (set (keys errors)) (set (keys refused))))
      (do-in-empty-app-db
       (let [log (import-files! (merge files refused) "&continue_on_error=true")]
         (doseq [[path error] errors]
           (testing path
             (is (str/includes? log error)))))
       (check-files files (export-files))
       (testing "those that the lint reports too"
         (import-files! (merge files broken) "&continue_on_error=true")
         (is (= #{} (set/difference (set (vals files)) (set (vals (export-files))))))))))
  (testing "an import without it takes nothing"
    (do-in-empty-app-db
     (let [before (export-files)]
       (ts/post-archive 500 "import?reindex=false" (merge (read-files "import_export/input") (read-files "refused/input")))
       (is (= before (export-files)))))))

(deftest lint-corpus-test
  (let [valid (read-files "import_export/input")]
    (testing "an export has no findings"
      (is (= {} (findings valid))))
    (testing "every mistake is reported"
      (let [expected (read-edn "lint/findings.edn")
            actual   (findings (merge valid (read-files "lint/input")))]
        (is (= (set (keys expected)) (set (keys actual))))
        (doseq [[file results] expected]
          (testing file
            (is (= results (get actual file)))))))))

(defn- normalized-input
  "The normalized files of `normalize/input`, with `generated_00000000000` for the ids that their inputs lack."
  []
  (let [input (read-files "normalize/input")]
    (into (sorted-map)
          (map (fn [[path text]]
                 [path (str/replace text #"(?m)(?<=id: )[^\s@]+$"
                                    #(if (str/includes? (get input path "") %) % "generated_00000000000"))]))
          (normalized input))))

(defn- drop-empty-children
  "`entity`, an entity of `model`, and its nested children without the keys of children that hold an empty list."
  [model entity]
  (reduce-kv (fn [entity k child-model]
               (if (seq (get entity k))
                 (update entity k (partial mapv #(drop-empty-children child-model %)))
                 (dissoc entity k)))
             entity
             (serialization.spec/children model)))

(deftest normalize-corpus-test
  (let [output (read-files "normalize/output")]
    (testing "every form of a file is normalized to the one that an export writes"
      (check-files output (normalized-input)))
    (testing "normalized files stay as they are"
      (check-files output (normalized output))
      (let [exported (read-files "import_export/input")]
        (check-files exported (normalized exported))
        (testing "and get back the empty lists of children that they lack"
          (let [smaller (update-entities exported (fn [model entities] (map #(drop-empty-children model %) entities)))]
            (is (not= exported smaller))
            (check-files exported (normalized smaller))))))))

(defn- entities-by-key
  "The entities in `files` by their `[model ref]` key."
  [files]
  (into {}
        (comp (filter (comp serialization/entity-file-path? key))
              (map (comp serialization/parse-entity-yaml val))
              (map (juxt serialization.entity/key-of identity)))
        files))

(deftest normalize-fills-in-defaults-test
  (testing "normalization fills in every default of an import that a file determines"
    (let [minimal  (minimal-files (read-files "import_export/input"))
          imported (entities-by-key (round-trip! minimal))]
      (doseq [[[model :as k] entity] (entities-by-key (normalized minimal))
              ;; user settings without a value are not exported
              :when                  (not (#{:model/FieldUserSettings :model/TableUserSettings} model))]
        (testing k
          ;; the app DB has the built-in jobs with their tags already
          (is (= (dissoc (get imported k) :job_tags)
                 (dissoc entity :job_tags))))))))

(deftest older-corpus-test
  (let [valid  (read-files "import_export/input")
        older  (read-files "older/input")
        output (read-files "older/output")]
    (testing "files of older releases have no findings"
      (is (= {} (findings (merge valid older)))))
    (testing "files of older releases are imported, and exported in the current format"
      (check-files output (round-trip-older! valid older)))
    (testing "files of older releases import the same once normalized"
      (check-files output (round-trip-older! valid (normalized older))))
    (testing "a Database file with connection details is imported without their low-level keys"
      (is (=? {:details                     {:host "localhost" :port 5432 :dbname "older" :let-user-control-scheduling true}
               :metadata_sync_schedule      "0 10 * * * ? *"
               :cache_field_values_schedule "0 0 16 * * ? *"}
              (do-in-empty-app-db
               (import-files! (merge valid older))
               (some #(when (= "Older Database" (:name %))
                        (update % :details select-keys [:host :port :dbname :let-user-control-scheduling :subname :classname
                                                        :connection-uri :INIT]))
                     (:data (mt/user-http-request :crowberto :get 200 "database")))))))))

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
                             (for [[path text] (read-files "import_export/input")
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
  "The keys that no file of the corpus holds, since only built-in rows do or an import sets them."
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
  (let [exported (keys-by-model (read-files "import_export/input"))
        input    (keys-by-model (read-files "normalize/input"))]
    (doseq [model (distinct (mapcat #(tree-seq some? (comp vals serialization.spec/children) %)
                                    (disj (set serdes.models/exported-models) :model/Setting)))
            :let  [ks          (disj (set (serialization.entity/external-keys model)) :serdes/meta :serdes/resources)
                   no-values   (get keys-without-values model #{})
                   import-only (set (for [[k transform] (serialization.spec/transforms model)
                                          :when         (not (:export transform))]
                                      (:as transform k)))]]
      (testing (str model " -- add the missing keys to files of `import_export/input` and `normalize/input`")
        (is (= no-values (set/difference ks (get input model))))
        (when-not (models-not-exported model)
          (is (= (into (disj no-values :built_in_type) (get keys-not-exported model))
                 (set/difference ks import-only (get exported model)))))))))
