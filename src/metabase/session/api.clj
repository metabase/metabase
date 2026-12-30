(ns metabase.session.api
  "/api/session endpoints"
  (:require
   [java-time.api :as t]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.appearance.core :as appearance]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.auth-identity.models.auth-identity :as models.auth-identity]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.request.core :as request]
   [metabase.session.challenge :as session.challenge]
   [metabase.session.db :as session.db]
   [metabase.session.models.session :as session]
   [metabase.session.schema :as session.schema]
   [metabase.session.settings :as session.settings]
   [metabase.settings.core :as setting]
   [metabase.sso.core :as sso]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.password :as u.password]
   [metabase.util.secret :as u.secret]
   [throttle.core :as throttle]))

(set! *warn-on-reflection* true)

;;; ## API Endpoints

(def ^:private throttling-disabled? (config/config-bool :mb-disable-session-throttle))

(def ^:private login-throttlers
  {:username     (throttle/make-throttler :username)
   ;; IP Address doesn't have an actual UI field so just show error by username
   :ip-address   (throttle/make-throttler :username, :attempts-threshold 50)
   :ldap-account (throttle/make-throttler :username)})

(def ^:private verify-throttlers
  ;; Codes are 6 digits, so brute-force limits are load-bearing. Only failures count (see
  ;; `call-with-failure-throttling` below), so 5 wrong codes per user per hour, not 5 logins.
  {:user-id    (throttle/make-throttler :user-id, :attempts-threshold 5)
   :ip-address (throttle/make-throttler :ip-address, :attempts-threshold 50)})

(def ^:private email-otp-send-throttlers
  ;; sending is expensive and spammable — every send counts, much tighter than verification
  {:user-id    (throttle/make-throttler :user-id, :attempts-threshold 3)
   :ip-address (throttle/make-throttler :ip-address, :attempts-threshold 20)})

