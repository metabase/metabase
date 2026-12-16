(ns metabase.session.settings
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.nonce :as nonce]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.sso.core :as sso]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.password :as u.password]))

(defsetting enable-password-login
  (deferred-tru "Allow logging in by email and password.")
  :visibility :admin-write-public-read
  :type       :boolean
  :default    true
  :feature    :disable-password-login
  :audit      :raw-value
  :getter     (fn []
                ;; if `:enable-password-login` has an *explicit* (non-default) value, and SSO is configured, use that;
                ;; otherwise this always returns true.
                (let [v (setting/get-value-of-type :boolean :enable-password-login)]
                  (if (and (some? v)
                           (sso/sso-enabled?))
                    v
                    true))))

(defsetting password-complexity
  "Current password complexity requirements"
  :encryption :no
  :visibility :public
  :setter     :none
  :getter     u.password/active-password-complexity)

(defsetting session-cookies
  (deferred-tru "When set, enforces the use of session cookies for all users which expire when the browser is closed.")
  :type       :boolean
  :visibility :admin-write-public-read
  :default    false
  :audit      :getter
  :doc "The user login session will always expire after the amount of time defined in MAX_SESSION_AGE (by default 2 weeks).
        This overrides the “Remember me” checkbox when logging in.
        Also see the Changing session expiration documentation page.")

(defsetting reset-token-ttl-hours
  (deferred-tru "Number of hours a password reset is considered valid.")
  :visibility :internal
  :type       :integer
  :default    48
  :audit      :getter)

(defsetting mfa-challenge-signing-key
  (deferred-tru "Key used to sign MFA challenge tokens. Generated automatically on first use.")
  :visibility :internal
  :type       :string
  :export?    false
  :audit      :never
  :encryption :when-encryption-key-set
  ;; :init generates and persists on first access. Two nodes touching it simultaneously can still
  ;; race (last write wins; the loser's in-flight 5-min challenge tokens fail verification), but
  ;; the window is one first-ever MFA login. Generate eagerly at startup if this ever bites.
  :init       (fn [] (codecs/bytes->hex (nonce/random-bytes 32))))

(premium-features/defenterprise mfa-required?
  "Whether MFA is currently required for all users on the instance when using email or LDAP auth.

  Always false in OSS, since that enforcement is an EE feature."
  metabase-enterprise.mfa.core
  []
  false)
