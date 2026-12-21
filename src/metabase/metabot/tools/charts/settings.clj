(ns metabase.metabot.tools.charts.settings
  "The number formats that the model gives a chart's columns, and the `:column_settings` they become.

  The model names a column of the query's results and the format to show it in.
  Each name is matched against the columns that the query returns, and each column's format goes into
  `:column_settings` under the key that the frontend gives the column: its name in the results, as `getColumnKey` in
  `frontend/src/metabase-lib/v1/queries/utils/column-key.ts` writes it.
  The chart, its link and the question saved from it all carry those settings, and the frontend draws the chart with
  them.

  A chart keeps the settings in its `:visualization_settings` in agent memory, beside its `:chart_type`.

  Working out a query's columns never runs it, and needs permission to run it.
  A column that permissions or a sandbox hide is neither matched nor named in an error.
  When the columns can't be worked out that way, as for a SQL query on a database whose driver would have to run it,
  each format is keyed by the name the model gave."
  (:require
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.core :as qp]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.quoting :as quoting]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Errors ------------------------------------------------------

(def ^:private max-listed-columns
  "The most column names an error lists."
  30)

(defn- column-list-text
  "The quoted `names`, the first [[max-listed-columns]] of them, joined for an error."
  [names]
  (if (empty? names)
    "none"
    (str (str/join ", " (map quoting/quoted (take max-listed-columns names)))
         (when (> (count names) max-listed-columns)
           (str " and " (- (count names) max-listed-columns) " more")))))

(tools/defrecoverable unknown-column!
  "A column format names a column that the query's results do not have, or that matches more than one of them."
  {:payload [:map {:closed true}
             [:column    :string]
             [:reason    [:enum :unknown :ambiguous]]
             [:available [:sequential :string]]]}
  [{:keys [column reason available]}]
  {:message  (str "The results have " (case reason :unknown "no column" :ambiguous "more than one column")
                  " named " (quoting/quoted column) ". "
                  "Their columns are: " (column-list-text available) ".")
   :recovery [{:uses #{}
               :text "Give the column its exact name from that list."}]})

(tools/defrecoverable column-needed!
  "A column format leaves out its column, and the results don't have exactly one numeric column for it to mean, other
  than breakouts and keys, or their columns can't be worked out.
  The payload's `available` is nil in that last case."
  {:payload [:map {:closed true}
             [:available [:maybe [:sequential :string]]]]}
  [{:keys [available]}]
  {:message  (str "A column format leaves out `column`, which only works when the results have one numeric column. "
                  (if available
                    (str "Their columns are: " (column-list-text available) ".")
                    "Their columns can't be worked out here."))
   :recovery [{:uses #{}
               :text "Name the column of each format."}]})

(tools/defrecoverable duplicate-column!
  "Two column formats name the same column."
  {:payload [:map {:closed true}
             [:column    :string]
             [:available [:maybe [:sequential :string]]]]}
  [{:keys [column available]}]
  {:message  (str "More than one column format names the column " (quoting/quoted column) "."
                  (when available
                    (str " The columns are: " (column-list-text available) ".")))
   :recovery [{:uses #{}
               :text "Give each column one format, with every setting it needs."}]})

(tools/defrecoverable non-numeric-column!
  "A column format names a column that doesn't hold numbers."
  {:payload [:map {:closed true}
             [:column  :string]
             [:numeric [:sequential :string]]]}
  [{:keys [column numeric]}]
  {:message  (str "The column " (quoting/quoted column) " doesn't hold numbers, so it can't be given a number format. "
                  "The numeric columns are: " (column-list-text numeric) ".")
   :recovery [{:uses #{}
               :text "Format a numeric column, or leave the format out."}]})

(tools/defrecoverable empty-column-format!
  "A column format sets neither a format nor a number of decimal places."
  {:payload [:map {:closed true}
             [:available [:maybe [:sequential :string]]]]}
  [{:keys [available]}]
  {:message  (str "A column format sets neither `format` nor `decimals`, so it changes nothing."
                  (when available
                    (str " The columns are: " (column-list-text available) ".")))
   :recovery [{:uses #{}
               :text "Set `format`, `decimals` or both, or leave the column out."}]})

