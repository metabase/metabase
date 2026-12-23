(ns metabase.premium-features.token-check
  "Code relating to the premium features token check, and related logic.

  WARNING: Token check data, particularly the user count, is used for billing, so errors here have the potential to be
  high consequence. Be extra careful when editing this code!

  TODO -- We should move the settings in this namespace into [[metabase.premium-features.settings]]."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clj-http.client :as http]
   [clojure.string :as str]
   [diehard.circuit-breaker :as dh.cb]
   [diehard.core :as dh]
   [environ.core :refer [env]]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as app-db]
   [metabase.config.core :as config]
   [metabase.events.hierarchy :as events.hierarchy]
   [metabase.events.impl :as events.impl]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.internal-stats.core :as internal-stats]
   [metabase.premium-features.db :as premium-features.db]
   [metabase.premium-features.defenterprise :refer [defenterprise]]
   [metabase.premium-features.models.premium-features-cache :as premium-features-cache]
   [metabase.premium-features.settings :as premium-features.settings]
   [metabase.settings.core :as setting]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.retry :as retry]
   [metabase.util.string :as u.str]
   [toucan2.connection :as t2.conn])
  (:import
   (dev.failsafe CircuitBreakerOpenException FailsafeException TimeoutExceededException)
   (java.util.concurrent Executors RejectedExecutionException ScheduledExecutorService TimeUnit)))

(set! *warn-on-reflection* true)

