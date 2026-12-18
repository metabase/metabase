(ns ^{:added  "0.46.0"} metabase.util.honey-sql-2
  "Honey SQL 2 utilities and extra registered functions/operators."
  (:refer-clojure
   :exclude
   [+ - / * abs mod inc dec cast concat format second])
  (:require
   #?@(:clj
       ([potemkin.types :as p.types])
       :cljs
       ([goog.string :as gstring]
        [goog.string.format]))
   [clojure.string :as str]
   [honey.sql :as sql]
   [honey.sql.protocols :as sql.protocols]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

#?(:clj (set! *warn-on-reflection* true))

(def ^:private format*
  "`clojure.core/format`, which ClojureScript does not have, and which this namespace shadows."
  #?(:clj clojure.core/format :cljs gstring/format))

(defn assert-map-or-nil!
  "`honeysql`, a Honey SQL query or conditions map (or nil), to pass to a Toucan 2 call such as `t2/select` after the
  model. Throws for anything else.

  The `:metabase/t2-implicit-pk` linter accepts a call to this where it would otherwise ask for `:id`."
  [honeysql]
  (when-not (or (nil? honeysql) (map? honeysql))
    (throw (ex-info "Expected a Honey SQL map" {:value honeysql})))
  honeysql)

;;; `[:inline <clojure.lang.Ratio>] should emit something wrapped in parens. Because otherwise the result could be
;;; something unintended. e.g.
;;;
;;;    [:/ 4 (/ 1 3)] => 4 / 1 / 3
;;;
;;; is a different result than
;;;
;;;    [:/ 4 (/ 1 3)] => 4 / (1 / 3)
;;;
;;; See #28354
#?(:clj
   (extend-protocol sql.protocols/InlineValue
     clojure.lang.Ratio
     (sqlize [this]
       (let [numerator   (.numerator ^clojure.lang.Ratio this)
             denominator (.denominator ^clojure.lang.Ratio this)]
         (format* "(%d.0 / %d.0)" numerator denominator)))))

#?(:cljs
   (defn- double-text
     "The text of the double `n` as `Double.toString` writes it on the JVM: with a decimal point, as `1000.0`, from
  a thousandth up to ten million, and with an exponent, as `1.0E9`, below and above. JavaScript writes `1000` and
  `1000000000`."
     [n]
     (cond
       (not (js/Number.isFinite n))
       (str n)

       (zero? n)
       (if (js/Object.is n -0.0) "-0.0" "0.0")

       ;; this namespace has its own `abs`
       (and (>= (js/Math.abs n) 1e-3) (< (js/Math.abs n) 1e7))
       (let [s (str n)]
         (cond-> s
           (not (str/includes? s ".")) (str ".0")))

       :else
       ;; `Double.toString` writes at least two digits. Where the shortest text of the number has one, it writes the
       ;; two digits that are closest to the number, and for the smallest doubles those are not that digit and a
       ;; zero: `4.9E-324`, where the shortest text is `5e-324`
       (let [shortest            (.toExponential n)
             [mantissa exponent] (str/split (if (str/includes? shortest ".")
                                              shortest
                                              (.toExponential n 1))
                                            #"e")]
         (str mantissa "E" (str/replace exponent "+" ""))))))

;;; ClojureScript has one type of number, and writes a whole one with no decimal point: `(str 2.0)` is `"2"`. So where
;;; the JVM inlines a double into SQL, ClojureScript needs a value that says it is one. PostgreSQL divides `1 / 2` as
;;; integers, to 0, and `1.0 / 2.0` to 0.5.
#?(:cljs
   (deftype InlineFloat [n]
     sql.protocols/InlineValue
     (sqlize [_this]
       (double-text n))

     IEquiv
     (-equiv [_this another]
       (and (instance? InlineFloat another)
            (= n (.-n ^InlineFloat another))))

     IHash
     (-hash [_this]
       (hash n))

     IPrintWithWriter
     (-pr-writer [_this writer _opts]
       (-write writer (str "#inline-float " n)))

     ;; `str` of the value is the text of the number, as `str` of a double is on the JVM
     Object
     (toString [this]
       (sql.protocols/sqlize this))))

;;; A decimal with more digits than a double holds: the JVM has `BigDecimal` for one. `s` is the text of the number,
;;; as `BigDecimal.toString` writes it, and it is inlined into SQL as it is. [[parse-decimal]] makes one.
#?(:cljs
   (deftype InlineDecimal [s]
     sql.protocols/InlineValue
     (sqlize [_this]
       s)

     IEquiv
     (-equiv [_this another]
       (and (instance? InlineDecimal another)
            (= s (.-s ^InlineDecimal another))))

     IHash
     (-hash [_this]
       (hash s))

     IPrintWithWriter
     (-pr-writer [_this writer _opts]
       (-write writer (str "#inline-decimal " s)))

     Object
     (toString [_this]
       s)))

#?(:cljs
   (defn inline-float?
     "Whether `x` is an [[InlineFloat]]."
     [x]
     (instance? InlineFloat x)))

(defn inline-float-value
  "The number in `x` when it is an `InlineFloat`, which only ClojureScript has, and `x` itself otherwise."
  [x]
  #?(:clj  x
     :cljs (if (inline-float? x)
             (.-n ^InlineFloat x)
             x)))

(defn inline-number?
  "Whether `x` is a value that is inlined into SQL as a number. On the JVM that is any number. In ClojureScript it is
  a number, an `InlineFloat`, an `InlineDecimal`, or a JavaScript BigInt, which is how ClojureScript holds an integer
  that a double cannot hold exactly."
  [x]
  (or (number? x)
      #?@(:cljs [(inline-float? x)
                 (instance? InlineDecimal x)
                 (identical? (goog/typeOf x) "bigint")])))

(mu/defn parse-decimal :- [:maybe [:fn {:error/message "a decimal number"} inline-number?]]
  "Parse `s`, the text of a decimal number, as `java.math.BigDecimal` does: an optional sign, digits with an optional
  decimal point, and an optional exponent. Returns nil when `s` is anything else, such as `\"NaN\"`, a number with
  spaces around it, or one with a suffix.

  On the JVM the number is a `BigDecimal`. In ClojureScript it is an `InlineDecimal` that keeps every digit and is
  written as `BigDecimal.toString` writes the number: `\"1.50\"` as `1.50`, and `\"1e3\"` as `1E+3`."
  [s :- :string]
  #?(:clj
     (try
       (bigdec s)
       (catch NumberFormatException _
         nil))
     :cljs
     (when-let [[_ sign int-digits fraction-digits point-digits exponent]
                (re-matches #"([+-])?(?:(\d+)(?:\.(\d*))?|\.(\d+))(?:[eE]([+-]?\d+))?" s)]
       (let [fraction (or fraction-digits point-digits "")
             digits   (let [stripped (str/replace (str int-digits fraction) #"^0+" "")]
                        (if (seq stripped) stripped "0"))
             scale    (clojure.core/- (count fraction) (if exponent (js/parseInt exponent 10) 0))
             ;; the exponent of the number when it is written with one digit before the decimal point
             adjusted (clojure.core/- (count digits) 1 scale)
             text     (cond
                        (zero? scale)
                        digits

                        (and (pos? scale) (>= adjusted -6))
                        (let [split (clojure.core/- (count digits) scale)]
                          (if (pos? split)
                            (str (subs digits 0 split) "." (subs digits split))
                            (str "0." (apply str (repeat (clojure.core/- split) "0")) digits)))

                        :else
                        (str (subs digits 0 1)
                             (when (> (count digits) 1)
                               (str "." (subs digits 1)))
                             (when-not (zero? adjusted)
                               (str "E" (when (pos? adjusted) "+") adjusted))))]
         (->InlineDecimal (cond->> text
                            (and (= sign "-") (not= digits "0")) (str "-")))))))

#?(:cljs
   (def ^:private long-range
     "The least and the greatest integer that a JVM Long holds."
     [(js/BigInt "-9223372036854775808") (js/BigInt "9223372036854775807")]))

(mu/defn parse-integer :- [:maybe [:fn {:error/message "an integer"} inline-number?]]
  "Parse `s`, the text of an integer: digits with an optional sign. Returns nil when `s` is anything else. With
  `long?`, also when a JVM Long cannot hold the integer, as `Long/parseLong` rejects it.

  On the JVM the integer is a Long with `long?`, and a `BigInt` without. In ClojureScript an integer that a double
  cannot hold exactly is a JavaScript BigInt."
  [s     :- :string
   long? :- :boolean]
  (when (re-matches #"[+-]?\d+" s)
    #?(:clj  (if long?
               (parse-long s)
               (bigint s))
       :cljs (or (parse-long s)
                 (let [n                (js/BigInt s)
                       [least greatest] long-range]
                   (when (or (not long?)
                             (and (>= n least) (<= n greatest)))
                     n))))))

(defn inline-float
  "The number `n` as a floating-point number to inline into SQL, as in `[:inline (inline-float n)]`, so that it is
  written with a decimal point: `2.0`, and not `2`. On the JVM that is a double. In ClojureScript it is an
  `InlineFloat`."
  [n]
  #?(:clj  (double n)
     :cljs (if (inline-float? n)
             n
             (->InlineFloat n))))

(defn- english-upper-case
  "Use this function when you need to upper-case an identifier or table name. Similar to `clojure.string/upper-case`
  but always converts the string to upper-case characters in the English locale. Using `clojure.string/upper-case` for
  table names, like we are using below in the `:h2` `honeysql.format` function can cause issues when the user has
  changed the locale to a language that has different upper-case characters. Turkish is one example, where `i` gets
  converted to `İ`. This causes the `SETTING` table to become the `SETTİNG` table, which doesn't exist."
  [s]
  (u/upper-case-en s))

(sql/register-dialect!
 :h2
 (update (sql/get-dialect :ansi) :quote (fn [quote]
                                          (comp english-upper-case quote))))

;;; this is mostly a convenience for tests, disables quoting completely.
(sql/register-dialect!
 ::unquoted-dialect
 (assoc (sql/get-dialect :ansi) :quote identity))

;; register the `::extract` function with HoneySQL
(defn- format-extract
  "(sql/format-expr [::extract :a :b])
   => \"extract(a from b)\""
  [_tag [unit expr]]
  (let [[sql & args] (sql/format-expr expr {:nested true})]
    (into [(format* "extract(%s from %s)" (name unit) sql)]
          args)))

(sql/register-fn! ::extract #'format-extract)
(sql/register-fn! :extract #'format-extract)

(defn extract
  "Create a Honey SQL form that will compile to SQL like

    extract(unit FROM expr)"
  [unit expr]
  ;; make sure no one tries to be sneaky and pass some sort of malicious unit in.
  {:pre [(some-fn keyword? string?) (re-matches #"^[a-zA-Z0-9]+$" (name unit))]}
  [::extract unit expr])

;; register the `::timestampdiff` function with HoneySQL. MySQL's `TIMESTAMPDIFF` takes its unit as a bare keyword, which
;; no plain Honey SQL form produces short of `:raw` -- a keyword unit comes out as a quoted identifier, `` `microsecond` ``.
;; Funny SQL ([[metabase.funnysql.core]]) compiles this form to the same SQL.
(defn- format-timestampdiff
  "(sql/format-expr [::timestampdiff :microsecond :a :b])
   => [\"timestampdiff(microsecond, a, b)\"]"
  [_tag [unit x y]]
  (when-not (and ((some-fn keyword? string?) unit)
                 (re-matches #"^[a-zA-Z0-9]+$" (name unit)))
    (throw (ex-info "Invalid unit" {:unit unit})))
  (let [[x-sql & x-args] (sql/format-expr x {:nested true})
        [y-sql & y-args] (sql/format-expr y {:nested true})]
    (into [(format* "timestampdiff(%s, %s, %s)" (name unit) x-sql y-sql)]
          cat
          [x-args y-args])))

(sql/register-fn! ::timestampdiff #'format-timestampdiff)

;; register the function `::distinct-count` with HoneySQL
(defn- format-distinct-count
  "(sql/format-expr [::h2x/distinct-count :x])
   =>
   count(distinct x)"
  [_tag [expr]]
  (let [[sql & args] (sql/format-expr expr)]
    (into [(str "count(distinct " sql ")")]
          args)))

(sql/register-fn! ::distinct-count #'format-distinct-count)

(defn- format-percentile-within-group
  "Format an ordered-set percentile aggregate. `fn-name` is the name of the SQL function, written into the SQL as is.

    (sql/format-expr [::percentile-within-group \"APPROX_PERCENTILE_DISC\" :a 0.9])
    ;; => [\"APPROX_PERCENTILE_DISC(0.9) within group (order by a)\"]"
  [_tag [fn-name expr p]]
  (when-not (and (string? fn-name)
                 (re-matches #"\w+(?: \w+)*" fn-name))
    (throw (ex-info (str "Invalid function name: " (pr-str fn-name)) {:fn-name fn-name})))
  (let [p                      (if (number? p)
                                 [:inline p]
                                 p)
        [p-sql & p-args]       (sql/format-expr p)
        [expr-sql & expr-args] (sql/format-expr expr)]
    (into [(format* "%s(%s) within group (order by %s)" fn-name p-sql expr-sql)]
          cat
          [p-args
           expr-args])))

(sql/register-fn! ::percentile-within-group #'format-percentile-within-group)

(defn- format-percentile-cont
  "(sql/format-expr [::percentile-cont :a 0.9]) => [\"PERCENTILE_CONT(0.9) within group (order by a)\"]"
  [tag [expr p]]
  (format-percentile-within-group tag ["PERCENTILE_CONT" expr p]))

(sql/register-fn! ::percentile-cont #'format-percentile-cont)

(defn- format-percentile-disc
  "(sql/format-expr [::percentile-disc :a 0.9]) => [\"PERCENTILE_DISC(0.9) within group (order by a)\"]"
  [tag [expr p]]
  (format-percentile-within-group tag ["PERCENTILE_DISC" expr p]))

(sql/register-fn! ::percentile-disc #'format-percentile-disc)

(defn- format-collate
  [_fn [expr collation]]
  (when-not (re-matches #"\w+" (name collation))
    (throw (ex-info (str "Invalid collation: " (pr-str collation)) {:collation collation})))
  (let [[expr-sql & expr-args] (sql/format-expr expr)]
    (into [(format* "%s COLLATE %s" expr-sql (name collation))]
          expr-args)))

(sql/register-fn! ::collate #'format-collate)

(def IdentifierType
  "Malli schema for valid [[identifier]] types."
  [:enum
   :database
   :schema
   :constraint
   :index
   ;; Suppose we have a query like:
   ;; SELECT my_field f FROM my_table t
   ;; then:
   :table       ; is `my_table`
   :table-alias ; is `t`
   :field       ; is `my_field`
   :field-alias ; is `f`
   ;; for [[quoted-cast]]
   :type-name])

(defn identifier?
  "Whether `x` is a valid `::identifier`."
  [x]
  (and (vector? x)
       (= (first x) ::identifier)))

(def Identifier
  "Malli schema for an [[identifier]]."
  [:tuple
   [:= ::identifier]
   IdentifierType
   [:sequential {:min 1} :string]])

(defn- format-identifier [_tag [_identifier-type components :as _args]]
  ;; don't error if the identifier has something 'suspicious' like a semicolon in it -- it's ok because we're quoting
  ;; everything
  (binding [sql/*options* (assoc @#'sql/*options* :allow-suspicious-entities true)]
    [(str/join \. (map (fn [component]
                         ;; `:aliased` `true` => don't split dots in the middle of components
                         (sql/format-entity component {:aliased true}))
                       components))]))

(sql/register-fn! ::identifier #'format-identifier)

(mu/defn identifier :- Identifier
  "Define an identifier of type with `components`. Prefer this to using keywords for identifiers, as those do not
  properly handle identifiers with slashes in them.

  `identifier-type` represents the type of identifier in question, which is important context for some drivers, such
  as BigQuery (which needs to qualify Tables identifiers with their dataset name.)

  This function automatically unnests any Identifiers passed as arguments, removes nils, and converts all args to
  strings."
  [identifier-type :- IdentifierType
   & components    :- [:* {:min 1} [:maybe [:or :keyword :string [:fn identifier?]]]]]
  [::identifier
   identifier-type
   (vec (for [component components
              component (if (identifier? component)
                          (last component)
                          [component])
              :when     (some? component)]
          (u/qualified-name component)))])

(mu/defn identifier->components :- [:sequential string?]
  "Given an identifier return its components
  (identifier->components (identifier :field :metabase :user :email))
  => (\"metabase\" \"user\" \"email\"))"
  [identifier :- [:fn identifier?]]
  (last identifier))

;;; Single-quoted string literal

(defn- escape-and-quote-literal [s]
  (as-> s s
    (str/replace s "'" "''")
    (str \' s \')))

(defn- format-literal [_tag [s]]
  [(escape-and-quote-literal s)])

(sql/register-fn! ::literal #'format-literal)
(sql/register-fn! :literal #'format-literal)

(def Literal "A `literal` tagged string or keyword" [:tuple [:= ::literal] :string])

(mu/defn literal :- Literal
  "Wrap keyword or string `s` in single quotes and a HoneySQL `raw` form.

  We'll try to escape single quotes in the literal, unless they're already escaped (either as `''` or as `\\`, but
  this won't handle wacky cases like three single quotes in a row.

  DON'T USE `LITERAL` FOR THINGS THAT MIGHT BE WACKY (USER INPUT). Only use it for things that are hardcoded."
  [s :- [:or :string :keyword]]
  [::literal (u/qualified-name s)])

(defn- format-at-time-zone [_tag [expr zone]]
  (let [[expr-sql & expr-args] (sql/format-expr expr {:nested true})
        [zone-sql & zone-args] (sql/format-expr (literal zone))]
    (into [(format* "(%s AT TIME ZONE %s)"
                    expr-sql
                    zone-sql)]
          cat
          [expr-args zone-args])))

(sql/register-fn! ::at-time-zone #'format-at-time-zone)

(defn at-time-zone
  "Create a Honey SQL form that returns `expr` at time `zone`. Does not add type info! Add appropriate DB type info
  yourself to the result."
  [expr zone]
  [::at-time-zone expr zone])

(#?(:clj p.types/defprotocol+ :cljs defprotocol) TypedHoneySQL
  "Protocol for a HoneySQL form that has type information such as `:database-type`.
  See #15115 for background."
  (type-info [honeysql-form]
    "Return type information associated with `honeysql-form`, if any (i.e., if it is a `TypedHoneySQLForm`); otherwise
    returns `nil`.")
  (with-type-info [honeysql-form new-type-info]
    "Add type information to a `honeysql-form`. Wraps `honeysql-form` and returns a `TypedHoneySQLForm`.")
  (unwrap-typed-honeysql-form [honeysql-form]
    "If `honeysql-form` is a `TypedHoneySQLForm`, unwrap it and return the original form without type information.
    Otherwise, returns form as-is."))

(defn- format-typed [_tag [expr _type-info]]
  (sql/format-expr expr {:nested true}))

(sql/register-fn! ::typed #'format-typed)

(def ^:private NormalizedTypeInfo
  [:map
   [:database-type
    {:optional true}
    [:and
     ::lib.schema.common/non-blank-string
     [:fn
      {:error/message "lowercased string"}
      (fn [s]
        (= s (u/lower-case-en s)))]]]])

(mr/def ::honeysql-form
  "A Honey SQL expression, or a value for one: a keyword, a string, a number, a boolean, a vector or a list, an
  instant, or nil. On the JVM it is also a `java.time` temporal value."
  [:maybe [:or :keyword :string number? :boolean sequential? inst?
           #?@(:clj [(lib.schema.common/instance-of-class java.time.temporal.Temporal)])]])

(def ^:private TypeInfo
  "Type info for a `TypedHoneySQLForm` before [[normalize-type-info]], open to the namespaced keys drivers own (e.g. `:metabase.driver.postgres/target-timezone`)."
  [:map {:closed false}
   [:database-type  {:optional true} [:maybe [:or :keyword :string]]]
   [:base-type      {:optional true} [:maybe :keyword]]
   [:effective-type {:optional true} [:maybe :keyword]]])

(mu/defn- normalize-type-info :- NormalizedTypeInfo
  "Normalize the values in the `type-info` for a `TypedHoneySQLForm` for easy comparisons (e.g., normalize
  `:database-type` to a lower-case string)."
  [type-info :- [:maybe TypeInfo]]
  (cond-> type-info
    (:database-type type-info)
    (update :database-type (comp u/lower-case-en name))))

(defn typed?
  "Whether `x` is a typed Honey SQL form, i.e. a `[::typed <expr> <type-info>]` vector."
  [x]
  (and (vector? x)
       (= (first x) ::typed)))

#?(:clj
   (extend-protocol TypedHoneySQL
     Object
     (type-info [_]
       nil)
     (with-type-info [this new-info]
       [::typed this (normalize-type-info new-info)])
     (unwrap-typed-honeysql-form [this]
       this)

     nil
     (type-info [_]
       nil)
     (with-type-info [_ new-info]
       [::typed nil (normalize-type-info new-info)])
     (unwrap-typed-honeysql-form [_]
       nil)

     clojure.lang.IPersistentVector
     (type-info [this]
       (when (typed? this)
         (last this)))

     (with-type-info [this new-info]
       [::typed
        (if (typed? this)
          (clojure.core/second this)
          this)
        (normalize-type-info new-info)])

     (unwrap-typed-honeysql-form [this]
       (if (typed? this)
         (clojure.core/second this)
         this)))
   ;; ClojureScript has more than one type of vector and no common superclass for them, so one implementation for every
   ;; value, nil included, asks [[typed?]], which is true only for a vector.
   :cljs
   (extend-protocol TypedHoneySQL
     default
     (type-info [this]
       (when (typed? this)
         (last this)))

     (with-type-info [this new-info]
       [::typed
        (if (typed? this)
          (clojure.core/second this)
          this)
        (normalize-type-info new-info)])

     (unwrap-typed-honeysql-form [this]
       (if (typed? this)
         (clojure.core/second this)
         this))))

(defn type-info->db-type
  "For a given type-info, returns the `database-type`."
  {:added "0.39.0"}
  [type-info]
  (:database-type type-info))

(defn database-type
  "Returns the `database-type` from the type-info of `honeysql-form` if present.
   Otherwise, returns `nil`."
  [honeysql-form]
  (some-> honeysql-form type-info type-info->db-type))

(defn effective-type
  "Returns the Metabase effective type from the type-info of `honeysql-form` if present,
   falling back to `:base-type`. Returns `nil` if neither is set."
  [honeysql-form]
  (let [info (type-info honeysql-form)]
    (or (:effective-type info) (:base-type info))))

(defn database-or-effective-type-isa?
  "Returns true if `honeysql-form`'s known `database-type` (case-insensitive) equals `db-type`, OR — when no
  `database-type` is attached — if its [[effective-type]] descends from `effective-type-supertype`. Useful in driver
  bucketing code that special-cases columns by their warehouse type and needs to fall back when the column reached
  the driver from a nested query (so the database-type was lost) but its Metabase effective type is still known."
  [honeysql-form db-type effective-type-supertype]
  (let [dbt (database-type honeysql-form)]
    (if dbt
      (= (u/lower-case-en dbt) (u/lower-case-en (name db-type)))
      (when effective-type-supertype
        (isa? (effective-type honeysql-form) effective-type-supertype)))))

(defn is-of-type?
  "Is `honeysql-form` a typed form with `db-type`?
  Where `db-type` could be a string or a regex.

    (is-of-type? expr \"datetime\") ; -> true
    (is-of-type? expr #\"int*\") ; -> true"
  [honeysql-form db-type]
  (let [form-type (some-> honeysql-form database-type u/lower-case-en)]
    (if #?(:clj (instance? java.util.regex.Pattern db-type) :cljs (regexp? db-type))
      (and (some? form-type) (some? (re-find db-type form-type)))
      (= form-type
         (some-> db-type name u/lower-case-en)))))

(mu/defn with-database-type-info
  "Convenience for adding only database type information to a `honeysql-form`. Wraps `honeysql-form` and returns a
  `TypedHoneySQLForm`. Passing `nil` as `database-type` will remove any existing type info.

    (with-database-type-info :field \"text\")
    ;; -> [::typed :field \"text\"]"
  {:style/indent [:form]}
  [honeysql-form :- ::honeysql-form
   db-type       :- [:maybe [:or :keyword :string]]]
  (if (some? db-type)
    (with-type-info honeysql-form {:database-type db-type})
    (unwrap-typed-honeysql-form honeysql-form)))

(def ^:private TypedExpression
  [:fn {:error/message "::h2x/typed Honey SQL form", :json-schema {:type "array"}} typed?])

(def ^:private raw-type-name-regex
  "The shape of a plain SQL type name, from the grammar the supported engines report their types in:

      type   ::= word ((' ')+ word | args)*     `double precision`, `TIMESTAMP(6) WITH TIME ZONE`
      args   ::= '(' arg (',' arg)* ')'         `varchar(10)`, `Decimal(38, 19)`, `Map(String, Int32)`
      arg    ::= type | number | quoted         `Nullable(DateTime64(3, 'GMT0'))`
      word   ::= letter (letter | digit | '_')*
      quoted ::= a single-quoted run holding no quote, backslash or line break
      suffix ::= '[]'*                          `int[]`, `varchar(50)[]`

  The pattern is built from the innermost type outwards, each turn letting a type take the previous one as an
  argument; the innermost takes none, which bounds arguments at four deep. That covers what a warehouse reports
  (`Array(Nullable(Tuple(String, Int32)))` is three); anything deeper is quoted as an identifier rather than
  spliced.

  A quoted argument is how a type carries a name it cannot spell as a token — the timezone of
  `DateTime64(3, 'GMT0')`, which ClickHouse reports for an ordinary timestamp column and accepts back as a cast
  target. Its content is a string to the engine, so nothing in it can end the expression the type sits in, so long
  as the engine and this pattern agree on where it ends: a backslash is out because ClickHouse and MySQL read `\\'`
  as a quote in the string rather than as its end, and the two readings would then part company over which
  parentheses are structural."
  (let [word   "[A-Za-z][A-Za-z0-9_]*"
        number "[0-9]+"
        quoted "'[^'\\\\\\n]*'"]
    (re-pattern
     (str (reduce (fn [type _]
                    (let [arg  (str "(?:" type "|" number "|" quoted ")")
                          args (str "\\(" arg "(?: *, *" arg ")*\\)")]
                      (str word "(?:(?: +" word ")|" args ")*")))
                  word
                  (range 4))
          "(?:\\[\\])*"))))

(defn raw-type-name?
  "Whether `sql-type` is a plain SQL type name — the shape [[raw-type-name-regex]] spells out — and is therefore safe
  to splice into SQL unquoted.

  Nothing a name of that shape holds can end the expression it is spliced into: it is words, arguments in balanced
  parentheses, and an array suffix, so it carries no semicolon, dot or comment marker, no parenthesis that closes
  one it did not open, and no comma or quote outside an argument list. Postgres, for one, emits `(…)::«type»` in a
  select list, where `text, (SELECT secret FROM users)` would add a column. Cast targets that don't match (e.g. a
  `database-type` coming from field metadata) must be quoted as identifiers or rejected instead of being emitted
  raw."
  [sql-type]
  (boolean (re-matches raw-type-name-regex (name sql-type))))

(defn- format-raw-type-name
  "Emit a [[raw-type-name?]] type name as the SQL it names: unquoted, and with its spelling preserved exactly as the
  engine reported it.

  A type name needs its own form because neither shape Honey SQL splices on its own is the name we were given. A
  string in the type position of `:cast` becomes a `?` parameter, which is not a type at all, so the engine rejects
  the statement. A keyword goes through `honey.sql/sql-kw`, which upper-cases it and drops everything before a `/` --
  so `timestamp` becomes `TIMESTAMP`, and ClickHouse's `DateTime64(3, 'America/New_York')` loses its timezone."
  [_fn [sql-type]]
  (let [type-name (name sql-type)]
    ;; [[cast]] checks this before building the form; check it again here so the guarantee holds for anyone who writes
    ;; the form directly, and so nothing unvalidated can reach the SQL through this path.
    (when-not (raw-type-name? type-name)
      (throw (ex-info "Invalid SQL type name" {:type type-name})))
    [type-name]))

(sql/register-fn! ::raw-type-name #'format-raw-type-name)

(mu/defn cast :- TypedExpression
  "Generate a statement like `cast(expr AS sql-type)`. Returns a typed HoneySQL form."
  [sql-type :- [:or :keyword :string]
   expr     :- ::honeysql-form]
  (-> (if (raw-type-name? sql-type)
        [:cast expr [::raw-type-name (name sql-type)]]
        [:cast expr (identifier :type-name (name sql-type))])
      (with-database-type-info sql-type)))

(mu/defn maybe-cast :- TypedExpression
  "Cast `expr` to `sql-type`, unless `expr` is typed and already of that type. Returns a typed HoneySQL form."
  [sql-type :- [:maybe [:or :keyword :string]]
   expr     :- ::honeysql-form]
  (if (or (nil? sql-type)
          (is-of-type? expr sql-type))
    expr
    (cast sql-type expr)))

(defn cast-unless-type-in
  "Cast `expr` to `desired-type` unless `expr` is of one of the `acceptable-types`. Returns a typed HoneySQL form.

   When `database-type` is not available on `expr` but `effective-type` is, and `effective-type` is a descendant of
   `effective-type-supertype`, the cast is also skipped. This handles card-sourced fields that lack `database-type`
   metadata but have Metabase type information.

    ;; cast to TIMESTAMP unless form is already a TIMESTAMP, TIMESTAMPTZ, or DATE
    (cast-unless-type-in \"timestamp\" #{\"timestamp\" \"timestamptz\" \"date\"} form)

    ;; same, but also skip the cast if effective-type isa? :type/Temporal
    (cast-unless-type-in \"timestamp\" #{\"timestamp\" \"timestamptz\" \"date\"} :type/Temporal form)"
  {:added "0.42.0"}
  ([desired-type acceptable-types expr]
   (cast-unless-type-in desired-type acceptable-types nil expr))
  ([desired-type acceptable-types effective-type-supertype expr]
   {:pre [(string? desired-type) (set? acceptable-types)]}
   (if (or (some (partial is-of-type? expr) acceptable-types)
           (when (and effective-type-supertype (not (database-type expr)))
             (isa? (effective-type expr) effective-type-supertype)))
     expr
     (cast desired-type expr))))

(defn- math-operator [operator]
  (fn [& args]
    (let [arg-db-type (some (fn [arg]
                              (-> arg type-info type-info->db-type))
                            args)]
      (cond-> (into [operator]
                    (map (fn [arg]
                           (if (inline-number? arg)
                             [:inline arg]
                             arg)))
                    args)
        arg-db-type (with-database-type-info arg-db-type)))))

(def ^{:arglists '([& exprs])}  +  "Math operator. Interpose `+` between `exprs` and wrap in parentheses." (math-operator :+))
(def ^{:arglists '([& exprs])}  -  "Math operator. Interpose `-` between `exprs` and wrap in parentheses." (math-operator :-))
(def ^{:arglists '([& exprs])}  /  "Math operator. Interpose `/` between `exprs` and wrap in parentheses." (math-operator :/))
(def ^{:arglists '([& exprs])}  *  "Math operator. Interpose `*` between `exprs` and wrap in parentheses." (math-operator :*))
(def ^{:arglists '([& exprs])} mod "Math operator. Interpose `%` between `exprs` and wrap in parentheses." (math-operator :%))

(defn inc "Add 1 to `x`."        [x] (+ x 1))
(defn dec "Subtract 1 from `x`." [x] (- x 1))

(defn format
  "SQL `format` function."
  [format-str expr]
  (sql/call :format expr (literal format-str)))

(defn round
  "SQL `round` function."
  [x decimal-places]
  (sql/call :round x decimal-places))

(defn ->date                     "CAST `x` to a `date`."                     [x] (maybe-cast :date x))
(defn ->datetime                 "CAST `x` to a `datetime`."                 [x] (maybe-cast :datetime x))
(defn ->timestamp                "CAST `x` to a `timestamp`."                [x] (maybe-cast :timestamp x))
(defn ->timestamp-with-time-zone "CAST `x` to a `timestamp with time zone`." [x] (maybe-cast "timestamp with time zone" x))
(defn ->integer                  "CAST `x` to a `integer`."                  [x] (maybe-cast :integer x))
(defn ->time                     "CAST `x` to a `time` datatype"             [x] (maybe-cast :time x))
(defn ->boolean                  "CAST `x` to a `boolean` datatype"          [x] (maybe-cast :boolean x))

;;; Random SQL fns. Not all DBs support all these!
(def ^{:arglists '([& exprs])} abs     "SQL `abs` function."     (partial sql/call :abs))
(def ^{:arglists '([& exprs])} ceil    "SQL `ceil` function."    (partial sql/call :ceil))
(def ^{:arglists '([& exprs])} floor   "SQL `floor` function."   (partial sql/call :floor))
(def ^{:arglists '([& exprs])} second  "SQL `second` function."  (partial sql/call :second))
(def ^{:arglists '([& exprs])} minute  "SQL `minute` function."  (partial sql/call :minute))
(def ^{:arglists '([& exprs])} hour    "SQL `hour` function."    (partial sql/call :hour))
(def ^{:arglists '([& exprs])} day     "SQL `day` function."     (partial sql/call :day))
(def ^{:arglists '([& exprs])} week    "SQL `week` function."    (partial sql/call :week))
(def ^{:arglists '([& exprs])} month   "SQL `month` function."   (partial sql/call :month))
(def ^{:arglists '([& exprs])} quarter "SQL `quarter` function." (partial sql/call :quarter))
(def ^{:arglists '([& exprs])} year    "SQL `year` function."    (partial sql/call :year))
(def ^{:arglists '([& exprs])} concat  "SQL `concat` function."  (partial sql/call :concat))

(defn current-datetime-honeysql-form
  "HoneySQL form that should be used to get the current `datetime` (or equivalent), e.g. `:%now`."
  [db-type]
  (case db-type
    :h2       (with-database-type-info :%now "timestamp")
    :mysql    (with-database-type-info [:now [:inline 6]] "timestamp")
    :postgres (with-database-type-info :%now "timestamptz")))

(def ^:private postgres-interval-units
  #{:millisecond :second :minute :hour :day :week :month :year})

(defn- format-postgres-interval
  "Generate a Postgres 'INTERVAL' literal. Throws unless `amount` is a number and `unit` is one of
  [[postgres-interval-units]]: both are written into the SQL as they are.

    (sql/format-expr [::postgres-interval 2 :day])
    =>
    [\"INTERVAL '2 day'\"]"
  [_fn [amount unit]]
  (when-not (number? amount)
    (throw (ex-info "Invalid interval amount" {:amount amount})))
  (when-not (contains? postgres-interval-units unit)
    (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
  [(format* "INTERVAL '%s %s'" amount (name unit))])

(sql/register-fn! ::postgres-interval #'format-postgres-interval)

(defn- pg-interval [amount unit]
  (with-database-type-info [::postgres-interval amount unit] "interval"))

(defn ->pg-timestamp
  "Cast to timestamp, preserving timestamptz if present."
  [honeysql-form]
  (cast-unless-type-in "timestamp" #{"timestamp" "timestamptz" "timestamp with time zone" "date"} :type/HasDate honeysql-form))

(defmulti add-interval-honeysql-form
  "Return a HoneySQL form that represents addition of some temporal interval to the original `hsql-form`.
  `unit` is one of the units listed in [[metabase.util.date-2/add-units]].

    (add-interval-honeysql-form :my-driver hsql-form 1 :day) -> [:date_add hsql-form 1 (h2x/literal 'day')]

  `amount` is usually an integer, but can be floating-point for units like seconds.

  This multimethod is intended for use in app DB queries; other drivers should extend
  metabase.driver.sql.query-processor/add-interval-honeysql-form instead."
  {:arglists '([db-type hsql-form amount unit])}
  (fn [db-type _hsql-form _amount _unit]
    (keyword db-type)))

(defmethod add-interval-honeysql-form :postgres
  [db-type hsql-form amount unit]
  ;; Postgres doesn't support quarter in intervals (#20683)
  (cond
    (= unit :quarter)
    (recur db-type hsql-form (clojure.core/* 3 amount) :month)

    ;; date + interval -> timestamp, so cast the expression back to date
    (is-of-type? hsql-form "date")
    (cast "date" (+ hsql-form (pg-interval amount unit)))

    :else
    (let [hsql-form (->pg-timestamp hsql-form)]
      (-> (+ hsql-form (pg-interval amount unit))
          (with-type-info (type-info hsql-form))))))

(def ^:private mysql-interval-units
  #{:second :minute :hour :day :week :month :quarter :year})

(defn- format-mysql-interval
  [_fn [amount unit]]
  (when-not (number? amount)
    (throw (ex-info "Invalid interval amount" {:amount amount})))
  (when-not (contains? mysql-interval-units unit)
    (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
  [(format* "INTERVAL %s %s" #?(:clj (num amount) :cljs amount) (name unit))])

(sql/register-fn! ::mysql-interval #'format-mysql-interval)

(defmethod add-interval-honeysql-form :mysql
  [db-type hsql-form amount unit]
  ;; MySQL doesn't support `:millisecond` as an option, but does support fractional seconds
  (if (= unit :millisecond)
    (recur db-type hsql-form (clojure.core// amount 1000.0) :second)
    (do
      (when-not (contains? mysql-interval-units unit)
        (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
      (when-not (number? amount)
        (throw (ex-info "Invalid interval amount" {:amount amount})))
      [:date_add hsql-form [::mysql-interval amount unit]])))

(defn- dateadd-h2 [unit amount expr]
  (let [expr (cast-unless-type-in "datetime" #{"datetime" "timestamp" "timestamp with time zone" "date"} expr)]
    (-> [:dateadd
         (literal unit)
         (if (number? amount)
           [:inline (long amount)]
           (cast-unless-type-in "integer" #{"long" "integer"} amount))
         expr]
        (with-database-type-info (database-type expr)))))

(defmethod add-interval-honeysql-form :h2
  [db-type hsql-form amount unit]
  (cond
    (= unit :quarter)
    (recur db-type hsql-form (* amount 3) :month)

    ;; H2 only supports long ints in the `dateadd` amount field; since we want to support fractional seconds (at least
    ;; for application DB purposes) convert to `:millisecond`
    (and (= unit :second)
         (not (zero? (rem amount 1))))
    (recur db-type hsql-form (clojure.core/* amount 1000.0) :millisecond)

    :else
    (dateadd-h2 unit amount hsql-form)))

(defmethod add-interval-honeysql-form :default
  [db-type hsql-form amount unit]
  (throw (ex-info (format* (str "metabase.util.honey-sql-2/add-interval-honeysql-form not implemented for db-type %s. "
                                "You might want to be calling metabase.driver.sql.query-processor/add-interval-honeysql-form instead.")
                           db-type)
                  {:db-type db-type
                   :hsql-form hsql-form
                   :amount amount
                   :unit unit})))

(defmulti calculate-interval-honeysql-form
  "Return a HoneySQL form representing the temporal interval `end-form` minus `start-form`.

  Inverse of [[add-interval-honeysql-form]]. The return value is monotonic in the actual duration but
  its absolute units differ per DB: Postgres returns an `interval`, MySQL returns microseconds, H2
  returns milliseconds. Suitable for ORDER BY purposes; do NOT rely on the units when the value is
  exposed to callers.

    (calculate-interval-honeysql-form :my-driver hsql-end-form hsql-start-form)
      -> [:- hsql-end-form hsql-start-form]

  This multimethod is intended for use in app DB queries; other drivers should extend
  metabase.driver.sql.query-processor/datetime-diff instead."
  {:arglists '([db-type end-form start-form])}
  (fn [db-type _end-form _start-form]
    (keyword db-type)))

(defmethod calculate-interval-honeysql-form :postgres
  [_db-type end-form start-form]
  ;; Postgres timestamp subtraction returns an interval that orders correctly.
  [:- end-form start-form])

(defmethod calculate-interval-honeysql-form :mysql
  [_db-type end-form start-form]
  [::timestampdiff :microsecond start-form end-form])

(defmethod calculate-interval-honeysql-form :h2
  [_db-type end-form start-form]
  [:datediff (literal "MILLISECOND") start-form end-form])

(defmethod calculate-interval-honeysql-form :default
  [db-type end-form start-form]
  (throw (ex-info (format*
                   "metabase.util.honey-sql-2/calculate-interval-honeysql-form not implemented for db-type %s. You might want to be calling metabase.driver.sql.query-processor/datetime-diff instead."
                   db-type)
                  {:db-type    db-type
                   :end-form   end-form
                   :start-form start-form})))
