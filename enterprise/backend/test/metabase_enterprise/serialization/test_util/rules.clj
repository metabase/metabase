(ns metabase-enterprise.serialization.test-util.rules
  "What [[metabase-enterprise.serialization.test-util.covering]] needs to know about the schemas of exported entities
  beyond their forms: which entities the references point at, where recursion ends, which keys an export never writes,
  and how the items of a list stay distinct."
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.expression.temporal :as lib.schema.expression.temporal]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.join :as lib.schema.join]
   [metabase.lib.schema.order-by :as lib.schema.order-by]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn entity-id
  "The entity id of the entity `n` of `kind`, readable and the same in every run. References point at the entity 0."
  [kind n]
  (str kind "_" (apply str (repeat (- 20 (count kind) (count (str n))) \0)) n))

(def database "The name of the Database references point at." "Fixture Database")
(def table "The Table references point at." [database "PUBLIC" "ORDERS"])
(def schemaless-table "A Table without a schema." [database nil "EVENTS"])
(def field "The Field references point at." (conj table "ID"))
(def nested-field "A Field nested in another." (conj schemaless-table "PAYLOAD" "KIND"))

(def ^:private id-rules
  (let [content {"action" [::lib.schema.id/action ::lib.schema.id/external-action]
                 "card" [::lib.schema.id/card ::lib.schema.id/legacy-source-card ::lib.schema.id/external-card]
                 "metric" [::lib.schema.id/metric ::lib.schema.id/external-metric]
                 "collection" [::lib.schema.id/collection ::lib.schema.id/external-collection]
                 "dashboard" [::lib.schema.id/dashboard ::lib.schema.id/external-dashboard]
                 "dashcard" [::lib.schema.id/dashcard ::lib.schema.id/external-dashcard]
                 "tab" [::lib.schema.id/dashboard-tab ::lib.schema.id/external-dashboard-tab]
                 "dimension" [::lib.schema.id/dimension ::lib.schema.id/external-dimension]
                 "document" [::lib.schema.id/document ::lib.schema.id/external-document]
                 "measure" [::lib.schema.id/measure ::lib.schema.id/external-measure]
                 "segment" [::lib.schema.id/segment ::lib.schema.id/external-segment]
                 "snippet" [::lib.schema.id/snippet ::lib.schema.id/external-snippet
                            ::lib.schema.id/native-query-snippet ::lib.schema.id/external-native-query-snippet]
                 "transform" [::lib.schema.id/transform ::lib.schema.id/external-transform]
                 "tag" [::lib.schema.id/transform-tag ::lib.schema.id/external-transform-tag]}]
    (into {::lib.schema.id/database                         [database]
           ::lib.schema.id/external-database                [database]
           ::lib.schema.id/table                            [table schemaless-table]
           ::lib.schema.id/external-table                   [table schemaless-table]
           ::lib.schema.id/field                            [field nested-field]
           ::lib.schema.id/external-field                   [field nested-field]
           ::lib.schema.id/user                             ["user@example.com"]
           ::lib.schema.id/external-user                    ["user@example.com"]
           ::lib.schema.id/user-or-older-export-id          ["user@example.com"]
           ::lib.schema.id/database-or-older-export-id      [database]
           ::lib.schema.id/table-or-older-export-id         [table schemaless-table]
           ::lib.schema.id/field-or-older-export-id         [field nested-field]
           ::lib.schema.id/saved-questions-virtual-database []}
          (for [[model schemas] content, schema schemas] [schema [(entity-id model 0)]]))))

(defn- typed-field [base-type]
  ["field" {:base-type (str "type/" base-type)} field])