(tools/defrecoverable query-not-permitted!
  "The current user may not run a chart's query, so its columns are not looked up for a column format."
  {:payload [:map {:closed true}]}
  [_]
  {:message  "This chart's query can't be run here, so its columns can't be given a format."
   :recovery [{:uses #{}
               :text "Leave the column formats out."}]})

;;; ----------------------------------------------- Columns ------------------------------------------------------

(defn- may-run?
  "Whether the current user may run `query`."
  [query]
  (try
    (query-perms/check-run-permissions-for-queries [query])
    true
    (catch clojure.lang.ExceptionInfo e
      (log/debug e "The current user may not run a chart's query")
      false)))

(defn- metadata-without-running?
  "Whether the driver of `query`'s database works out a query's columns without running it.
  A JDBC driver prepares the statement and reads its metadata, and the default implementation of
  [[driver/query-result-metadata]] runs the query for one row, which can be costly and isn't allowed when Metabot may
  not run SQL."
  [query]
  (try
    (isa? driver/hierarchy (driver.u/database->driver (:database query)) :sql-jdbc)
    (catch Exception e
      (log/debug e "Could not find the driver of a chart's query")
      false)))

(defn- query-processor-columns
  "The columns of `query` that the query processor works out, or nil when its driver would have to run the query."
  [query]
  (when (metadata-without-running? query)
    (try
      (not-empty (qp/result-metadata query))
      (catch Exception e
        (log/debug e "The query processor could not work out the columns of a chart's query")
        nil))))

(defn- lib-columns
  "The columns that the last stage of `query` returns, as lib works them out without the database, less the ones that
  permissions or a sandbox hide from the current user."
  [query]
  (try
    (some-> (not-empty (lib/returned-columns query))
            entity-details/permission-filter-columns
            not-empty)
    (catch Exception e
      (log/debug e "Lib could not work out the columns of a chart's query")
      nil)))

(defn- normalize-query
  [query]
  (try
    (not-empty (lib-be/normalize-query query))
    (catch Exception e
      (log/debug e "Could not normalize a chart's query to work out its columns")
      nil)))

(defn- result-columns
  "The columns that the normalized `query` returns, as lib column metadata under the names that its results give them,
  or nil when they can't be worked out without running it.
  An MBQL query's columns come from lib, as for [[metabase.metabot.tools.charts.fit]], and a native query's from the
  query processor.
  Throws [[query-not-permitted!]] when the current user may not run `query`."
  [query]
  (when query
    (when-not (may-run? query)
      (query-not-permitted! {}))
    (some-> (if (lib/native-only-query? query)
              (query-processor-columns query)
              (or (lib-columns query) (query-processor-columns query)))
            vec)))

(defn- numeric-column?
  [col]
  (and (lib.types.isa/numeric? col)
       (not (lib.types.isa/temporal? col))))

(defn- breakout-sourced?
  "Whether `col` comes from a breakout of `query`, in its last stage or an earlier one."
  [query col]
  (or (:lib/breakout? col)
      (try
        (boolean (lib/breakout-sourced? query col))
        (catch Exception _ false))))

(defn- measure-column?
  "Whether `col` is a numeric column that a format can mean when it names none: not a breakout or a key."
  [query col]
  (and (numeric-column? col)
       (not (breakout-sourced? query col))
       (not (isa? (:semantic-type col) :type/PK))
       (not (isa? (:semantic-type col) :type/FK))))