(def RemoteCheckedToken
  "Schema for a valid premium token. Must be 64 lower-case hex characters."
  #"^(mb_dev_[0-9a-f]{57}|[0-9a-f]{64})$")

(def ^:private AirgapToken
  "Similar to RemoteCheckedToken, but starts with 'airgap_'."
  #"airgap_.+")

(def ^String token-check-url
  "Base URL to use for token checks. Hardcoded by default but for development purposes you can use a local server.
  Specify the env var `METASTORE_DEV_SERVER_URL`. If no server is defined, it uses the staging token check url."
  (let [dev-server-url          (some-> (env :metastore-dev-server-url) (str/replace #"/$" ""))
        prod-token-check-url    "https://token-check.metabase.com"
        staging-token-check-url "https://token-check.staging.metabase.com"]
    ;; only enable changing the token check url during dev because we don't want people switching it out in production!
    ;; additionally, we want to be able to run e2e tests against a staging server.
    (if config/is-prod?
      prod-token-check-url
      (or dev-server-url staging-token-check-url))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                TOKEN VALIDATION                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; let's prevent the DB from getting slammed with calls to get the active user count, we only really need one in flight
;; at a time.
(let [f    (fn []
             {:post [(integer? %)]}
             (log/debug (u/colorize :yellow "GETTING ACTIVE USER COUNT!"))
             (assert (app-db/db-is-set-up?) "Metabase DB is not yet set up")
             ;; force this to use a new Connection, it seems to be getting called in situations where the Connection
             ;; is from a different thread and is invalid by the time we get to use it
             (let [result (binding [t2.conn/*current-connectable* nil]
                            (premium-features.db/active-personal-user-count))]
               (log/debug (u/colorize :green "=>") result)
               result))
      lock (Object.)]
  (defn- locking-active-user-count
    "Returns a count of users on the system"
    []
    (locking lock
      (f))))

(defn -active-users-count
  "Getter for the [[metabase.premium-features.settings/active-users-count]] Setting."
  []
  (if-not (app-db/db-is-set-up?)
    0
    (locking-active-user-count)))

(defenterprise embedding-settings
  "Boolean values that report on the state of different embedding configurations."
  metabase-enterprise.internal-stats.core
  [_embedded-dashboard-count _embedded-question-count]
  {:enabled-embedding-static      false
   :enabled-embedding-interactive false
   :enabled-embedding-sdk         false
   :enabled-embedding-simple      false
   :enabled-embedding-sidecar     false
   :use-tenants                   false})

(defn- yesterday []
  (-> (t/offset-date-time (t/zone-offset "+00"))
      (t/minus (t/days 1))
      t/local-date
      str))

(defn- today []
  (-> (t/offset-date-time (t/zone-offset "+00"))
      t/local-date
      str))

(defenterprise transform-stats
  "Stats for Transforms"
  metabase-enterprise.transforms.core
  []
  {:transform-basic-runs                   0
   :transform-advanced-runs                0
   :transform-usage-date         (yesterday)
   :transform-rolling-basic-runs           0
   :transform-rolling-advanced-runs        0
   :transform-rolling-usage-date (today)})

(defenterprise transform-metered-as
  "Return the meter bucket a new transform run of the given source-type counts toward,
   based on the instance's current premium features. Returns nil when the run is not metered
   (including all OSS runs, since premium features are never present there)."
  metabase-enterprise.transforms.core
  [_source-type]
  nil)

(defn metering-stats
  "Collect metering statistics for billing purposes, across every remote sync worktree. Used by both token check and
  metering task."
  []
  ;; NOTE: beware, if you use `defenterprise` here which uses any other `:feature` other than `:none`, it will
  ;; recursively trigger token check and will die
  (app-db/with-all-worktrees-scope
    (let [users                     (premium-features.settings/active-users-count)
          ext-users                 (internal-stats/external-users-count)
          embedding-dashboard-count (internal-stats/embedding-dashboard-count)
          embedding-question-count  (internal-stats/embedding-question-count)
          stats                     (merge (internal-stats/query-execution-last-utc-day)
                                           (embedding-settings embedding-dashboard-count embedding-question-count)
                                           (internal-stats/metabot-stats)
                                           (internal-stats/data-app-stats)
                                           (transform-stats)
                                           {:users                     users
                                            :embedding-dashboard-count embedding-dashboard-count
                                            :embedding-question-count  embedding-question-count
                                            :external-users            ext-users
                                            :internal-users            (- users ext-users)
                                            :domains                   (internal-stats/email-domain-count)
                                            :tenant-users              (internal-stats/tenant-users-count)
                                            :tenants                   (internal-stats/tenants-with-active-users-count)})]
      (log/info "Reporting Metabase stats:" stats)
      stats)))

(defn- token-status-url [token base-url]
  (when (seq token)
    (format "%s/api/%s/v2/status" base-url token)))

(def ^:private Meters
  "The `:meters` of a token status response, keyed by the meter names the license server defines, each meter's fields
  also being the license server's."
  [:map {:closed false, :description "license-server meters"}])

(def ^:private StoreUser
  "A store user of a token status response, whose keys are the license server's."
  [:map {:closed false, :description "license-server store user"}
   [:email :string]])

(def ^:private Quota
  "A quota of a token status response, whose keys are the license server's."
  [:map {:closed false, :description "license-server quota"}
   [:hosting-feature {:optional true} :string]
   [:soft-limit      {:optional true} number?]
   [:usage           {:optional true} number?]])

(def TokenStatus
  "Schema for a response from the token status API, whose keys are the license server's."
  [:map {:closed false, :description "license-server token status"}
   [:valid                          :boolean]
   [:status                         [:string {:min 1}]]
   [:error-details {:optional true} [:maybe [:string {:min 1}]]]
   [:canonical?    {:optional true} [:maybe :boolean]]
   [:features      {:optional true} [:sequential [:string {:min 1}]]]
   [:plan-alias    {:optional true} :string]
   [:trial         {:optional true} :boolean]
   [:valid-thru    {:optional true} [:string {:min 1}]]
   [:max-users     {:optional true} pos-int?]
   [:company       {:optional true} [:string {:min 1}]]
   [:store-users   {:optional true} [:maybe [:sequential StoreUser]]]
   [:meters        {:optional true} Meters]
   [:quotas        {:optional true} [:sequential Quota]]])

(def ^:private MinimalTokenStatus
  "The least a decoded token-status body must carry before we treat it as the store's answer and cache it.

  This is deliberately not [[TokenStatus]]: we want to be relatively loose with this schema so that we don't
  risk marking responses as invalid even if they're usable."
  [:map {:closed false}
   [:valid                     :boolean]
   [:status                    [:string {:min 1}]]
   [:features {:optional true} [:maybe [:sequential :string]]]])

(defn- http-fetch
  [base-url token site-uuid]
  (some-> (token-status-url token base-url)
          (http/get {:query-params {:site-uuid site-uuid
                                    :mb-version (:tag config/mb-version-info)}
                     :throw-exceptions false
                     ;; socket is data transfer, connection is handshake and create connection timeout
                     :socket-timeout     5000     ;; in milliseconds
                     :connection-timeout 2000})))     ;; in milliseconds

(defn- canonical
  "Mark a decoded token status as canonical: an authoritative answer from the store, one we may cache and hold
  on to, including a 4xx that definitively rejects the token (expired, does not exist). Anything transient
  (network error, 5xx, missing or unparseable body) must throw instead so cached state is left alone."
  [decoded]
  (assoc decoded :canonical? true))

(defn- parse-status-body
  "Decode a token-status response body, returning the status map, or nil when the body is missing,
  unparseable (e.g. a proxy's HTML error page), or does not satisfy [[MinimalTokenStatus]]."
  [body]
  (let [decoded (try
                  (some-> body json/decode+kw)
                  (catch Exception _e nil))]
    (when (mr/validate MinimalTokenStatus decoded)
      decoded)))

(defn- fetch-token-and-parse-body
  [token base-url site-uuid]
  (log/infof "Checking with the MetaStore to see whether token '%s' is valid..." (u.str/mask token))
  (let [{:keys [body status] :as resp} (http-fetch base-url token site-uuid)]
    (if (or (http/success? resp) (<= 400 status 499))
      (let [decoded (or (some-> (parse-status-body body) canonical)
                        (throw (ex-info "Token validation provided no response." {:status status})))]
        (when (http/success? resp)
          (analytics/inc! :metabase-token-check/attempt {:status :success}))
        decoded)
      (throw (ex-info "An unknown error occurred when validating token." {:status status
                                                                          :body   body})))))

(defn- metering-url
  [token base-url]
  (format "%s/api/%s/v2/metering" base-url token))

(defn send-metering-events!
  "Send metering events for billing purposes"
  []
  (when-let [token (premium-features.settings/premium-embedding-token)]
    (when (mr/validate [:re RemoteCheckedToken] token)
      (tracing/with-span :tasks "metering.send-events" {}
        (let [site-uuid (premium-features.settings/site-uuid-for-premium-features-token-checks)]
          (try
            (http/post (metering-url token token-check-url)
                       {:body (json/encode (merge (metering-stats)
                                                  {:site-uuid site-uuid
                                                   :mb-version (:tag config/mb-version-info)}))
                        :content-type :json
                        :throw-exceptions false})
            (catch Throwable e
              (log/errorf "Error sending metering events: %s" (ex-message e)))))))))

;;;;;;;;;;;;;;;;;;;; Airgap Tokens ;;;;;;;;;;;;;;;;;;;;

(declare decode-airgap-token)

(mu/defn max-users-allowed :- [:maybe pos-int?]
  "Returns the max users value from an airgapped key, or nil indicating there is no limit."
  []
  (when-let [token (premium-features.settings/premium-embedding-token)]
    (when (str/starts-with? token "airgap_")
      (let [max-users (:max-users (decode-airgap-token token))]
        (when (pos? max-users) max-users)))))

(defn- active-user-count []
  (premium-features.db/active-personal-user-count))

(defn assert-valid-airgap-user-count!
  "Asserts that, in an airgap context, the current user count does not exceed the allowed maximum.
   Throws if the limit is exceeded. Called when setting the token."
  []
  (when-let [max-users (max-users-allowed)]
    (let [current-users (active-user-count)]
      (when (> current-users max-users)
        (throw (Exception.
                (trs "You have reached the maximum number of users ({0}) for your plan. Please upgrade to add more users."
                     max-users)))))))

(defn assert-airgap-allows-user-creation!
  "Asserts that creating a new personal user would not exceed the airgap user limit.
   Throws if adding another user would overflow the limit. Called in user pre-insert."
  []
  (when-let [max-users (max-users-allowed)]
    (when (>= (active-user-count) max-users)
      (throw (Exception.
              (trs "Adding another user would exceed the maximum number of users ({0}) for your plan. Please upgrade to add more users."
                   max-users))))))

(mu/defn- decode-token* :- TokenStatus
  "Decode a token. If you get a positive response about the token, even if it is not valid, return that. Errors will
  be caught further up with appropriate fall backs, retry strategies, and grace periods for features."
  [token :- :string]
  ;; NB that we fetch any settings from this thread, not inside on of the futures in the inner fetch calls.  We
  ;; will have taken a lock to call through to here, and could create a deadlock with the future's thread.  See
  ;; https://github.com/metabase/metabase/pull/38029/
  (cond (mr/validate [:re RemoteCheckedToken] token)
        (let [site-uuid (premium-features.settings/site-uuid-for-premium-features-token-checks)]
          (fetch-token-and-parse-body token token-check-url site-uuid))

        (mr/validate [:re AirgapToken] token)
        (do
          (log/infof "Checking airgapped token '%s'..." (u.str/mask token))
          (canonical (decode-airgap-token token)))

        :else
        (do
          (log/error (u/format-color 'red "Invalid token format!"))
          (canonical
           {:valid         false
            :status        "invalid"
            :error-details (trs "Token should be a valid 64 hexadecimal character token or an airgap token.")}))))

(defn- hash-token
  "SHA-256 hex hash of a token string. Used as cache table key so the raw token never appears in plaintext."
  ^String [^String token]
  (codecs/bytes->hex (buddy-hash/sha256 (.getBytes token "UTF-8"))))

(defn- canonicalize-for-hash
  "Prepare a token status map for deterministic hashing. Sorts map keys (via sorted-map)
   and sorts sequential values that may arrive in arbitrary order from the MetaStore."
  [m]
  (cond
    (map? m)        (into (sorted-map) (update-vals m canonicalize-for-hash))
    (sequential? m) (->> (map canonicalize-for-hash m)
                         (sort-by json/encode))
    :else           m))

(defn- hash-token-status
  "SHA-256 hex hash of a canonicalized, JSON-encoded token status map."
  ^String [result]
  (-> result canonicalize-for-hash json/encode (.getBytes "UTF-8") buddy-hash/sha256 codecs/bytes->hex))

(defn- extract-locks
  "Project a `:meters` map to `{meter-keyword -> boolean}` of `:is-locked` values.
   Meters without an `:is-locked` field are dropped."
  [meters]
  (into {} (keep (fn [[k v]] (when-some [locked (:is-locked v)] [k locked]))) meters))

(defn- update-locked-meters!
  "Mirror the `:is-locked` flag for each meter in `result` to the local `:locked-meters`
   setting, when `:meters` is present in a successful token-check response. Best-effort:
   failures are logged but never propagated to the refresh path."
  [result]
  (when (contains? result :meters)
    (try
      (premium-features.settings/locked-meters! (extract-locks (:meters result)))
      (catch Throwable t
        (log/warnf "Failed to mirror :locked-meters from token-check response: %s" (ex-message t))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                   REFRESHER                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private grace-period
  "How long a status is honored after it was fetched."
  (t/hours 36))

(def ^:private retry-policy
  {:max-retries             2
   :initial-interval-millis 1000
   :multiplier              2.0
   :jitter-factor           0.1
   :max-interval-millis     10000})

(defn- make-breaker
  []
  (dh.cb/circuit-breaker {:failure-threshold 3
                          :delay-ms          (u/seconds->ms 30)
                          :on-open           (fn [_] (log/info "Engaging circuit breaker in token check"))
                          :on-close          (fn [_] (log/info "Token Check restored"))}))

(defn initial-state
  "A fresh token check state, which is an atom holding this map before any refresh:

    {:entry                 {:token-hash, :status, :status-hash, :fetched-at} or nil
     :last-failure          {:token-hash, :message} of the latest failed refresh, or nil
     :in-flight             {token-hash promise-of-{:status ...}-or-{:error ...}}
     :refresh-requested?    whether the next [[tick!]] should refresh
     :ticked-for-token-hash the hash of the last token [[tick-for-new-token!]] ticked for, or nil
     :e2e-validated-tokens  {token-hash {:status ..., :fetched-at ...}} cache used only in e2e mode
     :breaker               the circuit breaker guarding the store}

  Bind [[state-handle]] to a fresh one to run code against a token check of its own.
  The component holds the atom, which never changes, so an operation that reads the atom once keeps working on that
  state even if the component is rebound or its root replaced midway."
  []
  (atom {:entry                 nil
         :last-failure          nil
         :in-flight             {}
         :refresh-requested?    false
         :ticked-for-token-hash nil
         :e2e-validated-tokens  {}
         :breaker               (make-breaker)}))

(def ^:private state-component
  (system/mutable-component-handle ::state initial-state))

(defn state-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the token check's state."
  []
  state-component)

(defn- state-box
  "The atom holding the token check's state, as this thread sees it."
  []
  @state-component)

(defn- state
  "The token check's state as this thread sees it."
  []
  @(state-box))

(defn- swap-state!
  "Apply `f` and `args` to the token check state in `box`, and return `[old new]`."
  [box f & args]
  (apply swap-vals! box f args))

;; The executor running [[tick!]]; started by [[start-refresher!]] and stopped with the global system.
(def ^:private refresher-component
  (system/mutable-component-handle ::refresher (constantly nil)))

(def ^:private fetch-timeout-ms
  "Caps a fetch, retries included. A blocked socket read is not interrupted: it ends at the HTTP client's own timeouts."
  (u/seconds->ms 10))

(defn- fetch-status
  [box token & {:keys [retry?] :or {retry? true}}]
  (try
    (dh/with-circuit-breaker (:breaker @box)
      (dh/with-timeout {:timeout-ms fetch-timeout-ms
                        :interrupt? true}
        (if retry?
          (retry/with-retry (assoc retry-policy
                                   :on-retry (fn [_ e] (log/infof "Retrying token check after: %s" (ex-message e))))
            (decode-token* token))
          (decode-token* token))))
    (catch CircuitBreakerOpenException _e
      (throw (ex-info (tru "Token validation is currently unavailable.") {})))
    (catch TimeoutExceededException _e
      (throw (ex-info (tru "Token validation timed out.") {})))
    ;; Failsafe wraps checked exceptions, such as a `ConnectException`
    (catch FailsafeException e
      (throw (or (ex-cause e) e)))))

(mu/defn- e2e-token-cache-enabled? :- :boolean
  []
  (boolean config/is-e2e?))

(mu/defn- e2e-cached-status :- [:maybe TokenStatus]
  [box :- (ms/InstanceOfClass clojure.lang.IDeref)
   token :- :string]
  (when (and (e2e-token-cache-enabled?)
             (mr/validate [:re RemoteCheckedToken] token))
    (when-let [{:keys [status fetched-at]} (get-in @box [:e2e-validated-tokens (hash-token token)])]
      (when (and (:valid status)
                 (t/before? (t/instant) (t/plus fetched-at grace-period)))
        status))))

(defn- install!
  [box token status]
  ;; the token may have been replaced while its status was being fetched
  (when (= token (premium-features.settings/premium-embedding-token))
    (let [token-hash  (hash-token token)
          status-hash (hash-token-status status)
          fetched-at  (t/instant)]
      (swap-state! box (fn [s]
                         (cond-> (assoc s
                                        :entry        {:token-hash  token-hash
                                                       :status      status
                                                       :status-hash status-hash
                                                       :fetched-at  fetched-at}
                                        :last-failure nil)
                           (and (e2e-token-cache-enabled?)
                                (:valid status)
                                (mr/validate [:re RemoteCheckedToken] token))
                           (assoc-in [:e2e-validated-tokens token-hash]
                                     {:status     status
                                      :fetched-at fetched-at}))))
      (try
        (premium-features-cache/save-token-status-cache! token-hash status-hash)
        (catch Throwable e
          (log/warnf "Failed to record the token status hash: %s" (ex-message e))))
      (update-locked-meters! status)))
  status)

(defn- refresh!
  [fetch-opts]
  (when-let [token (premium-features.settings/premium-embedding-token)]
    ;; the state is read once, so the fetch, the install and the cleanup all work on the state this refresh began on
    (let [box        (state-box)
          token-hash (hash-token token)
          mine       (promise)
          [before]   (swap-state! box update :in-flight
                                  (fn [m] (cond-> m (not (contains? m token-hash)) (assoc token-hash mine))))
          shared     (get-in before [:in-flight token-hash])]
      (when-not shared
        (try
          (deliver mine {:status (install! box token (fetch-status box token fetch-opts))})
          (log/info "Refreshed the premium features token status.")
          (catch Throwable e
            (log/errorf "Error refreshing the premium features token status: %s" (ex-message e))
            (analytics/inc! :metabase-token-check/attempt {:status :failure})
            (swap-state! box assoc :last-failure {:token-hash token-hash :message (ex-message e)})
            (deliver mine {:error e}))
          (finally
            (swap-state! box update :in-flight dissoc token-hash))))
      (let [{:keys [status error]} @(or shared mine)]
        (if error
          (throw error)
          status)))))

(defn refresh-now!
  "Fetch the status of the configured token and hold it. Concurrent callers share one fetch. Returns the fresh status,
  nil when no token is configured, or throws when the fetch fails, in which case the held status is left as it was."
  []
  (refresh! {}))

(defn refresh-at-startup!
  "Make one attempt, without retries, to fetch and hold the status of the configured token. A failure is left for
  [[tick!]] to retry, not thrown."
  []
  (try
    (refresh! {:retry? false})
    nil
    (catch Throwable _e
      nil)))

(defn clear-cache!
  "Refresh the token status now; see [[refresh-now!]]. A failure is logged, not thrown, and the held status stands."
  []
  (try
    (refresh-now!)
    nil
    (catch Throwable _e
      nil)))

(defonce ^:private refresh-interval
  ;; jittered per instance so a fleet started together does not fetch together
  (t/minus (t/hours 12) (t/seconds (rand-int 3600))))

(defn request-refresh!
  "Have the next [[tick!]] refresh the token status, for a caller that should not wait for the fetch itself."
  []
  (swap-state! (state-box) assoc :refresh-requested? true)
  nil)

(defn- shared-status-differs?
  "Whether the shared hash row for the held status is missing or records a different status, as it does once another
  instance has refreshed."
  [{:keys [token-hash status-hash]}]
  (not= (:token_status_hash (premium-features.db/token-status-cache token-hash)) status-hash))

(defn- refresh-reason
  [token requested?]
  (let [{:keys [token-hash fetched-at] :as held} (:entry (state))]
    (cond
      (not= token-hash (hash-token token))
      "no status is held"

      requested?
      "a refresh was requested"

      (t/before? (t/plus fetched-at refresh-interval) (t/instant))
      "the held status is due for its periodic refresh"

      (shared-status-differs? held)
      "the shared hash row is missing or records a different status")))

(defn tick!
  "Refresh the token status if one is due. Never throws, so a scheduler keeps calling it. A requested refresh that
  fails stays requested."
  []
  (let [box                                (state-box)
        [{requested? :refresh-requested?}] (swap-state! box assoc :refresh-requested? false)]
    (try
      (when-let [token (premium-features.settings/premium-embedding-token)]
        (when-let [reason (refresh-reason token requested?)]
          (log/infof "Refreshing the premium features token status: %s." reason)
          (refresh-now!)))
      nil
      (catch Throwable e
        (when requested?
          (swap-state! box assoc :refresh-requested? true))
        (log/errorf "Premium features token tick failed: %s" (ex-message e))
        nil))))

(defn clear-local-cache!
  "Refresh the token status now if no status is held for the configured token, or if the shared hash row is missing
  or records a different status than the one held; otherwise do nothing. Before [[start-refresher!]], only request the refresh,
  since initialization makes its own. A failure is logged, not thrown."
  []
  (try
    (when-let [token (premium-features.settings/premium-embedding-token)]
      (let [held (:entry (state))]
        (when (or (not= (:token-hash held) (hash-token token))
                  (shared-status-differs? held))
          (if @refresher-component
            (clear-cache!)
            (request-refresh!)))))
    nil
    (catch Throwable e
      (log/errorf "Error checking whether the premium features token status is current: %s" (ex-message e))
      nil)))

(def ^:private tick-interval-ms (u/minutes->ms 1))

(defn- safe-tick!
  []
  (try
    (tick!)
    ;; `scheduleWithFixedDelay` stops rescheduling a task that throws
    (catch Throwable t
      (log/errorf "Unexpected error in the premium features token tick; ticking continues: %s" (ex-message t)))))

(defn start-refresher!
  "Start a daemon thread that calls [[tick!]] every `interval-ms`, a minute by default. Returns `true` if this call
  started it, `false` if one was already running."
  ([]
   (start-refresher! tick-interval-ms))
  ([interval-ms]
   (second
    (system/start!
     refresher-component
     (fn []
       (doto (Executors/newSingleThreadScheduledExecutor (u/thread-factory "premium-features-token-refresher"))
         (.scheduleWithFixedDelay ^Runnable safe-tick! (long interval-ms) (long interval-ms) TimeUnit/MILLISECONDS)))
     (fn [^ScheduledExecutorService exec]
       (.shutdownNow exec)
       (when-not (.awaitTermination exec 5 TimeUnit/SECONDS)
         (log/warn "The premium features token refresher did not stop within 5s.")))))))

(defn stop-refresher!
  "Stop the thread started by [[start-refresher!]]. Halting the global system stops it too."
  []
  (system/stop! refresher-component)
  nil)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                     READER                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- tick-for-new-token!
  "Have the refresher thread tick now for a token configured since the last refresh, as when another instance stored
  it, instead of serving no features until the next scheduled tick. Does not wait for the tick. A token whose refresh
  has already failed is left to the scheduled ticks."
  [token-hash]
  ;; `:ticked-for-token-hash` gives each new token one early tick
  (when-let [^ScheduledExecutorService exec @refresher-component]
    (let [box                                          (state-box)
          {:keys [last-failure ticked-for-token-hash]} @box]
      ;; checked before the swap too, so the reads that follow a tick do not each write the state
      (when (and (not= token-hash (:token-hash last-failure))
                 (not= token-hash ticked-for-token-hash))
        (let [[previous] (swap-state! box assoc :ticked-for-token-hash token-hash)]
          (when (not= token-hash (:ticked-for-token-hash previous))
            (try
              ;; under the requester's token state and nothing else it has bound, such as its user or an app DB, so a
              ;; tick asked for under a bound state fills that state from the root app DB, with the refresher's own
              ;; permissions
              #_{:clj-kondo/ignore [:discouraged-var]}
              (.execute exec ^Runnable (fn [] (mc/with-bindings* {state-component box} safe-tick!)))
              (catch RejectedExecutionException _e
                nil))))))))

(defn- current-status
  []
  (when-let [token (premium-features.settings/premium-embedding-token)]
    (let [{:keys [token-hash status fetched-at]} (:entry (state))
          configured-hash (hash-token token)]
      (if (not= token-hash configured-hash)
        (do (tick-for-new-token! configured-hash)
            nil)
        (when (t/before? (t/instant) (t/plus fetched-at grace-period))
          status)))))

(defn unvalidated-status
  "The status reported for a token whose status could not be validated, with `error-details` saying why."
  ([]
   (unvalidated-status (tru "No current token status is held. A refresh may be in progress or failing.")))
  ([error-details]
   {:valid         false
    :canonical?    false
    :status        (tru "Unable to validate token")
    :error-details error-details}))

(defn- validated-status
  "The store's status for `token`, a candidate for the premium token. Throws unless the token is valid."
  [token]
  (when (mr/validate [:re AirgapToken] token)
    (assert-valid-airgap-user-count!))
  (when-not (or (mr/validate [:re RemoteCheckedToken] token)
                (mr/validate [:re AirgapToken] token))
    (throw (ex-info (tru "Token format is invalid.")
                    {:status-code   400
                     :error-details "Token should be 64 hexadecimal characters."
                     :response/keys #{:error-details}})))
  (let [status (or (e2e-cached-status (state-box) token)
                   (try
                     (fetch-status (state-box) token)
                     (catch Throwable e
                       (throw (ex-info (tru "Unable to validate token")
                                       {:error-details (ex-message e)
                                        :status-code   503
                                        :response/keys #{:error-details}}
                                       e)))))]
    (when-not (:valid status)
      (throw (ex-info (:status status)
                      {:error-details (:error-details status)
                       :status-code   400
                       :response/keys #{:error-details}})))
    (log/info "Token is valid.")
    status))

(events.hierarchy/derive! ::premium-token-update :metabase/event)
(events.hierarchy/derive! :event/premium-token-update ::premium-token-update)

(defn -set-premium-embedding-token!
  "Setter for the [[metabase.premium-features.settings/token-status]] setting."
  [new-value]
  (try
    ;; validate the new value if we're not unsetting it
    (let [status (when (seq new-value)
                   (validated-status new-value))]
      (setting/set-value-of-type! :string :premium-embedding-token new-value)
      (when status
        (install! (state-box) new-value status)))
    (events.impl/publish-event! :event/premium-token-update {})
    (catch Throwable e
      (log/errorf "Error setting premium features token: %s" (ex-message e))
      ;; merge in error-details if present
      (throw (ex-info (.getMessage e) (merge
                                       {:message (.getMessage e), :status-code 400}
                                       (ex-data e)))))))

(mu/defn sync-restored-token! :- :nil
  "Reconcile in-memory token status with the token stored in a restored test snapshot so the first request after
  restore sees valid features immediately without repeating remote validation when cached in e2e mode."
  []
  (when-let [token (premium-features.settings/premium-embedding-token)]
    (let [box        (state-box)
          token-hash (hash-token token)
          {:keys [fetched-at] :as held} (:entry @box)]
      (when-not (and (= (:token-hash held) token-hash)
                     fetched-at
                     (t/before? (t/instant) (t/plus fetched-at grace-period)))
        (if-let [cached (e2e-cached-status box token)]
          (install! box token cached)
          (refresh-now!)))))
  nil)

(defn -airgap-enabled
  "Getter for [[metabase.premium-features.settings/airgap-enabled]]"
  []
  (mr/validate AirgapToken (premium-features.settings/premium-embedding-token)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(mu/defn ^:dynamic *token-features* :- [:set ms/NonBlankString]
  "Get the features associated with the system's premium features token."
  []
  (try
    ;; an invalid token (e.g. expired) confers no features, even if the token-status response still
    ;; lists them (EMB-2341)
    (let [{:keys [valid features]} (current-status)]
      (if valid
        (set features)
        #{}))
    (catch Throwable e
      (log/errorf "Error reading premium features: %s" (ex-message e))
      #{})))

(defn -token-status
  "Getter for the [[metabase.premium-features.settings/token-status]] setting."
  []
  (when-let [token (premium-features.settings/premium-embedding-token)]
    (or (current-status)
        (let [{:keys [token-hash message]} (:last-failure (state))]
          (if (and message (= token-hash (hash-token token)))
            (unvalidated-status message)
            (unvalidated-status))))))

(mu/defn plan-alias :- [:maybe :string]
  "Returns a string representing the instance's current plan, if included in the last token status request."
  []
  (:plan-alias (current-status)))

(mu/defn quotas :- [:maybe [:sequential [:map]]]
  "Returns a vector of maps for each quota of the subscription."
  []
  (clear-cache!)
  (:quotas (current-status)))

(mu/defn meters :- [:maybe :map]
  "Returns a map of current metered usage for the subscription."
  []
  (clear-cache!)
  (:meters (current-status)))

(defn has-any-features?
  "True if we have a valid premium features token with ANY features."
  []
  (boolean (seq (*token-features*))))

(defn has-feature?
  "Does this instance's premium token have `feature`?

    (has-feature? :sandboxes)          ; -> true
    (has-feature? :toucan-management)  ; -> false"
  [feature]
  (contains? (*token-features*) (name feature)))

(defn canonically-has-feature?
  "Returns `true` if the token definitively has `feature`, `false` if it definitively does not, or `nil` if the token
  status is indeterminate (e.g., network failure, timeout). Returns `false` (not `nil`) when no token is configured."
  [feature]
  (if (premium-features.settings/premium-embedding-token)
    (when-let [{:keys [valid features]} (current-status)]
      (boolean (and valid (contains? (set features) (name feature)))))
    false))

(defn ee-feature-error
  "Returns an error that can be used to throw when an enterprise feature check fails."
  [feature-name]
  (ex-info (tru "{0} is a paid feature not currently available to your instance. Please upgrade to use it. Learn more at metabase.com/upgrade/"
                feature-name)
           {:status-code 402 :status "error-premium-feature-not-available" :response/keys #{:status}}))

(mu/defn assert-has-feature
  "Check if an token with `feature` is present. If not, throw an error with a message using `feature-name`.
  `feature-name` should be a localized string unless used in a CLI context.
  (assert-has-feature :sandboxes (tru \"Sandboxing\"))
  => throws an error with a message using \"Sandboxing\" as the feature name."
  [feature-flag :- keyword?
   feature-name :- [:or string? mu/localized-string-schema]]
  (when-not (has-feature? feature-flag)
    (throw (ee-feature-error feature-name))))

(mu/defn assert-has-any-features
  "Check if has at least one of feature in `features`. Throw an error if none of the features are available."
  [feature-flag :- [:sequential keyword?]
   feature-name :- [:or string? mu/localized-string-schema]]
  (when-not (some has-feature? feature-flag)
    (throw (ee-feature-error feature-name))))

(defn log-enabled?
  "Returns true when we should record audit data into the audit log."
  []
  (or (premium-features.settings/is-hosted?) (has-feature? :audit-app)))

(defn query-transforms-enabled?
  "Whether query (native/MBQL) transforms are available on this instance. Available on any non-hosted
  instance (OSS intentionally gets query transforms without a license), or on hosted instances with the
  `:transforms-basic` feature. Also requires the :transforms-enabled setting to be true."
  []
  (and (setting/get :transforms-enabled)
       (or (not (premium-features.settings/is-hosted?))
           (has-feature? :transforms-basic))))

(defn python-transforms-enabled?
  "Whether Python transforms are available on this instance. EE only; requires both `:transforms-basic`
  and `:transforms-python`. Also requires the :transforms-enabled setting to be true."
  []
  (and (setting/get :transforms-enabled)
       (has-feature? :transforms-basic)
       (has-feature? :transforms-python)))

(defn any-transforms-enabled?
  "Whether any kind of transform is available on this instance."
  []
  (or (query-transforms-enabled?) (python-transforms-enabled?)))

(defenterprise decode-airgap-token
  "In OSS, this returns an empty map."
  metabase-enterprise.premium-features.airgap
  [_]
  {})
