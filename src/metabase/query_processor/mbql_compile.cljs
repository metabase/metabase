(ns metabase.query-processor.mbql-compile
  "`mbql-compile`: a Node command-line tool that compiles MBQL with named references to SQL. It needs no Metabase
  instance, and the query is its only required input. [[metabase.lib.named-references]] describes the format of the
  query, and of the barebones metadata that `--metadata` takes for what a query cannot carry.

    bun run build:mbql-compile
    node target/mbql-compile.js --query test_resources/mbql_compile/examples/join-and-breakout.json

  It writes one JSON object to standard output:

  - `{\"sql\": ..., \"params\": [...]}`, with exit code 0, when the query compiles. `params` are the values of the `?`
    placeholders in the SQL, in order.

  - `{\"stage\": ..., \"error\": ...}`, with exit code 1, when it does not. `stage` says where the run failed, and is a
    `::stage`. An error of the query processor also has its `type`, such as `unsupported-feature` for a query that
    needs what this build does not have yet. An error from checking the query also has what
    [[metabase.lib.core/named-references->query]] puts in the `ex-data`: a `type`, and for a query that does not match
    the schema of MBQL 5, `errors`, a list of `{\"path\": ..., \"message\": ...}` with the path to each mistake in the
    query.

  The steps are those of [[metabase.query-processor.named-references/compile]], which does the same on the JVM: the
  pre-pass, preprocessing, the fallback for a table whose columns are not known, and compilation. Preprocessing is
  the lite one of [[metabase.query-processor.lite]]. The SQL is that of the driver that `--driver` names, one of
  [[drivers]]: PostgreSQL unless it says otherwise.

  Three arguments stand in for what the JVM reads from the settings of a Metabase instance and from its clock:
  `--timezone` is the report timezone, `--start-of-week` is the day that a week starts on, and `--now` pins the
  current moment, which the SQL then has as a literal where it would call the clock of the database.

  With `--validate` the tool stops after the pre-pass and prints `{\"query\": ...}`: the normalized query, which is the
  query as Lib understood it. That also works for a query that this build cannot compile yet."
  (:require
   ["fs" :as fs]
   ["util" :as node-util]
   [clojure.string :as str]
   [goog.object :as gobj]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver.postgres]
   [metabase.driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.query-processor.lite :as qp.lite]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.util :as u]
   [metabase.util.js-joda :as u.js-joda]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf]))

(comment metabase.driver.postgres/keep-me
         metabase.driver.sql/keep-me)

(def ^:private drivers
  "The drivers that the tool compiles for, the default first: PostgreSQL, and the generic SQL driver, the parent of
  every SQL driver, which has no SQL that only one database understands."
  [:postgres :sql])

(def ^:private days-of-week
  "The days that a week can start on, as `--start-of-week` takes them. The first is the default, as in Metabase."
  [:sunday :monday :tuesday :wednesday :thursday :friday :saturday])

