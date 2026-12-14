(ns metabase-enterprise.metabot.doctor.tools.sign-in
  "The doctor tools that read why a person cannot sign in: `user_status` for the accounts of people, and
  `sign_in_settings` for how this instance signs people in.

  Of an account, an output holds the name, the email address, whether it is active or an admin, its groups, its
  sign-in methods with the time each was last used, whether an admin forced a password reset, and whether two-factor
  authentication is set up. It never holds a password, a token, a two-factor secret or a recovery code.

  Of the settings, an output holds each sign-in method with the settings that are not secret: hosts and URIs of the
  identity providers, attribute names, group mappings, and whether provisioning and group sync are on. For a secret,
  such as the JWT shared secret, the LDAP password or the client secret of an OIDC provider, it holds only whether it
  is set. [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.auth-identity.db :as auth-identity.db]
   [metabase.metabot.tools.core :as tools]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.sso.settings :as sso.settings]
   [metabase.users.core :as users]
   [metabase.util :as u])
  (:import
   (java.io ByteArrayInputStream)
   (java.security.cert CertificateFactory X509Certificate)
   (java.time Instant OffsetDateTime ZoneOffset)
   (java.util Base64)))

(set! *warn-on-reflection* true)

(defn- yes-no [x]
  (if x "yes" "no"))

(defn- ->offset-time
  "`time` as an `OffsetDateTime`, in UTC when it is an `Instant`, or nil."
  [time]
  (cond
    (nil? time)                     nil
    (instance? Instant time)        (OffsetDateTime/ofInstant time ZoneOffset/UTC)
    (instance? OffsetDateTime time) time
    :else                           (OffsetDateTime/parse (str time))))

(defn- time-text [time]
  (doctor.common/format-time (->offset-time time)))

(defn- group-names
  "A map from the id of each group of `group-ids` to its name."
  [group-ids]
  (if (seq group-ids)
    (into {} (map (juxt :id :name)) (perms/groups-by-ids (set group-ids)))
    {}))

;;; --------------------------------------------------- user_status ----------------------------------------------------

(def ^:private max-accounts
  "The most accounts that `user_status` shows."
  10)

(def ^:private user-columns
  [:id :first_name :last_name :email :is_active :is_superuser :date_joined :last_login :deactivated_at :sso_source])

