(ns metabase.filters.ask-ai.columns
  "The columns of a stage that Ask AI may show the model: the sent columns that the stage has and the current user may
  see, each with the operators that the filter bar offers for it and the backend can build, or, for a date column,
  Ask AI's own date operators."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.filters.ask-ai.dates :as ask-ai.dates]
   [metabase.filters.db :as filters.db]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.permissions.metric :as perms.metric]
   [metabase.query-permissions.core :as query-perms]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(mr/def ::prompt-column
  "A column that the model may see, with the Lib `:column` that its filters use."
  [:map {:closed true}
   [:key              :string]
   [:column           ::lib.schema.metadata/column]
   [:kind             [:enum :string :number :coordinate :boolean :date :datetime :default]]
   [:name             :string]
   [:table            [:maybe :string]]
   [:operators        [:sequential :string]]
   [:values           {:optional true} [:sequential :string]]
   [:values-complete? {:optional true} :boolean]])

(def ^:private max-listed-values
  "Limit the number of known values of a column in the prompt. A column with more values sends none."
  100)

(def ^:private listed-semantic-types
  "The semantic types of the text columns whose stored values may go to the model: columns with a fixed set of
  values."
  ;; Exact types, not `isa?` `:type/Category`: Name, Title, City and Company derive from it too, and their values can
  ;; name people or customers. State and Country are left out: the data sensitivity scan labels them PII on a table
  ;; of people.
  #{:type/Category :type/Enum :type/Source})

(defn- listed-type-and-sensitivity?
  [semantic-type data-sensitivity]
  (and (contains? listed-semantic-types semantic-type)
       ;; nil means never scanned; any label but `:PUBLIC` marks the field as sensitive
       (contains? #{nil :PUBLIC} data-sensitivity)))

(defn- may-list-values?
  [{:keys [kind column]}]
  (and (= :string kind)
       (listed-type-and-sensitivity? (:semantic-type column) (:data-sensitivity column))))

;; [[kind-operators]] and [[value-kind]] copy the filter Bar's operator rules: `getOperators` and `getValueKind` in
;; `frontend/src/metabase/querying/filters/components/QueryFilterBar/operators.ts`, and `getBooleanOperatorGroups` in
;; `booleans.ts` next to it. The Bar draws a clause as a pill only when its operator and its number of values fit those
;; rules, so the two copies must change together. `metabase.filters.ask-ai.columns-test` pins this copy.
(def ^:private kind-operators
  "The filter bar's operators for each kind of column, by the names it sends."
  {:string     #{"=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" "is-empty" "not-empty"}
   :number     #{"=" "!=" ">" ">=" "<" "<=" "between" "is-null" "not-null"}
   :coordinate #{"=" "!=" ">" ">=" "<" "<=" "between"}
   :boolean    #{"true" "false" "is-null" "not-null"}
   :default    #{"is-null" "not-null"}})

(def ^:private operator-order
  "The order of the operators in the prompt."
  ["=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" ">" ">=" "<" "<=" "between"
   "true" "false" "is-empty" "not-empty" "is-null" "not-null"])

(mu/defn value-kind :- [:enum :none :single :range :multi]
  "How many values `operator` takes: `:none`, `:single`, `:range` (two, the start first) or `:multi` (one or more)."
  [operator :- :string]
  (case operator
    "between"                                                    :range
    ("=" "!=")                                                   :multi
    ("is-empty" "not-empty" "is-null" "not-null" "true" "false") :none
    :single))

(defn- column-kind
  "The kind of `column` that decides its operators, as the filter bar decides it, or nil for a time column. A date
  column is `:date`, or `:datetime` when its values have a time."
  [column]
  (cond
    (lib.types.isa/date-without-time? column)     :date
    (lib.types.isa/date-or-datetime? column)      :datetime
    (lib.types.isa/boolean? column)               :boolean
    (lib.types.isa/temporal? column)              nil
    (lib.types.isa/coordinate? column)            :coordinate
    (lib.types.isa/numeric? column)               :number
    (lib.types.isa/string-or-string-like? column) :string
    :else                                         :default))

(defn- matched-columns
  "The column of `stage-columns` that each of `sent-columns` names, with the sent operators, in the sent order. A sent
  column that names none of them, or the same one as an earlier sent column, is left out."
  [query stage-number stage-columns sent-columns]
  (into []
        (comp (keep (fn [{:keys [column operators]}]
                      (when-let [matched (lib/find-matching-column query stage-number column stage-columns)]
                        {:column matched, :sent-operators (into #{} (map :operator) operators)})))
              (m/distinct-by :column))
        sent-columns))

(defn- queryable-implicit-join?
  "A predicate on a matched column: false for a column of a table that the query joins implicitly through a foreign key
  and that the current user may not query. The query check covers the tables that the query reads from."
  [query matched]
  ;; A hand-made query can name a column of a table that it doesn't read from, and nothing checks that table. This is
  ;; not a problem: the model can see the column's name, but no values, and the query can't return data of that table.
  (let [table-ids (into #{}
                        (comp (map :column)
                              (filter #(= :source/implicitly-joinable (:lib/source %)))
                              (keep :table-id))
                        matched)
        queryable (if (seq table-ids)
                    (query-perms/queryable-table-ids (mapv (fn [id] {:id id, :db_id (:database query)}) table-ids))
                    #{})]
    (fn [{:keys [column]}]
      (or (not= :source/implicitly-joinable (:lib/source column))
          (contains? queryable (:table-id column))))))

(defn- visible-in-sandbox?
  "A predicate on a matched column: false for a field that a column sandbox of the current user hides."
  [matched]
  (let [table-ids  (into #{} (comp (map :column) (filter :id) (keep :table-id)) matched)
        restricted (when (and (seq table-ids) (not api/*is-superuser?*))
                     (perms.metric/sandbox-restricted-fields table-ids))]
    (fn [{{field-id :id, table-id :table-id} :column}]
      (if-let [allowed (and field-id (get restricted table-id))]
        (contains? allowed field-id)
        true))))

(defn- listed-values
  "A map from a field id to `{:values strings, :complete? boolean}`, for each of `field-ids` whose values the current
  user may see, whose Field has a semantic type of [[listed-semantic-types]] and no data sensitivity label, and that
  has 1 to [[max-listed-values]] values. `:complete?` is false when the stored list was cut."
  [field-ids]
  (if (empty? field-ids)
    {}
    (let [fields (into []
                       (comp (filter :can_query)
                             ;; a model's column takes both from the model's saved metadata, which the model's author
                             ;; can change
                             (filter #(listed-type-and-sensitivity? (:semantic_type %) (:data_sensitivity %)))
                             ;; the value reader turns a Field into column metadata, which refuses the extra key
                             (map #(dissoc % :can_query)))
                       (t2/hydrate (filters.db/fields field-ids) :table :can_query))]
      (into {}
            (keep (fn [[field-id {:keys [values has_more_values]}]]
                    (let [values (into [] (comp (map #(if (sequential? %) (first %) %))
                                                (remove nil?)
                                                (map str))
                                       values)]
                      (when (<= 1 (count values) max-listed-values)
                        [field-id {:values values, :complete? (not has_more_values)}]))))
            (params.field-values/get-or-create-field-values-by-field-id! fields)))))

(defn- prompt-column
  "The prompt entry of `column`, without its key, or nil when the column has no operator that Ask AI can use."
  [query stage-number {:keys [column sent-operators]}]
  (when-let [kind (column-kind column)]
    (let [operators (if (#{:date :datetime} kind)
                      ;; the bar's date operators are shortcuts and pickers, whose values are not strings
                      ask-ai.dates/operators
                      (let [allowed (kind-operators kind)]
                        (filterv #(and (contains? allowed %) (contains? sent-operators %)) operator-order)))]
      (when (seq operators)
        (let [{:keys [long-display-name table]} (lib/display-info query stage-number column)]
          {:column    column
           :kind      kind
           :name      long-display-name
           :table     (:display-name table)
           :operators operators})))))

(mu/defn prompt-columns :- [:sequential ::prompt-column]
  "The columns of stage `stage-number` of `query` that the model may see, from `sent-columns`, the `:columns` of the
  request. Each is a map with the Lib `:column`, its prompt `:key` (`c0`, `c1`, ...), `:kind`, `:name`, `:table`,
  `:operators` and, for a text column of [[listed-semantic-types]] that no data sensitivity label marks, on the column
  and on its Field, and that has 1 to [[max-listed-values]] stored values, `:values` and `:values-complete?`.

  A date column gets Ask AI's date operators, whatever operators were sent for it. Leaves out a sent column that the
  stage does not have, a column of an implicitly joined table that the current user may not query, a field that a
  column sandbox hides, a time column, and any other column with no operator that the filter bar offers and Ask AI can
  build."
  [query        :- ::lib.schema/query
   stage-number :- :int
   sent-columns :- [:sequential [:map
                                 [:column    ::lib.schema.ref/ref]
                                 [:operators [:sequential [:map [:operator :string]]]]]]]
  (let [matched  (matched-columns query stage-number (lib/filterable-columns query stage-number) sent-columns)
        matched  (filterv (every-pred (queryable-implicit-join? query matched) (visible-in-sandbox? matched)) matched)
        columns  (into []
                       (comp (keep #(prompt-column query stage-number %))
                             (map-indexed (fn [i column] (assoc column :key (str "c" i)))))
                       matched)
        values   (listed-values (into #{} (comp (filter may-list-values?) (keep (comp :id :column))) columns))]
    (mapv (fn [column]
            (if-let [{:keys [complete?] :as listed} (get values (:id (:column column)))]
              (assoc column :values (:values listed), :values-complete? complete?)
              column))
          columns)))
