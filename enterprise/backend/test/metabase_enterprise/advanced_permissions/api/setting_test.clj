(ns metabase-enterprise.advanced-permissions.api.setting-test
  "Permissions tests for API that needs to be enforced by Application Permissions to access Admin/Setting pages."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email :as email]
   [metabase.channel.slack :as slack]
   [metabase.geojson.rest.api-test :as geojson-test]
   [metabase.permissions.models.permissions :as perms]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest email-api-test
  (testing "/api/email"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (letfn [(set-email-setting! [user status]
                (testing (format "set email setting with %s user" (mt/user-descriptor user))
                  (mt/with-dynamic-fn-redefs [email/test-smtp-settings (constantly {::email/error nil})]
                    (mt/user-http-request user :put status "email" {:email-smtp-host     "foobar"
                                                                    :email-smtp-port     "789"
                                                                    :email-smtp-security :tls
                                                                    :email-smtp-username "munchkin"
                                                                    :email-smtp-password "gobble gobble"
                                                                    :email-from-address  "eating@hungry.com"
                                                                    :email-from-name     "Eating"
                                                                    :email-reply-to      ["reply-to@hungry.com"]}))))
              (delete-email-setting! [user status]
                (testing (format "delete email setting with %s user" (mt/user-descriptor user))
                  (mt/user-http-request user :delete status "email")))
              (send-test-email! [user status]
                (mt/with-temporary-setting-values [email-from-address "notifications@metabase.com"]
                  (mt/with-fake-inbox
                    (testing (format "send test email with %s user" (mt/user-descriptor user))
                      (mt/user-http-request user :post status "email/test")))))]
        (testing "if `advanced-permissions` is disabled, require admins"
          (mt/with-premium-features #{}
            (set-email-setting! user 403)
            (delete-email-setting! user 403)
            (send-test-email! user 403)
            (set-email-setting! :crowberto 200)
            (delete-email-setting! :crowberto 204)
            (send-test-email! :crowberto 200)))
        (testing "if `advanced-permissions` is enabled"
          (mt/with-premium-features #{:advanced-permissions}
            (testing "still fail if user's group doesn't have `setting` permission"
              (set-email-setting! user 403)
              (delete-email-setting! user 403)
              (send-test-email! user 403)
              (set-email-setting! :crowberto 200)
              (delete-email-setting! :crowberto 204)
              (send-test-email! :crowberto 200))
            (testing "succeed if user's group has `setting` permission"
              (perms/grant-application-permissions! group :setting)
              (set-email-setting! user 200)
              (delete-email-setting! user 204)
              (send-test-email! user 200))))))))

(deftest slack-api-test
  (testing "/api/slack"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (letfn [(set-slack-settings! [user status]
                (testing (format "set slack setting with %s user" (mt/user-descriptor user))
                  (mt/with-dynamic-fn-redefs [slack/valid-token? (constantly true)
                                              slack/channel-exists? (constantly true)
                                              slack/refresh-channels-and-usernames! (constantly true)
                                              slack/refresh-channels-and-usernames-when-needed! (constantly true)]
                    (mt/with-temporary-setting-values [slack-app-token nil]
                      (mt/user-http-request user :put status "slack/settings" {:slack-app-token "fake-token"})))))
              (get-manifest [user status]
                (testing (format "get slack manifest %s user" (mt/user-descriptor user))
                  (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
                    (mt/user-http-request user :get status "slack/manifest"))))]
        (testing "if `advanced-permissions` is disabled, require admins"
          (mt/with-premium-features #{}
            (set-slack-settings! user 403)
            (get-manifest user 403)
            (set-slack-settings! :crowberto 200)
            (get-manifest :crowberto 200)))
        (testing "if `advanced-permissions` is enabled"
          (mt/with-premium-features #{:advanced-permissions}
            (testing "still fail if user's group doesn't have `setting` permission"
              (set-slack-settings! user 403)
              (get-manifest user 403)
              (set-slack-settings! :crowberto 200)
              (get-manifest :crowberto 200))
            (testing "succeed if user's group has `setting` permission"
              (perms/grant-application-permissions! group :setting)
              (set-slack-settings! user 200)
              (get-manifest user 200)
              (set-slack-settings! :crowberto 200)
              (get-manifest :crowberto 200))))))))

