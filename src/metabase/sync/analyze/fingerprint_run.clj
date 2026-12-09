(ns metabase.sync.analyze.fingerprint-run
  "The state of one run of sync's fingerprint step, for the driver calls that the step can do without, such as the
  catalog statistics of a table or a sample better than its first rows. Such a call has a time limit,
  [[sync.settings/fingerprint-driver-timeout-seconds]]. When it fails or takes too long for a Database, the step goes
  on, and does not make that kind of call for that Database again in the same run.

  A kind of call is a keyword, such as `:catalog`. A run is the extent of a [[do-with-run]]. Outside a run nothing is
  remembered."
  (:require
   [clojure.core.async :as a]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.settings :as sync.settings]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;; The run binds it once, and the fingerprint step reaches it through several calls that do not pass state.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *run*
  "An atom of the state of this run, or nil outside a run: `:off`, the `[kind database-id]` of the calls turned off,
  and `:supports`, whether a driver supports a feature, by `[driver feature database-id]`."
  nil)

(defn do-with-run
  "Call `thunk` in a new run of the fingerprint step, or in the current run when one is running."
  [thunk]
  (if *run*
    (thunk)
    (binding [*run* (atom {:off #{} :supports {}})]
      (thunk))))

(defn off?
  "Whether the calls of `kind` for the Database `database-id` are turned off for the rest of this run."
  [kind database-id]
  (boolean (some-> *run* deref :off (contains? [kind database-id]))))

(mu/defn supports? :- :boolean
  "Whether `driver` supports `feature` for the Database `database-id`, asked once per run for each Database. `database`
  is the Lib metadata of the Database, or nil to read it."
  [driver      :- :keyword
   feature     :- :keyword
   database-id :- pos-int?
   database    :- [:maybe :map]]
  (let [ask #(boolean (driver.u/supports? driver feature (or database (driver.u/lib-database database-id))))
        k   [driver feature database-id]]
    (if-let [run *run*]
      (if-some [supported (get-in @run [:supports k])]
        supported
        (let [supported (ask)]
          (swap! run assoc-in [:supports k] supported)
          supported))
      (ask))))

(mu/defn give-up! :- :nil
  "Log `message`, and turn the calls of `kind` off for the Database of `table`."
  [kind    :- :keyword
   table   :- [:map [:db_id pos-int?]]
   message :- :string]
  (log/warnf (str "%s; sync goes on without it, and does not ask for it for the tables of this database for the rest"
                  " of this run.")
             message)
  (some-> *run* (swap! update :off conj [kind (:db_id table)]))
  nil)

(def ^:private default-slow-fraction
  "The share of the time limit above which a call that answered in time is still turned off, unless the caller says
  otherwise."
  0.1)

(defn- call-in-thread
  "Call `thunk` in another thread with the caller's bindings and a query processor cancel channel, and wait for it at
  most `limit-ms`. Returns what it returned, the Throwable it threw, or `::timed-out`, after putting a value on the
  cancel channel, which cancels a query that `thunk` runs, and interrupting its thread."
  [thunk limit-ms]
  (let [cancel (a/promise-chan)
        call   (future
                 (binding [qp.pipeline/*canceled-chan* cancel]
                   (thunk)))]
    (try
      (deref call limit-ms ::timed-out)
      (catch java.util.concurrent.ExecutionException e
        (or (ex-cause e) e))
      (finally
        (when-not (realized? call)
          (a/put! cancel ::timed-out)
          (future-cancel call))))))

(mr/def ::call-options
  "The options of [[call-with-time-limit]]:
  - `:slow-fraction`, the share of the time limit above which a call that answered in time is still turned off, 0.1
    by default; nil turns no call off for its time alone.
  - `:rethrow?`, a predicate of an Exception that is thrown as it is, instead of turning the call off."
  [:map
   {:closed true}
   [:slow-fraction {:optional true} [:maybe [:double {:min 0.0 :max 1.0}]]]
   [:rethrow?      {:optional true} fn?]])

(mu/defn call-with-time-limit :- [:maybe [:map {:closed true} [:result :any]]]
  "Call `thunk`, a driver call of `kind` for `table`, in another thread with the caller's bindings, and wait for it at
  most [[sync.settings/fingerprint-driver-timeout-seconds]]. Returns `{:result r}` with what it returned, or nil when it
  threw or took too long. A failure, a timeout and a call that answered in more than the `:slow-fraction` of the limit
  are logged with `description`, such as \"The catalog statistics\", and turn `kind` off for the Database of `table`.
  An Error, an interrupt and an Exception that `:rethrow?` accepts are thrown."
  ([kind        :- :keyword
    table       :- [:map [:db_id pos-int?]]
    description :- :string
    thunk       :- fn?]
   (call-with-time-limit kind table description thunk {}))
  ([kind        :- :keyword
    table       :- [:map [:db_id pos-int?]]
    description :- :string
    thunk       :- fn?
    {:keys [rethrow?], :as opts} :- ::call-options]
   (let [slow-fraction (get opts :slow-fraction default-slow-fraction)
         limit-ms      (* 1000 (sync.settings/fingerprint-driver-timeout-seconds))
         timer         (u/start-timer)
         outcome       (call-in-thread thunk limit-ms)
         elapsed-ms    (long (u/since-ms timer))
         table-name    (sync-util/name-for-logging table)]
     (cond
       (= ::timed-out outcome)
       (give-up! kind table (format "%s of %s took longer than %d s" description table-name (quot limit-ms 1000)))

       (instance? Throwable outcome)
       (do (sync-util/rethrow-fatal outcome)
           (when (and rethrow? (rethrow? outcome))
             (throw outcome))
           ;; at DEBUG only, since a driver's exception data can hold values of the warehouse
           (log/debug outcome description "failed")
           (give-up! kind table (format "%s of %s failed: %s" description table-name
                                        (or (ex-message outcome) (type outcome)))))

       :else
       (do (when (and slow-fraction (> elapsed-ms (* slow-fraction limit-ms)))
             (give-up! kind table (format "%s of %s took %d ms, more than %d%% of the time limit"
                                          description table-name elapsed-ms (Math/round (* 100 (double slow-fraction))))))
           {:result outcome})))))
