(ns metabase-enterprise.security-center.api
  "API endpoints for Security Center advisories."
  (:require
   [clojure.set :as set]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.health-check.runner :as runner]
   [metabase-enterprise.security-center.health-check.task :as run-health-checks]
   [metabase-enterprise.security-center.metrics :as metrics]
   [metabase-enterprise.security-center.models.security-advisory :as security-advisory]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase-enterprise.security-center.task.sync-advisories :as sync-advisories]
   [metabase-enterprise.security-center.version :as version]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :as routes.common :refer [+auth]]
   [metabase.notification.models :as models.notification]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent ExecutorService RejectedExecutionException
                         SynchronousQueue ThreadPoolExecutor ThreadPoolExecutor$AbortPolicy
                         TimeUnit)))

(set! *warn-on-reflection* true)

(defn- advisory-response
  "Format a SecurityAdvisory row for API response.
  The response has `:acknowledged_by` only when `:acknowledged_by_user` is hydrated."
  [advisory]
  (-> (select-keys advisory [:advisory_id :title :severity :description :advisory_url :remediation
                             :published_at :match_status :last_evaluated_at
                             :acknowledged_by_user :acknowledged_at :affected_versions :download_jar_urls])
      (update :download_jar_urls sequence)
      (set/rename-keys {:acknowledged_by_user :acknowledged_by})))

(def ^:private AcknowledgedByUser
  "Schema for a hydrated acknowledged_by user map."
  [:map
   [:id          ms/PositiveInt]
   [:common_name ms/NonBlankString]
   [:email       ms/Email]])

(def ^:private AdvisoryResponse
  "Schema for a single advisory in the API response."
  [:map
   [:advisory_id       ::security-center.schema/advisory-id]
   [:title             ms/NonBlankString]
   [:severity          ::security-center.schema/severity]
   [:description       ms/NonBlankString]
   [:advisory_url      [:maybe ms/NonBlankString]]
   [:remediation       ms/NonBlankString]
   [:published_at      ms/TemporalInstant]
   [:match_status      ::security-center.schema/match-status]
   [:last_evaluated_at [:maybe ms/TemporalInstant]]
   ;; admins only: other users may not be allowed to see who acknowledged an advisory
   [:acknowledged_by   {:optional true} [:maybe AcknowledgedByUser]]
   [:acknowledged_at   [:maybe ms/TemporalInstant]]
   [:affected_versions ::security-center.schema/affected-versions]
   [:download_jar_urls ::security-center.schema/download-jar-urls]])

(def ^:private AcknowledgeResponse
  "Schema for the acknowledge endpoint response."
  [:map
   [:advisory_id     ::security-center.schema/advisory-id]
   [:match_status    ::security-center.schema/match-status]
   [:acknowledged_by [:maybe AcknowledgedByUser]]
   [:acknowledged_at [:maybe ms/TemporalInstant]]])

