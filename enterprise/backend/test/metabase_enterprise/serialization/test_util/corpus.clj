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

(defn- file-path
  "The path of the file `n` of an entity of `model` in `folder`."
  [folder model n]
  (let [file-name (format "%s_%03d" (u/lower-case-en (name model)) n)]
    (case model
      :model/DataApp         (format "data_apps/%s_%s/data_app.yaml" folder file-name)
      :model/CustomVizPlugin (format "custom_viz_plugins/%s_%s/custom_viz_plugin.yaml" folder file-name)
      (format "collections/%s/%s.yaml" folder file-name))))

(defn- entity-files
  "The text of the file of each of `entities`, pairs of a model and an entity, and of its resources, by path."
  [folder entities]
  (into {}
        (map-indexed (fn [n [model entity]]
                       (let [path (file-path folder model n)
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
  (entity-files "generated" (entities/entities cases :importable? true)))

(defn- cycle-of
  "Two entities of `model` with the keys of `entity` that refer to each other, as `refer` adds a reference."
  [model entity refer]
  (for [[own other] [[1 2] [2 1]]]
    [model (-> (merge {:serdes/meta [{:model (name model)}]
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
  {"collections/unreadable/invalid_yaml.yaml"      "name: [text\n"
   "collections/unreadable/no_entity.yaml"         "text\n"
   "collections/unreadable/no_model.yaml"          "name: text\n"
   "collections/unreadable/unknown_model.yaml"     "name: text\nserdes/meta:\n- model: Unknown\n"
   "collections/unreadable/invalid_timestamp.yaml" "created_at: text\nname: text\nserdes/meta:\n- model: Card\n"
   "settings.yaml"                                 "site-name: [text\n"})

(defn lint-files
  "The files that the lint reports: those of the entities of `cases` with every place broken or referring to no entity,
  of the [[cycles]], and the [[unreadable-files]]."
  [cases]
  (let [entities  (parsed-by-model (concat (entities/entities cases) (entities/legacy-entities cases)))
        malformed (map-indexed (fn [n {:keys [model entity changes]}]
                                 [model (identified model "malformed" n (map :path changes) entity)])
                               (variations/malformed entities))
        keys-of   (into #{rules/database} (comp cat (map (comp second serialization/key-of))) (vals entities))
        dangling  (map-indexed (fn [n {:keys [model entity missing]}]
                                 [model (identified model "dangling" n (keep (fn [[_ [parent k]]] (when (= parent (name model)) [(keyword k)])) missing) entity)])
                               (variations/dangling entities (into #{} (filter #(or (vector? %) (= rules/database %) (= 21 (count (str %))))) keys-of)))]
    (merge unreadable-files
           (entity-files "cyclic" cycles)
           (entity-files "malformed" malformed)
           (entity-files "dangling" dangling))))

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
    (merge (entity-files "legacy" legacy)
           (entity-files "denormalized"
                         (map-indexed (fn [n {:keys [model entity changes]}]
                                        [model (identified model "denormalized" n (map :path changes) entity)])
                                      (variations/denormalized entities)))
           (entity-files "earlier"
                         (map-indexed (fn [n [model [entity]]]
                                        [model (earlier-form model (identified model "earlier" n [] entity))])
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
  {:model/Action            #{:type :model_id :query :http :implicit}
   :model/Card              #{:type :dashboard_id :document_id :source_card_id :dataset_query :parameters
                              :visualization_settings :result_metadata :archived :archived_directly}
   :model/Collection        #{:slug :is_remote_synced}
   :model/Dashboard         #{:archived :archived_directly}
   :model/Document          #{:archived :archived_directly}
   :model/FieldUserSettings #{:description :semantic_type :fk_target_field_id}
   :model/Table             #{:active :deactivated_at :archived_at :data_authority :data_source :field_order}
   :model/TableUserSettings #{:data_authority :data_source :data_source_set :data_layer :data_layer_set :description}})

(defn- rename-children
  "`entity`, an entity of `model`, with other entity ids for its children."
  [model entity]
  (let [ids (into [] (comp (mapcat #(get entity %)) (keep :entity_id)) (keys (serialization.spec/children model)))]
    (serialization/parse-entity-yaml
     (reduce (fn [text id] (str/replace text id (str "other" (subs id 5))))
             (serialization/yaml-content entity)
             ids))))

(defn swapped-files
  "`files` with each entity but the first of its model holding the values of the next one: an earlier version of the same
  entities, with other values, other children, and values where there are none."
  [files]
  (update-entities files
                   (fn [model [entity & entities]]
                     (let [fixed (-> (identity-keys model)
                                     (into [:name :slug :path :collection_id :parent_id])
                                     (into (fixed-keys model))
                                     (into (unswapped-keys model)))]
                       (cons entity
                             (map (fn [entity other] (merge (select-keys entity fixed) (apply dissoc (rename-children model other) fixed)))
                                  entities
                                  (concat (rest entities) (take 1 entities))))))))
