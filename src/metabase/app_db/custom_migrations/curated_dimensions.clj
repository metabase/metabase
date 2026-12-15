(ns metabase.app-db.custom-migrations.curated-dimensions
  "Converts each dimension list stored in the earlier format, in `report_card.dimensions` and
  `report_card.dimension_mappings`, to a curated list in `report_card.curated_dimensions`: on every row whose
  `dimensions` is not NULL and whose `curated_dimensions` is NULL, whatever the row's type. The two old columns keep
  what they hold.

  Each stored dimension becomes one entry, in the same order and with the same id: its name, the keys that name its
  column (`column`, `fk`, `join-alias`), and its display name, description, default temporal unit and default flag.
  The copied column properties and the status are dropped; they are computed on read.

  The column key is found from stored data alone:

  | Column                                            | Source of the column key                                |
  |---------------------------------------------------|---------------------------------------------------------|
  | Of the Metric's table, or of a joined table       | The target Field's name, from `metabase_field`          |
  | Of the Card the Metric reads, or of a joined Card | The column's alias in that Card's `result_metadata`     |
  | Reached through a foreign key of the Metric       | The target Field's name, and the foreign key's: its     |
  |                                                   | Field's name, or its alias when it is a Card's column   |

  A dimension with no mapping, or whose target names no column that the Metric's query reads, gets its id as
  `column`, which names no column, so it stays orphaned. When nothing tells which columns the query reads, each key is
  built from names instead (see [[curated-dimensions]]).

  The column keys are those that [[metabase.lib-metric.dimension.curated/stored-dimensions->curated-dimensions]]
  finds, with the columns of the Metric's query taken from the app DB instead of from Lib, except in four cases:

  - A column of a join in a stage before the last is not found, so its dimension is orphaned.
  - A column of a Card whose metadata records no `lib/temporal-unit`, or no `lib/binning`, is not checked for it, so
    it keeps a dimension whose stored reference took another unit or binning, where Lib orphans it.
  - On a Metric on a Card whose `result_metadata` is NULL or empty, every key is built from names: no dimension gets
    the orphan key, and a column that the Card takes from a join gets its Field's name, where Lib names it after the
    join (`Products__ID`).
  - In a join to a Card whose `result_metadata` is NULL or empty, a target names a Field of the Card's table, so a
    column that the Card takes from a join of its own is orphaned, where Lib names it after that join and keeps it.

  The Lib functions it needs are copied here, each naming its original."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(def ^:private batch-size
  "The number of `report_card` rows converted at a time. A stored list can be large (the largest seen held 1,000
  dimensions in 660 KB), and a batch holds every list it reads in memory at once."
  10)

(defn- app-db-id?
  "Whether `x` is an id that an INTEGER `id` column can hold."
  [x]
  ;; H2 refuses an IN list on an INTEGER column that holds a larger number beside ids in range.
  (and (int? x) (<= 1 x Integer/MAX_VALUE)))

(defn- non-blank-string
  "`x` when it is a string that is not blank, else nil."
  [x]
  (when (and (string? x) (not (str/blank? x)))
    x))

;;; Field references, stored as JSON in MBQL 5 order (`["field", {opts}, id]`) or in the legacy order
;;; (`["field", id, {opts}]`).

(defn- ref-parts
  "`[tag opts id-or-name]` of `a-ref`, a clause written in MBQL 5 or legacy order, with `tag` lower-cased, or nil
  when `a-ref` is not a sequence of a tag and at least one more element."
  [a-ref]
  (when (and (sequential? a-ref) (>= (count a-ref) 2))
    (let [[tag x y] a-ref]
      (when (or (string? tag) (keyword? tag))
        (if (map? x)
          [(u/lower-case-en (name tag)) x y]
          [(u/lower-case-en (name tag)) (if (map? y) y {}) x])))))

(def ^:private ref-key-ignored-options
  "The options of a field reference that do not say which column it names."
  [:lib/uuid :effective-type :base-type :lib/transformation-added-base-type])

(defn- ref-key
  "A key for the field reference `a-ref` that is equal for two references that differ only in the
  [[ref-key-ignored-options]]. A copy of [[metabase.lib-metric.dimension/field-ref->key]] that also reads the legacy
  order."
  [a-ref]
  (when-let [[tag opts id-or-name] (ref-parts a-ref)]
    [tag (apply dissoc opts ref-key-ignored-options) id-or-name]))

