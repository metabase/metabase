(ns metabase.query-processor.mbql-compile
  "`mbql-compile`: a Node command-line tool that checks MBQL with named references. It needs no Metabase instance and
  no metadata file: the query is its only input. [[metabase.lib.named-references]] describes the format.

    bun run build:mbql-compile
    node target/mbql-compile.js --query test_resources/mbql_compile/examples/join.json --pretty

  It writes one JSON object to standard output:

  - `{\"query\": ...}`, with exit code 0, when the query is well formed. The query is the normalized one: the query as
    Lib understood it, which is not always the query as it was written.

  - `{\"stage\": ..., \"error\": ...}`, with exit code 1, when it is not. `stage` says where the run failed, and is a
    `::stage`. An error from checking the query also has what [[metabase.lib.core/named-references->query]] puts in
    the `ex-data`: a `type`, and for a query that does not match the schema of MBQL 5, `errors`, a list of
    `{\"path\": ..., \"message\": ...}` with the path to each mistake in the query.

  This is the walking skeleton of the tool. It does not compile the query to SQL yet, so it takes no driver."
  (:require
   ["fs" :as fs]
   ["util" :as node-util]
   [clojure.string :as str]
   [goog.object :as gobj]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(def ^:private usage
  (str/join
   "\n"
   ["Usage: mbql-compile --query FILE [--pretty]"
    ""
    "Check an MBQL 5 query with named references: a table is a [schema, table] pair, and a column is"
    "a name ref with a base-type. No Metabase instance and no metadata file are needed."
    ""
    "  --query FILE   the query, as JSON. FILE can be - for standard input"
    "  --pretty       indent the JSON output"
    "  -h, --help     show this text"
    ""
    "Output: one JSON object on standard output."
    "  The query is well formed:  {\"query\": <the normalized query>}                     exit code 0"
    "  It is not:                 {\"stage\": \"usage|read|validate\", \"error\": \"...\"}      exit code 1"
    ""
    "Example query:"
    "  {\"stages\": [{\"source-table\": [\"public\", \"orders\"],"
    "               \"aggregation\": [[\"sum\", {}, [\"field\", {\"base-type\": \"type/Float\"}, \"total\"]]]}]}"]))

(def ^:private database
  "The database of the query. A query with named references names none, and whether it is well formed does not depend
  on the driver, so this says nothing about one. The engine and its features arrive with `--driver`, once the tool
  compiles."
  {:lib/type :metadata/database, :id 1})

(mr/def ::stage
  "Where a run of the tool can fail: reading the command line, reading the query, or checking the query."
  [:enum :usage :read :validate])

(mr/def ::arguments
  [:map
   [:query   {:optional true} :string]
   [:pretty? :boolean]
   [:help?   :boolean]])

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
                                :options {:query  {:type "string"}
                                          :pretty {:type "boolean"}
                                          :help   {:type "boolean", :short "h"}}}))
                     (catch :default e
                       (throw (failure :usage (ex-message e)))))
        ;; an object with no prototype, which `js->clj` leaves alone
        values     (.-values parsed)
        arguments  (cond-> {:pretty? (boolean (gobj/get values "pretty"))
                            :help?   (boolean (gobj/get values "help"))}
                     (gobj/get values "query") (assoc :query (gobj/get values "query")))]
    (when-not (or (:help? arguments) (:query arguments))
      (throw (failure :usage "Missing --query FILE.")))
    arguments))

(mu/defn- read-query :- :metabase.lib.named-references/undecoded-query
  "Read the query in `file`, which is JSON, as a map with string keys. `-` is standard input."
  [file :- :string]
  (let [text   (try
                 (fs/readFileSync (if (= file "-") 0 file) "utf8")
                 (catch :default e
                   (throw (failure :read (str "Cannot read the query: " (ex-message e))))))
        parsed (try
                 (js->clj (js/JSON.parse text))
                 (catch :default e
                   (throw (failure :read (str "The query is not JSON: " (ex-message e))))))]
    (when-not (map? parsed)
      (throw (failure :read "The query has to be a JSON object, for example {\"stages\": [...]}.")))
    parsed))

(mu/defn- check :- :metabase.lib.named-references/query
  "Check `named-query` with Lib, and return it normalized, as MBQL with named references. The `:lib/uuid`s that
  normalization adds are left out: they are different on every run, and mean nothing to whoever wrote the query."
  [named-query :- :metabase.lib.named-references/undecoded-query]
  (try
    (-> (lib/named-references->query named-query database)
        lib/query->named-references
        lib/remove-lib-uuids)
    (catch :default e
      (throw (ex-info (ex-message e) (assoc (ex-data e) ::stage :validate) e)))))

(mu/defn- error-output :- [:map [:stage ::stage] [:error :string]]
  "What the tool prints for error `e`, before it is JSON."
  [e :- [:fn {:error/message "an ExceptionInfo"} ex-data]]
  (let [data (ex-data e)]
    (into (array-map :stage (::stage data), :error (ex-message e))
          (-> (dissoc data ::stage)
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
      (let [{:keys [help? query]} (parse-arguments argv)]
        {:exit-code 0
         :output    (if help?
                      usage
                      (->json {:query (check (read-query query))} pretty?))})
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
