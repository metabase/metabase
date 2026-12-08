(ns metabase.task-history.models.task-history
  (:require
   ;; installs a capturing LoggerFactory via *logger-factory*; util.log doesn't expose the factory plumbing
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [clojure.tools.logging]
   [clojure.tools.logging.impl]
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.logger.core :as logger]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.task-history.db :as task-history.db]
   [metabase.task-history.models.task-run :as task-run]
   [metabase.task-history.schema :as task-history.schema]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2])
  (:import (clojure.lang PersistentQueue)
           (java.time Clock)))

(set! *warn-on-reflection* true)

;;; ----------------------------------------------- Entity & Lifecycle -----------------------------------------------

(methodical/defmethod t2/table-name :model/TaskHistory [_model] :task_history)

(doto :model/TaskHistory
  (derive :metabase/model)
  (derive :hook/worktree-id))

;;; Permissions to read or write Task. If `advanced-permissions` is enabled it requires superusers or non-admins with
;;; monitoring permissions, Otherwise it requires superusers.
(defn- can-access?
  "Whether the current user may read and write TaskHistory rows: a superuser, or, with advanced permissions, a user with the
  monitoring permission."
  []
  (if (premium-features/enable-advanced-permissions?)
    (contains? (perms/application-permissions-for-user (api/current-user-info)) :monitoring)
    (mi/superuser?)))

(methodical/defmethod t2/batched-hydrate [:model/TaskHistory :can_read]
  "Whether the current user can read each of `rows`, answered once for all of them."
  [_model k rows]
  (mi/vary-meta-each rows k (boolean (can-access?))))

(methodical/defmethod t2/batched-hydrate [:model/TaskHistory :can_write]
  "Whether the current user can write each of `rows`, answered once for all of them."
  [_model k rows]
  (mi/assoc-each rows k (boolean (can-access?))))

(t2/deftransforms :model/TaskHistory
  {:task_details mi/transform-json-eliding
   :logs         mi/transform-json
   :status       mi/transform-keyword})

(def FilterParams
  "Schema for filter for task history."
  [:map {:closed true}
   [:status {:optional true} ::task-history.schema/task-history.status]
   [:task {:optional true} [:string {:min 1}]]])