(defn- stored-metabot-slack-settings []
  {:client-id      (setting/get-value-of-type :string :slack-connect-client-id)
   :client-secret  (setting/get-value-of-type :string :slack-connect-client-secret)
   :signing-secret (setting/get-value-of-type :string :metabot-slack-signing-secret)
   :version        (setting/get-value-of-type :integer :slack-connect-signing-secret-version)})

(def ^:private stored-before
  {:client-id "old-id" :client-secret "old-secret" :signing-secret "old-signing" :version 3})

(defn- do-with-stored-metabot-slack-settings!
  [thunk]
  (mt/with-temporary-setting-values [slack-connect-enabled                true
                                     slack-connect-signing-secret-version 3]
    (mt/with-temporary-raw-setting-values [slack-connect-client-id      "old-id"
                                           slack-connect-client-secret  "old-secret"
                                           metabot-slack-signing-secret "old-signing"]
      (thunk))))

(deftest metabot-slack-settings-api-test
  (testing "PUT /api/metabot/slack/settings requires an admin, even with the `setting` permission"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-user-in-groups
        [group {:name "Settings managers"}
         user  [group]]
        (perms/grant-application-permissions! group :setting)
        (doseq [[label body] {"setting"  {:slack-connect-client-id      "evil-id"
                                          :slack-connect-client-secret  "evil-secret"
                                          :metabot-slack-signing-secret "evil-signing"}
                              "clearing" {:slack-connect-client-id      nil
                                          :slack-connect-client-secret  nil
                                          :metabot-slack-signing-secret nil}}]
          (testing (str "a settings manager " label " the values gets a 403 and changes nothing")
            (do-with-stored-metabot-slack-settings!
             (fn []
               (mt/user-http-request user :put 403 "metabot/slack/settings" body)
               (is (= stored-before (stored-metabot-slack-settings)))))))
        (testing "an admin can set the values, and a new signing secret bumps the version"
          (do-with-stored-metabot-slack-settings!
           (fn []
             (mt/user-http-request :crowberto :put 200 "metabot/slack/settings"
                                   {:slack-connect-client-id      "new-id"
                                    :slack-connect-client-secret  "new-secret"
                                    :metabot-slack-signing-secret "new-signing"})
             (is (= {:client-id "new-id" :client-secret "new-secret" :signing-secret "new-signing" :version 4}
                    (stored-metabot-slack-settings))))))
        (testing "an admin can clear the values"
          (do-with-stored-metabot-slack-settings!
           (fn []
             (mt/user-http-request :crowberto :put 200 "metabot/slack/settings"
                                   {:slack-connect-client-id      nil
                                    :slack-connect-client-secret  nil
                                    :metabot-slack-signing-secret nil})
             (is (= {:client-id nil :client-secret nil :signing-secret nil :version 3}
                    (stored-metabot-slack-settings))))))))))

(deftest slack-token-clear-cascade-test
  (testing "a settings manager who clears the Slack app token also clears the Metabot Slack values"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-user-in-groups
        [group {:name "Settings managers"}
         user  [group]]
        (perms/grant-application-permissions! group :setting)
        (do-with-stored-metabot-slack-settings!
         (fn []
           (mt/with-temporary-setting-values [slack-app-token "fake-token"]
             (mt/user-http-request user :put 200 "slack/settings" {:slack-app-token nil})
             (is (= {:client-id nil :client-secret nil :signing-secret nil :version 3}
                    (stored-metabot-slack-settings))))))))))

(deftest geojson-api-test
  (testing "/api/geojson"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (letfn [(get-geojson [user status]
                (testing (format "get geojson with %s user" (mt/user-descriptor user))
                  (geojson-test/with-geojson-mocks
                    (mt/user-http-request user :get status "geojson"
                                          :url geojson-test/test-geojson-url))))]
        (testing "if `advanced-permissions` is disabled, require admins"
          (mt/with-premium-features #{}
            (get-geojson user 403)
            (get-geojson :crowberto 200)))
        (testing "if `advanced-permissions` is enabled"
          (mt/with-premium-features #{:advanced-permissions}
            (testing "still fail if user's group doesn't have `setting` permission"
              (get-geojson user 403)
              (get-geojson :crowberto 200))
            (testing "succeed if user's group has `setting` permission"
              (perms/grant-application-permissions! group :setting)
              (get-geojson user 200)
              (get-geojson :crowberto 200))))))))