(def ^:private usage
  (str/join
   "\n"
   ["Usage: mbql-compile --query FILE [--metadata FILE] [--driver DRIVER] [--timezone ZONE]"
    "                    [--start-of-week DAY] [--now INSTANT] [--validate]"
    ""
    "Compile an MBQL 5 query with named references to SQL: a table is a [schema, table] pair, and a"
    "column is a name ref with a base-type. No Metabase instance is needed, and the query is the only"
    "required input."
    ""
    "  --query FILE      the query, as JSON. FILE can be - for standard input"
    "  --metadata FILE   barebones metadata, as JSON, for what the query cannot carry: the columns of"
    "                    a table, and the fingerprint of a column, which binning needs. For example"
    "                    {\"fields\": [{\"table\": \"orders\", \"name\": \"total\", \"base-type\": \"type/Float\","
    "                                 \"fingerprint\": {\"type\": {\"type/Number\": {\"min\": 0, \"max\": 100}}}}]}"
    (str "  --driver DRIVER   the SQL to write: " (str/join " or " (map name drivers)) ". The default is "
         (name (first drivers)))
    "  --timezone ZONE   the report timezone, for example America/New_York: the zone that a date, or a"
    "                    date and time, in the query is in when it names none. The default is UTC. The"
    "                    generic SQL driver has no report timezone, and always takes UTC"
    "  --start-of-week DAY"
    (str "                    the day that a week starts on, for example monday. The default is "
         (name (first days-of-week)))
    "  --now INSTANT     compile as if this were the current moment, for example 2024-06-17T12:00:00Z:"
    "                    the SQL has it as a literal where it would call the clock of the database"
    "  --validate        only check the query, and print it normalized instead of its SQL"
    "  -h, --help        show this text"
    ""
    "Output: one JSON object on standard output."
    "  The query compiles:   {\"sql\": \"...\", \"params\": [...]}                                   exit code 0"
    "  With --validate:      {\"query\": <the normalized query>}                                 exit code 0"
    "  Anything else:        {\"stage\": \"usage|read|validate|preprocess|compile\", \"error\": \"...\"}  exit code 1"
    ""
    "Example query:"
    "  {\"stages\": [{\"source-table\": [\"public\", \"orders\"],"
    "               \"aggregation\": [[\"sum\", {}, [\"field\", {\"base-type\": \"type/Float\"}, \"total\"]]]}]}"]))

(mu/defn- database :- ::lib.schema.metadata/database
  "The database of the query. A query with named references names none, so this is a database of `driver` with the
  features that the driver supports, as [[metabase.query-processor.named-references/compile]] makes one on the JVM."
  [driver :- (into [:enum] drivers)]
  (let [database {:lib/type :metadata/database, :id 1, :engine driver}]
    (assoc database :features (driver.u/features driver database))))

(mr/def ::stage
  "Where a run of the tool can fail: reading the command line, reading the query, checking the query, preprocessing
  it, or compiling it."
  [:enum :usage :read :validate :preprocess :compile])

(mr/def ::arguments
  [:map
   [:query         {:optional true} :string]
   [:metadata      {:optional true} :string]
   [:driver        (into [:enum] drivers)]
   [:timezone      {:optional true} :string]
   [:start-of-week (into [:enum] days-of-week)]
   [:now           {:optional true} ::u.js-joda/temporal]
   [:validate?     :boolean]
   [:help?         :boolean]])

(mr/def ::result
  "What a run of the tool gives: the text for standard output, and the exit code."
  [:map
   [:exit-code [:enum 0 1]]
   [:output    :string]])

(mu/defn- failure :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "An error for a run that fails in `stage`, for a reason that this namespace found."
  [stage   :- ::stage
   message :- :string]
  (ex-info message {::stage stage}))

