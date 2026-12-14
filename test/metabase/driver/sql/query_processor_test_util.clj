(ns metabase.driver.sql.query-processor-test-util
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.test.data.env :as tx.env]
   [metabase.test.data.interface :as tx]
   [metabase.test.initialize :as initialize]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

;;;; [[query->sql-map]] and [[sql->sql-map]] -- these parse an actual SQL map into a pseudo-HoneySQL form

(defn pretty-sql
  "Remove quotes around identifiers (where possible) and remove `public.` qualifiers."
  [s]
  (if-not (string? s)
    s
    (-> s
        (str/replace #"\"([\w\d_-]+)\"" "$1")
        (str/replace #"PUBLIC\." "")
        (str/replace #"public\." ""))))

(defn even-prettier-sql
  "Do [[pretty-sql]] transformations, and remove excess whitespace and *all* quote marks."
  [s]
  (-> s
      pretty-sql
      (str/replace #"`" "")
      (str/replace #"\s+" " ")
      (str/replace #"\(\s*" "(")
      (str/replace #"\s*\)" ")")
      (str/replace #"'" "\"")
      str/trim))

(defn- symbols [s]
  (binding [*read-eval* false]
    (read-string (str \( s \)))))

;; This is not meant to be a complete list. Just the ones we want to show up on their own lines with [[sql->sql-map]]
;; and [[query->sql-map]] below. It's only for test purposes anyway so we can add more stuff here if we need it.
(def ^:private sql-keywords-that-should-get-newlines
  '#{[LEFT JOIN]
     [RIGHT JOIN]
     [INNER JOIN]
     [OUTER JOIN]
     [FULL JOIN]
     [GROUP BY]
     [ORDER BY]
     WITH
     SELECT
     FROM
     LIMIT
     WHERE
     OFFSET
     HAVING})

(defn- sql-map
  "Convert a sequence of SQL symbols into something sorta like a HoneySQL map. The main purpose of this is to make tests
  somewhat possible to debug. The goal isn't to actually be HoneySQL, but rather to make diffing huge maps easy."
  [symbols]
  (if-not (sequential? symbols)
    symbols
    (loop [m {}, current-key nil, [x & [y :as more]] symbols]
      (cond
        ;; two-word "keywords"
        (sql-keywords-that-should-get-newlines [x y])
        (let [x-y (keyword (u/lower-case-en (format "%s-%s" (name x) (name y))))]
          (recur m x-y (rest more)))

        ;; one-word keywords
        (sql-keywords-that-should-get-newlines x)
        (let [x (keyword (u/lower-case-en x))]
          (recur m x more))

        ;; if we stumble upon a nested sequence that starts with SQL keyword(s) then recursively transform that into a
        ;; map (e.g. for things like subselects)
        (and (sequential? x)
             (or (sql-keywords-that-should-get-newlines (take 2 x))
                 (sql-keywords-that-should-get-newlines (first x))))
        (recur m current-key (cons (sql-map x) more))

        :else
        (let [m (update m current-key #(conj (vec %) x))]
          (if more
            (recur m current-key more)
            m))))))

(defn sql->sql-map
  "Convert a `sql` string into a HoneySQL-esque map for easy diffing."
  [sql]
  (-> sql even-prettier-sql symbols sql-map))

(defn- query->raw-native-query
  "Compile an MBQL query to a raw native query."
  ([{database-id :database, :as query}]
   (query->raw-native-query (or driver/*driver*
                                (driver.u/database->driver database-id))
                            query))

  ([_driver query]
   ;; for performance in tests: disable Malli validation.
   (mu/disable-enforcement
     (qp.compile/compile query))))

(def ^{:arglists '([query] [driver query])} query->sql
  "Compile an MBQL query to 'pretty' SQL (i.e., remove quote marks and `public.` qualifiers)."
  (comp pretty-sql :query query->raw-native-query))

(def ^{:arglists '([query] [driver query])} query->sql-map
  "Compile MBQL query to SQL and parse it as a HoneySQL-esque map."
  (comp sql->sql-map query->sql))

;;;; [[testing]] context tooling

(defn pprint-native-query-with-best-strategy
  "Attempt to compile `query` to a native query, and pretty-print it if possible."
  ([query]
   (pprint-native-query-with-best-strategy (or driver/*driver* :h2) query))

  ([driver query]
   (try
     (let [{native :query, :as query} (query->raw-native-query query)]
       (str "\nNative Query =\n"
            (cond
              (and (string? native)
                   (isa? driver/hierarchy driver :sql))
              (driver/prettify-native-form driver native)

              (string? native)
              native

              :else
              (u/pprint-to-str native))
            \newline
            \newline
            (u/pprint-to-str (dissoc query :query))
            \newline))
     (catch Exception e
       (str "Unable to pprint native query:\n" query "\n" e)))))

(defn do-with-native-query-testing-context
  [query thunk]
  (testing (tu/deferred-str (pprint-native-query-with-best-strategy query))
    (thunk)))

(defmacro with-native-query-testing-context
  "Compile `query` to a native query (and pretty-print it if it is SQL) and add it as [[testing]] context around
  `body`."
  [query & body]
  `(do-with-native-query-testing-context ~query (fn [] ~@body)))

(defn sql-drivers
  "All the drivers in the :sql hierarchy."
  []
  (set
   (for [driver (tx.env/test-drivers)
         :when  (isa? driver/hierarchy (driver/the-driver driver) (driver/the-driver :sql))]
     (tx/the-driver-with-test-extensions driver))))

(defn compile-venues-aggregation
  "Compile a query of the `venues` table of [[meta/metadata-provider]] that has the one `aggregation` clause, and return
  its SQL. `database` is merged into the Database of the mock metadata provider; its `:engine` selects the driver, e.g.
  `{:engine :redshift}`. `fields`, if given, are merged into its Fields by `:id`, e.g. to give a column the database
  type it would have in this driver. No warehouse is needed, only the app DB, which the QP pipeline reads."
  ([database aggregation]
   (compile-venues-aggregation database nil aggregation))
  ([database fields aggregation]
   (initialize/initialize-if-needed! :db)
   (let [mp (lib.tu/merged-mock-metadata-provider meta/metadata-provider (cond-> {:database database}
                                                                           (seq fields) (assoc :fields fields)))]
     (-> (lib/query mp (meta/table-metadata :venues))
         (lib/aggregate aggregation)
         qp.compile/compile
         :query))))

(defn compile-venues-percentiles
  "Compile a discrete and a continuous `:percentile` of 0.9 and `:median` of `venues.price` with
  [[compile-venues-aggregation]], and return their SQL by the keys `:discrete-percentile`, `:discrete-median`,
  `:continuous-percentile` and `:continuous-median`."
  ([database]
   (compile-venues-percentiles database nil))
  ([database fields]
   (let [price    (meta/field-metadata :venues :price)
         discrete #(lib/update-options % assoc :percentile-type :discrete)]
     (update-vals {:discrete-percentile   (discrete (lib/percentile price 0.9))
                   :discrete-median       (discrete (lib/median price))
                   :continuous-percentile (lib/percentile price 0.9)
                   :continuous-median     (lib/median price)}
                  (partial compile-venues-aggregation database fields)))))

(def standard-percentile-sql
  "The SQL that the `:sql` defaults give for the clauses of [[compile-venues-percentiles]], with identifiers quoted
  in double quotes."
  {:discrete-percentile   "PERCENTILE_DISC(0.9) within group (order by \"PUBLIC\".\"VENUES\".\"PRICE\")"
   :discrete-median       "PERCENTILE_DISC(0.5) within group (order by \"PUBLIC\".\"VENUES\".\"PRICE\")"
   :continuous-percentile "PERCENTILE_CONT(0.9) within group (order by \"PUBLIC\".\"VENUES\".\"PRICE\")"
   :continuous-median     "PERCENTILE_CONT(0.5) within group (order by \"PUBLIC\".\"VENUES\".\"PRICE\")"})

(defn test-percentile-sql
  "Test that the SQL [[compile-venues-percentiles]] gives for each key of `expected` contains the string of that key."
  ([database expected]
   (test-percentile-sql database nil expected))
  ([database fields expected]
   (let [actual (compile-venues-percentiles database fields)]
     (doseq [[k sql] expected]
       (testing k
         (is (str/includes? (get actual k) sql)))))))
