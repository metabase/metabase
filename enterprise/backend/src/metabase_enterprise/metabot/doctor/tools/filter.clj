(ns metabase-enterprise.metabot.doctor.tools.filter
  "The doctor tool that reads how filters are set up: `filter_status`. It reads the filter settings of one column, the
  columns of one table whose settings change filters or the query builder, or the filters of one dashboard: where the
  values of each filter come from, and which cards and columns each filter is connected to.

  Its output holds the names and ids of dashboards, filters, cards, collections, tables and columns, the types and
  settings of columns and filters, and how many values a column has stored. It never holds a stored value, the value of
  a fixed list or the default value of a filter, or the query of a card. The settings reads change nothing: they store
  no values and do not query the warehouse."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.api.common :as api]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.metabot.tools.core :as tools]
   [metabase.parameters.custom-values :as custom-values]
   [metabase.parameters.params :as params]
   [metabase.util :as u]
   [metabase.warehouse-schema.core :as warehouse-schema]
   [metabase.warehouse-schema.field :as schema.field]))

(set! *warn-on-reflection* true)

(def ^:private max-filters
  "How many filters of a dashboard the tool lists."
  10)

(def ^:private max-columns
  "How many columns the tool lists, in a table or in the connections of one filter."
  20)

(def ^:private max-cards
  "How many cards the tool names for one connected column, and how many cards that are not connected."
  10)

;;; ------------------------------------------------- Errors ---------------------------------------------------