(def ^:private expression-leaves
  "For each schema of an expression of one type, the arguments of that type: a Field, a literal, and a clause."
  {::lib.schema.expression/boolean             [(typed-field "Boolean") true ["not-null" {} (typed-field "Text")]]
   ::lib.schema.expression/string              [(typed-field "Text") "text" ["upper" {} "text"]]
   ::lib.schema.expression/number              [(typed-field "Integer") 1 1.5 ["abs" {} 1]]
   ::lib.schema.expression/integer             [(typed-field "Integer") 1 ["length" {} "text"]]
   ::lib.schema.expression/temporal            [(typed-field "DateTime") "2024-01-02" ["now" {}]]
   ::lib.schema.expression/date                [(typed-field "Date") "2024-01-02" ["today" {}]]
   ::lib.schema.expression/datetime            [(typed-field "DateTime") ["now" {}]]
   ::lib.schema.expression/time                [(typed-field "Time")]
   ::lib.schema.expression/orderable           [(typed-field "Integer") 1 "text"]
   ::lib.schema.expression/emptyable           [(typed-field "Text") "text"]
   ::lib.schema.expression/equality-comparable [(typed-field "Integer") 1 "text" true]
   ::lib.schema.expression/expression          [(typed-field "Integer") 1 "text" ["upper" {} "text"]]})

(defn- below
  "A rule giving the values of the schema itself outside of the schemas named `names`, and `leaves` below them."
  [names leaves]
  (fn [ctx value]
    (if (some (:stack ctx) names) leaves (value))))

(def ^:private expression-boundaries
  "The schemas below which an expression is one of [[expression-leaves]]."
  [:metabase.lib.schema.mbql-clause/clause
   ::lib.schema.common/external-options
   ::lib.schema.ref/field.options
   ::lib.schema.ref/expression.options
   ::lib.schema.ref/aggregation-options
   ::lib.schema.join/join
   :metabase.legacy-mbql.schema/FieldRefOptions
   :metabase.legacy-mbql.schema/ExpressionRefOptions
   :metabase.legacy-mbql.schema/AggregationRefOptions])