(defn- call-with-failure-throttling
  "Run `f` guarded by `pairs` of `[throttler throttle-key]`. Only a thrown exception counts as an
  attempt; successful calls are free. No-op when `MB_DISABLE_SESSION_THROTTLE` is set.
  The MFA management endpoints have their own throttling helpers (`mfa.throttling`); the two are
  kept separate deliberately — this one lives in OSS session code, that one in the EE module."
  [pairs f]
  (if throttling-disabled?
    (f)
    (try
      ((reduce (fn [g [thr key]]
                 (fn [] (throttle/do-with-throttling thr key g)))
               f
               pairs))
      (catch clojure.lang.ExceptionInfo e
        ;; `throttle/do-with-throttling`'s over-the-limit exception carries `:errors` but no
        ;; `:status-code` (unlike `throttle/check`'s), which would surface as a 500
        (let [data (ex-data e)]
          (if (and (:errors data) (nil? (:status-code data)))
            (throw (ex-info (ex-message e) (assoc data :status-code 400) e))
            (throw e)))))))

(def ^:private password-fail-message (deferred-tru "Password did not match stored password."))
(def ^:private password-fail-snippet (deferred-tru "did not match stored password"))

(defn- password-fail-exception
  "The 401 for a wrong password, which does not say whether the account exists."
  []
  (ex-info (str password-fail-message)
           {:status-code 401
            :errors      {:password password-fail-snippet}}))

(defn- password-login-refused-exception
  "The exception that refuses a failed `POST /api/session` login while password login is disabled.

  It does not say which, so a directory user's wrong password looks the same as a local user's refused login."
  []
  (ex-info (tru "Password did not match, or password login is disabled for this instance.")
           {:status-code 401
            :errors      {:password (tru "did not match, or password login is disabled")}}))

(mu/defn- ldap-login :- [:maybe [:or session.schema/SessionSchema [:map [:mfa/pending? [:= true]]]]]
  "Return a new Session (or an MFA-pending result map) for a directory user, `nil` when local login should be tried, or
  throw when the directory login is refused."
  [username    :- ms/NonBlankString
   password    :- ms/NonBlankString
   device-info :- request/DeviceInfo]
  (when-let [{:keys [dn]} (sso/ldap-directory-user username)]
    (call-with-failure-throttling
     [[(login-throttlers :ldap-account) (u/lower-case-en dn)]]
     (fn []
       (let [result (auth-identity/login! :provider/ldap
                                          {:username username
                                           :password password
                                           :device-info device-info})]
         (cond
           ;; Fallback when the ldap operation fails
           (contains? #{:ldap-error :server-error} (:error result))
           nil

           (= (:error result) :invalid-credentials)
           (throw (if (session.settings/enable-password-login)
                    (password-fail-exception)
                    (password-login-refused-exception)))

           (:success? result)
           (if (:mfa/pending? result) result (:session result))

           :else
           (throw (ex-info (str (:message result)) {:errors {:_error (:error result)}
                                                    :status-code 401}))))))))

(def ^:private LoginResult
  "What a login returns in place of throwing: a new Session, an MFA-pending result map when a second factor is
  required, or a password-reset-required result map when an admin has forced the user to set a new password."
  [:or
   session.schema/SessionSchema
   [:map [:mfa/pending? [:= true]]]
   [:map {:closed true} [:password-reset-required? [:= true]]]])

(mu/defn- email-login :- [:maybe LoginResult]
  "Find a matching `User` if one exists and return a new Session for them (or an MFA-pending result
  map when a second factor is required, or a password-reset-required result map when an admin has forced them to set
  a new password), or `nil` if they couldn't be authenticated. Throws a 401 when password login is disabled."
  [username    :- ms/NonBlankString
   password    :- [:maybe ms/NonBlankString]
   device-info :- request/DeviceInfo]
  (when-not (session.settings/enable-password-login)
    (throw (password-login-refused-exception)))
  (let [result (auth-identity/login! :provider/password
                                     {:email username
                                      :password password
                                      :device-info device-info})]
    (cond
      ;; only reached with the right password, so it tells nobody without it that the account is locked
      (= :password-reset-required (:error result)) {:password-reset-required? true}
      (contains? #{:invalid-credentials :server-error :authentication-expired} (:error result)) nil
      (:success? result) (if (:mfa/pending? result) result (:session result))
      :else (throw (ex-info (str (:message result)) {:errors {:_error (:error result)}
                                                     :status-code 401})))))

(defn- throttle-check
  "Pass through to `throttle/check` but will not check if `throttling-disabled?` is true"
  [throttler throttle-key]
  (when-not throttling-disabled?
    (throttle/check throttler throttle-key)))

(mu/defn- login :- LoginResult
  "Attempt to login with different available methods with `username` and `password`, returning a new Session (or an
  MFA-pending or password-reset-required result map, see [[LoginResult]]) or throwing an Exception if login could not
  be completed."
  [username    :- ms/NonBlankString
   password    :- ms/NonBlankString
   device-info :- request/DeviceInfo]
  ;; Primitive "strategy implementation", should be reworked for modular providers in #3210
  (or (ldap-login username password device-info)  ; First try LDAP if it's enabled
      (email-login username password device-info) ; Then try local authentication
      ;; If nothing succeeded complain about it
      ;; Don't leak whether the account doesn't exist or the password was incorrect
      (throw (password-fail-exception))))

(defn- session-response
  "Ring response that sets the session cookies for a freshly created `session`.
  Body shape: `{:id <session-key>}`. The body is the same as the `POST /api/session` success path."
  [session request]
  (let [response (vary-meta {:id (str (:key session))} assoc :metabase-user-id (:user_id session))]
    (request/set-session-cookies request response session (t/zoned-date-time (t/zone-id "GMT")))))

(defenterprise verify-second-factor!
  "Verify a second-factor code (TOTP, recovery, or emailed one-time code) for user-id, atomically
  consuming it plus the challenge jti.

  Returns the AuthIdentity of the 2nd factor method verified, else nil.

  OSS fallback returns nil — OSS can never have issued a challenge token (the MFA gate lives in
  EE), so this is unreachable in practice."
  metabase-enterprise.mfa.core
  [_user-id _code _jti]
  nil)

(defenterprise start-enrollment!
  "Begin enrollment of a new authenticator for a user who is not currently enrolled, and attempting to log in.
  Only called when the instance is configured to *require* MFA, but this user is not enrolled.

  Precondition: caller must validate that the correct username and password for this `user-id` have been provided.

  Returns a map intended for the `:body` of a response, containing the plaintext `:secret` and the `:otpauth_uri`
  used for the QR code. Returns nil if any conditions fail (e.g. if the user is already enrolled).

  OSS always returns nil, since new enrollments are not allowed without the `:multi-factor-auth` feature."
  metabase-enterprise.mfa.core
  [_user-id]
  nil)

(defenterprise confirm-enrollment!
  "Complete enrollment of a new authenticator for a currently pending enrollment. Requires the `user-id` and `code`,
  plus the single-use `jti` from a [[metabase.session.challenge/issue-enrollment-token]].

  OSS always returns nil, signaling that enrollment has failed."
  metabase-enterprise.mfa.core
  [_user-id _code _jti]
  nil)

(defenterprise send-mfa-email-otp!
  "Generate + email a one-time fallback code for user-id's confirmed enrollment; rejects a jti that
  already minted a session.

  OSS fallback throws (unreachable, as above)."
  metabase-enterprise.mfa.core
  [_user-id _jti]
  (throw (ex-info (tru "Multi-factor authentication is not available.") {:status-code 400})))

(defn- do-http-401-on-error [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (throw (ex-info (ex-message e)
                      (assoc (ex-data e) :status-code 401)
                      e)))))

