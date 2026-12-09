(ns metabase.sync.analyze.fingerprint-run
  "The state of one run of sync's fingerprint step, for the driver calls that the step can do without, such as the
  catalog statistics of a table. Such a call has a time limit, [[sync.settings/fingerprint-driver-timeout-seconds]].
  When it fails, takes too long, or takes more than a tenth of the limit for a Database, the step goes on, and does not
  make that kind of call for that Database again in the same run.

  A kind of call is a keyword, such as `:catalog`. A run is the extent of a [[do-with-run]]. Outside a run nothing is
  remembered."
  (:require
   [metabase.sync.settings :as sync.settings]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

;; The run binds it once, and the fingerprint step reaches it through several calls that do not pass state.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *turned-off*
  "An atom of the `[kind database-id]` of the calls turned off in this run, or nil outside a run."
  nil)

(defn do-with-run
  "Call `thunk` in a new run of the fingerprint step, or in the current run when one is running."
  [thunk]
  (if *turned-off*
    (thunk)
    (binding [*turned-off* (atom #{})]
      (thunk))))

(defn off?
  "Whether the calls of `kind` for the Database `database-id` are turned off for the rest of this run."
  [kind database-id]
  (boolean (some-> *turned-off* deref (contains? [kind database-id]))))

(mu/defn give-up! :- :nil
  "Log `message`, and turn the calls of `kind` off for the Database of `table`."
  [kind    :- :keyword
   table   :- [:map [:db_id pos-int?]]
   message :- :string]
  (log/warnf (str "%s; sync goes on without it, and does not ask for it for the tables of this database for the rest"
                  " of this run.")
             message)
  (some-> *turned-off* (swap! conj [kind (:db_id table)]))
  nil)

(def ^:private slow-fraction
  "The share of the time limit above which a call that answered in time is still turned off."
  0.1)

(defn- call-in-thread
  "Call `thunk` in another thread with the caller's bindings, and wait for it at most `limit-ms`. Returns what it
  returned, the Throwable it threw, or `::timed-out`, after interrupting its thread."
  [thunk limit-ms]
  (let [call (future (thunk))]
    (try
      (deref call limit-ms ::timed-out)
      (catch java.util.concurrent.ExecutionException e
        (or (ex-cause e) e))
      (finally
        (when-not (realized? call)
          (future-cancel call))))))

(mu/defn call-with-time-limit :- [:maybe [:map {:closed true} [:result :any]]]
  "Call `thunk`, a driver call of `kind` for `table`, in another thread with the caller's bindings, and wait for it at
  most [[sync.settings/fingerprint-driver-timeout-seconds]]. Returns `{:result r}` with what it returned, or nil when it
  threw or took too long. A failure, a timeout and a call that answered in more than a tenth of the limit are logged
  with `description`, such as \"The catalog statistics\", and turn `kind` off for the Database of `table`. An Error and
  an interrupt are thrown."
  [kind        :- :keyword
   table       :- [:map [:db_id pos-int?]]
   description :- :string
   thunk       :- fn?]
  (let [limit-ms   (* 1000 (sync.settings/fingerprint-driver-timeout-seconds))
        timer      (u/start-timer)
        outcome    (call-in-thread thunk limit-ms)
        elapsed-ms (long (u/since-ms timer))
        table-name (sync-util/name-for-logging table)]
    (cond
      (= ::timed-out outcome)
      (give-up! kind table (format "%s of %s took longer than %d s" description table-name (quot limit-ms 1000)))

      (instance? Throwable outcome)
      (do (sync-util/rethrow-fatal outcome)
          ;; at DEBUG only, since a driver's exception data can hold values of the warehouse
          (log/debug outcome description "failed")
          (give-up! kind table (format "%s of %s failed: %s" description table-name
                                       (or (ex-message outcome) (type outcome)))))

      :else
      (do (when (> elapsed-ms (* slow-fraction limit-ms))
            (give-up! kind table (format "%s of %s took %d ms, more than a tenth of the time limit"
                                         description table-name elapsed-ms)))
          {:result outcome}))))