(def ^:private legacy-boundaries
  "The legacy MBQL schemas below which an expression is one of [[legacy-leaves]]: every clause, joins and nested queries."
  (into [:metabase.legacy-mbql.schema/Join :metabase.legacy-mbql.schema/SourceQuery :metabase.legacy-mbql.schema/CaseSubclause]
        (filter #(and (= "metabase.legacy-mbql.schema" (namespace %)) (re-find #"^[^A-Z]" (name %))))
        (filter qualified-keyword? (keys @@#'mr/registry*))))

(def ^:private legacy-leaves
  "For each schema of a legacy MBQL expression, the arguments of its type: a Field, a literal, and a clause."
  (let [number ["field" field nil]
        typed  (fn [base-type] ["field" "Field" {:base-type base-type}])
        any    [number 1 "text" ["upper" "text"]]
        filter ["not-null" number]]
    {:metabase.legacy-mbql.schema/FieldOrExpressionRef                  [number (typed "type/Text") ["expression" "Expression 1"]]
     :metabase.legacy-mbql.schema/FieldOrExpressionDef                  [number ["upper" "text"]]
     :metabase.legacy-mbql.schema/FieldOrExpressionRefOrRelativeDatetime [number ["relative-datetime" "current"]]
     :metabase.legacy-mbql.schema/Reference                             [number ["aggregation" 0]]
     :metabase.legacy-mbql.schema/StringExpressionArg                   [(typed "type/Text") "text" ["upper" "text"]]
     :metabase.legacy-mbql.schema/NumericExpressionArg                  [number 1 1.5 ["abs" 1]]
     :metabase.legacy-mbql.schema/IntGreaterThanZeroOrNumericExpression [1 ["abs" 1]]
     :metabase.legacy-mbql.schema/DateTimeExpressionArg                 [(typed "type/DateTime") "2024-01-02" ["now"]]
     :metabase.legacy-mbql.schema/ExpressionArg                         any
     :metabase.legacy-mbql.schema/Addable                               [number 1 ["interval" 1 "day"]]
     :metabase.legacy-mbql.schema/EqualityComparable                    [1 "text" true nil ["relative-datetime" "current"]]
     :metabase.legacy-mbql.schema/OrderComparable                       [1 "2024-01-02" ["absolute-datetime" "2024-01-02" "day"]]
     :metabase.legacy-mbql.schema/EqualityFilterFieldArg                [number]
     :metabase.legacy-mbql.schema/OrderedFilterFieldArg                 [number]
     :metabase.legacy-mbql.schema/Emptyable                             [(typed "type/Text")]
     :metabase.legacy-mbql.schema/BooleanExpression                     [filter]
     :metabase.legacy-mbql.schema/Filter                                [filter]
     :metabase.legacy-mbql.schema/NumericExpression                     [["abs" 1]]
     :metabase.legacy-mbql.schema/StringExpression                      [["upper" "text"]]
     :metabase.legacy-mbql.schema/DatetimeExpression                    [["now"]]
     :metabase.legacy-mbql.schema/AggregationArg                        [number ["abs" 1]]
     :metabase.legacy-mbql.schema/UnnamedAggregation                    [["count"]]
     :metabase.legacy-mbql.schema/Aggregation                           [["count"]]
     :metabase.legacy-mbql.schema/SourceQuery                           [{:source-table table} {:native "SELECT 1"}]
     :metabase.legacy-mbql.schema/Joins                                 [[]]}))

(def ^:private uuid "00000000-0000-4000-8000-000000000001")

(def ^:private clause-options-carrier
  "The clause whose options take every value; all others have none, since all share one schema of options."
  :mbql.clause/not)

(def ^:private column-values
  "The values of the columns whose schemas take any keyword or string, by column, for every model that has it."
  {:archive_operation_id        []
   :authority_level             ["official"]
   :base_type                   ["type/Integer" "type/Text"]
   :built_in_type               []
   :cache_field_values_schedule ["0 0 7 * * ? *"]
   :coercion_strategy           ["Coercion/UNIXSeconds->DateTime"]
   :archived_at                 ["2024-01-02T03:04:05Z"]
   :deactivated_at              ["2024-01-02T03:04:05Z"]
   :collection_position         [1 2]
   :schedule                    ["0 0 0 * * ? *"]
   :content_type                ["application/json+vnd.prose-mirror"]
   :data_authority              ["unconfigured" "authoritative" "computed" "ingested"]
   :data_layer                  ["internal" "final" "hidden"]
   :data_source                 ["metabase-transform" "ingested" "unknown"]
   :display                     ["table" "bar" "pivot"]
   :effective_type              ["type/DateTime"]
   :embedding_type              ["static-legacy" "guest-embed"]
   :engine                      ["postgres" "mysql"]
   :entity_type                 ["entity/GenericTable"]
   :field_order                 ["database" "alphabetical" "custom" "smart"]
   :has_field_values            ["none" "list" "search" "auto-list"]
   :initial_sync_status         ["complete" "incomplete" "aborted"]
   :metadata_sync_schedule      ["0 22 * * * ? *"]
   :namespace                   ["snippets" "transforms"]
   :semantic_type               ["type/PK" "type/FK" "type/Category"]
   :timezone                    ["UTC"]
   :timestamp                   ["2024-01-02T03:04:05Z"]
   :ui_display_type             ["cron/raw" "cron/builder"]
   :visibility_type             ["normal" "details-only" "sensitive" "hidden" "retired"]})

(defn column-rules
  "The rules giving the [[column-values]] to the columns of each of `owners`, the names of entity schemas."
  [owners]
  (into {} (for [owner  owners
                 :when  (not= owner :metabase.osi.schema/external-osi-ai-context)
                 [k values] column-values]
             [[owner k] values])))

(defn- only-in [owner]
  (fn [ctx value] (if (contains? (:stack ctx) owner) (value) [{}])))

(defn- column-settings
  "The settings of each kind of column, by its JSON-encoded reference or name."
  [{:keys [named]} _value]
  (let [entries (named ::lib.schema.visualization/column-settings.entry)
        refs    (map json/encode (named ::lib.schema.visualization/column-settings.key.ref))
        names   (for [column (concat ["field" "segment" "a/b"] (map #(str "COLUMN_" %) (range)))]
                  (json/encode ["name" column]))]
    [(zipmap (concat refs names) (take (max (count entries) (count refs)) (cycle entries)))
     {}]))

(defn- node-path
  "How a document names the entity 0 of `model`."
  [model]
  (if (= model "Table")
    [{:model "Database", :id database} {:model "Schema", :id "PUBLIC"} {:model "Table", :id (peek table)}]
    [{:model model, :id (entity-id (u/lower-case-en model) 0)}]))

(defn- document-ast
  "A document with a card embed for each value of the attributes of a node, a link to each kind of entity, and text with
  marks, and an empty one."
  [{:keys [named]} _value]
  [{:type    "doc"
    :content (-> [{:type    "paragraph"
                   :content [{:type "text", :text "text", :marks [{:type "bold"}]}]}]
                 (into (for [attrs (named :metabase.documents.prose-mirror/node.attrs)]
                         {:type "cardEmbed", :attrs (-> (dissoc attrs :entityId :model :stored_result_id :host_data) (assoc :id (node-path "Card")))}))
                 (into (for [[link model] {"card" "Card", "dataset" "Card", "dashboard" "Dashboard", "table" "Table"}]
                         {:type "smartLink", :attrs {:entityId (node-path model), :model link, :label "text"}})))}
   {:type "doc"}])

(def ^:private link-ids
  "The id of the entity that a link card of each model links to."
  {"card"       (entity-id "card" 0)
   "collection" (entity-id "collection" 0)
   "dashboard"  (entity-id "dashboard" 0)
   "database"   database
   "dataset"    (entity-id "model" 0)
   "document"   (entity-id "document" 0)
   "table"      table})

(defn- finish-click-behavior
  "The click `behavior` whose target is of its link type."
  [{:keys [type linkType] :as behavior}]
  (let [link (when (= type "link") linkType)]
    (cond-> behavior
      (and (:targetId behavior) (= link "question"))  (assoc :targetId (entity-id "card" 0))
      (and (:targetId behavior) (= link "dashboard")) (assoc :targetId (entity-id "dashboard" 0))
      (not (#{"question" "dashboard"} link))          (dissoc :targetId)
      (not= link "dashboard")                         (dissoc :tabId))))

(def ^:private query-owner
  "The schema of the entity whose query takes every value. The others have [[smoke-query]] and [[smoke-native-query]], since all export, import,
  lint and normalize a query in the same way."
  :metabase.queries.schema/external-card)

(def smoke-query
  "An MBQL query that refers to other entities."
  {:database database
   :lib/type "mbql/query"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table table
               :filters      [["not-null" {} ["field" {} field]] ["segment" {} (entity-id "segment" 0)]]}]})

(def ^:private smoke-native-query
  "A native query that refers to another entity."
  {:database database
   :lib/type "mbql/query"
   :stages   [{:lib/type      "mbql.stage/native"
               :native        "SELECT * FROM {{#card}}"
               :template-tags [{:id           uuid
                                :name         "#card"
                                :display-name "Card"
                                :type         "card"
                                :card-id      (entity-id "card" 0)}]}]})

(defn largest
  "The `n` of `values` that take the most text."
  [n values]
  (take n (sort-by (comp - count pr-str) values)))

(defn- combined-stages
  "The lists of stages `values` as one MBQL query and one native query, with the rest of them in joins of the first."
  [values]
  (let [native?         #(= "mbql.stage/native" (:lib/type (first %)))
        [[query & mbql]
         [sql & natives]] (map (partial largest (count values)) [(remove native? values) (filter native? values)])
        joins           (for [stages (concat mbql natives)]
                          {:lib/type "mbql/join", :stages stages, :conditions [["=" {} ["field" {} field] ["field" {} field]]]})
        named           (fn [joins] (vec (map-indexed (fn [i join] (assoc join :alias (str "Join " (inc i)))) joins)))]
    [(update-in query [0 :joins] #(named (concat % joins)))
     sql]))

(defn- largest-of
  "A rule giving the `n` largest values, where another place covers the rest: a list, or an entity with a list."
  [n]
  (fn [_ctx value] (largest n (value))))

(defn- smallest-items
  "A rule giving the largest list with only its two smallest items, for a list that another place covers."
  [_ctx value]
  (for [items (largest 1 (value))]
    (vec (reverse (take-last 2 (largest (count items) items))))))

(def rules
  "The `:rules` of [[metabase-enterprise.serialization.test-util.covering/context]]."
  (merge id-rules
         (update-vals expression-leaves (partial below expression-boundaries))
         (update-vals legacy-leaves (partial below legacy-boundaries))
         {::lib.schema/stages                   (fn [{:keys [stack]} value]
                                                  (if-not (stack ::lib.schema.join/join)
                                                    (combined-stages (value))
                                                    [[{:lib/type "mbql.stage/mbql", :source-table table}]
                                                     [{:lib/type "mbql.stage/mbql", :source-card (entity-id "card" 0)}
                                                      {:lib/type "mbql.stage/mbql", :limit 1}]
                                                     [{:lib/type "mbql.stage/native", :native "SELECT 1"}]]))
          [query-owner :visualization_settings] (largest-of 1)
          [:metabase.actions.schema/external-action :visualization_settings] [{:map.region "text"}]
          [:metabase.actions.schema/external-action :parameters] smallest-items
          [:metabase.actions.schema/external-action :parameter_mappings] smallest-items
          [:metabase.dashboards.schema/external-dashboard :parameters] smallest-items
          [:metabase.warehouse-schema.schema/external-field :settings] [{:map.region "text"}]
          [:metabase.warehouse-schema.schema/external-field-user-settings :settings] [{:map.region "text"}]
          [:metabase.timeline.schema/external-timeline :icon] ["cake"]
          [:metabase.collections.schema/external-collection :type] ["instance-analytics" "tenant-specific-root-collection"
                                                                    "library-metrics" "library-dashboards" "library" "library-data"
                                                                    "remote-synced" "trash"]
          :metabase.transforms.schema/checkpoint-strategy (largest-of 2)
          [:metabase-enterprise.data-testing.schema/external-action-test :expectations] (largest-of 1)
          [:metabase-enterprise.data-testing.schema/external-measure-test :expectations] (largest-of 1)
          [:metabase-enterprise.data-testing.schema/external-segment-test :expectations] (largest-of 1)
          [:metabase-enterprise.data-testing.schema/external-transform-test :expectations] (largest-of 1)
          ::lib-be.schema/maybe-legacy-query    (fn [{:keys [named stack]} _value]
                                                  (if (stack query-owner) (named ::lib.schema/query) [smoke-query smoke-native-query]))
          ::lib.schema.common/options           (only-in clause-options-carrier)
          ::lib.schema.common/external-options  (only-in clause-options-carrier)
          ::lib.schema.ref/ref                  (fn [{:keys [named]} _value]
                                                  (into [] (mapcat named) [:mbql.clause/field :mbql.clause/expression :mbql.clause/aggregation]))
          ::lib.schema.order-by/order-by        (fn [{:keys [named]} _value]
                                                  (for [[direction k] [["asc" :mbql.clause/field] ["desc" :mbql.clause/expression] ["desc" :mbql.clause/aggregation]]]
                                                    [direction {} (first (named k))]))
          ::lib.schema.visualization/column-settings column-settings
          ::lib.schema.visualization/legacy-reference [["field" field nil]
                                                       ["field" "Field" {:base-type "type/Integer", :temporal-unit "day"}]
                                                       ["expression" "Expression 1"]
                                                       ["aggregation" 0]]
          ::lib.schema.visualization/link-card.entity (concat (for [[model id] link-ids] {:model model, :id id}) [{}])
          ::lib.schema.visualization/goal-value.reference [{:type "card", :id (entity-id "card" 0), :column "text"}
                                                           {:type "measure", :id (entity-id "measure" 0), :column "text"}]
          ::lib.schema.common/driver-native-form [[{:$limit 1}]]
          :metabase.documents.prose-mirror/ast                    document-ast
          :metabase.warehouses.schema/database.local-settings [{:persist-models-enabled true}]
          :metabase.channel.schema/test-details         []
          ::lib.schema.common/uuid              [uuid]
          ::lib.schema.expression.temporal/timezone-id ["UTC"]
          ::lib.schema.common/base-type         ["type/DateTime"]
          ::lib.schema.common/non-blank-string  ["text"]
          :mbql.clause/aggregation              [["aggregation" {} uuid]]
          :mbql.clause/expression               [["expression" {} "Expression 1"]]}))

(defn- distinct-by-name
  "A finisher numbering the value at `path` of each item."
  [path prefix]
  (fn [items] (vec (map-indexed (fn [i item] (assoc-in item path (str prefix " " (inc i)))) items))))

(defn- finish-stage
  "The MBQL `stage` with the expression and the aggregation its refs point at."
  [stage]
  (let [tags (set (filter string? (tree-seq coll? seq (dissoc stage :joins))))]
    (cond-> stage
      (and (tags "aggregation") (tags uuid) (seq (:aggregation stage)))
      (assoc-in [:aggregation 0 1 :lib/uuid] uuid)
      (and (tags "aggregation") (tags uuid) (empty? (:aggregation stage)))
      (assoc :aggregation [["count" {:lib/uuid uuid}]])
      (and (tags "Expression 1") (empty? (:expressions stage)))
      (assoc :expressions [["abs" {:lib/expression-name "Expression 1"} 1]]))))

(def finishers
  "The `:finishers` of [[metabase-enterprise.serialization.test-util.covering/context]]."
  {::lib.schema.expression/expressions     (distinct-by-name [1 :lib/expression-name] "Expression")
   ::lib.schema.join/joins                 (distinct-by-name [:alias] "Join")
   ::lib.schema.template-tag/template-tags (distinct-by-name [:name] "tag")
   ::lib.schema.visualization/click-behavior finish-click-behavior
   ::lib.schema/stage.mbql                 finish-stage})

(def ^:private shared-option-keys
  "The keys of `:metabase.lib.schema.common/options` that mean nothing to a clause other than a ref."
  #{:base-type :effective-type :semantic-type :database-type :name :display-name :lib/expression-name :lib/source-name
    :default :join-alias :temporal-unit :inherited-temporal-unit :lib/original-effective-type
    :source-field})

(def ^:private run-keys
  "The keys of a query and its stages that only running it adds."
  #{:cache-strategy :constraints :create-row :info :lib/stage-metadata :mbql? :middleware :parameters :pivot-cols
    :pivot-measures :pivot-rows :qp/table-name :settings :update-row :user-parameters :viz-settings})

(defn skip?
  "Whether the key `k` of the map schema `owner` is left out: the keys that only a running query has, those that an
  export never writes, and the shared options of the clauses other than [[clause-options-carrier]]."
  [owner k]
  (or (contains? #{:lib/uuid :lib/metadata :fk-field-id :lib/transformation-added-base-type} k)
      (and (contains? run-keys k)
           (contains? #{"metabase.lib.schema" "metabase.legacy-mbql.schema"} (some-> owner namespace)))
      (lib.schema.common/internal-key? k)
      (and (= "mbql.clause" (some-> owner namespace))
           (not= owner clause-options-carrier)
           (contains? shared-option-keys k))))

(defn- yaml-form [x]
  (cond
    (map? x)        (into {} (map (fn [[k v]] [(u/qualified-name k) (yaml-form v)])) x)
    (coll? x)       (mapv yaml-form x)
    (keyword? x)    (u/qualified-name x)
    :else           x))

(defn- kept?
  "Whether `decoded` holds everything `x` does."
  [x decoded]
  (cond
    (map? x)        (and (map? decoded) (every? (fn [[k v]] (and (contains? decoded k) (kept? v (get decoded k)))) x))
    (sequential? x) (and (sequential? decoded) (= (count x) (count decoded)) (every? true? (map kept? x decoded)))
    :else           (= x decoded)))

(defn validator
  "The predicate of the values, as YAML holds them, that `schema` decodes into a valid value without a loss."
  [schema]
  (let [decode (mc/decoder schema (mtx/transformer mtx/default-value-transformer {:name :normalize}))
        valid? (mr/validator schema)]
    (fn [x]
      (try
        (let [decoded (decode x)]
          (and (valid? decoded) (kept? (yaml-form x) (yaml-form decoded))))
        (catch Exception _ false)))))

(def candidates
  "The values to try for a schema whose values cannot be told from its form."
  ["text" (entity-id "any" 0) "2024-01-02" "2024-01-02T03:04:05Z" "03:04:05" "2024" "2024-01" "Z" "type/Text" "day"
   "UTC" "https://example.com" "user@example.com" "0 0 0 * * ? *" "1.0.0" "dist/index.js" "FK->" 1 ["any"] {}])

(def deprecated-clauses
  "Filters on the forms of a Field reference that legacy MBQL replaced, and with the spellings it did."
  (let [field-id ["field-id" field]]
    [["=" field-id 1]
     ["=" ["FIELD_ID" field] 1]
     ["not_null" ["field-literal" "Field" "type/Integer"]]
     ["NOT-NULL" ["datetime-field" field-id "day"]]
     ["not-null" ["datetime-field" field-id "as" "month"]]
     ["not-null" ["binning-strategy" field-id "num-bins" 10]]
     ["not-null" ["binning-strategy" field-id "default"]]
     ["not-null" ["joined-field" "Join" field-id]]
     ["not-null" ["fk->" field-id field-id]]
     ["not-null" ["field" field {}]]
     ["not-null" ["field" ["field" field nil] {:temporal-unit "day"}]]
     ["not-null" ["expression" "Expression 1" {}]]]))

(def ^:private mbql-like-data
  "Data that reads as MBQL: the names of columns and the values of filters that are the tags of clauses, and maps with
  the keys of a query."
  [["field" "date"]
   ["segment" "a/b"]
   ["metric" 1]
   ["dimension" ["field" 1 nil]]
   [["field" "Field"] ["segment" "Segment"]]
   {:database 1, :source-table 1, :card_id 1, :field ["field" 1 nil]}])

(defn- field-clause? [x]
  (and (vector? x) (= "field" (first x))))

(defn look-alikes
  "The data that reads as MBQL for the places below the schemas of `stack`: none among the clauses of a query, and no
  reference to a Field where a setting takes one."
  [stack]
  (cond
    (some stack [::lib.schema/filters ::lib.schema.join/conditions])
    []
    (stack ::lib.schema.visualization/column-name-or-ref)
    (remove field-clause? mbql-like-data)
    (some stack [::lib.schema.visualization/column-names-or-refs ::lib.schema.visualization/table.column-formatting-rule])
    (remove #(some field-clause? %) mbql-like-data)
    :else
    mbql-like-data))

(def options
  "The options of [[metabase-enterprise.serialization.test-util.covering/context]] for exported entities."
  {:rules rules, :finishers finishers, :skip? skip?, :validator validator, :candidates candidates
   :look-alikes look-alikes
   :boundaries (conj (into expression-boundaries legacy-boundaries) clause-options-carrier query-owner ::lib.schema.visualization/column-name-or-ref
                     ::lib.schema.visualization/column-names-or-refs
                     ::lib.schema.visualization/table.column-formatting-rule)})