(defmacro http-401-on-error
  "Add `{:status-code 401}` to exception data thrown by `body`."
  {:style/indent 0}
  [& body]
  `(do-http-401-on-error (fn [] ~@body)))

(defn- mandatory-mfa-enrollment!
  "Called by the login handler when MFA is required and the user is not enrolled.

  This process and the wire response can be seen as combo of two things:
  - Start the MFA enrollment process, creating a stub `:model/AuthIdentity` etc.
      - Response contains the plaintext `secret` and an `otpauth_uri` for the QR code, just like authenticated
        enrollment in [[metabase-enterprise.mfa.management]].
  - Include an opaque JWT `enrollment_token`, which securely identifies the bearer to later requests as the user who
    just correctly entered their password. The JWT can only be used for enrollment of a new MFA setup, and can only
    be (successfully) used once.

  These tokens and the current OTP should be turned in to `/api/session/mfa/enroll` to complete enrollment and log in."
  [{{user-id :id} :user
    :mfa/keys [methods first-factor]
    :as _login-result}]
  ;; Precondition for [[enrollment/start-enrollment!]] is met: this user just provided their username and password
  ;; to `POST /api/session` and they have been successfully validated.
  (let [enrollment-details (or (start-enrollment! user-id)
                               (throw (ex-info (tru "Two-factor authentication is already set up. Disable it before re-enrolling.")
                                               {:status-code 400})))]
    {:status 200
     :body   (assoc enrollment-details
                    :mfa_enrollment   true
                    :methods          methods
                    :enrollment_token (session.challenge/issue-enrollment-token user-id first-factor))}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Login."
  [_route-params
   _query-params
   {:keys [username password]} :- [:map {:closed true}
                                   [:username ms/NonBlankString]
                                   [:password ms/NonBlankString]]
   request]
  (let [ip-address (request/ip-address request)
        do-login   (fn []
                     (let [result (login username password (request/device-info request))]
                       (cond
                         ;; The password was right, but an admin has forced a reset, so it no longer signs anyone in.
                         ;; Tells the client to explain that and offer a reset email. No cookies are set.
                         (:password-reset-required? result)
                         {:status 200
                          :body   {:password_reset_required true}}

                         ;; First factor OK, but this user does not have a second factor enrolled. However the
                         ;; instance is configured to require MFA, so force this user to enroll a second factor.
                         ;; Expects the user to send a POST /mfa/enroll.
                         ;; No cookies are set here.
                         (:mfa/enroll?  result)
                         (mandatory-mfa-enrollment! result)

                         (:mfa/pending? result)

                         ;; First factor OK, but the user has a second factor configured. Build and sign a
                         ;; challenge token here (OSS session machinery) and return it instead of a session.
                         ;; Expects the user to send a POST /mfa/verify.
                         ;; No cookies are set yet.
                         {:status 200
                          :body   {:mfa_required    true
                                   :methods         (:mfa/methods result)
                                   :challenge_token (session.challenge/issue-challenge-token
                                                     (get-in result [:user :id])
                                                     (:mfa/first-factor result))}}

                         ;; Otherwise, a straightforward single factor login.
                         :else (session-response result request))))]
    (if throttling-disabled?
      (do-login)
      (http-401-on-error
        ;; the last pair is checked first: by IP address, then by username
        (call-with-failure-throttling [[(login-throttlers :username)   (u/lower-case-en username)]
                                       [(login-throttlers :ip-address) ip-address]]
                                      do-login)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :delete "/"
  "Logout."
  ;; `metabase-session-key` gets added automatically by the [[metabase.server.middleware.session]] middleware
  [_route-params _query-params _body {:keys [metabase-session-key], :as _request}]
  (api/check-404 (not-empty metabase-session-key))
  (let [session-key-hashed (session/hash-session-key metabase-session-key)
        rows-ended         (session/end-session-for-key! session-key-hashed "logout" :self)]
    ;; clear the cookie even when no row matched (e.g. a session hashed under a previous secret), or the browser
    ;; would keep resending the dead cookie
    (request/clear-session-cookie
     (if (pos? rows-ended)
       api/generic-204-no-content
       {:status 404, :body "Not found."}))))

;; Reset tokens: We need some way to match a plaintext token with the a user since the token stored in the DB is
;; hashed. So we'll make the plaintext token in the format USER-ID_RANDOM-UUID, e.g.
;; "100_8a266560-e3a8-4dc1-9cd1-b4471dcd56d7", before hashing it. "Leaking" the ID this way is ok because the
;; plaintext token is only sent in the password reset email to the user in question.
;;
;; There's also no need to salt the token because it's already random <3

(def ^:private forgot-password-throttlers
  {:email      (throttle/make-throttler :email :attempts-threshold 3 :attempt-ttl-ms (* 1000 60 60))
   :ip-address (throttle/make-throttler :email :attempts-threshold 50)})

(defn- refresh-support-access-token!
  "Refresh the reset token on an existing support-access-grant AuthIdentity, preserving the grant
   binding. Returns the new plaintext token, or nil if the grant has expired."
  [user-id]
  (when-let [auth-identity (session.db/auth-identity-for-provider user-id "support-access-grant")]
    (let [grant-ends-at (get-in auth-identity [:credentials :grant_ends_at])]
      (when (and grant-ends-at (t/before? (t/instant) (t/instant grant-ends-at)))
        (let [token (auth-identity/generate-reset-token user-id)]
          (models.auth-identity/update-auth-identities! [{:id          (:id auth-identity)
                                                          :credentials {:token_hash    (u.password/hash-bcrypt token)
                                                                        :expires_at    (t/plus (t/instant) (t/hours 48))
                                                                        :grant_ends_at grant-ends-at
                                                                        :consumed_at   nil}}])
          token)))))

(defn- forgot-password-impl
  [email]
  (future
    (when-let [{user-id      :id
                sso-source   :sso_source
                is-active?   :is_active :as user}
               (session.db/user-by-email email)]
      (cond
        ;; SSO-only users (see `sso/sso-only-user?`) should use their SSO provider, not password reset.
        (sso/sso-only-user? user-id email sso-source)
        (messages/send-password-reset-email! email (or sso-source :ldap) nil is-active?)

        ;; Support-access users get a refreshed token bound to the grant.
        ;; If the grant has expired, refresh-support-access-token! returns nil and we silently
        ;; do nothing (same as a nonexistent account).
        (session.db/auth-identity-exists? user-id "support-access-grant")
        (when-let [reset-token (refresh-support-access-token! user-id)]
          (let [password-reset-url (str (system/site-url) "/auth/reset_password/" reset-token)]
            (messages/send-password-reset-email! email nil password-reset-url is-active?)))

        ;; Normal password reset.
        :else
        (let [reset-token        (auth-identity/create-password-reset! user-id)
              password-reset-url (str (system/site-url) "/auth/reset_password/" reset-token)]
          (messages/send-password-reset-email! email nil password-reset-url is-active?)))
      (events/publish-event! :event/password-reset-initiated
                             {:object (assoc user :token (auth-identity/reset-token-hash user-id))}))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case]}
(api.macros/defendpoint :post "/forgot_password" :- ::api/generic-204-no-content
  "Send a reset email when user has forgotten their password."
  [_route-params
   _query-params
   {:keys [email]} :- [:map {:closed true}
                       [:email ms/Email]]
   request]
  ;; Don't leak whether the account doesn't exist, just pretend everything is ok
  (let [request-source (request/ip-address request)]
    (throttle-check (forgot-password-throttlers :ip-address) request-source))
  (throttle-check (forgot-password-throttlers :email) (u/lower-case-en email))
  (forgot-password-impl email)
  api/generic-204-no-content)

(def reset-password-throttler
  "Throttler for password_reset. There's no good field to mark so use password as a default."
  (throttle/make-throttler :password :attempts-threshold 10))

(def ^:private reset-token-valid-throttler
  (throttle/make-throttler :token :attempts-threshold 10 :initial-delay-ms 60000))

(defn reset-throttlers-for-testing!
  "Clear the accumulated state of every login/verification throttler in this namespace. Throttler
  state is in-memory with an hour-long `:attempt-ttl-ms`, so failed attempts survive an app-db
  snapshot restore; the testing API (see [[metabase.testing-api.api]]) exposes this so E2E runs
  can start from a clean slate."
  []
  (doseq [throttler (concat (vals login-throttlers)
                            (vals verify-throttlers)
                            (vals email-otp-send-throttlers)
                            (vals forgot-password-throttlers)
                            [reset-password-throttler reset-token-valid-throttler])]
    (reset! (:attempts throttler) nil)))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/reset_password"
  "Reset password with a reset token."
  [_route-params
   _query-params
   request-body :- [:map {:closed true}
                    [:token    ms/NonBlankString]
                    [:password ms/ValidPassword]]
   request]
  (let [request-source (request/ip-address request)]
    (throttle-check reset-password-throttler request-source))
  (let [credentials  (-> request-body
                         (select-keys [:token :password])
                         (update :password u.secret/expose))
        grant-result (auth-identity/with-fallback auth-identity/login!
                       [:provider/support-access-grant]
                       credentials)
        ;; Refuse before the reset's `login!` runs, so nothing mutates. A reset ends in a password
        ;; session, which `:model/Session`'s before-insert rejects while password login is off — but by
        ;; then the password has been changed, the token consumed and every session revoked, and
        ;; `with-fallback` would report the failure as an invalid token. Such a user is sent to
        ;; /auth/login to use their SSO provider.
        _            (when-not (or (:success? grant-result) (session.settings/enable-password-login))
                       (throw (ex-info (tru "Password login is disabled for this instance.") {:status-code 400})))
        skip-session (boolean (when-not (:success? grant-result)
                                (some-> (auth-identity/parse-token-user-id (:token credentials))
                                        session.db/user-sso-source
                                        sso/sso-source-enabled?)))
        auth-result  (if (:success? grant-result)
                       grant-result
                       (auth-identity/with-fallback auth-identity/login!
                         [:provider/emailed-secret-password-reset]
                         (assoc credentials :session/skip? skip-session)))]
    (cond
      (= :password-unchanged (:error auth-result))
      (api/throw-invalid-param-exception
       :password (tru "New password must be different from your current password."))

      (not (:success? auth-result))
      (api/throw-invalid-param-exception :password (tru "Invalid reset token"))

      ;; The password change succeeded, but an MFA is required. Either the user is already enrolled with MFA or they
      ;; are unenrolled but `mfa-required?`. Issue no session, or anyone who can trigger a password reset can bypass
      ;; MFA! The user logs in normally with their new password, either providing their second factor or configuring
      ;; MFA since it's required. Likewise, a user whose SSO provider is enabled logs in normally afterwards, so that
      ;; login applies that provider's checks (for example, LDAP checks a directory user against the directory).
      (or (session.settings/mfa-required?)
          (:mfa/pending? auth-result)
          skip-session)
      {:success true}

      :else
      (let [session  (:session auth-result)
            response (vary-meta {:success true :session_id (str (:key session))}
                                assoc :metabase-user-id (:user_id session))]
        (request/set-session-cookies request response session
                                     (t/zoned-date-time (t/zone-id "GMT")))))))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/password_reset_token_valid"
  "Check if a password reset token is valid and isn't expired."
  [_route-params
   {:keys [token]} :- [:map {:closed true}
                       [:token ms/NonBlankString]]
   _body
   request]
  ;; Keep the quota check and attempt recording atomic.
  (locking reset-token-valid-throttler
    (throttle-check reset-token-valid-throttler (request/ip-address request)))
  (let [auth-result (auth-identity/with-fallback auth-identity/authenticate
                      [:provider/support-access-grant
                       :provider/emailed-secret-password-reset]
                      {:token token})
        valid?      (true? (:success? auth-result))]
    ;; whether an admin forced this reset, so the page can say why the user is setting a new password
    {:valid                   valid?
     :password_reset_required (boolean (and valid? (auth-identity/password-reset-required? (:user-id auth-result))))}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/properties"
  "Get all properties and their values. These are the specific `Settings` that are readable by the current user, or are
  public if no user is logged in."
  {:scope api-scope/data-app}
  []
  (setting/user-readable-values-map (setting/current-user-readable-visibilities)))

(api.macros/defendpoint :get "/illustration/:key" :- :any
  "Fetch the uploaded image of a custom illustration setting, e.g. `login-page-illustration-custom`."
  [{setting-name :key} :- [:map {:closed true}
                           [:key ms/NonBlankString]]
   {:keys [v]} :- [:map {:closed true}
                   [:v {:optional true} :string]]]
  (let [setting-key (keyword setting-name)
        _           (api/check-404 (contains? appearance/custom-illustration-settings setting-key))
        _           (api/check (setting/can-read-setting? setting-key (setting/current-user-readable-visibilities))
                               [401 (tru "Unauthenticated")])
        {:keys [content-type media-type], image-bytes :bytes, image-hash :hash}
        (api/check-404 (appearance/illustration-image setting-key))
        headers (cond-> {"Content-Type"  content-type
                         ;; `v` is the hash in the URL the setting getter returns, so that URL can be cached forever.
                         ;; `private` because middleware adds cookies to the response.
                         "Cache-Control" (if (= v image-hash)
                                           "private, max-age=31536000, immutable"
                                           "private, no-cache")}
                  (= media-type "image/svg+xml")
                  (assoc "Content-Security-Policy" "default-src 'none'; style-src 'unsafe-inline'; sandbox"))]
    {:status 200, :headers headers, :body image-bytes}))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/google_auth"
  "Login with Google Auth."
  [_route-params
   _query-params
   {:keys [token]} :- [:map {:closed true}
                       [:token ms/NonBlankString]]
   request]
  (when-not (sso/google-auth-client-id)
    (throw (ex-info "Google Auth is disabled." {:status-code 400})))
  (letfn [(do-login []
            (let [login-result (auth-identity/login! :provider/google
                                                     {:token token
                                                      :device-info (request/device-info request)})]
              (cond
                ;; Login succeeded
                (:success? login-result)
                (let [session  (:session login-result)
                      response (vary-meta {:id (str (:key session))}
                                          assoc :metabase-user-id (:user_id session))]
                  (request/set-session-cookies request
                                               response
                                               session
                                               (t/zoned-date-time (t/zone-id "GMT"))))

                ;; Login failed
                :else
                (throw (ex-info (or (str (:message login-result)) "Authentication failed")
                                {:status-code 401
                                 :errors {:_error (or (:error login-result) "Authentication failed")}})))))]
    (http-401-on-error
      (call-with-failure-throttling [[(login-throttlers :ip-address) (request/ip-address request)]]
                                    do-login))))

(api.macros/defendpoint :post "/password-check" :- [:map {:closed true} [:valid [:= true]]]
  "Endpoint that checks if the supplied password meets the currently configured password complexity rules."
  [_route-params
   _query-params
   _body :- [:map {:closed true}
             [:password ms/ValidPassword]]]
  ;; if we pass the [[ms/ValidPassword]] test we're g2g
  {:valid true})

;; No response schema: the success path returns a full ring response (session cookies must be set),
;; which the response-schema machinery would validate as the body. Same constraint as
;; `POST /api/session`. Body shape: `{:id <session-key>}`.
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/mfa/verify"
  "Complete a two-step login by verifying a one-time code. Takes the `challenge_token` returned by
  `POST /api/session` and either the 6-digit `code` from the user's authenticator app, one of
  their single-use recovery codes, or an emailed one-time code; on success sets the session cookie."
  [_route-params
   _query-params
   ;; `:remember` is not bound here but is part of the contract: `request/set-session-cookies`
   ;; reads it from the raw body to decide session-vs-permanent cookie, exactly as on
   ;; `POST /api/session` — for MFA users THIS request is the one that creates the session.
   {challenge-token :challenge_token, code :code} :- [:map {:closed true}
                                                      [:challenge_token ms/NonBlankString]
                                                      [:code            ms/NonBlankString]
                                                      [:remember        {:optional true} :boolean]]
   request]
  (let [claims (or (session.challenge/verify-challenge-token challenge-token)
                   (throw (ex-info (tru "Authentication session expired. Please log in again.")
                                   {:status-code 401})))
        {:keys [jti]} claims
        _ (when-not jti
            (throw (ex-info (tru "Authentication session expired. Please log in again.")
                            {:status-code 401})))
        user-id      (:user-id claims)
        first-factor (auth-identity/provider-string->keyword (:provider claims))
        ;; Throttle only failed attempts — counting successes would lock out a legitimately busy user.
        ;; The inner fn throws on failure so call-with-failure-throttling records the attempt.
        mfa-auth-identity (call-with-failure-throttling
                           [[(verify-throttlers :ip-address) (request/ip-address request)]
                            [(verify-throttlers :user-id) user-id]]
                           (fn []
                             (or
                              (verify-second-factor! user-id code jti)
                              (do
                                (events/publish-event! :event/mfa-verification-failed
                                                       {:object (session.db/user user-id)})
                                (throw (ex-info (tru "Invalid authentication code.") {:status-code 401}))))))
        user (session.db/user-login-status user-id)]
    ;; the account can be deactivated (or deleted) between the password step and here; a
    ;; challenge token must not outlive the account. Same 401 as a bad token — no oracle.
    (when-not (:is_active user)
      (throw (ex-info (tru "Authentication session expired. Please log in again.")
                      {:status-code 401})))
    (session-response (auth-identity/create-session-with-auth-tracking! user (request/device-info request) first-factor (:id mfa-auth-identity))
                      request)))

;; The response here is a combo of a plain login (with two cookies and the `:id` in the body) and successful MFA
;; enrollment, which sends a seq of 10 `:recovery_codes` for display to the user.
(api.macros/defendpoint :post "/mfa/enroll" :- [:map {:closed true}
                                                [:status [:= 200]]
                                                [:cookies
                                                 [:map-of
                                                  [:enum "metabase.SESSION" "metabase.TIMEOUT"]
                                                  [:map {:closed true}
                                                   [:value                      ms/NonBlankString]
                                                   [:path                       ms/NonBlankString]
                                                   [:max-age                    :int]
                                                   [:same-site {:optional true} [:enum :strict :lax :none]]
                                                   [:http-only {:optional true} :boolean]]]]
                                                [:body
                                                 [:map {:closed true}
                                                  [:id ms/NonBlankString]
                                                  [:recovery_codes [:sequential ms/NonBlankString]]]]]
  "Complete a two-step login by *enrolling* a second factor for the first time. This happens when a user without
  MFA enrolled logs in for the first time after the instance starts *requiring* MFA.

  After confirming their email and password, the user will see an MFA enrollment screen, served by `POST /session`
  after it accepts the password. That body includes a single-use, signed JWT similar to the one used by an MFA
  challenge (see `POST /mfa/verify` above) as well as the details needed to show the QR code for enrolling MFA.

  This request must include the JWT (`enrollment_token`) and the OTP itself (`code`). If enrollment succeeds, both
  the pending enrollment and the JWT's `jti` are consumed, preventing reuse of either.

  A successful response **sets the session cookie, logging the user in!** Its body contains the recovery codes
  in the same form as enrollment when already authenticated."
  [_route-params
   _query-params
   ;; `:remember` is not bound here but is part of the contract: `request/set-session-cookies`
   ;; reads it from the raw body to decide session-vs-permanent cookie, exactly as on
   ;; `POST /api/session` — for a newly enrolled MFA user THIS request is the one that creates the session.
   {enrollment-token :enrollment_token
    code             :code} :- [:map {:closed true}
                                [:enrollment_token ms/NonBlankString]
                                [:code             ms/NonBlankString]
                                [:remember         {:optional true} :boolean]]
   request]
  (let [claims         (or (session.challenge/verify-enrollment-token enrollment-token)
                           (throw (ex-info (tru "Authentication session expired. Please log in again.")
                                           {:status-code 401})))
        {:keys [jti]}  claims
        _              (when-not jti
                         (throw (ex-info (tru "Authentication session expired. Please log in again.")
                                         {:status-code 401})))
        user-id        (:user-id claims)
        first-factor   (auth-identity/provider-string->keyword (:provider claims))
        ;; Throttle only failed attempts — counting successes would lock out a legitimately busy user.
        ;; The inner fn throws on failure so call-with-failure-throttling records the attempt.
        {:keys [recovery-codes
                mfa-auth-identity-id]} (call-with-failure-throttling
                                        [[(verify-throttlers :ip-address) (request/ip-address request)]
                                         [(verify-throttlers :user-id) user-id]]
                                        (fn []
                                          (or
                                           (confirm-enrollment! user-id code jti)
                                           (do (events/publish-event! :event/mfa-required-enrollment-failed
                                                                      {:object (session.db/user user-id)})
                                               (throw (ex-info (tru "Invalid authentication code.") {:status-code 401}))))))
        user           (session.db/user-login-status user-id)]
    ;; the account can be deactivated (or deleted) between the password step and here; an
    ;; enrollment token must not outlive the account. Same 401 as a bad token — no oracle.
    (when-not (:is_active user)
      (throw (ex-info (tru "Authentication session expired. Please log in again.")
                      {:status-code 401})))
    (-> (auth-identity/create-session-with-auth-tracking! user (request/device-info request) first-factor mfa-auth-identity-id)
        (session-response request)
        (assoc-in [:body :recovery_codes] recovery-codes))))

(api.macros/defendpoint :post "/mfa/send-email-otp" :- [:map [:success [:= true]]]
  "Email a one-time code as a fallback second factor (for a user who lost their authenticator but
  still has recovery codes disabled or unavailable). Requires a valid challenge token from
  `POST /api/session`; the code is single-use with a 10-minute expiry and is accepted by
  `POST /mfa/verify` like any other code."
  [_route-params
   _query-params
   {challenge-token :challenge_token} :- [:map {:closed true} [:challenge_token ms/NonBlankString]]
   request]
  (let [claims (or (session.challenge/verify-challenge-token challenge-token)
                   (throw (ex-info (tru "Authentication session expired. Please log in again.")
                                   {:status-code 401})))
        {:keys [jti]} claims
        _ (when-not jti
            (throw (ex-info (tru "Authentication session expired. Please log in again.")
                            {:status-code 401})))
        user-id (:user-id claims)
        ip      (request/ip-address request)]
    ;; sending is expensive and spammable — every send counts, not failure-only
    (when-not throttling-disabled?
      (throttle/check (email-otp-send-throttlers :ip-address) ip)
      (throttle/check (email-otp-send-throttlers :user-id) user-id))
    (when-not (channel.settings/email-configured?)
      (throw (ex-info (tru "Email is not configured on this instance.") {:status-code 400})))
    (send-mfa-email-otp! user-id jti))
  {:success true})

(defn- +log-all-request-failures [handler]
  (open-api/handler-with-open-api-spec
   (fn [request respond raise]
     (letfn [(raise' [e]
               (log/errorf "Authentication endpoint error: %s" (ex-message e))
               (raise e))]
       (handler request respond raise')))
   (fn [prefix]
     (open-api/open-api-spec handler prefix))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/session` routes."
  (api.macros/ns-handler *ns* +log-all-request-failures))
