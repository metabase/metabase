(ns metabase.formatter.impl
  "Provides functions that support formatting results data. In particular, customizing formatting for when timezone,
   column metadata, and visualization-settings are known. These functions can be used for uniform rendering of all
   artifacts such as generated CSV or image files that need consistent formatting across the board."
  (:require
   [clojure.pprint :refer [cl-format]]
   [clojure.string :as str]
   [hiccup.util]
   [metabase.appearance.core :as appearance]
   [metabase.formatter.datetime :as datetime]
   [metabase.formatter.duration :as duration]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.query-processor.streaming.common :as streaming.common]
   [metabase.types.core :as types]
   [metabase.util.currency :as currency]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.visualization-settings.ui-logic :as ui-logic]
   [potemkin :as p]
   [potemkin.types :as p.types])
  (:import
   (java.math RoundingMode)
   (java.text DecimalFormat DecimalFormatSymbols)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;; Fool Eastwood into thinking this namespace is used
(comment hiccup.util/keep-me)

(p/import-vars
 [datetime
  make-temporal-str-formatter
  temporal-string?])

(p.types/defrecord+ NumericWrapper [^String num-str ^Number num-value]
  hiccup.util/ToString
  (to-str [_] num-str)

  Object
  (toString [_] num-str))

(p.types/defrecord+ TextWrapper [^String text-str ^Object original-value]
  hiccup.util/ToString
  (to-str [_] text-str)

  Object
  (toString [_] text-str))

(defn- strip-trailing-zeroes
  [num-as-string decimal]
  (let [decimal (str decimal)]
    (if (str/includes? num-as-string decimal)
      (let [pattern (case decimal
                      "." #"\.?0+$"
                      "," #",?0+$"
                      (re-pattern (str (Pattern/quote decimal) "?0+$")))]
        (str/replace num-as-string pattern ""))
      num-as-string)))

(defn- digits-after-decimal
  ([value] (digits-after-decimal value "."))
  ([value decimal]
   (if (zero? value)
     0
     (let [val-string (-> (if (instance? java.math.BigDecimal value)
                            (.toPlainString ^BigDecimal value)
                            (str value))
                          (strip-trailing-zeroes (str decimal)))
           decimal-idx (str/index-of val-string decimal)]
       (min 20 (if decimal-idx
                 (- (count val-string) decimal-idx 1)
                 0))))))

(defn- sig-figs-after-decimal
  "Count the number of significant figures after the decimal point in a number.
   Examples:
     - 0.00123 -> 3 (counting 123)
     - 0.100 -> 1 (counting 1, ignoring trailing zeros)
     - 1.23 -> 2 (counting 23)
     - 1.0 -> 0 (no significant figures after decimal)"
  [value]
  (if (zero? value)
    0
    (let [;; Convert number to string with appropriate precision
          val-string (condp = (type value)
                       java.math.BigDecimal (.toPlainString ^BigDecimal value)
                       java.lang.Double (format "%.20f" value)
                       java.lang.Float (format "%.20f" value)
                       (str value))
          decimal-idx (str/index-of val-string ".")]
      (if decimal-idx
        (let [;; Get everything after the decimal point
              after-decimal (subs val-string (inc decimal-idx))
              ;; Find the first non-zero digit (1-9) in the decimal portion
              first-non-zero (when-let [match (re-find #"[1-9]" after-decimal)]
                               (str/index-of after-decimal match))]
          (if first-non-zero
            ;; Count all digits from first non-zero onwards, excluding trailing zeros
            (count (str/replace (subs after-decimal first-non-zero) #"0+$" ""))
            0))
        0))))

;; TODO: use `metabase.query-processor.streaming.common/viz-settings-for-col` here, it's
;; doing the same thing (unifying global settings, column settings, and viz-settings for the column.
;; perhaps that implementation needs to move here, or to a new `metabase.formatter.common` or something?
(defn number-formatter
  "Return a function that will take a number and format it according to its column viz settings. Useful to compute the
  format string once and then apply it over many values."
  [{:keys  [semantic_type effective_type base_type]
    col-id :id field-ref :field_ref col-name :name col-settings :settings :as col}
   viz-settings
   & [scalar?]]
  (let [global-type-settings (try
                               (streaming.common/global-type-settings col viz-settings)
                               (catch Exception _e
                                 (streaming.common/global-type-settings (dissoc col :base_type :effective_type) viz-settings)))
        ref-type             (first field-ref)
        col-id-or-name       (or col-id (second field-ref))
        column-settings      (merge
                              global-type-settings
                              (when (= :field ref-type)
                                (lib/column-settings-for-field-id viz-settings col-id-or-name))
                              (or (lib/column-settings-for-name viz-settings col-name)
                                  (lib/column-settings-for-name viz-settings col-id-or-name))
                              col-settings)
        global-settings      (streaming.common/viz-settings-for-col col viz-settings)
        ;; Shared with the XLSX export path so both agree on what counts as currency (GDGT-2398). The extra
        ;; viz-settings check covers a number-style set at the global/viz level rather than on the column itself.
        currency?            (or (streaming.common/currency-settings? column-settings)
                                 (= (:number_style viz-settings) "currency"))

        {number-separators  :number_separators
         number-style       :number_style
         currency-style     :currency_style
         currency-position  :currency_position
         duration-unit      :duration_unit
         duration-style     :duration_style
         duration-precision :duration_precision
         :keys              [decimals scale prefix suffix currency]} global-settings
        currency           (when currency?
                             (keyword (or currency "USD")))
        currency-label     (when currency?
                             (get-in currency/currency
                                     [currency (case currency-style
                                                 "code" :code
                                                 "name" :name_plural
                                                 "narrowSymbol" :symbol_native
                                                 :symbol)]))
        currency-after?    (or (= currency-style "name") (= currency-position "after"))
        integral?          (and (isa? (or effective_type base_type) :type/Integer) (integer? (or scale 1)))
        relation?          (isa? semantic_type :Relation/*)
        duration?          (= number-style "duration")
        percent?           (and (not duration?)
                                (or (isa? semantic_type :type/Percentage) (= number-style "percent")))
        scientific?        (= number-style "scientific")
        [decimal grouping] (or number-separators
                               (get-in (appearance/custom-formatting) [:type/Number :number_separators])
                               ".,")
        symbols            (doto (DecimalFormatSymbols.)
                             (cond-> decimal (.setDecimalSeparator decimal))
                             (cond-> grouping (.setGroupingSeparator grouping)))
        base               (cond-> (if (or scientific? relation?) "0" "#,##0")
                             (not grouping) (str/replace #"," ""))
        ;; A small cache of decimal-digits->formatter to avoid creating new ones all the time. This cache is bound by
        ;; the maximum number of decimal digits we can format which is 20 (constrained by `digits-after-decimal`).
        fmtr-cache         (volatile! {})
        format-decimal     (fn [scaled-value]
                             (let [decimals-in-value (digits-after-decimal scaled-value)
                                   decimal-digits    (cond
                                                       decimals    decimals ;; if user ever specifies # of decimals, use that
                                                       integral?   0
                                                       scientific? (min 2 (max decimals-in-value
                                                                               ;; Scientific representation can introduce its own decimal
                                                                               ;; digits even in integer numbers. Count how many integer
                                                                               ;; digits are in the number (but limit to 2).
                                                                               (int (Math/log10 (abs scaled-value)))))
                                                       currency?   (get-in currency/currency [currency :decimal_digits])
                                                       percent?    (min 2 decimals-in-value) ;; 5.5432 -> %554.32
                                                       :else       (if (>= (abs scaled-value) 1)
                                                                     (min 2 decimals-in-value) ;; values greater than 1 round to 2 decimal places
                                                                     (let [n-figs (sig-figs-after-decimal scaled-value)]
                                                                       (if (> n-figs 2)
                                                                         (max 2 (- decimals-in-value (- n-figs 2))) ;; values less than 1 round to 2 sig-dig
                                                                         decimals-in-value))))
                                   fmtr              (or (@fmtr-cache decimal-digits)
                                                         (let [fmt-str (cond-> base
                                                                         (not (zero? decimal-digits)) (str "." (apply str (repeat decimal-digits "0")))
                                                                         scientific?                  (str "E0"))
                                                               fmtr    (doto (DecimalFormat. fmt-str symbols) (.setRoundingMode RoundingMode/HALF_UP))]
                                                           (vswap! fmtr-cache assoc decimal-digits fmtr)
                                                           fmtr))]
                               (cond-> (.format ^DecimalFormat fmtr scaled-value)
                                 (and (not currency?) (not decimals))
                                 (strip-trailing-zeroes decimal))))]
    (fn [value]
      (if (number? value)
        (let [scaled-value (cond-> (* value (or scale 1))
                             percent?
                             (* 100))]
          (->NumericWrapper
           (let [inline-currency? (and currency?
                                       (or
                                        scalar?
                                        (false? (:currency_in_header column-settings))))
                 sb               (StringBuilder.)]
             ;; Using explicit StringBuilder to avoid touching the slow `clojure.core/str` multi-arity.
             (when prefix (.append sb prefix))
             (when (and inline-currency? (not currency-after?))
               (.append sb currency-label)
               (when (= currency-style "code")
                 (.append sb \space)))
             (.append sb (if duration?
                           (duration/format-duration scaled-value {:unit      duration-unit
                                                                   :style     duration-style
                                                                   :precision duration-precision
                                                                   :decimal   decimal
                                                                   :grouping  grouping})
                           (format-decimal scaled-value)))
             (when percent?
               (.append sb "%"))
             (when (and inline-currency? currency-after?)
               (.append sb (if (= currency-style "name") \space \u00a0))
               (.append sb currency-label))
             (when suffix (.append sb suffix))
             (str sb))
           value))
        value))))

(mu/defn format-scalar-number :- (ms/InstanceOfClass NumericWrapper)
  "Format a number `n` and return it as a NumericWrapper; this type is used to do special formatting in other
  `pulse.render` namespaces."
  ([n :- [:maybe number?]]
   (map->NumericWrapper (if n
                          {:num-str   (cl-format nil (if (integer? n) "~:d" "~,2f") n)
                           :num-value n}
                          {:num-str "" :num-value nil})))

  ([value        :- number?
    column       :- [:or :metabase.legacy-mbql.schema/legacy-column-metadata :metabase.lib.schema.metadata/lib-or-legacy-column]
    viz-settings :- [:maybe ::lib.schema.visualization/visualization-settings]]
   (let [fmttr (number-formatter column viz-settings true)]
     (fmttr value))))

(defn graphing-column-row-fns
  "Return a pair of `[get-x-axis get-y-axis]` functions that can be used to get the x-axis and y-axis values in a row,
  or columns, respectively."
  [card data]
  [(or (ui-logic/x-axis-rowfn card data)
       first)
   (or (ui-logic/y-axis-rowfn card data)
       second)])

(defn coerce-bignum-to-int
  "Graal polyglot system (not the JS machine itself, the polyglot system)
  is not happy with BigInts or BigDecimals.
  For more information, this is the GraalVM issue, open a while
  https://github.com/oracle/graal/issues/2737
  Because of this unfortunately they all have to get smushed into normal ints and decimals in JS land."
  [row]
  (for [member row]
    (cond
      ;; this returns true for bigint only, not normal int or long
      (instance? clojure.lang.BigInt member)
      (int member)

      ;; this returns true for bigdec only, not actual normal decimals
      ;; not the clearest clojure native function in the world
      (decimal? member)
      (double member)

      :else
      member)))

(defn row-preprocess
  "Preprocess rows.

  - Removes any rows that have a nil value for the `x-axis-fn`, or a nil or false value for the `y-axis-fn`
  - Normalizes bigints and bigdecs to ordinary sizes"
  [x-axis-fn y-axis-fn rows]
  (->> rows
       (filter (every-pred (comp some? x-axis-fn) y-axis-fn))
       (map coerce-bignum-to-int)))

(defn format-geographic-coordinates
  "Format longitude/latitude values as 0.00000000° N|S|E|W"
  [lon-or-lat v]
  (str (when (number? v)
         (let [v   (double v)
               dir (case lon-or-lat
                     :type/Latitude (if (neg? v) "S" "N")
                     :type/Longitude (if (neg? v) "W" "E")
                     nil)]
           (if dir
             (format "%.8f° %s" (Math/abs v) dir)
             v)))))

(defn- dictionary-formatter
  "Format dictionaries as json.
  The value if a dictionary is Clojure edn on the backend, but displays as JSON in
  When exporting, the map must be encoded as json so that exports match the app's output."
  [value]
  (cond-> value
    (not (string? value)) json/encode))

(defn- clickhouse-variant-or-dynamic?
  "Whether `col` is a ClickHouse `Variant` or `Dynamic` column. The match is case-sensitive, so the `VARIANT` columns of
  other databases, e.g. Snowflake, do not match."
  [col]
  (boolean (some->> (:database_type col) (re-find #"^(?:Variant\(|Dynamic\b)"))))

(mu/defn create-formatter
  "Create a formatter for a column based on its timezone, column metadata, and visualization-settings"
  ([timezone-id            :- [:maybe :string]
    col                    :- [:maybe [:or :metabase.legacy-mbql.schema/legacy-column-metadata :metabase.lib.schema.metadata/lib-or-legacy-column]]
    visualization-settings :- [:maybe ::lib.schema.visualization/visualization-settings]]
   (create-formatter timezone-id col visualization-settings true))
  ([timezone-id            :- [:maybe :string]
    col                    :- [:maybe [:or :metabase.legacy-mbql.schema/legacy-column-metadata :metabase.lib.schema.metadata/lib-or-legacy-column]]
    visualization-settings :- [:maybe ::lib.schema.visualization/visualization-settings]
    apply-formatting?      :- :boolean]
   (cond
     ;; a ClickHouse `Variant` or `Dynamic` value can be an array or a map, which is JSON in the app. `str` of it is not
     ;; JSON, and the driver gave such a value as JSON text before it converted it.
     (and apply-formatting? (clickhouse-variant-or-dynamic? col))
     (let [formatter (create-formatter timezone-id (dissoc col :database_type) visualization-settings apply-formatting?)]
       (fn [value]
         (if (or (instance? java.util.Map value)
                 (instance? java.util.List value))
           (json/encode value)
           (formatter value))))

     ;; for numbers, return a format function that has already computed the differences.
     ;; todo: do the same for temporal strings
     (and apply-formatting?
          #_{:clj-kondo/ignore [:deprecated-var]} (types/temporal-field? (select-keys col [:base_type :effective_type]))) ; legacy usage -- do not use going forward
     (datetime/make-temporal-str-formatter timezone-id col visualization-settings)

     (and apply-formatting? (isa? (:semantic_type col) :type/Coordinate))
     (partial format-geographic-coordinates (:semantic_type col))

     ;; todo integer columns with a unit
     (and apply-formatting?
          (or (isa? (:effective_type col) :type/Number)
              (isa? (:base_type col) :type/Number)))
     (number-formatter col visualization-settings)

     (or (isa? (:semantic_type col) :type/SerializedJSON)
         (isa? ((some-fn :effective_type :base_type) col) :type/Dictionary))
     dictionary-formatter

     (and apply-formatting? (isa? ((some-fn :effective_type :base_type) col) :type/JSON))
     (fn [value]
       (if (instance? java.util.Map value)
         (json/encode value)
         (->TextWrapper (str value) value)))

     :else
     (if apply-formatting?
       (fn [value]
         (->TextWrapper (str value) value))
       identity))))

(defn get-formatter
  "Returns a memoized fn that builds a column formatter (via [[create-formatter]]) for a column."
  [timezone settings format-rows?]
  (memoize
   (fn [column]
     (create-formatter timezone column settings format-rows?))))

(defn- pivot-inline-currency-col
  "Pivot exports render the currency symbol in the cell (matching the in-app pivot table), since pivot measures have no
  column header to carry it. Express that by forcing `currency-in-header` off for currency columns -- the
  override goes on the column's `:settings`, which wins [[number-formatter]]'s settings merge. Scoped to currency
  columns so non-currency columns are untouched."
  [col settings]
  (cond-> col
    (streaming.common/currency-settings? (streaming.common/viz-settings-for-col col settings))
    (assoc-in [:settings :currency_in_header] false)))

(defn- create-formatters
  "Value formatters for the columns at `indexes`; each formats a raw value via
  [[metabase.query-processor.streaming.common/format-value]] then the column's formatter."
  [columns indexes timezone settings format-rows?]
  (let [formatter-fn (get-formatter timezone settings format-rows?)]
    (mapv (fn [idx]
            (let [formatter (formatter-fn (pivot-inline-currency-col (nth columns idx) settings))]
              (fn [value]
                (formatter (streaming.common/format-value value)))))
          indexes)))

(mu/defn make-formatters :- [:map
                             [:row-formatters [:sequential ifn?]]
                             [:col-formatters [:sequential ifn?]]
                             [:val-formatters [:sequential ifn?]]]
  "Row/col/measure value formatters for a pivot export, keyed by `:row-formatters`/`:col-formatters`/`:val-formatters`.
  Shared by the CSV export and static-viz pivot render paths. `row-indexes`/`col-indexes`/`val-indexes` are column
  indexes into `columns`."
  [columns      :- [:sequential [:or :metabase.legacy-mbql.schema/legacy-column-metadata :metabase.lib.schema.metadata/lib-or-legacy-column]]
   row-indexes  :- [:maybe [:sequential :int]]
   col-indexes  :- [:maybe [:sequential :int]]
   val-indexes  :- [:maybe [:sequential :int]]
   settings     :- [:maybe ::lib.schema.visualization/visualization-settings]
   timezone     :- [:maybe :string]
   format-rows? :- :boolean]
  {:row-formatters (create-formatters columns row-indexes timezone settings format-rows?)
   :col-formatters (create-formatters columns col-indexes timezone settings format-rows?)
   :val-formatters (create-formatters columns val-indexes timezone settings format-rows?)})

(defn NumericWrapper?
  "Is `x` an instance of `NumericWrapper`?"
  [x]
  (instance? NumericWrapper x))

(defn TextWrapper?
  "Is `x` an instance of `TextWrapper`?"
  [x]
  (instance? TextWrapper x))
