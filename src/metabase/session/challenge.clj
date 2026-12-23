(ns metabase.session.challenge
  "Short-lived signed challenge tokens bridging the two steps of an MFA login or enrollment.

  A token is NOT a session: nothing is written to the session table and no cookie is set
  until the second factor passes. The token is a 5-minute HS256 JWT carrying the user, the
  first-factor provider (so session auth-tracking records it correctly), and a `jti`, which a
  successful login verification records as used in the user's current enrollment."
  (:require
   [buddy.sign.jwt :as jwt]
   [metabase.session.db :as session.db]
   [metabase.session.settings :as session.settings]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [recognitum.core :as rek])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def ^:private challenge-ttl-seconds
  "How long a challenge or enrollment token stays valid."
  (* 5 60))

(defn- create-token
  "Helper for creating signed JWTs with different `purpose` and TTLs."
  [user-id provider purpose ttl-seconds]
  (jwt/sign {:user-id  user-id
             :provider (name provider)
             :purpose  purpose
             :jti      (str (random-uuid))
             :exp      (+ (u/now-epoch-seconds) ttl-seconds)}
            (session.settings/mfa-challenge-signing-key)
            {:alg :hs256}))

(defn issue-challenge-token
  "Create a signed token authorizing a second-factor attempt for `user-id`, remembering the
  first-factor `provider`."
  [user-id provider]
  (create-token user-id provider "mfa-challenge" challenge-ttl-seconds))

(defn issue-enrollment-token
  "Create a signed token authorizing second-factor enrollment for `user-id`.

  This is used for *unauthenticated* enrollment, when MFA is required and the user has entered their password but does
  not yet have MFA enrolled."
  [user-id provider]
  (create-token user-id provider "mfa-enrollment" challenge-ttl-seconds))

(defn expired-exception
  "The 401 for a login that cannot continue. It does not say why."
  []
  (ex-info (tru "Authentication session expired. Please log in again.") {:status-code 401}))

(defn- unsign
  "The claims that this instance signed as `jwt`, or nil if it is invalid, expired or tampered with, or if the
  signing key cannot be read."
  [jwt]
  (try
    (jwt/unsign jwt (session.settings/mfa-challenge-signing-key) {:alg :hs256})
    (catch Exception e
      (log/debug e "Invalid MFA token")
      nil)))

;; `signed` compares `purpose` so that a challenge token, which proves only the password, is never accepted for
;; enrollment. The enrollment functions also refuse a user whose second factor is already confirmed.
(rek/defproven LoginToken [jwt purpose user-id provider jti]
  rek/checks
  (signed [] "this instance signed these claims, for this purpose, and they have not expired"
    (= {:purpose purpose, :user-id user-id, :provider provider, :jti jti}
       ;; only the claims used here, so that a later version can add one while nodes of both versions run
       (select-keys (unsign jwt) [:purpose :user-id :provider :jti])))
  (jti [] "the token has an id that can be recorded as used" (string? jti))
  (active [signed] "the account is active"
    (true? (:is_active (session.db/user-login-status user-id)))))

(defn verify-token
  "Verifies `jwt` for `purpose`, \"mfa-challenge\" or \"mfa-enrollment\", and returns its claims as a [[LoginToken]].
  Throws the same 401 whichever check fails. Never records the `jti` as used, so the client can send the same `jwt`
  again after a wrong code."
  [jwt purpose]
  (let [{:keys [user-id provider jti] :as claims} (unsign jwt)]
    ;; `unsign` has logged the cause; without claims, the checks below would blame the missing `jti`
    (when-not claims
      (throw (expired-exception)))
    (try
      (->LoginToken jwt purpose user-id provider jti)
      (catch ExceptionInfo e
        (when-not (= :recognitum/check-failed (:error (ex-data e)))
          (throw e))
        (log/debugf "Refused MFA token: %s" (ex-message e))
        (throw (expired-exception))))))

(defn check-token
  "Returns `token` if it is a proven [[LoginToken]] for `purpose`, otherwise throws. Call it first in any function that
  acts on a token."
  [token purpose]
  (when-not (and (instance? LoginToken token) (rek/sealed? token) (= purpose (::purpose token)))
    (throw (ex-info (format "Expected a verified MFA login token for the purpose \"%s\"" purpose) {:purpose purpose})))
  token)
