(ns metabase-enterprise.security-center.health-checks
  "The Security Center health checks: the registry of checks, and the run of one check into the `HealthCheck` the API
  returns.

  A check is one entry in the registry, with the texts as deferred translations and two zero-argument functions,
  `:applicable?` and `:run`. A background check also has `:refresh`, see [[refresh-and-run-checks]]. The registry is
  read through [[all-checks]], [[check-by-id]] and [[check-ids]] only, so the way it is stored can change without
  touching its callers."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.notification-channels :as notification-channels]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.config.core :as config]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.session.core :as session]
   [metabase.settings.core :as setting]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::entry
  "One check as registered: the texts and the docs link that the API returns, and the functions that compute the check.

  - `:applicable?` says whether the API returns the check at all.
  - `:run` computes the items, and must return quickly. It reads only settings, the config and the app DB. It never
    opens a connection to a connected database and never calls the network.
  - `:refresh`, on a background check only, does the slow work that `:run` must not do, such as connecting to
    databases. It returns a JSON value that [[refresh-and-run-checks]] stores, and `:run` reads that value back with
    [[stored-result]]."
  [:map {:closed true}
   [:id                ::security-center.schema/health-check-id]
   [:severity          ::security-center.schema/severity]
   [:title             ms/LocalizedString]
   [:description       ms/LocalizedString]
   [:remediation       ms/LocalizedString]
   [:docs-page         ms/NonBlankString]
   [:docs-anchor       {:optional true} ms/NonBlankString]
   [:requires-restart? :boolean]
   [:applicable?       fn?]
   [:run               fn?]
   [:refresh           {:optional true} fn?]])

(mr/def ::items
  "What `:run` returns: at least one item, so a check always reports something."
  [:sequential {:min 1} ::security-center.schema/health-check-item])

(mr/def ::registry
  [:map-of ::security-center.schema/health-check-id ::entry])

(mu/defn- validated-registry :- ::registry
  "Returns `registry` once every key is its entry's `:id`. With the schema on the argument, a wrong entry fails when
  the namespace loads, not when the first request arrives."
  [registry :- ::registry]
  (doseq [[id entry] registry
          :when (not= id (:id entry))]
    (throw (ex-info (format "Health check %s is registered under %s" (:id entry) id)
                    {:key id, :id (:id entry)})))
  registry)

;;; Items

(defn- item
  [status message]
  {:status status, :message (str message)})

(defn- pass-or-fail
  [ok? pass-message fail-message]
  (if ok?
    (item :pass pass-message)
    (item :fail fail-message)))

;;; Background checks

