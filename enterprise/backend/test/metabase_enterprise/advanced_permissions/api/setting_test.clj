(ns metabase-enterprise.advanced-permissions.api.setting-test
  "Permissions tests for API that needs to be enforced by Application Permissions to access Admin/Setting pages."
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email :as email]
   [metabase.channel.slack :as slack]
   [metabase.geojson.api-test :as geojson-test]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest email-api-test
  (testing "/api/email"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (letfn [(set-email-setting! [user status]
                (testing (format "set email setting with %s user" (mt/user-descriptor user))
                  (with-redefs [email/test-smtp-settings (constantly {::email/error nil})]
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
                  (with-redefs [slack/valid-token? (constantly true)
                                slack/channel-exists? (constantly true)
                                slack/refresh-channels-and-usernames! (constantly true)
                                slack/refresh-channels-and-usernames-when-needed! (constantly true)]
                    (mt/with-temporary-setting-values [slack-app-token nil
                                                       slack-token     "fake-token"]
                      (mt/user-http-request user :put status "slack/settings" {:slack-app-token "fake-token"})))))

              (get-manifest [user status]
                (testing (format "get slack manifest %s user" (mt/user-descriptor user))
                  (mt/user-http-request user :get status "slack/manifest")))]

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
                                       enable-embedding-static true]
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
                                       enable-embedding-static true]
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

(deftest publish-card-requires-superuser-test
  (testing "POST /api/card/:id/public_link"
    (testing "a public link serves the card to anyone with the URL, so the `setting` application permission does not
             authorize it -- not even for a card the holder can run themselves"
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-temporary-setting-values [enable-public-sharing true]
          (mt/with-user-in-groups
            [group {:name "New Group"}
             user  [group]]
            (perms/grant-application-permissions! group :setting)
            (let [mp    (mt/metadata-provider)
                  query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
              (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
                (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                               :create-queries :no}}
                  (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
                  (doseq [[label create-queries] [["without permission to run the card" :no]
                                                  ["with permission to run the card"    :query-builder]]]
                    (testing label
                      (data-perms/set-table-permission! group (mt/id :venues) :perms/create-queries create-queries)
                      (is (= "You don't have permissions to do that."
                             (mt/user-http-request user :post 403 (format "card/%d/public_link" card-id))))
                      (is (nil? (t2/select-one-fn :public_uuid :model/Card :id card-id))
                          "and the card stayed unpublished")))
                  (testing "an admin can publish it"
                    (is (=? {:uuid string?}
                            (mt/user-http-request :crowberto :post 200 (format "card/%d/public_link" card-id))))))))))))))

(deftest settings-manager-cannot-write-admin-only-settings-test
  (testing "the :setting application permission does not authorize writes to :internal settings"
    (mt/with-user-in-groups
      [group {:name "New Group"}
       user  [group]]
      (mt/with-premium-features #{:advanced-permissions}
        (perms/grant-application-permissions! group :setting)
        (testing "PUT /api/setting/:key -- :internal settings are not writable via the API"
          (doseq [k ["reset-token-ttl-hours" "mfa-challenge-signing-key" "store-api-url"]]
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request user :put 403 (str "setting/" k) {:value "87600"})))))
        (testing "PUT /api/setting/ -- the bulk endpoint enforces the same rules"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request user :put 403 "setting" {:reset-token-ttl-hours 87600
                                                                :store-api-url        "https://attacker.example"})))
          (is (not= "87600" (t2/select-one-fn :value :model/Setting :key "reset-token-ttl-hours"))))))))

(def ^:private authentication-setting->new-value
  "The authentication settings only admins can read and write, each with a value it does not have in these tests."
  {:enable-password-login    false
   :session-cookies          true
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
      (mt/with-premium-features #{:advanced-permissions :disable-password-login}
        (mt/with-temporary-raw-setting-values [ldap-enabled "true"]
          (mt/with-temporary-setting-values [google-auth-client-id    "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled      true
                                             enable-password-login    true
                                             session-cookies          false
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
      (mt/with-premium-features #{:advanced-permissions :disable-password-login}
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