(deftest permissions-group-api-test
  (testing "/api/permissions"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (letfn [(get-permission-groups [user status]
                (testing (format "get permission groups with %s user" (mt/user-descriptor user))
                  (mt/user-http-request user :get status "permissions/group")))]
        (testing "if `advanced-permissions` is disabled, require admins"
          (mt/with-premium-features #{}
            (get-permission-groups user 403)
            (get-permission-groups :crowberto 200)))
        (testing "if `advanced-permissions` is enabled"
          (mt/with-premium-features #{:advanced-permissions}
            (testing "still fail if user's group doesn't have `setting` permission"
              (get-permission-groups user 403)
              (get-permission-groups :crowberto 200))
            (testing "succeed if user's group has `setting` permission"
              (perms/grant-application-permissions! group :setting)
              (get-permission-groups user 200)
              (get-permission-groups :crowberto 200))))))))

(deftest dashboard-api-test
  (testing "/api/dashboard"
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true]
      (mt/with-user-in-groups
        [group {:name "New Group"}
         user  [group]]
        (letfn [(get-public-dashboards [user status]
                  (testing (format "get public dashboards with %s user" (mt/user-descriptor user))
                    (mt/user-http-request user :get status "dashboard/public")))
                (get-embeddable-dashboards [user status]
                  (testing (format "get embeddable dashboards with %s user" (mt/user-descriptor user))
                    (mt/with-temp [:model/Dashboard _ {:enable_embedding true}]
                      (mt/user-http-request user :get status "dashboard/embeddable"))))
                (delete-public-dashboard! [user status]
                  (testing (format "delete public dashboard with %s user" (mt/user-descriptor user))
                    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:public_uuid       (str (random-uuid))
                                                                        :made_public_by_id (mt/user->id :crowberto)}]
                      (mt/user-http-request user :delete status (format "dashboard/%d/public_link" dashboard-id)))))]
          (testing "if `advanced-permissions` is disabled, require admins,"
            (mt/with-premium-features #{}
              (get-public-dashboards user 403)
              (get-embeddable-dashboards user 403)
              (delete-public-dashboard! user 403)
              (get-embeddable-dashboards :crowberto 200)
              (delete-public-dashboard! :crowberto 204)))
          (testing "if `advanced-permissions` is enabled,"
            (mt/with-premium-features #{:advanced-permissions}
              (testing "still fail if user's group doesn't have `setting` permission"
                (get-public-dashboards user 403)
                (get-embeddable-dashboards user 403)
                (delete-public-dashboard! user 403)
                (get-public-dashboards :crowberto 200)
                (delete-public-dashboard! :crowberto 204))
              (testing "succeed if user's group has `setting` permission,"
                (perms/grant-application-permissions! group :setting)
                (get-public-dashboards user 200)
                (get-embeddable-dashboards user 200)
                (delete-public-dashboard! user 204)))))))))

(deftest action-api-test
  (testing "/api/action"
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding true]
      (mt/with-actions-enabled
        (mt/with-user-in-groups
          [group {:name "New Group"}
           user  [group]]
          (letfn [(get-public-actions [user status]
                    (testing (format "get public actions with %s user" (mt/user-descriptor user))
                      (mt/user-http-request user :get status "action/public")))
                  (delete-public-action! [user status]
                    (testing (format "delete public action with %s user" (mt/user-descriptor user))
                      (mt/with-actions [{:keys [action-id]} {:public_uuid       (str (random-uuid))
                                                             :made_public_by_id (mt/user->id :crowberto)}]
                        (mt/user-http-request user :delete status (format "action/%d/public_link" action-id)))))]
            (testing "if `advanced-permissions` is disabled, require admins,"
              (mt/with-premium-features #{}
                (get-public-actions user 403)
                (delete-public-action! user 403)
                (delete-public-action! :crowberto 204)))
            (testing "if `advanced-permissions` is enabled,"
              (mt/with-premium-features #{:advanced-permissions}
                (testing "still fail if user's group doesn't have `setting` permission"
                  (get-public-actions user 403)
                  (delete-public-action! user 403)
                  (get-public-actions :crowberto 200)
                  (delete-public-action! :crowberto 204))
                (testing "succeed if user's group has `setting` permission,"
                  (perms/grant-application-permissions! group :setting)
                  (get-public-actions user 200)
                  (delete-public-action! user 204))))))))))

