(ns metabase-enterprise.data-complexity-score.cli
  "CLI entrypoint for computing the data complexity score.

  Two source modes:

    `--source representation` (default) — scores an on-disk serdes export. No appdb required
       unless `--write-to-appdb true` is also requested. Useful for offline scoring of
       benchmarks, CI, and exploratory analysis.

    `--source appdb` — bootstraps the application database and scores live entities the same
       way the cron job (`task.complexity-score`) and API endpoint do.

  Neither mode writes the score to the appdb unless `--write-to-appdb true` is passed.

  Connecting to an appdb, to score it or to write to it, needs its schema to match this version of Metabase.

  Two invocation styles:

    Dev (classpath, no AOT):
      clojure -M:ee:dev -m metabase-enterprise.data-complexity-score.cli --source appdb
      clojure -M:ee:dev -m metabase-enterprise.data-complexity-score.cli \\
        --source representation -r path/to/fixture/

    AOT JAR (via `metabase.core.bootstrap`):
      java -jar metabase.jar --mode complexity-score --source appdb
      java -jar metabase.jar --mode complexity-score \\
        --source representation -r path/to/fixture/

  Same `fail!` pattern and arg style as the other standalone-mode CLIs,
  and the same bootstrap-dispatched [[entrypoint]] hook."
  (:require
   [clojure.java.io :as io]
   [clojure.tools.cli :as cli]
   [metabase-enterprise.data-complexity-score.complexity :as complexity]
   [metabase-enterprise.data-complexity-score.metabot-scope :as metabot-scope]
   [metabase-enterprise.data-complexity-score.models.data-complexity-score :as data-complexity-score]
   [metabase-enterprise.data-complexity-score.representation :as representation]
   [metabase-enterprise.data-complexity-score.synonym-source :as synonym-source]
   [metabase-enterprise.data-complexity-score.task.complexity-score :as task.complexity-score]
   [metabase.app-db.core :as mdb]
   ;; Loaded for side-effect: derives setting :on-change event topics from :metabase/event.
   ;; metabase.core.core/entrypoint normally does this, but the standalone CLI bypasses it.
   [metabase.driver.init]
   [metabase.search.embeddings.startup :as embeddings.startup]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

;; CLI entry point: stdout/stderr is the user interface
#_{:clj-kondo/ignore [:discouraged-var]}
(def ^:private output!
  "Alias for println so the lint suppression stays in one place."
  println)

(defn- fail!
  "Print an error to stderr and exit 1."
  [& messages]
  (binding [*out* *err*]
    (doseq [msg messages] (output! msg)))
  (flush)
  (System/exit 1))

(defn- fail-with-trace!
  "Print `t`'s stack trace (including `caused by` chain) to stderr, then fail! with a one-line summary.
  Used for unexpected throwables — keeps the SQL exception / column-mismatch site visible instead of
  collapsing it into just `<class>: <message>`."
  [^Throwable t]
  (.printStackTrace t)
  (fail! (format "%s: %s" (.getName (class t)) (.getMessage t))))

(defn- validate-dir! [path]
  (let [f (io/file path)]
    (cond
      (not (.exists f))       (throw (ex-info (str "--representation-dir does not exist: " path)
                                              {:cli-validation true :path path}))
      (not (.isDirectory f))  (throw (ex-info (str "--representation-dir must be a directory: " path)
                                              {:cli-validation true :path path})))))

(def ^:private cli-options
  [["-s" "--source SOURCE"           "'representation' (default) or 'appdb'."
    :default "representation"
    :validate [#{"representation" "appdb"} "--source must be 'representation' or 'appdb'."]]
   ["-r" "--representation-dir PATH" "Directory of a serdes YAML export. Required when --source is 'representation'."]
   ["-e" "--embeddings PATH"         "Explicit embeddings JSON file. Overrides embeddings.json in the directory."]
   ["-w" "--write-to-appdb BOOL"     "Save the score in the appdb. With --source appdb it becomes the instance's own score. Defaults to false."
    :default false
    :parse-fn #(case % "true" true "false" false ::invalid)
    :validate [#(not= % ::invalid) "--write-to-appdb must be 'true' or 'false'."]]
   ["-o" "--output PATH"             "Write pretty JSON to a file instead of single-line JSON on stdout."]
   ;; Consumed by `metabase.core.bootstrap` when invoked as `java -jar metabase.jar --mode …`. Declared
   ;; here so tools.cli accepts it and `parse-opts` doesn't report it as an unknown flag.
   [nil  "--mode MODE"               "(JAR invocation only; handled by bootstrap before reaching this CLI.)"]
   ["-h" "--help"                    "Show this message."]])

(defn- usage [summary]
  (str "Usage:\n"
       "  clojure -M:ee:dev -m metabase-enterprise.data-complexity-score.cli [options]\n"
       "  java -jar metabase.jar --mode complexity-score [options]\n\n"
       "Options:\n" summary))

(defn- write-result! [result output-path]
  (if output-path
    (spit output-path (json/encode result {:pretty true}))
    (do
      (output! (json/encode result))
      (flush))))

(defn- validate-options!
  "Throws `ex-info` with `:cli-validation true` on user-facing misconfigurations."
  [{:keys [source representation-dir embeddings]}]
  (case source
    "appdb"
    (when (or representation-dir embeddings)
      (throw (ex-info "--source appdb does not accept --representation-dir or --embeddings"
                      {:cli-validation true})))

    "representation"
    (do
      (when-not representation-dir
        (throw (ex-info "Missing --representation-dir option (required for --source representation)"
                        {:cli-validation true})))
      (validate-dir! representation-dir))))

(def ^:private schema-mismatch-messages
  {:none    "it has no Metabase schema."
   :older   "it is from an older version. Use the jar of the version that last migrated it."
   :newer   "it was migrated by a newer version. Use the jar of that version."
   :unknown "it doesn't record which version last migrated it."})

(defn- setup-appdb!
  "Connect to the appdb without migrating it.
  Throws `ex-info` with `:cli-validation true` when its schema doesn't match this version of Metabase."
  []
  (mdb/setup-db-without-migrations!)
  ;; The models read the schema of this version. Against another one a query can fail, or succeed and give a wrong
  ;; score.
  ;; TODO (Chris 2026-12-29) -- to score appdbs from other versions, see the design in BOT-3167.
  (when-let [mismatch (mdb/schema-mismatch)]
    (throw (ex-info (str "Can't use this appdb with this version of Metabase: " (schema-mismatch-messages mismatch))
                    {:cli-validation true, :schema-mismatch mismatch}))))

(defn- run-appdb-mode!
  "Score against the live appdb; optionally persist the row.
  Snowplow is off here, so we don't advance `data-complexity-scoring-last-fingerprint` — leave that to the cron."
  [write?]
  (setup-appdb!)
  ;; `metabase.core.core/init!` does this on the server, but standalone modes skip it. Without it a synonym axis
  ;; configured for the `in-process` provider finds nothing registered and fails with `:provider-not-registered`.
  (embeddings.startup/ensure-in-process-provider!)
  (let [result (complexity/complexity-scores
                (assoc (synonym-source/complexity-scores-opts)
                       :metabot-scope (metabot-scope/internal-metabot-scope)
                       :emit-snowplow? false))]
    (when write?
      (data-complexity-score/record-score! (task.complexity-score/current-fingerprint) "appdb" result))
    result))

(defn- run-representation-mode!
  "Score against an on-disk serdes export; optionally persist with `source` = `representation:<digest>`."
  [{:keys [representation-dir embeddings]} write?]
  (when write?
    (setup-appdb!))
  (let [{:keys [library universe embedder digest]} (representation/load-dir representation-dir
                                                                            :embeddings-path embeddings)
        result                                     (complexity/score-from-entities library universe embedder {})]
    (when write?
      (data-complexity-score/record-score! (task.complexity-score/current-fingerprint)
                                           (str "representation:" digest)
                                           result))
    result))

(defn- with-defaults
  "Apply parse-opts-style defaults so library callers (tests, REPL) don't have to thread them."
  [options]
  (cond-> options
    (nil? (:source options)) (assoc :source "representation")))

(defn- run-cli
  "Pure core of the CLI: validates options and dispatches to the source-specific runner.
  Returns the result map so tests can call this directly without intercepting `System/exit`.
  Throws `ex-info` for validation failures (`:cli-validation true`) and propagates `representation/load-dir`'s
  `ex-info` (e.g. missing `--embeddings` override).
  [[entrypoint]] converts those to `fail!`; library callers can inspect the ex-data themselves."
  [options]
  (let [options (with-defaults options)]
    (validate-options! options)
    (let [write? (boolean (:write-to-appdb options))]
      (if (= (:source options) "appdb")
        (run-appdb-mode! write?)
        (run-representation-mode! options write?)))))

(defn entrypoint
  "Main entrypoint. Receives raw args (a seq) and owns the process — it always calls `System/exit`.
  Called from [[metabase.core.bootstrap/run-standalone-mode]] via `--mode complexity-score`
  in the AOT JAR, and delegated to from [[-main]] for the `clj -M:ee:dev -m …` dev path."
  [args]
  (let [{:keys [options errors summary]} (cli/parse-opts args cli-options)]
    (cond
      (:help options) (do (output! (usage summary)) (System/exit 0))
      (seq errors)    (apply fail! errors)
      :else           (try
                        (write-result! (run-cli options) (:output options))
                        (catch clojure.lang.ExceptionInfo e
                          ;; Handle CLI validation failures (`:cli-validation`) and missing-embeddings
                          ;; failures from representation (`:embeddings-path`) — both are user-facing
                          ;; misconfigurations rather than bugs. Everything else gets the stack trace
                          ;; so an `ex-cause` SQL exception remains diagnosable from the terminal.
                          (let [data (ex-data e)]
                            (if (or (:cli-validation data) (:embeddings-path data))
                              (fail! (ex-message e))
                              (fail-with-trace! e))))
                        (catch Throwable t
                          ;; Print the trace so the failing query/site is visible.
                          (fail-with-trace! t))))
    (System/exit 0)))

;; No `(:gen-class)` — the AOT JAR routes through [[metabase.core.bootstrap]] and dispatches to
;; [[entrypoint]] via `requiring-resolve`, so a class-file `-main` would be dead weight. `-main`
;; only exists for the `clj -M:ee:dev -m …cli` dev path.
#_{:clj-kondo/ignore [:main-without-gen-class]}
(defn -main
  "Dev entrypoint. Delegates to [[entrypoint]], which owns the process and calls `System/exit`."
  [& args]
  (entrypoint args))