(def ^:private available-sort-columns
  #{:started_at :ended_at :duration :task :status :db_name :db_engine})

(def SortParams
  "Sorting map schema."
  [:map {:closed true}
   [:sort_column    {:default :started_at} (into [:enum] available-sort-columns)]
   [:sort_direction {:default :desc}       [:enum :asc :desc]]])

(def FilterAndSortParams
  "The query params of `GET /api/task`: [[FilterParams]] and [[SortParams]] together. `:merge` merges the two maps'
  properties, so the result is closed like both of its halves."
  [:merge FilterParams SortParams])

(mu/defn all
  "Return all TaskHistory entries, filtered if `filter` is provided, applying `limit` and `offset` if not nil."
  [limit  :- [:maybe ms/PositiveInt]
   offset :- [:maybe ms/IntGreaterThanOrEqualToZero]
   {:keys [status task sort_column sort_direction]} :- [:maybe FilterAndSortParams]]
  (task-history.db/task-histories status task (or sort_column :started_at) (or sort_direction :desc) limit offset))

(mu/defn total
  "Return count of all, or filtered if `filter` is provided, task history entries."
  [{:keys [status task]} :- [:maybe FilterAndSortParams]]
  (task-history.db/task-history-count status task))

(mu/defn sync-summaries-for-databases :- [:map-of ms/PositiveInt ::task-history.schema/database-sync-summary]
  "The sync state of each of the Databases with `db-ids`, by Database id: when its newest successful TaskHistory row
  named `sync-task` ended, and how many of its rows failed at `failed-since` or later and when the newest of those
  started. A Database with no TaskHistory row has no entry. It does not check the current user: the caller makes sure
  that the user may read task history."
  [db-ids       :- [:sequential ms/PositiveInt]
   sync-task    :- ms/NonBlankString
   failed-since :- ms/TemporalInstant]
  (into {}
        (map (fn [{:keys [db_id last_sync_ended_at failed_count newest_failed_at]}]
               [db_id {:last_sync_ended_at last_sync_ended_at
                       :failed_count       (long failed_count)
                       :newest_failed_at   newest_failed_at}]))
        (task-history.db/database-sync-summaries db-ids sync-task failed-since)))

(def ^:private notification-send-tasks
  "The task names that the send of an alert or a dashboard subscription writes: one `notification-send` row for each
  send, and one `channel-send` row for each message to a channel."
  #{"notification-send" "channel-send"})

(def ^:private entity-type->names-fn
  {:database  task-history.db/database-names-by-id
   :card      task-history.db/card-names-by-id
   :dashboard task-history.db/dashboard-names-by-id})

(defn with-entity-names
  "`rows` with `:entity_type` as a keyword and the `:entity_name` of their TaskRun entity, by `:entity_type` and
  `:entity_id`. The name is nil when the row has no entity or the entity is gone."
  [rows]
  (let [rows  (map #(update % :entity_type keyword) rows)
        names (into {}
                    (for [[entity-type rows] (group-by :entity_type rows)
                          :let  [names-fn (entity-type->names-fn entity-type)]
                          :when names-fn
                          [id entity-name] (names-fn (vec (distinct (keep :entity_id rows))))]
                      [[entity-type id] entity-name]))]
    (map #(assoc % :entity_name (get names [(:entity_type %) (:entity_id %)])) rows)))

(mu/defn notification-sends
  "Up to `limit` `notification-send` and `channel-send` TaskHistory rows that started at `since` or later, newest
  first, optionally narrowed to `status`. Each row also has its `run_id`, and the `run_type`, `entity_type` (a
  keyword), `entity_id` and `entity_name` of its TaskRun. These are nil when it has no run or the entity is gone. It
  does not check the current user: the caller makes sure that the user may read task history."
  [since  :- ms/TemporalInstant
   status :- [:maybe ::task-history.schema/task-history.status]
   limit  :- ms/PositiveInt]
  (->> (task-history.db/task-histories-with-runs notification-send-tasks since status limit)
       with-entity-names
       vec))

(defn unique-tasks
  "Return _vector_ of all unique tasks' names in alphabetical order."
  []
  (vec (task-history.db/distinct-task-names)))

;; TaskHistory can contain an exception for logging purposes, so use the built-in
;; serialization of a `Throwable->map` to make this something that can be JSON encoded.
(json/add-encoder
 Throwable
 (fn [throwable json-generator]
   (json/generate-map (Throwable->map throwable) json-generator)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn delete-task-histories! :- :nil
  "Delete the TaskHistory rows with `ids` in one transaction."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TaskHistory ids {}))

(def ^:private TaskHistoryCallBackInfo
  [:map {:closed true}
   [:status                        ::task-history.schema/task-history.status]
   [:task_details {:optional true} [:maybe :map]]])

(def ^:private TaskHistoryInfo
  "Schema for `info` passed to the `with-task-history` macro."
  [:map {:closed true}
   [:task                             ms/NonBlankString] ; task name, i.e. `send-pulses`. Conventionally lisp-cased
   [:db_id           {:optional true} [:maybe :int]]     ; DB involved, for sync operations or other tasks where this is applicable.
   [:on-success-info {:optional true} [:maybe [:=> [:cat TaskHistoryCallBackInfo :any]
                                               ::task-history.schema/task-history.update]]]
   [:on-fail-info    {:optional true} [:maybe [:=> [:cat TaskHistoryCallBackInfo (ms/InstanceOfClass Throwable)]
                                               ::task-history.schema/task-history.update]]]
   [:task_details    {:optional true} [:maybe ::task-history.schema/task-history.task-details]]]) ; additional map of details to include in the recorded row

(defn- update-task-history!
  "Record the end of the TaskHistory row with `th-id` with `info`, its end time and duration measured by the database."
  [th-id info]
  (task-history.db/end-task-history! th-id info))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^Clock *log-capture-clock*
  "The java.time.Clock used for captured log message `:timestamp` values. Can be overridden for tests."
  (Clock/systemUTC))

(def ^:private log-capture-truncation-threshold 100)

(defn- log-capture-atom []
  (atom {:queue PersistentQueue/EMPTY
         :trunc {:start-timestamp nil, :last-timestamp nil :levels {}}}))

(defn- format-timestamp
  "Format a timestamp from the clock as an ISO instant string."
  [^Clock clock]
  (t/format :iso-instant (t/instant clock)))

(defn- log-capture-entries [{:keys [queue trunc]}]
  (if (nil? (:last-timestamp trunc))
    (vec queue)
    (into [{:level     :info
            :timestamp (:last-timestamp trunc)
            :fqns      "metabase.task-history"
            :msg       (format "[truncated] %d messages" (apply + (vals (:levels trunc))))
            :trunc     trunc}]
          queue)))

(defn- log-capture-entry [fqns level msg ^Throwable e]
  (cond->
   {:level     level
    :timestamp (format-timestamp *log-capture-clock*)
    :fqns      (str fqns)
    :msg       (logger/message-text msg)
    :process_uuid config/local-process-uuid}
    e (assoc :exception (logger/exception-lines e))))

(defn- add-log-capture-entry [{:keys [queue, trunc]} entry]
  (if (< (count queue) log-capture-truncation-threshold)
    {:queue (conj queue entry), :trunc trunc}
    (let [removed                           (peek queue)
          {:keys [start-timestamp, levels]} trunc]
      {:queue (conj (pop queue) entry)
       :trunc {:levels          (update levels (:level removed) (fnil inc 0))
               :start-timestamp (or start-timestamp (:timestamp removed))
               :last-timestamp  (:timestamp removed)}})))

(defn- log-capture-factory [base-factory logs-atom]
  (reify clojure.tools.logging.impl/LoggerFactory
    (name [_] "metabase.task_history")
    (get-logger [_ logger-ns]
      (let [base-logger (clojure.tools.logging.impl/get-logger base-factory logger-ns)]
        (reify clojure.tools.logging.impl/Logger
          (enabled? [_ level] (clojure.tools.logging.impl/enabled? base-logger level))
          (write! [_ level ex msg]
            (case level
              (:fatal :error :warn :info)
              (swap! logs-atom add-log-capture-entry (log-capture-entry logger-ns level msg ex))
              nil)
            (clojure.tools.logging.impl/write! base-logger level ex msg)))))))

(mu/defn do-with-task-history
  "Impl for `with-task-history` macro; see documentation below."
  [info :- TaskHistoryInfo
   f    :- ifn?]
  (let [on-success-info (or (:on-success-info info) (fn [& args] (first args)))
        on-fail-info    (or (:on-fail-info info) (fn [& args] (first args)))
        info            (dissoc info :on-success-info :on-fail-info)
        run-id          (task-run/current-run-id)
        th-id           (task-history.db/insert-task-history!
                         (cond-> (assoc info :status :started)
                           run-id (assoc :run_id run-id)))
        logs-atom       (log-capture-atom)]
    (binding [clojure.tools.logging/*logger-factory*
              (log-capture-factory clojure.tools.logging/*logger-factory* logs-atom)]
      (try
        (u/prog1 (f)
          (update-task-history! th-id (on-success-info {:status       :success
                                                        :task_details (:task_details info)
                                                        :logs         (log-capture-entries @logs-atom)}
                                                       <>)))
        (catch Throwable e
          (update-task-history! th-id
                                (on-fail-info {:task_details {:status        :failed
                                                              :exception     (class e)
                                                              :message       (.getMessage e)
                                                              :stacktrace    (u/filtered-stacktrace e)
                                                              :ex-data       (ex-data e)
                                                              :original-info (:task_details info)}
                                               :logs         (log-capture-entries @logs-atom)
                                               :status       :failed}
                                              e))
          (throw e))))))

(defmacro with-task-history
  "Record a TaskHistory before executing the body, updating TaskHistory accordingly when the body completes.
  `info` should contain at least a name for the task (conventionally lisp-cased) as `:task`;
  see the `TaskHistoryInfo` schema in this namespace for other optional keys.

    (with-task-history {:task \"send-pulses\"
                        :db_id 1
                        :on-success-info (fn [info thunk-result] (assoc-in info [:task-details :thunk-result] thunk-result)})
                        :on-fail-info (fn [info e] (assoc-in info [:task-details :exception-class] (class e)))}
      ...)

  Optionally takes:
    - on-success-info: a function that takes the updated task history and the result of the task,
      returns a map of task history info to update when the task succeeds.
    - on-fail-info: a function that takes the updated task history and the exception thrown by the task,
      returns a map of task history info to update when the task fails."
  {:style/indent 1}
  [info & body]
  `(do-with-task-history ~info (fn [] ~@body)))

(mu/defn mark-task-history-unknown-for-task-runs! :- :int
  "Set the started TaskHistory rows of the TaskRuns with `run-ids` to unknown, returning the number updated."
  [run-ids :- [:set ms/PositiveInt]]
  (task-history.db/mark-started-tasks-unknown! run-ids))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TaskHistory [_model]
  {:skip? true})
