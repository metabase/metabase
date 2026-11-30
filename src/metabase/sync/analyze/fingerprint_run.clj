(ns metabase.sync.analyze.fingerprint-run
  "The state of one run of sync's fingerprint step, for the driver calls that the step can do without, such as the
  catalog statistics of a table. Such a call has a time limit, [[sync.settings/fingerprint-driver-timeout-seconds]].
  When it fails or takes too long for a Database, the step goes on without it, and does not make that kind of call for
  that Database again in the same run.

  A kind of call is a keyword, such as `:catalog`. A run is what [[do-with-run]] binds: the database-level fingerprint
  and refingerprint passes, and the re-sync of tables that become visible. Outside a run nothing is remembered."
  (:require
   [metabase.sync.settings :as sync.settings]
   [metabase.sync.util :as sync-util]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

;; The run binds it once, and the fingerprint step reaches it through several calls that do not pass state.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *turned-off*
  "An atom of the `[kind database-id]` of the calls turned off in this run, or nil outside a run."
  nil)

(defn do-with-run
  "Run `thunk` as one run of the fingerprint step, unless one is running already."
  [thunk]
  (if *turned-off*
    (thunk)
    (binding [*turned-off* (atom #{})]
      (thunk))))

(defn off?
  "Whether the calls of `kind` for the Database `database-id` are turned off for the rest of this run."
  [kind database-id]
  (boolean (some-> *turned-off* deref (contains? [kind database-id]))))

(defn give-up!
  "Log `message`, formatted with `args`, and turn the calls of `kind` off for the Database of `table` for the rest of
  this run. Returns nil."
  [kind table message & args]
  (log/warnf "%s; sync goes on without it, and does not ask for it for the tables of this database for the rest of this run."
             (apply format message args))
  (some-> *turned-off* (swap! conj [kind (:db_id table)]))
  nil)

(defn call-with-time-limit
  "Call `thunk`, a driver call of `kind` for `table`, in another thread with the caller's bindings, and wait for it at
  most [[sync.settings/fingerprint-driver-timeout-seconds]]. Returns `{:result r}` with what it returned, or nil when it
  threw or took too long: then [[give-up!]] logs it with `description`, such as \"The catalog statistics\", and turns
  `kind` off for the Database of `table`.

  An Error, an interrupt and a transient failure, such as a warehouse that cannot be reached, are thrown, so that they
  fail the step and the next sync tries again. `:on-cancel`, when given, is called when the thread is canceled, for
  example to cancel a query through the query processor's cancel channel."
  [kind table description thunk & {:keys [on-cancel]}]
  (let [limit-ms (* 1000 (sync.settings/fingerprint-driver-timeout-seconds))
        call     (future (thunk))
        outcome  (try
                   (deref call limit-ms ::timed-out)
                   (catch java.util.concurrent.ExecutionException e
                     (or (ex-cause e) e))
                   (finally
                     (when-not (realized? call)
                       (when on-cancel (on-cancel))
                       (future-cancel call))))]
    (cond
      (= ::timed-out outcome)
      (give-up! kind table "%s of %s took longer than %d s" description (sync-util/name-for-logging table)
                (quot limit-ms 1000))

      (instance? Throwable outcome)
      (do (sync-util/rethrow-fatal outcome)
          (when (sync-util/transient-exception? outcome)
            (throw outcome))
          (log/warnf outcome "%s failed" description)
          (give-up! kind table "%s of %s failed" description (sync-util/name-for-logging table)))

      :else
      {:result outcome})))
