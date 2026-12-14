(ns metabase-enterprise.metabot.doctor.tools.sign-in
  "The doctor tools that read why a person cannot sign in: `user_status` for the accounts of people, and
  `sign_in_status` for how this instance signs people in.

  Of an account, an output holds the name, the email address, whether it is active or an admin, its groups, its
  sign-in methods with the time each was last used, whether an admin forced a password reset, and whether two-factor
  authentication is set up. It never holds a password, a token, a two-factor secret or a recovery code.

  Of the settings, `sign_in_status` holds only what the `settings` tool cannot show: which methods are on or set up,
  whether the license lets Metabase apply the session timeout, the expiry of the SAML certificate, group mappings with
  group names, and the fields of the OIDC providers that are not secret. Of the client ID and the client secret of an
  OIDC provider, it holds only whether they are set. The `settings` tool reads every other sign-in setting.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.metabot.doctor.tools.settings :as doctor.settings]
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
    (nil? time)              nil
    (instance? Instant time) (OffsetDateTime/ofInstant time ZoneOffset/UTC)
    :else                    (t/offset-date-time time)))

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
           (:confirmed_at totp) (str "set up " (time-text (:confirmed_at totp)) ". Unless two-factor enforcement "
                                     "is off, each password or LDAP sign-in asks for a code from the app or a "
                                     "recovery code")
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
        ["(More accounts match. Call again with a longer part of the name or the email address.)"])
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

;;; -------------------------------------------------- sign_in_status --------------------------------------------------

(defn- source-note
  "A note when an environment variable sets the setting `k`, else nil."
  [k]
  (when (= :env (setting/get-raw-value-source k))
    (str " (" (doctor.settings/source-text (setting/resolve-setting k)) ")")))

(defn- on-off [k]
  (str (if (setting/read-setting k) "on" "off") (source-note k)))

(def ^:private sso-methods
  "The SSO methods: the title, the setting that turns it on, the setting that says whether it is set up, and the
  `settings` query that finds its settings."
  [["Google sign-in" :google-auth-enabled :google-auth-configured  "google-auth"]
   ["LDAP"           :ldap-enabled        :ldap-configured?        "ldap"]
   ["SAML"           :saml-enabled        :saml-configured         "saml"]
   ["JWT"            :jwt-enabled         :jwt-configured          "jwt"]
   ["OIDC"           :oidc-enabled        :oidc-configured         "oidc"]])

(defn- active?
  "Whether the SSO method with `enabled-key` and `configured-key` is on or set up. A method that is off but set up can
  still be the cause, for example of a group mapping."
  [enabled-key configured-key]
  (boolean (or (setting/read-setting enabled-key) (setting/read-setting configured-key))))

(defn- method-lines []
  (concat
   ["Sign-in methods:"
    (str "- Password: " (on-off :enable-password-login))]
   (for [[title enabled-key configured-key query] sso-methods]
     (str "- " title ": " (on-off enabled-key)
          (if (setting/read-setting configured-key)
            (str ", set up. `settings` with query " (pr-str query) " reads its settings")
            ", not set up")))
   [(str "- SCIM user provisioning: " (on-off :scim-enabled))
    (str "- Two-factor authentication: enforcement " (name (or (setting/read-setting :mfa-enforcement) :off))
         (source-note :mfa-enforcement))]))

(defn- session-timeout-line []
  (let [{:keys [amount unit]} (setting/read-setting :session-timeout)]
    (str "Session timeout: "
         (if amount
           (str "signs a person out after " amount " " unit " without activity" (source-note :session-timeout)
                (when-not (premium-features/enable-session-timeout-config?)
                  ", but the license has no session timeout feature, so Metabase does not apply it"))
           "none, sessions last until the person signs out"))))

(defn- group-mappings-line
  "The group mappings of an SSO method, from identity provider group to Metabase groups, by name."
  [title mappings]
  (let [groups (group-names (mapcat val mappings))]
    (str title " group mappings: "
         (if (seq mappings)
           (str/join "; " (for [[idp-group group-ids] (sort-by (comp str key) mappings)]
                            (str (doctor.common/quoted-name (u/qualified-name idp-group)) " -> "
                                 (if (seq group-ids)
                                   (str/join ", " (map #(doctor.common/quoted-name (get groups % (str "group " %)))
                                                       group-ids))
                                   "no groups"))))
           "none"))))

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
  (let [certificate (setting/read-setting :saml-identity-provider-certificate)
        expiry      (certificate-expiry certificate)]
    (str "SAML identity provider certificate: "
         (cond
           (str/blank? (str certificate)) "not set"
           (nil? expiry)                  "set, but Metabase cannot read it as an X.509 certificate"
           :else                          (str "valid until " (time-text expiry)
                                               (when (t/before? expiry (t/instant))
                                                 ", so it expired. The identity provider signs with a new one now"))))))

(defn- oidc-provider-lines
  "The lines of one OIDC provider, from its fields that are not secret."
  [{provider-key :key :keys [login-prompt enabled issuer-uri client-id client-secret group-sync]}]
  (concat
   [(str "- " (doctor.common/quoted-name provider-key) ": " (if enabled "on" "off")
         ", button " (doctor.common/quoted-name login-prompt)
         ", issuer URI " (doctor.common/quoted-name issuer-uri)
         ", client ID set: " (yes-no (seq client-id)) ", client secret set: " (yes-no (seq client-secret)))
    (str "  - Group sync: " (if (:enabled group-sync) "on" "off")
         (when (:enabled group-sync)
           (str ", group attribute " (doctor.common/quoted-name (:group-attribute group-sync)))))]
   (when (:enabled group-sync)
     [(str "  - " (group-mappings-line "Its" (:group-mappings group-sync)))])))

(defn- oidc-lines []
  (concat [(str "OIDC providers" (source-note :oidc-providers) ":")]
          (or (seq (mapcat oidc-provider-lines (setting/read-setting :oidc-providers)))
              ["- none"])))

(defn- sign-in-status
  "How this instance signs people in, as text for the model."
  []
  (str/join
   "\n"
   (concat
    (method-lines)
    [(session-timeout-line)]
    (when (active? :saml-enabled :saml-configured)
      [(certificate-line)
       (group-mappings-line "SAML" (setting/read-setting :saml-group-mappings))])
    (when (active? :jwt-enabled :jwt-configured)
      [(group-mappings-line "JWT" (setting/read-setting :jwt-group-mappings))])
    (when (active? :ldap-enabled :ldap-configured?)
      [(group-mappings-line "LDAP" (setting/read-setting :ldap-group-mappings))])
    (when (active? :oidc-enabled :oidc-configured)
      (oidc-lines)))))

(defrecord SignInStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "sign_in_status"
     :description (str "Read how this instance signs people in: which sign-in methods are on or set up, with the "
                       "`settings` query that reads the settings of each, whether SCIM is on, the two-factor "
                       "enforcement, the session timeout and whether the license lets Metabase apply it, and, for the "
                       "methods that are on or set up, the expiry of the SAML certificate, the group mappings with "
                       "group names, and the OIDC providers. Call this when a person cannot sign in, is signed out, "
                       "or SSO does not work.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}]})
  (handle [_ _args _ctx]
    (doctor.common/tool-output (sign-in-status))))

(def sign-in-status-tool
  "The `sign_in_status` tool."
  (->SignInStatusTool))