(defn- matching-columns
  "The columns of `cols` that `column-name` names: the ones with that name, or failing that the ones with that name in
  another letter case, or failing that the ones with that display name in any letter case.
  A database can change the letter case of a SQL alias, and the model can name a column as it was shown."
  [cols column-name]
  (let [lower (u/lower-case-en column-name)]
    (some not-empty
          [(filterv #(= column-name (:name %)) cols)
           (filterv #(= lower (u/lower-case-en (:name %))) cols)
           (filterv #(some-> (:display-name %) u/lower-case-en (= lower)) cols)])))

(defn- resolve-column
  "The column of `cols` that the column format `override` names, or the one numeric column that isn't a breakout or a
  key when it names none.
  With no `cols`, the columns of `query` couldn't be worked out, and a named column is taken as given.
  Throws a recoverable error when there is no such column, or more than one."
  [query cols {column-name :column}]
  (let [names (some->> cols (mapv :name))]
    (cond
      (and (nil? cols) (some? column-name))
      {:name column-name}

      (nil? cols)
      (column-needed! {:available nil})

      (some? column-name)
      (let [[col :as matches] (matching-columns cols column-name)]
        (case (count matches)
          0 (unknown-column! {:column column-name :reason :unknown :available names})
          1 col
          (unknown-column! {:column column-name :reason :ambiguous :available names})))

      :else
      (let [[col :as measures] (filterv #(measure-column? query %) cols)]
        ;; A database can give two columns one label, and the results then rename the second, so a settings key made
        ;; from that label would format the wrong column.
        (if (and (= 1 (count measures))
                 (= 1 (count (filter #(= (:name col) (:name %)) cols))))
          col
          (column-needed! {:available names}))))))

(defn- override->settings
  "The column settings of the column format `override` for the column `col`.
  Nil when it needs none: a percentage column that the frontend already shows as a percent needs no `percent` format
  of its own."
  [col {:keys [format decimals]}]
  (let [percent? (= "percent" format)]
    (not-empty
     (cond-> {}
       (and percent? (or (some? decimals)
                         (not (isa? (:semantic-type col) :type/Percentage))))
       (assoc :number_style "percent")
       (some? decimals)
       (assoc :decimals decimals)))))

(defn- normalize-override
  "The column format `override` with keyword keys, as the model's arguments can come with string keys."
  [override]
  (update-keys override (comp keyword u/->snake_case_en name)))

(defn column-settings
  "The `:column_settings` for the column formats `overrides`, which the model gave for the results of `query`: the
  settings of each column, by the key the frontend gives it.
  Nil when `overrides` is empty.

  Throws a recoverable error for a format that names no column of the results, or more than one, or a column that
  doesn't hold numbers, for two formats of one column, for a format that sets nothing, and for a query that the
  current user may not run."
  [query overrides]
  (when (seq overrides)
    (let [overrides (mapv normalize-override overrides)
          query     (normalize-query query)
          cols      (result-columns query)
          names     (some->> cols (mapv :name))
          _         (when (some #(and (nil? (:format %)) (nil? (:decimals %))) overrides)
                      (empty-column-format! {:available names}))
          resolved  (mapv #(resolve-column query cols %) overrides)]
      (when-let [col (some (fn [[col n]] (when (> n 1) col)) (frequencies resolved))]
        (duplicate-column! {:column (:name col) :available names}))
      (when-let [col (some #(when-not (or (nil? cols) (numeric-column? %)) %) resolved)]
        (non-numeric-column! {:column  (:name col)
                              :numeric (mapv :name (filter numeric-column? cols))}))
      (not-empty
       (into {}
             (keep (fn [[col override]]
                     (when-let [settings (override->settings col override)]
                       [(lib/column-name->column-settings-key (:name col)) settings])))
             (map vector resolved overrides))))))

;;; ----------------------------------------- Settings of a chart ------------------------------------------------

(defn- normalize-column-settings
  "The settings `column-settings` with string keys and keyword setting names.
  Settings that went through JSON, as those of a chart restored from an earlier turn, can come back with keyword keys
  and string setting names."
  [column-settings]
  (when (map? column-settings)
    (not-empty
     (into {}
           (keep (fn [[k settings]]
                   (when (map? settings)
                     [(u/qualified-name k) (update-keys settings keyword)])))
           column-settings))))

(defn chart-column-settings
  "The `:column_settings` of the chart `chart` from agent memory, or nil when it has none."
  [chart]
  (normalize-column-settings (get-in chart [:visualization_settings :column_settings])))

(defn merge-column-settings
  "The column settings `old` with `new` applied: each setting of a column in `new` replaces that setting of the column,
  and the rest are kept.
  Nil when the result is empty."
  [old new]
  (not-empty (merge-with merge (normalize-column-settings old) (normalize-column-settings new))))

(defn column-formats
  "The column formats of `column-settings` as the model gives them, for the model to read: `[{:column :format
  :decimals}]` for each column that has a number style or decimal places.
  Columns under a key other than a column name are left out."
  [column-settings]
  (into []
        (keep (fn [[k {:keys [number_style decimals]}]]
                (when-let [column-name (:column-name (lib/parse-column-settings-key k))]
                  (when (or number_style decimals)
                    (cond-> {:column column-name}
                      number_style (assoc :format number_style)
                      decimals     (assoc :decimals decimals))))))
        (normalize-column-settings column-settings)))