;;; Stored queries, in MBQL 5 (`{"lib/type": "mbql/query", "stages": [...]}`) or in legacy MBQL
;;; (`{"type": "query", "query": {...}}`).

(defn- legacy-card-id
  "The Card id of a legacy `\"card__<id>\"` source table."
  [source-table]
  (when (string? source-table)
    (some-> (re-matches #"card__(\d+)" source-table) second parse-long)))

(defn- query-source
  "`{:source-table <id>, :source-card <id>}` of `stage`, a stage of a stored query or a legacy inner query."
  [{:keys [source-table source-card]}]
  {:source-table (when (int? source-table) source-table)
   :source-card  (or source-card (legacy-card-id source-table))})

(defn- query-stages
  "The stages of `query`, first to last, each as `{:source-table <id>, :source-card <id>, :joins [...], :breakout
  [...]}` with the joins as `{:alias <alias>, :source-table <id>, :source-card <id>}`. The source of a join is that of
  its first stage, which for a legacy join on a nested query is its innermost query."
  [query]
  (letfn [(join [a-join]
            (let [join-stages (cond
                                (seq (:stages a-join)) (:stages a-join)
                                (:source-query a-join) (legacy-stages (:source-query a-join))
                                :else                  [a-join])]
              (assoc (query-source (first join-stages)) :alias (:alias a-join))))
          (stage [a-stage]
            (assoc (query-source a-stage)
                   :joins    (mapv join (:joins a-stage))
                   :breakout (vec (:breakout a-stage))))
          (legacy-stages [inner-query]
            (if-let [source-query (:source-query inner-query)]
              (conj (legacy-stages source-query) (stage inner-query))
              [(stage inner-query)]))]
    (cond
      (seq (:stages query)) (mapv stage (:stages query))
      (map? (:query query)) (legacy-stages (:query query))
      :else                 [])))

;;; The stored values that the conversion reads: the JSON columns of a row, `metabase_field` rows, and the
;;; `result_metadata` of Cards.

(defn- json-value
  "The value of the JSON text `s`, or nil when `s` is NULL or blank. Throws when `s` is not JSON."
  [s]
  (when (non-blank-string s)
    (json/decode+kw s)))

(defn- json-objects
  "`value`, the parsed JSON of the column `column-name`, as a vector of objects, or nil when it is nil. Throws when it
  is not an array of objects."
  [column-name value]
  (when (some? value)
    (if (and (sequential? value) (every? map? value))
      (vec value)
      (throw (ex-info (str "`" column-name "` is not a JSON array of objects") {:column column-name})))))

(defn- stored-dimensions
  "The dimensions of the JSON text `s`, the `dimensions` of a row, or nil when `s` is NULL, blank or the JSON `null`.
  Throws when it is not a JSON array of objects, or when a dimension has no string id."
  [s]
  (let [dimensions (json-objects "dimensions" (json-value s))]
    (when-not (every? (comp string? :id) dimensions)
      (throw (ex-info "A dimension in `dimensions` has no string id" {})))
    dimensions))

(defn- parsed-row
  "A `report_card` row with `dimensions` and `dimension_mappings` parsed, and `:stages`, the stages of its query;
  `:dataset_query` stays the stored text. `:dimensions` is nil when the row stores no list. Throws when `dimensions`,
  `dimension_mappings` or `dataset_query` cannot be read."
  [row]
  (assoc row
         :dimensions         (stored-dimensions (:dimensions row))
         :dimension_mappings (or (json-objects "dimension_mappings" (json-value (:dimension_mappings row))) [])
         :stages             (query-stages (json-value (:dataset_query row)))))

(defn- visible-field?
  "Whether `field`, a `metabase_field` row, is a column that a query shows, as
  [[metabase.lib.metadata.protocols/active-column-pred]] decides."
  [field]
  (and field
       (not (false? (:active field)))
       (not (contains? #{"retired" "sensitive"} (:visibility_type field)))))

(defn- table-field?
  "Whether `field`, a `metabase_field` row, is a visible column of the table with `table-id`."
  [field table-id]
  (and (some? table-id)
       (visible-field? field)
       (= table-id (:table_id field))))

(defn- card-columns
  "The columns of `result-metadata`, the stored `result_metadata` of the Card with `card-id`, each with `::alias`,
  `::fk-field-id` and `::table-id`. A `result_metadata` that is not JSON is logged with the Card's id, and gives no
  columns."
  [card-id result-metadata]
  (let [value (try
                (json-value result-metadata)
                (catch Exception e
                  (log/warnf e "Cannot read the result_metadata of Card %s; Metric dimensions on it are keyed by names"
                             card-id)
                  nil))]
    (when (sequential? value)
      (into []
            (comp (filter map?)
                  ;; The alias is the one that Lib reads for a column of a source Card
                  ;; ([[metabase.lib.field.util/update-keys-for-col-from-previous-stage]]).
                  (map #(assoc %
                               ::alias       (or (:lib/desired-column-alias %) (:lib/source-column-alias %) (:name %))
                               ::fk-field-id (or (:fk_field_id %) (:fk-field-id %))
                               ::table-id    (or (:table_id %) (:table-id %)))))
            value))))

(defn- card-column
  "The column of `columns`, those of a Card, that `id-or-name` (the last element of a field reference) names. The
  candidates are the columns reached through the foreign key `fk-field-id`, or, when `fk-field-id` is nil, the columns
  reached through no foreign key. A Field id names the candidates with that Field id, and a string names the
  candidates with no Field id whose alias or name it is. When several candidates match, as in a model that joins a
  table twice, the one whose alias or name is `dimension-name` is taken, else the first."
  [columns fk-field-id id-or-name dimension-name]
  (let [candidates (filterv (fn [column]
                              (and (= fk-field-id (::fk-field-id column))
                                   (if (string? id-or-name)
                                     (and (nil? (:id column))
                                          (or (= id-or-name (::alias column)) (= id-or-name (:name column))))
                                     (= id-or-name (:id column)))))
                            columns)]
    (or (m/find-first #(or (= dimension-name (::alias %)) (= dimension-name (:name %))) candidates)
        (first candidates))))

;;; The conversion of one row.

(defn- orphan-key
  "The column key of a dimension whose target names no column that the Metric's query reads: its id names no column,
  so no other column takes its place."
  [dimension]
  {:column (:id dimension)})

(defn- names-only-key
  "The column key of `target` from the names of its Fields, for a Metric whose columns cannot be found. A copy of
  [[metabase.lib-metric.dimension.curated/target-column-key]]."
  [dimension target fields]
  (let [[_tag {:keys [source-field source-field-name join-alias source-field-join-alias]} id-or-name] (ref-parts target)
        field-name #(get-in fields [% :name])]
    (m/assoc-some {:column (or (if (string? id-or-name) id-or-name (field-name id-or-name))
                               (:name dimension)
                               (:id dimension))}
                  :fk         (when source-field
                                (or source-field-name (field-name source-field) (str "field-" source-field)))
                  :join-alias (or join-alias source-field-join-alias))))

(defn- same-bucketing?
  "Whether `column`, a Card's column, has the temporal unit and the binning that `opts`, the options of a reference to
  it, took from it. A column whose metadata records no `lib/temporal-unit`, or no `lib/binning`, is not checked for
  that key."
  [opts column]
  ;; Lib copies a column's unit and binning into each reference to it, so a stored reference matches only a column
  ;; that still has them. Without `lib/temporal-unit`, Lib may find the unit from other keys, so it is not checked.
  (and (or (not (contains? column :lib/temporal-unit))
           (= (:inherited-temporal-unit opts) (:lib/temporal-unit column)))
       (or (not (contains? column :lib/binning))
           (= (:lib/original-binning opts) (:lib/binning column)))))

(defn- card-column-key
  "`{:column <alias>}` for the column among `columns`, those of a Card, that the mapping target `target` names, or nil
  when no column matches it. A column does not match when the target's Field is known and not visible, or when its
  metadata records a temporal unit or a binning other than the one that the target took from it. A column with no
  alias takes the name of the target's Field."
  [columns {:keys [opts id-or-name field dimension-name]}]
  (when-let [column (card-column columns (:source-field opts) id-or-name dimension-name)]
    (when (and (same-bucketing? opts column)
               (or (nil? field) (visible-field? field)))
      (when-let [column-name (non-blank-string (or (::alias column) (:name field)))]
        {:column column-name}))))

(defn- fk-target-table-id
  "The id of the table that a foreign key points to. When `fk-column`, a Card's column for the foreign key, gives a
  target Field, the table of that Field in `fields`, or nil when it is not there; else the table of the target of
  `fk-field`, the foreign key's `metabase_field` row."
  [fields fk-field fk-column]
  (if-let [target-id (:fk_target_field_id fk-column)]
    (:table_id (get fields target-id))
    (:fk_target_table_id fk-field)))

(defn- field-foreign-key
  "`{:fk <name>, :table-id <id>}` for `fk-field`, the `metabase_field` row of a foreign key of a table: its name, and
  the table it points to. Nil when the Field is missing, inactive, retired or sensitive."
  [fk-field]
  (when (visible-field? fk-field)
    {:fk (:name fk-field), :table-id (:fk_target_table_id fk-field)}))

(defn- card-foreign-key
  "`{:fk <name>, :table-id <id>}` for a foreign key that is `fk-column`, a column of a Card, named `fk-name`; `fk-field`
  is the foreign key's `metabase_field` row. Nil when the column's metadata does not give it the semantic type
  `type/FK`."
  [fk-name fk-column fk-field fields]
  ;; Lib reaches no table through a Card's column of another semantic type
  ;; ([[metabase.lib.card/->card-metadata-column]]).
  (when (= "type/FK" (or (:semantic_type fk-column) (:semantic-type fk-column)))
    {:fk fk-name, :table-id (fk-target-table-id fields fk-field fk-column)}))

(defn- foreign-key
  "`{:fk <name>, :table-id <id>}` for a foreign key that the Metric's query reads: the `fk` of the column key of a
  column reached through it, and the table it points to. `opts` are the options of the field reference, and `fk-join`
  is the alias of the join that holds the foreign key (nil when no join does). Nil when the query reads no such
  foreign key."
  [{:keys [source-field source-field-name]} fk-join {:keys [source-table source-columns joins fields]}]
  (let [fk-field (get fields source-field)]
    (if fk-join
      (when-let [{:keys [table-id columns]} (get joins fk-join)]
        (if columns
          ;; Lib writes a reference through a foreign key in a join to a Card without `source-field-name`, and names
          ;; the foreign key after the last of the Card's columns for its Field.
          (when-let [column (if source-field-name
                              (card-column columns nil source-field source-field-name)
                              (last (filterv #(= source-field (:id %)) columns)))]
            (card-foreign-key (or source-field-name (::alias column)) column fk-field fields))
          (when (table-field? fk-field table-id)
            (field-foreign-key fk-field))))
      (if source-columns
        ;; Lib writes `source-field-name` into every reference through a foreign key of a source Card, and orphans one
        ;; without it.
        (when-let [column (when source-field-name
                            (m/find-first #(and (= source-field (:id %)) (= source-field-name (::alias %)))
                                          source-columns))]
          (card-foreign-key source-field-name column fk-field fields))
        (when (table-field? fk-field source-table)
          (field-foreign-key fk-field))))))

(defn- fk-column-key
  "The column key of the column that the mapping target `target` names, when the target reaches it through a foreign
  key: a column that a Card of the Metric's query takes through a foreign key of its own, else a column that the
  Metric reaches through a foreign key. The Metric reaches no column of a table that a column of its query already
  comes from."
  [{:keys [opts field], :as target} {:keys [source-columns joins query-table-ids], :as context}]
  (let [fk-join (or (:source-field-join-alias opts) (:join-alias opts))
        columns (if fk-join (:columns (get joins fk-join)) source-columns)]
    (or (when (and columns (not (:source-field-name opts)))
          (some-> (card-column-key columns target)
                  (m/assoc-some :join-alias fk-join)))
        (let [{:keys [fk table-id]} (foreign-key opts fk-join context)]
          ;; Lib offers no implicit join to such a table
          ;; ([[metabase.lib.metadata.calculation/implicitly-joinable-columns]]).
          (when (and fk
                     (not (contains? query-table-ids table-id))
                     (table-field? field table-id))
            (m/assoc-some {:column (:name field), :fk fk} :join-alias fk-join))))))

(defn- join-column-key
  "The column key of the column that the mapping target `target` names in the join with the alias `join-alias`, a
  join of the Metric's last stage: a column among the stored columns of a joined Card, else a Field of the table that
  the join, or its Card, reads."
  [join-alias {:keys [field], :as target} {:keys [joins]}]
  (when-let [{:keys [table-id columns]} (get joins join-alias)]
    (some-> (if columns
              (card-column-key columns target)
              (when (table-field? field table-id)
                {:column (:name field)}))
            (assoc :join-alias join-alias))))

(defn- column-key
  "The column key of `dimension` with the mapping target `target`, or nil when the target is not a field reference
  that names a column that the Metric's query reads.

  `context` holds what the Metric's query reads: `:source-table`, the table of its first stage, or `:source-columns`,
  the columns of the Card its first stage reads; `:joins`, each join of its last stage by alias, with the `:table-id`
  of the table or Card it joins and the stored `:columns` of a Card; `:query-table-ids`, the tables that the columns
  of its last stage come from; and `:fields`, the `metabase_field` rows by id."
  [dimension target {:keys [source-table source-columns fields], :as context}]
  (let [[tag opts id-or-name] (ref-parts target)
        field                 (when (int? id-or-name) (get fields id-or-name))
        target                {:opts opts, :id-or-name id-or-name, :field field, :dimension-name (:name dimension)}]
    (when (= "field" tag)
      (cond
        (:source-field opts) (fk-column-key target context)
        (:join-alias opts)   (join-column-key (:join-alias opts) target context)
        source-columns       (card-column-key source-columns target)
        :else                (when (table-field? field source-table)
                               {:column (:name field)})))))

(def ^:private hidden-temporal-units
  "The temporal units a user cannot pick for a dimension ([[metabase.lib-metric.projection/hidden-bucketing-options]])."
  #{:millisecond :second :second-of-minute :year-of-era})

(def ^:private time-units
  "A copy of [[metabase.lib.schema.temporal-bucketing/ordered-time-bucketing-units]]."
  [:millisecond :second :minute :hour :second-of-minute :minute-of-hour :hour-of-day])

(def ^:private date-units
  "A copy of [[metabase.lib.schema.temporal-bucketing/ordered-date-bucketing-units]]."
  [:day :week :month :quarter :year
   :day-of-week :day-of-month :day-of-year :week-of-year :month-of-year :quarter-of-year :year-of-era])

(defn- valid-temporal-unit?
  "Whether a user may pick `unit` for a column of `effective-type`. A copy of
  [[metabase.lib-metric.projection/valid-temporal-unit-for-type?]]."
  [effective-type unit]
  (let [column-type (some-> effective-type keyword)
        units       (cond
                      (isa? column-type :type/DateTime) (concat time-units date-units)
                      (isa? column-type :type/Date)     date-units
                      (isa? column-type :type/Time)     time-units
                      :else                             [])]
    (boolean (some #{unit} (remove hidden-temporal-units units)))))

(defn- table-prefixed-dimension
  "`dimension` with the display name of its group in front of its display name when it is a column of a joined
  table."
  [dimension]
  (if (= "connection" (get-in dimension [:group :type]))
    (assoc dimension :display-name (str (get-in dimension [:group :display-name])
                                        " - "
                                        (or (:display-name dimension) (:name dimension))))
    dimension))

(defn- breakout-match
  "`{:dimension-id <id>, :unit <unit>}` for the first of `breakouts` whose column a mapping of `mappings` targets,
  whatever the breakout's temporal unit and binning, or nil when no breakout maps to a dimension."
  [mappings breakouts]
  (let [key->dimension-id (u/index-by (comp ref-key :target) :dimension-id mappings)]
    (some (fn [breakout]
            (when-let [[tag opts id-or-name] (ref-parts breakout)]
              (let [unbucketed-opts (apply dissoc opts :temporal-unit :binning ref-key-ignored-options)]
                (when-let [dimension-id (key->dimension-id [tag unbucketed-opts id-or-name])]
                  {:dimension-id dimension-id
                   :unit         (some-> (:temporal-unit opts) keyword)}))))
          breakouts)))

(defn- with-breakout-default
  "`dimensions` with the default taken from a breakout: among the breakouts of the last of `stages`, the first that
  maps to a dimension makes that dimension the only default, with the breakout's temporal unit when a user may pick
  it. Unchanged when a dimension is already the default, or when no breakout maps to a dimension."
  [dimensions mappings stages]
  (if-let [{:keys [dimension-id unit]} (when-not (some :default dimensions)
                                         (breakout-match mappings (:breakout (peek stages))))]
    (mapv (fn [dimension]
            (if (= dimension-id (:id dimension))
              (cond-> (assoc dimension :default true)
                (and unit (valid-temporal-unit? (:effective-type dimension) unit))
                (assoc :default-temporal-unit (name unit)))
              dimension))
          dimensions)
    dimensions))

(defn- upgraded-24-dimensions
  "`dimensions` with the fixes of the `card_schema` upgrade to 24, for a Metric whose list is stored below that
  version."
  [dimensions mappings stages]
  (-> (mapv table-prefixed-dimension dimensions)
      (with-breakout-default mappings stages)))

(defn- curated-entry
  "The curated entry of `dimension`, a dimension stored in the earlier format, with the column key `dimension-key`. A
  name, display name or description that a curated entry cannot hold, such as a number or a blank display name, is
  left out; the name then comes from the column key."
  [{:keys [id description], dimension-name :name, :as dimension} dimension-key]
  (-> dimension-key
      (assoc :id   id
             :name (if (string? dimension-name) dimension-name (:column dimension-key)))
      (m/assoc-some :display-name          (non-blank-string (:display-name dimension))
                    :description           (when (string? description) description)
                    :default-temporal-unit (some-> (:default-temporal-unit dimension) name)
                    :default               (when (:default dimension) true))))

(defn- curated-dimensions
  "The curated dimension list for `dimensions` and `mappings`, a list stored in the earlier format, entry by entry as
  [[metabase.lib-metric.dimension.curated/stored-dimensions->curated-dimensions]] builds it. `context` is what
  [[column-key]] takes, plus `:columns-known?`, false when nothing tells which columns the Metric's query has. Each
  key is then built from names, without the check that gives a dimension the orphan key: from the names of the Fields
  of its target, else from the dimension's name, else from its id."
  [dimensions mappings {:keys [columns-known? fields], :as context}]
  ;; The first mapping of a dimension id is the one that counts.
  (let [id->target (u/index-by :dimension-id :target (reverse mappings))]
    (mapv (fn [dimension]
            (let [target (get id->target (:id dimension))]
              (curated-entry dimension
                             (if columns-known?
                               (or (when target
                                     (column-key dimension target context))
                                   (orphan-key dimension))
                               (names-only-key dimension target fields)))))
          dimensions)))

(defn- row-card-ids
  "The ids of the Cards that the query of the parsed `row` reads: the Card that its first stage reads, and each Card
  that a join of its last stage reads."
  [{:keys [stages]}]
  (into [(:source-card (first stages))]
        (map :source-card)
        (:joins (peek stages))))

(defn- query-table-ids
  "The ids of the tables that the columns of a Metric's last stage come from: `source-table`, the tables of
  `source-columns`, and those of `joins` (see [[column-key]])."
  [source-table source-columns joins]
  (into #{}
        (remove nil?)
        (concat [source-table]
                (map ::table-id source-columns)
                (mapcat (fn [{:keys [table-id columns]}]
                          (if columns (map ::table-id columns) [table-id]))
                        (vals joins)))))

(defn- row-context
  "The [[curated-dimensions]] context of the parsed `row`. `fields` are the `metabase_field` rows by id, and `cards`
  the Cards that a row of the batch reads, by id (see [[batch-cards]])."
  [{:keys [stages], :as row} fields cards]
  (let [source-table   (:source-table (first stages))
        source-columns (:columns (get cards (first (row-card-ids row))))
        joins          (u/index-by :alias
                                   (fn [{join-table :source-table, join-card :source-card}]
                                     (if join-card
                                       (get cards join-card {})
                                       {:table-id join-table}))
                                   (:joins (peek stages)))]
    {:columns-known?  (boolean (or source-table source-columns))
     :source-table    source-table
     :source-columns  source-columns
     :joins           joins
     :query-table-ids (query-table-ids source-table source-columns joins)
     :fields          fields}))

(defn- row-curated-dimensions
  "The curated list of the parsed `row`, a `report_card` row that stores a list in the earlier format. A Metric with a
  query whose list is stored below `card_schema` 24 first gets the fixes of that upgrade. `fields` are the
  `metabase_field` rows by id, and `cards` the Cards that a row of the batch reads, by id (see [[batch-cards]])."
  [{:keys [dimensions stages], mappings :dimension_mappings, card-schema :card_schema, card-type :type, :as row}
   fields
   cards]
  (let [below-24? (and (= "metric" card-type) (< card-schema 24) (seq stages))]
    (curated-dimensions (cond-> dimensions
                          below-24? (upgraded-24-dimensions mappings stages))
                        mappings
                        (row-context row fields cards))))

;;; A batch of rows: the app DB reads and the writes.

(defn- batch-cards
  "Each Card that the query of one of the parsed `rows` reads, by id, as `{:table-id <id>, :columns [...]}`: its
  `table_id`, and its [[card-columns]], or nil when it stores none."
  [rows]
  (let [ids (into #{} (comp (mapcat row-card-ids) (filter app-db-id?)) rows)]
    (if (empty? ids)
      {}
      (into {}
            (map (fn [{card-id :id, table-id :table_id, result-metadata :result_metadata}]
                   [card-id {:table-id table-id
                             :columns  (not-empty (card-columns card-id result-metadata))}]))
            (t2/query {:select [:id :table_id :result_metadata]
                       :from   [:report_card]
                       :where  [:in :id ids]})))))

(defn- batch-field-ids
  "The ids of the Fields that the conversion of the parsed `rows` reads: those of their mapping targets, and those
  that the columns of `cards` give as the target of a foreign key."
  [rows cards]
  (into #{}
        (filter app-db-id?)
        (concat (for [{mappings :dimension_mappings} rows
                      {:keys [target]}               mappings
                      :let  [[_tag {:keys [source-field]} id-or-name] (ref-parts target)]
                      id    [source-field id-or-name]]
                  id)
                (for [{:keys [columns]} (vals cards)
                      column            columns]
                  (:fk_target_field_id column)))))

(defn- batch-fields
  "The `metabase_field` rows with `ids`, by id, each with `:fk_target_table_id`, the table of the Field that its
  foreign key points to."
  [ids]
  (if (empty? ids)
    {}
    (u/index-by :id (t2/query {:select    [:f.id :f.name :f.table_id :f.active :f.visibility_type
                                           [:fk_target.table_id :fk_target_table_id]]
                               :from      [[:metabase_field :f]]
                               :left-join [[:metabase_field :fk_target] [:= :fk_target.id :f.fk_target_field_id]]
                               :where     [:in :f.id ids]}))))

(def ^:private row-columns
  [:id :type :card_schema :dataset_query :dimensions :dimension_mappings])

(defn- logging-failure
  "`(f row)`, or nil when it throws, which is logged with the Card id of `row`."
  [f row]
  (try
    (f row)
    (catch Exception e
      (log/warnf e "Cannot convert the dimension list that Card %s stores; it gets no curated list" (:id row))
      nil)))

(defn curated-lists
  "The curated list of each of `rows`, `report_card` rows with the [[row-columns]], by id. A row has no entry when it
  stores no list, when its `dimensions`, `dimension_mappings` or `dataset_query` cannot be read, or when its
  conversion throws; in the last two cases a warning names its Card id."
  [rows]
  (let [rows   (into [] (keep #(logging-failure parsed-row %)) rows)
        cards  (batch-cards rows)
        fields (batch-fields (batch-field-ids rows cards))]
    (into {}
          (keep (fn [{:keys [id dimensions], :as row}]
                  (when (some? dimensions)
                    (some->> (logging-failure #(row-curated-dimensions % fields cards) row)
                             (vector id)))))
          rows)))

(defn- convert-batch!
  "Convert the rows of `report_card` with an id above `after-id` that store a list in the earlier format and no curated
  list, at most [[batch-size]] of them. Returns the last id read, or nil when no row was left."
  [after-id]
  (let [rows      (t2/query {:select   row-columns
                             :from     [:report_card]
                             :where    [:and
                                        [:> :id after-id]
                                        ;; A row that already holds a curated list keeps it: an earlier run of this
                                        ;; migration, an edit or an import wrote it after the old list.
                                        [:= :curated_dimensions nil]
                                        [:<> :dimensions nil]]
                             :order-by [[:id :asc]]
                             :limit    batch-size})
        converted (curated-lists rows)]
    (doseq [[id curated-list] converted]
      (t2/query {:update :report_card
                 :set    {:curated_dimensions (json/encode curated-list)}
                 :where  [:= :id id]}))
    (:id (last rows))))

(defn migrate-up!
  "Convert each list stored in `report_card.dimensions` and `report_card.dimension_mappings` to
  `report_card.curated_dimensions`, on every row that holds no curated list. A row whose list cannot be read or
  converted is logged and gets none."
  []
  (loop [after-id 0]
    (when-let [last-id (convert-batch! after-id)]
      (recur last-id))))
