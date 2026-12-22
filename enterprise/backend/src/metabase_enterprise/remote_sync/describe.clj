(ns metabase-enterprise.remote-sync.describe
  "What changed in a synced entity since the last sync, for people: a few short lines, such as a question removed from
  a dashboard, a filter added to a question or a chart that changed, read from its entity at the last sync and now, so
  that whoever pushes the change, or reviews it in the repository, can tell what it does without reading its YAML.

  Each line is a `{:action :text}` map, `:action` being `add`, `remove` or `change`. The entities are those of
  serialization, which name the rows they use by entity id; `name-of`, a function of a model and an entity id, names
  those rows, or returns nil when it can't."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [metabase.util.i18n :refer [tru trun]]))

(set! *warn-on-reflection* true)

(defn- added [text] {:action "add" :text text})
(defn- removed [text] {:action "remove" :text text})
(defn- changed [text] {:action "change" :text text})

;;; ------------------------------------------------------ Names -------------------------------------------------------

(defn- humanize
  "The column or table name `s` as Metabase shows such a name by default, such as `Created At` for `CREATED_AT`."
  [s]
  (->> (str/split (str s) #"[_\s]+")
       (remove str/blank?)
       (map str/capitalize)
       (str/join " ")))

(defn- quoted
  "`s` in double quotes."
  [s]
  (str "\"" s "\""))

(defn- excerpt
  "The first line of the text `s`, cut to 40 characters."
  [s]
  (let [line (str/trim (or (first (str/split-lines (str s))) ""))]
    (if (> (count line) 40)
      (str (subs line 0 39) "…")
      line)))

(defn- names-list
  "The quoted `names`, the first three of them, then how many more there are."
  [names]
  (let [shown (str/join ", " (map quoted (take 3 names)))
        more  (- (count names) 3)]
    (if (pos? more)
      (str shown " " (trun "and {0} more" "and {0} more" more))
      shown)))

(defn- collection-label
  "The name of the collection with the entity id `eid` for people, the root collection when it is nil."
  [{:keys [name-of]} eid]
  (if eid
    (or (name-of :model/Collection eid) (tru "another collection"))
    (tru "Our analytics")))

(defn- card-name
  "The quoted name of the question with the entity id `eid`, or nil."
  [{:keys [name-of]} eid]
  (some-> (when (string? eid) (name-of :model/Card eid)) quoted))

(defn- display-name
  "The name of the visualization `display` for people."
  [display]
  (case display
    "table"       (tru "table")
    "bar"         (tru "bar chart")
    "line"        (tru "line chart")
    "area"        (tru "area chart")
    "row"         (tru "row chart")
    "pie"         (tru "pie chart")
    "scalar"      (tru "number")
    "smartscalar" (tru "trend")
    "combo"       (tru "combo chart")
    "scatter"     (tru "scatter plot")
    "waterfall"   (tru "waterfall chart")
    "funnel"      (tru "funnel")
    "map"         (tru "map")
    "pivot"       (tru "pivot table")
    "progress"    (tru "progress bar")
    "gauge"       (tru "gauge")
    "object"      (tru "detail view")
    "sankey"      (tru "Sankey chart")
    "boxplot"     (tru "box plot")
    (str display)))

;;; ---------------------------------------------------- Helpers -----------------------------------------------------

(def ^:private ignored-keys
  "The keys of entities whose changes people don't need to see: identity, bookkeeping, and what follows from other keys."
  #{:serdes/meta :serdes/resources :entity_id :created_at :updated_at :creator_id :slug :metabase_version
    :initially_published_at :last_used_at :last_viewed_at :view_count :dashboard_count :made_public_by_id
    :public_uuid :database_id :table_id :query_type :is_remote_synced :archived_directly :archive_operation_id})

(def ^:private common-keys
  "The keys [[common-changes]] describes, which every synced model may have."
  #{:name :description :collection_id :parent_id :archived :authority_level})

(defn- key-phrase
  "How a change names the key `k` of an entity."
  [k]
  (case k
    (:content :document) (tru "the content")
    :definition          (tru "the definition")
    :source              (tru "the source")
    :target              (tru "the target")
    :cache_ttl           (tru "caching")
    :collection_position (tru "the pinned position")
    :enable_embedding    (tru "embedding")
    :embedding_params    (tru "the embedding parameters")
    (str/replace (name k) "_" " ")))

(defn- other-changes
  "A change for each key of `before` or `after` that differs, but those of `handled` and those people don't need."
  [before after handled]
  (for [k     (distinct (concat (keys after) (keys before)))
        :when (and (not (handled k))
                   (not (common-keys k))
                   (not (ignored-keys k))
                   (not= (get before k) (get after k)))]
    (changed (tru "Changed {0}" (key-phrase k)))))

(defn- strip-uuids
  "`x` without the `:lib/uuid` of its clauses, which differ between clauses that are the same for people."
  [x]
  (walk/postwalk #(if (map? %) (dissoc % :lib/uuid) %) x))

(defn- pairs-by
  "The `[before after]` of each of the maps of `befores` and `afters` with the same `k`, nil on the side that lacks
  one: in the order of `afters`, then the maps only `befores` has."
  [k befores afters]
  (let [by-k   (into {} (map (juxt k identity)) befores)
        after? (into #{} (map k) afters)]
    (concat (for [a afters] [(get by-k (k a)) a])
            (for [b befores :when (not (after? (k b)))] [b nil]))))

(defn- reordered?
  "Whether the maps that both `befores` and `afters` have, by `k`, are in another order."
  [k befores afters]
  (let [common (set/intersection (into #{} (map k) befores) (into #{} (map k) afters))]
    (not= (filterv common (map k befores)) (filterv common (map k afters)))))

(defn- line-counts
  "How many lines the text `after` adds to the text `before`, and how many it removes, ignoring their order."
  [before after]
  (let [b (frequencies (str/split-lines (str before)))
        a (frequencies (str/split-lines (str after)))
        more (fn [x y] (reduce + 0 (for [[line n] x] (max 0 (- n (get y line 0))))))]
    [(more a b) (more b a)]))

;;; ----------------------------------------------------- Common -----------------------------------------------------

(defn- common-changes
  "The changes of the keys every synced model may have: its name, description, collection, and whether it is trashed
  or official."
  [ctx before after]
  (remove
   nil?
   [(when (not= (:name before) (:name after))
      (changed (tru "Renamed from {0} to {1}" (quoted (:name before)) (quoted (:name after)))))
    (let [b (:description before) a (:description after)]
      (cond
        (= b a)          nil
        (str/blank? b)   (added (tru "Added a description"))
        (str/blank? a)   (removed (tru "Removed the description"))
        :else            (changed (tru "Changed the description"))))
    (some (fn [k]
            (when (and (or (contains? before k) (contains? after k))
                       (not= (get before k) (get after k)))
              (changed (tru "Moved from {0} to {1}"
                            (collection-label ctx (get before k))
                            (collection-label ctx (get after k))))))
          [:collection_id :parent_id])
    (when (not= (boolean (:archived before)) (boolean (:archived after)))
      (if (:archived after)
        (removed (tru "Moved to the trash"))
        (added (tru "Restored from the trash"))))
    (when (not= (:authority_level before) (:authority_level after))
      (if (= "official" (:authority_level after))
        (added (tru "Marked as official"))
        (removed (tru "No longer marked as official"))))]))

;;; ----------------------------------------------------- Queries ----------------------------------------------------

(defn- column-name
  "The name of the first column the clause `x` uses, or nil."
  [x]
  (when (sequential? x)
    (case (first x)
      "field"      (let [ref (last x)]
                     (humanize (if (sequential? ref) (last ref) ref)))
      "expression" (str (last x))
      (some column-name x))))

(defn- table-name
  "The name of the table `table`, a serialized table reference, for people."
  [table]
  (humanize (if (sequential? table) (last table) table)))

(defn- source-label
  "The data the query stage `stage` starts from, for people."
  [ctx {:keys [source-table source-card]}]
  (cond
    source-table (table-name source-table)
    source-card  (or (card-name ctx source-card) (tru "another question"))))

(defn- aggregation-label
  "The aggregation `clause` for people, such as `Sum of Total`."
  [ctx [op opts & args]]
  (or (:display-name opts)
      (when (= "metric" op)
        (some->> (card-name ctx (first args)) (tru "Metric {0}")))
      (let [column  (some column-name args)
            op-name (case op
                      "count"       (tru "Count")
                      "cum-count"   (tru "Cumulative count")
                      "sum"         (tru "Sum")
                      "cum-sum"     (tru "Cumulative sum")
                      "avg"         (tru "Average")
                      "distinct"    (tru "Distinct values")
                      "min"         (tru "Minimum")
                      "max"         (tru "Maximum")
                      "median"      (tru "Median")
                      "stddev"      (tru "Standard deviation")
                      "var"         (tru "Variance")
                      "percentile"  (tru "Percentile")
                      "count-where" (tru "Count where")
                      "sum-where"   (tru "Sum where")
                      "share"       (tru "Share")
                      (humanize op))]
        (if column (tru "{0} of {1}" op-name column) op-name))))

(defn- temporal-unit
  "The temporal unit of the column clause `clause` for people, such as `month`, or nil."
  [[_ opts]]
  (some-> (:temporal-unit opts) name (str/replace "-" " ")))

(defn- breakout-label
  "The breakout `clause` for people, such as `Created At: Month`."
  [clause]
  (let [column (column-name clause)
        unit   (some-> (temporal-unit clause) str/capitalize)]
    (if (and column unit) (str column ": " unit) column)))

(defn- ref-label
  "The column the reference `target` of a clause of the query stage `stage` names, for people: one of its aggregations,
  by the id serialization keeps for clauses that others refer to, or else a column."
  [ctx stage target]
  (if (and (sequential? target) (= "aggregation" (first target)))
    (some #(when (= (last target) (get-in % [1 :lib/uuid])) (aggregation-label ctx %)) (:aggregation stage))
    (column-name target)))

(defn- order-by-label
  "The order-by `clause` of the query stage `stage` for people, such as `Total, descending`."
  [ctx stage [direction _ target]]
  (let [column (or (ref-label ctx stage target) (tru "a custom expression"))]
    (if (= "desc" direction)
      (tru "{0}, descending" column)
      (tru "{0}, ascending" column))))

(defn- join-label
  "The join `join` for people, by the table it joins or else its alias."
  [ctx join]
  (or (source-label ctx (first (:stages join)))
      (:alias join)
      (tru "another table")))

(defn- filter-value
  "The literal `x` of a filter for people, or nil when it isn't one."
  [x]
  (cond
    (string? x)               x
    (or (number? x) (boolean? x)) (str x)))

(defn- filter-label
  "The filter `clause` for people, such as `Total > 100`, or nil for one that isn't a column compared to literals."
  [[op _ target & args]]
  (let [column (column-name target)
        values (map filter-value args)]
    (when (and column (every? some? values))
      (let [listed (str/join ", " values)]
        (case op
          "="                (tru "{0} is {1}" column listed)
          "!="               (tru "{0} is not {1}" column listed)
          (">" "<" ">=" "<=") (str column " " ({">=" "≥" "<=" "≤"} op op) " " listed)
          "between"          (when (= 2 (count values))
                               (tru "{0} between {1} and {2}" column (first values) (second values)))
          "contains"         (tru "{0} contains {1}" column listed)
          "does-not-contain" (tru "{0} does not contain {1}" column listed)
          "starts-with"      (tru "{0} starts with {1}" column listed)
          "ends-with"        (tru "{0} ends with {1}" column listed)
          ("is-null" "is-empty")   (tru "{0} is empty" column)
          ("not-null" "not-empty") (tru "{0} is not empty" column)
          nil)))))

(defn- clause-changes
  "The changes between the clauses `befores` and `afters`, which match by `key-of`: a change, by `on-change` of the
  clauses before and after, for each key of a clause both sides have but that differs, and an add or a remove, by
  `on-add` or `on-remove` of the clause, for each key only one side has. Clauses that differ only by the ids
  serialization keeps for references are the same."
  [befores afters key-of {:keys [on-add on-remove on-change]}]
  (let [same?     (fn [xs] (let [stripped (set (map strip-uuids xs))] #(contains? stripped (strip-uuids %))))
        gone      (remove (same? afters) befores)
        new       (remove (same? befores) afters)
        gone-by   (group-by key-of gone)
        new-by    (group-by key-of new)]
    (concat (for [k (distinct (map key-of new))
                  :let [a (first (get new-by k))]]
              (if-let [b (first (get gone-by k))]
                (changed (on-change b a))
                (added (on-add a))))
            (for [k     (distinct (map key-of gone))
                  :when (not (contains? new-by k))]
              (removed (on-remove (first (get gone-by k))))))))

(defn- native?
  "Whether `stage` is a native query stage."
  [stage]
  (= "mbql.stage/native" (:lib/type stage)))

(defn- template-tags
  "The variables of the native query stage `stage` by name, which serialization lists and a query keys by name."
  [stage]
  (let [tags (:template-tags stage)]
    (if (map? tags)
      (update-keys tags name)
      (into {} (map (juxt :name identity)) tags))))

(defn- native-changes
  "The changes of the native query stage `before` to `after`: its SQL and its variables."
  [before after]
  (concat
   (when (not= (:native before) (:native after))
     (let [[plus minus] (line-counts (:native before) (:native after))]
       [(changed (tru "Edited the SQL (+{0} −{1} lines)" plus minus))]))
   (let [b        (template-tags before)
         a        (template-tags after)
         variable #(str "{{" % "}}")]
     (concat (for [[tag-name tag] a]
               (cond
                 (not (contains? b tag-name)) (added (tru "Added the variable {0}" (variable tag-name)))
                 (not= tag (get b tag-name))  (changed (tru "Changed the variable {0}" (variable tag-name)))))
             (for [tag-name (keys b) :when (not (contains? a tag-name))]
               (removed (tru "Removed the variable {0}" (variable tag-name))))))))

(def ^:private mbql-stage-keys
  "The keys of an MBQL query stage that [[mbql-changes]] describes one by one."
  #{:lib/type :source-table :source-card :joins :expressions :filters :aggregation :breakout :order-by :limit :fields})

(defn- filter-changes
  "The changes of the filters of the MBQL query stage `before` to `after`, matching filters by their column."
  [before after]
  (let [column  #(or (column-name %) (tru "a custom filter"))]
    (clause-changes (:filters before) (:filters after) column-name
                    {:on-add    #(if-let [label (filter-label %)]
                                   (tru "Added the filter {0}" label)
                                   (tru "Added a filter on {0}" (column %)))
                     :on-remove #(if-let [label (filter-label %)]
                                   (tru "Removed the filter {0}" label)
                                   (tru "Removed the filter on {0}" (column %)))
                     :on-change (fn [b a]
                                  (let [lb (filter-label b) la (filter-label a)]
                                    (if (and lb la)
                                      (tru "Changed the filter {0} to {1}" lb la)
                                      (tru "Changed the filter on {0}" (column a)))))})))

(defn- breakout-changes
  "The changes of the grouping of the MBQL query stage `before` to `after`, matching breakouts by their column."
  [before after]
  (clause-changes (:breakout before) (:breakout after) column-name
                  {:on-add    #(tru "Grouped by {0}" (breakout-label %))
                   :on-remove #(tru "Stopped grouping by {0}" (breakout-label %))
                   :on-change (fn [b a]
                                (let [ub (temporal-unit b) ua (temporal-unit a)]
                                  (if (and ub ua (not= ub ua))
                                    (tru "Changed the grouping by {0} from {1} to {2}" (column-name a) ub ua)
                                    (tru "Changed the grouping by {0}" (breakout-label a)))))}))

(defn- mbql-changes
  "The changes of the MBQL query stage `before` to `after`."
  [ctx before after]
  (let [[lb la] [(:limit before) (:limit after)]
        differ? (fn [k] (not= (strip-uuids (get before k)) (strip-uuids (get after k))))]
    (concat
     (when (not= (source-label ctx before) (source-label ctx after))
       [(changed (tru "Changed the data from {0} to {1}"
                      (or (source-label ctx before) (tru "nothing"))
                      (or (source-label ctx after) (tru "nothing"))))])
     (clause-changes (:joins before) (:joins after) #(join-label ctx %)
                     {:on-add    #(tru "Joined {0}" (join-label ctx %))
                      :on-remove #(tru "Removed the join with {0}" (join-label ctx %))
                      :on-change #(tru "Changed the join with {0}" (join-label ctx %2))})
     (clause-changes (:expressions before) (:expressions after) #(get-in % [1 :lib/expression-name])
                     {:on-add    #(tru "Added the custom column {0}" (quoted (get-in % [1 :lib/expression-name])))
                      :on-remove #(tru "Removed the custom column {0}" (quoted (get-in % [1 :lib/expression-name])))
                      :on-change #(tru "Changed the custom column {0}" (quoted (get-in %2 [1 :lib/expression-name])))})
     (filter-changes before after)
     (clause-changes (:aggregation before) (:aggregation after) #(aggregation-label ctx %)
                     {:on-add    #(tru "Added {0} to the summary" (aggregation-label ctx %))
                      :on-remove #(tru "Removed {0} from the summary" (aggregation-label ctx %))
                      :on-change #(tru "Changed {0} in the summary" (aggregation-label ctx %2))})
     (breakout-changes before after)
     (when (differ? :order-by)
       [(if (seq (:order-by after))
          (changed (tru "Sorted by {0}" (str/join "; " (map #(order-by-label ctx after %) (:order-by after)))))
          (removed (tru "Removed the sort")))])
     (cond
       (= lb la)  nil
       (nil? lb)  [(added (tru "Set a row limit of {0}" la))]
       (nil? la)  [(removed (tru "Removed the row limit of {0}" lb))]
       :else      [(changed (tru "Changed the row limit from {0} to {1}" lb la))])
     (when (differ? :fields)
       [(changed (tru "Changed which columns the query returns"))])
     (when (some differ? (remove mbql-stage-keys (distinct (concat (keys before) (keys after)))))
       [(changed (tru "Changed the query"))]))))

(defn- stage-changes
  "The changes of the query stage `before` to `after`."
  [ctx before after]
  (cond
    (and (native? before) (native? after)) (native-changes before after)
    (native? after)                        [(changed (tru "Converted the query to SQL"))]
    (native? before)                       [(changed (tru "Converted the query from SQL to the query builder"))]
    :else                                  (mbql-changes ctx before after)))

(defn- query-changes
  "The changes of the query `before` to `after`, stage by stage."
  [ctx before after]
  (let [sb (:stages before)
        sa (:stages after)]
    (if-not (and (sequential? sb) (sequential? sa))
      [(changed (tru "Changed the query"))]
      (concat
       (when (not= (:database before) (:database after))
         [(changed (tru "Changed the database from {0} to {1}" (:database before) (:database after)))])
       (cond
         (> (count sa) (count sb)) [(added (tru "Added a step to the query"))]
         (< (count sa) (count sb)) [(removed (tru "Removed a step from the query"))])
       (apply concat
              (map-indexed (fn [i [b a]]
                             (cond->> (stage-changes ctx b a)
                               (pos? i) (map #(update % :text (fn [text] (tru "Step {0}: {1}" (inc i) text))))))
                           (map vector sb sa)))))))

(defn- query-source
  "Where the query `query` gets its data, for people."
  [ctx {:keys [database stages]}]
  (let [stage (first stages)]
    (cond
      (native? stage) (tru "A SQL query on {0}" database)
      stage           (some->> (source-label ctx stage) (tru "Uses data from {0}")))))

;;; ------------------------------------------------------ Cards -----------------------------------------------------

(defn- setting-name
  "How a change names the visualization setting `k`, or nil for one people seldom tell apart."
  [k]
  (case (name k)
    "graph.dimensions"        (tru "x-axis")
    "graph.metrics"           (tru "y-axis")
    "graph.x_axis.title_text" (tru "x-axis title")
    "graph.y_axis.title_text" (tru "y-axis title")
    "graph.show_values"       (tru "data labels")
    "graph.series_order"      (tru "series order")
    ("graph.goal_value"
     "graph.show_goal")       (tru "goal line")
    "series_settings"         (tru "series settings")
    "stackable.stack_type"    (tru "stacking")
    "column_settings"         (tru "column formatting")
    "table.columns"           (tru "visible columns")
    "table.pivot"             (tru "pivoting")
    "card.title"              (tru "title")
    "card.description"        (tru "card description")
    "pie.dimension"           (tru "pie slices")
    "pie.metric"              (tru "pie measure")
    "scalar.field"            (tru "displayed field")
    nil))

(defn- settings-changes
  "The changes of the visualization settings `before` to `after`."
  [before after]
  (when (not= before after)
    (let [ks    (filter #(not= (get before %) (get after %)) (distinct (concat (keys before) (keys after))))
          names (distinct (keep setting-name ks))]
      [(changed (if (seq names)
                  (tru "Changed the chart settings: {0}" (str/join ", " names))
                  (tru "Changed the chart settings")))])))

(def ^:private card-keys
  "The keys of a card that [[card-changes]] describes."
  #{:type :display :dataset_query :visualization_settings :parameters :parameter_mappings :result_metadata})

(defn- card-changes
  "The changes of the card `before` to `after`, but those [[common-changes]] describes."
  [ctx before after]
  (let [query? (not= (:dataset_query before) (:dataset_query after))]
    (concat
     (when (not= (:type before) (:type after))
       [(changed (case (:type after)
                   "model"  (tru "Turned into a model")
                   "metric" (tru "Turned into a metric")
                   (tru "Turned into a question")))])
     (when (not= (:display before) (:display after))
       [(changed (tru "Changed the visualization from {0} to {1}"
                      (display-name (:display before))
                      (display-name (:display after))))])
     (when query?
       (or (seq (query-changes ctx (:dataset_query before) (:dataset_query after)))
           [(changed (tru "Changed the query"))]))
     (settings-changes (:visualization_settings before) (:visualization_settings after))
     ;; the parameters and the column metadata of a card follow from its query
     (when (and (not query?) (not= (:parameters before) (:parameters after)))
       [(changed (tru "Changed the parameters"))])
     (when (and (not query?) (not= (:result_metadata before) (:result_metadata after)))
       [(changed (tru "Updated the column metadata"))])
     (other-changes before after card-keys))))

;;; ---------------------------------------------------- Dashboards --------------------------------------------------

(defn- dashcard-label
  "How a change names the dashboard card `dashcard`, mid-sentence."
  [ctx {:keys [card_id visualization_settings]}]
  (if card_id
    (if-let [card (card-name ctx card_id)] (tru "question {0}" card) (tru "a question"))
    (let [text (:text visualization_settings)]
      (case (get-in visualization_settings [:virtual_card :display])
        "heading"     (if (str/blank? text) (tru "a heading") (tru "the heading {0}" (quoted (excerpt text))))
        "text"        (if (str/blank? text) (tru "a text card") (tru "the text card {0}" (quoted (excerpt text))))
        "link"        (tru "a link card")
        "action"      (tru "an action button")
        "iframe"      (tru "an iframe card")
        "placeholder" (tru "a placeholder")
        (tru "a card")))))

(defn- virtual?
  "Whether `dashcard` is a text card, heading, link or another card without a question."
  [dashcard]
  (nil? (:card_id dashcard)))

(def ^:private layout-keys
  [:row :col :size_x :size_y])

(defn- dashcard-changes
  "The changes of the cards of the dashboard `before` to `after`, `tab-name` naming its tabs by entity id when it has
  more than one."
  [ctx before after tab-name]
  (let [pairs (pairs-by :entity_id (:dashcards before) (:dashcards after))
        moved (filterv (fn [[b a]] (and b a (not= (select-keys b layout-keys) (select-keys a layout-keys)))) pairs)
        on-tab (fn [text dashcard]
                 (if-let [tab (some-> (:dashboard_tab_id dashcard) tab-name)]
                   (tru "{0} (tab {1})" text (quoted tab))
                   text))]
    (concat
     (mapcat (fn [[b a]]
               (cond
                 (nil? b) [(added (on-tab (tru "Added {0}" (dashcard-label ctx a)) a))]
                 (nil? a) [(removed (on-tab (tru "Removed {0}" (dashcard-label ctx b)) b))]
                 :else
                 (let [label (dashcard-label ctx a)]
                   (remove nil?
                           [(when (not= (:card_id b) (:card_id a))
                              (changed (tru "Replaced {0} with {1}" (dashcard-label ctx b) label)))
                            (when (and (not= (:dashboard_tab_id b) (:dashboard_tab_id a)) (:dashboard_tab_id a))
                              (changed (tru "Moved {0} to the tab {1}" label
                                            (quoted (or (tab-name (:dashboard_tab_id a)) (tru "another tab"))))))
                            (when (not= (:visualization_settings b) (:visualization_settings a))
                              (changed (if (virtual? a)
                                         (tru "Edited {0}" label)
                                         (tru "Changed how {0} looks on the dashboard" label))))
                            (when (or (not= (:parameter_mappings b) (:parameter_mappings a))
                                      (not= (:inline_parameters b) (:inline_parameters a)))
                              (changed (tru "Changed which filters apply to {0}" label)))
                            (when (not= (:series b) (:series a))
                              (changed (tru "Changed the series combined with {0}" label)))]))))
             pairs)
     (case (count moved)
       0 nil
       1 [(changed (tru "Moved or resized {0}" (dashcard-label ctx (second (first moved)))))]
       [(changed (tru "Moved or resized {0} cards" (count moved)))]))))

(defn- tab-changes
  "The changes of the tabs of the dashboard `before` to `after`."
  [before after]
  (concat
   (keep (fn [[b a]]
           (cond
             (nil? b)                  (added (tru "Added the tab {0}" (quoted (:name a))))
             (nil? a)                  (removed (tru "Removed the tab {0}" (quoted (:name b))))
             (not= (:name b) (:name a)) (changed (tru "Renamed the tab {0} to {1}" (quoted (:name b)) (quoted (:name a))))))
         (pairs-by :entity_id (:tabs before) (:tabs after)))
   (when (reordered? :entity_id (:tabs before) (:tabs after))
     [(changed (tru "Reordered the tabs"))])))

(defn- parameter-changes
  "The changes of the filters of the dashboard `before` to `after`."
  [before after]
  (concat
   (keep (fn [[b a]]
           (cond
             (nil? b)                       (added (tru "Added the filter {0}" (quoted (:name a))))
             (nil? a)                       (removed (tru "Removed the filter {0}" (quoted (:name b))))
             (not= (:name b) (:name a))     (changed (tru "Renamed the filter {0} to {1}" (quoted (:name b)) (quoted (:name a))))
             (not= (:default b) (:default a)) (changed (tru "Changed the default value of the filter {0}" (quoted (:name a))))
             (not= b a)                     (changed (tru "Changed the filter {0}" (quoted (:name a))))))
         (pairs-by :id (:parameters before) (:parameters after)))
   (when (reordered? :id (:parameters before) (:parameters after))
     [(changed (tru "Reordered the filters"))])))

(def ^:private dashboard-keys
  "The keys of a dashboard that [[dashboard-changes]] describes."
  #{:tabs :dashcards :parameters :width :auto_apply_filters})

(defn- dashboard-changes
  "The changes of the dashboard `before` to `after`, but those [[common-changes]] describes."
  [ctx before after]
  (let [tabs     (:tabs after)
        tab-name (if (> (count tabs) 1)
                   (into {} (map (juxt :entity_id :name)) (concat (:tabs before) tabs))
                   (constantly nil))]
    (concat
     (tab-changes before after)
     (dashcard-changes ctx before after tab-name)
     (parameter-changes before after)
     (when (not= (:width before) (:width after))
       [(changed (if (= "full" (:width after))
                   (tru "Made the dashboard full width")
                   (tru "Made the dashboard fixed width")))])
     (when (not= (boolean (:auto_apply_filters before)) (boolean (:auto_apply_filters after)))
       [(changed (if (:auto_apply_filters after)
                   (tru "Turned on auto-applying filters")
                   (tru "Turned off auto-applying filters")))])
     (other-changes before after dashboard-keys))))

;;; ------------------------------------------------------- API ------------------------------------------------------

(defn changes
  "What changed in the synced entity of `model` from `before`, its entity at the last sync, to `after`, its entity now,
  for people (see the namespace docstring); none when only what people don't need to see changed."
  [model before after name-of]
  (let [ctx {:name-of name-of}]
    (vec (concat (common-changes ctx before after)
                 (case model
                   :model/Card      (card-changes ctx before after)
                   :model/Dashboard (dashboard-changes ctx before after)
                   (other-changes before after #{}))))))

(defn creation
  "What the synced entity `entity` of `model`, new since the last sync, holds, for people, as [[changes]] describes a
  change."
  [model entity name-of]
  (let [ctx   {:name-of name-of}
        where #(collection-label ctx (:collection_id entity))]
    (vec
     (remove
      nil?
      (case model
        :model/Card
        [(added (case (:type entity)
                  "model"  (tru "New model in {0}" (where))
                  "metric" (tru "New metric in {0}" (where))
                  (tru "New {0} in {1}" (display-name (:display entity)) (where))))
         (some-> (query-source ctx (:dataset_query entity)) added)]

        :model/Dashboard
        (let [cards   (keep #(card-name ctx (:card_id %)) (:dashcards entity))
              filters (map :name (:parameters entity))]
          [(added (tru "New dashboard in {0}" (where)))
           (when (seq cards)
             (added (str (trun "Has {0} question:" "Has {0} questions:" (count cards))
                         " "
                         (str/join ", " (map str (take 3 cards)))
                         (when (> (count cards) 3)
                           (str " " (trun "and {0} more" "and {0} more" (- (count cards) 3)))))))
           (when (seq filters)
             (added (str (trun "Has {0} filter:" "Has {0} filters:" (count filters)) " " (names-list filters))))])

        :model/Collection
        [(added (if-let [parent (:parent_id entity)]
                  (tru "New collection in {0}" (collection-label ctx parent))
                  (tru "New collection")))]

        [(when (contains? entity :collection_id)
           (added (tru "New in {0}" (where))))])))))

(defn removal
  "Why the synced entity `entity`, which the app DB synced at the last sync, isn't synced any more, for people, as
  [[changes]] describes a change: `row`, its row of the app DB, is nil when it was deleted, and has `:archived?` when
  it was moved to the trash, and the `:collection` that holds it now otherwise."
  [entity row name-of]
  (let [ctx {:name-of name-of}]
    [(cond
       (nil? row)
       (removed (if (contains? entity :collection_id)
                  (tru "Deleted from {0}" (collection-label ctx (:collection_id entity)))
                  (tru "Deleted")))

       (:archived? row)
       (removed (tru "Moved to the trash"))

       (:collection row)
       (removed (tru "Moved to {0}, which isn''t synced" (:collection row)))

       :else
       (removed (tru "No longer synced")))]))
