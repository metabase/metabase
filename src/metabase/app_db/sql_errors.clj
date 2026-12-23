(ns metabase.app-db.sql-errors
  "Classification of SQL errors raised by the supported application databases.
  [[error-kind]] names the class of error an exception represents; [[table-not-found?]] is its common special case.
  [[row-rejected?]] tells a bad row apart from a failure of the database itself."
  (:require
   [clojure.string :as str]
   [metabase.util.malli :as mu])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

;; These registries are cumulative shared app-db SQL vocabulary.
;; Keep recognized states and vendor codes even when no current caller uses them.
(def sql-states
  "SQLSTATE codes returned by supported application databases."
  {;; PostgreSQL, missing table.
   :undefined-table                         "42P01"
   ;; MySQL, MariaDB, and H2, missing table.
   :table-or-view-not-found                 "42S02"
   ;; H2, missing table when it can suggest a similar name.
   :table-or-view-not-found-with-candidates "42S03"
   ;; H2, missing table in an empty database.
   :table-or-view-not-found-database-empty  "42S04"
   ;; PostgreSQL and H2, duplicate key.
   :unique-violation                        "23505"
   ;; MySQL and MariaDB, every kind of constraint failure.
   :integrity-constraint-violation          "23000"
   :syntax-error-or-access-rule-violation   "42000"})

(def error-codes
  "Vendor-specific error codes returned by supported application databases."
  ;; MySQL and MariaDB use SQLSTATE 23000 for every integrity-constraint failure, so `ER_DUP_ENTRY` (1062)
  ;; identifies duplicate keys. Check a vendor code only after its SQLSTATE has matched: H2 and MySQL both use small
  ;; integers, so a bare code lookup could classify an H2 error as a MySQL or MariaDB error.
  {:mysql/duplicate-entry 1062
   :mysql/key-not-found   1176})

;; Keep this in step with `impl-table-known-to-not-exist?` in the H2, Postgres, and MySQL drivers.
;; This module cannot depend on the driver module, so the states are listed in both places.
(def ^:private table-not-found-states
  (into #{} (map sql-states) [:undefined-table
                              :table-or-view-not-found
                              :table-or-view-not-found-with-candidates
                              :table-or-view-not-found-database-empty]))

(defn- sql-error-kind [^SQLException e]
  (let [state (.getSQLState e)]
    (cond
      (contains? table-not-found-states state)
      :table-not-found

      (= (sql-states :unique-violation) state)
      :duplicate-key

      ;; Vendor codes are meaningful only after the SQLSTATE has matched.
      (and (= (sql-states :syntax-error-or-access-rule-violation) state)
           (= (error-codes :mysql/key-not-found) (.getErrorCode e)))
      :index-not-found

      (and (= (sql-states :integrity-constraint-violation) state)
           (= (error-codes :mysql/duplicate-entry) (.getErrorCode e)))
      :duplicate-key)))

(defn- exception-chain
  "Every exception reachable from `e`, following causes and JDBC's next-exception links without revisiting cycles."
  [e]
  (loop [pending [e]
         seen    #{}
         found   []]
    (if-let [^Throwable x (first pending)]
      (if (seen x)
        (recur (rest pending) seen found)
        (recur (into (vec (rest pending))
                     (remove nil?)
                     [(.getCause x)
                      (when (instance? SQLException x)
                        (.getNextException ^SQLException x))])
               (conj seen x)
               (conj found x)))
      found)))

(defn error-kind
  "Returns `:table-not-found`, `:index-not-found`, `:duplicate-key`, or nil for an unrecognized error.
  Walks the full cause and JDBC next-exception chains; the first recognized class wins."
  [e]
  (some #(when (instance? SQLException %)
           (sql-error-kind %))
        (exception-chain e)))

(defn table-not-found?
  "Whether `e` was caused by querying a table that does not exist."
  [e]
  (= :table-not-found (error-kind e)))

(defn duplicate-key?
  "Whether `e` was caused by an insert of a row whose unique key another row, such as that of a concurrent insert,
  already holds."
  [e]
  (= :duplicate-key (error-kind e)))

;; The other writer has committed its row when the insert fails, so the second attempt already finds it. The third is
;; for a thunk that inserts rows of more than one key.
(def ^:private duplicate-key-attempts 3)

;; A loop of its own, since it retries only a duplicate-key error, at once: [[metabase.util/auto-retry]] retries an
;; error of any kind, and [[metabase.util.retry/with-retry]] is made for waits between attempts.
(mu/defn call-retrying-duplicate-keys
  "Call `thunk`, which reads the rows there are and inserts the ones missing, and return its value. Calls it again, a
  few times, when an insert fails on a unique key because a concurrent writer inserted the row first. Not for use in a
  transaction, which PostgreSQL ends at the failed insert."
  [thunk :- fn?]
  (loop [attempt 1]
    (let [result (try
                   {:value (thunk)}
                   (catch Exception e
                     (when (or (>= attempt duplicate-key-attempts)
                               (not (duplicate-key? e)))
                       (throw e))))]
      (if result
        (:value result)
        (recur (inc attempt))))))

(defn row-rejected?
  "Whether `e` was caused by the app DB rejecting a row's data: a data exception (SQLSTATE class 22, e.g. a value too
  long for its column) or an integrity-constraint violation (class 23). Other failures, such as a lost connection or
  a pool checkout timeout, are not about any one row. Walks the full cause and JDBC next-exception chains."
  [e]
  (boolean
   (some #(when (instance? SQLException %)
            (when-let [state (.getSQLState ^SQLException %)]
              (or (str/starts-with? state "22")
                  (str/starts-with? state "23"))))
         (exception-chain e))))

(defn program-limit-exceeded?
  "Whether `e` was caused by a value over a fixed limit of the app DB (SQLSTATE class 54), as when PostgreSQL rejects a
  `tsvector` longer than 1 MB. Walks the full cause and JDBC next-exception chains."
  [e]
  (boolean
   (some #(when (instance? SQLException %)
            (some-> (.getSQLState ^SQLException %) (str/starts-with? "54")))
         (exception-chain e))))