(defn- stored
  [id]
  ;; another node may have stored a result after this process cached the setting
  (binding [config/*disable-setting-cache* true]
    (get (settings/security-center-health-check-results) id)))

(mu/defn stored-result :- [:maybe :map]
  "What the last refresh of the background check `id` returned, read back from JSON: a keyword that the refresh stored
  as a value comes back as a string."
  [id :- ::security-center.schema/health-check-id]
  (:result (stored id)))

(defn stored-checked-at
  "When the last stored refresh of the background check `id` ran, or nil before the first one."
  [id]
  (some-> (stored id) :checked_at t/offset-date-time))

(defn- store-result!
  [id result]
  ;; Read, then write the whole map: two refreshes of different checks that store at the same moment can lose one
  ;; key. Acceptable while there is one background check; the next refresh stores it again.
  (settings/security-center-health-check-results!
   (assoc (settings/security-center-health-check-results) id {:result     result
                                                              :checked_at (t/offset-date-time)})))

;;; The checks

(def ^:private encryption-secret-key
  {:id                :encryption-secret-key
   :severity          :high
   :title             (deferred-tru "Database connection details should be encrypted")
   :description       (deferred-tru "Without MB_ENCRYPTION_SECRET_KEY, connection details are stored in plain text in the app DB.")
   :remediation       (deferred-tru "Set MB_ENCRYPTION_SECRET_KEY and restart Metabase.")
   :docs-page         "databases/encrypting-details-at-rest"
   :requires-restart? true
   :applicable?       (constantly true)
   :run               (fn []
                        [(pass-or-fail (encryption/default-encryption-enabled?)
                                       (tru "MB_ENCRYPTION_SECRET_KEY is set")
                                       (tru "MB_ENCRYPTION_SECRET_KEY is not set"))])})

(def ^:private session-secret-key
  {:id                :session-secret-key
   :severity          :high
   :title             (deferred-tru "Session secret key should be set")
   :description       (deferred-tru "Without MB_SESSION_SECRET_KEY, sessions are signed with a generated key.")
   :remediation       (deferred-tru "Set MB_SESSION_SECRET_KEY and restart Metabase.")
   :docs-page         "configuring-metabase/environment-variables"
   :docs-anchor       "mb_session_secret_key"
   :requires-restart? true
   :applicable?       (constantly true)
   :run               (fn []
                        ;; [[config/config-str]] returns nil for a blank value. The value itself never reaches an item.
                        [(pass-or-fail (some? (config/config-str :mb-session-secret-key))
                                       (tru "MB_SESSION_SECRET_KEY is set")
                                       (tru "MB_SESSION_SECRET_KEY is not set"))])})

(def ^:private legacy-startup-encryption
  {:id                :legacy-startup-encryption
   :severity          :medium
   :title             (deferred-tru "Legacy startup encryption should be turned off")
   :description       (deferred-tru "Legacy startup encryption keeps an older, weaker way to decrypt settings at startup.")
   :remediation       (deferred-tru "Set MB_DISABLE_LEGACY_STARTUP_ENCRYPTION to true and restart Metabase.")
   :docs-page         "configuring-metabase/environment-variables"
   :docs-anchor       "mb_disable_legacy_startup_encryption"
   :requires-restart? true
   :applicable?       (constantly true)
   :run               (fn []
                        [(pass-or-fail (true? (config/config-bool :mb-disable-legacy-startup-encryption))
                                       (tru "MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is true")
                                       (tru "MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is not true"))])})

(def ^:private https-site-url
  {:id                :https-site-url
   :severity          :high
   :title             (deferred-tru "Site URL should use HTTPS")
   :description       (deferred-tru "Links in emails and embeds use the site URL.")
   :remediation       (deferred-tru "Set a Site URL that starts with https:.")
   :docs-page         "configuring-metabase/environment-variables"
   :docs-anchor       "mb_site_url"
   :requires-restart? false
   :applicable?       (constantly true)
   :run               (fn []
                        (let [site-url (system/site-url)]
                          [(cond
                             (nil? site-url)                      (item :fail (tru "Site URL is not set"))
                             (str/starts-with? site-url "https:") (item :pass (tru "Site URL starts with https:"))
                             :else                                (item :fail (tru "Site URL does not start with https:")))]))})

(def ^:private https-redirect
  {:id                :https-redirect
   :severity          :medium
   :title             (deferred-tru "All requests should be redirected to HTTPS")
   :description       (deferred-tru "Without the redirect, people can open Metabase over plain HTTP.")
   :remediation       (deferred-tru "Turn on Redirect to HTTPS in Admin settings.")
   :docs-page         "configuring-metabase/environment-variables"
   :docs-anchor       "mb_redirect_all_requests_to_https"
   :requires-restart? false
   :applicable?       (constantly true)
   :run               (fn []
                        [(pass-or-fail (setting/get :redirect-all-requests-to-https)
                                       (tru "Redirect to HTTPS is on")
                                       (tru "Redirect to HTTPS is off"))])})

(def ^:private sso-login
  {:id                :sso-login
   :severity          :medium
   :title             (deferred-tru "People should sign in with SSO")
   :description       (deferred-tru "SSO lets your identity provider enforce MFA.")
   :remediation       (deferred-tru "Turn on SAML, OIDC or JWT.")
   :docs-page         "people-and-groups/start"
   :docs-anchor       "sso-for-metabase-pro-and-enterprise-plans"
   :requires-restart? false
   :applicable?       (constantly true)
   :run               (fn []
                        ;; Each of these settings has a `:feature`, so it reads as off on a token without it, and each
                        ;; reads as off until its provider is configured.
                        (or (not-empty
                             (cond-> []
                               (setting/get :saml-enabled)               (conj (item :pass (tru "SAML is on")))
                               (setting/get :oidc-enabled)               (conj (item :pass (tru "OIDC is on")))
                               (setting/get :jwt-enabled-and-configured) (conj (item :pass (tru "JWT is on")))))
                            [(item :fail (tru "None of SAML, OIDC or JWT is on"))]))})

(def ^:private scim-provisioning
  {:id                :scim-provisioning
   :severity          :low
   :title             (deferred-tru "Users should be provisioned with SCIM")
   :description       (deferred-tru "Without SCIM, people who leave your identity provider keep their Metabase accounts.")
   :remediation       (deferred-tru "Turn on SCIM user provisioning in Admin settings.")
   :docs-page         "people-and-groups/user-provisioning"
   :requires-restart? false
   :applicable?       premium-features/enable-scim?
   :run               (fn []
                        [(pass-or-fail (setting/get :scim-enabled)
                                       (tru "SCIM is on")
                                       (tru "SCIM is off"))])})

(def ^:private mfa-required
  {:id                :mfa-required
   :severity          :medium
   :title             (deferred-tru "Two-factor authentication should be required")
   :description       (deferred-tru "A stolen password alone is enough to sign in.")
   :remediation       (deferred-tru "Require 2FA for password and LDAP login.")
   :docs-page         "people-and-groups/two-factor-authentication"
   :requires-restart? false
   ;; Metabase 2FA covers password and LDAP login only, so the check is hidden when both are off.
   :applicable?       (fn []
                        (and (premium-features/enable-multi-factor-auth?)
                             (boolean (or (setting/get :enable-password-login)
                                          (setting/get :ldap-enabled)))))
   :run               (fn []
                        [(pass-or-fail (session/mfa-required?)
                                       (tru "2FA is required")
                                       (tru "2FA is not required"))])})

(def ^:private all-users-permissions
  {:id                :all-users-permissions
   :severity          :medium
   :title             (deferred-tru "All Users should have limited permissions")
   :description       (deferred-tru "Everyone who signs in gets the permissions of All Users.")
   :remediation       (deferred-tru "Remove Curate on Our analytics and query access to every database from All Users.")
   :docs-page         "permissions/introduction"
   :docs-anchor       "key-points-regarding-permissions"
   :requires-restart? false
   :applicable?       (constantly true)
   :run               (fn []
                        (let [{group-id :id, group-name :name} (perms/all-users-group)
                              root-permission (get-in (perms/graph nil #{:root} #{group-id}) [:groups group-id :root])
                              databases       (security-center.db/group-queryable-databases group-id)]
                          (into [(assoc (pass-or-fail (not= :write root-permission)
                                                      (tru "All Users can''t curate Our analytics")
                                                      (tru "All Users can curate Our analytics"))
                                        :entity_type :collection
                                        :entity_id   "root"
                                        :entity_name (tru "Our analytics"))]
                                (if (empty? databases)
                                  [(assoc (item :pass (tru "All Users can''t query any database"))
                                          :entity_type :group
                                          :entity_id   group-id
                                          :entity_name group-name)]
                                  (for [{db-id :id, db-name :name} databases]
                                    (assoc (item :fail (tru "All Users can query {0}" db-name))
                                           :entity_type :database
                                           :entity_id   db-id
                                           :entity_name db-name))))))})

(mr/def ::major-version-support
  "One entry of the version feed's `major_version_support`, as far as the supported-version check reads it. Open, so a
  new feed key does not break the check."
  [:map {:closed false, ::mr/deliberately-open true}
   [:major :int]
   [:eol   :string]])

(defn- supported-version-items
  []
  (let [major   (config/current-major-version)
        support (:major_version_support (setting/get :version-info))]
    (cond
      (not (setting/get :check-for-updates))
      [(item :unknown (tru "Turn on Check for updates so Metabase can see when your version reaches end of life"))]

      ;; the upgrade check writes the timestamp before each fetch, and empties the version info when the fetch fails
      (nil? (setting/get :version-info-last-checked))
      [(item :unknown (tru "Version info hasn''t been fetched yet"))]

      (not (mr/validate [:sequential {:min 1} ::major-version-support] support))
      [(item :unknown (tru (str "Couldn''t fetch version info from static.metabase.com. Allow outbound HTTPS to it from the Metabase "
                                "server, or point MB_VERSION_INFO_EE_URL to a mirror. The Metabase log has the error")))]

      (nil? major)
      [(item :unknown (tru "Can''t tell the version of this build"))]

      :else
      (let [majors (map :major support)
            eol    (->> support
                        (filter #(= major (:major %)))
                        (map :eol)
                        sort
                        last)]
        (cond
          (> major (apply max majors))
          [(item :pass (tru "Version {0} is newer than every version in the version info" major))]

          (< major (apply min majors))
          [(item :fail (tru "Version {0} is older than every version in the version info" major))]

          (nil? eol)
          [(item :unknown (tru "Version {0} is not in the version info" major))]

          (t/after? (t/local-date) (t/local-date eol))
          [(item :fail (tru "Version {0} reached end of life on {1}" major eol))]

          :else
          [(item :pass (tru "Version {0} is supported until {1}" major eol))])))))

(def ^:private supported-version
  {:id                :supported-version
   :severity          :high
   :title             (deferred-tru "Metabase version should be supported")
   :description       (deferred-tru "Versions past end of life get no security fixes.")
   :remediation       (deferred-tru "Upgrade to a supported version.")
   :docs-page         "installation-and-operation/upgrading-metabase"
   :requires-restart? true
   :applicable?       (constantly true)
   :run               supported-version-items})

(def ^:private notification-channels
  {:id                :notification-channels
   :severity          :high
   :title             (deferred-tru "Security Center notifications should be delivered")
   :description       (deferred-tru "If no email or Slack notification gets through, nobody hears about new advisories.")
   :remediation       (deferred-tru "Set up email or Slack for Security Center notifications, and fix the settings of any channel that fails.")
   :docs-page         "installation-and-operation/security-center"
   :docs-anchor       "get-notified-about-security-issues"
   :requires-restart? false
   :applicable?       (constantly true)
   :refresh           notification-channels/refresh
   :run               #(notification-channels/items (stored-result :notification-channels)
                                                    (stored-checked-at :notification-channels))})

;;; The registry

(def ^:private checks
  "The registry: one entry per check, keyed by its id. Read it through [[all-checks]], [[check-by-id]] and
  [[check-ids]]."
  (validated-registry
   {:encryption-secret-key     encryption-secret-key
    :session-secret-key        session-secret-key
    :legacy-startup-encryption legacy-startup-encryption
    :https-site-url            https-site-url
    :https-redirect            https-redirect
    :sso-login                 sso-login
    :scim-provisioning         scim-provisioning
    :mfa-required              mfa-required
    :all-users-permissions     all-users-permissions
    :notification-channels     notification-channels
    :supported-version         supported-version}))

(defn all-checks
  "Every registered check, in id order."
  []
  (sort-by :id (vals checks)))

(defn check-by-id
  "The registered check with `id`, or nil."
  [id]
  (get checks id))

(defn check-ids
  "The id of every registered check, in id order."
  []
  (sort (keys checks)))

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
  [{:keys [id], applies? :applicable?} :- ::entry]
  (try
    (boolean (applies?))
    (catch Exception e
      (log/errorf e "Health check %s could not tell whether it applies" (name id))
      true)))

(mu/defn- run-items :- ::items
  "The items of `entry`'s `:run`. A throw, an empty result and an item outside the schema each become one unknown
  item with a message, so a broken check reports itself and leaves the other checks alone."
  [{:keys [id run]} :- ::entry]
  (try
    (mu/validate-throw ::items (vec (run)))
    (catch Exception e
      (log/errorf e "Health check %s failed" (name id))
      ;; a generic text: an exception message may hold anything, and the log has it
      [(item :unknown (tru "Couldn''t run this check. Check the server logs for the underlying error."))])))

(mu/defn run-check :- ::security-center.schema/health-check
  "Runs `entry` and returns the `HealthCheck` the API serves: the texts in the current user's locale, the items of this
  run, and the status that [[status-of]] derives from them. `checked_at` is when the items were computed: for a
  background check, the time of its last stored refresh."
  [{:keys [id severity title description remediation docs-page docs-anchor requires-restart?] :as entry} :- ::entry]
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
     :checked_at       (or (when (:refresh entry) (stored-checked-at id))
                           (t/offset-date-time))
     :items            items}))

(mu/defn run-checks :- [:sequential ::security-center.schema/health-check]
  "Runs every registered check that applies, in id order."
  []
  (into []
        (comp (filter applicable?)
              (map run-check))
        (all-checks)))

(defn- background-checks
  "Every registered background check that applies."
  []
  (filter #(and (:refresh %) (applicable? %)) (all-checks)))

(def ^:private refresh-timeout-ms
  "How long one `:refresh` may run."
  60000)

(mu/defn- refresh-check!
  "Runs the `:refresh` of `entry` and stores what it returns. A throw or a timeout keeps the result stored before."
  [{:keys [id refresh]} :- ::entry]
  (try
    (store-result! id (u/with-timeout refresh-timeout-ms (refresh)))
    (catch Exception e
      (log/errorf e "Health check %s could not refresh" (name id)))))

(defn last-refreshed-at
  "When the newest stored refresh of a background check ran, or nil while no refresh has stored a result."
  []
  (some->> (all-checks)
           (filter :refresh)
           (keep (comp stored-checked-at :id))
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
     ;; detached: the refresh can take a minute, and the lock must not keep an app-DB transaction open for that long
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
  (boolean (some #(nil? (stored (:id %))) (background-checks))))
