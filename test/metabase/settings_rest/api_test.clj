(ns metabase.settings-rest.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.driver.h2 :as h2]
   [metabase.permissions.validation :as validation]
   [metabase.settings.models.setting :as setting :refer [defsetting]]
   [metabase.settings.models.setting-test :as models.setting-test]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util.encryption :as encryption]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.log.capture :as log.capture]
   [toucan2.core :as t2]))

(comment h2/keep-me)

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defsetting test-api-setting-boolean
  (deferred-tru "Test setting - this only shows up in dev (3)")
  :visibility :public
  :type :boolean)

(defsetting test-api-setting-double
  (deferred-tru "Test setting - this only shows up in dev (3)")
  :visibility :public
  :type :double)

(defsetting test-api-setting-integer
  (deferred-tru "Test setting - this only shows up in dev (3)")
  :visibility :public
  :type :integer)

(defsetting test-settings-manager-visibility
  (deferred-tru "Setting to test the `:settings-manager` visibility level. This only shows up in dev.")
  :visibility :settings-manager
  :encryption :when-encryption-key-set)

(defsetting test-api-setting-premium-feature
  (deferred-tru "Setting gated behind a premium feature. This only shows up in dev.")
  :visibility :admin
  :type       :boolean
  :default    false
  :feature    :test-feature)

(defsetting test-admin-write-authed-read-visibility
  (deferred-tru "Setting to test the `:admin-write-authed-read` visibility level. This only shows up in dev.")
  :visibility :admin-write-authed-read
  :encryption :when-encryption-key-set)

(defsetting test-admin-write-public-read-visibility
  (deferred-tru "Setting to test the `:admin-write-public-read` visibility level. This only shows up in dev.")
  :visibility :admin-write-public-read
  :encryption :when-encryption-key-set)

;; ## Helper Fns
(defn- fetch-test-settings
  "Fetch the provided settings using the API. Settings not present in the response are ignored."
  ([setting-names]
   (fetch-test-settings :crowberto setting-names))

  ([user setting-names]
   (for [setting (mt/user-http-request user :get 200 "setting")
         :when   (.contains ^clojure.lang.PersistentVector (vec setting-names)
                            (keyword (:key setting)))]
     setting)))

(defn- fetch-setting
  "Fetch a single setting."
  ([setting-name status]
   (fetch-setting :crowberto setting-name status))

  ([user setting-name status]
   (mt/user-http-request user :get status (format "setting/%s" (name setting-name)))))

(defn- do-with-mocked-settings-manager-access!
  [f]
  (mt/with-dynamic-fn-redefs [setting/has-advanced-setting-access?        (constantly true)
                              validation/check-has-application-permission (constantly true)]
    (f)))

