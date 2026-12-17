(ns metabase-enterprise.security-center.matching
  "Advisory matching engine. Evaluates HoneySQL queries against the appdb
   and combines with version checks to determine match status."
  (:require
   [clojure.edn :as edn]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [honey.sql :as sql]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.models.security-advisory :as security-advisory]
   [metabase-enterprise.security-center.version :as version]
   [metabase.app-db.core :as mdb]
   [metabase.driver.h2 :as h2]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.security-center.schema :as schema]
   [metabase.settings.core :as setting]
   [metabase.util.connection :as u.connection]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [next.jdbc.result-set :as rs]))

(set! *warn-on-reflection* true)

(def ^:private QueryResult
  "Result of executing a matching query: true (matched), false (no match), or :error."
  [:or :boolean [:= :error]])

;;; ---------------------------------------------- Query Execution ------------------------------------------------

(defn- select-query-for-dialect
  "Pick the matching query for the current appdb dialect, falling back to :default."
  [matching-query]
  (or (get matching-query (mdb/db-type))
      (get matching-query :default)))

(def engine-version
  "The newest matching-engine version this code runs: 1 is the original engine, 2 adds `[:effective_setting \"key\"]`."
  2)

(defn- validate-select-query
  "Validate that a parsed HoneySQL map is a SELECT-only query (has :select, no mutation keys and no :raw)."
  [query driver-key]
  (when-not (map? query)
    (throw (ex-info "Matching query must be a map" {:driver driver-key :query query})))
  (when-not (contains? query :select)
    (throw (ex-info "Matching query must contain :select" {:driver driver-key :query query})))
  (let [mutation-keys #{:insert-into :update :delete :delete-from :truncate :drop-table :alter-table :create-table}
        found         (set/intersection mutation-keys (set (keys query)))]
    (when (seq found)
      (throw (ex-info "Matching query must be SELECT-only, found mutation keys" {:driver driver-key :keys found}))))
  ;; `:raw` text is copied into the SQL as is, so it could carry a second statement.
  (when (some #(and (ident? %) (= "raw" (name %))) (tree-seq coll? seq query))
    (throw (ex-info "Matching query must not contain :raw" {:driver driver-key})))
  query)

(defn parse-matching-query
  "`matching-query`, a map of driver -> HoneySQL query or its EDN string, with each query read and checked to be a
  SELECT query. nil stays nil."
  [matching-query]
  (when matching-query
    (when-not (map? matching-query)
      (throw (ex-info "Matching query must be a map of driver to query" {:query matching-query})))
    (mu/validate-throw ::schema/matching-query
                       (reduce-kv (fn [m driver-key query]
                                    (assoc m driver-key (validate-select-query (cond-> query (string? query) edn/read-string)
                                                                               driver-key)))
                                  {}
                                  matching-query))))

(defn- chosen-matching-query
  "The query of the `matching_queries` entry with the highest engine version this code runs, read and checked, else
  `matching_query`."
  [{:keys [matching_queries matching_query]}]
  (if-let [entry (some->> matching_queries
                          (filter #(<= (:engine_version %) engine-version))
                          not-empty
                          (apply max-key :engine_version))]
    (parse-matching-query (:query entry))
    matching_query))

(defn- effective-setting-value
  "The effective value of the setting named `setting-name` (env var, DB row or default, through its getter, never
  running its `:init`), as the string the setting table would store for it. Throws for a key that is not a string, an
  unknown setting, a `:sensitive?` or encrypted one, or a value that does not fit the setting's type."
  [setting-name]
  (when-not (string? setting-name)
    (throw (ex-info "The key of :effective_setting must be a string literal" {:key setting-name})))
  (let [{setting-type :type :keys [sensitive? encryption]} (setting/resolve-setting setting-name)]
    (when (or sensitive? (not= :no encryption))
      (throw (ex-info (format "Setting %s is sensitive or encrypted and cannot be matched on" setting-name)
                      {:key setting-name})))
    (setting/value->stored-string setting-type (setting/read-setting setting-name))))

(defn- resolve-effective-settings
  "`hsql-query` with each `[:effective_setting \"key\"]` replaced by `[:lift value]`, so that the setting's effective
  value reaches the database as a bound parameter."
  [hsql-query]
  (walk/postwalk (fn [form]
                   (if (and (vector? form)
                            (not (map-entry? form))
                            (= :effective_setting (first form)))
                     (if (= 2 (count form))
                       [:lift (effective-setting-value (second form))]
                       (throw (ex-info ":effective_setting takes exactly one key" {:form form})))
                     form))
                 hsql-query))

(def ^:private query-timeout-seconds
  "Maximum execution time in seconds for advisory matching queries."
  120)

(defn- query-read-only!
  "Execute a HoneySQL query on a fresh connection with defense-in-depth:
   1. setReadOnly(true) — driver-level write rejection
   2. Explicit transaction with unconditional rollback — guarantees no writes persist
      even if the driver doesn't enforce read-only
   3. setQueryTimeout — kills the query if it exceeds [[query-timeout-seconds]]
   H2 enforces neither 1 nor 2 for DDL, so there the SQL itself must parse as read-only statements."
  [hsql-query]
  (let [[sql & params] (sql/format hsql-query {:quoted       true
                                               :dialect      :metabase.app-db.setup/application-db
                                               :quoted-snake false})
        driver         (mdb/db-type)]
    (with-open [^java.sql.Connection conn (.getConnection (mdb/data-source))]
      (when (= driver :h2)
        (h2/check-read-only-sql! conn sql))
      (.setReadOnly conn true)
      (.setAutoCommit conn false)
      (try
        (with-open [stmt (doto (sql-jdbc.execute/prepared-statement driver conn sql params)
                           (u.connection/set-query-timeout! query-timeout-seconds))
                    rs   (sql-jdbc.execute/execute-prepared-statement! driver stmt)]
          (rs/datafiable-result-set rs conn {}))
        (finally
          (.rollback conn))))))

(mu/defn execute-matching-query! :- QueryResult
  "Execute a matching query against the appdb.
   Returns true if rows matched, false if no rows, :error if query failed.
   `[:effective_setting \"key\"]` in the query stands for the setting's effective value, bound as a parameter.
   nil matching_query means 'affects all instances' — returns true."
  [matching-query :- ::schema/matching-query]
  (if (nil? matching-query)
    true
    (if-let [query (select-query-for-dialect matching-query)]
      (try
        (boolean (seq (query-read-only! (resolve-effective-settings query))))
        (catch Throwable e
          (log/warnf "Matching query failed: %s" (ex-message e))
          :error))
      (do
        (log/warnf "No matching query for dialect %s or default" (name (mdb/db-type)))
        :error))))

(defn- advisory-query-result
  "Run the advisory's chosen matching query, see [[execute-matching-query!]]; :error if that query is invalid."
  [advisory]
  (let [query (try
                (chosen-matching-query advisory)
                (catch Throwable e
                  (log/warnf "Invalid matching query: %s" (ex-message e))
                  ::invalid))]
    (if (= ::invalid query)
      :error
      (execute-matching-query! query))))

;;; ------------------------------------------- Advisory Evaluation ------------------------------------------------

(mu/defn evaluate-advisory :- ::schema/match-status
  "Resolve a match status from a version-range check and a matching-query result.

   Affected means in-range AND matched, so `:error` (couldn't determine) only
   survives when the version check didn't already settle it — the same way SQL
   gives `FALSE AND NULL` = `FALSE`.

     in-range?    = false  → :resolved if matched, else :not_affected
     query-result = :error → :error
     query-result = false  → :not_affected
     otherwise             → :active"
  [in-range?    :- boolean?
   query-result :- QueryResult]
  (cond
    (not in-range?)
    (if (true? query-result) :resolved :not_affected)

    (= query-result :error)
    :error

    (not query-result)
    :not_affected

    :else
    :active))

(defn evaluate-advisory!
  "Evaluate a single advisory: run the matching query, resolve the status, and
   update the DB. 2-arity takes a pre-parsed instance version to avoid re-parsing
   in batch.

   Short-circuits entirely (no query, no DB update) when the version is outside
   every affected range and the advisory is already in a terminal state.

   Reactivation: when an acked advisory previously deemed unaffected
   (`:resolved` / `:not_affected`) transitions to `:active` or `:error` — the
   appdb evidence now contradicts the prior ack — the acknowledgement is
   cleared so the next repeat-notification cycle picks it up."
  ([advisory]
   (evaluate-advisory! advisory (version/instance-version)))
  ([advisory instance-version]
   (let [in-range? (version/affected-by-version? instance-version (:affected_versions advisory))
         currently-unaffected (#{:resolved :not_affected} (:match_status advisory))]
     (when (or in-range? (not currently-unaffected))
       (let [match-status (evaluate-advisory in-range? (advisory-query-result advisory))
             reactivated? (and (version/impacting-statuses match-status)
                               currently-unaffected
                               (some? (:acknowledged_at advisory)))]
         (security-advisory/record-advisory-evaluation! (:id advisory)
                                                        (cond-> {:match_status match-status}
                                                          reactivated? (assoc :acknowledged_at nil
                                                                              :acknowledged_by nil))))))))

(defn evaluate-all-advisories!
  "Re-evaluate every advisory, including acknowledged ones — an acked
   advisory may apply again if appdb state changes."
  []
  (let [instance-version (version/instance-version)]
    (->>
     (security-center.db/advisories-reducible)
     (run! (fn [advisory]
             (try
               (evaluate-advisory! advisory instance-version)
               (catch Exception e
                 (log/warnf "Error evaluating advisory %s: %s" (:advisory_id advisory) (ex-message e))
                 (security-advisory/record-advisory-evaluation!
                  (:id advisory)
                  {:match_status (version/effective-match-status-or-stored (assoc advisory :match_status :error)
                                                                           instance-version)}))))))))