(tools/defrecoverable invalid-arguments!
  "The arguments do not name exactly one dashboard, table or column, or give `filter` or `column` without its parent."
  {:payload [:map {:closed true} [:problem [:enum :target :filter :column]]]}
  [{:keys [problem]}]
  {:message  (case problem
               :target "Give exactly one of `dashboard_id`, `table_id` and `field_id`."
               :filter "Give `filter` only with `dashboard_id`."
               :column "Give `column` only with `table_id`.")
   :recovery [{:uses #{"filter_status"} :text "Call `filter_status` again with the arguments fixed."}]})

(tools/defrecoverable selector-not-found!
  "No filter of the dashboard, or no column of the table, matches the `filter` or `column` argument."
  {:payload [:map {:closed true} [:kind [:enum :filter :column]]]}
  [{:keys [kind]}]
  {:message  (case kind
               :filter "No filter of this dashboard has this id, slug or name."
               :column "No column of this table has this name.")
   :recovery (case kind
               :filter [{:uses #{"filter_status"}
                         :text "Call `filter_status` with `dashboard_id` only to list the filters of the dashboard."}]
               :column [{:uses #{"filter_status"}
                         :text "Call `filter_status` with `table_id` only to list the columns with a setting."}
                        {:uses #{"read_resource"}
                         :text "Read the table with `read_resource` to see the names of its columns."}])})

;;; ------------------------------------------------- Columns --------------------------------------------------

(def ^:private filtering-labels
  "The labels of the Filtering setting, as the admin sees them in the table metadata."
  {:list "A list of all values" :search "Search box" :none "Plain input box"})

(def ^:private visibility-labels
  "The labels of the Visibility setting, as the admin sees them in the table metadata. `hidden` and `retired` have no
  label there."
  {:normal "Everywhere" :details-only "Only in detail views" :sensitive "Do not include"})

(defn- with-label [value labels]
  (let [value (some-> value keyword)]
    (str (name value) (when-let [label (get labels value)] (str " (\"" label "\")")))))

(defn- visibility-text
  "The Visibility `visibility-type`, with its label, and what it does when that is easy to take for a cause."
  [visibility-type]
  (str (with-label visibility-type visibility-labels)
       (when (= :details-only (some-> visibility-type keyword))
         ", which hides it only in the table of results: filters still offer it")))

(defn- column-name
  "The column with its schema and table, as [[doctor.common/qualified-name]] gives it."
  [{:keys [table_schema table_name name]}]
  (doctor.common/qualified-name table_schema table_name name))

(defn- filtering-set?
  "Whether the Filtering `has-field-values` was set by an admin: not empty, and not the `auto-list` of a scan."
  [has-field-values]
  (and (some? has-field-values) (not= :auto-list has-field-values)))

(defn- filtering-text [{:keys [has_field_values effective_has_field_values]}]
  (if (filtering-set? has_field_values)
    (with-label has_field_values filtering-labels)
    (str (if has_field_values "auto-list" "not set") ", so a filter shows "
         (with-label effective_has_field_values filtering-labels))))

(defn- not-listed-text
  "Why a scan stores no list of values for `field`, from its `reason`, as `stored-values-status` gives it."
  [{:keys [visibility_type base_type]} reason]
  (case reason
    :visibility  (str "its Visibility is " (name visibility_type))
    :preview-off "a sync turned off its values, as for long text or JSON"
    :type        (str "its type " (some-> base_type name) " has no list")
    :filtering   "its Filtering is not a list"))

(defn- stored-values-lines
  "The lines about the stored list of values of `field`. A list that is still stored after a change of a setting, as
  of Filtering to Plain input box, is not offered: Metabase offers stored values only of a column that is eligible."
  [field]
  (let [{:keys [ineligible-reason count has-more? updated-at last-used-at inactive?] :as status}
        (schema.field/stored-values-status field)
        offered? (and (:stored? status) (nil? ineligible-reason))]
    (concat
     [(cond
        (and (:stored? status) ineligible-reason)
        (str "Stored values: " count " from an earlier setting are still stored, but no filter offers them, because "
             (not-listed-text field ineligible-reason) ".")

        offered?
        (str "Stored values: " count (if has-more? ", the list was cut at its limit" ", the whole list")
             ". Updated " (doctor.common/format-time updated-at)
             ", last used " (doctor.common/format-time last-used-at) ".")

        (nil? ineligible-reason)
        (str "Stored values: none yet. Metabase stores them when a filter first asks for the list, or when an admin "
             "clicks \"Re-scan field\" for this column. Scheduled scans, and re-scans of the table or the database, "
             "skip a column that has no stored values.")

        :else
        (str "Stored values: none. A scan stores none, because " (not-listed-text field ineligible-reason) "."))]
     (when offered?
       [(str "Note: A filter offers the stored values. A value that came into the table after the update is not in the "
             "list until the column is scanned again.")])
     (when has-more?
       ["Note: Only the first values are in the list. The others show only when you search."])
     (when inactive?
       ["Note: Nobody used this list recently, so scheduled scans do not update it."]))))

(defn- field-lines
  "The filter settings of `field`, with its stored values."
  [{:keys [id table_id active base_type semantic_type fk_target_field_id visibility_type] :as field}]
  (concat
   [(str "Column: " (column-name field) " (field id " id ", table id " table_id ")"
         (if active ", active" ", not active: the newest sync did not find it"))
    (str "Type: " (some-> base_type name)
         (when semantic_type (str ", semantic type " (name semantic_type)))
         (when fk_target_field_id (str ", a foreign key to field id " fk_target_field_id)))
    (str "Filtering: " (filtering-text field))
    (str "Visibility: " (visibility-text visibility_type))]
   (when (= :sensitive visibility_type)
     ["Note: A column with the Visibility \"Do not include\" is not offered in the query builder. SQL can still read it."])
   (stored-values-lines field)))

(defn- odd-settings
  "The settings of `field` that change filters or the query builder, or nil when there is none."
  [{:keys [active visibility_type preview_display has_field_values effective_has_field_values]
    inferred :inferred_has_field_values}]
  (not-empty
   (cond-> []
     (not active)                           (conj "not active")
     (not= :normal visibility_type)         (conj (str "Visibility " (visibility-text visibility_type)))
     (false? preview_display)               (conj "values turned off by a sync")
     (and (filtering-set? has_field_values)
          (not= inferred effective_has_field_values))
     (conj (str "Filtering " (with-label has_field_values filtering-labels) ", where not set would give "
                (name inferred))))))

(defn- table-lines [table fields]
  (let [odd (keep (fn [field] (some->> (odd-settings field) (vector field))) fields)]
    (concat
     [(str "Table: " (doctor.common/qualified-name (:schema table) (:name table))
           " (id " (:id table)
           "), database id " (:db_id table) ", " (count fields) " columns")]
     (if (seq odd)
       (concat [(str "Columns with a setting that changes filters or the query builder (" (count odd) "):")]
               (doctor.common/capped-lines (for [[{:keys [id name]} settings] (sort-by (comp not :active first) odd)]
                                             (str "- " (doctor.common/quoted-name name) " (field id " id "): "
                                                  (str/join ", " settings)))
                                           max-columns
                                           "columns"))
       ["Columns with a setting that changes filters or the query builder: none"])
     ["To read one column, call again with field_id, or with table_id and column."])))

(defn- matches [text candidates & keyfns]
  (let [text (u/lower-case-en (str/trim text))]
    (some (fn [keyfn]
            (not-empty (filterv #(= text (some-> (keyfn %) u/lower-case-en)) candidates)))
          keyfns)))

(defn- table-status [table-id column]
  (let [table  (tools/with-entity {:kind :table :id table-id}
                 (api/check-404 (warehouse-schema/table table-id)))
        fields (schema.field/table-filter-settings table)]
    (if-not column
      (table-lines table fields)
      (let [found (matches column fields :name :display_name)]
        (case (count found)
          0 (selector-not-found! {:kind :column})
          1 (field-lines (first found))
          (doctor.common/candidate-lines "Columns that match:"
                                         (for [{:keys [id name display_name]} found]
                                           (str (doctor.common/quoted-name name) " (" (doctor.common/quoted-name display_name)
                                                ", field id " id ")"))
                                         "Call again with field_id."))))))

(defn- field-status [field-id]
  (field-lines (tools/with-entity {:kind :field :id field-id}
                 (api/check-404 (first (schema.field/filter-settings [field-id]))))))

;;; ------------------------------------------------ Dashboards ------------------------------------------------

(defn- data-cards
  "The cards of `dashboard` that show data, each as `[dashcard card]`: the card of each dashcard that is not text, a
  heading, a link or an action button, and the cards that the dashcard adds to its chart as series. The dashboard
  filters each card of a dashcard by its own mapping."
  [dashboard]
  (vec (for [dashcard (:dashcards dashboard)
             :when    (and (nil? (:action_id dashcard)) (:card dashcard))
             card     (cons (:card dashcard) (:series dashcard))]
         [dashcard card])))

(defn- filter-label [{:keys [id name type]}]
  (str (doctor.common/quoted-name name) " (id " (doctor.common/quoted-name id)
       (when type (str ", " (u/qualified-name type))) ")"))

(defn- default-text [{:keys [default]}]
  (if (or (nil? default) (and (coll? default) (empty? default))) "none" "set"))

(defn- mappings-of
  "The `[dashcard mapping]` pairs of the filter with `parameter-id` on the dashcards of `cards`, as [[data-cards]] gives
  them, as `{:live pairs :stale pairs}`. A mapping filters only the card of its dashcard that its card id names, the
  question of the dashcard or a series, as the dashboard runs each card with the mappings that name it. A `:stale`
  mapping names no card of its dashcard, as after its series question was deleted, and filters nothing."
  [cards parameter-id]
  (let [card-ids (update-vals (group-by (comp :id first) cards) #(set (map (comp :id second) %)))]
    (merge {:live [] :stale []}
           (group-by (fn [[dashcard {:keys [card_id]}]]
                       (if (contains? (card-ids (:id dashcard)) card_id) :live :stale))
                     (for [dashcard (m/distinct-by :id (map first cards))
                           mapping  (:parameter_mappings dashcard)
                           :when    (= parameter-id (:parameter_id mapping))]
                       [dashcard (cond-> (select-keys mapping [:parameter_id :target])
                                   (pos-int? (:card_id mapping)) (assoc :card_id (:card_id mapping)))])))))

(defn- connected-cards
  "The `[dashcard-id card-id]` of each card that the `:live` mapping `pairs` of a filter connect it to."
  [pairs]
  (into #{} (map (fn [[dashcard {:keys [card_id]}]] [(:id dashcard) card_id])) pairs))

(defn- stale-text
  "The `:stale` mapping `pairs` of a filter, as [[mappings-of]] gives them, as text, or nil when there is none."
  [pairs]
  (when (seq pairs)
    (str (count pairs) " " (u/format-plural (count pairs) "connection names" "connections name")
         " a question that is no longer on its card, so it filters nothing (dashcards "
         (str/join ", " (distinct (map (comp :id first) pairs))) ")")))

(defn- parameter-group
  "The part of the type of `parameter` before the slash, for example \"number\" of `number/=`."
  [parameter]
  (some-> (:type parameter) keyword ((some-fn namespace name))))

(defn- connected-to-sql-variable?
  "Whether one of the mapping `pairs` of a filter connects it to a basic SQL variable."
  [pairs]
  (boolean (some #(= :sql-variable (params/mapping-target-kind (:target (second %)))) pairs)))

(defn- input-box-widget?
  "Whether the widget of `parameter`, of a type with no picker of its own, is an Input box. When its
  `values_query_type` is not set, the dashboard also makes it an Input box when one of its mapping `pairs` connects it
  to a basic SQL variable."
  [parameter pairs]
  (or (custom-values/input-box? parameter)
      (and (nil? (:values_query_type parameter))
           (connected-to-sql-variable? pairs))))

(defn- no-list-widget
  "The widget of `parameter`, with the mapping `pairs`, as text when it never offers a list of values, else nil."
  [parameter pairs]
  (let [group (parameter-group parameter)]
    ;; `ParameterDropdownWidget.tsx` also picks these widgets by type, before it looks at the values query type
    (case group
      "date"          "a date picker"
      "temporal-unit" "a time grouping picker"
      "boolean"       "a true or false picker"
      (cond
        (input-box-widget? parameter pairs)
        "an Input box"

        ;; `ParameterDropdownWidget.tsx` gives a number filter a list only with the values query type `list`
        (and (= "number" group)
             (= :search (some-> (:values_query_type parameter) keyword)))
        "a plain number input"))))

(defn- suggests-fixed-list?
  "Whether the number input of `parameter`, with the mapping `pairs`, suggests the values of its fixed list. Only for a
  `parameter` that has a [[no-list-widget]]."
  [{:keys [values_source_type values_source_config isMultiSelect] :as parameter} pairs]
  (and (= "number" (parameter-group parameter))
       (= :static-list (some-> values_source_type keyword))
       (boolean (seq (:values values_source_config)))
       ;; `ParameterDropdownWidget.tsx` gives an Input box for a basic SQL variable a text box, which suggests nothing
       (or (= :search (some-> (:values_query_type parameter) keyword))
           (boolean isMultiSelect)
           (not (connected-to-sql-variable? pairs)))))

(defn- source-text
  "Where the values of `parameter`, with the mapping `pairs`, come from. A widget that offers no list offers no values,
  whatever the source, but a number input suggests the values of a fixed list."
  [{:keys [values_source_type values_source_config] :as parameter} pairs]
  (if-let [widget (no-list-widget parameter pairs)]
    (if (suggests-fixed-list? parameter pairs)
      (str "from a fixed list of " (count (:values values_source_config))
           " values, but only as suggestions in a number input, not as a dropdown list")
      (str "none, the widget is " widget
           (when values_source_type (str ", which does not use its values source " (name values_source_type)))))
    (case (some-> values_source_type keyword)
      nil          "from the connected columns"
      :static-list (str "from a fixed list of " (count (:values values_source_config)) " values")
      :card        (if-let [card-id (:card_id values_source_config)]
                     (let [{:keys [card fallback]} (custom-values/card-source-status values_source_config)]
                       (if-not card
                         (str "from question id " card-id ", which does not exist")
                         (str "from the question " (doctor.common/quoted-name (:name card)) " (id " card-id
                              "), in collection "
                              (if-let [collection-id (:collection_id card)] (str "id " collection-id) "\"root\"")
                              (case fallback
                                :archived        ", in the trash: the filter uses the connected columns instead"
                                :no-value-column (str ", whose query no longer returns the column of the values "
                                                      "source: the filter uses the connected columns instead")
                                nil))))
                     "from a question that is not set")
      (str "from " (name values_source_type)))))

(defn- dashboard-label [{:keys [id name]}]
  (str "Dashboard: " (doctor.common/quoted-name name) " (id " id ")"))

(defn- overview-lines [dashboard parameters cards]
  (concat
   [(str (dashboard-label dashboard) ", " (count parameters)
         " filters, " (count cards) " cards with data")]
   (for [{:keys [id values_query_type] :as parameter} (take max-filters parameters)
         :let [{:keys [live stale]} (mappings-of cards id)]]
     (str "- " (filter-label parameter) ": values " (source-text parameter live)
          (when values_query_type (str ", values query type " (name values_query_type)))
          ", default " (default-text parameter)
          ", connected to " (count (connected-cards live)) " of " (count cards) " cards"
          (some->> (stale-text stale) (str "; "))))
   [(doctor.common/more-line (count parameters) max-filters "filters")]
   (when (seq parameters)
     ["To see the cards and columns of one filter, call again with filter."])))

(defn- card-text [dashcard card]
  (str (doctor.common/quoted-name (:name card)) " (card id " (:id card) ", dashcard " (:id dashcard) ")"))

(defn- connection-lines
  "The columns that the mapping `pairs` of a filter connect it to: `:lines`, one per column with its settings and
  cards, and `:fields`, the filter settings of the columns."
  [pairs]
  (let [targets (params/dashcard-mapping-targets pairs)
        fields  (u/index-by :id (schema.field/filter-settings (vec (keep :field-id targets))))
        groups  (->> (map (fn [[dashcard] {:keys [field-id] :as target}]
                            (assoc target :field (get fields field-id) :card (card-text dashcard (:card target))))
                          pairs targets)
                     (group-by (fn [{:keys [field kind] target-name :column-name}]
                                 (if field [field] [kind target-name])))
                     vals
                     (sort-by (fn [[{:keys [field kind]}]]
                                [(if (= :list (:effective_has_field_values field)) 1 0) (str (if field :field kind))])))
        group-line (fn [[{:keys [field kind] target-name :column-name} :as entries]]
                     (let [cards (doctor.common/capped-lines (map :card entries) max-cards "cards")]
                       (str "- "
                            (if field
                              (str "Column " (column-name field) " (field id " (:id field)
                                   ", table id " (:table_id field)
                                   "): Filtering " (with-label (:effective_has_field_values field) filtering-labels)
                                   ", Visibility " (visibility-text (:visibility_type field))
                                   (when-not (:active field) ", not active"))
                              (case kind
                                :sql-variable "A basic SQL variable, no column"
                                :field-filter "A SQL field filter whose column is not found"
                                :expression   (str "The custom column " (doctor.common/quoted-name target-name)
                                                   " of the card, which is not a table column")
                                :column       (str "A column"
                                                   (some->> target-name doctor.common/quoted-name (str " "))
                                                   " that is not found in a table")
                                "A target that is not understood"))
                            ". Cards: " (str/join ", " cards))))]
    {:lines  (doctor.common/capped-lines (map group-line groups) max-columns "columns")
     :fields (vals fields)}))

(defn- filter-lines [dashboard {:keys [id slug filteringParameters] :as parameter} parameters cards]
  (let [{pairs :live stale :stale} (mappings-of cards id)
        connected    (connected-cards pairs)
        unconnected  (remove (fn [[dashcard card]] (connected [(:id dashcard) (:id card)])) cards)
        {:keys [lines fields]} (connection-lines pairs)
        limiting     (keep #(u/find-first-map parameters [:id] %) filteringParameters)
        no-list      (no-list-widget parameter pairs)]
    (concat
     [(dashboard-label dashboard)
      (str "Filter: " (filter-label parameter) (when slug (str ", slug " (doctor.common/quoted-name slug))))
      (str "Default: " (default-text parameter))
      (str "Values: " (source-text parameter pairs))
      (str "Values query type: " (if-let [query-type (:values_query_type parameter)]
                                   (name query-type)
                                   "not set"))
      (when (seq limiting)
        (str "Limited by the filters: " (str/join ", " (map filter-label (take 5 limiting)))))
      (str "Connected to " (count connected) " of " (count cards) " cards" (if (seq lines) ":" ""))]
     lines
     (when (seq unconnected)
       [(str "Not connected (" (count unconnected) "): "
             (str/join ", " (doctor.common/capped-lines (map #(apply card-text %) unconnected) max-cards "cards")))])
     (when-let [text (stale-text stale)]
       [(str "Note: " text ".")])
     (when (< 1 (count fields))
       ;; two foreign keys of one table to the same column can mean different things, such as created by and approved by
       [(if-let [key-id (when (apply distinct? (map :table_id fields))
                          (custom-values/pk-of-fk-pk-field-ids (map :id fields)))]
          (str "Note: The connected columns are foreign keys to the column with field id " key-id ", or that column: "
               "the usual way to connect one filter to cards on different tables.")
          "Note: The connected cards use different columns. A value of one column can be missing in the other.")])
     (when-not no-list
       (case (some-> (:values_source_type parameter) keyword)
         nil   (cond
                 (and (seq pairs) (empty? fields))
                 [(str "Note: The filter is connected to no table column, so with values from the connected columns it "
                       "shows no dropdown list.")]

                 (not-every? #(= :list (:effective_has_field_values %)) fields)
                 [(str "Note: With values from the connected columns, a filter shows a dropdown list only when every "
                       "connected column has the Filtering \"A list of all values\".")])
         :card [(str "Note: A signed-in person who cannot view the collection of the source question does not get its "
                     "list. Public links and guest or static embeds skip that check.")]
         nil)))))

(defn- dashboard-status [dashboard-id selector]
  (let [dashboard  (tools/with-entity {:kind :dashboard :id dashboard-id}
                     (api/check-404 (dashboard/dashboard-with-cards dashboard-id)))
        parameters (vec (:parameters dashboard))
        cards      (data-cards dashboard)]
    (cond
      selector
      (let [found (matches selector parameters :id :slug :name)]
        (case (count found)
          0 (selector-not-found! {:kind :filter})
          1 (filter-lines dashboard (first found) parameters cards)
          (doctor.common/candidate-lines "Filters that match:" (map filter-label found) "Call again with the filter id.")))

      (= 1 (count parameters))
      (filter-lines dashboard (first parameters) parameters cards)

      :else
      (overview-lines dashboard parameters cards))))

;;; --------------------------------------------------- Tool ---------------------------------------------------

(defn- filter-status
  "The filter settings that `args` asks for, as text for the model."
  [{:keys [dashboard_id table_id field_id] selector :filter column :column}]
  (when-not (= 1 (count (filter some? [dashboard_id table_id field_id])))
    (invalid-arguments! {:problem :target}))
  (when (and selector (not dashboard_id))
    (invalid-arguments! {:problem :filter}))
  (when (and column (not table_id))
    (invalid-arguments! {:problem :column}))
  (str/join "\n" (remove nil? (cond
                                dashboard_id (dashboard-status dashboard_id selector)
                                table_id     (table-status table_id column)
                                :else        (field-status field_id)))))

(defrecord FilterStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "filter_status"
     :description (str "Read how filters are set up. With field_id: a column's Filtering and Visibility settings and "
                       "its stored values (how many, and when they were updated, never the values). With table_id: "
                       "the columns whose settings change filters or the query builder, also hidden ones. With "
                       "dashboard_id: the filters of a dashboard, where their values come from, and which cards and "
                       "columns each one is connected to. Call this when a filter shows no list, wrong or missing "
                       "values, or does not filter a card, or a column is missing in the query builder, before you "
                       "ask the admin how it is set up.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:dashboard_id {:optional true}
                    [:maybe [:int {:min 1 :description "The id of a dashboard, to read its filters."}]]]
                   [:filter {:optional true}
                    [:maybe [:string {:min 1 :description "With dashboard_id: the id, slug or name of one filter."}]]]
                   [:table_id {:optional true}
                    [:maybe [:int {:min 1 :description "The id of a table, to read the settings of its columns."}]]]
                   [:column {:optional true}
                    [:maybe [:string {:min 1 :description "With table_id: the name of one column."}]]]
                   [:field_id {:optional true}
                    [:maybe [:int {:min 1 :description "The id of one column."}]]]]})
  (handle [_ args _ctx]
    (doctor.common/tool-output (filter-status args))))

(def filter-status-tool
  "The `filter_status` tool."
  (->FilterStatusTool))
