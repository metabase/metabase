(ns metabase.query-processor.mbql-compile
  "`mbql-compile`: a Node command-line tool that compiles MBQL with named references to SQL. It needs no Metabase
  instance and no metadata file: the query is its only input. [[metabase.lib.named-references]] describes the format.

    bun run build:mbql-compile
    node target/mbql-compile.js --query test_resources/mbql_compile/examples/join-and-breakout.json --pretty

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
  the lite one of [[metabase.query-processor.lite]]. The SQL is that of the generic `:sql` driver, the parent of
  every SQL driver: it has no SQL that only one database understands, and no temporal bucketing.

  With `--validate` the tool stops after the pre-pass and prints `{\"query\": ...}`: the normalized query, which is the
  query as Lib understood it. That also works for a query that this build cannot compile yet."
  (:require
   ["fs" :as fs]
   ["util" :as node-util]
   [clojure.string :as str]
   [goog.object :as gobj]
   [medley.core :as m]
   [metabase.driver.sql]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.query-processor.lite :as qp.lite]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf]))

(comment metabase.driver.sql/keep-me)

(def ^:private usage
  (str/join
   "\n"
   ["Usage: mbql-compile --query FILE [--validate] [--pretty]"
    ""
    "Compile an MBQL 5 query with named references to SQL: a table is a [schema, table] pair, and a"
    "column is a name ref with a base-type. No Metabase instance and no metadata file are needed."
    "The SQL is generic SQL. Temporal bucketing and temporal literals do not compile yet."
    ""
    "  --query FILE   the query, as JSON. FILE can be - for standard input"
    "  --validate     only check the query, and print it normalized instead of its SQL"
    "  --pretty       indent the JSON output"
    "  -h, --help     show this text"
    ""
    "Output: one JSON object on standard output."
    "  The query compiles:   {\"sql\": \"...\", \"params\": [...]}                                   exit code 0"
    "  With --validate:      {\"query\": <the normalized query>}                                 exit code 0"
    "  Anything else:        {\"stage\": \"usage|read|validate|preprocess|compile\", \"error\": \"...\"}  exit code 1"
    ""
    "Example query:"
    "  {\"stages\": [{\"source-table\": [\"public\", \"orders\"],"
    "               \"aggregation\": [[\"sum\", {}, [\"field\", {\"base-type\": \"type/Float\"}, \"total\"]]]}]}"]))

(def ^:private driver
  "The driver that the tool compiles for: the generic SQL driver. `--driver` arrives with the first real driver."
  :sql)

(mu/defn- database :- ::lib.schema.metadata/database
  "The database of the query. A query with named references names none, so this is a database of [[driver]] with the
  features that the driver supports, as [[metabase.query-processor.named-references/compile]] makes one on the JVM."
  []
  (let [database {:lib/type :metadata/database, :id 1, :engine driver}]
    (assoc database :features (driver.u/features driver database))))

(mr/def ::stage
  "Where a run of the tool can fail: reading the command line, reading the query, checking the query, preprocessing
  it, or compiling it."
  [:enum :usage :read :validate :preprocess :compile])

(mr/def ::arguments
  [:map
   [:query     {:optional true} :string]
   [:validate? :boolean]
   [:pretty?   :boolean]
   [:help?     :boolean]])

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

(mu/defn- parse-arguments :- ::arguments
  [argv :- [:sequential :string]]
  (let [^js parsed (try
                     (node-util/parseArgs
                      (clj->js {:args    argv
                                :options {:query    {:type "string"}
                                          :validate {:type "boolean"}
                                          :pretty   {:type "boolean"}
                                          :help     {:type "boolean", :short "h"}}}))
                     (catch :default e
                       (throw (failure :usage (ex-message e)))))
        ;; an object with no prototype, which `js->clj` leaves alone
        values     (.-values parsed)
        arguments  (cond-> {:validate? (boolean (gobj/get values "validate"))
                            :pretty?   (boolean (gobj/get values "pretty"))
                            :help?     (boolean (gobj/get values "help"))}
                     (gobj/get values "query") (assoc :query (gobj/get values "query")))]
    (when-not (or (:help? arguments) (:query arguments))
      (throw (failure :usage "Missing --query FILE.")))
    arguments))

