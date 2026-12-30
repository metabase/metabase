(ns metabase.session.api-test
  "Tests for /api/session"
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.channel.settings :as channel.settings]
   [metabase.driver.h2 :as h2]
   [metabase.request.core :as request]
   [metabase.request.settings :as request.settings]
   [metabase.session.api :as api.session]
   [metabase.session.models.session :as session]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.settings.models.setting]
   [metabase.sso.core :as sso]
   [metabase.sso.ldap :as ldap]
   [metabase.sso.ldap-test-util :as ldap.test]
   [metabase.sso.ldap.default-implementation]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.schema :as ms]
   [metabase.util.password :as u.password]
   [metabase.util.string :as string]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; one of the tests below compares the way properties for the H2 driver are translated, so we need to make sure it's
;; loaded
(comment h2/keep-me)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- reset-throttlers []
  (doseq [throttler (vals @#'api.session/login-throttlers)]
    (reset! (:attempts throttler) nil))
  (reset! (:attempts (var-get #'api.session/reset-password-throttler)) nil))

(use-fixtures :each (fn [f] (reset-throttlers) (f)))

(def ^:private SessionResponse
  [:map
   [:id ms/UUIDString]])

(def ^:private session-cookie request/metabase-session-cookie)

(deftest login-basic-test
  (testing "POST /api/session - basic login works"
    (is (malli= SessionResponse
                (mt/client :post 200 "session" (mt/user->credentials :rasta))))))

(deftest login-mixed-case-email-test
  (testing "POST /api/session - login with email of mixed case"
    (let [creds    (update (mt/user->credentials :rasta) :username u/upper-case-en)
          response (mt/client :post 200 "session" creds)]
      (is (malli= SessionResponse
                  response)))))

(deftest login-records-history-test
  (testing "POST /api/session - login records a LoginHistory item"
    (let [creds    (update (mt/user->credentials :rasta) :username u/upper-case-en)
          response (mt/client :post 200 "session" creds)]
      (is (malli= [:map
                   [:id                 ms/PositiveInt]
                   [:timestamp          (ms/InstanceOfClass java.time.OffsetDateTime)]
                   [:user_id            [:= (mt/user->id :rasta)]]
                   [:device_id          ms/UUIDString]
                   [:device_description ms/NonBlankString]
                   [:ip_address         ms/NonBlankString]
                   [:active             [:= true]]]
                  (t2/select-one :model/LoginHistory :user_id (mt/user->id :rasta), :session_id (t2/select-one-fn :id :model/Session :key_hashed (session/hash-session-key (:id response)))))))))

(deftest login-remember-me-sets-max-age-test
  (testing "POST /api/session - 'remember me' checkbox sets Max-Age attribute on session cookie"
    (let [body (assoc (mt/user->credentials :rasta) :remember true)
          response (mt/client-real-response :post 200 "session" body)]
      (is (get-in response [:cookies session-cookie :expires])))))

(deftest login-remember-me-false-no-max-age-test
  (testing "POST /api/session - 'remember me' false does not set Max-Age attribute"
    (let [body (assoc (mt/user->credentials :rasta) :remember false)
          response (mt/client-real-response :post 200 "session" body)]
      (is (nil? (get-in response [:cookies session-cookie :expires]))))))

(deftest login-failure-logging-test
  (testing "POST /api/session failure should log an error (#14317)"
    (mt/with-temp [:model/User user]
      (mt/with-log-messages-for-level [messages :error]
        (is (=? {:specific-errors {:username ["missing required key, received: nil"]}}
                (mt/client :post 400 "session" {:email (:email user), :password "wooo"})))
        (is (=? {:level :error, :e clojure.lang.ExceptionInfo, :message "Authentication endpoint error"}
                (or (->> (messages)
                         ;; geojson can throw errors and we want the authentication error
                         ;;
                         ;; TODO -- huh? geojson???? -- Cam
                         (m/find-first #(= (:message %) "Authentication endpoint error")))
                    ["no matching message:" (messages)])))))))

(deftest login-validation-username-required-test
  (testing "POST /api/session - username is required"
    (is (=? {:errors {:username "value must be a non-blank string."}}
            (mt/client :post 400 "session" {})))))

(deftest login-validation-password-required-test
  (testing "POST /api/session - password is required"
    (is (=? {:errors {:password "value must be a non-blank string."}}
            (mt/client :post 400 "session" {:username "anything@metabase.com"})))))

(deftest login-validation-inactive-user-test
  (testing "POST /api/session - inactive user cannot login"
    (is (=? {:errors {:_error "Your account is disabled."}}
            (mt/client :post 401 "session" (mt/user->credentials :trashbird))))))

(deftest login-validation-password-check-test
  (testing "POST /api/session - incorrect password fails"
    (is (=? {:errors {:password "did not match stored password"}}
            (mt/client :post 401 "session" (-> (mt/user->credentials :rasta)
                                               (assoc :password "something else")))))))

(defmacro ^:private with-password-login-disabled!
  "Run `body` with Google Sign-In enabled and password login disabled."
  [& body]
  `(mt/with-premium-features #{:disable-password-login}
     (mt/with-temporary-setting-values [~'google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                        ~'google-auth-enabled   true
                                        ~'enable-password-login false]
       ~@body)))

(defn- do-with-each-throttling-mode!
  "Call `thunk` with session throttling on, then off, with fresh throttlers each time."
  [thunk]
  (doseq [throttling-disabled? [false true]]
    (testing (str "throttling-disabled? " throttling-disabled?)
      (with-redefs [api.session/throttling-disabled? throttling-disabled?]
        (reset-throttlers)
        (thunk)))))

(deftest login-password-disabled-same-response-for-any-password-test
  (testing "POST /api/session with password login disabled answers a right, a wrong and an unknown login alike"
    (mt/with-temp [:model/User {email :email, user-id :id} {}]
      (auth-identity/set-password! user-id "rightPassUP12!!")
      (with-password-login-disabled!
        (do-with-each-throttling-mode!
         (fn []
           (doseq [[username password] [[email "rightPassUP12!!"]
                                        [email "wrongPassUP12!!"]
                                        ["no-such-user@metabase.test" "rightPassUP12!!"]]]
             (testing (str username " " password)
               (is (= {:errors {:password "did not match, or password login is disabled"}}
                      (mt/client :post 401 "session" {:username username, :password password})))))))))))

(defn- original-fn
  "The definition of `a-var` with no dynamic redef in scope."
  [a-var]
  (or (::dynamic-redefs/original (meta a-var)) @a-var))

(deftest login-password-disabled-skips-password-check-test
  (testing "POST /api/session with password login disabled refuses a login without checking its password"
    (mt/with-temp [:model/User {email :email, user-id :id} {}]
      (auth-identity/set-password! user-id "rightPassUP12!!")
      (let [checks          (atom 0)
            verify-password (original-fn #'u.password/verify-password)]
        (mt/with-dynamic-fn-redefs [u.password/verify-password (fn [& args]
                                                                 (swap! checks inc)
                                                                 (apply verify-password args))]
          (testing "control: with password login enabled, the login checks the password"
            (mt/client :post 200 "session" {:username email, :password "rightPassUP12!!"})
            (is (= 1 @checks)))
          (reset! checks 0)
          (with-password-login-disabled!
            (mt/client :post 401 "session" {:username email, :password "rightPassUP12!!"})
            (is (zero? @checks))))))))

(deftest login-throttling-test
  (testing (str "Test that people get blocked from attempting to login if they try too many times (Check that"
                " throttling works at the API level -- more tests in the throttle library itself:"
                " https://github.com/metabase/throttle)")
    (let [login (fn []
                  (-> (mt/client :post 401 "session" {:username "fakeaccount3000@metabase.com", :password "toucans"})
                      :errors
                      :username))]
      ;; attempt to log in 10 times
      (dorun (repeatedly 10 login))
      (testing "throttling should now be triggered"
        (is (re= #"^Too many attempts! You must wait \d+ seconds before trying again\.$"
                 (login))))
      (testing "Error should be logged (#14317)"
        (mt/with-log-messages-for-level [messages :error]
          (login)
          (is (=? {:level :error, :e clojure.lang.ExceptionInfo, :message "Authentication endpoint error"}
                  (first (messages))))))
      (is (re= #"^Too many attempts! You must wait \d+ seconds before trying again\.$"
               (login))
          "Trying to login immediately again should still return throttling error"))))

(defn- send-login-request [username & [{:or {} :as headers}]]
  (try
    (http/post (client/build-url "session" {})
               {:form-params {"username" username,
                              "password" "incorrect-password"}
                :content-type :json
                :headers headers})
    (catch clojure.lang.ExceptionInfo e
      (ex-data e))))

(defn- cleaned-throttlers [var-symbol ks]
  (let [throttlers (var-get var-symbol)
        clean-key  (fn [m k] (assoc-in m [k :attempts] (atom '())))]
    (reduce clean-key throttlers ks)))

(deftest failure-threshold-throttling-test
  (testing "Test that source based throttling kicks in after the login failure threshold (50) has been reached"
    (with-redefs [api.session/login-throttlers          (cleaned-throttlers #'api.session/login-throttlers
                                                                            [:username :ip-address])
                  request.settings/source-address-header (constantly "x-forwarded-for")]
      (dotimes [n 50]
        (let [response    (send-login-request (format "user-%d" n)
                                              {"x-forwarded-for" "10.1.2.3"})
              status-code (:status response)]
          (assert (= status-code 401) (str "Unexpected response status code:" status-code))))
      (let [error (fn []
                    (-> (send-login-request "last-user" {"x-forwarded-for" "10.1.2.3"})
                        :body
                        json/decode
                        (get-in ["errors" "username"])))]
        (is (re= #"^Too many attempts! You must wait \d+ seconds before trying again\.$"
                 (error)))
        (is (re= #"^Too many attempts! You must wait \d+ seconds before trying again\.$"
                 (error)))))))

(deftest failure-threshold-per-request-source
  (testing "The same as above, but ensure that throttling is done on a per request source basis."
    (with-redefs [api.session/login-throttlers          (cleaned-throttlers #'api.session/login-throttlers
                                                                            [:username :ip-address])
                  request.settings/source-address-header (constantly "x-forwarded-for")]
      (dotimes [n 50]
        (let [response    (send-login-request (format "user-%d" n)
                                              {"x-forwarded-for" "10.1.2.3"})
              status-code (:status response)]
          (assert (= status-code 401) (str "Unexpected response status code:" status-code))))
      (dotimes [n 40]
        (let [response    (send-login-request (format "round2-user-%d" n)) ; no x-forwarded-for
              status-code (:status response)]
          (assert (= status-code 401) (str "Unexpected response status code:" status-code))))
      (let [error (fn []
                    (-> (send-login-request "last-user" {"x-forwarded-for" "10.1.2.3"})
                        :body
                        json/decode
                        (get-in ["errors" "username"])))]
        (is (re= #"^Too many attempts! You must wait 1\d seconds before trying again\.$"
                 (error)))
        (is (re= #"^Too many attempts! You must wait 4\d seconds before trying again\.$"
                 (error)))))))

(deftest login-username-throttle-key-is-case-normalized-test
  (testing "case-variants of the same username share one throttle budget, not one each"
    (with-redefs [api.session/login-throttlers (cleaned-throttlers #'api.session/login-throttlers
                                                                   [:username :ip-address])]
      (let [email        (:username (mt/user->credentials :rasta))
            wrong-login! (fn [username]
                           (mt/client :post 401 "session" {:username username, :password "not-the-password"}))]
        ;; exhaust the per-username budget (10) by alternating case-variants of the same address
        (dotimes [_ 5] (wrong-login! (u/lower-case-en email)))
        (dotimes [_ 5] (wrong-login! (u/upper-case-en email)))
        (testing "budget is shared across case-variants, so the 11th attempt against any variant is throttled"
          (is (re= #"^Too many attempts! You must wait \d+ seconds before trying again\.$"
                   (:username (:errors (wrong-login! email))))))))))

(deftest logout-test
  (testing "DELETE /api/session"
    (testing "Test that logout 404s if there is no session key supplied"
      (client/client :delete 404 "session"))
    (testing "Test that we can logout"
      ;; clear out cached session tokens so next time we make an API request it log in & we'll know we have a valid
      ;; Session
      (test.users/clear-cached-session-tokens!)
      (let [session-key        (client/authenticate (test.users/user->credentials :rasta))
            session-key-hashed (session/hash-session-key session-key)
            login-history-id (t2/select-one-pk :model/LoginHistory :session_id (t2/select-one-pk :model/Session :key_hashed session-key-hashed))]
        (testing "LoginHistory should have been recorded"
          (is (integer? login-history-id)))
        ;; Ok, calling the logout endpoint should delete the Session in the DB. Don't worry, `test-users` will log back
        ;; in on the next API call
        (client/client session-key :delete 204 "session")
        ;; check whether it's still there -- should be GONE
        (is (= nil
               (t2/select-one :model/Session :key_hashed session-key-hashed)))
        (testing "LoginHistory item should still exist, but session_id should be set to nil (active = false)"
          (is (malli= [:map
                       [:id                 ms/PositiveInt]
                       [:timestamp          (ms/InstanceOfClass java.time.OffsetDateTime)]
                       [:user_id            [:= (mt/user->id :rasta)]]
                       [:device_id          ms/UUIDString]
                       [:device_description ms/NonBlankString]
                       [:ip_address         ms/NonBlankString]
                       [:active             [:= false]]]
                      (t2/select-one :model/LoginHistory :id login-history-id))))))))

(deftest forgot-password-initiate-reset-test
  (testing "POST /api/session/forgot_password - initiate password reset"
    (with-redefs [api.session/forgot-password-impl
                  (let [orig @#'api.session/forgot-password-impl]
                    (fn [& args] (u/deref-with-timeout (apply orig args) 1000)))]
      (mt/with-fake-inbox
        (letfn [(reset-fields-set? []
                  (boolean (t2/select-one :model/AuthIdentity :user_id (mt/user->id :rasta)
                                          :provider "emailed-secret-password-reset")))]
          (t2/delete! :model/AuthIdentity :user_id (mt/user->id :rasta) :provider "emailed-secret-password-reset")
          (assert (not (reset-fields-set?)))
          (is (= nil
                 (mt/user-http-request :rasta :post 204 "session/forgot_password"
                                       {:email (:username (mt/user->credentials :rasta))}))
              "Request should return no content")
          (is (true?
               (reset-fields-set?))
              "the password-reset AuthIdentity should be created")
          (is (mt/received-email-subject? :rasta #"Password Reset")))))))

(deftest forgot-password-uses-site-url-test
  (testing "POST /api/session/forgot_password - uses site-url in email"
    (with-redefs [api.session/forgot-password-impl
                  (let [orig @#'api.session/forgot-password-impl]
                    (fn [& args] (u/deref-with-timeout (apply orig args) 1000)))]
      (let [my-url "abcdefghij"]
        (mt/with-temporary-setting-values [site-url my-url]
          (mt/with-fake-inbox
            (mt/user-http-request :rasta :post 204 "session/forgot_password"
                                  {:email (:username (mt/user->credentials :rasta))})
            (is (mt/received-email-body? :rasta (re-pattern my-url)))))))))

(deftest forgot-password-email-required-test
  (testing "POST /api/session/forgot_password - email is required"
    (is (=? {:errors {:email "value must be a valid email address."}}
            (mt/client :post 400 "session/forgot_password" {})))))

(deftest forgot-password-email-not-found-test
  (testing "POST /api/session/forgot_password - email not found returns 204"
    (is (= nil
           (mt/client :post 204 "session/forgot_password" {:email "not-found@metabase.com"})))))

(deftest forgot-password-throttle-is-case-insensitive-test
  (testing "POST /api/session/forgot_password - the per-email throttle treats casing variants as one address"
    (let [forgot (fn [email] (:status (mt/client-full-response :post "session/forgot_password" {:email email})))]
      (dotimes [_ 3]
        (is (= 204 (forgot "user@metabase.com"))))
      (testing "a different casing of the same address shares the now-exhausted bucket"
        (is (= 400 (forgot "User@metabase.com")))
        (is (= 400 (forgot "USER@METABASE.COM")))))))

(deftest forgot-password-google-sso-enabled-test
  (testing "POST /api/session/forgot_password - Google SSO user cannot reset when Google SSO enabled"
    (with-redefs [api.session/forgot-password-impl
                  (let [orig @#'api.session/forgot-password-impl]
                    (fn [& args] (u/deref-with-timeout (apply orig args) 1000)))]
      (mt/with-temp [:model/User g-user {:first_name "g"
                                         :last_name "user"
                                         :email "g-user@gmail.com"
                                         :sso_source :google}]
        (let [my-url "abcdefghij"]
          (mt/with-temporary-setting-values [site-url my-url
                                             google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled true]
            (mt/with-fake-inbox
              (mt/user-http-request g-user :post 204 "session/forgot_password"
                                    {:email (:email g-user)})
              (is (mt/received-email-body?
                   (:email g-user)
                   (re-pattern "You're using Google to log in to"))))))))))

(deftest forgot-password-google-sso-disabled-test
  (testing "POST /api/session/forgot_password - Google SSO user can reset when Google SSO disabled"
    (with-redefs [api.session/forgot-password-impl
                  (let [orig @#'api.session/forgot-password-impl]
                    (fn [& args] (u/deref-with-timeout (apply orig args) 1000)))]
      (mt/with-temp [:model/User g-user {:first_name "g"
                                         :last_name "user"
                                         :email "g-user@gmail.com"
                                         :sso_source :google}]
        (let [my-url "abcdefghij"]
          (mt/with-temporary-setting-values [site-url my-url
                                             google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled false]
            (mt/with-fake-inbox
              (mt/user-http-request g-user :post 204 "session/forgot_password"
                                    {:email (:email g-user)})
              (is (mt/received-email-body?
                   (:email g-user)
                   (re-pattern "Click the button below to reset the password"))))))))))

(deftest forgot-password-event-test
  (mt/with-premium-features #{:audit-app}
    (with-redefs [api.session/forgot-password-impl
                  (let [orig @#'api.session/forgot-password-impl]
                    (fn [& args] (u/deref-with-timeout (apply orig args) 1000)))]
      (mt/with-model-cleanup [:model/User]
        (testing "Test that forgot password event is logged."
          (mt/client :post 204 "session/forgot_password"
                     {:email (:username (mt/user->credentials :rasta))})
          (let [rasta-id (mt/user->id :rasta)]
            (is (=? {:topic    :password-reset-initiated
                     :model_id rasta-id
                     :model    "User"
                     :details  {:token (auth-identity/reset-token-hash rasta-id)}}
                    (mt/latest-audit-log-entry :password-reset-initiated rasta-id)))))))))

(deftest forgot-password-throttling-test
  (testing "Test that email based throttling kicks in after the login failure threshold (3) has been reached"
    (letfn [(send-password-reset! [& [expected-status & _more]]
              (mt/client :post (or expected-status 204) "session/forgot_password" {:email "not-found@metabase.com"}))]
      (with-redefs [api.session/forgot-password-throttlers (cleaned-throttlers #'api.session/forgot-password-throttlers
                                                                               [:email :ip-address])]
        (dotimes [_ 3]
          (send-password-reset!))
        (let [error (fn []
                      (-> (send-password-reset! 400)
                          :errors
                          :email))]
          (is (= "Too many attempts! You must wait 15 seconds before trying again."
                 (error)))
          ;;`throttling/check` gives 15 in stead of 42
          (is (= "Too many attempts! You must wait 15 seconds before trying again."
                 (error))))))))

(deftest forgot-password-email-throttle-window-is-hour-scale-test
  (testing "forgot-password email throttle window is an hour, not 1000ms"
    (is (= (* 1000 60 60)
           (:attempt-ttl-ms (@#'api.session/forgot-password-throttlers :email))))))

(deftest reset-password-with-token-test
  (testing "POST /api/session/reset_password - reset password from token and verify token removed"
    (mt/with-fake-inbox
      (let [password {:old "password"
                      :new "whateverUP12!!"}]
        (mt/with-temp [:model/User {:keys [email id]} {}]
          (auth-identity/set-password! id (:old password))
          (let [token (auth-identity/create-password-reset! id)
                creds {:old {:password (:old password)
                             :username email}
                       :new {:password (:new password)
                             :username email}}]
            (mt/client :post 200 "session" (:old creds))
            (is (=? {:session_id string/valid-uuid?
                     :success    true}
                    (mt/client :post 200 "session/reset_password" {:token    token
                                                                   :password (:new password)})))
            (is (= {:errors {:password "did not match stored password"}}
                   (mt/client :post 401 "session" (:old creds))))
            (is (malli= SessionResponse
                        (mt/client :post 200 "session" (:new creds))))
            (is (nil? (t2/select-one :model/AuthIdentity
                                     :user_id id :provider "emailed-secret-password-reset"))
                "the reset token is removed once the password has been set")))))))

(deftest reset-password-throttling-test
  (testing "POST /api/session/reset_password - endpoint is throttled"
    (let [try!      (fn []
                      (try
                        (http/post (client/build-url "session/reset_password" {})
                                   {:form-params {"token" (str (random-uuid))
                                                  "password" (str (random-uuid))}
                                    :content-type :json})
                        ::succeeded
                        (catch Exception e
                          (or (some-> (ex-data e) :body json/decode+kw)
                              ::unknown-error))))
          responses (into [] (repeatedly 30 try!))]
      (is (nil? (some #{::succeeded ::unknown-error} responses)))
      (is (every? (comp :password :errors) responses))
      (is (some (comp #(re-find #"Invalid reset token" %) :password :errors) responses))
      (is (some (comp #(re-find #"Too many attempts!" %) :password :errors) responses)))))

(deftest reset-password-successful-event-test
  (mt/with-premium-features #{:audit-app}
    (testing "Test that a successful password reset creates the correct event"
      (mt/with-model-cleanup [:model/AuditLog :model/User]
        (mt/with-fake-inbox
          (let [password {:old "password"
                          :new "whateverUP12!!"}]
            (mt/with-temp [:model/User {:keys [id]} {}]
              (t2/update! :model/User :id id {:last_login :%now})
              (let [token       (auth-identity/create-password-reset! id)
                    reset-token (auth-identity/reset-token-hash id)]
                (mt/client :post 200 "session/reset_password" {:token    token
                                                               :password (:new password)})
                (is (= {:topic    :password-reset-successful
                        :user_id  nil
                        :model    "User"
                        :model_id id
                        :details  {:token reset-token}}
                       (mt/latest-audit-log-entry :password-reset-successful id)))))))))))

(deftest reset-password-validation-test
  (testing "POST /api/session/reset_password"
    (testing "Test that token and password are required"
      (is (=? {:errors {:token "value must be a non-blank string."}}
              (mt/client :post 400 "session/reset_password" {})))
      (is (=? {:errors {:password "password is too common."}}
              (mt/client :post 400 "session/reset_password" {:token "anything"}))))

    (testing "Test that malformed token returns 400"
      (is (=? {:errors {:password "Invalid reset token"}}
              (mt/client :post 400 "session/reset_password" {:token    "not-found"
                                                             :password "whateverUP12!!"}))))

    (testing "Test that invalid token returns 400"
      (is (=? {:errors {:password "Invalid reset token"}}
              (mt/client :post 400 "session/reset_password" {:token    "1_not-found"
                                                             :password "whateverUP12!!"}))))

    (testing "Test that an expired token doesn't work"
      (let [uid (mt/user->id :rasta)
            token (auth-identity/create-password-reset! uid)
            ai (t2/select-one :model/AuthIdentity :user_id uid :provider "emailed-secret-password-reset")]
        (t2/update! :model/AuthIdentity :id (:id ai)
                    {:credentials (assoc (:credentials ai) :expires_at (java.time.Instant/ofEpochMilli 0))})
        (is (=? {:errors {:password "Invalid reset token"}}
                (mt/client :post 400 "session/reset_password" {:token    token
                                                               :password "whateverUP12!!"})))))))

(deftest reset-password-cannot-forge-session-via-injected-user-id-test
  (testing "POST /api/session/reset_password - an extra body key is dropped before the handler, not honoured"
    (testing "injected user-id naming an admin"
      (mt/with-temp [:model/User {admin-id :id} {:is_active true, :is_superuser true}]
        (is (=? {:errors {:password "Invalid reset token"}}
                (mt/client :post 400 "session/reset_password"
                           {:token    "garbage"
                            :password "whateverUP12!!"
                            :user-id  admin-id})))
        (is (zero? (t2/count :model/Session :user_id admin-id))
            "no session row may be created for the injected admin")))
    (testing "injected user-id naming a valid, active, non-admin user"
      (mt/with-temp [:model/User {user-id :id} {:is_active true}]
        (is (=? {:errors {:password "Invalid reset token"}}
                (mt/client :post 400 "session/reset_password"
                           {:token    "garbage"
                            :password "whateverUP12!!"
                            :user-id  user-id})))
        (is (zero? (t2/count :model/Session :user_id user-id))
            "no session row may be created for the injected user")))
    (testing "a well-formed token for the victim that fails verification is equally inert"
      (mt/with-temp [:model/User {user-id :id} {:is_active true}]
        (is (=? {:errors {:password "Invalid reset token"}}
                (mt/client :post 400 "session/reset_password"
                           {:token    (str user-id "_" (random-uuid))
                            :password "whateverUP12!!"
                            :user-id  user-id})))
        (is (zero? (t2/count :model/Session :user_id user-id)))))
    (testing "the two declared keys are still accepted, so the rejection is about the extra key only"
      (is (=? {:errors {:password "Invalid reset token"}}
              (mt/client :post 400 "session/reset_password"
                         {:token "garbage" :password "whateverUP12!!"}))))))
(deftest reset-password-injected-user-id-cannot-inject-sql-test
  ;; A `{"raw": "..."}` JSON object decodes to `{:raw "..."}`, which Honey SQL reads as query structure.
  (testing "POST /api/session/reset_password - no body value reaches the User lookup as a non-scalar"
    (mt/with-temp [:model/User {admin-id :id} {:is_active true, :is_superuser true}]
      (let [forged-id "00000000-0000-0000-0000-000000000000"
            ;; the injected SQL would forge a session row directly for the admin, keyed by an id the
            ;; attacker chooses (a UUID, so it satisfies the session-key validity check on later requests)
            evil      {:raw (format (str "1); INSERT INTO core_session (id, user_id, created_at, key_hashed) "
                                         "VALUES ('%s', %d, now(), 'x') --")
                                    forged-id admin-id)}
            ;; The sink spy is the assertion carrying this test. Under the pinned toucan2 the injected
            ;; map is lifted into a parameter, so no stacked SQL is ever generated and the row
            ;; assertions below hold even with the application-level fix reverted — they are a
            ;; backstop against a future toucan2 that inlines the value, not evidence on their own.
            orig-select-one t2/select-one
            sink-args (atom [])]
        (with-redefs [t2/select-one (fn [& args]
                                      (swap! sink-args conj args)
                                      (apply orig-select-one args))]
          ;; status may be 400 (token invalid) either way; the point is the side effect must not happen
          (mt/client :post 400 "session/reset_password"
                     {:token "garbage" :password "whateverUP12!!" :user-id evil}))
        (is (not-any? (fn [args] (some #(and (map? %) (contains? % :raw)) args))
                      @sink-args)
            "no request-body value may reach a Toucan query as a non-scalar")
        ;; Scope the row assertions to what this attack would have written (the attacker-chosen id and
        ;; the targeted admin) rather than a global session count — a global snapshot can flake under
        ;; concurrent session creation and would not prove *this* INSERT ran.
        (is (nil? (t2/select-one :model/Session :id forged-id))
            "no forged session row with the attacker-chosen id may exist")
        (is (zero? (t2/count :model/Session :user_id admin-id))
            "and no session may exist for the targeted admin")))))

(deftest reset-password-injection-cannot-forge-a-usable-session-test
  ;; The end of the exploit, not its precondition: the injected INSERT plants a row whose id is a UUID the
  ;; attacker chose, and `session.id` is an accepted credential. Asserting no row exists says nothing about
  ;; whether the key works.
  (testing "POST /api/session/reset_password - the attacker-chosen session id authenticates nobody"
    (mt/with-temp [:model/User {admin-id :id} {:is_active true, :is_superuser true}]
      (let [forged-key "00000000-0000-0000-0000-000000000000"
            evil       {:raw (format (str "1); INSERT INTO core_session (id, user_id, created_at, key_hashed) "
                                          "VALUES ('%s', %d, now(), 'x') --")
                                     forged-key admin-id)}]
        (mt/client :post 400 "session/reset_password"
                   {:token "garbage" :password "whateverUP12!!" :user-id evil})
        (testing "positive control: a genuine session key presented the same way DOES authenticate"
          ;; Without this, the 401 below is indistinguishable from the key never reaching the auth
          ;; middleware, and the negative assertion would prove nothing.
          (let [real-key (:id (mt/client :post 200 "session" (mt/user->credentials :rasta)))]
            (is (= (mt/user->id :rasta)
                   (:id (mt/client real-key :get 200 "user/current")))
                "the session-key mechanism this test relies on is live")))
        (testing "presenting the attacker-chosen id as a session key authenticates nobody"
          (is (= "Unauthenticated" (mt/client forged-key :get 401 "user/current"))
              "the forged session id must not authenticate, least of all as the targeted superuser"))))))

(deftest reset-password-genuine-token-still-issues-session-test
  (testing "POST /api/session/reset_password - regression guard: a real reset token still resets and issues a session"
    (mt/with-fake-inbox
      (mt/with-temp [:model/User {:keys [email id]} {}]
        (auth-identity/set-password! id "password")
        (let [token (auth-identity/create-password-reset! id)]
          (is (=? {:session_id string/valid-uuid?
                   :success    true}
                  (mt/client :post 200 "session/reset_password" {:token    token
                                                                 :password "whateverUP12!!"})))
          (is (= 1 (t2/count :model/Session :user_id id))
              "a genuine reset must still write exactly one session row")
          (is (malli= SessionResponse
                      (mt/client :post 200 "session" {:username email :password "whateverUP12!!"}))))))))
(deftest reset-password-from-token-invalidates-sessions-test
  (testing "POST /api/session/reset_password deletes the user's existing sessions"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "password")
      (let [session (auth-identity/create-session-with-auth-tracking!
                     user
                     {:device_id "reset-test-device" :embedded false
                      :device_description "Test" :ip_address "127.0.0.1"}
                     :provider/password)
            token   (auth-identity/create-password-reset! (:id user))]
        (is (some? (t2/select-one :model/Session :id (:id session)))
            "sanity check: the session exists before the reset")
        (mt/client :post 200 "session/reset_password" {:token token :password "whateverUP12!!"})
        (is (nil? (t2/select-one :model/Session :id (:id session)))
            "the pre-existing session should be deleted after resetting the password via token")))))

(deftest reset-password-refuses-current-password-test
  (testing "POST /api/session/reset_password refuses, and changes nothing, when the new password is the current one"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "whateverUP12!!")
      (let [token (auth-identity/create-password-reset! (:id user))]
        (is (= {:errors {:password "New password must be different from your current password."}}
               (mt/client :post 400 "session/reset_password" {:token token :password "whateverUP12!!"})))
        (is (some? (t2/select-one :model/AuthIdentity :user_id (:id user) :provider "emailed-secret-password-reset"))
            "the reset token is not consumed, so the user can retry with a different password")
        (is (=? {:success true}
                (mt/client :post 200 "session/reset_password" {:token token :password "somethingElseUP12!!"})))))))

(deftest reset-password-bad-tokens-cost-same-bcrypt-work-test
  (testing "POST /api/session/reset_password and GET /api/session/password_reset_token_valid run the same number of bcrypt checks for every token that gets the same answer"
    (mt/with-temp [:model/User {idle-id :id} {}
                   :model/User {pending-id :id} {}
                   :model/User {expired-id :id} {}
                   :model/User {inactive-id :id} {}]
      (auth-identity/create-password-reset! pending-id)
      (let [expired-token  (auth-identity/create-password-reset! expired-id)
            inactive-token (auth-identity/create-password-reset! inactive-id)
            expired-ai     (t2/select-one :model/AuthIdentity :user_id expired-id :provider "emailed-secret-password-reset")
            checks         (atom 0)
            bcrypt         (original-fn #'u.password/bcrypt-verify)
            invalid-token  {"malformed"           "not-a-token"
                            "zero user id"        "0_abc"
                            "no pending reset"    (str idle-id "_" (random-uuid))
                            "wrong secret"        (str pending-id "_" (random-uuid))
                            "expired"             expired-token}
            cost           (fn [f] (reset! checks 0) (f) @checks)]
        (t2/update! :model/AuthIdentity :id (:id expired-ai)
                    {:credentials (assoc (:credentials expired-ai) :expires_at (t/minus (t/instant) (t/days 1)))})
        (t2/update! :model/User :id inactive-id {:is_active false})
        (mt/with-dynamic-fn-redefs [u.password/bcrypt-verify (fn [token hash] (swap! checks inc) (bcrypt token hash))]
          (testing "reset_password answering Invalid reset token"
            (let [costs (into {} (for [[label token] (assoc invalid-token "deactivated user" inactive-token)]
                                   [label (cost #(is (= {:errors {:password "Invalid reset token"}}
                                                        (mt/client :post 400 "session/reset_password"
                                                                   {:token token :password "SomePassword12!!"}))))]))]
              (is (apply = (vals costs)) (pr-str costs))))
          (testing "password_reset_token_valid answering false"
            (let [costs (into {} (for [[label token] (assoc invalid-token "deactivated user" inactive-token)]
                                   [label (cost #(is (= {:valid false}
                                                        (mt/client :get 200 "session/password_reset_token_valid" :token token))))]))]
              (is (apply = (vals costs)) (pr-str costs)))))))))

(deftest reset-password-changes-nothing-for-deactivated-user-test
  (testing "POST /api/session/reset_password answers like an invalid token, and changes nothing, for a user deactivated after the token was sent"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "currentPassUP12!!")
      (let [token (auth-identity/create-password-reset! (:id user))]
        (t2/update! :model/User :id (:id user) {:is_active false})
        (doseq [password ["currentPassUP12!!" "somethingElseUP12!!"]]
          (testing password
            (is (= {:errors {:password "Invalid reset token"}}
                   (mt/client :post 400 "session/reset_password" {:token token :password password})))))
        (is (:success? (auth-identity/authenticate :provider/password {:email (:email user) :password "currentPassUP12!!"}))
            "the current password still works")
        (is (some? (t2/select-one :model/AuthIdentity :user_id (:id user) :provider "emailed-secret-password-reset"))
            "the reset token is not consumed")))))

(deftest reset-password-compares-against-token-user-after-email-change-test
  (testing "POST /api/session/reset_password compares with the password of the token's user, not of whoever now has the email the token was sent to"
    (mt/with-temp [:model/User user  {:email "reset-owner@metabase.com"}
                   :model/User other {:email "reset-other@metabase.com"}]
      (auth-identity/set-password! (:id user) "ownerPassUP12!!")
      (auth-identity/set-password! (:id other) "otherPassUP12!!")
      (let [token (auth-identity/create-password-reset! (:id user))]
        (t2/update! :model/User :id (:id user) {:email "reset-owner-moved@metabase.com"})
        (t2/update! :model/User :id (:id other) {:email "reset-owner@metabase.com"})
        (is (= {:errors {:password "New password must be different from your current password."}}
               (mt/client :post 400 "session/reset_password" {:token token :password "ownerPassUP12!!"})))
        (is (=? {:success true}
                (mt/client :post 200 "session/reset_password" {:token token :password "otherPassUP12!!"})))))))

(deftest check-reset-token-valid-test
  (testing "GET /session/password_reset_token_valid"
    (testing "Check that a valid, unexpired token returns true"
      (let [token (auth-identity/create-password-reset! (mt/user->id :rasta))]
        (is (= {:valid true}
               (mt/client :get 200 "session/password_reset_token_valid", :token token)))))

    (testing "Check than an made-up token returns false"
      (is (= {:valid false}
             (mt/client :get 200 "session/password_reset_token_valid", :token "ABCDEFG"))))

    (testing "Check that an expired but valid token returns false"
      (let [uid (mt/user->id :rasta)
            token (auth-identity/create-password-reset! uid)
            ai (t2/select-one :model/AuthIdentity :user_id uid :provider "emailed-secret-password-reset")]
        (t2/update! :model/AuthIdentity :id (:id ai)
                    {:credentials (assoc (:credentials ai) :expires_at (java.time.Instant/ofEpochMilli 0))})
        (is (= {:valid false}
               (mt/client :get 200 "session/password_reset_token_valid", :token token)))))))

(deftest reset-token-ttl-hours-test
  (testing "Test reset-token-ttl-hours-test"
    (testing "reset-token-ttl-hours-test is reset to default when not set"
      (mt/with-temp-env-var-value! [mb-reset-token-ttl-hours nil]
        (is (= 48 (setting/get-value-of-type :integer :reset-token-ttl-hours)))))

    (testing "reset-token-ttl-hours-test is set to positive value"
      (mt/with-temp-env-var-value! [mb-reset-token-ttl-hours 36]
        (is (= 36 (setting/get-value-of-type :integer :reset-token-ttl-hours)))))

    (testing "reset-token-ttl-hours-test is set to large positive value"
      (mt/with-temp-env-var-value! [mb-reset-token-ttl-hours (inc Integer/MAX_VALUE)]
        (is (= (inc Integer/MAX_VALUE) (setting/get-value-of-type :integer :reset-token-ttl-hours)))))

    (testing "reset-token-ttl-hours-test is set to zero"
      (mt/with-temp-env-var-value! [mb-reset-token-ttl-hours 0]
        (is (= 0 (setting/get-value-of-type :integer :reset-token-ttl-hours)))))

    (testing "reset-token-ttl-hours-test is set to negative value"
      (mt/with-temp-env-var-value! [mb-reset-token-ttl-hours -1]
        (is (= -1 (setting/get-value-of-type :integer :reset-token-ttl-hours)))))))

(deftest properties-test
  (testing "GET /session/properties"
    (testing "Unauthenticated"
      (is (= (set (keys (setting/user-readable-values-map #{:public :admin-write-public-read})))
             (set (keys (mt/client :get 200 "session/properties"))))))

    (testing "Authenticated normal user"
      (mt/with-test-user :lucky
        (is (= (set (keys (setting/user-readable-values-map #{:public :authenticated :admin-write-public-read})))
               (set (keys (mt/user-http-request :lucky :get 200 "session/properties")))))))

    (testing "Authenticated settings manager"
      (mt/with-test-user :lucky
        (with-redefs [metabase.settings.models.setting/has-advanced-setting-access? (constantly true)]
          (is (= (set (keys (setting/user-readable-values-map #{:public
                                                                :authenticated
                                                                :settings-manager
                                                                :admin-write-public-read})))
                 (set (keys (mt/user-http-request :lucky :get 200 "session/properties"))))))))

    (testing "Authenticated super user"
      (mt/with-test-user :crowberto
        (is (= (set (keys (setting/user-readable-values-map #{:public
                                                              :authenticated
                                                              :settings-manager
                                                              :admin-write-public-read
                                                              :admin})))
               (set (keys (mt/user-http-request :crowberto :get 200 "session/properties")))))))

    (testing "Includes user-local settings"
      (defsetting test-session-api-setting
        "test setting"
        :encryption :no
        :user-local :only
        :type       :string
        :default    "FOO")

      (mt/with-test-user :lucky
        (is (= "FOO"
               (-> (mt/user-http-request :crowberto :get 200 "session/properties")
                   :test-session-api-setting)))))))

(deftest properties-unauthenticated-includes-login-page-auth-settings-test
  (testing "GET /api/session/properties without a session returns the authentication settings the login page reads"
    (let [unauthenticated     (mt/client :get 200 "session/properties")
          login-page-settings #{:enable-password-login
                                :session-cookies
                                :google-auth-client-id
                                :google-auth-enabled
                                :ldap-enabled}]
      (is (= login-page-settings
             (set (keys (select-keys unauthenticated login-page-settings))))))))

(deftest properties-i18n-test
  (testing "GET /session/properties"
    (testing "Setting the X-Metabase-Locale header should result give you properties in that locale"
      (mt/with-mock-i18n-bundles! {"es" {:messages {"Connection String" "Cadena de conexión !"}}}
        (is (= "Cadena de conexión !"
               (-> (mt/client :get 200 "session/properties" {:request-options {:headers {"x-metabase-locale" "es"}}})
                   :engines :h2 :details-fields first :display-name)))))))

(deftest properties-skip-sensitive-test
  (testing "GET /session/properties"
    (testing "don't return the token for admins"
      (is (= nil
             (-> (mt/client :get 200 "session/properties" (mt/user->credentials :crowberto))
                 keys #{:premium-embedding-token}))))
    (testing "don't return the token for non-admins"
      (is (= nil
             (-> (mt/client :get 200 "session/properties" (mt/user->credentials :rasta))
                 keys #{:premium-embedding-token}))))))

(def ^:private stored-slack-app-token "test-slack-app-token-781236542736-GkwFDQoHqzXDVsC6")

(deftest properties-skip-slack-secrets-test
  (mt/with-temporary-raw-setting-values [slack-app-token stored-slack-app-token]
    (testing "GET /session/properties leaves the Slack app token out"
      (testing "for an admin"
        (let [props (mt/user-http-request :crowberto :get 200 "session/properties")]
          (is (not (contains? props :slack-app-token)))
          (is (true? (:slack-app-configured? props)))))
      (testing "for a settings manager"
        (with-redefs [metabase.settings.models.setting/has-advanced-setting-access? (constantly true)]
          (let [props (mt/user-http-request :lucky :get 200 "session/properties")]
            (is (not (contains? props :slack-app-token)))
            (is (true? (:slack-app-configured? props)))))))
    (testing "the bootstrapped page settings leave the Slack app token out"
      (is (not (contains? (setting/user-readable-values-map
                           #{:public :authenticated :settings-manager :admin})
                          :slack-app-token))))
    (testing "Backend code still reads the stored token"
      (is (= stored-slack-app-token
             (channel.settings/unobfuscated-slack-app-token)))))
  (testing "slack-app-configured? is false when no token is stored"
    (mt/with-temporary-raw-setting-values [slack-app-token nil]
      (is (false? (:slack-app-configured? (mt/user-http-request :crowberto :get 200 "session/properties")))))))

(deftest properties-skip-deprecated-slack-token-test
  (mt/with-temporary-raw-setting-values [slack-token "test-slack-token-781236542736-GkwFDQoHqzXDVsD7"]
    (doseq [user [:crowberto :lucky]]
      (testing (str "GET /session/properties leaves the deprecated Slack token out for " user)
        (with-redefs [metabase.settings.models.setting/has-advanced-setting-access? (constantly true)]
          (let [props (mt/user-http-request user :get 200 "session/properties")]
            (is (not (contains? props :slack-token)))
            (is (true? (:slack-bot-configured? props)))))))
    (testing "the bootstrapped page settings leave the deprecated Slack token out"
      (is (not (contains? (setting/user-readable-values-map
                           #{:public :authenticated :settings-manager :admin})
                          :slack-token))))
    (testing "Backend code still reads the stored token"
      (is (= "test-slack-token-781236542736-GkwFDQoHqzXDVsD7"
             (channel.settings/slack-token)))))
  (testing "slack-bot-configured? is false when no token is stored"
    (mt/with-temporary-raw-setting-values [slack-token nil]
      (is (false? (:slack-bot-configured? (mt/user-http-request :crowberto :get 200 "session/properties")))))))

(deftest properties-skip-include-in-list?=false
  (testing "GET /session/properties"
    (testing "don't return the version-info property"
      (is (= nil
             (-> (mt/client :get 200 "session/properties" (mt/user->credentials :crowberto))
                 keys #{:version-info}))))))

;;; ------------------------------------------- TESTS FOR GOOGLE SIGN-IN ---------------------------------------------

(deftest google-auth-remember-test
  (testing "POST /google_auth"
    (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"]
      (mt/with-model-cleanup [:model/User]
        (t2/insert! :model/User (merge  (mt/with-temp-defaults :model/User) {:email "test@metabase.com" :is_active true}))
        (testing "Google auth works with remember me and rasta"
          (with-redefs [http/post (constantly
                                   {:status 200
                                    :body   (str "{\"aud\":\"pretend-client-id.apps.googleusercontent.com\","
                                                 "\"email_verified\":\"true\","
                                                 "\"given_name\":\"test\","
                                                 "\"family_name\":\"user\","
                                                 "\"email\":\"test@metabase.com\"}")})]
            (testing "Test that 'remember me' checkbox sets expiration on session"
              (let [response (mt/client-real-response :post 200 "session/google_auth" {:token "foo" :remember true})]
                (is (some? (get-in response [:cookies session-cookie :expires])) "Session should have expiration set when remember=true"))
              (let [response (mt/client-real-response :post 200 "session/google_auth" {:token "foo" :remember false})]
                (is (nil? (get-in response [:cookies session-cookie :expires])) "Session should not have expiration set when remember=false")))))))))

(deftest google-auth-test
  (testing "POST /google_auth"
    (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"]
      (testing "Google auth works with an active account"
        (mt/with-temp [:model/User {user-id :id} {:email "test@metabase.com"
                                                  :is_active true
                                                  :first_name "last"
                                                  :last_name "luser"}]
          (with-redefs [http/post (constantly
                                   {:status 200
                                    :body   (str "{\"aud\":\"pretend-client-id.apps.googleusercontent.com\","
                                                 "\"email_verified\":\"true\","
                                                 "\"given_name\":\"test\","
                                                 "\"family_name\":\"user\","
                                                 "\"email\":\"test@metabase.com\"}")})]
            (testing "with throttling enabled"
              (is (malli= SessionResponse
                          (mt/client :post 200 "session/google_auth" {:token "foo"})))
              (is (=? {:first_name "test"
                       :last_name "user"}
                      (t2/select-one :model/User :id user-id))))
            (testing "with throttling disabled"
              (with-redefs [api.session/throttling-disabled? true]
                (is (malli= SessionResponse
                            (mt/client :post 200 "session/google_auth" {:token "foo"}))))))))
      (testing "Google auth throws exception for a disabled account"
        (mt/with-temp [:model/User _ {:email "test@metabase.com" :is_active false}]
          (with-redefs [http/post (constantly
                                   {:status 200
                                    :body   (str "{\"aud\":\"pretend-client-id.apps.googleusercontent.com\","
                                                 "\"email_verified\":\"true\","
                                                 "\"given_name\":\"test\","
                                                 "\"family_name\":\"user\","
                                                 "\"email\":\"test@metabase.com\"}")})]
            (is (= {:errors {:_error "Your account is disabled."}}
                   (mt/client :post 401 "session/google_auth" {:token "foo"})))))))))

;;; ------------------------------------------- TESTS FOR LDAP AUTH STUFF --------------------------------------------

(deftest ldap-login-fallback-to-local-test
  (testing "LDAP login - fallback to local for users not in LDAP"
    (ldap.test/with-ldap-server!
      (mt/with-temporary-setting-values [enable-password-login true]
        (is (malli= SessionResponse
                    (mt/client :post 200 "session" (mt/user->credentials :crowberto))))))))

(deftest ldap-login-fallback-disabled-when-password-disabled-test
  (testing "LDAP login - no fallback when password login disabled"
    (ldap.test/with-ldap-server!
      (mt/with-premium-features #{:disable-password-login}
        (mt/with-temporary-setting-values [enable-password-login false]
          (is (= {:errors {:password "did not match, or password login is disabled"}}
                 (mt/client :post 401 "session" (mt/user->credentials :crowberto)))))))))

(defn- ldap-directory-user
  "The directory entry for `username`, or nil when LDAP is disabled, does not find it, or cannot be reached."
  [username]
  (and (sso/ldap-enabled) (u/ignore-exceptions (sso/find-user username))))

(defn- login-status-and-body
  "POST `username` and `password` to /api/session, and return the status and body of the response."
  [username password]
  (try
    (select-keys (mt/client-full-response :post "session" {:username username, :password password}) [:status :body])
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [status-code body]} (ex-data e)]
        (if status-code
          {:status status-code, :body body}
          (throw e))))))

(deftest ldap-login-password-disabled-hides-directory-membership-test
  (testing "POST /api/session with password login disabled answers an LDAP user's wrong password like an unknown user"
    (ldap.test/with-ldap-server!
      (with-password-login-disabled!
        (do-with-each-throttling-mode!
         (fn []
           (testing "control: a local user's wrong password is answered like an unknown user"
             (is (= (login-status-and-body "no-such-user@metabase.test" "wrongPassUP12!!")
                    (login-status-and-body "crowberto@metabase.com" "wrongPassUP12!!"))))
           (is (= (login-status-and-body "no-such-user@metabase.test" "wrongPassUP12!!")
                  (login-status-and-body "sbrown20" "wrongPassUP12!!")))))))))

(deftest ldap-unreachable-password-disabled-same-response-for-any-password-test
  (testing "POST /api/session with LDAP down and password login disabled answers a right and a wrong password alike"
    (ldap.test/with-ldap-server!
      (with-password-login-disabled!
        (mt/with-temp [:model/User {user-id :id} {:email "John.Smith@metabase.com"}]
          (auth-identity/set-password! user-id "rightPassUP12!!")
          (testing "control: a reachable directory finds the user"
            (is (some? (ldap-directory-user "John.Smith@metabase.com"))))
          (mt/with-temporary-setting-values [ldap-port 1]
            (testing "precondition: LDAP is enabled and the unreachable directory does not find the user"
              (is (true? (setting/get :ldap-enabled)))
              (is (nil? (ldap-directory-user "John.Smith@metabase.com"))))
            (do-with-each-throttling-mode!
             #(is (= (login-status-and-body "John.Smith@metabase.com" "rightPassUP12!!")
                     (login-status-and-body "John.Smith@metabase.com" "wrongPassUP12!!"))))))))))

(deftest ldap-bind-error-password-disabled-same-response-for-any-password-test
  (testing "POST /api/session with an LDAP bind error and password login disabled answers any password alike"
    (ldap.test/with-ldap-server!
      (with-password-login-disabled!
        (mt/with-temp [:model/User {user-id :id} {:email "John.Smith@metabase.com"}]
          (auth-identity/set-password! user-id "rightPassUP12!!")
          (let [binds (atom 0)]
            (mt/with-dynamic-fn-redefs [ldap/verify-password (fn [& _args]
                                                               (swap! binds inc)
                                                               (throw (ex-info "LDAP server unavailable" {})))]
              (testing "precondition: the directory finds the user"
                (is (some? (ldap-directory-user "John.Smith@metabase.com"))))
              (do-with-each-throttling-mode!
               #(is (= (login-status-and-body "John.Smith@metabase.com" "rightPassUP12!!")
                       (login-status-and-body "John.Smith@metabase.com" "wrongPassUP12!!"))))
              (testing "each login reached the failing LDAP bind"
                (is (= 4 @binds))))))))))

(deftest ldap-login-no-fallback-for-invalid-ldap-password-test
  (testing "LDAP login - no fallback for users in LDAP with invalid password"
    (ldap.test/with-ldap-server!
      (is (= {:errors {:password "did not match stored password"}}
             (mt/client :post 401 "session" (mt/user->credentials :lucky)))))))

(deftest ldap-login-throttles-account-across-login-aliases-test
  (testing "LDAP login - failures under uid and mail add up for one directory account"
    (ldap.test/with-ldap-server!
      (try
        (doseq [username (concat (repeat 5 "sbrown20") (repeat 5 "Sally.Brown@metabase.com"))]
          (mt/client :post 401 "session" {:username username, :password "wrong-password"}))
        (is (=? {:errors {:username #"Too many attempts!.*"}}
                (mt/client :post 401 "session" {:username "sbrown20", :password "1234"})))
        (testing "refused login creates no user"
          (is (not (t2/exists? :model/User :%lower.email "sally.brown@metabase.com"))))
        (finally
          (reset-throttlers)
          (t2/delete! :model/User :%lower.email "sally.brown@metabase.com"))))))

(deftest ldap-login-deactivated-user-test
  (testing "LDAP login - deactivated user cannot login"
    (ldap.test/with-ldap-server!
      (mt/with-temp [:model/User _ {:email    "sally.brown@metabase.com"
                                    :is_active false}]
        (is (= {:errors {:_error "Your account is disabled."}}
               (mt/client :post 401 "session" {:username "sally.brown@metabase.com"
                                               :password "1234"})))))))

(deftest ldap-login-fallback-for-broken-settings-test
  (testing "LDAP login - fallback to local for broken LDAP settings"
    (ldap.test/with-ldap-server!
      (mt/with-temporary-setting-values [ldap-user-base "cn=wrong,cn=com"]
        (mt/with-temp [:model/User {user-id :id} {:email "sally.brown@metabase.com"}]
          (auth-identity/set-password! user-id "1234")
          (is (malli= SessionResponse
                      (mt/client :post 200 "session" {:username "sally.brown@metabase.com"
                                                      :password "1234"}))))))))

(deftest ldap-login-fallback-for-slow-ldap-test
  (testing "LDAP login - fallback to local for slow LDAP"
    (ldap.test/with-ldap-server!
      (mt/with-temporary-setting-values [ldap-timeout-seconds 0.01]
        (mt/with-dynamic-fn-redefs [metabase.sso.ldap.default-implementation/search (fn [& _args]
                                                                                      (Thread/sleep 500))]
          (mt/with-temp [:model/User {user-id :id} {:email "sally.brown@metabase.com"}]
            (auth-identity/set-password! user-id "1234")
            (is (malli= SessionResponse
                        (mt/client :post 200 "session" {:username "sally.brown@metabase.com"
                                                        :password "1234"})))))))))

(deftest ldap-login-new-user-test
  (testing "LDAP login - can login with new user"
    (ldap.test/with-ldap-server!
      (try
        (is (malli= SessionResponse
                    (mt/client :post 200 "session" {:username "sbrown20", :password "1234"})))
        (finally
          (t2/delete! :model/User :email "sally.brown@metabase.com"))))))

(deftest ldap-login-uppercase-email-test
  (testing "LDAP login - can login multiple times with uppercase email (#13739)"
    (ldap.test/with-ldap-server!
      (try
        (is (malli=
             SessionResponse
             (mt/client :post 200 "session" {:username "John.Smith@metabase.com", :password "strongpassword"})))
        (is (malli=
             SessionResponse
             (mt/client :post 200 "session" {:username "John.Smith@metabase.com", :password "strongpassword"})))
        (finally
          (t2/delete! :model/User :email "john.smith@metabase.com"))))))

(deftest ldap-login-group-sync-without-uid-test
  (testing "LDAP login - group sync works even if ldap doesn't return uid (#22014)"
    (ldap.test/with-ldap-server!
      (mt/with-temp [:model/PermissionsGroup group {:name "Accounting"}]
        (mt/with-temporary-raw-setting-values
          [ldap-group-mappings (json/encode {"cn=Accounting,ou=Groups,dc=metabase,dc=com" [(:id group)]})]
          (is (malli= SessionResponse
                      (mt/client :post 200 "session" {:username "fred.taylor@metabase.com", :password "pa$$word"})))
          (let [user-id (t2/select-one-pk :model/User :email "fred.taylor@metabase.com")]
            (is (t2/exists? :model/PermissionsGroupMembership :group_id (u/the-id group) :user_id (u/the-id user-id)))))))))

(deftest no-password-no-login-test
  (testing "A user with no password should not be able to do password-based login"
    (mt/with-temp [:model/User user]
      (t2/update! :model/User :id (u/the-id user) {:password nil, :password_salt nil})
      (let [device-info {:device_id          "Cam's Computer"
                         :device_description "The computer where Cam wrote this test"
                         :embedded            false
                         :ip_address         "192.168.1.1"}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Password did not match stored password"
             (#'api.session/login (:email user) "password" device-info)))))))

(deftest ^:parallel password-check-test
  (testing "POST /api/session/password-check"
    (testing "Test for required params"
      (is (=? {:errors {:password "password is too common."}}
              (mt/client :post 400 "session/password-check" {}))))))

(deftest ^:parallel password-check-test-2
  (testing "POST /api/session/password-check"
    (testing "Test complexity check"
      (is (=? {:errors {:password "password is too common."}}
              (mt/client :post 400 "session/password-check" {:password "blah"}))))))

(deftest ^:parallel password-check-test-3
  (testing "POST /api/session/password-check"
    (testing "Should be a valid password"
      (is (= {:valid true}
             (mt/client :post 200 "session/password-check" {:password "something123"}))))))
