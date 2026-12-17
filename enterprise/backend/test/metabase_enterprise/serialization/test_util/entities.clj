(ns metabase-enterprise.serialization.test-util.entities
  "The entities of every exported model that cover its schema, with the identities and the references that make them one
  export: each is in exactly the form an export writes, so that importing and exporting them changes nothing."
  (:require
   [clojure.string :as str]
   [clojure.walk :as walk]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util.covering :as covering]
   [metabase-enterprise.serialization.test-util.rules :as rules :refer [entity-id]]
   [metabase-enterprise.serialization.v2.models :as serdes.models]
   [metabase.lib-be.schema :as lib-be.schema]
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
  "One MBQL query with the largest value of each key of `queries`, the cases of a legacy query, their nested queries in
  joins, those of `aggregations` that refer to no other, and each of `filters` that can be one of several, and one with
  the largest of `natives`."
  [queries natives filters aggregations]
  (let [valid?  (rules/validator (mc/schema [:schema {:registry lib-be.schema/external-registry} :metabase.legacy-mbql.schema/Filter]))
        filters (filter #(valid? ["and" % ["not-null" ["expression" "text"]]]) filters)
        merged  (partial apply merge-with (fn [& values] (first (rules/largest 1 values))))
        inner   (merged (map :query queries))
        nested  (for [[i query] (map-indexed vector (distinct (keep (comp :source-query :query) queries)))]
                  {:alias        (str "Nested " i)
                   :condition    ["=" ["field" rules/field nil] ["field" "ID" {:base-type "type/Integer", :join-alias (str "Nested " i)}]]
                   :source-query query})]
    [(assoc (merged queries)
            :database rules/database
            :query    (-> (dissoc inner :source-query)
                          (update :joins (comp vec concat) nested)
                          (assoc :filter      (into ["and"] filters)
                                 :aggregation (into [] (remove #(= "aggregation" (first %))) aggregations))))
     {:database rules/database, :type "native", :native (first (rules/largest 1 natives))}]))

(defn- traits
  "The `[key value]` of everything in the maps of `entity` that its name can tell: its type first, then what it has, and
  what is false or empty last."
  [entity]
  (letfn [(pairs [prefix x]
            (mapcat (fn [[k v]]
                      (let [path (conj prefix (name k))]
                        (cond
                          (or (str/ends-with? (name k) "_id") (#{:name :slug :identifier :query :creator_id :serdes/meta} k)) nil
                          (and (map? v) (seq v) (< (count path) 2))                                               (pairs path v)
                          (coll? v)                                                                               [[path (if (seq v) :some :empty)]]
                          :else                                                                                   [[path v]])))
                    x))]
    (sort-by (fn [[path value]]
               [(cond (= "type" (peek path)) 0, (#{false :empty} value) 2, :else 1) (count path) (str/join "_" path)])
             (pairs [] entity))))

(defn- trait-name
  [[path value]]
  (let [k    (str/join "_" path)
        slug (fn [x] (str/replace (u/lower-case-en (str/replace (str x) #"^\w+/" "")) #"[^a-z0-9]+" "_"))]
    (slug (cond
            (and (string? value) (= "type" (peek path)))                              value
            (and (string? value) (not= "text" value) (re-matches #"[\w/-]+" value)) (str k "_" (slug value))
            (false? value)                                                            (str "not_" k)
            (= :empty value)                                                          (str "empty_" k)
            (= ::without value)                                                       (str "without_" k)
            (true? value)                                                             k
            :else                                                                     (str "with_" k)))))

(defn- item-names
  "The names that tell the types of the items in the lists of `entity`."
  [entity]
  (for [[k items]      entity
        :when          (sequential? items)
        {item-type :type} items
        :when          (string? item-type)]
    (str "with_" (trait-name [["type"] item-type]) "_" (name k))))

(defn- other-key-names
  "The names that tell the keys of the entities `before` that `entity` lacks, or else has another value for."
  [before entity]
  (concat (for [k (distinct (mapcat keys before)) :when (not (contains? entity k))]
            (str "without_" (name k)))
          (for [[k v] entity :when (not-any? #(= v (get % k)) before)]
            (str "other_" (name k)))))

(defn- case-names
  "A name for each of `entities`: the first of its [[traits]], or of the keys it lacks, that none before it has, or else
  one of its [[item-names]] or [[other-key-names]]. The first one has every key, and no other name when it has no type."
  [entities]
  (let [ks (distinct (mapcat #(map first (traits %)) entities))]
    (first
     (reduce (fn [[names seen] entity]
               (let [own    (traits entity)
                     all    (concat own (for [k (remove (set (map first own)) ks)] [k ::without]))
                     unused (remove (set names) (map trait-name (remove seen all)))]
                 [(conj names (or (when-not (or (seq names) (contains? entity :type)) "every_key")
                                  (first unused)
                                  (first (remove (set names) (item-names entity)))
                                  (first (remove (set names) (other-key-names (take (count names) entities) entity)))))
                  (into seen all)]))
             [[] #{}]
             entities))))

(defn- case-name
  "The name of the case `n` of `model` of `cases`."
  [cases model n]
  (nth (get-in cases [:names model]) (dec n)))

(defn cases
  "The cases of each exported model, by model, the `:names` of them, and the `:legacy-queries`."
  []
  (let [cache (atom {})
        part  (fn [k] (cases-of cache (mc/schema [:schema {:registry lib-be.schema/external-registry} k])))
        by-model (into {} (for [model serdes.models/exported-models]
                            [model (cases-of cache (serialization.spec/schema model))]))]
    (assoc by-model
           :names          (update-vals by-model case-names)
           :legacy-queries (legacy-queries (part :metabase.legacy-mbql.schema/Query)
                                           (part :metabase.legacy-mbql.schema/TopLevelNativeInnerQuery)
                                           (part :metabase.legacy-mbql.schema/Filter)
                                           (part :metabase.legacy-mbql.schema/Aggregation)))))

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
     :model/Collection         [{:entity_id (entity-id "collection" 0), :name "Collection referenced", :slug "collection_0"}
                                {:entity_id (entity-id "snippets" 0), :name "Collection snippets", :slug "snippets_0", :namespace "snippets"}
                                {:entity_id (entity-id "transforms" 0), :name "Collection transforms", :slug "transforms_0", :namespace "transforms"}
                                {:entity_id (entity-id "dataapps" 0), :name "Collection first app", :slug "data_apps_0", :namespace "data-apps"}
                                {:entity_id (entity-id "dataapps" 1), :name "Collection second app", :slug "data_apps_1", :namespace "data-apps"}
                                {:entity_id (entity-id "library" 0), :name "Collection library", :slug "library_0", :type "library"}
                                {:entity_id (entity-id "data" 0), :name "Collection library data", :slug "data_0", :type "library-data"
                                 :parent_id (entity-id "library" 0)}]
     :model/Card               [(assoc card :entity_id (entity-id "card" 0), :name "Card referenced")
                                (assoc card
                                       :entity_id (entity-id "model" 0), :name "Card referenced model", :type "model"
                                       :result_metadata [{:name "ID", :display_name "ID", :visibility_type "normal"}])
                                (assoc card
                                       :entity_id (entity-id "metric" 0), :name "Card referenced metric", :type "metric"
                                       :dataset_query (table-query :aggregation [["count" {}]]))]
     :model/Dashboard          [{:entity_id  (entity-id "dashboard" 0)
                                 :name       "Dashboard referenced"
                                 :creator_id user
                                 :tabs       [{:entity_id (entity-id "tab" 0), :name "Tab 0", :position 0}]
                                 :dashcards  [{:entity_id (entity-id "dashcard" 0), :card_id (entity-id "card" 0)
                                               :dashboard_tab_id (entity-id "tab" 0)
                                               :size_x 4, :size_y 4, :row 0, :col 0, :series []}]}]
     :model/Document           [{:entity_id (entity-id "document" 0), :name "Document referenced", :creator_id user
                                 :content_type "application/json+vnd.prose-mirror"
                                 :document {:type "doc", :content []}}]
     :model/Segment            [{:entity_id (entity-id "segment" 0), :name "Segment referenced", :creator_id user, :table_id rules/table
                                 :definition (table-query :filters [["not-null" {} ["field" {} rules/field]]])}]
     :model/Measure            [{:entity_id (entity-id "measure" 0), :name "Measure referenced", :creator_id user, :table_id rules/table
                                 :definition (table-query :aggregation [["count" {}]])}]
     :model/NativeQuerySnippet [{:entity_id (entity-id "snippet" 0), :name "Native query snippet referenced", :creator_id user, :content "1 = 1"}]
     :model/Transform          [{:entity_id (entity-id "transform" 0), :name "Transform referenced", :creator_id user
                                 :source_database_id rules/database
                                 :source {:type "query", :query (table-query)}
                                 :target {:type "table", :schema "PUBLIC", :name "transform_0", :database rules/database}}]
     :model/TransformTag       [{:entity_id (entity-id "tag" 0), :name "Transform tag referenced"}]
     :model/Action             [{:entity_id (entity-id "action" 0), :name "Action referenced", :creator_id user, :type "implicit"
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

(defn- entity-name
  "The name of the case `n` of `model` of `cases`, which the path of its file comes from."
  [cases model n]
  (u/capitalize-en (str/replace (str (u/->snake_case_en (name model)) "_" (case-name cases model n)) "_" " ")))

(defn- column-name
  "The name of the case `n` of `model`, Table or Field, of `cases`."
  [cases model n]
  (u/upper-case-en (str (name model) "_" (case-name cases model n))))

(defmethod identified :default [model cases n entity]
  (cond-> (match-rows (assoc entity :entity_id (entity-id (id-kind model) n)))
    (:name entity) (assoc :name (entity-name cases model n))))

(defmethod identified :model/Database [model cases n entity] (assoc entity :name (entity-name cases model n)))

(defmethod identified :model/Channel [model cases n {:keys [details] :as entity}]
  (assoc entity
         :name (entity-name cases model n)
         :type (condp #(contains? %2 %1) details
                 :url     "channel/http"
                 :channel "channel/slack"
                 "channel/email")))

(defmethod identified :model/Table [model cases n entity] (assoc entity :name (column-name cases model n)))

(defmethod identified :model/TableUserSettings [_ cases n entity]
  (assoc entity :table_id (if-let [table (get (:model/Table cases) (dec n))]
                            (table-ref (assoc table :name (column-name cases :model/Table n)))
                            rules/schemaless-table)))

(defmethod identified :model/Field [model cases n {:keys [parent_id] :as entity}]
  (cond-> (assoc entity :name (column-name cases model n), :table_id rules/table)
    parent_id (assoc :table_id rules/schemaless-table, :parent_id (conj rules/schemaless-table "PAYLOAD"))))

(defn- generated-field
  "The ref of the Field that the case `n` of the Fields of `cases` is, or of the referenced Field after the last one."
  [cases n]
  (if-let [field (get (:model/Field cases) (dec n))]
    (field-ref (identified :model/Field cases n field))
    rules/field))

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

(defmethod identified :model/Glossary [model cases n entity]
  (assoc entity :entity_id (entity-id "glossary" n), :term (entity-name cases model n)))

(defn- entity-slug
  "The [[entity-name]] of the case `n` of `model` of `cases` in the form of an identifier."
  [cases model n]
  (str/replace (u/lower-case-en (entity-name cases model n)) " " "-"))

(defmethod identified :model/CustomVizPlugin [model cases n entity]
  (assoc entity :identifier (entity-slug cases model n)))

(defmethod identified :model/PythonLibrary [_ cases n entity]
  (assoc entity :entity_id (entity-id "pythonlibrary" n), :path (str (case-name cases :model/PythonLibrary n) ".py")))

(defmethod identified :model/DataApp [model cases n entity]
  (assoc entity
         :entity_id (entity-id "dataapp" n), :name (entity-name cases model n), :slug (entity-slug cases model n)
         :collection (entity-id "dataapps" (dec n))))

(defmethod identified :model/NativeQuerySnippet [model cases n entity]
  (cond-> (assoc entity :entity_id (entity-id "snippet" n), :name (entity-name cases model n))
    (:collection_id entity) (assoc :collection_id (entity-id "snippets" 0))))

(defn- number-tags
  "`items`, each with a tag of its own."
  [items]
  (map-indexed (fn [i item] (assoc item :tag_id (entity-id "tag" i))) items))

(defmethod identified :model/Transform [model cases n entity]
  (cond-> (-> (assoc entity :entity_id (entity-id "transform" n), :name (entity-name cases model n))
              (update :tags number-tags)
              (update :indexes (partial map-indexed (fn [i index] (assoc index :index_name (format "index_%02d" i))))))
    (:collection_id entity) (assoc :collection_id (entity-id "transforms" 0))))

(defmethod identified :model/TransformJob [model cases n entity]
  (-> (assoc entity :entity_id (entity-id "transformjob" n), :name (entity-name cases model n))
      (update :job_tags number-tags)))

(defmethod identified :model/TestSuite [model cases n {:keys [members] :as entity}]
  (assoc entity
         :entity_id (entity-id "testsuite" n)
         :name      (entity-name cases model n)
         :members   (map-indexed (fn [i {:keys [test_type] :as member}]
                                   (assoc member :position i, :test_entity_id (entity-id (str test_type "test") 1)))
                                 members)))

(defmethod identified :model/Dashboard [model cases n {:keys [tabs dashcards] :as entity}]
  (assoc entity
         :entity_id (entity-id "dashboard" n)
         :name      (entity-name cases model n)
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
                              "metabase-plugin.json" (str "{\"name\": \"" (:identifier entity) "\"}\n")})))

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

(defmethod stored :model/Segment [_ _ n {:keys [archived show_in_getting_started] :as entity}]
  (when (or (= n 1) archived show_in_getting_started)
    (assoc entity :definition rules/smoke-query)))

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

(defmethod stored :model/Collection [_ _ _ {:keys [namespace parent_id type] :as entity}]
  (when-not (#{"trash" "remote-synced" "library" "library-data"} type)
    (cond-> (assoc (dissoc entity :personal_owner_id) :slug (u/slugify (:name entity)))
      (= namespace "transforms") (assoc :archived false, :archived_directly false)
      (#{"library-metrics" "library-dashboards"} type) (assoc :parent_id (entity-id "library" 0), :is_remote_synced false)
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
