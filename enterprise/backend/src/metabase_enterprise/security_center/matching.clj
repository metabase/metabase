(ns metabase-enterprise.security-center.matching
  "Advisory matching engine. Evaluates HoneySQL queries against the appdb
   and combines with version checks to determine match status."
  (:require
   [honey.sql :as sql]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.models.security-advisory :as security-advisory]
   [metabase-enterprise.security-center.version :as version]
   [metabase.app-db.core :as mdb]
   [metabase.driver.h2 :as h2]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.security-center.schema :as schema]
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
   nil matching_query means 'affects all instances' — returns true."
  [matching-query :- ::schema/matching-query]
  (if (nil? matching-query)
    true
    (if-let [query (select-query-for-dialect matching-query)]
      (try
        (boolean (seq (query-read-only! query)))
        (catch Throwable e
          (log/warnf "Matching query failed: %s" (ex-message e))
          :error))
      (do
        (log/warnf "No matching query for dialect %s or default" (name (mdb/db-type)))
        :error))))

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
       (let [match-status (evaluate-advisory in-range? (execute-matching-query! (:matching_query advisory)))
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
                  {:match_status (if (version/affected-by-version? instance-version (:affected_versions advisory))
                                   :error
                                   :not_affected)}))))))))
