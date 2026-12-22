(ns metabase-enterprise.metabot.doctor.tools.sign-in
  "The doctor tools that read why a person cannot sign in: `user_status` for the accounts of people, and
  `sign_in_status` for how this instance signs people in.

  Of an account, an output holds the name, the email address, whether it is active or an admin, its groups, its
  tenant, its sign-in methods with the time each was last used, whether an admin forced a password reset, and whether
  two-factor authentication is set up. It never holds a password, a token, a two-factor secret or a recovery code.

  Of the settings, `sign_in_status` holds which methods are on or set up, and what the `settings` tool does not show:
  whether the license lets Metabase apply the session timeout, the max session age, the expiry of the SAML certificate,
  group mappings with group names, and the fields of the OIDC providers that are not secret. Of the client ID and the
  client secret of an OIDC provider, it holds only whether they are set. The `settings` tool reads every other sign-in
  setting.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.settings.core :as setting]
   [metabase.sso.core :as sso]
   [metabase.sso.settings :as sso.settings]
   [metabase.tenants.core :as tenants]
   [metabase.users.core :as users]
   [metabase.util :as u]
   [saml20-clj.core :as saml]))

(set! *warn-on-reflection* true)

(defn- group-names
  "A map from the id of each group of `group-ids` to its name."
  [group-ids]
  (u/index-by :id :name (perms/groups-by-ids (set group-ids))))

(defn- group-label
  "The name of the group with `group-id` from `groups`, a map of [[group-names]]."
  [groups group-id]
  (doctor.common/quoted-name (get groups group-id (str "group " group-id))))

;;; --------------------------------------------------- user_status ----------------------------------------------------

(def ^:private max-accounts
  "The most accounts that `user_status` shows."
  10)

(def ^:private user-columns
  [:id :first_name :last_name :email :is_active :is_superuser :date_joined :last_login :deactivated_at :sso_source
   :tenant_id :deactivated_with_tenant])