(deftest card-api-test
  (testing "/api/card"
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true]
      (mt/with-user-in-groups
        [group {:name "New Group"}
         user  [group]]
        (letfn [(get-public-cards [user status]
                  (testing (format "get public cards with %s user" (mt/user-descriptor user))
                    (mt/user-http-request user :get status "card/public")))
                (get-embeddable-cards [user status]
                  (testing (format "get embeddable cards with %s user" (mt/user-descriptor user))
                    (mt/with-temp [:model/Card _ {:enable_embedding true}]
                      (mt/user-http-request user :get status "card/embeddable"))))
                (delete-public-card! [user status]
                  (testing (format "delete public card with %s user" (mt/user-descriptor user))
                    (mt/with-temp [:model/Card {card-id :id} {:public_uuid       (str (random-uuid))
                                                              :made_public_by_id (mt/user->id :crowberto)}]
                      (mt/user-http-request user :delete status (format "card/%d/public_link" card-id)))))]
          (testing "if `advanced-permissions` is disabled, require admins,"
            (mt/with-premium-features #{}
              (get-public-cards user 403)
              (get-embeddable-cards user 403)
              (delete-public-card! user 403)
              (get-public-cards :crowberto 200)
              (get-embeddable-cards :crowberto 200)
              (delete-public-card! :crowberto 204)))
          (testing "if `advanced-permissions` is enabled"
            (mt/with-premium-features #{:advanced-permissions}
              (testing "still fail if user's group doesn't have `setting` permission,"
                (get-public-cards user 403)
                (get-embeddable-cards user 403)
                (delete-public-card! user 403)
                (get-public-cards :crowberto 200)
                (get-embeddable-cards :crowberto 200)
                (delete-public-card! :crowberto 204))
              (testing "succeed if user's group has `setting` permission,"
                (perms/grant-application-permissions! group :setting)
                (get-public-cards user 200)
                (get-embeddable-cards user 200)
                (delete-public-card! user 204)))))))))

(deftest persistence-test
  (testing "/api/persist"
    (mt/with-user-in-groups [group {:name "New Group"}
                             user [group]]
      (letfn [(enable-persist! [user status]
                (testing (format "persist/enable with %s user" (mt/user-descriptor user))
                  (mt/user-http-request user :post status "persist/enable")))
              (disable-persist! [user status]
                (testing (format "persist/disable with %s user" (mt/user-descriptor user))
                  (mt/user-http-request user :post status "persist/disable")))
              (set-interval! [user status]
                (testing (format "persist/set-refresh-schedule with %s user"
                                 (mt/user-descriptor user))
                  (mt/user-http-request user :post status
                                        "persist/set-refresh-schedule"
                                        {"cron" "0 0 0/1 * * ? *"})))]
        (testing "if `advanced-permissions` is disabled, require admins,"
          (enable-persist! :crowberto 204)
          (enable-persist! user 403)
          (enable-persist! :rasta 403)
          (disable-persist! :crowberto 204)
          (disable-persist! user 403)
          (disable-persist! :rasta 403)
          (set-interval! :crowberto 204)
          (set-interval! user 403)
          (set-interval! :rasta 403))
        (testing "if `advanced-permissions` is enabled"
          (mt/with-premium-features #{:advanced-permissions}
            (testing "still fail if user's group doesn't have `setting` permission,"
              (enable-persist! :crowberto 204)
              (enable-persist! user 403)
              (enable-persist! :rasta 403)
              (disable-persist! :crowberto 204)
              (disable-persist! user 403)
              (disable-persist! :rasta 403)
              (set-interval! :crowberto 204)
              (set-interval! user 403)
              (set-interval! :rasta 403))
            (testing "succeed if user's group has `setting` permission,"
              (perms/grant-application-permissions! group :setting)
              (enable-persist! :crowberto 204)
              (enable-persist! user 204)
              (enable-persist! :rasta 403)
              (disable-persist! :crowberto 204)
              (disable-persist! user 204)
              (disable-persist! :rasta 403)
              (set-interval! :crowberto 204)
              (set-interval! user 204)
              (set-interval! :rasta 403))))))))

