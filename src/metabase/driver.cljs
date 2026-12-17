(ns metabase.driver
  "A ClojureScript shim of the JVM namespace `metabase.driver`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses, and nothing
  that needs a database connection. The JVM never loads this file: it loads `driver.clj`.

  There is no driver to ask what a database supports, so [[database-supports?]] reads [[features]]: one list for each
  driver, made once on the JVM with `metabase.driver.util/features`."
  (:require
   [metabase.lib.core :as lib]
   [metabase.util.malli :as mu]))

;; The JVM changes its hierarchy with `alter-var-root`. ClojureScript has `set!` for that. A multimethod takes
;; `:hierarchy #'hierarchy` and derefs the var on every call, so it sees each change.
(def hierarchy
  "The hierarchy of drivers, as on the JVM: every driver is a descendant of `::driver`."
  (make-hierarchy))

(mu/defn registered? :- :boolean
  "Whether `driver` was registered with [[register!]]."
  [driver :- :keyword]
  (isa? hierarchy driver ::driver))

(mu/defn register!
  "Register `driver`, with `parent` or a list of parents, as on the JVM. `abstract?` is accepted and not recorded:
  the tool compiles for an abstract driver such as `:sql` too."
  [driver :- :keyword
   & {:keys [parent]} :- [:* [:or :keyword :boolean [:sequential :keyword]]]]
  (doseq [parent-driver (cond
                          (nil? parent)        [::driver]
                          (sequential? parent) parent
                          :else                [parent])]
    (set! hierarchy (derive hierarchy driver parent-driver)))
  nil)

(def ^:dynamic *driver*
  "The driver that the current query is compiled for."
  nil)

(def ^:dynamic *compile-with-inline-parameters*
  "Whether to write the parameters of a query into the SQL as literals."
  false)

(mu/defn dispatch-on-initialized-driver :- :keyword
  "The dispatch function of the driver multimethods. On the JVM this also loads the namespace of the driver. Here a
  driver is its namespace being loaded, so an unknown driver is an error."
  [driver :- [:or :keyword :string]
   & _    :- [:* [:or :keyword :string number? :boolean :nil map? sequential?]]]
  (let [driver (keyword driver)]
    (when-not (registered? driver)
      (throw (ex-info (str "The driver " driver " is not part of this build.") {:driver driver})))
    driver))

(def ^:private built-in-features
  "The features of each driver that can be compiled for. On the JVM a driver decides what it supports, from its code
  and from the database it is connected to. There is neither here. Each list is what
  `(metabase.driver.util/features driver {:lib/type :metadata/database, :id 2147483647, :engine driver})` returned on
  the JVM on 2026-12-16, for a database with no details and no version, without the `:test/` features that only the
  test code of a driver declares."
  {:sql #{:advanced-math-expressions
          :basic-aggregations
          :binning
          :case-sensitivity-string-filter-options
          :database-routing
          :date-arithmetics
          :dependencies/native
          :distinct-where
          :expression-aggregations
          :expressions
          :expressions/date
          :expressions/datetime
          :expressions/text
          :expressions/today
          :fingerprint
          :full-join
          :inner-join
          :left-join
          :metadata/key-constraints
          :native-parameter-card-reference
          :native-parameters
          :native-temporal-units
          :nested-queries
          :parameterized-sql
          :parameters/table-reference
          :percentile-aggregations
          :regex
          :regex/lookaheads-and-lookbehinds
          :right-join
          :saved-question-sandboxing
          :schemas
          :standard-deviation-aggregations
          :temporal-extract
          :upload-with-auto-pk
          :window-functions/cumulative
          :window-functions/offset}})

(mu/defn features :- [:set :keyword]
  "The features that `driver` supports."
  [driver :- :keyword]
  (or (get built-in-features driver)
      (throw (ex-info (str "This build has no list of features for the driver " driver ".") {:driver driver}))))

(mu/defn database-supports? :- :boolean
  "Whether `driver` supports `feature`. The JVM asks the driver about `database`. This reads [[features]]."
  [driver    :- :keyword
   feature   :- :keyword
   _database :- [:maybe :map]]
  (contains? (features driver) feature))

(defmulti escape-alias
  "Return the String that should be emitted in the query for the generated `alias-name`, as on the JVM."
  {:arglists '([driver alias-name])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(mu/defmethod escape-alias ::driver :- :string
  [_driver    :- :keyword
   alias-name :- :string]
  ;; the same length as `metabase.driver.impl/default-alias-max-length-bytes`
  (lib/truncate-alias alias-name 60))

(defmulti mbql->native
  "Compile `query`, a preprocessed MBQL 5 query, to a native query for `driver`, as on the JVM."
  {:arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)