(defn- search-texts
  "The texts that an account matches: `query`, and when it is an email address, also the part before `@`, so an
  account under a mistyped domain or a changed address matches too."
  [query]
  (let [[local-part domain] (str/split query #"@" 2)]
    (cond-> [query]
      (and (seq local-part) (seq domain)) (conj local-part))))

(defn- matching-users
  "The accounts whose name or email contains one of `texts`, the [[search-texts]] of `query`, at most
  [[max-accounts]], and whether there are more. The account whose email is `query`, ignoring case, is first, so the
  limit never leaves it out."
  [query texts]
  (let [found (->> texts
                   (mapcat #(users/users-matching user-columns % (inc max-accounts)))
                   (concat (users/users-with-email user-columns query))
                   (m/distinct-by :id))]
    [(take max-accounts found) (> (count found) max-accounts)]))

(def ^:private sign-in-providers
  "The AuthIdentity providers that sign a person in, each with the name that the output shows."
  {"password"             "password"
   "ldap"                 "LDAP"
   "google"               "Google"
   "saml"                 "SAML"
   "jwt"                  "JWT"
   "oidc"                 "OIDC"
   "custom-oidc"          "OIDC"
   "slack-connect"        "Slack"
   "support-access-grant" "support access grant"})

(def ^:private other-providers
  "The AuthIdentity providers that are not a sign-in method. The output leaves them out of the sign-in methods."
  #{"totp" "mcp" "emailed-secret" "emailed-secret-password-reset"})

(def ^:private sso-sources
  "The values of `sso_source` of an account that an SSO method made or signed in last, each with the name that the
  output shows. They are not the names of the AuthIdentity providers. `scim` also is an `sso_source`, but it signs
  nobody in."
  {"ldap" "LDAP", "google" "Google", "saml" "SAML", "jwt" "JWT", "oidc" "OIDC", "slack" "Slack"})

(defn- slack-links-only?
  "Whether Slack only links the Slack accounts of people who are signed in, and signs nobody in."
  []
  (= sso.settings/slack-connect-auth-mode-link-only (setting/read-setting :slack-connect-authentication-mode)))

(defn- sign-in-method-line
  "The sign-in methods of an account, from its `identities`: each with the time it was last used. When
  `slack-links-only?`, a Slack account is only linked, and is not a sign-in method. A provider that has no name in
  [[sign-in-providers]] shows as it is stored."
  [identities slack-links-only?]
  (let [method-texts (keep (fn [{:keys [provider] created-at :created_at last-used-at :last_used_at}]
                             (when-not (or (other-providers provider)
                                           (and (= "slack-connect" provider) slack-links-only?))
                               (str (get sign-in-providers provider provider)
                                    " (added " (doctor.common/format-time created-at)
                                    ", last used " (if last-used-at (doctor.common/format-time last-used-at) "never")
                                    ")")))
                           identities)]
    (str "  - Sign-in methods: " (if (seq method-texts) (str/join ", " method-texts) "none recorded"))))

(defn- two-factor-line
  "Whether an account has two-factor authentication with an authenticator app, from its `identities`."
  [identities]
  (let [totp (m/find-first #(= "totp" (:provider %)) identities)]
    (str "  - Two-factor authentication (authenticator app): "
         (cond
           (:confirmed_at totp) (str "set up " (doctor.common/format-time (:confirmed_at totp)) ". Unless two-factor "
                                     "enforcement is off, each password or LDAP sign-in asks for a code from the app, "
                                     "a recovery code, or a code by email when Metabase can send email")
           totp                 "setup started, not finished"
           :else                "not set up"))))

(defn- sso-only?
  "Whether an account signs in only with SSO, by [[sso/sso-source-only?]]. An account that the LDAP directory finds
  also signs in only with LDAP, which this does not check."
  [{sso-source :sso_source} identities]
  (sso/sso-source-only? sso-source (boolean (some #(and (= "password" (:provider %)) (:last_used_at %)) identities))))

(defn- tenant-line
  "The tenant of a tenant account, and whether it is active. `tenant` is the `:name` and `:is_active` of the tenant,
  nil when the license has no `tenants` feature."
  [{tenant-id :tenant_id active? :is_active with-tenant? :deactivated_with_tenant} tenant]
  (if-not tenant
    (str "  - Tenant: tenant id " tenant-id ", but the license has no `tenants` feature, so this account cannot sign "
         "in, and an admin cannot reactivate it")
    (str "  - Tenant: " (doctor.common/quoted-name (:name tenant)) " (tenant id " tenant-id "), "
         (if (:is_active tenant)
           "active"
           (str "deactivated, so no account of it can sign in, and an admin cannot reactivate one. Reactivating the "
                "tenant reactivates the accounts that were deactivated with it"
                (cond
                  active?      ""
                  with-tenant? ", this one too"
                  :else        (str ", but not this one: it was deactivated before the tenant, so an admin "
                                    "reactivates it after the tenant"))))
         (when-not (perms/use-tenants)
           (str ". Tenants are off (`use-tenants`), so no tenant account can sign in. Turning them off deactivated "
                "every tenant and its accounts, and turning them on again does not reactivate them")))))

(defn- active-line
  "Whether an account is active, and for a deactivated one, which sign-ins it refuses and which reactivate it."
  [{active? :is_active deactivated-at :deactivated_at}]
  (str "  - Active: " (if active?
                        "yes"
                        ;; An account can be deactivated with no `deactivated_at`.
                        (str "no, deactivated " (if deactivated-at
                                                  (doctor.common/format-time deactivated-at)
                                                  "at a time that is not known")
                             ". Password, Google, LDAP and Slack sign-ins are refused. A JWT, SAML or OIDC "
                             "sign-in reactivates the account, without its admin rights, when user provisioning "
                             "of that method is on"))))

(defn- made-by-line
  "What made or manages an account: an admin or an invite, an SSO method, or SCIM."
  [{sso-source :sso_source}]
  (let [source (some-> sso-source name)]
    (str "  - Made or managed by: " (case source
                                      nil    "an admin or an invite, not by SSO"
                                      "scim" (str "SCIM. The identity provider deactivates, reactivates and changes "
                                                  "this account through SCIM, also after an admin changes it")
                                      (str (get sso-sources source source) " SSO")))))

(defn- forced-reset-line
  "What an account needs after an admin forced a password reset."
  [{sso-source :sso_source}]
  (str "  - Password reset forced by an admin: yes. The old password no longer works"
       (if (sso/forced-reset-emails-link? sso-source)
         (str ", and the person must set a new one from a reset link. `notification_channels` shows whether Metabase "
              "can email that link")
         ". The reset emailed no link, because the SSO method of this account is on: the person signs in with SSO")))

(defn- account-lines
  "The lines of one account. Of `facts`, by user id: `group-ids`, the groups of each account; `identities`, its
  AuthIdentity rows; `reset-ids`, the accounts with a password reset that an admin forced. By other id: `groups`, the
  name of each group; `tenants`, the `:name` and `:is_active` of each tenant. `slack-links-only?` is whether Slack only
  links accounts."
  [{:keys [id email] common-name :common_name superuser? :is_superuser date-joined :date_joined
    last-login :last_login tenant-id :tenant_id :as user}
   {:keys [groups tenants reset-ids slack-links-only?] :as facts}]
  (let [group-ids  (get-in facts [:group-ids id])
        identities (get-in facts [:identities id])]
    (concat
     [(str "- " (doctor.common/quoted-name common-name) ", " email " (user id " id ")")
      (active-line user)
      (str "  - Admin: " (doctor.common/yes-no (boolean superuser?)))
      (str "  - Groups: " (if (seq group-ids)
                            (str/join ", " (sort (map (partial group-label groups) group-ids)))
                            "none"))
      (str "  - Joined " (doctor.common/format-time date-joined)
           ", last sign-in " (if last-login (doctor.common/format-time last-login) "never"))
      (made-by-line user)]
     (when tenant-id
       [(tenant-line user (get tenants tenant-id))])
     [(sign-in-method-line identities slack-links-only?)]
     (when (sso-only? user identities)
       [(str "  - Signs in only with SSO: a password reset email tells this person to sign in with SSO, and has no "
             "reset link")])
     (when (contains? reset-ids id)
       [(forced-reset-line user)])
     [(two-factor-line identities)])))

(defn- user-status
  "The accounts that match `query`, as text for the model."
  [query]
  (let [query         (str/trim query)
        texts         (search-texts query)
        [users more?] (matching-users query texts)
        user-ids      (set (map :id users))
        group-ids     (u/group-by :user_id :group_id (users/user-group-ids-for-users user-ids))
        facts         {:group-ids         group-ids
                       :groups            (group-names (mapcat val group-ids))
                       :identities        (group-by :user_id (auth-identity/auth-identity-times-of-users user-ids))
                       :tenants           (tenants/tenants-by-ids (into #{} (keep :tenant_id) users))
                       :reset-ids         (auth-identity/user-ids-with-password-reset-required user-ids)
                       :slack-links-only? (slack-links-only?)}]
    (str/join
     "\n"
     (concat
      [(str "Accounts whose email or name contains the `query` of the call"
            (when (next texts) " or its part before the `@`")
            " (" (count users) (when more? " shown") "):")]
      (if (seq users)
        (mapcat #(account-lines % facts) users)
        [(str "- none. Call again with a part of the name or of the email address, to find an account under another "
              "or a mistyped address.")])
      (when more?
        ["(More accounts match. Call again with a longer part of the name or the email address.)"])
      (when (setting/read-setting :scim-enabled)
        [(str "SCIM is on, so the identity provider can change, deactivate or reactivate an account through SCIM, also "
              "one that an SSO method or an admin made.")])
      [(str "An account matches by its email address, ignoring case. An SSO sign-in with an address that no account "
            "has makes a new account when user provisioning of that SSO method is on, else it is refused.")]))))

(defrecord UserStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "user_status"
     :description (str "Read the accounts whose email address or name contains `query`: whether each is active or "
                       "an admin, its groups, when it joined and last signed in, which SSO method or SCIM manages "
                       "it, its tenant and whether that is active, its sign-in methods with when each was last used, "
                       "whether an admin forced a password reset, and whether two-factor authentication is set up. An "
                       "email address also matches the accounts that have the same part before `@`. Call this when a "
                       "person cannot sign in.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:query [:string {:min 1 :description "An email address, a part of one, or a part of a name."}]]]})
  (handle [_ {:keys [query]} _ctx]
    (doctor.common/tool-output (user-status query))))

(def user-status-tool
  "The `user_status` tool."
  (->UserStatusTool))

;;; -------------------------------------------------- sign_in_status --------------------------------------------------

(defn- source-note
  "A note when an environment variable sets `setting`, a setting name or definition, or when its stored value is not
  in effect, else nil."
  [setting]
  (when-let [note (doctor.settings/origin-note (setting/resolve-setting setting))]
    (str " (" note ")")))

(defn- on-off [on?]
  (if on? "on" "off"))

(defn- setting-on-off
  "Whether the boolean setting `k` is on, and why it has its value."
  [k]
  (str (on-off (setting/read-setting k)) (source-note k)))

(def ^:private sso-methods
  "The SSO methods: the title, the setting that turns it on, the setting that says whether it is set up, the `settings`
  query that finds its settings, and the setting of its group mappings. OIDC has the setting of its providers instead,
  and each provider has its own group mappings."
  [{:title "Google sign-in" :enabled :google-auth-enabled :configured :google-auth-configured :query "google-auth"}
   {:title "LDAP" :enabled :ldap-enabled :configured :ldap-configured? :query "ldap"
    :group-mappings :ldap-group-mappings}
   {:title "SAML" :enabled :saml-enabled :configured :saml-configured :query "saml"
    :group-mappings :saml-group-mappings}
   {:title "JWT" :enabled :jwt-enabled :configured :jwt-configured :query "jwt"
    :group-mappings :jwt-group-mappings}
   {:title "OIDC" :enabled :oidc-enabled :configured :oidc-configured :query "oidc" :providers :oidc-providers}
   {:title "Slack" :enabled :slack-connect-enabled :configured :slack-connect-configured :query "slack-connect"}])

(defn- method-states
  "Each of [[sso-methods]], with whether it is on (`:on?`) and whether it is set up (`:set-up?`)."
  []
  (for [{:keys [enabled configured] :as method} sso-methods]
    (assoc method
           :on?     (boolean (setting/read-setting enabled))
           :set-up? (boolean (setting/read-setting configured)))))

(defn- method-lines
  "The lines of the sign-in methods, from `methods`, the [[method-states]]."
  [methods]
  (concat
   ["Sign-in methods:"
    (str "- Password: " (setting-on-off :enable-password-login))]
   (for [{:keys [title enabled query on? set-up?]} methods
         :let [enabled-setting (setting/resolve-setting enabled)
               settings-query  (str ". `settings` with query " (pr-str query) " reads its settings")]]
     (str "- " title ": "
          ;; Without its feature a method is off and not set up, also when its settings are saved.
          (if-let [feature (doctor.settings/missing-feature enabled-setting)]
            (str "off, the license has no `" feature "` feature" settings-query)
            (str (on-off on?) (source-note enabled-setting)
                 (when (and (= :slack-connect-enabled enabled) on? (slack-links-only?))
                   ", but it only links the Slack accounts of people who are signed in, so nobody signs in with it")
                 (if set-up?
                   (str ", set up" settings-query)
                   ", not set up")))))
   [(str "- SCIM user provisioning: " (setting-on-off :scim-enabled))
    (str "- Two-factor authentication: enforcement " (name (setting/read-setting :mfa-enforcement))
         (source-note :mfa-enforcement))]))

(defn- session-timeout-line []
  (let [{:keys [amount unit]} (setting/read-setting :session-timeout)]
    (str "Session timeout: "
         (if amount
           (str "signs a person out after " amount " " unit " without activity" (source-note :session-timeout)
                (when-not (request/enabled-session-timeout-seconds)
                  ", but the license has no session timeout feature, so Metabase does not apply it"))
           "none, so no time without activity signs a person out"))))

(defn- duration-text
  "`minutes` as text, with the number of days or hours when it is a whole number of them."
  [minutes]
  (let [whole (fn [n unit] (str " (" n " " (u/format-plural n unit) ")"))]
    (str minutes " minutes"
         (when (pos? minutes)
           (cond
             (zero? (mod minutes 1440)) (whole (quot minutes 1440) "day")
             (zero? (mod minutes 60))   (whole (quot minutes 60) "hour"))))))

(defn- max-session-age-line
  "The max session age. It is not a setting: the environment variable `MAX_SESSION_AGE` sets it, and Metabase reads it
  through `config`."
  []
  (str "Max session age: " (duration-text (config/config-int :max-session-age)) ". A session ends this long after "
       "sign-in, also when the person is active. The environment variable `MAX_SESSION_AGE` sets it in minutes, and "
       "Metabase reads it at start; the default is " (duration-text 20160)))

(defn- idp-group-name
  "The text of `idp-group`, a key of group mappings. It is a keyword, or for LDAP an UnboundID `DN`, which is not a
  keyword."
  [idp-group]
  (if (keyword? idp-group)
    (u/qualified-name idp-group)
    (str idp-group)))

(defn- group-mappings-line
  "The group mappings of an SSO method, from identity provider group to Metabase groups, by name. `groups` maps the id
  of each group to its name."
  [groups title mappings]
  (str title " group mappings: "
       (if (seq mappings)
         (str/join "; " (for [[idp-group group-ids] (sort-by (comp idp-group-name key) mappings)]
                          (str (doctor.common/quoted-name (idp-group-name idp-group)) " -> "
                               (if (seq group-ids)
                                 (str/join ", " (map (partial group-label groups) group-ids))
                                 "no groups"))))
         "none")))

(defn- certificate-expiry
  "The end of validity of the X.509 certificate in the PEM or base64 text `certificate`, or nil when SAML sign-in
  cannot read it."
  [certificate]
  (try
    (t/offset-date-time (.toInstant (.getNotAfter (saml/->X509Certificate certificate))) (t/zone-offset 0))
    (catch Exception _
      nil)))

(defn- certificate-line
  "The expiry of the SAML certificate. SAML sign-in does not check the validity dates of the certificate, so the line
  ties an expired certificate to a failed sign-in only through a new certificate of the identity provider."
  []
  (let [expiry (certificate-expiry (setting/read-setting :saml-identity-provider-certificate))]
    (str "SAML identity provider certificate: "
         (if expiry
           (str "valid until " (doctor.common/format-time expiry)
                (when (t/before? expiry (t/offset-date-time))
                  (str ", so it expired. Metabase does not check this date, but an identity provider usually signs "
                       "with a new certificate when its old one expires. So when SAML sign-in fails since about "
                       "that date, that new certificate is the most likely cause, and the admin saves the current "
                       "certificate of the identity provider in Metabase. A refused signature shows as \"SAML "
                       "response validation failed\" in the logs and on the sign-in page. When a tenant or group "
                       "message follows \"SAML response validation failed:\" in the logs, the signature passed, so "
                       "the certificate is not the cause")))
           "set, but Metabase cannot read it as an X.509 certificate"))))

(defn- synced-group-mappings
  "The group mappings of an OIDC `provider`, when its group sync is on."
  [{:keys [group-sync]}]
  (when (:enabled group-sync)
    (:group-mappings group-sync)))

(defn- oidc-provider-lines
  "The lines of one OIDC provider, from its fields that are not secret. `groups` maps the id of each group to its
  name."
  [groups {provider-key :key :keys [login-prompt enabled issuer-uri client-id client-secret group-sync]}]
  (concat
   [(str "- " (doctor.common/quoted-name provider-key) ": " (on-off enabled)
         ", button " (doctor.common/quoted-name login-prompt)
         ", issuer URI " (doctor.common/quoted-name (some-> issuer-uri doctor.common/without-url-credentials))
         ", client ID set: " (doctor.common/yes-no (boolean (seq client-id)))
         ", client secret set: " (doctor.common/yes-no (boolean (seq client-secret))))
    (str "  - Group sync: " (on-off (:enabled group-sync))
         (when (:enabled group-sync)
           (str ", group attribute " (doctor.common/quoted-name (:group-attribute group-sync)))))]
   (when (:enabled group-sync)
     [(str "  - " (group-mappings-line groups "Its" (:group-mappings group-sync)))])))

(defn- sign-in-status
  "How this instance signs people in, as text for the model."
  []
  (let [methods       (method-states)
        ;; A method that is off but set up can still be the cause, for example of a group mapping.
        in-use        (filter #(or (:on? %) (:set-up? %)) methods)
        mappings      (for [{:keys [title group-mappings]} in-use
                            :when group-mappings]
                        [title (setting/read-setting group-mappings)])
        ;; A provider makes OIDC on or set up.
        providers-key (some :providers in-use)
        providers     (some-> providers-key setting/read-setting)
        groups        (group-names (mapcat val (concat (mapcat second mappings)
                                                       (mapcat synced-group-mappings providers))))]
    (str/join
     "\n"
     (concat
      (method-lines methods)
      [(session-timeout-line)
       (max-session-age-line)]
      ;; SAML cannot be on when it is not set up, and it is set up only with a certificate.
      (when (setting/read-setting :saml-configured)
        [(certificate-line)])
      (for [[title group-mappings] mappings]
        (group-mappings-line groups title group-mappings))
      (when providers-key
        (concat [(str "OIDC providers" (source-note providers-key) ":")]
                (mapcat (partial oidc-provider-lines groups) providers)))))))

(defrecord SignInStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "sign_in_status"
     :description (str "Read how this instance signs people in: which sign-in methods are on or set up, with the "
                       "`settings` query that reads the settings of each, whether SCIM is on, the two-factor "
                       "enforcement, the session timeout and whether the license lets Metabase apply it, the max "
                       "session age, and, for the methods that are on or set up, the expiry of the SAML certificate, "
                       "the group mappings with group names, and the OIDC providers. Call this when a person cannot "
                       "sign in, is signed out, or SSO does not work.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (sign-in-status))))

(def sign-in-status-tool
  "The `sign_in_status` tool."
  (->SignInStatusTool))