(mu/defn- check-number-is-as-written
  "Throw when `number`, which `JSON.parse` read, may not be the number that the query has. JavaScript reads every
  number as a double. So an integer past `Number.MAX_SAFE_INTEGER`, such as a 64-bit ID, can become another integer,
  and a number too large for a double becomes `Infinity`, which is then printed as `null`. `source` is the text of
  the number in the query. A version of Node that does not pass it gives nil, and then a large number that was
  written as a decimal is taken for an integer."
  [number :- number?
   source :- [:maybe :string]]
  (when-not (js/Number.isFinite number)
    (throw (failure :read (str "The query has the number " (or source number) ", which is too large to read."))))
  (when (and (js/Number.isInteger number)
             (not (js/Number.isSafeInteger number))
             (or (nil? source)
                 (re-matches #"-?\d+" source)))
    (throw (failure :read (str "The query has the integer " (or source number) ". This tool reads a number the way"
                               " JavaScript does, and it reads an integer exactly only up to "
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

(mu/defn- read-query :- :metabase.lib.named-references/undecoded-query
  "Read the query in `file`, which is JSON, as a map with string keys. `-` is standard input."
  [file :- :string]
  (let [text   (try
                 (fs/readFileSync (if (= file "-") 0 file) "utf8")
                 (catch :default e
                   (throw (failure :read (str "Cannot read the query: " (ex-message e))))))
        parsed (try
                 (json->clj (js/JSON.parse text (fn [_k v context]
                                                  (when (number? v)
                                                    (check-number-is-as-written
                                                     v
                                                     (some-> context (gobj/get "source"))))
                                                  v)))
                 (catch :default e
                   (throw (cond
                            (::stage (ex-data e))
                            e

                            (instance? js/SyntaxError e)
                            (failure :read (str "The query is not JSON: " (ex-message e)))

                            ;; JSON that is nested too deeply, for example
                            :else
                            (failure :read (str "Cannot read the query: " (ex-message e)))))))]
    (when-not (map? parsed)
      (throw (failure :read "The query has to be a JSON object, for example {\"stages\": [...]}.")))
    parsed))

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

(mu/defn- pre-pass :- ::lib.schema/query
  "Check `named-query` with Lib, and return it as a regular MBQL 5 query with shim metadata."
  [named-query :- :metabase.lib.named-references/undecoded-query]
  (in-stage :validate #(lib/named-references->query named-query (database))))

(mu/defn- check :- :metabase.lib.named-references/query
  "Check `named-query` with Lib, and return it normalized, as MBQL with named references. The result is a query that
  this tool takes, and gives back unchanged."
  [named-query :- :metabase.lib.named-references/undecoded-query]
  (-> (pre-pass named-query)
      lib/query->named-references
      remove-unreferenced-lib-uuids))

(mr/def ::compiled
  "What the tool prints for a query that compiles, before it is JSON."
  [:map
   [:sql    :string]
   [:params [:sequential [:maybe [:or :string number? :boolean]]]]])

(mu/defn- compile-to-sql :- ::compiled
  "Compile `named-query` to SQL for [[driver]], in the steps of [[metabase.query-processor.named-references/compile]]."
  [named-query :- :metabase.lib.named-references/undecoded-query]
  (let [query (pre-pass named-query)]
    (qp.lite/do-with-setup
     query
     (fn []
       (let [preprocessed (in-stage :preprocess #(-> (qp.lite/preprocess query)
                                                     lib/select-all-when-columns-unknown))
             compiled     (in-stage :compile #(qp.lite/compile-preprocessed preprocessed))]
         {:sql    (:query compiled)
          ;; a parameter is a string, a number or a boolean, or a value that JSON has no type for, such as a UUID
          :params (mapv (fn [param]
                          (cond-> param
                            (not ((some-fn nil? string? number? boolean?) param)) str))
                        (:params compiled))})))))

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
  [x       :- :map
   pretty? :- :boolean]
  (js/JSON.stringify (clj->js x :keyword-fn u/qualified-name) nil (if pretty? 2 0)))

(mu/defn run :- ::result
  "Run the tool with the command-line arguments `argv`. Returns what it prints and its exit code, so that this can be
  called without a process to exit, in a test for example."
  [argv :- [:sequential :string]]
  ;; an error in the arguments should still be printed the way they ask for
  (let [pretty? (boolean (some #{"--pretty"} argv))]
    (try
      (let [{:keys [help? validate? query]} (parse-arguments argv)]
        {:exit-code 0
         :output    (cond
                      help?     usage
                      validate? (->json {:query (check (read-query query))} pretty?)
                      :else     (->json (compile-to-sql (read-query query)) pretty?))})
      (catch :default e
        ;; anything else is a bug in the tool, and Node prints its stack trace
        (when-not (::stage (ex-data e))
          (throw e))
        {:exit-code 1
         :output    (->json (error-output e) pretty?)}))))

(mu/defn -main
  "The entry point of the Node script. It sets the exit code and does not exit, so that Node first writes all of the
  output: a write to a pipe is not finished when `write` returns."
  [& argv :- [:* :string]]
  (let [{:keys [exit-code output]} (run (vec argv))]
    (.write js/process.stdout (str output "\n"))
    (set! (.-exitCode js/process) exit-code)))