(defn- search-texts
  "The texts that an account matches: `query`, and when it is an email address, also the part before `@`, so an
  account under a mistyped domain or a changed address matches too."
  [query]
  (let [[local-part domain] (str/split query #"@" 2)]
    (distinct (cond-> [query]
                (and (seq local-part) (seq domain)) (conj local-part)))))

(defn- matching-users
  "The accounts whose name or email contains one of the [[search-texts]] of `query`, at most [[max-accounts]], and
  whether there are more."
  [query]
  (let [found (->> (search-texts query)
                   (mapcat #(users/users-matching user-columns % (inc max-accounts)))
                   (m/distinct-by :id))]
    [(take max-accounts found) (> (count found) max-accounts)]))

(def ^:private provider-names
  {"password" "password"
   "ldap"     "LDAP"
   "google"   "Google"
   "saml"     "SAML"
   "jwt"      "JWT"
   "oidc"     "OIDC"})

(defn- sign-in-method-lines
  "The sign-in methods of an account, from its `identities`: each with the time it was last used."
  [identities]
  (let [methods (keep (fn [{:keys [provider created_at last_used_at]}]
                        (when-let [method (provider-names provider)]
                          (str method " (added " (time-text created_at)
                               ", last used " (if last_used_at (time-text last_used_at) "never") ")")))
                      identities)]
    [(str "  - Sign-in methods: " (if (seq methods) (str/join ", " methods) "none recorded"))]))

(defn- two-factor-line
  "Whether an account has two-factor authentication with an authenticator app, from its `identities`."
  [identities]
  (let [totp (some #(when (= "totp" (:provider %)) %) identities)]
    (str "  - Two-factor authentication (authenticator app): "
         (cond
           (:confirmed_at totp) (str "set up " (time-text (:confirmed_at totp)) ". Unless two-factor enforcement is off, each "
                                     "password or LDAP sign-in asks for a code from the app or a recovery code")
           totp                 "setup started, not finished"
           :else                "not set up"))))

(defn- sso-only?
  "Whether an account signs in only with its SSO method: the SSO method that made it is on, and it never used a
  password. An account that the LDAP directory finds also signs in only with LDAP, which this does not check."
  [{:keys [sso_source]} identities]
  (boolean (and sso_source
                (sso.settings/sso-source-enabled? sso_source)
                (not (some #(and (= "password" (:provider %)) (:last_used_at %)) identities)))))

(defn- account-lines
  "The lines of one account. `groups` maps the id of each group to its name."
  [{:keys [id first_name last_name email is_active is_superuser date_joined last_login deactivated_at sso_source]
    :as user}
   group-ids groups identities]
  (concat
   [(str "- " (doctor.common/quoted-name (str/trim (str first_name " " last_name))) ", " email " (user id " id ")")
    (str "  - Active: " (if is_active "yes" (str "no, deactivated " (time-text deactivated_at)
                                                 ". A deactivated account cannot sign in with any method")))
    (str "  - Admin: " (yes-no is_superuser))
    (str "  - Groups: " (if (seq group-ids)
                          (str/join ", " (sort (map #(doctor.common/quoted-name (get groups % (str "group " %)))
                                                    group-ids)))
                          "none"))
    (str "  - Joined " (time-text date_joined) ", last sign-in " (if last_login (time-text last_login) "never"))
    (str "  - Made or managed by: " (case (some-> sso_source name)
                                      nil    "an admin or an invite, not by SSO"
                                      "scim" (str "SCIM. The identity provider deactivates, reactivates and changes "
                                                  "this account through SCIM, also after an admin changes it")
                                      (str (get provider-names (name sso_source) (name sso_source)) " SSO")))]
   (sign-in-method-lines identities)
   (when (sso-only? user identities)
     [(str "  - Signs in only with " (get provider-names (name sso_source)) " SSO: a password reset email tells this "
           "person to sign in with SSO, and has no reset link")])
   (when (auth-identity/password-reset-required? id)
     [(str "  - Password reset forced by an admin: yes. The old password no longer works, and the person must set a "
           "new one from a reset link")])
   [(two-factor-line identities)]))

(defn- user-status
  "The accounts that match `query`, as text for the model."
  [query]
  (let [query           (str/trim query)
        [users more?]   (matching-users query)
        user-ids        (set (map :id users))
        group-ids       (when (seq user-ids)
                          (u/group-by :user_id :group_id (users/user-group-ids-for-users user-ids)))
        groups          (group-names (mapcat val group-ids))
        identities      (when (seq user-ids)
                          (group-by :user_id (auth-identity.db/auth-identities-of-users user-ids)))
        texts           (str/join " or " (map doctor.common/quoted-name (search-texts query)))]
    (str/join
     "\n"
     (concat
      [(str "Accounts whose email or name contains " texts " (" (count users) (when more? " shown") "):")]
      (if (seq users)
        (mapcat #(account-lines % (get group-ids (:id %)) groups (get identities (:id %))) users)
        [(str "- none. Call again with a part of the name or of the email address, to find an account under another "
              "or a mistyped address.")])
      (when more?
        [(str "(More accounts match. Call again with a longer part of the name or the email address.)")])
      [(str "An account matches by its email address, ignoring case. An SSO sign-in with an address that no account "
            "has makes a new account when user provisioning of that SSO method is on, else it is refused.")]))))

(defrecord UserStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "user_status"
     :description (str "Read the accounts whose email address or name contains `query`: whether each is active or "
                       "an admin, its groups, when it joined and last signed in, which SSO method or SCIM manages "
                       "it, its sign-in methods with when each was last used, whether an admin forced a password "
                       "reset, and whether two-factor authentication is set up. An email address also matches the "
                       "accounts that have the same part before `@`. Call this when a person cannot sign in.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:query [:string {:min 1 :description "An email address, a part of one, or a part of a name."}]]]})
  (handle [_ {:keys [query]} _ctx]
    (doctor.common/tool-output (user-status query))))

(def user-status-tool
  "The `user_status` tool."
  (->UserStatusTool))

;;; ------------------------------------------------- sign_in_settings -------------------------------------------------

(defn- value-text
  "The value of the setting `k` as text, with a note when an environment variable sets it, as an admin cannot change
  it in Admin settings then."
  [k value]
  (str value
       (when (= :env (setting/get-raw-value-source k))
         (str " (set by the environment variable " (setting/env-var-name k) ")"))))

(defn- setting-line
  "A line with the `label` and the value of the setting `k`, or `none` when it has none."
  [label k]
  (let [value (setting/get k)]
    (str "- " label ": " (value-text k (cond
                                         (nil? value)     "not set"
                                         (boolean? value) (if value "on" "off")
                                         (keyword? value) (name value)
                                         (string? value)  (if (str/blank? value) "not set" (pr-str value))
                                         :else            (pr-str value))))))

(defn- secret-line
  "A line with whether the secret setting `k` is set, never its value."
  [label k]
  (str "- " label " set: " (value-text k (yes-no (not (str/blank? (str (setting/get k))))))))

(defn- group-mappings-line
  "The group mappings of an SSO method, from identity provider group to Metabase groups, by name."
  [mappings]
  (let [groups (group-names (mapcat val mappings))]
    (str "- Group mappings: "
         (if (seq mappings)
           (str/join "; " (for [[idp-group group-ids] (sort-by (comp str key) mappings)]
                            (str (doctor.common/quoted-name (u/qualified-name idp-group)) " -> "
                                 (if (seq group-ids)
                                   (str/join ", " (map #(doctor.common/quoted-name (get groups % (str "group " %)))
                                                       group-ids))
                                   "no groups"))))
           "none"))))

(defn- section
  "The lines of one sign-in method: its `title`, whether it is on, and the `lines` when it is on or set up."
  [title enabled-key configured? lines]
  (let [on? (setting/get enabled-key)]
    (concat [(str title ": " (value-text enabled-key (if on? "on" "off"))
                  (when-not configured? ", not set up"))]
            (when (or on? configured?)
              lines))))

(defn- password-lines []
  [(str "Password sign-in: " (value-text :enable-password-login
                                         (if (setting/get :enable-password-login) "on" "off")))
   (str "- When password sign-in is off, only SSO signs people in. Metabase turns it off only while an SSO method is "
        "on, so with no SSO method on it is on whatever its setting is.")])

(defn- session-lines []
  (let [{:keys [amount unit]} (setting/get :session-timeout)]
    ["Sessions:"
     (str "- Session timeout: "
          (value-text :session-timeout
                      (if amount
                        (str "signs a person out after " amount " " unit " without activity"
                             (when-not (premium-features/enable-session-timeout-config?)
                               ", but the license has no session timeout feature, so Metabase does not apply it"))
                        "none, sessions last until the person signs out")))
     (str (setting-line "Session cookie SameSite" :session-cookie-samesite)
          ". With `lax`, a browser does not send the session cookie to Metabase in an iframe on another site, so an "
          "embed shows the sign-in page again. `none` sends it there, and needs Metabase on HTTPS.")]))

(defn- two-factor-lines []
  ["Two-factor authentication:"
   (str (setting-line "Enforcement" :mfa-enforcement)
        ". `off`: nobody is asked for a code. `optional`: people who set it up are asked. `required`: everybody "
        "who signs in with a password or LDAP must set it up.")
   (setting-line "Deadline to set it up" :mfa-requirement-deadline)])

(defn- google-lines []
  (section "Google sign-in" :google-auth-enabled (setting/get :google-auth-configured)
           [(setting-line "Client ID" :google-auth-client-id)
            (str (setting-line "Domains that get new accounts" :google-auth-auto-create-accounts-domain)
                 ". A Google sign-in with an address that no account has makes an account only at these domains, "
                 "else it is refused.")]))

(defn- ldap-lines []
  (section "LDAP" :ldap-enabled (setting/get :ldap-configured?)
           [(setting-line "Host" :ldap-host)
            (setting-line "Port" :ldap-port)
            (setting-line "Security" :ldap-security)
            (setting-line "Bind DN" :ldap-bind-dn)
            (secret-line "Bind password" :ldap-password)
            (setting-line "User search base" :ldap-user-base)
            (setting-line "User filter" :ldap-user-filter)
            (setting-line "Email attribute" :ldap-attribute-email)
            (setting-line "User provisioning" :ldap-user-provisioning-enabled?)
            (setting-line "Group sync" :ldap-group-sync)
            (setting-line "Group search base" :ldap-group-base)
            (group-mappings-line (setting/get :ldap-group-mappings))
            (str "- A password sign-in first looks the person up in LDAP. When LDAP cannot be reached, Metabase logs "
                 "\"LDAP user lookup failed\" and checks the password as a Metabase password, so an LDAP password "
                 "fails.")]))

(defn- certificate-expiry
  "The end of validity of the X.509 certificate in the PEM or base64 text `certificate`, or nil. The MIME decoder
  skips line breaks and other characters that are not base64, as an admin can paste them with the certificate."
  [certificate]
  (try
    (let [body (str/replace (str certificate) #"-----(BEGIN|END) CERTIFICATE-----" "")
          cert (.generateCertificate (CertificateFactory/getInstance "X.509")
                                     (ByteArrayInputStream. (.decode (Base64/getMimeDecoder) body)))]
      (.toInstant (.getNotAfter ^X509Certificate cert)))
    (catch Exception _
      nil)))

(defn- certificate-line []
  (let [certificate (setting/get :saml-identity-provider-certificate)
        expiry      (certificate-expiry certificate)]
    (str "- Identity provider certificate: "
         (cond
           (str/blank? (str certificate)) "not set"
           (nil? expiry)                  "set, but Metabase cannot read it as an X.509 certificate"
           :else                          (str "valid until " (time-text expiry)
                                               (when (t/before? expiry (t/instant))
                                                 ", so it expired. The identity provider signs with a new one now"))))))

(defn- saml-lines []
  (section "SAML" :saml-enabled (setting/get :saml-configured)
           [(setting-line "Identity provider URI" :saml-identity-provider-uri)
            (setting-line "Identity provider issuer" :saml-identity-provider-issuer)
            (certificate-line)
            (setting-line "Application name" :saml-application-name)
            (setting-line "Email attribute" :saml-attribute-email)
            (setting-line "First name attribute" :saml-attribute-firstname)
            (setting-line "Last name attribute" :saml-attribute-lastname)
            (setting-line "User provisioning" :saml-user-provisioning-enabled?)
            (setting-line "Group sync" :saml-group-sync)
            (setting-line "Group attribute" :saml-attribute-group)
            (group-mappings-line (setting/get :saml-group-mappings))
            (setting-line "Single logout" :saml-slo-enabled)]))

(defn- jwt-lines []
  (section "JWT" :jwt-enabled (setting/get :jwt-configured)
           [(setting-line "Identity provider URI" :jwt-identity-provider-uri)
            (secret-line "Shared secret" :jwt-shared-secret)
            (setting-line "Email claim" :jwt-attribute-email)
            (setting-line "First name claim" :jwt-attribute-firstname)
            (setting-line "Last name claim" :jwt-attribute-lastname)
            (setting-line "User provisioning" :jwt-user-provisioning-enabled?)
            (setting-line "Group sync" :jwt-group-sync)
            (setting-line "Groups claim" :jwt-attribute-groups)
            (group-mappings-line (setting/get :jwt-group-mappings))]))

(defn- oidc-provider-lines
  [{provider-key :key :keys [login-prompt enabled issuer-uri client-id client-secret group-sync]}]
  (concat
   [(str "- Provider " (doctor.common/quoted-name provider-key) ": " (if enabled "on" "off")
         ", button " (doctor.common/quoted-name login-prompt)
         ", issuer URI " (pr-str (str issuer-uri))
         ", client ID set: " (yes-no (seq client-id)) ", client secret set: " (yes-no (seq client-secret)))
    (str "  - Group sync: " (if (:enabled group-sync) "on" "off")
         (when (:enabled group-sync)
           (str ", group attribute " (pr-str (str (:group-attribute group-sync))))))]
   (when (:enabled group-sync)
     [(str "  " (group-mappings-line (:group-mappings group-sync)))])))

(defn- oidc-lines []
  (let [providers (setting/get :oidc-providers)]
    (section "OIDC" :oidc-enabled (setting/get :oidc-configured)
             (concat [(setting-line "User provisioning" :oidc-user-provisioning-enabled?)]
                     (or (seq (mapcat oidc-provider-lines providers)) ["- No providers"])))))

(defn- group-sync-lines []
  [(str "With group sync on, at each sign-in Metabase sets the person's groups from the groups that the identity "
        "provider sends. With group mappings, it adds and removes only the mapped groups. With no mappings, JWT "
        "adds the groups whose names the provider sends and removes every other group, Administrators too, and "
        "SAML, LDAP and OIDC change no group.")
   (str "With user provisioning off, an SSO sign-in with an address that no account has is refused. With it on, it "
        "makes a new account.")])

(defn- sign-in-settings
  "How this instance signs people in, as text for the model."
  []
  (str/join
   "\n"
   (concat
    [(str "Site URL: " (value-text :site-url (or (setting/get :site-url) "not set"))
          ". Metabase starts each link that it makes with it: invites, password resets and SSO redirects.")]
    (password-lines)
    (session-lines)
    (two-factor-lines)
    (google-lines)
    (ldap-lines)
    (saml-lines)
    (jwt-lines)
    (oidc-lines)
    [(str "SCIM user provisioning: " (value-text :scim-enabled (if (setting/get :scim-enabled) "on" "off")))]
    (group-sync-lines))))

(defrecord SignInSettingsTool []
  tools/Tool
  (declaration [_]
    {:name        "sign_in_settings"
     :description (str "Read how this instance signs people in: the site URL, whether password sign-in is on, the "
                       "session timeout and cookie, two-factor authentication, and the settings of Google sign-in, "
                       "LDAP, SAML, JWT and OIDC that are not secret, with their user provisioning, group sync and "
                       "group mappings, and whether SCIM is on. It says when an environment variable sets a "
                       "setting. Call this when a person cannot sign in, or SSO does not work.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (sign-in-settings))))

(def sign-in-settings-tool
  "The `sign_in_settings` tool."
  (->SignInSettingsTool))
