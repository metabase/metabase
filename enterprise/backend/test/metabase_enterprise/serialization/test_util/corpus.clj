(ns metabase-enterprise.serialization.test-util.corpus
  "The files of the SerDes test corpus under `test_resources/serialization`, made from the schemas of the exported
  models. `metabase-enterprise.serialization.corpus-test/regenerate!` writes them."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.serialization.test-util.entities :as entities]
   [metabase-enterprise.serialization.test-util.rules :as rules :refer [entity-id]]
   [metabase-enterprise.serialization.test-util.variations :as variations]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn- slug [x]
  (str/replace (u/->snake_case_en (str x)) #"[^a-z0-9]+" "_"))

(defn- file-path
  "The path of the file of the case `case-name` of `model`, where an export puts the files of the model."
  [model case-name]
  (let [file   (str (slug (name model)) "_" case-name)
        tables "databases/fixture_database/schemas/public/tables"
        orders (str tables "/orders")]
    (case model
      :model/ActionTest         (format "collections/main/action_referenced/%s.yaml" file)
      :model/CardTest           (format "collections/main/card_referenced/%s.yaml" file)
      :model/Channel            (format "channels/%s.yaml" file)
      :model/CustomVizPlugin    (format "custom_viz_plugins/%s/custom_viz_plugin.yaml" file)
      :model/DataApp            (format "data_apps/%s/data_app.yaml" file)
      :model/Database           (format "databases/%1$s/%1$s.yaml" file)
      :model/Dimension          (format "%s/fields/%s___dimension.yaml" orders case-name)
      :model/EmbeddingTheme     (format "embedding_themes/%s.yaml" file)
      :model/Field              (format "%s/fields/%s.yaml" orders file)
      :model/FieldUserSettings  (format "%s/fields/%s___fieldusersettings.yaml" orders case-name)
      :model/FieldValues        (format "%s/fields/%s___fieldvalues.yaml" orders case-name)
      :model/Glossary           (format "glossary/%s.yaml" file)
      :model/Measure            (format "%s/measures/%s.yaml" orders file)
      :model/MeasureTest        (format "%s/measures/measure_referenced/%s.yaml" orders file)
      :model/Metabot            (format "metabots/%s.yaml" file)
      :model/NativeQuerySnippet (format "collections/snippets/%s.yaml" file)
      :model/OsiAiContext       (format "osi_ai_context/%s.yaml" file)
      :model/PythonLibrary      (format "python_libraries/%s.py.yaml" file)
      :model/Segment            (format "%s/segments/%s.yaml" orders file)
      :model/SegmentTest        (format "%s/segments/segment_referenced/%s.yaml" orders file)
      :model/Table              (format "%1$s/%2$s/%2$s.yaml" tables file)
      :model/TableUserSettings  (format "%1$s/%2$s/%2$s___tableusersettings.yaml" tables case-name)
      :model/TestFixture        (format "data_test_fixtures/%s.yaml" file)
      :model/TestSuite          (format "test_suites/%s.yaml" file)
      :model/Transform          (format "collections/transforms/%s.yaml" file)
      :model/TransformJob       (format "transforms/transform_jobs/%s.yaml" file)
      :model/TransformTag       (format "transforms/transform_tags/%s.yaml" file)
      :model/TransformTest      (format "collections/transforms/transform_referenced/%s.yaml" file)
      (format "collections/main/%s.yaml" file))))

(defn- place-names
  "The names that tell where the `places` of an entity of `model` are: what most of them are in, then each of them. A
  place in an MBQL clause, like `starts-with/1`, has the name of the clause."
  [model places]
  (let [parents (remove #{(name model) "item"} (map first places))]
    (->> (concat (map key (sort-by (comp - val) (frequencies parents)))
                 (map peek places)
                 (map #(str/join "_" %) places))
         (map #(slug (str/replace % #"/\d+" "")))
         (filter #(re-matches #"[a-z].*" %)))))

(defn- name-cases
  "`[model case-name entity]` for each `[model case-name entity places]` of `cases`, where the names of a model that are
  the same tell the `places` that the case is about."
  [cases]
  (let [counts (frequencies (map (partial take 2) cases))]
    (first
     (reduce (fn [[named used] [model case-name entity places]]
               (let [unique (if (= 1 (counts [model case-name]))
                              case-name
                              (or (first (remove #(used [model %])
                                                 (map #(str case-name "_in_" %) (place-names model places))))
                                  (throw (ex-info "No name for the case" {:model model :case case-name :places places}))))]
                 [(conj named [model unique entity]) (conj used [model unique])]))
             [[] #{}]
             cases))))

(defn- entity-files
  "The text of the file of each of `entities`, the model, the name of the case and the entity, and of its resources, by
  path."
  [entities]
  (into {}
        (mapcat (fn [[model case-name entity]]
                  (let [path (file-path model case-name)
                        dir  (subs path 0 (inc (str/last-index-of path "/")))]
                    (into {path (serialization/yaml-content (dissoc entity :serdes/resources))}
                          (update-keys (:serdes/resources entity) (partial str dir))))))
        entities))

(defn- parsed-by-model
  "The entities of `entities`, pairs of a model and an entity, by model, as their files read."
  [entities]
  (reduce (fn [by-model [model entity]]
            (update by-model model (fnil conj []) (serialization/parse-entity-yaml (serialization/entity-yaml entity))))
          (array-map)
          entities))

(defn- identified
  "`entity`, an entity of `model`, as the number `n` of `kind`, so that no other file has its key, but the identity
  columns that the `changed` paths are in."
  [model kind n changed entity]
  (let [changed   (into #{} (map first) changed)
        upper     (str (u/upper-case-en kind) "_" n)
        identity* {:entity_id       (entity-id kind n)
                   :identifier      (str kind "-" n)
                   :name            (if (#{:model/Table :model/Field} model) upper (str (u/capitalize-en kind) " " n))
                   :table_id        (when (= model :model/TableUserSettings) [rules/database "PUBLIC" upper])
                   :field_id        (conj rules/table upper)
                   :entity_local_id (if (= "table" (:entity_type entity)) [rules/database "PUBLIC" upper] (entity-id kind n))}]
    (reduce (fn [entity k]
              (let [value (get identity* k)]
                (cond-> entity
                  (and value (contains? entity k) (not (changed k))) (assoc k value))))
            entity
            (serialization.spec/identity-columns model))))

(defn import-files
  "The files of the entities of `cases` that an import takes as they are."
  [cases]
  (entity-files (map-indexed (fn [n [model entity]] [model (str "case_" n) entity])
                             (entities/entities cases :importable? true))))

(defn- cycle-of
  "Two entities of `model` with the keys of `entity` that refer to each other, as `refer` adds a reference."
  [model entity refer]
  (for [[case-name own other] [["first_of_cycle" 1 2] ["second_of_cycle" 2 1]]]
    [model case-name
     (-> (merge {:serdes/meta [{:model (name model)}]
                 :entity_id   (entity-id (str "cycle" (u/lower-case-en (subs (name model) 0 4))) own)
                 :name        (str "Cycle " own)}
                entity)
         (refer (entity-id (str "cycle" (u/lower-case-en (subs (name model) 0 4))) other)))]))

(def ^:private cycles
  "Entities of each model whose entities can refer to each other that do so in a cycle."
  (let [user       {:creator_id "user@example.com"}
        definition (fn [k clause]
                     (fn [entity id]
                       (assoc entity :definition {:database rules/database
                                                  :lib/type "mbql/query"
                                                  :stages   [{:lib/type     "mbql.stage/mbql"
                                                              :source-table rules/table
                                                              k             [[clause {} id]]}]})))]
    (concat (cycle-of :model/Collection {} (fn [entity id] (assoc entity :slug "cycle" :parent_id id)))
            (cycle-of :model/Card (assoc user :display "table" :visualization_settings {})
                      (fn [entity id]
                        (assoc entity :dataset_query {:database rules/database
                                                      :lib/type "mbql/query"
                                                      :stages   [{:lib/type "mbql.stage/mbql", :source-card id}]})))
            (cycle-of :model/Segment (assoc user :table_id rules/table) (definition :filters "segment"))
            (cycle-of :model/Measure (assoc user :table_id rules/table) (definition :aggregation "measure"))
            (cycle-of :model/NativeQuerySnippet user
                      (fn [entity id]
                        (assoc entity
                               :content       "{{snippet: other}}"
                               :template_tags {"snippet: other" {:id           "00000000-0000-4000-8000-000000000001"
                                                                 :name         "snippet: other"
                                                                 :display-name "Other"
                                                                 :type         "snippet"
                                                                 :snippet-name "other"
                                                                 :snippet-id   id}}))))))

(def ^:private unreadable-files
  "Files that do not read as an entity."
  {"collections/main/invalid_yaml.yaml"      "name: [text\n"
   "collections/main/no_entity.yaml"         "text\n"
   "collections/main/no_model.yaml"          "name: text\n"
   "collections/main/unknown_model.yaml"     "name: text\nserdes/meta:\n- model: Unknown\n"
   "collections/main/invalid_timestamp.yaml" "created_at: text\nname: text\nserdes/meta:\n- model: Card\n"
   "settings.yaml"                                 "site-name: [text\n"})

(defn- mistake-name
  "The name of a file with `changes`: what is wrong with it when that is one thing."
  [changes]
  (let [kinds {:type "wrong", :missing "missing", :unknown "unknown_key_in"}]
    (if-let [[{[[parent k] kind] :id}] (when-not (next changes) changes)]
      (slug (str (kinds kind) "_" (if (= k "item") (str parent "_" k) k)))
      (if-let [[kind] (when (apply = (map (comp peek :id) changes)) (map (comp peek :id) changes))]
        ({:type "wrong_values", :missing "missing_keys", :unknown "unknown_keys"} kind)
        "bad_properties"))))

(defn lint-files
  "The files that the lint reports: those of the entities of `cases` with every place broken or referring to no entity,
  of the [[cycles]], and the [[unreadable-files]]."
  [cases]
  (let [entities  (parsed-by-model (concat (entities/entities cases) (entities/legacy-entities cases)))
        malformed (map-indexed (fn [n {:keys [model entity changes]}]
                                 [model
                                  (mistake-name changes)
                                  (identified model "malformed" n (map :path changes) entity)
                                  (map (comp first :id) changes)])
                               (variations/malformed entities))
        keys-of   (into #{rules/database} (comp cat (map (comp second serialization/key-of))) (vals entities))
        dangling  (map-indexed (fn [n {:keys [model entity missing]}]
                                 [model
                                  "missing_references"
                                  (identified model "dangling" n (keep (fn [[_ [parent k]]] (when (= parent (name model)) [(keyword k)])) missing) entity)
                                  (vals missing)])
                               (variations/dangling entities (into #{} (filter #(or (vector? %) (= rules/database %) (= 21 (count (str %))))) keys-of)))]
    (merge unreadable-files
           (entity-files cycles)
           (entity-files (name-cases malformed))
           (entity-files (name-cases dangling)))))

(defn- full-path
  "The `:serdes/meta` that an export up to release 64 gave `entity`, an entity of `model`: the path of entities around
  it, each with its id."
  [model {:keys [table_id field_id] :as entity}]
  (let [field-path (fn [[database schema table & fields]]
                     (concat [{:model "Database" :id database}]
                             (when schema [{:model "Schema" :id schema}])
                             [{:model "Table" :id table}]
                             (for [field fields] {:model "Field" :id field})))
        self       (fn [id] [{:model (name model) :id id}])]
    (vec (case model
           :model/Database                              (self (:name entity))
           :model/Table                                 (field-path [(:db_id entity) (:schema entity) (:name entity)])
           :model/Field                                 (field-path (conj (or (:parent_id entity) table_id) (:name entity)))
           (:model/FieldValues :model/Dimension)        (concat (field-path field_id) (self "0"))
           :model/FieldUserSettings                     (concat (field-path field_id) (self "0"))
           :model/TableUserSettings                     (concat (field-path table_id) (self "0"))
           [{:model (name model) :id (:entity_id entity (:name entity)) :label "text"}]))))

(defn- earlier-form
  "`entity`, an entity of `model`, as releases that wrote every value and full paths exported it."
  [model entity]
  (let [entity (assoc (merge (serialization.spec/defaults model) entity) :serdes/meta (full-path model entity))]
    (case model
      (:model/FieldValues :model/Dimension :model/FieldUserSettings) (dissoc entity :field_id)
      :model/TableUserSettings                                       (dissoc entity :table_id)
      entity)))

(defn normalize-files
  "The files that normalization changes: those of the entities of `cases` with nils and unknown keys in every place that
  takes them, of legacy queries, and of one entity of each model in its [[earlier-form]]."
  [cases]
  (let [legacy   (entities/legacy-entities cases)
        entities (parsed-by-model (concat (entities/entities cases) legacy))]
    (merge (entity-files (map (fn [[model entity] case-name] [model case-name entity])
                              legacy
                              ["mbql_query" "native_query" "deprecated_clauses"]))
           (entity-files (name-cases
                          (map-indexed (fn [n {:keys [model entity changes]}]
                                         [model "nils_and_unknown_keys"
                                          (identified model "denormalized" n (map :path changes) entity)
                                          (map (comp first :id) changes)])
                                       (variations/denormalized entities))))
           (entity-files (map-indexed (fn [n [model [entity]]]
                                        [model "full_path" (earlier-form model (identified model "earlier" n [] entity))])
                                      entities)))))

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

(def ^:private fixed-keys
  "The optional keys that an import needs, or whose value it cannot change later."
  {:model/Channel    #{:active}
   :model/Collection #{:namespace :type :parent_id}
   :model/DataApp    #{:collection :version}
   :model/Database   #{:engine}
   :model/Dimension  #{:human_readable_field_id}})

(defn minimal-files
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

(defn swapped-files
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