(api.macros/defendpoint :get "/advisories" :- [:map
                                               [:last_checked_at [:maybe ms/TemporalInstant]]
                                               [:last_sync_attempted_at [:maybe ms/TemporalInstant]]
                                               [:last_sync_error [:maybe :string]]
                                               [:advisories [:sequential AdvisoryResponse]]]
  "List all security advisories with match status.
  Requires the Monitoring application permission (superuser only, when `advanced-permissions` is off). Admins also get
  who acknowledged each advisory and the raw error of the last sync. For other users, `acknowledged_by` is absent
  and `last_sync_error` is a fixed message."
  []
  (let [advisories (cond-> (version/assoc-effective-match-statuses (security-center.db/advisories-newest-first))
                     api/*is-superuser?* (t2/hydrate :acknowledged_by_user))
        sync-error (settings/security-center-last-sync-error)]
    {:last_checked_at        (settings/security-center-last-synced-at)
     :last_sync_attempted_at (settings/security-center-last-sync-attempted-at)
     ;; non-admins get a fixed message instead of the raw exception text
     :last_sync_error        (if (and sync-error (not api/*is-superuser?*))
                               (tru "The last check for security advisories failed.")
                               sync-error)
     :advisories             (mapv advisory-response advisories)}))

(defn- acknowledge-response
  "Format a slim response for the acknowledge endpoint."
  [advisory]
  (-> (select-keys advisory [:advisory_id :match_status :acknowledged_by_user :acknowledged_at])
      (set/rename-keys {:acknowledged_by_user :acknowledged_by})))

(api.macros/defendpoint :post "/advisories/:advisory-id/acknowledge" :- AcknowledgeResponse
  "Acknowledge a security advisory. Stops repeat notifications."
  [{:keys [advisory-id]} :- [:map {:closed true} [:advisory-id ms/NonBlankString]]]
  (api/check-superuser)
  (let [advisory (security-center.db/advisory-by-advisory-id advisory-id)]
    (api/check-404 advisory)
    (acknowledge-response (security-advisory/acknowledge! advisory api/*current-user-id*))))

(api.macros/defendpoint :post "/advisories/acknowledge" :- [:sequential AcknowledgeResponse]
  "Acknowledge multiple security advisories. Skips already-acknowledged advisories."
  [_route-params
   _query-params
   {:keys [advisory_ids]} :- [:map {:closed true} [:advisory_ids [:sequential ms/NonBlankString]]]]
  (api/check-superuser)
  (api/check (seq advisory_ids) [400 "advisory_ids must be a non-empty array"])
  (mapv acknowledge-response
        (security-advisory/acknowledge-security-advisories! advisory_ids api/*current-user-id*)))

(defonce ^:private ^ExecutorService sync-executor
  (ThreadPoolExecutor. 1 1 0 TimeUnit/MILLISECONDS
                       (SynchronousQueue.) (ThreadPoolExecutor$AbortPolicy.)))

(api.macros/defendpoint :post "/advisories/sync" :- [:map [:status ms/NonBlankString]]
  "Trigger an async advisory sync + re-evaluation.
   Returns immediately. If a sync is already running, the request is a no-op."
  []
  (api/check-superuser)
  (let [submitted? (try
                     (.submit sync-executor ^Runnable sync-advisories/sync-and-evaluate!)
                     true
                     (catch RejectedExecutionException _e
                       false))]
    {:status (if submitted? "started" "already-in-progress")}))

(api.macros/defendpoint :post "/advisories/test-notification" :- [:map [:success :boolean]]
  "Send a test notification through the given Security Center channels.

   The request body lets callers pass the unsaved notification config from the
   dialog so the test reflects current form state, not the persisted settings.
   Both fields are optional; when omitted, the saved setting is used."
  [_route-params
   _query-params
   body
   :- [:map {:closed true}
       [:email_recipients {:optional true} [:maybe [:sequential ::models.notification/NotificationRecipient]]]
       [:slack_channel    {:optional true} [:maybe :string]]]]
  (api/check-superuser)
  (notification/send-test-notification!
   {:email-recipients (if (contains? body :email_recipients)
                        (:email_recipients body)
                        (settings/security-center-email-recipients))
    :slack-channel    (if (contains? body :slack_channel)
                        (:slack_channel body)
                        (settings/security-center-slack-channel))})
  {:success true})

(def ^:private HealthChecksResponse
  [:map
   [:checks     [:sequential ::security-center.schema/health-check]]
   [:refreshing :boolean]])

(api.macros/defendpoint :get "/health-checks" :- HealthChecksResponse
  "The health checks that apply to this instance, each with its current result, and whether a refresh of the
  background checks is running."
  []
  ;; before the checks: a refresh stores its result before it clears its start time
  (let [refreshing (runner/refreshing?)]
    {:checks     (doto (runner/run-checks) metrics/set-health-check-gauges!)
     :refreshing refreshing}))

(api.macros/defendpoint :post "/health-checks/recheck" :- HealthChecksResponse
  "Start a refresh of every background health check that applies, in the background, and run every health check that
  applies. Nonblocking: the background checks keep their stored result until the refresh ends."
  []
  (api/check-superuser)
  (let [refreshing (run-health-checks/start-recheck!)]
    {:checks     (doto (runner/run-checks) metrics/set-health-check-gauges!)
     :refreshing refreshing}))

(def +check-security-center-enabled
  "Middleware that returns 402 if Security Center is not available on this instance."
  (routes.common/wrap-middleware-for-open-api-spec-generation
   (fn [handler]
     (fn [request respond raise]
       (when-not (premium-features/security-center-enabled?)
         (throw (ex-info (tru "Security Center is not available on this instance.")
                         {:status-code 402
                          :status "error-premium-feature-not-available"
                          :response/keys #{:status}})))
       (handler request respond raise)))))

(def ^:private +check-monitoring
  "Middleware that returns 403 unless the current user has the Monitoring application permission.
  It runs before the enabled check and parameter validation, so other users get 403 rather than 402, 400 or 404."
  (routes.common/wrap-middleware-for-open-api-spec-generation
   (fn [handler]
     (fn [request respond raise]
       (perms/check-has-application-permission :monitoring)
       (handler request respond raise)))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/security-center` routes."
  (api.macros/ns-handler *ns* +check-security-center-enabled +check-monitoring +auth))
