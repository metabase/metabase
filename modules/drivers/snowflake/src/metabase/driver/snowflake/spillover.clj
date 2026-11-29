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
   [metabase.util.performance :refer [get-in]])
  (:import
   (java.sql Connection PreparedStatement)))

(set! *warn-on-reflection* true)

(def ^:private default-threshold
  "Snowflake's default `MAX_CONCURRENCY_LEVEL`."
  8)

(def ^:private load-ttl-ms 5000)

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

(defn threshold
  "The number of concurrent queries a warehouse takes before queries spill to the next one."
  [{:keys [spillover-threshold]}]
  (let [n (cond
            (nil? spillover-threshold)    default-threshold
            (string? spillover-threshold) (parse-long spillover-threshold)
            :else                         spillover-threshold)]
    (when-not (pos-int? n)
      (throw (ex-info (tru "Spillover threshold must be a positive integer.") {:spillover-threshold spillover-threshold})))
    n))

(defn pick-warehouse
  "Pick the first warehouse that has no queue and is under `threshold`. When all are busy, pick the least loaded one.

  `loads` is `{warehouse {:running n, :queued n}}` from Snowflake, `in-flight` is `{warehouse n}` from this instance."
  [whs threshold loads in-flight]
  (let [busy   (fn [wh] (max (get-in loads [wh :running] 0) (get in-flight wh 0)))
        queued (fn [wh] (get-in loads [wh :queued] 0))
        free?  (fn [wh] (and (zero? (queued wh)) (< (busy wh) threshold)))]
    (or (first (filter free? whs))
        (first (sort-by #(+ (busy %) (queued %)) whs)))))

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

(defn do-with-warehouse
  "Call `(f conn)` with `conn` switched to the warehouse picked for this query. Calls `(f conn)` as is when `details`
  has no spillover warehouses."
  [db-id details ^Connection conn f]
  (if-let [whs (warehouses details)]
    (let [limit    (threshold details)
          loads    (current-loads db-id conn whs)
          ;; pick and count in one swap, so that concurrent queries do not all pick the same warehouse
          picked   (volatile! nil)
          _        (swap! in-flight
                          (fn [counts]
                            (let [mine (into {} (map (fn [wh] [wh (get counts [db-id wh] 0)])) whs)
                                  wh   (pick-warehouse whs limit loads mine)]
                              (vreset! picked wh)
                              (update counts [db-id wh] (fnil inc 0)))))
          wh       @picked]
      (try
        (use-warehouse! conn wh)
        (f conn)
        (finally
          (swap! in-flight update [db-id wh] dec))))
    (f conn)))
