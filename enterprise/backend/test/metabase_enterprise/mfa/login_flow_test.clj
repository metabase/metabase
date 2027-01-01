(ns metabase-enterprise.mfa.login-flow-test
  "End-to-end two-step login over the HTTP API."
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.mfa.core :as mfa.core]
   [metabase-enterprise.mfa.enrollment :as enrollment]
   [metabase-enterprise.mfa.management :as mfa.management]
   [metabase-enterprise.mfa.totp :as totp]
   [metabase-enterprise.mfa.verification :as verification]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.channel.email :as channel.email]
   [metabase.channel.settings :as channel.settings]
   [metabase.request.core :as request]
   [metabase.session.api :as api.session]
   [metabase.session.challenge :as session.challenge]
   [metabase.session.settings :as session.settings]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- reset-throttlers []
  (doseq [throttler (concat (vals @#'api.session/verify-throttlers)
                            (vals @#'api.session/email-otp-send-throttlers)
                            (vals @#'mfa.management/throttlers)
                            (vals @#'api.session/login-throttlers)
                            [@#'api.session/reset-password-throttler])]
    (reset! (:attempts throttler) nil)))

(use-fixtures :each (fn [f] (reset-throttlers) (f)))

(defn- wrong-code [secret]
  (let [current (totp/generate-code secret)]
    (if (= current "000000") "111111" "000000")))

(defmacro with-enrolled-rasta! [[secret-binding] & body]
  `(mt/with-premium-features #{:multi-factor-auth}
     (mt/with-temporary-setting-values [~'mfa-enforcement :optional]
       (let [~secret-binding (totp/generate-secret)]
         (try
           (t2/insert! :model/AuthIdentity {:user_id     (mt/user->id :rasta)
                                            :provider    "totp"
                                            :confirmed_at (t/instant)
                                            :credentials  {:secret ~secret-binding}})
           ~@body
           (finally
             (t2/delete! :model/AuthIdentity :user_id (mt/user->id :rasta) :provider "totp")))))))

(defmacro ^:private with-mfa-enforcement! [enforcement & body]
  `(mt/with-premium-features #{:multi-factor-auth}
     (mt/with-temporary-setting-values [~'mfa-enforcement ~enforcement]
       ~@body)))

(defn- password-login!
  "Gives `user` the password `password` and logs them in with it. Returns the response of `POST /api/session`."
  [{user-id :id, :keys [email]} password]
  (auth-identity/set-password! user-id password)
  (mt/client :post 200 "session" {:username email :password password}))

(defn- enroll!
  "Completes the enrollment that `login`, the response of a [[password-login!]], started."
  [expected-status {:keys [enrollment_token secret] :as _login}]
  (mt/client :post expected-status "session/mfa/enroll" {:enrollment_token enrollment_token
                                                         :code             (totp/generate-code secret)
                                                         :remember         true}))

(defn- totp-row [user-id]
  (t2/select-one [:model/AuthIdentity :confirmed_at :credentials] :user_id user-id :provider "totp"))

(defn- session-count [user-id]
  (t2/count :model/Session :user_id user-id))

(defn- set-active! [user-id active?]
  (t2/update! :model/User :id user-id {:is_active active?}))

(deftest two-step-login-test
  (with-enrolled-rasta! [secret]
    (testing "step 1: password login returns an MFA challenge, not a session"
      (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
        (is (true? (:mfa_required resp)))
        (is (some #{"totp"} (:methods resp)))
        (is (string? (:challenge_token resp)))
        (is (nil? (:id resp)) "no session id is issued yet")
        (testing "step 2: verifying a valid code yields a real session"
          (is (=? {:id string?}
                  (mt/client :post 200 "session/mfa/verify"
                             {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)}))))
        (testing "the consumed challenge token cannot mint a second session (jti + step replay)"
          (mt/client :post 401 "session/mfa/verify"
                     {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)}))))))

(deftest wrong-code-rejected-test
  (with-enrolled-rasta! [secret]
    (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
      (mt/client :post 401 "session/mfa/verify" {:challenge_token (:challenge_token resp) :code (wrong-code secret)})
      (testing "a failed code does not invalidate the challenge token — retry with the right one"
        (is (=? {:id string?}
                (mt/client :post 200 "session/mfa/verify"
                           {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)})))))))

(deftest bogus-token-rejected-test
  (mt/client :post 401 "session/mfa/verify" {:challenge_token "not-a-real-token" :code "000000"}))

(deftest password-login-disabled-issues-no-challenge-test
  (with-enrolled-rasta! [_secret]
    (testing "POST /api/session with password login disabled gives a right password no MFA challenge"
      (mt/with-premium-features #{:multi-factor-auth :disable-password-login}
        (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                           google-auth-enabled   true
                                           enable-password-login false]
          (is (= {:errors {:password "did not match, or password login is disabled"}}
                 (mt/client :post 401 "session" (mt/user->credentials :rasta)))))))))

(deftest expired-challenge-token-rejected-test
  (with-enrolled-rasta! [secret]
    (testing "a challenge token past its 5-minute TTL is rejected even with a valid code"
      ;; correctly signed, already expired — what a real token looks like 5+ minutes later
      (let [expired-token (jwt/sign {:user-id  (mt/user->id :rasta)
                                     :provider "password"
                                     :purpose  "mfa-challenge"
                                     :jti      (str (random-uuid))
                                     :exp      (- (u/now-epoch-seconds) 10)}
                                    (session.settings/mfa-challenge-signing-key)
                                    {:alg :hs256})]
        (mt/client :post 401 "session/mfa/verify"
                   {:challenge_token expired-token :code (totp/generate-code secret)})))))

(deftest signing-key-survives-restart-test
  (with-enrolled-rasta! [secret]
    (testing "a challenge issued before a restart verifies after it (signing key is DB-backed, not in-memory)"
      (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
        ;; restoring the settings cache from the DB is what a fresh node/restarted process does
        (setting.cache/restore-cache!)
        (is (=? {:id string?}
                (mt/client :post 200 "session/mfa/verify"
                           {:challenge_token (:challenge_token resp)
                            :code            (totp/generate-code secret)})))))))

(deftest recovery-code-regeneration-survives-license-lapse-test
  ;; Rotating recovery codes for an EXISTING enrollment is management, not setup, so it is
  ;; deliberately not feature-gated — a lapsed license must never strand an enrolled user.
  (with-enrolled-rasta! [secret]
    (let [[c1 & _]          (enrollment/reset-recovery-codes! (mt/user->id :rasta))
          login             (mt/client :post 200 "session" (mt/user->credentials :rasta))
          {session-key :id} (mt/client :post 200 "session/mfa/verify"
                                       {:challenge_token (:challenge_token login)
                                        :code            (totp/generate-code secret)})]
      (mt/with-premium-features #{}
        (testing "regeneration still works with zero premium features"
          (is (= 10 (count (:recovery_codes
                            (mt/client session-key :post 200 "ee/mfa/recovery-codes" {:code c1}))))))))))

(deftest failed-verification-is-audited-test
  (with-enrolled-rasta! [secret]
    ;; audit rows require the :audit-app feature at event time (premium-features/log-enabled?);
    ;; must nest inside with-enrolled-rasta!, whose with-premium-features replaces the set
    (mt/with-additional-premium-features #{:audit-app}
      (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
        (mt/client :post 401 "session/mfa/verify"
                   {:challenge_token (:challenge_token resp) :code (wrong-code secret)})
        (testing "a failed second-factor attempt lands in the audit log"
          (is (=? {:topic    :mfa-verification-failed
                   :model_id (mt/user->id :rasta)}
                  (mt/latest-audit-log-entry :mfa-verification-failed (mt/user->id :rasta)))))))))

(deftest remember-me-survives-mfa-test
  (with-enrolled-rasta! [secret]
    (testing "'remember me' from step 1 must ride the verify request — that's what creates the session"
      (let [challenge (mt/client :post 200 "session" (assoc (mt/user->credentials :rasta) :remember true))
            response  (mt/client-real-response :post 200 "session/mfa/verify"
                                               {:challenge_token (:challenge_token challenge)
                                                :code      (totp/generate-code secret)
                                                :remember  true})]
        (is (get-in response [:cookies request/metabase-session-cookie :expires])
            "remember=true on /verify sets a permanent cookie")))
    (testing "without remember, the cookie is session-scoped"
      ;; the first verify consumed the current time step; use the +1 step (inside the ±1
      ;; validation window, strictly greater than the consumed step) so replay protection passes
      (let [challenge (mt/client :post 200 "session" (mt/user->credentials :rasta))
            code      (totp/code-for-unix-time secret (+ (u/now-epoch-seconds) 30))
            response  (mt/client-real-response :post 200 "session/mfa/verify"
                                               {:challenge_token (:challenge_token challenge)
                                                :code      code})]
        (is (nil? (get-in response [:cookies request/metabase-session-cookie :expires])))))))

(deftest deactivated-user-is-not-emailed-a-code-test
  (with-enrolled-rasta! [_secret]
    (let [sent (atom [])]
      (mt/with-dynamic-fn-redefs [channel.settings/email-configured?   (constantly true)
                                  channel.email/send-message-or-throw! (fn [msg] (swap! sent conj msg))]
        (let [{:keys [challenge_token]} (mt/client :post 200 "session" (mt/user->credentials :rasta))]
          (t2/update! :model/User :id (mt/user->id :rasta) {:is_active false})
          (try
            (testing "a user deactivated after the password step gets the same 401 as a bad token"
              (is (= (mt/client :post 401 "session/mfa/send-email-otp" {:challenge_token "bogus"})
                     (mt/client :post 401 "session/mfa/send-email-otp" {:challenge_token challenge_token}))))
            (is (= [] @sent))
            (finally
              (t2/update! :model/User :id (mt/user->id :rasta) {:is_active true}))))))))

(deftest deactivated-user-cannot-enroll-test
  (mt/with-premium-features #{:multi-factor-auth}
    (mt/with-temporary-setting-values [mfa-enforcement :required]
      (try
        (let [{:keys [enrollment_token secret]} (mt/client :post 200 "session" (mt/user->credentials :rasta))]
          (t2/update! :model/User :id (mt/user->id :rasta) {:is_active false})
          (mt/client :post 401 "session/mfa/enroll" {:enrollment_token enrollment_token
                                                     :code             (totp/generate-code secret)})
          (testing "the refused request leaves the enrollment unconfirmed"
            (is (=? {:confirmed_at nil}
                    (t2/select-one :model/AuthIdentity :user_id (mt/user->id :rasta) :provider "totp")))))
        (finally
          (t2/update! :model/User :id (mt/user->id :rasta) {:is_active true})
          (t2/delete! :model/AuthIdentity :user_id (mt/user->id :rasta) :provider "totp"))))))

(deftest deactivated-user-has-no-code-stored-test
  (with-mfa-enforcement! :optional
    (mt/with-temp [:model/User {user-id :id, :as user} {}
                   :model/AuthIdentity _ {:user_id      user-id
                                          :provider     "totp"
                                          :confirmed_at (t/instant)
                                          :credentials  {:secret (totp/generate-secret)}}]
      (let [sent (atom [])]
        (mt/with-dynamic-fn-redefs [channel.settings/email-configured?   (constantly true)
                                    channel.email/send-message-or-throw! (fn [msg] (swap! sent conj msg))]
          (let [{:keys [challenge_token]} (password-login! user (str "Pw-" (random-uuid)))]
            (testing "a user deactivated after the password step has no emailed code stored"
              (set-active! user-id false)
              (mt/client :post 401 "session/mfa/send-email-otp" {:challenge_token challenge_token})
              (is (nil? (get-in (totp-row user-id) [:credentials :email_otp])))
              (is (= 0 (count @sent))))
            (testing "the same token stores and sends a code while the user is active"
              (set-active! user-id true)
              (mt/client :post 200 "session/mfa/send-email-otp" {:challenge_token challenge_token})
              (is (=? {:hash string?} (get-in (totp-row user-id) [:credentials :email_otp])))
              (is (= 1 (count @sent))))))))))

(deftest user-deactivated-after-token-check-is-not-emailed-a-code-test
  (with-mfa-enforcement! :optional
    (mt/with-temp [:model/User {user-id :id, :as user} {}
                   :model/AuthIdentity _ {:user_id      user-id
                                          :provider     "totp"
                                          :confirmed_at (t/instant)
                                          :credentials  {:secret (totp/generate-secret)}}]
      (let [sent  (atom [])
            send! (fn [expected-status challenge-token]
                    (mt/client :post expected-status "session/mfa/send-email-otp" {:challenge_token challenge-token}))]
        (mt/with-dynamic-fn-redefs [channel.settings/email-configured?   (constantly true)
                                    channel.email/send-message-or-throw! (fn [msg] (swap! sent conj msg))]
          (let [{:keys [challenge_token]} (password-login! user (str "Pw-" (random-uuid)))]
            (testing "a user deactivated between the token check and the send is not emailed a code"
              ;; the endpoint asks this after it has verified the token
              (mt/with-dynamic-fn-redefs [channel.settings/email-configured? (fn [] (set-active! user-id false) true)]
                (send! 401 challenge_token))
              (is (false? (t2/select-one-fn :is_active :model/User :id user-id)))
              (is (nil? (get-in (totp-row user-id) [:credentials :email_otp])))
              (is (= 0 (count @sent))))
            (testing "the same token sends a code while the user is active"
              (set-active! user-id true)
              (reset! sent [])
              (send! 200 challenge_token)
              (is (= 1 (count @sent))))))))))

(deftest user-deactivated-after-token-check-is-not-enrolled-test
  (with-mfa-enforcement! :required
    (mt/with-temp [:model/User {user-id :id, :as user} {}
                   :model/User {active-user-id :id, :as active-user} {}]
      (let [original     (mt/original-fn #'auth-identity/provider-string->keyword)
            login        (password-login! user (str "Pw-" (random-uuid)))
            active-login (password-login! active-user (str "Pw-" (random-uuid)))]
        (testing "an active user is enrolled"
          (enroll! 200 active-login)
          (is (some? (:confirmed_at (totp-row active-user-id)))))
        (testing "a user deactivated between the token check and the save is left with an unconfirmed enrollment"
          ;; the endpoint calls this after it has verified the token
          (mt/with-dynamic-fn-redefs [auth-identity/provider-string->keyword (fn [provider]
                                                                               (set-active! user-id false)
                                                                               (original provider))]
            (enroll! 401 login))
          (is (false? (t2/select-one-fn :is_active :model/User :id user-id)))
          (is (= {:confirmed_at nil} (select-keys (totp-row user-id) [:confirmed_at]))))))))

(defn- deactivate-after!
  "`f`, which deactivates the user with `user-id` once it has accepted a code."
  [f user-id]
  (fn [& args]
    (u/prog1 (apply f args)
      (when <>
        (set-active! user-id false)))))

(deftest user-deactivated-after-code-is-accepted-cannot-verify-test
  (with-mfa-enforcement! :optional
    (let [secret (totp/generate-secret)]
      (mt/with-temp [:model/User {user-id :id, :as user} {}
                     :model/AuthIdentity _ {:user_id      user-id
                                            :provider     "totp"
                                            :confirmed_at (t/instant)
                                            :credentials  {:secret secret}}]
        (let [{:keys [challenge_token]} (password-login! user (str "Pw-" (random-uuid)))
              original                  (mt/original-fn #'verification/verify-attempt!)]
          (mt/with-dynamic-fn-redefs [verification/verify-attempt! (deactivate-after! original user-id)]
            (mt/client :post 401 "session/mfa/verify" {:challenge_token challenge_token
                                                       :code            (totp/generate-code secret)}))
          (testing "the code was accepted before the user was deactivated"
            (is (false? (t2/select-one-fn :is_active :model/User :id user-id))))
          (testing "no session is created"
            (is (= 0 (session-count user-id)))))))))

(deftest user-deactivated-after-enrollment-is-saved-gets-no-session-test
  (with-mfa-enforcement! :required
    (mt/with-temp [:model/User {user-id :id, :as user} {}]
      (let [login    (password-login! user (str "Pw-" (random-uuid)))
            original (mt/original-fn #'enrollment/confirm-enrollment!)]
        (mt/with-dynamic-fn-redefs [enrollment/confirm-enrollment! (deactivate-after! original user-id)]
          (enroll! 401 login))
        (testing "the code was accepted before the user was deactivated"
          (is (false? (t2/select-one-fn :is_active :model/User :id user-id))))
        (testing "no session is created"
          (is (= 0 (session-count user-id))))))))

(deftest enrollment-at-login-test
  (with-mfa-enforcement! :required
    (mt/with-temp [:model/User {user-id :id, :as user} {}]
      (let [login (password-login! user (str "Pw-" (random-uuid)))]
        (testing "a right code returns the recovery codes and a session"
          (is (=? {:id string?, :recovery_codes #(= 10 (count (set %)))}
                  (enroll! 200 login))))
        (is (some? (:confirmed_at (totp-row user-id))))
        (is (= 1 (session-count user-id)))))))

(deftest enrollment-at-login-without-remember-test
  (with-mfa-enforcement! :required
    (mt/with-temp [:model/User user {}]
      (let [{:keys [enrollment_token secret]} (password-login! user (str "Pw-" (random-uuid)))]
        (testing "a right code returns the recovery codes and a session when the request has no `remember`"
          (is (=? {:id string?, :recovery_codes #(= 10 (count (set %)))}
                  (mt/client :post 200 "session/mfa/enroll" {:enrollment_token enrollment_token
                                                             :code             (totp/generate-code secret)}))))))))

(deftest mfa-endpoints-refuse-tokens-for-other-purpose-test
  (let [secret (totp/generate-secret)
        sent   (atom [])]
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured?   (constantly true)
                                channel.email/send-message-or-throw! (fn [msg] (swap! sent conj msg))]
      (with-mfa-enforcement! :optional
        (mt/with-temp [:model/User {user-id :id} {}
                       :model/AuthIdentity _ {:user_id      user-id
                                              :provider     "totp"
                                              :confirmed_at (t/instant)
                                              :credentials  {:secret secret}}]
          (let [challenge  (session.challenge/issue-challenge-token user-id :provider/password)
                enrollment (session.challenge/issue-enrollment-token user-id :provider/password)
                row        (totp-row user-id)]
            (testing "/mfa/send-email-otp refuses an enrollment token"
              (mt/client :post 401 "session/mfa/send-email-otp" {:challenge_token enrollment})
              (is (= 0 (count @sent)))
              (is (= row (totp-row user-id))))
            (testing "/mfa/verify refuses an enrollment token"
              (mt/client :post 401 "session/mfa/verify" {:challenge_token enrollment
                                                         :code            (totp/generate-code secret)})
              (is (= 0 (session-count user-id)))
              (is (= row (totp-row user-id))))
            (testing "both accept a challenge token"
              (mt/client :post 200 "session/mfa/send-email-otp" {:challenge_token challenge})
              (is (= 1 (count @sent)))
              (mt/client :post 200 "session/mfa/verify" {:challenge_token challenge
                                                         :code            (totp/generate-code secret)})
              (is (= 1 (session-count user-id)))))))
      (with-mfa-enforcement! :required
        (mt/with-temp [:model/User {user-id :id} {}
                       :model/AuthIdentity _ {:user_id     user-id
                                              :provider    "totp"
                                              :credentials {:secret secret}}]
          (let [row (totp-row user-id)]
            (testing "/mfa/enroll refuses a challenge token"
              (enroll! 401 {:enrollment_token (session.challenge/issue-challenge-token user-id :provider/password)
                            :secret           secret})
              (is (= 0 (session-count user-id)))
              (is (= row (totp-row user-id))))
            (testing "/mfa/enroll accepts an enrollment token"
              (enroll! 200 {:enrollment_token (session.challenge/issue-enrollment-token user-id :provider/password)
                            :secret           secret})
              (is (= 1 (session-count user-id))))))))))

(deftest mfa-functions-refuse-unproven-tokens-test
  (mt/with-premium-features #{:multi-factor-auth}
    (let [user-id    (mt/user->id :rasta)
          challenge  (session.challenge/verify-token (session.challenge/issue-challenge-token user-id :provider/password)
                                                     "mfa-challenge")
          enrollment (session.challenge/verify-token (session.challenge/issue-enrollment-token user-id :provider/password)
                                                     "mfa-enrollment")]
      (doseq [[label f wrong-purpose right-purpose] [["verify" #(mfa.core/verify-second-factor! % "000000") enrollment challenge]
                                                     ["enroll" #(mfa.core/confirm-enrollment! % "000000") challenge enrollment]
                                                     ["send"   mfa.core/send-mfa-email-otp! enrollment challenge]]]
        (testing (str label " refuses a token for the other purpose")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected a verified MFA login token" (f wrong-purpose))))
        (testing (str label " refuses a plain map of the right claims")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Expected a verified MFA login token"
                                (f (into {} right-purpose)))))))))

(deftest deactivated-user-cannot-verify-test
  (with-enrolled-rasta! [secret]
    (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
      (t2/update! :model/User :id (mt/user->id :rasta) {:is_active false})
      (try
        (testing "a challenge token does not outlive the account: deactivated mid-challenge gets the same 401 as a bad token"
          (mt/client :post 401 "session/mfa/verify"
                     {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)}))
        (finally
          (t2/update! :model/User :id (mt/user->id :rasta) {:is_active true}))))))

(deftest successful-verify-does-not-count-toward-throttle-test
  (with-enrolled-rasta! [secret]
    (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
      (is (=? {:id string?}
              (mt/client :post 200 "session/mfa/verify"
                         {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)})))
      (testing "only failures count — a busy legitimate user is never throttled by their own logins"
        (is (empty? @(:attempts (@#'api.session/verify-throttlers :user-id))))))))

(deftest verify-throttled-test
  (with-enrolled-rasta! [secret]
    (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
      (testing "6-digit codes need brute-force limits: repeated failures throttle the user"
        (dotimes [_ 5]
          (mt/client :post 401 "session/mfa/verify" {:challenge_token (:challenge_token resp) :code (wrong-code secret)}))
        (let [resp' (mt/client :post 400 "session/mfa/verify" {:challenge_token (:challenge_token resp) :code (wrong-code secret)})]
          (is (re-find #"Too many attempts!" (str resp'))))))))

(deftest enforcement-survives-license-lapse-test
  (with-enrolled-rasta! [secret]
    (mt/with-premium-features #{}
      (testing "an enrolled user is still challenged, and can still complete verification, with no token features"
        (let [resp (mt/client :post 200 "session" (mt/user->credentials :rasta))]
          (is (true? (:mfa_required resp)))
          (is (=? {:id string?}
                  (mt/client :post 200 "session/mfa/verify"
                             {:challenge_token (:challenge_token resp) :code (totp/generate-code secret)}))))))))

(deftest recovery-code-login-test
  (with-enrolled-rasta! [_secret]
    (let [[code & _] (enrollment/reset-recovery-codes! (mt/user->id :rasta))
          resp       (mt/client :post 200 "session" (mt/user->credentials :rasta))]
      (testing "a recovery code completes the two-step login in place of a TOTP code"
        (is (=? {:id string?}
                (mt/client :post 200 "session/mfa/verify" {:challenge_token (:challenge_token resp) :code code}))))
      (testing "single-use: the same recovery code is dead afterwards"
        (let [resp' (mt/client :post 200 "session" (mt/user->credentials :rasta))]
          (mt/client :post 401 "session/mfa/verify" {:challenge_token (:challenge_token resp') :code code}))))))

(deftest regenerate-recovery-codes-endpoint-test
  (with-enrolled-rasta! [secret]
    (let [user-id           (mt/user->id :rasta)
          [c1 & _]          (enrollment/reset-recovery-codes! user-id)
          login             (mt/client :post 200 "session" (mt/user->credentials :rasta))
          {session-key :id} (mt/client :post 200 "session/mfa/verify" {:challenge_token (:challenge_token login)
                                                                       :code      (totp/generate-code secret)})]
      (testing "requires a session"
        (mt/client :post 401 "ee/mfa/recovery-codes" {:code c1}))
      (testing "requires a fresh second factor, not just the session"
        (mt/client session-key :post 400 "ee/mfa/recovery-codes" {:code "000000"}))
      (testing "an unused recovery code re-auths; the whole old set is then invalid"
        (let [resp (mt/client session-key :post 200 "ee/mfa/recovery-codes" {:code c1})]
          (is (= 10 (count (:recovery_codes resp))))
          (is (false? (boolean (verification/verify-attempt! user-id c1 nil)))
              "the re-auth code was consumed with the rest of the old set"))))))

(deftest password-reset-issues-no-session-test
  (mt/with-premium-features #{:multi-factor-auth}
    (doseq [[label enforcement deadline] [["enrolled and :optional"              :optional nil]
                                          ["enrolled and :required, no deadline" :required nil]
                                          ["enrolled and :required, deadline past"
                                           :required (t/minus (t/offset-date-time) (t/days 12))]
                                          ["enrolled and :required, deadline in the future"
                                           :required (t/plus  (t/offset-date-time) (t/days 12))]]]
      (mt/with-temporary-setting-values [mfa-enforcement          enforcement
                                         mfa-requirement-deadline deadline]
        (mt/with-model-cleanup [:model/AuthIdentity]
          (mt/with-temp [:model/User {user-id :id, email :email} {}]
            (t2/insert! :model/AuthIdentity {:user_id      user-id
                                             :provider     "totp"
                                             :confirmed_at (t/instant)
                                             :credentials  {:secret (totp/generate-secret)}})
            (let [new-password (str "New-" (random-uuid))
                  resp         (mt/client :post 200 "session/reset_password"
                                          {:token    (auth-identity/create-password-reset! user-id)
                                           :password new-password})]
              (testing label
                (testing "the password change succeeds but no session is issued — the user logs in through the gate"
                  (is (true? (:success resp)))
                  (is (nil? (:session_id resp))))
                (testing "the new password works through the normal, gated login"
                  (let [login (mt/client :post 200 "session" {:username email :password new-password})]
                    (is (true? (:mfa_required login)))))))))))))

(deftest password-reset-when-required-and-unenrolled-issues-no-session-test
  (mt/with-premium-features #{:multi-factor-auth}
    (doseq [[label enforcement deadline] [["unenrolled and :required, no deadline" :required nil]
                                          ["unenrolled and :required, deadline past"
                                           :required (t/minus (t/offset-date-time) (t/days 12))]]]
      (mt/with-temporary-setting-values [mfa-enforcement          enforcement
                                         mfa-requirement-deadline deadline]
        (mt/with-temp [:model/User {user-id :id, email :email} {}]
          (let [new-password (str "New-" (random-uuid))
                resp         (mt/client :post 200 "session/reset_password"
                                        {:token    (auth-identity/create-password-reset! user-id)
                                         :password new-password})]
            (testing label
              (testing "the password change succeeds but no session is issued — the user logs in through the gate"
                (is (true? (:success resp)))
                (is (nil? (:session_id resp))))
              (testing "the new password works through the normal, gated login"
                (let [login (mt/client :post 200 "session" {:username email :password new-password})]
                  (is (true? (:mfa_enrollment login))))))))))))
