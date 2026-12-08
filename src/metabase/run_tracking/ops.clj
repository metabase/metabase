(ns metabase.run-tracking.ops
  "Data operations for run-tracking heartbeats and orphan reaping."
  (:require
   [metabase.analytics-interface.core :as analytics]
   [metabase.run-tracking.db :as run-tracking.db]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(set! *warn-on-reflection* true)

(defn unit->ms
  "Convert `age` of `unit` (`:second`, `:minute`, or `:hour`) to milliseconds."
  [age unit]
  (* age (case unit
           :second 1000
           :minute 60000
           :hour   3600000)))

(defn detection-latency-ms
  "Milliseconds elapsed past `(reference-ts + timeout-ms)` at `detected-at-ms` (epoch millis).
  Clamped at zero."
  [^OffsetDateTime reference-ts timeout-ms detected-at-ms]
  (max 0 (- detected-at-ms (inst-ms (.toInstant reference-ts)) timeout-ms)))

(defn heartbeat-statement
  "The statement stamping `heartbeat-column = now` on the `active` rows of `model` in `ids`, which the module that owns
  `model` runs. `active` is an `[column value]` pair, e.g. `[:is_active true]`."
  [model active heartbeat-column ids]
  (run-tracking.db/heartbeat-statement model active heartbeat-column ids))

(defn terminal-statement
  "The statement moving the `active` rows of `model` in `ids` into `terminal`, which the module that owns `model` runs."
  [model active ids terminal]
  (run-tracking.db/terminal-statement model active ids terminal))

(defn heartbeat-and-reconcile!
  "Per-node tick for the runs this process owns: call `(heartbeat! ids)`, then `(on-gone id)` for
  each id whose row in the current worktree no longer matches `active` (an `[column value]` pair, e.g.
  `[:is_active true]`), so the runs of other worktrees are left alone.

  `on-gone` runs on the shared heartbeat thread and must not block: a slow callback delays
  heartbeats for every run on this node, leaving them to be reaped as stale."
  [{:keys [model active ids heartbeat! on-gone]}]
  (when-let [ids (seq ids)]
    (heartbeat! ids)
    (run! on-gone (filter (set (run-tracking.db/inactive-ids model active ids)) ids))))

(defn reap-rows!
  "Atomically move the `active` rows of `model` matching any of the `stale` cutoffs into their terminal state with
  `(set-terminal! ids)`, the write function of the module that owns `model`, returning the pre-update rows.
  `SELECT … FOR UPDATE` + `UPDATE` in one transaction, so the returned rows are exactly those transitioned.
  `active` is an `[column value]` pair, e.g. `[:is_active true]`. `stale` is a (non-empty) sequence of
  `{:column :age :unit}` staleness cutoffs, ORed together, e.g. `[{:column :last_heartbeat :age 5 :unit
  :minute}]`."
  [{:keys [model active stale set-terminal!]}]
  (t2/with-transaction [_conn]
    (when-let [rows (not-empty (run-tracking.db/lock-active-stale-rows model active stale))]
      (set-terminal! (mapv :id rows))
      rows)))

(defn reap-orphaned!
  "Like [[reap-rows!]] — reap the `active` rows of `model` matching the `stale` predicate with
  `set-terminal!` — but also emit timeout analytics. Returns the reaped rows.

  `:metrics` (optional) holds the analytics inputs:
  - `:total-metric` (+ `:tags`) — counter incremented by the number of rows reaped.
  - `:latency-metric` (+ `:latency-column`, `:timeout-ms`) — per row, observes how long past
    `(row's :latency-column + :timeout-ms)` the reap was detected (see [[detection-latency-ms]])."
  [{:keys [model active set-terminal! stale]
    {:keys [total-metric latency-metric tags latency-column timeout-ms]} :metrics}]
  (let [detected-at-ms (u/now-epoch-ms)
        reaped         (reap-rows! {:model model :active active :set-terminal! set-terminal! :stale stale})]
    (when (seq reaped)
      (when total-metric
        (analytics/inc! total-metric tags (count reaped)))
      (when latency-metric
        (doseq [row  reaped
                :let [ts (get row latency-column)]
                :when ts]
          (analytics/observe! latency-metric tags
                              (detection-latency-ms ts timeout-ms detected-at-ms)))))
    reaped))