(defmacro ^:private with-mocked-settings-manager-access!
  "Runs `body` with the approrpiate functions redefined to give the current user settings manager permissions."
  [& body]
  `(do-with-mocked-settings-manager-access! (fn [] ~@body)))

(deftest fetch-setting-test
  (testing "GET /api/setting"
    (testing "Check that we can fetch all Settings as an admin, except `:visiblity :internal` ones"
      (models.setting-test/test-setting-1! nil)
      (models.setting-test/test-setting-2! "FANCY")
      (models.setting-test/test-setting-3! "oh hai") ; internal setting that should not be returned
      (is (= [{:key            "test-setting-1"
               :value          nil
               :is_env_setting false
               :env_name       "MB_TEST_SETTING_1"
               :description    "Test setting - this only shows up in dev (1)"
               :default        nil}
              {:key            "test-setting-2"
               :value          "FANCY"
               :is_env_setting false
               :env_name       "MB_TEST_SETTING_2"
               :description    "Test setting - this only shows up in dev (2)"
               :default        "[Default Value]"}]
             (fetch-test-settings [:test-setting-1 :test-setting-2 :test-setting-3]))))
    (testing "Check that fetching Settings does not return settings marked as :include-in-list?=false"
      (is (empty?
           (fetch-test-settings [:test-setting-that-is-not-included-when-listing-in-api]))))
    (testing "Check that non-admin setting managers can fetch Settings with `:visibility :settings-manager`"
      (test-settings-manager-visibility! nil)
      (with-mocked-settings-manager-access!
        (is (= [{:key "test-settings-manager-visibility",
                 :value nil,
                 :is_env_setting false,
                 :env_name "MB_TEST_SETTINGS_MANAGER_VISIBILITY",
                 :description "Setting to test the `:settings-manager` visibility level. This only shows up in dev.",
                 :default nil}]
               (fetch-test-settings :rasta [:test-setting-1 :test-settings-manager-visibility])))))
    (testing "Check that authenticated users can read Settings with `:visibility :admin-write-authed-read` via session/properties"
      (test-admin-write-authed-read-visibility! "VALUE")
      (is (= "VALUE"
             (get (mt/user-http-request :rasta :get 200 "session/properties")
                  :test-admin-write-authed-read-visibility)))
      (testing "but non-admins cannot read them via GET /api/setting (the admin-only listing endpoint)"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 "setting"))))
      (test-admin-write-authed-read-visibility! nil))
    (testing "Check that non-admins are denied access"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "setting"))))))

(deftest fetch-setting-test-2
  (testing "GET /api/setting/:key"
    (testing "Test that admins can fetch a single Setting"
      (models.setting-test/test-setting-2! "OK!")
      (is (= "OK!"
             (fetch-setting :test-setting-2 200))))
    (testing "Test that non-admin setting managers can fetch a single Setting if it has `:visibility :settings-manager`."
      (test-settings-manager-visibility! "OK!")
      (with-mocked-settings-manager-access!
        (is (= "OK!" (fetch-setting :test-settings-manager-visibility 200)))))
    (testing "Check that non-superusers cannot fetch a single Setting if it is not user-local"
      (is (= "You don't have permissions to do that."
             (fetch-setting :rasta :test-setting-2 403))))
    (testing "non-string values work over the api (#20735)"
      ;; n.b. the api will return nil if a setting is its default value.
      (test-api-setting-double! 3.14)
      (is (= 3.14 (fetch-setting :test-api-setting-double 200)))
      (test-api-setting-boolean! true)
      (is (true? (fetch-setting :test-api-setting-boolean 200)))
      (test-api-setting-integer! 42)
      (is (= 42 (fetch-setting :test-api-setting-integer 200))))))

(deftest ^:parallel include-in-list-false-test
  (testing "a setting marked :include-in-list? false is left out of the bulk payloads but still readable by key"
    (let [properties (mt/user-http-request :crowberto :get 200 "session/properties")
          listed     (into #{} (map (comp keyword :key)) (mt/user-http-request :crowberto :get 200 "setting"))]
      (doseq [setting-key [:engines :available-timezones]]
        (testing setting-key
          (testing "left out of GET /api/session/properties, which is the payload the page inlines"
            (is (not (contains? properties setting-key))))
          (testing "left out of GET /api/setting"
            (is (not (contains? listed setting-key))))
          (testing "still served by GET /api/setting/:key"
            (is (some? (fetch-setting setting-key 200)))))))))

(deftest ^:parallel engines-mark-h2-superseded-test
  (testing "GET /api/setting/:key"
    (testing "H2 should have :superseded-by set so it doesn't show up in the list of available drivers in the UI DB edit forms"
      (is (=? {:driver-name   "H2"
               :superseded-by "deprecated"}
              (:h2 (fetch-setting :engines 200)))))))

(deftest fetch-calculated-settings-test
  (testing "GET /api/setting"
    (testing "Should return the correct `:value` for Settings with no underlying DB/env var value"
      (mt/with-premium-features #{:embedding}
        (is (=? {:key            "hide-embed-branding?"
                 :value          true
                 :is_env_setting false
                 :env_name       "MB_HIDE_EMBED_BRANDING"
                 :default        nil}
                (some
                 (fn [{setting-name :key, :as setting}]
                   (when (= setting-name "hide-embed-branding?")
                     setting))
                 (mt/user-http-request :crowberto :get 200 "setting"))))))))

(deftest fetch-internal-settings-test
  (testing "Test that we can't fetch internal settings"
    (models.setting-test/test-setting-3! "NOPE!")
    (is (= "Setting :test-setting-3 is internal"
           (:message (fetch-setting :test-setting-3 500))))))

(deftest update-settings-test
  (testing "PUT /api/setting/:key"
    (mt/user-http-request :crowberto :put 204 "setting/test-setting-1" {:value "NICE!"})
    (is (= "NICE!"
           (models.setting-test/test-setting-1))
        "Updated setting should be visible from setting getter")
    (is (= "NICE!"
           (fetch-setting :test-setting-1 200))
        "Updated setting should be visible from API endpoint")
    (testing "Check that non-admin setting managers can only update Settings with `:visibility :settings-manager`."
      (with-mocked-settings-manager-access!
        (mt/user-http-request :rasta :put 204 "setting/test-settings-manager-visibility" {:value "NICE!"})
        (is (= "NICE!" (fetch-setting :test-settings-manager-visibility 200)))
        (mt/user-http-request :rasta :put 403 "setting/test-setting-1" {:value "Not nice :("})))
    (testing "Check non-superuser can't set a Setting that is not user-local"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "setting/test-setting-1" {:value "NICE!"}))))
    (testing "Check that :admin-write-authed-read settings are writable by admins but not non-admins"
      (mt/user-http-request :crowberto :put 204 "setting/test-admin-write-authed-read-visibility" {:value "ADMIN_SET"})
      (is (= "ADMIN_SET"
             (test-admin-write-authed-read-visibility)))
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "setting/test-admin-write-authed-read-visibility" {:value "RASTA_SET"})))
      (is (= "ADMIN_SET"
             (test-admin-write-authed-read-visibility))
          "Value should be unchanged after non-admin write attempt")
      (test-admin-write-authed-read-visibility! nil))
    (testing "Check that a generic 403 error is returned if a non-superuser tries to set a Setting that doesn't exist"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "setting/bad-setting" {:value "NICE!"}))))))

(deftest admin-write-public-read-visibility-test
  (testing "`:admin-write-public-read` settings are readable by anyone but writable only by admins"
    (mt/with-temporary-setting-values [test-admin-write-public-read-visibility nil]
      (mt/user-http-request :crowberto :put 204 "setting/test-admin-write-public-read-visibility" {:value "ADMIN_SET"})
      (is (= "ADMIN_SET" (test-admin-write-public-read-visibility)))
      (testing "an admin's GET /api/setting lists them"
        (is (= ["test-admin-write-public-read-visibility"]
               (map :key (fetch-test-settings [:test-admin-write-public-read-visibility])))))
      (testing "GET /api/session/properties serves them without a session"
        (is (= "ADMIN_SET"
               (:test-admin-write-public-read-visibility (mt/client :get 200 "session/properties")))))
      (testing "a settings manager can neither list nor write them"
        (with-mocked-settings-manager-access!
          (is (empty? (fetch-test-settings :rasta [:test-admin-write-public-read-visibility])))
          (mt/user-http-request :rasta :put 403 "setting/test-admin-write-public-read-visibility" {:value "MANAGER_SET"})
          (mt/user-http-request :rasta :put 403 "setting" {:test-admin-write-public-read-visibility "MANAGER_SET"})))
      (testing "a non-admin cannot write them"
        (mt/user-http-request :rasta :put 403 "setting/test-admin-write-public-read-visibility" {:value "RASTA_SET"}))
      (is (= "ADMIN_SET" (test-admin-write-public-read-visibility))))))

(deftest update-setting-without-premium-feature-test
  (testing "PUT /api/setting/:key for a setting whose premium feature is unavailable returns a 402, not a 500"
    (mt/with-premium-features #{}
      (doseq [[endpoint body] [["setting/test-api-setting-premium-feature" {:value true}]
                               ["setting"                                  {:test-api-setting-premium-feature true}]]]
        (testing (str "PUT /api/" endpoint)
          (let [response (mt/user-http-request :crowberto :put 402 endpoint body)]
            (is (= "Setting test-api-setting-premium-feature is not enabled because feature :test-feature is not available"
                   (:message response)))
            (testing "the setting definition is not leaked into the response body"
              (is (not-any? (set (keys response)) [:description :getter :setter :default])))))))
    (testing "turning the setting off is rejected the same way, rather than 500ing"
      (mt/with-premium-features #{}
        (mt/user-http-request :crowberto :put 402 "setting/test-api-setting-premium-feature" {:value false})))))

(deftest fetch-sensitive-setting-test
  (testing "Sensitive settings should always come back obfuscated"
    (testing "GET /api/setting/:name"
      (models.setting-test/test-sensitive-setting! "ABCDEF")
      (is (= "**********EF"
             (fetch-setting :test-sensitive-setting 200))))
    (testing "GET /api/setting"
      (models.setting-test/test-sensitive-setting! "GHIJKLM")
      (is (= {:key            "test-sensitive-setting"
              :value          "**********LM"
              :is_env_setting false
              :env_name       "MB_TEST_SENSITIVE_SETTING"
              :description    "This is a sample sensitive Setting."
              :default        nil}
             (some (fn [{setting-name :key, :as setting}]
                     (when (= setting-name "test-sensitive-setting")
                       setting))
                   (mt/user-http-request :crowberto :get 200 "setting")))))))

(deftest set-sensitive-setting-test
  (testing (str "Setting the Setting via an endpoint should still work as expected; the normal getter functions "
                "should *not* obfuscate sensitive Setting values -- that should be done by the API")
    (mt/user-http-request :crowberto :put 204 "setting/test-sensitive-setting" {:value "123456"})
    (is (= "123456"
           (models.setting-test/test-sensitive-setting))))
  (testing "Attempts to set the Setting to an obfuscated value should be ignored"
    (testing "PUT /api/setting/:name"
      (models.setting-test/test-sensitive-setting! "123456")
      (is (= nil
             (mt/user-http-request :crowberto :put 204 "setting/test-sensitive-setting" {:value "**********56"})))
      (is (= "123456"
             (models.setting-test/test-sensitive-setting))))
    (testing "PUT /api/setting"
      (models.setting-test/test-sensitive-setting! "123456")
      (is (= nil
             (mt/user-http-request :crowberto :put 204 "setting" {:test-sensitive-setting "**********56"})))
      (is (= "123456"
             (models.setting-test/test-sensitive-setting))))))

(deftest slack-secrets-are-obfuscated-test
  (doseq [[k secret obfuscated] [[:slack-app-token "test-slack-app-token-781236542736-GkwFDQoHqzXDVsC6" "**********C6"]
                                 [:metabot-slack-signing-secret "8f742231b10e8888abcd99yyyzzz85a5" "**********a5"]
                                 [:slack-connect-client-secret "1234567890abcdef1234567890abcdef" "**********ef"]]]
    (testing k
      (tu/do-with-temporary-setting-value!
       k secret
       (fn []
         (testing "GET /api/setting/:name returns the standard obfuscated value"
           (is (= obfuscated (fetch-setting k 200))))
         (testing "GET /api/setting returns the standard obfuscated value"
           (is (= obfuscated
                  (some #(when (= (name k) (:key %)) (:value %))
                        (mt/user-http-request :crowberto :get 200 "setting")))))
         (testing "writing the obfuscated value back leaves the stored secret unchanged"
           (mt/user-http-request :crowberto :put 204 "setting" {k obfuscated})
           (is (= secret (setting/get-value-of-type :string k)))))))))

;; there are additional tests for this functionality in [[metabase.models.models.setting-test/set-many!-test]], since
;; this API endpoint is just a thin wrapper around that function
(deftest update-multiple-settings-test
  (testing "PUT /api/setting/"
    (testing "admin should be able to update multiple settings at once"
      (is (= nil
             (mt/user-http-request :crowberto :put 204 "setting" {:test-setting-1 "ABC", :test-setting-2 "DEF"})))
      (is (= "ABC"
             (models.setting-test/test-setting-1)))
      (is (= "DEF"
             (models.setting-test/test-setting-2))))
    (testing "non-admin setting managers should only be able to update multiple settings at once if they have `:visibility :settings-manager`"
      (with-mocked-settings-manager-access!
        (is (= nil
               (mt/user-http-request :rasta :put 204 "setting" {:test-settings-manager-visibility "ABC"})))
        (is (= "ABC"
               (test-settings-manager-visibility)))
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 "setting" {:test-settings-manager-visibility "GHI", :test-setting-1 "JKL"})))
        (is (= "ABC"
               (test-settings-manager-visibility)))
        (is (= "ABC"
               (models.setting-test/test-setting-1)))))
    (testing "non-admin should not be able to update multiple settings at once if any of them are not user-local"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "setting" {:test-setting-1 "GHI", :test-setting-2 "JKL"})))
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 "setting" {:test-setting-1 "GHI", :test-user-local-allowed-setting "JKL"}))))))

(defn- fetch-user-local-test-settings [user]
  (for [setting (mt/user-http-request user :get 200 "setting")
        :when   (re-find #"^test-user-local.*setting$" (name (:key setting)))]
    setting))

(defn- set-initial-user-local-values []
  (mt/with-current-user (mt/user->id :crowberto)
    (models.setting-test/test-user-local-only-setting! "ABC")
    (models.setting-test/test-user-local-allowed-setting! "ABC"))
  (mt/with-current-user (mt/user->id :rasta)
    (models.setting-test/test-user-local-only-setting! "DEF")
    (models.setting-test/test-user-local-allowed-setting! "DEF")))

(defn- clear-user-local-values []
  (mt/with-current-user (mt/user->id :crowberto)
    (models.setting-test/test-user-local-only-setting! nil)
    (models.setting-test/test-user-local-allowed-setting! nil))
  (mt/with-current-user (mt/user->id :rasta)
    (models.setting-test/test-user-local-only-setting! nil)
    (models.setting-test/test-user-local-allowed-setting! nil)))

(deftest user-local-settings-test
  (mt/with-premium-features #{:audit-app}
    (testing "GET /api/setting/"
      (testing "admins can list all settings and see user-local values included"
        (set-initial-user-local-values)
        (is (= [{:key "test-user-local-allowed-setting"
                 :value "ABC" ,
                 :is_env_setting false,
                 :env_name "MB_TEST_USER_LOCAL_ALLOWED_SETTING",
                 :description "test Setting",
                 :default nil}
                {:key "test-user-local-only-audited-setting",
                 :value nil,
                 :is_env_setting false,
                 :env_name "MB_TEST_USER_LOCAL_ONLY_AUDITED_SETTING",
                 :description "Audited user-local setting",
                 :default nil}
                {:key "test-user-local-only-setting",
                 :value "ABC" ,
                 :is_env_setting false,
                 :env_name "MB_TEST_USER_LOCAL_ONLY_SETTING",
                 :description "test Setting",
                 :default nil}]
               (fetch-user-local-test-settings :crowberto)))
        (clear-user-local-values)))
    (testing "GET /api/setting/:key"
      (testing "should return the user-local value of a user-local setting"
        (set-initial-user-local-values)
        (is (= "ABC"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-only-setting")))
        (is (= "ABC"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-allowed-setting")))
        (is (= "DEF"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-only-setting")))
        (is (= "DEF"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-allowed-setting")))
        (clear-user-local-values)))
    (testing "PUT /api/setting/:key"
      (testing "should update the user-local value of a user-local setting"
        (set-initial-user-local-values)
        (mt/user-http-request :crowberto :put 204 "setting/test-user-local-only-setting" {:value "GHI"})
        (is (= "GHI"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-only-setting")))
        (mt/user-http-request :crowberto :put 204 "setting/test-user-local-allowed-setting" {:value "JKL"})
        (is (= "JKL"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-allowed-setting")))
        (mt/user-http-request :rasta :put 204 "setting/test-user-local-only-setting" {:value "MNO"})
        (is (= "MNO"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-only-setting")))
        (mt/user-http-request :rasta :put 204 "setting/test-user-local-allowed-setting" {:value "PQR"})
        (is (= "PQR"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-allowed-setting")))
        (clear-user-local-values)))
    (testing "PUT /api/setting"
      (testing "can updated multiple user-local settings at once"
        (set-initial-user-local-values)
        (mt/user-http-request :crowberto :put 204 "setting" {:test-user-local-only-setting    "GHI"
                                                             :test-user-local-allowed-setting "JKL"})
        (is (= "GHI"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-only-setting")))
        (is (= "JKL"
               (mt/user-http-request :crowberto :get 200 "setting/test-user-local-allowed-setting")))
        (mt/user-http-request :rasta :put 204 "setting" {:test-user-local-only-setting    "MNO"
                                                         :test-user-local-allowed-setting "PQR"})
        (is (= "MNO"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-only-setting")))
        (is (= "PQR"
               (mt/user-http-request :rasta :get 200 "setting/test-user-local-allowed-setting")))
        (clear-user-local-values))
      (testing "if a non-admin tries to set multiple settings and any aren't user-local, none are updated"
        (set-initial-user-local-values)
        (models.setting-test/test-setting-1! "ABC")
        (mt/user-http-request :rasta :put 403 "setting" {:test-user-local-only-setting "MNO"
                                                         :test-setting-1               "PQR"})
        (is (= "DEF" (mt/with-current-user (mt/user->id :rasta)
                       (models.setting-test/test-user-local-only-setting))))
        (is (= "ABC" (models.setting-test/test-setting-1)))))))

(deftest user-local-settings-underscored-test
  (mt/with-temporary-setting-values [test-setting-1 nil
                                     test-setting-2 nil]
    (testing "setting names can use snake case instead of kebab case: "
      (testing "GET /api/setting/:key"
        (models.setting-test/test-setting-1! "ABC")
        (is (= "ABC" (mt/user-http-request :crowberto :get 200 "setting/test_setting_1")))
        (is (= (mt/user-http-request :crowberto :get 200 "setting/test-setting-1")
               (mt/user-http-request :crowberto :get 200 "setting/test_setting_1"))))
      (testing "PUT /api/setting/:key"
        (mt/user-http-request :crowberto :put 204 "setting/test_setting_1" {:value "DEF"})
        (is (= "DEF" (mt/user-http-request :crowberto :get 200 "setting/test_setting_1")))
        (is (= (mt/user-http-request :crowberto :get 200 "setting/test-setting-1")
               (mt/user-http-request :crowberto :get 200 "setting/test_setting_1"))))
      (testing "PUT /api/setting"
        (mt/user-http-request :crowberto :put 204 "setting" {:test_setting_1 "GHI", :test_setting_2 "JKL"})
        (is (= "GHI" (mt/user-http-request :crowberto :get 200 "setting/test_setting_1")))
        (is (= "JKL" (mt/user-http-request :crowberto :get 200 "setting/test_setting_2")))))))

(defsetting test-deprecated-setting
  (deferred-tru "Setting to test deprecation warning.")
  :deprecated "0.51.0"
  :encryption :no)

(deftest deprecation-warning-for-deprecated-setting-test
  (log.capture/with-log-messages-for-level [warnings :warn]
    (test-deprecated-setting! "hello")
    (is (re-find #"Setting test-deprecated-setting is deprecated as of Metabase 0.51.0"
                 (str/join " " (map :message (warnings)))))))

(deftest site-name-description-reflects-application-name-test
  (testing "GET /api/setting returns the site-name description interpolated with a whitelabel application-name (#17043)"
    (mt/with-premium-features #{:whitelabel}
      (mt/with-temporary-setting-values [application-name "New Test Co"]
        (let [site-name-setting (some #(when (= "site-name" (:key %)) %)
                                      (mt/user-http-request :crowberto :get 200 "setting"))]
          (is (str/includes? (:description site-name-setting) "New Test Co")))))))

(deftest set-user-local-setting-with-unparseable-settings-column-test
  (testing "PUT /api/setting/:key"
    (testing "works when the user's `settings` column can't be decrypted or parsed"
      (mt/with-temp [:model/User {user-id :id} {}]
        ;; a `settings` column that is encrypted the way the column expects but whose contents aren't JSON: the
        ;; transform hands back the raw column value (a String) instead of a map
        (t2/query {:update (t2/table-name :model/User)
                   :set    {:settings (encryption/maybe-encrypt "not-json")}
                   :where  [:= :id user-id]})
        (mt/user-http-request user-id :put 204 "setting/test-user-local-only-setting" {:value "NEW"})
        (is (= "NEW"
               (mt/user-http-request user-id :get 200 "setting/test-user-local-only-setting")))))))

(deftest set-setting-read-from-app-db-test
  (testing "PUT /api/setting/:key inserts, updates and deletes the row that GET reads back from the app DB (GHY-4589)"
    ;; With the cache off, GET reads the row by key rather than from memory, so the filter on the key is exercised.
    (binding [config/*disable-setting-cache* true]
      (mt/with-temporary-setting-values [test-setting-1 nil]
        (mt/user-http-request :crowberto :put 204 "setting/test-setting-1" {:value "first"})
        (is (= "first" (fetch-setting :test-setting-1 200)))
        (testing "a value that looks like SQL is stored and read back as a string"
          (mt/user-http-request :crowberto :put 204 "setting/test-setting-1" {:value "x' OR '1'='1"})
          (is (= "x' OR '1'='1" (fetch-setting :test-setting-1 200))))
        (testing "clearing the value deletes the row"
          (mt/user-http-request :crowberto :put 204 "setting/test-setting-1" {:value nil})
          (is (nil? (fetch-setting :test-setting-1 204)))
          (is (not (t2/exists? :model/Setting :key "test-setting-1"))))))))
