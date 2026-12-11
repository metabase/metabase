(ns metabase.driver.snowflake.spillover
  "Spread queries across several Snowflake warehouses.

  Queries go to the first warehouse in the list that has free capacity, and spill to the next one when it is busy.
  Load comes from `SHOW WAREHOUSES` (which also counts queries from other tools) and from the queries this Metabase
  instance has in flight."
  (:refer-clojure :exclude [get-in])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.performance :refer [get-in]])
  (:import
   (java.sql Connection PreparedStatement SQLException Statement)
   (net.snowflake.client.api.statement SnowflakeStatement)))

(set! *warn-on-reflection* true)

(def ^:private default-threshold
  "Snowflake's default `MAX_CONCURRENCY_LEVEL`."
  8)

(def ^:private load-ttl-ms 5000)

;; "Statement reached its statement or warehouse queuing timeout of N second(s) and was canceled."
;; Not in the Snowflake docs, seen with snowflake-jdbc-thin 4.3.4. SQLSTATE 57014 also covers a user cancel.
(def ^:private queue-timeout-error-code 642)

;; Unquoted Snowflake identifiers only, the driver upcases the primary warehouse as well.
(def ^:private warehouse-name-pattern #"[A-Za-z_][A-Za-z0-9_$]*")

(defn warehouses
  "The warehouses to spread queries across, in priority order: the primary warehouse, then the spillover ones.
  Returns nil when spillover is not configured."
  [{:keys [warehouse spillover-warehouses]}]
  (when-not (str/blank? spillover-warehouses)
    (let [extras (remove str/blank? (map str/trim (str/split spillover-warehouses #",")))]
      (doseq [wh extras]
        (when-not (re-matches warehouse-name-pattern wh)
          (throw (ex-info (tru "Invalid spillover warehouse name: {0}" (pr-str wh)) {:warehouse wh}))))
      (when (str/blank? warehouse)
        (throw (ex-info (tru "Spillover warehouses need a primary warehouse.") {})))
      (into [] (distinct) (map u/upper-case-en (cons warehouse extras))))))

(defn- parse-pos-int
  [x message]
  (let [n (if (string? x) (parse-long (str/trim x)) x)]
    (when-not (pos-int? n)
      (throw (ex-info message {:value x})))
    n))

(defn threshold
  "The number of concurrent queries a warehouse takes before queries spill to the next one."
  [{:keys [spillover-threshold]}]
  (if (nil? spillover-threshold)
    default-threshold
    (parse-pos-int spillover-threshold (tru "Spillover threshold must be a positive integer."))))

(defn queue-timeout
  "The seconds a query waits in the queue of a warehouse before it moves to another one. Returns nil when not set: a
  queued query then stays on its warehouse."
  [{:keys [spillover-queue-timeout]}]
  (when-not (or (nil? spillover-queue-timeout)
                (and (string? spillover-queue-timeout) (str/blank? spillover-queue-timeout)))
    (parse-pos-int spillover-queue-timeout (tru "Spillover queue timeout must be a positive integer."))))

(defn- busy [loads in-flight wh]
  (max (get-in loads [wh :running] 0) (get in-flight wh 0)))

(defn- queued [loads wh]
  (get-in loads [wh :queued] 0))

(defn least-loaded-warehouse
  "Pick the least loaded warehouse, and the first one in `whs` on a tie.

  `loads` is `{warehouse {:running n, :queued n}}` from Snowflake, `in-flight` is `{warehouse n}` from this instance."
  [whs loads in-flight]
  (first (sort-by #(+ (busy loads in-flight %) (queued loads %)) whs)))

(defn pick-warehouse
  "Pick the first warehouse that has no queue and is under `threshold`. When all are busy, pick the least loaded one.
  See [[least-loaded-warehouse]] for `loads` and `in-flight`."
  [whs threshold loads in-flight]
  (let [free? (fn [wh] (and (zero? (queued loads wh)) (< (busy loads in-flight wh) threshold)))]
    (or (first (filter free? whs))
        (least-loaded-warehouse whs loads in-flight))))

(defn fetch-loads
  "Read `{warehouse {:running n, :queued n}}` for every warehouse the current role can see. Throws when one of `whs` is
  not visible. `spec` is a `clojure.java.jdbc` spec."
  [spec whs]
  (let [loads (into {}
                    (map (fn [{:keys [name running queued]}]
                           [name {:running (long running), :queued (long queued)}]))
                    (jdbc/query spec ["SHOW WAREHOUSES"]))]
    (when-let [missing (seq (remove loads whs))]
      (throw (ex-info (tru "The Snowflake role cannot see these warehouses: {0}" (str/join ", " missing))
                      {:warehouses missing})))
    loads))

;; database id -> {:claimed-at ms, :loads {...}}
(defonce ^:private loads-cache (atom {}))

;; [database id, warehouse] -> number of queries in flight
(defonce ^:private in-flight (atom {}))

(defn- current-loads
  "Cached loads for `db-id`. At most one caller per `load-ttl-ms` refreshes them, on its own connection."
  [db-id ^Connection conn whs]
  (let [now       (System/currentTimeMillis)
        [old new] (swap-vals! loads-cache update db-id
                              (fn [{:keys [claimed-at], :as entry}]
                                (if (and claimed-at (< (- now claimed-at) load-ttl-ms))
                                  entry
                                  (assoc entry :claimed-at now))))]
    (if (= (get old db-id) (get new db-id))
      (get-in new [db-id :loads])
      (let [loads (fetch-loads {:connection conn} whs)]
        (swap! loads-cache assoc-in [db-id :loads] loads)
        loads))))

(defn- use-warehouse!
  [^Connection conn wh]
  (with-open [^PreparedStatement stmt (.prepareStatement conn "USE WAREHOUSE identifier(?)")]
    (.setString stmt 1 wh)
    (.execute stmt)))

(defn- pick-and-count!
  "Call `(pick mine)`, where `mine` is `{warehouse n}` in flight for `whs`, and count one more query in flight on the
  warehouse it returns. Both in one swap, so that concurrent queries do not all pick the same warehouse."
  [db-id whs pick]
  (let [picked (volatile! nil)]
    (swap! in-flight
           (fn [counts]
             (let [mine (into {} (map (fn [wh] [wh (get counts [db-id wh] 0)])) whs)
                   wh   (pick mine)]
               (vreset! picked wh)
               (update counts [db-id wh] (fnil inc 0)))))
    @picked))

(defn- release! [db-id wh]
  (swap! in-flight update [db-id wh] dec))

;; Connection in use -> {:db-id, :conn, :whs, :queue-timeout, :tried (atom)}. The last warehouse in `:tried`
;; is the one the connection uses. A Statement returns the pooled Connection that made it, so it finds its entry here.
(defonce ^:private checkouts (atom {}))

(defn do-with-warehouse
  "Call `(f conn)` with `conn` switched to the warehouse picked for this query. Calls `(f conn)` as is when `details`
  has no spillover warehouses."
  [db-id details ^Connection conn f]
  (if-let [whs (warehouses details)]
    (let [limit (threshold details)
          loads (current-loads db-id conn whs)
          tried (atom [(pick-and-count! db-id whs #(pick-warehouse whs limit loads %))])]
      (try
        (use-warehouse! conn (peek @tried))
        (swap! checkouts assoc conn {:db-id         db-id
                                     :conn          conn
                                     :whs           whs
                                     :queue-timeout (queue-timeout details)
                                     :tried         tried})
        (f conn)
        (finally
          (swap! checkouts dissoc conn)
          (release! db-id (peek @tried)))))
    (f conn)))

(defn- set-queue-timeout!
  "Set the queue timeout for `stmt` only. The session keeps its own value. 0 means no timeout."
  [^Statement stmt seconds]
  (.setParameter ^SnowflakeStatement (.unwrap stmt SnowflakeStatement)
                 "STATEMENT_QUEUED_TIMEOUT_IN_SECONDS" (int seconds)))

(defn- move-to-least-loaded-warehouse!
  [{:keys [db-id conn tried]} untried]
  ;; Not `pick-warehouse`: a warehouse under the threshold can still queue big queries.
  (let [loads (current-loads db-id conn untried)
        from  (peek @tried)
        to    (pick-and-count! db-id untried #(least-loaded-warehouse untried loads %))]
    (release! db-id from)
    (swap! tried conj to)
    (log/infof "Snowflake query timed out in the queue of warehouse %s, moving it to %s" from to)
    (use-warehouse! conn to)))

(defn execute-with-queue-retry
  "Call `(execute!)`, which must execute `stmt`. When its connection has a queue timeout and Snowflake cancels the
  statement because it stayed in the queue for that long, move the connection to the least loaded untried warehouse
  and call `(execute!)` again. The canceled statement can have run in part before it queued, so `(execute!)` must be
  safe to run again.

  The attempt on the last untried warehouse has no queue timeout, so that a query does not fail when all are busy."
  [^Statement stmt execute!]
  (if-let [{:keys [whs tried], timeout :queue-timeout, :as checkout}
           (let [checkout (get @checkouts (.getConnection stmt))]
             (when (:queue-timeout checkout)
               checkout))]
    (loop []
      (let [untried (into [] (remove (set @tried)) whs)
            result  (try
                      (set-queue-timeout! stmt (if (seq untried) timeout 0))
                      (execute!)
                      (catch SQLException e
                        (if (and (seq untried) (= (.getErrorCode e) queue-timeout-error-code))
                          ::retry
                          (throw e))))]
        (if (= result ::retry)
          (do (move-to-least-loaded-warehouse! checkout untried)
              (recur))
          result)))
    (execute!)))