(deftest generic-setting-write-test
  (testing "PUT /api/setting/:key -- granting the :setting application permission lets a non-admin write a settings-manager-visible setting"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-temporary-setting-values [site-name "Metabase"]
          (mt/user-http-request user :put 403 "setting/site-name" {:value "Nope"})
          (perms/grant-application-permissions! group :setting)
          (mt/user-http-request user :put 204 "setting/site-name" {:value "NewName"})
          (is (= "NewName" (mt/user-http-request :crowberto :get 200 "setting/site-name"))))))))

(def ^:private authentication-setting->new-value
  "The authentication settings only admins can read and write, each with a value it does not have in these tests."
  {:enable-password-login    false
   :session-cookies          true
   :mfa-enforcement          "off"
   :mfa-requirement-deadline "2030-01-01T00:00:00Z"
   :google-auth-client-id    "other-client-id.apps.googleusercontent.com"
   :google-auth-enabled      false
   :ldap-enabled             false
   :session-cookie-samesite  "none"})

(deftest settings-manager-cannot-write-authentication-settings-test
  (testing "PUT /api/setting -- the :setting permission does not let a non-admin write authentication settings"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (perms/grant-application-permissions! group :setting)
      (mt/with-premium-features #{:advanced-permissions :disable-password-login :multi-factor-auth}
        (mt/with-temporary-raw-setting-values [ldap-enabled "true"]
          (mt/with-temporary-setting-values [google-auth-client-id    "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled      true
                                             enable-password-login    true
                                             session-cookies          false
                                             mfa-enforcement          :optional
                                             mfa-requirement-deadline nil
                                             session-cookie-samesite  :lax
                                             site-name                "Metabase"]
            (testing "control: the user can write a settings-manager setting"
              (mt/user-http-request user :put 204 "setting/site-name" {:value "Settings manager"})
              (is (= "Settings manager" (setting/get :site-name))))
            (doseq [[k v] authentication-setting->new-value]
              (testing k
                (let [before (setting/get k)]
                  (mt/user-http-request user :put 403 (str "setting/" (name k)) {:value v})
                  (mt/user-http-request user :put 403 "setting" {k v})
                  (is (= before (setting/get k)))
                  (testing "while an admin can"
                    (mt/user-http-request :crowberto :put 204 (str "setting/" (name k)) {:value v})
                    (is (not= before (setting/get k)))))))))))))

(deftest settings-manager-cannot-read-authentication-settings-test
  (testing "GET /api/setting and GET /api/setting/:key -- a non-admin with :setting cannot read authentication settings"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (perms/grant-application-permissions! group :setting)
      (mt/with-premium-features #{:advanced-permissions :disable-password-login :multi-factor-auth}
        (let [listed       (set (map :key (mt/user-http-request user :get 200 "setting")))
              admin-listed (set (map :key (mt/user-http-request :crowberto :get 200 "setting")))]
          (testing "control: the user can read a settings-manager setting"
            (is (contains? listed "site-name"))
            (is (contains? #{200 204}
                           (:status (mt/user-http-request-full-response user :get "setting/site-name")))))
          (doseq [k (map name (keys authentication-setting->new-value))]
            (testing k
              (mt/user-http-request user :get 403 (str "setting/" k))
              (is (not (contains? listed k)))
              (testing "while an admin can"
                (is (contains? admin-listed k))
                (is (contains? #{200 204}
                               (:status (mt/user-http-request-full-response
                                         :crowberto :get (str "setting/" k)))))))))))))
