(ns metabase-enterprise.security-center.health-check.runner
  "Runs the Security Center health checks: the run of one check into the `HealthCheck` the API returns, and the refresh
  of the background checks, see [[refresh-and-run-checks]]."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-check.checks :as checks]
   [metabase-enterprise.security-center.health-check.util :as health-check.util]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.config.core :as config]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn status-of :- ::security-center.schema/health-check-status
  "The status of a check from its items: any item fails → fail; else any item unknown → unknown; else pass."
  [items :- [:sequential ::security-center.schema/health-check-item]]
  (let [statuses (into #{} (map :status) items)]
    (cond
      (statuses :fail)    :fail
      (statuses :unknown) :unknown
      :else               :pass)))

(mu/defn applicable? :- :boolean
  "Whether `entry` is returned at all. A throw counts as applicable, so an error shows up as an unknown check instead
  of hiding the check."
  [{:keys [id], applies? :applicable?} :- ::checks/entry]
  (try
    (boolean (applies?))
    (catch Exception e
      (log/errorf e "Health check %s could not tell whether it applies" (name id))
      true)))

(mu/defn- run-items :- ::health-check.util/items
  "The items of `entry`'s `:run`. A throw, an empty result and an item outside the schema each become one unknown
  item with a message, so a broken check reports itself and leaves the other checks alone."
  [{:keys [id run]} :- ::checks/entry]
  (try
    (mu/validate-throw ::health-check.util/items (vec (run)))
    (catch Exception e
      (log/errorf e "Health check %s failed" (name id))
      ;; a generic text: an exception message may hold anything, and the log has it
      [(health-check.util/item :unknown (tru "Couldn''t run this check. Check the server logs for the underlying error."))])))

(mu/defn run-check :- ::security-center.schema/health-check
  "Runs `entry` and returns the `HealthCheck` the API serves: the texts in the current user's locale, the items of this
  run, and the status that [[status-of]] derives from them. `checked_at` is when the items were computed: for a
  background check, the time of its last stored refresh."
  [{:keys [id severity title description remediation docs-page docs-anchor requires-restart?] :as entry} :- ::checks/entry]
  (let [items (run-items entry)]
    {:id               id
     :severity         severity
     :title            (str title)
     :description      (str description)
     :remediation      (str remediation)
     :docs             (cond-> {:page docs-page}
                         docs-anchor (assoc :anchor docs-anchor))
     :requires_restart requires-restart?
     :status           (status-of items)
     :checked_at       (or (when (:refresh entry) (health-check.util/stored-checked-at id))
                           (t/offset-date-time))
     :items            items}))

(mu/defn run-checks :- [:sequential ::security-center.schema/health-check]
  "Runs every registered check that applies, in id order."
  []
  (into []
        (comp (filter applicable?)
              (map run-check))
        (checks/all-checks)))

(defn- background-checks
  "Every registered background check that applies."
  []
  (filter #(and (:refresh %) (applicable? %)) (checks/all-checks)))

(def ^:private refresh-timeout-ms
  "How long one `:refresh` may run."
  60000)

(mu/defn- refresh-check!
  "Runs the `:refresh` of `entry` and stores what it returns. A throw or a timeout keeps the result stored before."
  [{:keys [id refresh]} :- ::checks/entry]
  (try
    (health-check.util/store-result! id (u/with-timeout refresh-timeout-ms (refresh)))
    (catch Exception e
      (log/errorf e "Health check %s could not refresh" (name id)))))

(defn last-refreshed-at
  "When the newest stored refresh of a background check ran, or nil while no refresh has stored a result."
  []
  (some->> (checks/all-checks)
           (filter :refresh)
           (keep (comp health-check.util/stored-checked-at :id))
           seq
           (apply t/max)))

(def ^:private refresh-lock
  ::refresh-lock)

(defn- refresh-lock-held-elsewhere?
  ;; the exception that the lock throws when it times out names the lock; an exception from inside the refresh that
  ;; names another lock must propagate
  [e]
  (boolean (some #{(str (namespace refresh-lock) "/" (name refresh-lock))}
                 (:lock-names (ex-data e)))))

(defn- refreshed-within?
  [duration]
  (when-let [at (last-refreshed-at)]
    (t/after? at (t/minus (t/offset-date-time) duration))))

(def ^:private refresh-stale-after
  "How long after its start a refresh that never cleared its start time stops counting as running, as when its process
  died. Longer than [[refresh-timeout-ms]]."
  (t/minutes 2))

(defn refreshing?
  "Whether a refresh of the background checks is running on any node."
  []
  ;; another node may have stored the start time after this process cached the setting
  (binding [config/*disable-setting-cache* true]
    (boolean (some-> (settings/security-center-health-check-refresh-started-at)
                     t/offset-date-time
                     (t/after? (t/minus (t/offset-date-time) refresh-stale-after))))))

(mu/defn refresh-and-run-checks :- [:sequential ::security-center.schema/health-check]
  "Refreshes every background check that applies, then runs every check that applies, as [[run-checks]] does. Blocks
  until every refresh is done, at most [[refresh-timeout-ms]] each.

  One refresh runs at a time in the cluster. When one is already running, this call does not refresh and does not
  wait: it runs the checks on the results stored before. With `:skip-if-refreshed-within`, a duration, it does not
  refresh either when a stored result is newer than that."
  ([]
   (refresh-and-run-checks {}))
  ([{:keys [skip-if-refreshed-within]} :- [:map [:skip-if-refreshed-within {:optional true} (ms/InstanceOfClass java.time.Duration)]]]
   (try
     ;; detached: the refresh can take a minute, and its writes commit as they go rather than in the lock's transaction,
     ;; which stays open on a connection of its own until the refresh ends
     (cluster-lock/with-detached-cluster-lock {:lock refresh-lock, :timeout-seconds 1, :retry-config {:max-retries 0}}
       (if (and skip-if-refreshed-within (refreshed-within? skip-if-refreshed-within))
         (log/info "Health checks refreshed recently; using the stored results")
         (do
           (settings/security-center-health-check-refresh-started-at! (t/offset-date-time))
           (try
             ;; one after the other: there is one background check so far
             (run! refresh-check! (background-checks))
             (finally
               (settings/security-center-health-check-refresh-started-at! nil))))))
     (catch Throwable e
       (if (refresh-lock-held-elsewhere? e)
         (log/info "Another process is refreshing the health checks; using the stored results")
         (throw e))))
   (run-checks)))

(defn background-checks?
  "Whether any background check applies, so that a refresh has something to do."
  []
  (boolean (seq (background-checks))))

(defn background-check-without-result?
  "Whether a background check that applies has no stored result yet."
  []
  (boolean (some #(nil? (health-check.util/stored-checked-at (:id %))) (background-checks))))
