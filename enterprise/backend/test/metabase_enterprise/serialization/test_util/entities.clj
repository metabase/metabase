(ns metabase-enterprise.serialization.test-util.entities
  "The entities of every exported model that cover its schema, with the identities and the references that make them one
  export: each is in exactly the form an export writes, so that importing and exporting them changes nothing."
  (:require
   [clojure.walk :as walk]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util.covering :as covering]
   [metabase-enterprise.serialization.test-util.rules :as rules :refer [entity-id]]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.aggregation :as lib.schema.aggregation]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private entity-schemas
  "The name of the schema of each entity, nested ones included."
  (delay (letfn [(schemas [model]
                   (cons (mc/form (serialization.spec/schema model)) (mapcat schemas (vals (serialization.spec/children model)))))]
           (into [] (mapcat schemas) serdes.models/exported-models))))

(defn- context [cache]
  (covering/context (assoc rules/options :cache cache :rules (merge rules/rules (rules/column-rules @entity-schemas)))))

(defn- cases-of
  "The cases of the schema `k`, as [[cases]] makes them."
  [cache schema]
  (covering/cases (context cache) schema))

(defn- legacy-queries
  "`queries`, the cases of a legacy query, with those of `aggregations` that refer to no other, and each of `filters`
  that can be one of several, in the first that has a filter."
  [queries filters aggregations]
  (let [valid?  (rules/validator (mc/schema [:schema {:registry lib-be.schema/external-registry} :metabase.legacy-mbql.schema/Filter]))
        filters (filter #(valid? ["and" % ["not-null" ["expression" "text"]]]) filters)
        i       (first (keep-indexed (fn [i query] (when (get-in query [:query :filter]) i)) queries))]
    (update (vec queries) i update :query assoc
            :filter      (into ["and"] filters)
            :aggregation (into [] (remove #(= "aggregation" (first %))) aggregations))))

(defn cases
  "The cases of each exported model, by model, and those of the filters and the aggregations of a query and of legacy
  queries."
  []
  (let [cache (atom {})
        part  (fn [k] (cases-of cache (mc/schema [:schema {:registry lib-be.schema/external-registry} k])))]
    (into {:filters        (part ::lib.schema/filters)
           :aggregations   (part ::lib.schema.aggregation/aggregations)
           :legacy-queries (legacy-queries (part :metabase.legacy-mbql.schema/Query)
                                           (part :metabase.legacy-mbql.schema/Filter)
                                           (part :metabase.legacy-mbql.schema/Aggregation))}
          (for [model serdes.models/exported-models]
            [model (cases-of cache (serialization.spec/schema model))]))))

(defn- table-query [& {:as stage}]
  {:database rules/database
   :lib/type "mbql/query"
   :stages   [(merge {:lib/type "mbql.stage/mbql", :source-table rules/table} stage)]})

(def ^:private referenced
  "The entities that the references of all others point at, by model."
  (let [user "user@example.com"
        card {:creator_id user, :display "table", :query_type "query", :type "question", :dataset_query (table-query)}]
    {:model/Database           [{:name rules/database, :engine "postgres"}]
     :model/Table              (for [[db schema table] [rules/table rules/schemaless-table]]
                                 {:db_id db, :schema schema, :name table, :active true})
     :model/Field              (for [[table names] {rules/table [["ID"]], rules/schemaless-table [["PAYLOAD"] ["PAYLOAD" "KIND"]]}
                                     names         names]
                                 {:table_id      table
                                  :name          (peek names)
                                  :parent_id     (when-let [parent (seq (pop names))] (into table parent))
                                  :base_type     "type/Integer"
                                  :database_type "INTEGER"})
     :model/Collection         [{:entity_id (entity-id "collection" 0), :name "Collection 0", :slug "collection_0"}
                                {:entity_id (entity-id "snippets" 0), :name "Snippets 0", :slug "snippets_0", :namespace "snippets"}
                                {:entity_id (entity-id "transforms" 0), :name "Transforms 0", :slug "transforms_0", :namespace "transforms"}
                                {:entity_id (entity-id "dataapps" 0), :name "Data apps 0", :slug "data_apps_0", :namespace "data-apps"}
                                {:entity_id (entity-id "dataapps" 1), :name "Data apps 1", :slug "data_apps_1", :namespace "data-apps"}
                                {:entity_id (entity-id "library" 0), :name "Library 0", :slug "library_0", :type "library"}
                                {:entity_id (entity-id "data" 0), :name "Data 0", :slug "data_0", :type "library-data"
                                 :parent_id (entity-id "library" 0)}]
     :model/Card               [(assoc card :entity_id (entity-id "card" 0), :name "Card 0")
                                (assoc card
                                       :entity_id (entity-id "model" 0), :name "Model 0", :type "model"
                                       :result_metadata [{:name "ID", :display_name "ID", :visibility_type "normal"}])
                                (assoc card
                                       :entity_id (entity-id "metric" 0), :name "Metric 0", :type "metric"
                                       :dataset_query (table-query :aggregation [["count" {}]]))]
     :model/Dashboard          [{:entity_id  (entity-id "dashboard" 0)
                                 :name       "Dashboard 0"
                                 :creator_id user
                                 :tabs       [{:entity_id (entity-id "tab" 0), :name "Tab 0", :position 0}]
                                 :dashcards  [{:entity_id (entity-id "dashcard" 0), :card_id (entity-id "card" 0)
                                               :dashboard_tab_id (entity-id "tab" 0)
                                               :size_x 4, :size_y 4, :row 0, :col 0, :series []}]}]
     :model/Document           [{:entity_id (entity-id "document" 0), :name "Document 0", :creator_id user
                                 :content_type "application/json+vnd.prose-mirror"
                                 :document {:type "doc", :content []}}]
     :model/Segment            [{:entity_id (entity-id "segment" 0), :name "Segment 0", :creator_id user, :table_id rules/table
                                 :definition (table-query :filters [["not-null" {} ["field" {} rules/field]]])}]
     :model/Measure            [{:entity_id (entity-id "measure" 0), :name "Measure 0", :creator_id user, :table_id rules/table
                                 :definition (table-query :aggregation [["count" {}]])}]
     :model/NativeQuerySnippet [{:entity_id (entity-id "snippet" 0), :name "Snippet 0", :creator_id user, :content "1 = 1"}]
     :model/Transform          [{:entity_id (entity-id "transform" 0), :name "Transform 0", :creator_id user
                                 :source_database_id rules/database
                                 :source {:type "query", :query (table-query)}
                                 :target {:type "table", :schema "PUBLIC", :name "transform_0", :database rules/database}}]
     :model/TransformTag       [{:entity_id (entity-id "tag" 0), :name "Tag 0"}]
     :model/Action             [{:entity_id (entity-id "action" 0), :name "Action 0", :creator_id user, :type "implicit"
                                 :model_id (entity-id "model" 0), :implicit [{:kind "row/create"}]}]
     :model/Dimension          []}))

(def ^:private id-kinds
  "The kind in the entity ids of the models whose own name is not it."
  {:model/DashboardCard "dashcard", :model/DashboardTab "tab", :model/TransformTag "tag", :model/NativeQuerySnippet "snippet"})

(defn- id-kind [model]
  (or (id-kinds model)
      (let [kind (u/lower-case-en (name model))]
        (subs kind 0 (min 16 (count kind))))))

(def ^:private native-query
  {:database rules/database
   :lib/type "mbql/query"
   :stages   [{:lib/type "mbql.stage/native", :native "SELECT * FROM ORDERS"}]})

(defn- table-ref [{:keys [db_id schema name]}] [db_id schema name])

(defn- field-ref [{:keys [table_id name parent_id]}] (conj (or parent_id table_id) name))

(defn- match-rows
  "`x` where each row of test data has exactly the columns declared next to it."
  [x]
  (walk/postwalk (fn [x]
                   (if (and (map? x) (contains? x :rows) (map? (first (:columns x))))
                     (let [cells (some->> (:rows x) first not-empty vals vec)
                           names (map #(str "column_" %) (range (max 1 (count cells))))]
                       (assoc x
                              :columns (mapv (fn [column] (assoc (first (:columns x)) :name column)) names)
                              :rows    (if cells [(zipmap names cells) (zipmap names (repeat nil))] [])))
                     x))
                 x))

(defmulti ^:private identified
  "The `entity`, the case `n` of `model` of `cases`, with the keys that identify it and that must agree with each other."
  {:arglists '([model cases n entity])}
  (fn [model _cases _n _entity] model))

(defmethod identified :default [model _ n entity]
  (cond-> (match-rows (assoc entity :entity_id (entity-id (id-kind model) n)))
    (:name entity) (assoc :name (str (name model) " " n))))

(defmethod identified :model/Database [_ _ n entity] (assoc entity :name (str "Database " n)))

(defmethod identified :model/Channel [_ _ n {:keys [details] :as entity}]
  (assoc entity
         :name (str "Channel " n)
         :type (condp #(contains? %2 %1) details
                 :url     "channel/http"
                 :channel "channel/slack"
                 "channel/email")))

(defmethod identified :model/Table [_ _ n entity] (assoc entity :name (str "TABLE_" n)))

(defmethod identified :model/TableUserSettings [_ cases n entity]
  (assoc entity :table_id (if-let [table (get (:model/Table cases) (dec n))]
                            (table-ref (assoc table :name (str "TABLE_" n)))
                            rules/schemaless-table)))

(defmethod identified :model/Field [_ _ n {:keys [parent_id] :as entity}]
  (cond-> (assoc entity :name (str "FIELD_" n), :table_id rules/table)
    parent_id (assoc :table_id rules/schemaless-table, :parent_id (conj rules/schemaless-table "PAYLOAD"))))

(defn- generated-field
  "The ref of the Field that the case `n` of the Fields of `cases` is."
  [cases n]
  (field-ref (identified :model/Field cases n (nth (:model/Field cases) (dec n)))))

(defmethod identified :model/Dimension [_ cases n entity]
  (assoc entity :field_id (generated-field cases n), :entity_id (entity-id "dimension" n)))

(defmethod identified :model/FieldUserSettings [_ cases n entity]
  (assoc entity :field_id (generated-field cases n)))

(defmethod identified :model/FieldValues [_ cases n {:keys [values human_readable_values] :as entity}]
  (assoc entity
         :field_id              (generated-field cases n)
         :type                  "full"
         :human_readable_values (if (seq human_readable_values) (mapv #(str "Value " %) (range (count values))) [])))

(defmethod identified :model/OsiAiContext [_ _ _ {:keys [entity_type] :as entity}]
  (assoc entity :entity_local_id (if (= entity_type "table") rules/table (entity-id entity_type 0))))

(defmethod identified :model/Glossary [_ _ n entity]
  (assoc entity :entity_id (entity-id "glossary" n), :term (str "Term " n)))

(defmethod identified :model/CustomVizPlugin [_ _ n entity]
  (assoc entity :identifier (str "plugin-" n)))

(defmethod identified :model/PythonLibrary [_ _ n entity]
  (assoc entity :entity_id (entity-id "pythonlibrary" n), :path (str "library_" n ".py")))

(defmethod identified :model/DataApp [_ _ n entity]
  (assoc entity
         :entity_id (entity-id "dataapp" n), :name (str "DataApp " n), :slug (str "data-app-" n)
         :collection (entity-id "dataapps" (dec n))))

(defmethod identified :model/NativeQuerySnippet [_ _ n entity]
  (cond-> (assoc entity :entity_id (entity-id "snippet" n), :name (str "Snippet " n))
    (:collection_id entity) (assoc :collection_id (entity-id "snippets" 0))))

(defn- number-tags
  "`items`, each with a tag of its own."
  [items]
  (map-indexed (fn [i item] (assoc item :tag_id (entity-id "tag" i))) items))

(defmethod identified :model/Transform [_ _ n entity]
  (cond-> (-> (assoc entity :entity_id (entity-id "transform" n), :name (str "Transform " n))
              (update :tags number-tags)
              (update :indexes (partial map-indexed (fn [i index] (assoc index :index_name (format "index_%02d" i))))))
    (:collection_id entity) (assoc :collection_id (entity-id "transforms" 0))))

(defmethod identified :model/TransformJob [_ _ n entity]
  (-> (assoc entity :entity_id (entity-id "transformjob" n), :name (str "TransformJob " n))
      (update :job_tags number-tags)))

(defmethod identified :model/TestSuite [_ _ n {:keys [members] :as entity}]
  (assoc entity
         :entity_id (entity-id "testsuite" n)
         :name      (str "TestSuite " n)
         :members   (map-indexed (fn [i {:keys [test_type] :as member}]
                                   (assoc member :position i, :test_entity_id (entity-id (str test_type "test") 1)))
                                 members)))

(defmethod identified :model/Dashboard [_ _ n {:keys [tabs dashcards] :as entity}]
  (assoc entity
         :entity_id (entity-id "dashboard" n)
         :name      (str "Dashboard " n)
         :tabs      (map-indexed (fn [i tab] (assoc tab :name (str "Tab " i), :position i)) tabs)
         :dashcards (map-indexed (fn [i dashcard]
                                   (cond-> (assoc dashcard :row (* 4 i))
                                     (:dashboard_tab_id dashcard) (assoc :dashboard_tab_id (entity-id "tab" (* 100 n)))))
                                 (sort-by (comp some? :dashboard_tab_id) dashcards))))

(defmethod identified :model/Setting [_ _ _ _] nil)

(defmulti ^:private stored
  "The `entity`, the case `n` of `model` of `cases`, within what the app takes on top of the schema: the values that an
  import refuses, or changes itself, are left out or changed here. Nil when the app takes no such entity."
  {:arglists '([model cases n entity])}
  (fn [model _cases _n _entity] model))

(defmethod stored :default [_ _ _ entity] entity)

(doseq [model [:model/Metabot :model/OsiAiContext]]
  (defmethod stored model [_ _ _ _] nil))

(defn- storable-parameters
  "`parameters` without what saving or exporting them removes: the positions that older exports give them, and the
  links to other filters of a filter whose values come from none or from elsewhere."
  [parameters]
  (mapv (fn [{:keys [values_query_type values_source_type] :as parameter}]
          (cond-> (dissoc parameter :position)
            (or values_source_type (= values_query_type "none")) (dissoc :filteringParameters)))
        parameters))

(defn- drop-viz-references
  "`settings` without those that refer to other entities, which only the settings of Cards and dashcards can have."
  [settings]
  (let [goal? #(and (map? %) (every? (partial contains? %) [:type :id :column]))]
    (walk/postwalk (fn [x]
                     (if (and (map? x) (not (record? x)))
                       (into {} (remove (fn [[k v]] (or (#{:link :click_behavior} k) (goal? v)))) x)
                       x))
                   settings)))

(defn- complete-query
  "The saved `query`, with the Database and the Table or text every saved query has."
  [query]
  (if (seq (:stages query))
    (assoc query :database rules/database)
    (table-query)))

(defn- native-metadata
  "Those of `columns`, the `result_metadata` of a native model, with the keys that an export keeps of them, without the
  table ids that stand for a Card."
  [columns]
  (into []
        (comp (remove :lib/type)
              (map #(select-keys % [:name :base_type :effective_type :field_ref :database_type :display_name :semantic_type
                                    :description :visibility_type :settings :fk_target_field_id :id :table_id]))
              (map (fn [{:keys [table_id] :as column}] (cond-> column (string? table_id) (dissoc :table_id)))))
        columns))

(defmethod stored :model/Card [_ cases n entity]
  (let [model? (= (:type entity) "model")
        places (first (:model/Card cases))]
    (cond-> (-> (dissoc entity :database_id :dimensions :dimension_mappings)
                (update :parameters storable-parameters)
                (update :dataset_query complete-query))
      (= n 1)      (dissoc :collection_id :collection_position :document_id)
      (not= n 1)   (dissoc :dashboard_id)
      (= n 4)      (merge (select-keys places [:collection_id :collection_position]))
      (= n 5)      (merge (select-keys places [:document_id]))
      (not model?) (dissoc :result_metadata)
      model?       (-> (assoc :display "table", :dataset_query native-query)
                       (m/update-existing :result_metadata native-metadata)))))

(defmethod stored :model/Dashboard [_ _ _ entity]
  (-> (update entity :parameters storable-parameters)
      (update :dashcards (partial mapv #(update % :series vec)))))

(defmethod stored :model/CustomVizPlugin [_ _ n entity]
  (when (= n 1)
    (assoc entity
           :files            ["dist/index.js" "metabase-plugin.json"]
           :serdes/resources {"dist/index.js"        "export default {};\n"
                              "metabase-plugin.json" "{\"name\": \"plugin-1\"}\n"})))

(defmethod stored :model/DataApp [_ _ _ entity]
  (assoc entity :path "dist/index.js", :serdes/resources {"dist/index.js" "export default {};\n"}))

(defmethod stored :model/Timeline [_ _ _ entity]
  (update entity :events (partial mapv (fn [event] (update event :icon #(or % "star"))))))

(defn- complete-source-table
  "`source-table` with the Database, the schema and the name of the Table it refers to."
  [{:keys [table_id] :as source-table}]
  (if-let [[database schema table] table_id]
    (assoc source-table :database_id database :schema schema :table table)
    source-table))

(defmethod stored :model/Transform [_ _ n entity]
  (cond-> (-> (assoc entity :source_database_id rules/database)
              (update :target assoc :name (str "transform_" n) :database rules/database)
              (m/update-existing-in [:target :target-incremental-strategy :unique-key] (partial mapv #(dissoc % :field-id))))
    (get-in entity [:source :query])         (update-in [:source :query] complete-query)
    (get-in entity [:source :source-tables]) (update-in [:source :source-tables] (partial mapv complete-source-table))))

(defmethod stored :model/Database [_ _ _ entity]
  (into {}
        (remove (fn [[k v]] (and (#{:details :write_data_details} k) (string? v))))
        (assoc (dissoc entity :is_audit :router_database_id) :engine (:engine entity "postgres"))))

(defn- table-filters
  "Those of `filters` that a query without joins, expressions and aggregations can have."
  [filters]
  (->> filters
       (remove (fn [clause] (some #{"expression" "aggregation"} (tree-seq coll? seq clause))))
       (walk/postwalk (fn [x] (cond-> x (map? x) (dissoc :join-alias))))
       vec))

(defmethod stored :model/Segment [_ cases n {:keys [archived show_in_getting_started] :as entity}]
  (when (or (= n 1) archived show_in_getting_started)
    (assoc entity :definition (table-query :filters (table-filters (first (:filters cases)))))))

(defmethod stored :model/Measure [_ _ n entity]
  (when (<= n 2)
    (assoc entity :definition (table-query :aggregation [(nth [["count" {}] ["sum" {} ["field" {} rules/field]]] (dec n))]))))

(defmethod stored :model/Action [_ cases n {:keys [type] :as entity}]
  (let [implicits (some (comp not-empty :implicit) (:model/Action cases))
        implicit  (nth implicits (mod n (count implicits)))]
    (-> (if (and (= type "implicit") (:table_id implicit))
          (-> (assoc (dissoc entity :model_id) :collection_id (entity-id "dataapps" 0))
              (update :parameters (partial remove #(= "card" (:values_source_type %)))))
          (assoc (dissoc entity :collection_id) :model_id (entity-id "model" 0)))
        (assoc :implicit (if (= type "implicit") [implicit] [])
               :query    (if (= type "query") (map #(update % :dataset_query complete-query) [{:database_id rules/database, :dataset_query native-query}]) []))
        (update :parameters storable-parameters)
        (update :visualization_settings drop-viz-references))))

(defn- user-settings
  "`entity`, the user settings of what `ref-key` refers to, or nil when it sets nothing."
  [ref-key entity]
  (when (some (fn [[k v]] (and v (not= k ref-key))) entity)
    entity))

(defn- storable-field
  [entity n]
  (cond-> (dissoc entity :dimensions)
    (or (:display_name entity) (:table_id entity)) (assoc :display_name (str "Field " n))
    (:settings entity)                             (update :settings #(dissoc (drop-viz-references %) :column_settings))))

(defmethod stored :model/Field [_ _ n entity] (storable-field entity n))

(defmethod stored :model/FieldUserSettings [_ _ n entity]
  (user-settings :field_id (storable-field entity n)))

(defmethod stored :model/FieldValues [_ _ _ entity] (dissoc entity :hash_key))

(defmethod stored :model/Collection [_ _ n {:keys [namespace parent_id type] :as entity}]
  (let [taken? (#{"trash" "remote-synced" "library" "library-data"} type)]
    (cond-> (assoc (dissoc entity :personal_owner_id) :slug (str "collection_" n))
      taken?                     (dissoc :type)
      (= namespace "transforms") (assoc :archived false, :archived_directly false)
      (#{"library-metrics" "library-dashboards"} type) (assoc :parent_id (entity-id "library" 0))
      parent_id                  (assoc :parent_id (entity-id (or namespace "collection") 0)))))

(defmethod stored :model/TableUserSettings [_ _ _ entity]
  (user-settings :table_id (cond-> entity
                             (nil? (:data_layer entity)) (assoc :data_layer_set false)
                             (:collection_id entity)     (assoc :collection_id (entity-id "data" 0), :is_published true))))

(defn- add-children
  "`entity`, the entity `n` of `model`, with an entity id for each of its children, and its empty lists of children."
  [model n entity]
  (reduce-kv (fn [entity k child]
               (let [id? (contains? (set (serialization.entity/external-keys child)) :entity_id)]
                 (update entity k (partial into [] (map-indexed (fn [i item]
                                                                  (cond-> item
                                                                    id? (assoc :entity_id (entity-id (id-kind child) (+ (* 100 n) i))))))))))
             entity
             (into {} (remove #(:import-only? (serialization.spec/parent (val %)))) (serialization.spec/children model))))

(defn- exported-keys
  "`entity` without the keys that an import reads from older files and an export does not write."
  [model entity]
  (let [import-only (for [[k transform] (serialization.spec/transforms model)
                          :when         (not (:export transform))]
                      (:as transform k))]
    (reduce-kv (fn [entity k child]
                 (cond-> entity (get entity k) (update k (partial mapv (partial exported-keys child)))))
               (apply dissoc entity import-only)
               (serialization.spec/children model))))

(defn- canonical
  "`entity` in the form that an export writes."
  [model entity]
  (->> (assoc entity :serdes/meta [{:model (name model)}])
       (serialization.entity/external-entity model)
       (serialization.entity/check-entity model)
       (serialization.entity/without-defaults model)))

(defn entities
  "The `[model entity]` of every entity of the fixtures, made of `cases`, those that an import takes as they are with
  `:importable?`."
  [cases & {:keys [importable?]}]
  (vec (for [model      serdes.models/exported-models
             [n entity] (concat (map-indexed vector (referenced model))
                                (map-indexed (fn [i entity]
                                               (let [n (inc i)]
                                                 [n (cond->> (identified model cases n entity)
                                                      importable? (stored model cases n)
                                                      importable? (exported-keys model))]))
                                             (get cases model)))
             :when      entity]
         [model (canonical model (add-children model n entity))])))

(defn legacy-entities
  "The `[model entity]` of entities with each of the legacy queries of `cases`, and one with the forms of clauses that
  only their normalization still knows, as a YAML file holds them."
  [cases]
  (for [[i query] (map-indexed vector (conj (:legacy-queries cases)
                                            {:database rules/database
                                             :type     "query"
                                             :query    {:source_table rules/table, :filter (into ["AND"] rules/deprecated-clauses)}}))]
    [:model/Card {:serdes/meta            [{:model "Card"}]
                  :entity_id              (entity-id "legacycard" i)
                  :name                   (str "Legacy card " i)
                  :creator_id             "user@example.com"
                  :display                "table"
                  :dataset_query          query
                  :visualization_settings {}}]))