(mu/defn- one-of :- :keyword
  "The keyword of `choices` whose name is `value`, the value of the command-line argument `argument`. `choices` are
  what the argument takes, the default first, and `plural` is the word for them in the error, such as `\"drivers\"`.
  A nil `value` is the default. Throws for a value that is not a choice."
  [argument :- :string
   plural   :- :string
   choices  :- [:sequential {:min 1} :keyword]
   value    :- [:maybe :string]]
  (if value
    (or (m/find-first #(= (name %) value) choices)
        (throw (failure :usage (str "Unknown " argument " " (pr-str value) ". The " plural " are: "
                                    (str/join ", " (map name choices)) "."))))
    (first choices)))

(mu/defn- timezone :- [:maybe :string]
  "`value`, the value of `--timezone`, when it is the ID of a timezone or nil. Throws for anything else."
  [value :- [:maybe :string]]
  (when value
    (try
      (t/zone-id value)
      (catch :default _
        (throw (failure :usage (str "Unknown --timezone " (pr-str value) ". It is the ID of a timezone, for example"
                                    " UTC, America/New_York or +05:30.")))))
    value))

(mu/defn- instant :- [:maybe ::u.js-joda/temporal]
  "The moment that `value`, the value of `--now`, names, or nil for nil. Throws when it names none."
  [value :- [:maybe :string]]
  (when value
    (try
      (t/instant value)
      (catch :default _
        (throw (failure :usage (str "Cannot read --now " (pr-str value) ". It is a date and time with Z or an"
                                    " offset, for example 2024-06-17T12:00:00Z or 2024-06-17T14:00:00+02:00.")))))))

(mu/defn- parse-arguments :- ::arguments
  [argv :- [:sequential :string]]
  (let [^js parsed (try
                     (node-util/parseArgs
                      (clj->js {:args    argv
                                :options {:query         {:type "string"}
                                          :metadata      {:type "string"}
                                          :driver        {:type "string"}
                                          :timezone      {:type "string"}
                                          :start-of-week {:type "string"}
                                          :now           {:type "string"}
                                          :validate      {:type "boolean"}
                                          :help          {:type "boolean", :short "h"}}}))
                     (catch :default e
                       (throw (failure :usage (ex-message e)))))
        ;; an object with no prototype, which `js->clj` leaves alone
        values     (.-values parsed)
        arguments  (m/assoc-some {:driver        (one-of "--driver" "drivers" drivers (gobj/get values "driver"))
                                  :start-of-week (one-of "--start-of-week" "days" days-of-week
                                                         (gobj/get values "start-of-week"))
                                  :validate?     (boolean (gobj/get values "validate"))
                                  :help?         (boolean (gobj/get values "help"))}
                                 :query    (gobj/get values "query")
                                 :metadata (gobj/get values "metadata")
                                 :timezone (timezone (gobj/get values "timezone"))
                                 :now      (instant (gobj/get values "now")))]
    (when-not (or (:help? arguments) (:query arguments))
      (throw (failure :usage "Missing --query FILE.")))
    arguments))

(mr/def ::input
  "An input file of the tool, as the word for it in an error message."
  [:enum "query" "metadata"])

(mu/defn- check-number-is-as-written
  "Throw when `number`, which `JSON.parse` read, may not be the number that `input` has. JavaScript reads every
  number as a double. So an integer past `Number.MAX_SAFE_INTEGER`, such as a 64-bit ID, can become another integer,
  and a number too large for a double becomes `Infinity`, which is then printed as `null`. `source` is the text of
  the number in the file. A version of Node that does not pass it gives nil, and then a large number that was
  written as a decimal is taken for an integer."
  [input  :- ::input
   number :- number?
   source :- [:maybe :string]]
  (when-not (js/Number.isFinite number)
    (throw (failure :read (str "The " input " has the number " (or source number) ", which is too large to read."))))
  (when (and (js/Number.isInteger number)
             (not (js/Number.isSafeInteger number))
             (or (nil? source)
                 (re-matches #"-?\d+" source)))
    (throw (failure :read (str "The " input " has the integer " (or source number) ". This tool reads a number the"
                               " way JavaScript does, and it reads an integer exactly only up to "
                               js/Number.MAX_SAFE_INTEGER ".")))))

(defn- json->clj
  "`x`, a value that `JSON.parse` returned, as Clojure data: an object is a map with string keys, and an array is a
  vector. `js->clj` reads an object as a map only when its `constructor` is `Object`, so it does not read an object
  that has a key named `constructor`."
  [x]
  (cond
    (array? x)                            (mapv json->clj x)
    (identical? (goog/typeOf x) "object") (into {}
                                                (map (fn [k]
                                                       [k (json->clj (gobj/get x k))]))
                                                (js-keys x))
    :else                                 x))

(mu/defn- read-json-object :- [:map-of :string [:maybe [:or :string number? :boolean map? vector?]]]
  "Read `file`, which is the JSON of `input`, as a map with string keys. `-` is standard input. `example` is an example
  of `input`, for the error about JSON that is not an object."
  [input   :- ::input
   file    :- :string
   example :- :string]
  (let [text   (try
                 (fs/readFileSync (if (= file "-") 0 file) "utf8")
                 (catch :default e
                   (throw (failure :read (str "Cannot read the " input ": " (ex-message e))))))
        parsed (try
                 (json->clj (js/JSON.parse text (fn [_k v context]
                                                  (when (number? v)
                                                    (check-number-is-as-written
                                                     input
                                                     v
                                                     (some-> context (gobj/get "source"))))
                                                  v)))
                 (catch :default e
                   (throw (cond
                            (::stage (ex-data e))
                            e

                            (instance? js/SyntaxError e)
                            (failure :read (str "The " input " is not JSON: " (ex-message e)))

                            ;; JSON that is nested too deeply, for example
                            :else
                            (failure :read (str "Cannot read the " input ": " (ex-message e)))))))]
    (when-not (map? parsed)
      (throw (failure :read (str "The " input " has to be a JSON object, for example " example "."))))
    parsed))

(mu/defn- read-query :- :metabase.lib.named-references/undecoded-query
  "Read the query in `file`."
  [file :- :string]
  (read-json-object "query" file "{\"stages\": [...]}"))

(mu/defn- read-metadata :- :metabase.lib.named-references/undecoded-metadata
  "Read the barebones metadata in `file`."
  [file :- :string]
  (read-json-object "metadata" file "{\"fields\": [...]}"))

(mu/defn- remove-unreferenced-lib-uuids :- :metabase.lib.named-references/query
  "Remove the `:lib/uuid`s of `named-query`, which is normalized: normalization gives one to every clause that has
  none, they are different on every run, and they mean nothing to whoever wrote the query. The `:lib/uuid` of an
  aggregation that an `:aggregation` ref names stays. The ref names the aggregation by it, so the query is not valid
  without it."
  [named-query :- :metabase.lib.named-references/query]
  (let [referenced? (into #{}
                          (keep (fn [x]
                                  (when (and (vector? x)
                                             (= (first x) :aggregation))
                                    (nth x 2 nil))))
                          (tree-seq coll? seq named-query))]
    (perf/postwalk (fn [x]
                     (cond-> x
                       (and (map? x)
                            (not (referenced? (:lib/uuid x))))
                       (dissoc :lib/uuid)))
                   named-query)))

(mu/defn- in-stage
  "Call `thunk`, and return what it returns. An error that it throws is thrown again as an error of `stage`, with the
  same message and `ex-data`."
  [stage :- ::stage
   thunk :- fn?]
  (try
    (thunk)
    (catch :default e
      (throw (ex-info (ex-message e) (assoc (ex-data e) ::stage stage) e)))))

(mr/def ::input-data
  "What the tool reads: the query, optional barebones metadata, the driver to compile for, the settings of the
  Metabase instance to compile for, and the moment to take for the current one, if the clock is pinned."
  [:map
   [:named-query :metabase.lib.named-references/undecoded-query]
   [:metadata    [:maybe :metabase.lib.named-references/undecoded-metadata]]
   [:driver      (into [:enum] drivers)]
   [:settings    :metabase.lib.named-references/settings]
   [:now         [:maybe ::u.js-joda/temporal]]])

(mu/defn- pre-pass :- ::lib.schema/query
  "Check the query of `input-data` with Lib, and return it as a regular MBQL 5 query with shim metadata."
  [{:keys [named-query metadata driver settings]} :- ::input-data]
  (in-stage :validate #(lib/named-references->query named-query (database driver) metadata settings)))

(mu/defn- check :- :metabase.lib.named-references/query
  "Check the query of `input-data` with Lib, and return it normalized, as MBQL with named references. The result is a
  query that this tool takes, and gives back unchanged."
  [input-data :- ::input-data]
  (-> (pre-pass input-data)
      lib/query->named-references
      remove-unreferenced-lib-uuids))

(mr/def ::compiled
  "What the tool prints for a query that compiles, before it is JSON."
  [:map
   [:sql    :string]
   [:params [:sequential [:maybe [:or :string number? :boolean]]]]])

(mu/defn- compile-to-sql :- ::compiled
  "Compile the query of `input-data` to SQL for its driver, in the steps of
  [[metabase.query-processor.named-references/compile]]."
  [{:keys [now], :as input-data} :- ::input-data]
  (let [query (pre-pass input-data)
        thunk (fn []
                (let [preprocessed (in-stage :preprocess #(-> (qp.lite/preprocess query)
                                                              lib/select-all-when-columns-unknown))
                      compiled     (in-stage :compile #(qp.lite/compile-preprocessed preprocessed))]
                  {:sql    (:query compiled)
                   ;; a parameter is a string, a number or a boolean, or a value that JSON has no type for: a UUID,
                   ;; or a date or a time, which is written as `java.time` writes it, such as
                   ;; `2024-01-01T10:30-05:00`
                   :params (mapv (fn [param]
                                   (cond-> param
                                     (not ((some-fn nil? string? number? boolean?) param)) str))
                                 (:params compiled))}))]
    (qp.lite/do-with-setup query (if now
                                   #(qp.timezone/do-with-pinned-now now thunk)
                                   thunk))))

(mu/defn- error-output :- [:map [:stage ::stage] [:error :string]]
  "What the tool prints for error `e`, before it is JSON. The `ex-data` of an error of the pre-pass, or of the fallback
  for a table whose columns are not known, is written for whoever wrote the query, and all of it is printed. The
  `ex-data` of an error of the query processor can hold the query and its metadata, so only its `:type` is."
  [e :- [:fn {:error/message "an ExceptionInfo"} ex-data]]
  (let [data                   (ex-data e)
        query-processor-error? (and (contains? #{:preprocess :compile} (::stage data))
                                    (not= (some-> (:type data) namespace) "metabase.lib.named-references"))]
    (into (array-map :stage (::stage data), :error (ex-message e))
          (-> (if query-processor-error?
                (select-keys data [:type])
                (dissoc data ::stage))
              (m/update-existing :type name)
              lib/remove-lib-uuids))))

(mu/defn- ->json :- :string
  [x :- :map]
  (js/JSON.stringify (clj->js x :keyword-fn u/qualified-name)))

(mu/defn run :- ::result
  "Run the tool with the command-line arguments `argv`. Returns what it prints and its exit code, so that this can be
  called without a process to exit, in a test for example."
  [argv :- [:sequential :string]]
  (try
    (let [{:keys [help? validate? query metadata driver start-of-week now], report-timezone :timezone}
          (parse-arguments argv)

          input-data
          (fn []
            {:named-query (read-query query)
             :metadata    (some-> metadata read-metadata)
             :driver      driver
             :settings    (m/assoc-some {:start-of-week start-of-week} :report-timezone report-timezone)
             :now         now})]
      {:exit-code 0
       :output    (cond
                    help?     usage
                    validate? (->json {:query (check (input-data))})
                    :else     (->json (compile-to-sql (input-data))))})
    (catch :default e
      ;; anything else is a bug in the tool, and Node prints its stack trace
      (when-not (::stage (ex-data e))
        (throw e))
      {:exit-code 1
       :output    (->json (error-output e))})))

(mu/defn -main
  "The entry point of the Node script. It sets the exit code and does not exit, so that Node first writes all of the
  output: a write to a pipe is not finished when `write` returns."
  [& argv :- [:* :string]]
  (let [{:keys [exit-code output]} (run (vec argv))]
    (.write js/process.stdout (str output "\n"))
    (set! (.-exitCode js/process) exit-code)))
