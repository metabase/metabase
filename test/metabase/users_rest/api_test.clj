(ns metabase.users-rest.api-test
  "Tests for /api/user endpoints."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.api.response :as api.response]
   [metabase.app-db.core :as mdb]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.util :as perms-util]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.session.models.session :as session]
   [metabase.sso.ldap-test-util :as ldap.test]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.users-rest.api :as api.user]
   [metabase.users.models.user :as user]
   [metabase.users.models.user-test :as user-test]
   [metabase.users.settings :as users.settings]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [throttle.core :as throttle]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures
  :once
  (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private user-defaults
  (delay
    (dissoc
     (merge
      (mt/object-defaults :model/User)
      {:date_joined true
       :id true
       :is_active true
       :last_login false
       :sso_source nil
       :login_attributes nil
       :updated_at true
       :locale nil
       :tenant_id false})
     :type)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |        Fetching Users -- GET /api/user, GET /api/user/current, GET /api/user/:id, GET /api/user/recipients     |
;;; +----------------------------------------------------------------------------------------------------------------+

;; ## /api/user/* AUTHENTICATION Tests
;; We assume that all endpoints for a given context are enforced by the same middleware, so we don't run the same
;; authentication test on every single individual endpoint
(deftest user-list-authentication-test
  (testing "authentication"
    (testing "GET /api/user"
      (is (= (get api.response/response-unauthentic :body)
             (client/client :get 401 "user"))))
    (testing "GET /api/user/current"
      (is (= (get api.response/response-unauthentic :body)
             (client/client :get 401 "user/current"))))))

(deftest user-list-test
  (testing "GET /api/user"
    (testing "Check that admins can get a list of all active Users"
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [result (->> ((mt/user-http-request :crowberto :get 200 "user") :data)
                          (filter mt/test-user?))]
          ;; since this is an admin, all keys are available on each user
          (is (= (set
                  (concat
                   user/admin-or-self-visible-columns
                   [:common_name :group_ids :personal_collection_id :tenant_collection_id :has_used_password]))
                 (->> result first keys set)))
          ;; just make sure all users are there by checking the emails
          (is (= #{"crowberto@metabase.com"
                   "lucky@metabase.com"
                   "rasta@metabase.com"}
                 (->> result (map :email) set))))
        (testing "with a query"
          (is (=? [{:email "lucky@metabase.com"}]
                  (->> (mt/user-http-request :crowberto :get 200 "user" :query "lUck")
                       :data
                       (filter mt/test-user?)))))
        (testing "with a query of the full name"
          (is (=? [{:email "rasta@metabase.com"}]
                  (->> (mt/user-http-request :crowberto :get 200 "user" :query "rasta toucan")
                       :data
                       (filter mt/test-user?)))))
        (testing "guard: with a query of the first name, the last name or the email"
          (doseq [query ["Rasta" "Toucan" "rasta@metabase"]]
            (is (=? [{:email "rasta@metabase.com"}]
                    (->> (mt/user-http-request :crowberto :get 200 "user" :query query)
                         :data
                         (filter mt/test-user?)))
                query)))))
    (testing "Check that non-admins cannot get a list of all active Users"
      (mt/with-non-admin-groups-no-root-collection-perms
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :lucky :get 403 "user")))
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :lucky :get 403 "user" :query "rasta")))))))

(mt/when-ee-evailable
 (deftest user-list-for-data-analysts-test
   (testing "GET /api/user"
     ;; data analysts may list users only while advanced-permissions is available
     (mt/with-premium-features #{:advanced-permissions}
       (testing "A data analyst can get a list of all active users"
         (mt/with-temp [:model/User {analyst-id :id :as analyst} {:first_name "Analyst"
                                                                  :last_name  "Testuser"
                                                                  :email      "analyst-list@metabase.com"
                                                                  :is_data_analyst true}]
           (let [result (->> (:data (mt/user-http-request analyst :get 200 "user"))
                             (filter #(or (mt/test-user? %) (= (:id %) analyst-id))))]
             (is (= #{"crowberto@metabase.com"
                      "lucky@metabase.com"
                      "rasta@metabase.com"
                      "analyst-list@metabase.com"}
                    (set (map :email result)))))))
       (testing "A sandboxed data analyst only sees themselves"
         (mt/with-temp [:model/User {_ :id :as analyst} {:first_name "Sandboxed"
                                                         :last_name  "Analyst"
                                                         :email      "sandboxed-analyst@metabase.com"
                                                         :is_data_analyst true}]
           (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
             (let [result (:data (mt/user-http-request analyst :get 200 "user"))]
               (is (= ["sandboxed-analyst@metabase.com"]
                      (map :email result)))))))))))

(deftest user-list-for-group-managers-test
  (testing "Group Managers"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temp
        [:model/PermissionsGroup {group-id1 :id} {:name "Cool Friends"}
         :model/PermissionsGroup {group-id2 :id} {:name "Rad Pals"}
         :model/PermissionsGroup {group-id3 :id} {:name "Good Folks"}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id group-id1 :is_group_manager true}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :lucky) :group_id group-id1 :is_group_manager false}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :crowberto) :group_id group-id2 :is_group_manager false}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :lucky) :group_id group-id2 :is_group_manager true}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id group-id3 :is_group_manager false}
         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :lucky) :group_id group-id3 :is_group_manager true}]
        (testing "admin can get users from any group"
          (is (= #{"lucky@metabase.com"
                   "rasta@metabase.com"}
                 (->> ((mt/user-http-request :crowberto :get 200 "user" :group_id group-id1) :data)
                      (filter mt/test-user?)
                      (map :email)
                      set)))
          (is (= #{"lucky@metabase.com"
                   "crowberto@metabase.com"}
                 (->> ((mt/user-http-request :crowberto :get 200 "user" :group_id group-id2) :data)
                      (filter mt/test-user?)
                      (map :email)
                      set)))
          (is (= #{"crowberto@metabase.com"
                   "rasta@metabase.com"
                   "lucky@metabase.com"}
                 (->> ((mt/user-http-request :crowberto :get 200 "user") :data)
                      (filter mt/test-user?)
                      (map :email)
                      set))))
        (testing "member but non-manager cannot get users"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :lucky :get 403 "user" :group_id group-id1))))
        (testing "manager of a different group cannot get users from groups they're not a member of"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "user" :group_id group-id2))))
        (if config/ee-available?
          ;; Group management is an EE feature
          (do
            (testing "manager can get all users in their group"
              (is (= #{"lucky@metabase.com"
                       "rasta@metabase.com"}
                     (->> ((mt/user-http-request :rasta :get 200 "user" :group_id group-id1) :data)
                          (filter mt/test-user?)
                          (map :email)
                          set))))
            (testing "manager can't get all users in another group"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :get 403 "user" :group_id group-id2))))
            (testing "manager can get all users"
              (is (= #{"lucky@metabase.com"
                       "rasta@metabase.com"
                       "crowberto@metabase.com"}
                     (->> ((mt/user-http-request :rasta :get 200 "user") :data)
                          (filter mt/test-user?)
                          (map :email)
                          set)))))
          ;; In OSS, non-admins have no way to see users, because group management is an EE feature
          (testing "in OSS, non-admins have no way to get users"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 "user" :group_id group-id1)))
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 "user")))
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :lucky :get 403 "user")))))))))

(defn- group-ids->sets [users]
  (for [user users]
    (update user :group_ids set)))

(defn- group-or-ids->user-group-memberships
  [group-or-ids]
  (map (fn [group-or-id] {:id (u/the-id group-or-id)}) group-or-ids))

(deftest user-recipients-list-oss-test
  (testing "GET /api/user/recipients without :email-restrict-recipients feature"
    (mt/with-premium-features #{}
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [crowberto "crowberto@metabase.com"
              lucky "lucky@metabase.com"
              rasta "rasta@metabase.com"]
          (testing "return all users for anyone"
            (is (= [crowberto lucky rasta]
                   (->> (:data (mt/user-http-request :rasta :get 200 "user/recipients"))
                        (filter mt/test-user?)
                        (map :email))))
            (is (= [crowberto lucky rasta]
                   (->> (:data (mt/user-http-request :rasta :get 200 "user/recipients"))
                        (filter mt/test-user?)
                        (map :email)))))
          (testing "not affected by the visibility setting"
            (doseq [visibility-value [:all :group :none]]
              (mt/with-temporary-setting-values [user-visibility visibility-value]
                (testing "`user-visibility` setting returns the default value"
                  (is (= :all (users.settings/user-visibility))))
                (testing "return all user by default"
                  (is (= [crowberto lucky rasta]
                         (->> (:data (mt/user-http-request :rasta :get 200 "user/recipients"))
                              (filter mt/test-user?)
                              (map :email)))))))))))))

(deftest user-recipients-list-ee-test
  (mt/with-premium-features #{:email-restrict-recipients}
    (testing "GET /api/user/recipients"
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [crowberto "crowberto@metabase.com"
              lucky "lucky@metabase.com"
              rasta "rasta@metabase.com"]
          (testing "Returns all users when user-visibility is all users"
            (mt/with-temporary-setting-values [user-visibility :all]
              (is (= [crowberto lucky rasta]
                     (->> ((mt/user-http-request :rasta :get 200 "user/recipients") :data)
                          (filter mt/test-user?)
                          (map :email))))))
          (testing "Returns all users when admin"
            (mt/with-temporary-setting-values [user-visibility "none"]
              (is (= [crowberto lucky rasta]
                     (->> ((mt/user-http-request :crowberto :get 200 "user/recipients") :data)
                          (filter mt/test-user?)
                          (map :email))))))
          (testing "Returns users in the group when user-visibility is same group"
            (mt/with-temporary-setting-values [user-visibility :group]
              (mt/with-temp
                [:model/PermissionsGroup {group-id1 :id} {:name "Test recipient group1"}
                 :model/PermissionsGroup {group-id2 :id} {:name "Test recipient group2"}
                 :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id group-id1}
                 :model/PermissionsGroupMembership _ {:user_id (mt/user->id :crowberto) :group_id group-id1}
                 :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta) :group_id group-id2}
                 :model/PermissionsGroupMembership _ {:user_id (mt/user->id :crowberto) :group_id group-id2}]
                (is (= [crowberto rasta]
                       (->> (:data (mt/user-http-request :rasta :get 200 "user/recipients"))
                            (map :email))))
                (testing "But returns self if the user is sandboxed"
                  (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
                    (is (= [rasta]
                           (->> ((mt/user-http-request :rasta :get 200 "user/recipients") :data)
                                (map :email)))))))))
          (testing "Returns only self when user-visibility is none"
            (mt/with-temporary-setting-values [user-visibility :none]
              (is (= [rasta]
                     (->> ((mt/user-http-request :rasta :get 200 "user/recipients") :data)
                          (filter mt/test-user?)
                          (map :email)))))))))))

(deftest ^:parallel admin-user-list-test
  (testing "GET /api/user"
    (testing "Check that admins can get a list of active Users. Should include additional admin Fields"
      (is (=? [{:email "crowberto@metabase.com"
                :first_name "Crowberto"
                :last_name "Corv"
                :is_superuser true
                :group_ids #{(u/the-id (perms-group/all-users))
                             (u/the-id (perms-group/admin))}
                :personal_collection_id pos-int?
                :common_name "Crowberto Corv"}
               {:email "lucky@metabase.com"
                :first_name "Lucky"
                :last_name "Pigeon"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Lucky Pigeon"}
               {:email "rasta@metabase.com"
                :first_name "Rasta"
                :last_name "Toucan"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Rasta Toucan"}]
              (->> ((mt/user-http-request :crowberto :get 200 "user") :data)
                   (filter mt/test-user?)
                   group-ids->sets))))))

(deftest ^:parallel admin-user-list-test-2
  (testing "GET /api/user"
    (testing "Get list of users with a group id"
      (is (=? [{:email "crowberto@metabase.com"
                :first_name "Crowberto"
                :last_name "Corv"
                :is_superuser true
                :group_ids #{(u/the-id (perms-group/all-users))
                             (u/the-id (perms-group/admin))}
                :personal_collection_id pos-int?
                :common_name "Crowberto Corv"}]
              (->> ((mt/user-http-request :crowberto :get 200 "user" :group_id (u/the-id (perms-group/admin))) :data)
                   (filter mt/test-user?)
                   group-ids->sets))))))

(deftest ^:parallel user-list-include-inactive-test
  (testing "GET /api/user?include_deactivated=true"
    (testing "Non-admins should *not* be allowed to pass in include_deactivated or status"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "user", :include_deactivated true)))
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "user", :status "all"))))))

(deftest ^:parallel user-list-include-inactive-test-2
  (testing "GET /api/user?include_deactivated=true"
    (testing "Pagination gets the total users _in query_, not including the Internal User"
      (is (=? {:total (t2/count :model/User :type "personal")}
              (mt/user-http-request :crowberto :get 200 "user" :status "all"))))))

(deftest ^:parallel user-list-zero-limit-returns-total-only-test
  (testing "GET /api/user?status=deactivated&limit=0 returns no rows but their total"
    (is (=? {:data [] :total int? :limit 0}
            (mt/user-http-request :crowberto :get 200 "user" :status "deactivated" :limit 0)))))

(deftest ^:parallel user-list-include-inactive-test-3
  (testing "GET /api/user?include_deactivated=true"
    (testing "for admins, it should include those inactive users as we'd expect"
      (is (=? [{:email "crowberto@metabase.com"
                :first_name "Crowberto"
                :last_name "Corv"
                :is_superuser true
                :group_ids #{(u/the-id (perms-group/all-users))
                             (u/the-id (perms-group/admin))}
                :personal_collection_id pos-int?
                :common_name "Crowberto Corv"}
               {:email "lucky@metabase.com"
                :first_name "Lucky"
                :last_name "Pigeon"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Lucky Pigeon"}
               {:email "rasta@metabase.com"
                :first_name "Rasta"
                :last_name "Toucan"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Rasta Toucan"}
               {:email "trashbird@metabase.com"
                :first_name "Trash"
                :last_name "Bird"
                :is_active false
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Trash Bird"}]
              (->> ((mt/user-http-request :crowberto :get 200 "user", :include_deactivated true) :data)
                   (filter mt/test-user?)
                   group-ids->sets))))))

(deftest ^:parallel user-list-include-inactive-test-3b
  (testing "GET /api/user?include_deactivated=true"
    (testing "for admins, it should include those inactive users as we'd expect"
      (is (=? [{:email "crowberto@metabase.com"
                :first_name "Crowberto"
                :last_name "Corv"
                :is_superuser true
                :group_ids #{(u/the-id (perms-group/all-users))
                             (u/the-id (perms-group/admin))}
                :personal_collection_id pos-int?
                :common_name "Crowberto Corv"}
               {:email "lucky@metabase.com"
                :first_name "Lucky"
                :last_name "Pigeon"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Lucky Pigeon"}
               {:email "rasta@metabase.com"
                :first_name "Rasta"
                :last_name "Toucan"
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Rasta Toucan"}
               {:email "trashbird@metabase.com"
                :first_name "Trash"
                :last_name "Bird"
                :is_active false
                :group_ids #{(u/the-id (perms-group/all-users))}
                :personal_collection_id pos-int?
                :common_name "Trash Bird"}]
              (->> ((mt/user-http-request :crowberto :get 200 "user", :status "all") :data)
                   (filter mt/test-user?)
                   group-ids->sets))))))

(deftest ^:parallel user-list-include-inactive-test-4
  (testing "GET /api/user?include_deactivated=false should return only active users"
    (is (= #{"crowberto@metabase.com"
             "lucky@metabase.com"
             "rasta@metabase.com"}
           (->> (mt/user-http-request :crowberto :get 200 "user", :include_deactivated false)
                :data
                (filter mt/test-user?)
                (map :email)
                set)))))

(deftest ^:parallel user-list-limit-test
  (testing "GET /api/user?limit=1&offset=1"
    (testing "Limit and offset pagination have defaults"
      (is (= (mt/user-http-request :crowberto :get 200 "user" :limit "1" :offset "0")
             (mt/user-http-request :crowberto :get 200 "user" :limit "1")))
      (is (= (mt/user-http-request :crowberto :get 200 "user" :limit "50" :offset "1")
             (mt/user-http-request :crowberto :get 200 "user" :offset "1"))))))

(deftest ^:parallel user-list-limit-test-2
  (testing "GET /api/user?limit=1&offset=1"
    (testing "Limit and offset pagination get the total"
      (is (= (t2/count :model/User :is_active true :type "personal")
             ((mt/user-http-request :crowberto :get 200 "user" :offset "1" :limit "1") :total))))))

(deftest ^:parallel user-list-limit-test-3
  (testing "GET /api/user?limit=1&offset=1"
    (testing "Limit and offset pagination works for user list"
      (let [first-three-users (:data (mt/user-http-request :crowberto :get 200 "user" :limit "3", :offset "0"))]
        (is (= 3
               (count first-three-users)))
        (is (= (drop 1 first-three-users)
               (:data (mt/user-http-request :crowberto :get 200 "user" :limit "2", :offset "1") :data)))))))

(deftest ^:parallel get-current-user-test
  (testing "GET /api/user/current"
    (testing "check that fetching current user will return extra fields like `is_active`"
      (mt/with-temp [:model/LoginHistory _ {:user_id (mt/user->id :rasta)
                                            :device_id (str (random-uuid))
                                            :timestamp #t "2021-03-18T19:52:41.808482Z"}
                     :model/Card _ {:name "card1" :display "table" :creator_id (mt/user->id :rasta)}]
        (is (=? {:email "rasta@metabase.com"
                 :first_name "Rasta"
                 :last_name "Toucan"
                 :common_name "Rasta Toucan"
                 :first_login "2021-03-18T19:52:41.808482Z"
                 :group_ids [(u/the-id (perms-group/all-users))]
                 :personal_collection_id pos-int?
                 :custom_homepage nil
                 :is_installer (= 1 (mt/user->id :rasta))
                 :has_invited_second_user (= 1 (mt/user->id :rasta))}
                (mt/user-http-request :rasta :get 200 "user/current")))))))

(deftest current-user-slack-account-test
  (doseq [[enabled? version metadata expected-status]
          [[true 0 nil "active"]
           [true 2 {:signing_secret_version 2} "active"]
           [true 2 {:signing_secret_version 1} "inactive"]
           [true 2 nil "inactive"]
           [false 2 {:signing_secret_version 2} "inactive"]]]
    (testing (str "Slack enabled=" enabled? ", version=" version ", metadata=" metadata)
      (mt/with-temporary-setting-values [slack-connect-client-id "test-client"
                                         slack-connect-client-secret "test-secret"
                                         slack-connect-enabled enabled?
                                         slack-connect-signing-secret-version version]
        (mt/with-temp [:model/User {user-id :id} {}]
          (is (nil? (:slack_account_status (mt/user-http-request user-id :get 200 "user/current"))))
          (mt/with-temp [:model/AuthIdentity _ {:user_id user-id
                                                :provider "slack-connect"
                                                :provider_id "U-LINKED"
                                                :metadata metadata}]
            (is (= expected-status
                   (:slack_account_status (mt/user-http-request user-id :get 200 "user/current"))))))))))

(deftest ^:parallel disconnect-slack-account-test
  (mt/with-temp [:model/User {user-id :id} {}
                 :model/User {other-user-id :id} {}
                 :model/AuthIdentity {slack-identity-id :id} {:user_id user-id
                                                              :provider "slack-connect"
                                                              :provider_id "U-DISCONNECT"}
                 :model/AuthIdentity {other-identity-id :id} {:user_id other-user-id
                                                              :provider "slack-connect"
                                                              :provider_id "U-DISCONNECT"}
                 :model/AuthIdentity {google-identity-id :id} {:user_id user-id
                                                               :provider "google"
                                                               :provider_id "U-DISCONNECT"}]
    (is (= "You don't have permissions to do that."
           (mt/user-http-request user-id :delete 403 (str "user/" other-user-id "/slack"))))
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :crowberto :delete 403 (str "user/" user-id "/slack"))))
    (is (t2/exists? :model/AuthIdentity :id slack-identity-id))
    (is (nil? (mt/user-http-request user-id :delete 204 (str "user/" user-id "/slack"))))
    (is (not (t2/exists? :model/AuthIdentity :id slack-identity-id)))
    (is (t2/exists? :model/AuthIdentity :id other-identity-id))
    (is (t2/exists? :model/AuthIdentity :id google-identity-id))
    (is (nil? (:slack_account_status (mt/user-http-request user-id :get 200 "user/current"))))
    (is (nil? (mt/user-http-request user-id :delete 204 (str "user/" user-id "/slack"))))))

(deftest ^:parallel disconnect-slack-account-revokes-slack-sessions-test
  (let [slack-session-key (session/generate-session-key)
        other-slack-session-key (session/generate-session-key)
        password-session-key (session/generate-session-key)]
    (mt/with-temp [:model/User {user-id :id} {:sso_source "slack"}
                   :model/AuthIdentity {slack-identity-id :id} {:user_id user-id
                                                                :provider "slack-connect"
                                                                :provider_id "U-SLACK-SESSION"}
                   :model/AuthIdentity {password-identity-id :id} {:user_id user-id
                                                                   :provider "password"
                                                                   :credentials {:password_hash "hash"
                                                                                 :password_salt "salt"}}
                   :model/Session {slack-session-id :id} {:id (session/generate-session-id)
                                                          :user_id user-id
                                                          :session_key slack-session-key
                                                          :auth_identity_id slack-identity-id}
                   :model/Session {other-slack-session-id :id} {:id (session/generate-session-id)
                                                                :user_id user-id
                                                                :session_key other-slack-session-key
                                                                :auth_identity_id slack-identity-id}
                   :model/Session {password-session-id :id} {:id (session/generate-session-id)
                                                             :user_id user-id
                                                             :session_key password-session-key
                                                             :auth_identity_id password-identity-id}]
      (is (nil? (client/client slack-session-key :delete 204 (str "user/" user-id "/slack"))))
      (is (not (t2/exists? :model/Session :id slack-session-id)))
      (is (not (t2/exists? :model/Session :id other-slack-session-id)))
      (is (t2/exists? :model/Session :id password-session-id))
      (is (= "Unauthenticated" (client/client slack-session-key :get 401 "user/current")))
      (is (= "Unauthenticated" (client/client other-slack-session-key :get 401 "user/current")))
      (is (nil? (:slack_account_status (client/client password-session-key :get 200 "user/current")))))))

(deftest ^:parallel get-current-user-test-2
  (testing "GET /api/user/current"
    (testing "check that `has_question_and_dashboard` is `true`."
      (mt/with-temp [:model/Dashboard _ {:name "dash1" :creator_id (mt/user->id :rasta)}
                     :model/Card _ {:name "card1" :display "table" :creator_id (mt/user->id :rasta)}
                     :model/Card _ {:name "model" :creator_id (mt/user->id :rasta) :type "model"}]
        (is (=? {:email "rasta@metabase.com"
                 :first_name "Rasta"
                 :last_name "Toucan"
                 :common_name "Rasta Toucan"
                 :group_ids [(u/the-id (perms-group/all-users))]
                 :personal_collection_id pos-int?
                 :has_question_and_dashboard true
                 :has_model true
                 :custom_homepage nil
                 :is_installer (= 1 (mt/user->id :rasta))
                 :has_invited_second_user (= 1 (mt/user->id :rasta))}
                (mt/user-http-request :rasta :get 200 "user/current")))))))

(deftest get-current-user-test-3
  (testing "GET /api/user/current"
    (testing "on a fresh instance, `has_question_and_dashboard` is `false`"
      (mt/with-empty-h2-app-db!
        (is (=? {:has_question_and_dashboard false}
                (mt/user-http-request :rasta :get 200 "user/current")))))))

(deftest get-current-user-test-4
  (testing "GET /api/user/current"
    (testing "on a fresh instance, `has_model` is `false`"
      (mt/with-empty-h2-app-db!
        (is (=? {:has_model false}
                (mt/user-http-request :rasta :get 200 "user/current")))))))

(deftest get-current-user-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (testing "admin without checkout works in main app"
        (is (=? {:worktree {:id mdb/default-worktree-id :is_default true}}
                (mt/user-http-request :crowberto :get 200 "user/current"))))
      (testing "admin who checked out worktree sees it"
        (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
        (try
          (is (=? {:worktree {:id worktree-id :branch "test-branch"}}
                  (mt/user-http-request :crowberto :get 200 "user/current")))
          (finally
            (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id nil}))))
      (testing "checkout back to main app shows default worktree"
        (is (=? {:worktree {:id mdb/default-worktree-id :is_default true}}
                (mt/user-http-request :crowberto :get 200 "user/current")))))))

(deftest get-current-user-transforms-permissions-test
  (testing "GET /api/user/current returns the transforms flags without any premium feature"
    (mt/with-premium-features #{}
      (testing "a superuser"
        (is (=? {:permissions {:can_access_transforms            true
                               :can_create_transforms            true
                               :can_create_transform_collections true
                               :can_create_transform_jobs        true
                               :can_create_transform_tags        true
                               :can_create_python_libraries      false}}
                (mt/user-http-request :crowberto :get 200 "user/current"))))
      (testing "a superuser where synced content is read-only"
        (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
          (is (=? {:permissions {:can_access_transforms            true
                                 :can_create_transforms            false
                                 :can_create_transform_collections false
                                 :can_create_transform_jobs        true
                                 :can_create_transform_tags        false}}
                  (mt/user-http-request :crowberto :get 200 "user/current")))))
      (testing "a user who is neither a superuser nor a data analyst"
        (is (=? {:permissions {:can_access_transforms            false
                               :can_create_transforms            false
                               :can_create_transform_collections false
                               :can_create_transform_jobs        false
                               :can_create_transform_tags        false
                               :can_create_python_libraries      false}}
                (mt/user-http-request :rasta :get 200 "user/current")))))))

(deftest get-current-user-transforms-create-flags-agree-with-create-endpoints-test
  (testing "GET /api/user/current says which transforms entities a data analyst without the transforms permission may create, as their create endpoints answer"
    (mt/when-ee-evailable
     (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
       (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-python}
         (mt/with-no-data-perms-for-all-users!
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/with-model-cleanup [:model/Collection :model/TransformJob :model/TransformTag]
               (is (=? {:permissions {:can_create_transforms            false
                                      :can_create_transform_collections true
                                      :can_create_transform_jobs        true
                                      :can_create_transform_tags        true
                                      :can_create_python_libraries      false}}
                       (mt/user-http-request :lucky :get 200 "user/current")))
               (mt/user-http-request :lucky :post 200 "collection" {:name "Flags folder" :namespace "transforms"})
               (mt/user-http-request :lucky :post 200 "transform-job" {:name "Flags job" :schedule "0 0 0 * * ?"})
               (mt/user-http-request :lucky :post 200 "transform-tag" {:name "Flags tag"})
               (mt/user-http-request :lucky :put 403 "ee/transforms-python/library/common" {:source "x = 1"})))))))))

(deftest get-current-user-can-access-transforms-agrees-with-transform-list-test
  (testing "GET /api/user/current says a user may use transforms whenever GET /api/transform lists transforms for them"
    (mt/when-ee-evailable
     (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
       (mt/with-premium-features #{:advanced-permissions :transforms-basic}
         (mt/with-no-data-perms-for-all-users!
           (mt/with-temp [:model/Transform {transform-id :id} {}]
             (let [can-access-transforms #(get-in (mt/user-http-request :lucky :get 200 "user/current")
                                                  [:permissions :can_access_transforms])]
               (testing "a data analyst with the transforms permission on no database"
                 (mt/with-data-analyst-role! (mt/user->id :lucky)
                   (is (some #(= transform-id (:id %)) (mt/user-http-request :lucky :get 200 "transform")))
                   (is (true? (can-access-transforms)))))
               (testing "the same user without the data analyst role"
                 (is (= "You don't have permissions to do that."
                        (mt/user-http-request :lucky :get 403 "transform")))
                 (is (false? (can-access-transforms))))))))))))

(deftest get-current-user-custom-homepage-test
  (testing "GET /api/user/current"
    (testing "Custom homepage"
      (testing "If id is set but not enabled it is not included"
        (mt/with-temporary-setting-values [custom-homepage false
                                           custom-homepage-dashboard 1]
          (is (nil? (:custom_homepage (mt/user-http-request :rasta :get 200 "user/current")))))))))

(deftest get-current-user-custom-homepage-test-2
  (testing "GET /api/user/current"
    (testing "Custom homepage"
      (testing "Not If enabled and set but"
        (testing "user cannot read"
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-temp [:model/Collection {coll-id :id} {:name "Collection"}
                           :model/Dashboard {dash-id :id} {:name "Dashboard Homepage"
                                                           :collection_id coll-id}]
              (mt/with-temporary-setting-values [custom-homepage true
                                                 custom-homepage-dashboard dash-id]
                (is (nil? (:custom_homepage (mt/user-http-request :rasta :get 200 "user/current"))))))))
        (testing "Dashboard is archived"
          (mt/with-temp [:model/Collection {coll-id :id} {:name "Collection"}
                         :model/Dashboard {dash-id :id} {:name "Dashboard Homepage"
                                                         :archived true
                                                         :collection_id coll-id}]
            (mt/with-temporary-setting-values [custom-homepage true
                                               custom-homepage-dashboard dash-id]
              (is (nil? (:custom_homepage (mt/user-http-request :rasta :get 200 "user/current")))))))
        (testing "Dashboard doesn't exist"
          (mt/with-temporary-setting-values [custom-homepage true
                                             custom-homepage-dashboard Long/MAX_VALUE]
            (is (nil? (:custom_homepage (mt/user-http-request :rasta :get 200 "user/current"))))))))))

(deftest get-current-user-custom-homepage-test-3
  (testing "GET /api/user/current"
    (testing "Custom homepage"
      (testing "Otherwise is set"
        (mt/with-model-cleanup [:model/Collection]
          (let [[{coll-id :id}] (collection/create-collections! [{:name "Collection"}])]
            (mt/with-temp [:model/Dashboard {dash-id :id} {:name "Dashboard Homepage"
                                                           :collection_id coll-id}]
              (mt/with-temporary-setting-values [custom-homepage true
                                                 custom-homepage-dashboard dash-id]
                (is (=? {:first_name "Rasta"
                         :custom_homepage {:dashboard_id dash-id}}
                        (mt/user-http-request :rasta :get 200 "user/current")))))))))))

(deftest get-current-user-custom-homepage-test-4
  (testing "GET /api/user/current"
    (testing "Custom homepage"
      (testing "If id does not point to a dashboard is nil"
        (mt/with-temporary-setting-values [custom-homepage true
                                           custom-homepage-dashboard -3]
          (is (nil? (:custom_homepage (mt/user-http-request :rasta :get 200 "user/current")))))))))

(deftest get-current-user-query-permissions-test
  (testing "GET /api/user/current includes can_create_queries and can_create_native_queries"
    (mt/with-premium-features #{}
      (letfn [(user-permissions [user]
                (-> (mt/user-http-request user :get 200 "user/current")
                    :permissions))]
        (testing "admins should have both permissions true"
          (is (partial= {:can_create_queries        true
                         :can_create_native_queries true}
                        (user-permissions :crowberto))))
        (testing "user with query-builder-and-native on a non-sample DB"
          (mt/with-temp [:model/Database {db-id :id} {:is_sample false}]
            (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                         :create-queries :query-builder-and-native}}
              (is (partial= {:can_create_queries        true
                             :can_create_native_queries true}
                            (user-permissions :rasta))))))
        (testing "user with only query-builder (no native) on a non-sample DB"
          (mt/with-temp [:model/Database {db-id :id} {:is_sample false}]
            (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                         :create-queries :query-builder}}
              (is (partial= {:can_create_queries        true
                             :can_create_native_queries false}
                            (user-permissions :rasta))))))
        (testing "user with no query permissions on non-sample DBs"
          (mt/with-temp [:model/Database {db-id :id} {:is_sample false}]
            (mt/with-all-users-data-perms-graph! {db-id {:view-data      :unrestricted
                                                         :create-queries :no}}
              (is (partial= {:can_create_queries        false
                             :can_create_native_queries false}
                            (user-permissions :rasta))))))
        (testing "at least one non-sample DB with native permission is enough"
          (mt/with-temp [:model/Database {db1-id :id} {:is_sample false}
                         :model/Database {db2-id :id} {:is_sample false}]
            (mt/with-all-users-data-perms-graph! {db1-id {:view-data      :unrestricted
                                                          :create-queries :no}
                                                  db2-id {:view-data      :unrestricted
                                                          :create-queries :query-builder-and-native}}
              (is (partial= {:can_create_queries        true
                             :can_create_native_queries true}
                            (user-permissions :rasta))))))))))

(deftest can-create-queries-ignores-published-tables-oss-test
  (testing "In OSS, can_create_queries should NOT consider published tables"
    (mt/with-premium-features #{}
      (letfn [(user-permissions [user]
                (-> (mt/user-http-request user :get 200 "user/current")
                    :permissions))]
        (testing "user with collection permission on published table should still have can_create_queries false"
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Table      {table-id :id}      {:db_id (mt/id)}
                         :model/TableUserSettings _            {:table_id      table-id
                                                                :is_published  true
                                                                :collection_id collection-id}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) collection-id)
            (mt/with-no-data-perms-for-all-users!
              (is (partial= {:can_create_queries        false
                             :can_create_native_queries false}
                            (user-permissions :rasta))
                  "Published tables should NOT grant can_create_queries in OSS"))))))))

(deftest ^:parallel get-user-test
  (mt/with-premium-features #{}
    (testing "GET /api/user/:id"
      (testing "should return a smaller set of fields"
        (let [resp (mt/user-http-request :rasta :get 200 (str "user/" (mt/user->id :rasta)))]
          (is (= [{:id (:id (perms-group/all-users))}]
                 (:user_group_memberships resp)))
          (is (=? {:email "rasta@metabase.com"
                   :first_name "Rasta"
                   :last_name "Toucan"
                   :common_name "Rasta Toucan"}
                  resp)))))))

(deftest ^:parallel get-user-test-2
  (mt/with-premium-features #{}
    (testing "GET /api/user/:id"
      (testing "Check that a non-superuser CANNOT fetch someone else's user details"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 (str "user/" (mt/user->id :trashbird)))))))))

(deftest ^:parallel get-user-superuser-fetch-another-user-test
  (mt/with-premium-features #{}
    (testing "GET /api/user/:id"
      (testing "A superuser should be allowed to fetch another users data"
        (let [resp (mt/user-http-request :crowberto :get 200 (str "user/" (mt/user->id :rasta)))]
          (is (= [{:id (:id (perms-group/all-users))}]
                 (:user_group_memberships resp)))
          (is (=? {:email "rasta@metabase.com"
                   :first_name "Rasta"
                   :last_name "Toucan"
                   :common_name "Rasta Toucan"}
                  resp)))))))

(deftest ^:parallel get-user-non-personal-users-test
  (testing "GET /api/user/:id"
    (testing "returns 404 for API-key pseudo-users, even for admins (UXW-4240)"
      (mt/with-temp [:model/User {api-key-user-id :id} {:type :api-key}]
        (is (= "Not found."
               (mt/user-http-request :crowberto :get 404 (str "user/" api-key-user-id))))))
    (testing "returns 404 for the internal user"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 (str "user/" config/internal-mb-user-id)))))))

(deftest get-user-structured-attributes-test
  (testing "GET /api/user/:id"
    (testing "includes structured_attributes that tracks attribute provenance"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "structured@test.com"
                                       :password "p@ssw0rd"
                                       :login_attributes {"role" "admin"
                                                          "department" "engineering"}}]
        (auth-identity/set-password! (:id user) "p@ssw0rd")
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (testing "response includes structured_attributes"
            (is (contains? response :structured_attributes)))
          (testing "structured_attributes has correct format for login attributes"
            (is (= {:role {:source "user" :frozen false :value "admin"}
                    :department {:source "user" :frozen false :value "engineering"}}
                   (:structured_attributes response))))
          (testing "structured_attributes is included for self-fetch"
            (let [self-response (mt/client {:username "structured@test.com" :password "p@ssw0rd"}
                                           :get 200 (str "user/" (:id user)))]
              (is (contains? self-response :structured_attributes)))))))))

(deftest get-user-structured-attributes-comprehensive-test
  (testing "GET /api/user/:id structured_attributes"
    (testing "with JWT attributes"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "jwt@test.com"
                                       :jwt_attributes {"role" "viewer"
                                                        "env" "production"}
                                       :login_attributes {"role" "admin"
                                                          "department" "engineering"}}]
        (auth-identity/set-password! (:id user) "p@ssw0rd")
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (testing "User attributes override jwt attributes when keys conflict"
            (is (= {:role {:source "user" :frozen false :value "admin"
                           :original {:source "jwt" :frozen false :value "viewer"}}
                    :env {:source "jwt" :frozen false :value "production"}
                    :department {:source "user" :frozen false :value "engineering"}}
                   (:structured_attributes response)))))))
    (testing "with only login attributes"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "login@test.com"
                                       :jwt_attributes nil
                                       :login_attributes {"key1" "value1"
                                                          "key2" "value2"}}]
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (is (= {:key1 {:source "user" :frozen false :value "value1"}
                  :key2 {:source "user" :frozen false :value "value2"}}
                 (:structured_attributes response))))))
    (testing "with no attributes"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "empty@test.com"
                                       :jwt_attributes nil
                                       :login_attributes nil}]
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (is (= {}
                 (:structured_attributes response))))))
    (testing "with empty attribute maps"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "emptymap@test.com"
                                       :jwt_attributes {}
                                       :login_attributes {}}]
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (is (= {}
                 (:structured_attributes response))))))
    (testing "JWT attributes preserve original value when overriding"
      (mt/with-temp [:model/User user {:first_name "Test"
                                       :last_name "User"
                                       :email "override@test.com"
                                       :jwt_attributes {"shared" "jwt-value"}
                                       :login_attributes {"shared" "user-value"
                                                          "unique" "only-user"}}]
        (let [response (mt/user-http-request :crowberto :get 200 (str "user/" (:id user)))]
          (testing "overridden attribute shows original value"
            (is (= {:source "user"
                    :frozen false
                    :value "user-value"
                    :original {:source "jwt" :frozen false :value "jwt-value"}}
                   (get-in response [:structured_attributes :shared]))))
          (testing "non-overridden attribute has no original"
            (is (= {:source "user" :frozen false :value "only-user"}
                   (get-in response [:structured_attributes :unique])))))))))

(deftest update-user-test-structured-attributes-not-in-put-response
  (testing "PUT /api/user/:id"
    (testing "structured_attributes is not included in PUT response"
      (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                                :last_name "User"
                                                :email "test@metabase.com"
                                                :login_attributes {"role" "user"}}]
        (let [response (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                             {:first_name "Updated"})]
          (testing "PUT response does not include structured_attributes"
            (is (not (contains? response :structured_attributes))))
          (testing "but GET still returns structured_attributes"
            (let [get-response (mt/user-http-request :crowberto :get 200 (str "user/" user-id))]
              (is (contains? get-response :structured_attributes))
              (is (= {:role {:source "user" :frozen false :value "user"}}
                     (:structured_attributes get-response))))))))))

(deftest ^:parallel update-api-key-user-test
  (testing "PUT /api/user/:id"
    (testing "returns 404 for API-key pseudo-users, so login_attributes etc. cannot be set on them (UXW-4240)"
      (mt/with-temp [:model/User {api-key-user-id :id} {:type :api-key}]
        (is (= "Not found."
               (mt/user-http-request :crowberto :put 404 (str "user/" api-key-user-id)
                                     {:login_attributes {"cat" 50}
                                      :first_name       "Updated"})))
        (testing "nothing was updated"
          (is (=? {:login_attributes nil
                   :first_name       (comp not #{"Updated"})}
                  (t2/select-one [:model/User :login_attributes :first_name] :id api-key-user-id))))))))

(deftest combine-function-test
  (testing "combine function merges attributes correctly"
    (testing "basic merging"
      (is (= {"key1" {:source :user :frozen false :value "value1"}
              "key2" {:source :jwt :frozen false :value "value2"}}
             (#'api.user/combine {:user {"key1" "value1"}
                                  :jwt {"key2" "value2"}}
                                 nil))))
    (testing "User overrides user attributes"
      (is (= {"key" {:source :user
                     :frozen false
                     :value "user-value"
                     :original {:source :jwt :frozen false :value "jwt-value"}}}
             (#'api.user/combine {:user {"key" "user-value"}
                                  :jwt {"key" "jwt-value"}}
                                 nil))))
    (testing "system attributes are frozen"
      (is (= {"@system.key" {:source :system :frozen true :value "system-value"}}
             (#'api.user/combine {}
                                 {"@system.key" "system-value"}))))
    (testing "empty inputs produce empty output"
      (is (= {}
             (#'api.user/combine {:user nil :jwt nil} nil)))
      (is (= {}
             (#'api.user/combine {:user {} :jwt {}} nil))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Creating a new User -- POST /api/user                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest create-user-test
  (testing "POST /api/user"
    (testing "Test that we can create a new User"
      (mt/with-premium-features #{}
        (let [user-name (mt/random-name)
              email (mt/random-email)]
          (mt/with-model-cleanup [:model/User]
            (mt/with-fake-inbox
              (let [resp (mt/user-http-request :crowberto :post 200 "user"
                                               {:first_name user-name
                                                :last_name user-name
                                                :email email
                                                :login_attributes {:test "value"}})]
                (is (= (merge @user-defaults
                              {:email email
                               :first_name user-name
                               :last_name user-name
                               :common_name (str user-name " " user-name)
                               :jwt_attributes nil
                               :login_attributes {:test "value"}})
                       (-> resp
                           mt/boolean-ids-and-timestamps
                           (dissoc :user_group_memberships))))
                (is (= [{:id (:id (perms-group/all-users))}]
                       (:user_group_memberships resp)))))))))))

(deftest create-user-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [email "worktree-user@example.com"]
        (mt/with-model-cleanup [:model/User]
          (is (= "Users can only be added in the default worktree."
                 (mt/user-http-request :crowberto :post 400 "user" (worktree.tu/worktree-request-options worktree-id)
                                       {:first_name "Test" :last_name "User" :email email})))
          (is (not (t2/exists? :model/User :email email))))))))

(deftest create-user-creates-personal-collection-test
  (testing "POST /api/user"
    (testing "creates the new User's Personal Collection as part of the request (#78430)"
      (mt/with-model-cleanup [:model/User :model/Collection]
        (mt/with-fake-inbox
          (let [user-id (u/the-id (mt/user-http-request :crowberto :post 200 "user"
                                                        {:first_name "Personal"
                                                         :last_name  "Collection"
                                                         :email      (mt/random-email)}))]
            (testing "the Collection row exists without anything having hydrated :personal_collection_id"
              (is (some? (t2/select-one :model/Collection :personal_owner_id user-id))))
            (testing "so it is immediately visible to GET /api/collection?personal-only=true"
              (is (contains? (into #{} (map :personal_owner_id)
                                   (mt/user-http-request :crowberto :get 200 "collection" :personal-only true))
                             user-id)))))))))

(deftest ^:parallel create-user-non-superuser-test
  (testing "POST /api/user"
    (testing "Check that non-superusers are denied access"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 "user"
                                   {:first_name "whatever"
                                    :last_name "whatever"
                                    :email "whatever@whatever.com"}))))))

(deftest ^:parallel create-user-existing-email-test
  (testing "POST /api/user"
    (testing "Attempting to create a new user with the same email as an existing user should fail"
      (is (=? {:errors {:email "Email address already in use."}}
              (mt/user-http-request :crowberto :post 400 "user"
                                    {:first_name "Something"
                                     :last_name "Random"
                                     :email (:email (mt/fetch-user :rasta))}))))))

(deftest ^:parallel create-user-validate-input-test
  (testing "POST /api/user"
    (testing "Test input validations"
      (is (=? {:errors {:email "value must be a valid email address."}}
              (mt/user-http-request :crowberto :post 400 "user"
                                    {:first_name "whatever"
                                     :last_name "whatever"})))
      (is (=? {:errors {:email "value must be a valid email address."}}
              (mt/user-http-request :crowberto :post 400 "user"
                                    {:first_name "whatever"
                                     :last_name "whatever"
                                     :email "whatever"}))))))

(defn- do-with-temp-user-email! [f]
  (let [email (mt/random-email)]
    (try
      (f email)
      (finally (t2/delete! :model/User :email email)))))

(defmacro ^:private with-temp-user-email! [[email-binding] & body]
  `(do-with-temp-user-email! (fn [~email-binding] ~@body)))

(deftest create-user-setup-source-test
  (testing "POST /api/user"
    (testing "Inviting a teammate from the setup page should create a user with admin permissions"
      (mt/with-model-cleanup [:model/User]
        (mt/with-fake-inbox
          (let [resp (mt/user-http-request :crowberto :post 200 "user"
                                           {:first_name (mt/random-name)
                                            :last_name (mt/random-name)
                                            :email (mt/random-email)
                                            :source "setup"})]
            (is (=? [{:id (:id (perms-group/all-users))} {:id (:id (perms-group/admin))}]
                    (:user_group_memberships resp)))
            (is (true? (:is_superuser resp)))))))))

(deftest create-user-invite-target-validation-test
  (testing "POST /api/user rejects a malformed invite_target"
    (let [base {:first_name "Cam" :last_name "Era" :email (mt/random-email)}]
      (testing "type outside the dashboard/question enum"
        (mt/user-http-request :crowberto :post 400 "user"
                              (assoc base :invite_target {:type "collection" :id 1 :name "Q3"})))
      (testing "non-positive id"
        (mt/user-http-request :crowberto :post 400 "user"
                              (assoc base :invite_target {:type "dashboard" :id 0 :name "Q3"})))
      (testing "blank name"
        (mt/user-http-request :crowberto :post 400 "user"
                              (assoc base :invite_target {:type "dashboard" :id 1 :name ""}))))))

(deftest create-user-set-groups-test
  (testing "POST /api/user"
    (mt/with-premium-features #{}
      (testing "we should be able to put a User in groups the same time we create them"
        (mt/with-temp [:model/PermissionsGroup group-1 {:name "Group 1"}
                       :model/PermissionsGroup group-2 {:name "Group 2"}]
          (with-temp-user-email! [email]
            (mt/user-http-request :crowberto :post 200 "user"
                                  {:first_name "Cam"
                                   :last_name "Era"
                                   :email email
                                   :user_group_memberships (group-or-ids->user-group-memberships
                                                            [(perms-group/all-users) group-1 group-2])})
            (is (= #{"All Users" "Group 1" "Group 2"}
                   (user-test/user-group-names (t2/select-one :model/User :email email))))))))))

(deftest create-user-set-groups-test-2
  (testing "POST /api/user"
    (testing (str "If you forget the All Users group it should fail, because you cannot have a User that's not in the "
                  "All Users group. The whole API call should fail and no user should be created, even though the "
                  "permissions groups get set after the User is created")
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/PermissionsGroup group {:name "Group"}]
          (with-temp-user-email! [email]
            (mt/user-http-request :crowberto :post 400 "user"
                                  {:first_name "Cam"
                                   :last_name "Era"
                                   :email email
                                   :user_group_memberships (group-or-ids->user-group-memberships [group])})
            (is (not (t2/exists? :model/User {:where [:= [:lower :email] (u/lower-case-en email)]})))))))))

(defn- superuser-and-admin-pgm-info [email]
  {:is-superuser? (t2/select-one-fn :is_superuser :model/User {:where [:= [:lower :email] (u/lower-case-en email)]})
   :pgm-exists? (t2/exists? :model/PermissionsGroupMembership
                            :user_id (t2/select-one-pk :model/User {:where [:= [:lower :email] (u/lower-case-en email)]})
                            :group_id (u/the-id (perms-group/admin)))})

(deftest create-user-add-to-admin-group-test
  (testing "POST /api/user"
    (testing (str "We should be able to put someone in the Admin group when we create them by including the admin "
                  "group in group_ids")
      (mt/with-premium-features #{}
        (with-temp-user-email! [email]
          (mt/user-http-request :crowberto :post 200 "user"
                                {:first_name "Cam"
                                 :last_name "Era"
                                 :email email
                                 :user_group_memberships (group-or-ids->user-group-memberships
                                                          [(perms-group/all-users) (perms-group/admin)])})
          (is (= {:is-superuser? true, :pgm-exists? true}
                 (superuser-and-admin-pgm-info email))))))))

(deftest create-user-add-to-admin-group-test-2
  (testing "POST /api/user"
    (testing (str "for whatever reason we don't let you set is_superuser in the POST endpoint so if someone tries to "
                  "pass that it should get ignored")
      (with-temp-user-email! [email]
        (mt/user-http-request :crowberto :post 200 "user"
                              {:first_name "Cam"
                               :last_name "Era"
                               :email email
                               :is_superuser true})
        (is (= {:is-superuser? false, :pgm-exists? false}
               (superuser-and-admin-pgm-info email)))))))

(deftest create-user-must-assign-to-all-users-group
  (testing "POST /api/user"
    (testing "Creating a tenant user automatically assigns them to All tenant users group even when other groups are specified"
      (mt/with-temp [:model/PermissionsGroup group-1 {:name "Custom Group 1"}
                     :model/PermissionsGroup group-2 {:name "Custom Group 2"}]
        (let [user-name (mt/random-name)
              email     (mt/random-email)]
          (mt/with-model-cleanup [:model/User]
            (mt/with-fake-inbox
              (let [resp (mt/user-http-request :crowberto :post 400 "user"
                                               {:first_name             user-name
                                                :last_name              user-name
                                                :email                  email
                                                :user_group_memberships (group-or-ids->user-group-memberships
                                                                         [group-1 group-2])})]
                (is (= "You cannot add or remove users to/from the 'All Users' group." resp))))))))))

(deftest create-user-mixed-case-email
  (testing "POST /api/user/:id"
    (testing "can create a new User with a mixed case email and the email is normalized to lower case"
      (let [user-name (mt/random-name)
            email (mt/random-email)]
        (is (= email
               (:email (mt/with-fake-inbox
                         (try
                           (mt/boolean-ids-and-timestamps
                            (mt/user-http-request :crowberto :post 200 "user"
                                                  {:first_name user-name
                                                   :last_name user-name
                                                   :email (u/upper-case-en email)
                                                   :login_attributes {:test "value"}}))
                           (finally
                             ;; clean up after ourselves
                             (t2/delete! :model/User :email email)))))))))))

(deftest create-user-mixed-case-email-2
  (testing "POST /api/user/:id"
    (testing "attempting to create a new user with an email with case mutations of an existing email should fail"
      (is (=? {:errors     {:email "Email address already in use."}
               :error_code "email-already-in-use"}
              (mt/user-http-request :crowberto :post 400 "user"
                                    {:first_name "Something"
                                     :last_name "Random"
                                     :email (u/upper-case-en (:email (mt/fetch-user :rasta)))}))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Updating a User -- PUT /api/user/:id                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(mi/define-simple-hydration-method include-personal-collection-name
  ::personal-collection-name
  "Hydrate `::personal-collection-name`. This is just for tests."
  [user]
  (t2/select-one-fn :name :model/Collection :id (:personal_collection_id user)))

(deftest admin-update-other-user-test
  (testing "PUT /api/user/:id"
    (testing "test that admins can edit other Users\n"
      (mt/with-premium-features #{}
        (mt/with-model-cleanup [:model/User]
          (let [[{user-id :id}] (user/create-users! [{:first_name "Cam"
                                                      :last_name "Era"
                                                      :email "cam.era@metabase.com"
                                                      :is_superuser true}])]
            (mt/with-temp [:model/Collection _ {}]
              (letfn [(user [] (into {} (-> (t2/select-one [:model/User :id :first_name :last_name :is_superuser :email], :id user-id)
                                            (t2/hydrate :personal_collection_id ::personal-collection-name)
                                            (dissoc :id :personal_collection_id :common_name))))]
                (testing "before API call"
                  (is (= {:first_name "Cam"
                          :last_name "Era"
                          :is_superuser true
                          :email "cam.era@metabase.com"
                          ::personal-collection-name "Cam Era's Personal Collection"}
                         (user))))
                (testing "response"
                  (let [resp (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                                   {:last_name "Eron"
                                                    :email "cam.eron@metabase.com"})]
                    (is (= (group-or-ids->user-group-memberships [(perms-group/all-users)
                                                                  (perms-group/admin)])
                           (:user_group_memberships resp)))
                    (is (= (merge
                            @user-defaults
                            {:common_name "Cam Eron"
                             :email "cam.eron@metabase.com"
                             :first_name "Cam"
                             :last_name "Eron"
                             :jwt_attributes nil
                             :is_superuser true})
                           (-> (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                                     {:last_name "Eron"
                                                      :email "cam.eron@metabase.com"})
                               (dissoc :user_group_memberships)
                               mt/boolean-ids-and-timestamps)))))
                (testing "after API call"
                  (is (= {:first_name "Cam"
                          :last_name "Eron"
                          :is_superuser true
                          :email "cam.eron@metabase.com"
                          ::personal-collection-name "Cam Eron's Personal Collection"}
                         (user))))))))))))

(deftest update-login-attributes-test
  (testing "PUT /api/user/:id"
    (testing "Test that we can update login attributes after a user has been created"
      (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                                :last_name "User"
                                                :email "testuser@metabase.com"
                                                :is_superuser true}]
        (is (= (merge
                @user-defaults
                {:is_superuser true
                 :email "testuser@metabase.com"
                 :first_name "Test"
                 :login_attributes {:test "value"}
                 :jwt_attributes nil
                 :common_name "Test User"
                 :last_name "User"})
               (-> (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                         {:email "testuser@metabase.com"
                                          :login_attributes {:test "value"}})
                   (dissoc :user_group_memberships)
                   mt/boolean-ids-and-timestamps)))))))

(deftest update-login-attributes-with-different-value-types-test
  (testing "PUT /api/user/:id"
    (testing "Non-string attributes are converted to strings"
      (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                                :last_name "User"
                                                :email "testuser-types@metabase.com"}]
        (let [response (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                             {:login_attributes {:string-attr "hello"
                                                                 :number-attr 42
                                                                 :float-attr 3.14
                                                                 :bool-true true
                                                                 :bool-false false}})]
          (is (= {:string-attr "hello"
                  :number-attr "42"
                  :float-attr "3.14"
                  :bool-true "true"
                  :bool-false "false"}
                 (:login_attributes response)))
          (testing "values are persisted correctly in the database"
            (is (= {"string-attr" "hello"
                    "number-attr" "42"
                    "float-attr" "3.14"
                    "bool-true" "true"
                    "bool-false" "false"}
                   (t2/select-one-fn :login_attributes :model/User :id user-id)))))))))

(deftest create-user-with-different-attribute-types-test
  (testing "POST /api/user"
    (testing "Non-string attributes are converted to strings"
      (with-temp-user-email! [email]
        (let [response (mt/user-http-request :crowberto :post 200 "user"
                                             {:first_name "Attribute"
                                              :last_name "Types"
                                              :email email
                                              :login_attributes {:string-val "test-string"
                                                                 :integer-val 123
                                                                 :decimal-val 45.67
                                                                 :boolean-true true
                                                                 :boolean-false false}})]
          (is (= {:string-val "test-string"
                  :integer-val "123"
                  :decimal-val "45.67"
                  :boolean-true "true"
                  :boolean-false "false"}
                 (:login_attributes response)))
          (testing "values are persisted correctly in the database"
            (is (= {"string-val" "test-string"
                    "integer-val" "123"
                    "decimal-val" "45.67"
                    "boolean-true" "true"
                    "boolean-false" "false"}
                   (t2/select-one-fn :login_attributes :model/User :id (:id response))))))))))

(deftest login-attributes-cannot-start-with-at-symbol
  (testing "PUT /api/user/:id"
    (testing "We can't create login attributes starting with `@`"
      (mt/with-temp [:model/User {user-id :id} {:first_name   "Test"
                                                :last_name    "User"
                                                :email        "testuser@metabase.com"
                                                :is_superuser true}]
        (is (=? {:errors {:login_attributes #(str/includes? % "must not start with `@`")}}
                (mt/user-http-request :crowberto :put 400 (str "user/" user-id)
                                      {:email            "testuser@metabase.com"
                                       :login_attributes {"@foo" "foo"}}))))))
  (testing "POST /api/user"
    (let [user-name (mt/random-name)
          email     (mt/random-email)]
      (mt/with-model-cleanup [:model/User]
        (mt/with-fake-inbox
          (is (=? {:errors {:login_attributes #(str/includes? % "must not start with `@`")}}
                  (mt/user-http-request :crowberto :post 400 "user"
                                        {:first_name       user-name
                                         :last_name        user-name
                                         :email            email
                                         :login_attributes {"@foo" "bar"}}))))))))

(deftest login-attributes-must-be-scalar-test
  (doseq [attr-value [["50" "1"] []]]
    (testing (format "login attribute value %s" (pr-str attr-value))
      (testing "PUT /api/user/:id"
        (mt/with-temp [:model/User {user-id :id} {}]
          (is (=? {:errors {:login_attributes some?}}
                  (mt/user-http-request :crowberto :put 400 (str "user/" user-id)
                                        {:login_attributes {"cat" attr-value}})))
          (is (nil? (t2/select-one-fn :login_attributes :model/User :id user-id)))))
      (testing "POST /api/user"
        (mt/with-model-cleanup [:model/User]
          (mt/with-fake-inbox
            (let [email (mt/random-email)]
              (is (=? {:errors {:login_attributes some?}}
                      (mt/user-http-request :crowberto :post 400 "user"
                                            {:first_name       "Test"
                                             :last_name        "User"
                                             :email            email
                                             :login_attributes {"cat" attr-value}})))
              (is (not (t2/exists? :model/User :email email))))))))))

(deftest ^:parallel updated-user-name-test
  (testing "Test that `metabase.users-rest.api/updated-user-name` works as intended."
    (let [names {:first_name "Test" :last_name "User"} ;; in a real user map, `:first_name` and `:last_name` will always be present
          nonames {:first_name nil :last_name nil}
          firstname {:first_name "Test" :last_name nil}
          lastname {:first_name nil :last_name "User"}]
      ;; starting with names
      (is (nil? (#'api.user/updated-user-name names {})))
      (is (nil? (#'api.user/updated-user-name names {:first_name "Test"})))
      (is (nil? (#'api.user/updated-user-name names {:last_name "User"})))
      (is (nil? (#'api.user/updated-user-name names {:first_name "Test" :last_name "User"})))
      (is (= {:first_name "T" :last_name "U"} (#'api.user/updated-user-name names {:first_name "T" :last_name "U"})))
      (is (= {:first_name "Test" :last_name "U"} (#'api.user/updated-user-name names {:last_name "U"})))
      (is (= {:first_name "T" :last_name "User"} (#'api.user/updated-user-name names {:first_name "T"})))
      ;; starting with 'nil' names
      (is (nil? (#'api.user/updated-user-name nonames {})))
      (is (nil? (#'api.user/updated-user-name nonames {:first_name nil})))
      (is (nil? (#'api.user/updated-user-name nonames {:last_name nil})))
      (is (nil? (#'api.user/updated-user-name nonames {:first_name nil :last_name nil})))
      (is (= {:first_name "T" :last_name "U"} (#'api.user/updated-user-name nonames {:first_name "T" :last_name "U"})))
      (is (= {:first_name nil :last_name "U"} (#'api.user/updated-user-name nonames {:last_name "U"})))
      (is (= {:first_name "T" :last_name nil} (#'api.user/updated-user-name nonames {:first_name "T"})))
      ;; starting with one name nil
      (is (nil? (#'api.user/updated-user-name firstname {:first_name "Test" :last_name nil})))
      (is (nil? (#'api.user/updated-user-name firstname {:first_name "Test"})))
      (is (nil? (#'api.user/updated-user-name lastname {:first_name nil :last_name "User"})))
      (is (nil? (#'api.user/updated-user-name lastname {:last_name "User"}))))))

(deftest update-first-name-last-name-test
  (testing "PUT /api/user/:id"
    (testing "Test that we can update a user's first and last names"
      (mt/with-temp [:model/User {user-id :id} {:first_name "Blue Ape"
                                                :last_name "Ron"
                                                :email "blueronny@metabase.com"
                                                :is_superuser true}]
        (letfn [(change-user-via-api! [m]
                  (-> (mt/user-http-request :crowberto :put 200 (str "user/" user-id) m)
                      (t2/hydrate :personal_collection_id ::personal-collection-name)
                      (dissoc :user_group_memberships :personal_collection_id :email :is_superuser :jwt_attributes :is_data_analyst)
                      (#(apply (partial dissoc %) (keys @user-defaults)))
                      mt/boolean-ids-and-timestamps))]
          (testing "Name keys ommitted does not update the user"
            (is (= {:first_name "Blue Ape"
                    :last_name "Ron"
                    :common_name "Blue Ape Ron"
                    ::personal-collection-name "Blue Ape Ron's Personal Collection"}
                   (change-user-via-api! {}))))
          (testing "Name keys having the same values does not update the user"
            (is (= {:first_name "Blue Ape"
                    :last_name "Ron"
                    :common_name "Blue Ape Ron"
                    ::personal-collection-name "Blue Ape Ron's Personal Collection"}
                   (change-user-via-api! {:first_name "Blue Ape"
                                          :last_name "Ron"}))))
          (testing "Name keys explicitly set to `nil` updates the user"
            (is (= {:first_name nil
                    :last_name nil
                    :common_name "blueronny@metabase.com"
                    ::personal-collection-name "blueronny@metabase.com's Personal Collection"}
                   (change-user-via-api! {:first_name nil
                                          :last_name nil}))))
          (testing "Nil keys compare correctly with nil names and cause no change."
            (is (= {:first_name nil
                    :last_name nil
                    :common_name "blueronny@metabase.com"
                    ::personal-collection-name "blueronny@metabase.com's Personal Collection"}
                   (change-user-via-api! {:first_name nil
                                          :last_name nil}))))
          (testing "First/last_name keys are sent but one is unchanged, updates only the altered key for the user"
            (is (= {:first_name nil
                    :last_name "Apron"
                    :common_name "Apron"
                    ::personal-collection-name "Apron's Personal Collection"}
                   (change-user-via-api! {:first_name nil
                                          :last_name "Apron"}))))
          (testing "Both new name keys update the user"
            (is (= {:first_name "Blue"
                    :last_name nil
                    :common_name "Blue"
                    ::personal-collection-name "Blue's Personal Collection"}
                   (change-user-via-api! {:first_name "Blue"
                                          :last_name nil})))))))))

(deftest update-sso-user-test
  (testing "PUT /api/user/:id"
    (testing "Test that we do not update a user's first and last names if they are an SSO user."
      (mt/with-temp [:model/User {user-id :id} {:first_name "SSO"
                                                :last_name "User"
                                                :email "sso-user@metabase.com"
                                                :sso_source :jwt
                                                :is_superuser true}]
        (letfn [(change-user-via-api! [expected-status m]
                  (mt/user-http-request :crowberto :put expected-status (str "user/" user-id) m))]
          (testing "`:first_name` changes are rejected"
            (is (=? {:errors {:first_name "Editing first name is not allowed for SSO users."}}
                    (change-user-via-api! 400 {:first_name "NOT-SSO"}))))
          (testing "`:last_name` changes are rejected"
            (is (=? {:errors {:last_name "Editing last name is not allowed for SSO users."}}
                    (change-user-via-api! 400 {:last_name "USER"}))))
          (testing "New names that are the same as existing names succeed because there is no change."
            (is (partial= {:first_name "SSO" :last_name "User"}
                          (change-user-via-api! 200 {:first_name "SSO" :last_name "User"})))))))))

(deftest update-email-check-if-already-used-test
  (testing "PUT /api/user/:id"
    (testing "test that updating a user's email to an existing inactive user's email fails"
      (let [trashbird (mt/fetch-user :trashbird)
            rasta (mt/fetch-user :rasta)]
        (is (=? {:errors {:email "Email address already associated to another user."}}
                (mt/user-http-request :crowberto :put 400 (str "user/" (u/the-id rasta))
                                      (select-keys trashbird [:email]))))))))

(deftest update-existing-email-case-mutation-test
  (testing "PUT /api/user/:id"
    (testing "test that updating a user's email to an an existing inactive email by mutating case fails"
      (let [trashbird (mt/fetch-user :trashbird)
            rasta (mt/fetch-user :rasta)
            trashbird-mutated (update trashbird :email u/upper-case-en)]
        (is (=? {:errors {:email "Email address already associated to another user."}}
                (mt/user-http-request :crowberto :put 400 (str "user/" (u/the-id rasta))
                                      (select-keys trashbird-mutated [:email]))))))))

(deftest update-superuser-status-test
  (testing "PUT /api/user/:id"
    (testing "Test that a normal user cannot change the :is_superuser flag for themselves"
      (letfn [(fetch-rasta []
                (t2/select-one [:model/User :first_name :last_name :is_superuser :email], :id (mt/user->id :rasta)))]
        (let [before (fetch-rasta)]
          (mt/user-http-request :rasta :put 200 (str "user/" (mt/user->id :rasta))
                                (assoc (fetch-rasta) :is_superuser true))
          (is (= before
                 (fetch-rasta))))))))

(defn- user-is-data-analyst?
  "Check if a user is a member of the Data Analysts group."
  [user-id]
  (t2/exists? :model/PermissionsGroupMembership
              :user_id user-id
              :group_id (:id (perms-group/data-analyst))))

(deftest update-data-analyst-status-test
  (testing "PUT /api/user/:id"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/when-ee-evailable
       (testing "Test that a superuser can set the :is_data_analyst flag (adds to Data Analysts group)"
         (mt/with-temp [:model/User {user-id :id} {:first_name "Test" :last_name "User" :email "test-analyst@metabase.com"}]
           (is (not (user-is-data-analyst? user-id)))
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                 {:is_data_analyst true})
           (is (user-is-data-analyst? user-id))))
       (testing "Test that a superuser can unset the :is_data_analyst flag (removes from Data Analysts group)"
         (mt/with-temp [:model/User {user-id :id} {:first_name "Test" :last_name "User" :email "test-analyst-unset@metabase.com"}]
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                 {:is_data_analyst true})
           (is (user-is-data-analyst? user-id))
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                 {:is_data_analyst false})
           (is (not (user-is-data-analyst? user-id))))))
      (testing "Test that a normal user cannot change the :is_data_analyst flag for themselves"
        (is (not (user-is-data-analyst? (mt/user->id :rasta))))
        (mt/user-http-request :rasta :put 200 (str "user/" (mt/user->id :rasta))
                              {:is_data_analyst true})
        (is (not (user-is-data-analyst? (mt/user->id :rasta)))))
      (testing "Test that a normal user cannot change the :is_data_analyst flag for another user"
        (mt/with-temp [:model/User {user-id :id} {:first_name "Test" :last_name "User" :email "test-analyst2@metabase.com"}]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (str "user/" user-id)
                                       {:is_data_analyst true}))))))))

(deftest update-data-analyst-status-requires-advanced-permissions-test
  (testing "PUT /api/user/:id with is_data_analyst"
    (testing "is refused without the :advanced-permissions feature"
      (mt/with-temp [:model/User {user-id :id} {:email "no-advanced-perms-analyst@metabase.com"}]
        (mt/with-premium-features #{}
          (is (= (str perms/fail-to-add-data-analyst-msg)
                 (mt/user-http-request :crowberto :put 402 (str "user/" user-id)
                                       {:is_data_analyst true})))
          (testing "and neither the membership nor the flag is left behind"
            (is (not (user-is-data-analyst? user-id)))
            (is (not (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))))
    (mt/when-ee-evailable
     (testing "can still unset the flag without the :advanced-permissions feature"
       (mt/with-temp [:model/User {user-id :id} {:email "downgraded-analyst@metabase.com"}]
         (mt/with-premium-features #{:advanced-permissions}
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id) {:is_data_analyst true})
           (is (user-is-data-analyst? user-id)))
         (mt/with-premium-features #{}
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id) {:is_data_analyst false})
           (is (not (user-is-data-analyst? user-id)))
           (is (not (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))))))

(deftest reasserting-data-analyst-status-is-idempotent-test
  (testing "PUT /api/user/:id with is_data_analyst true on someone already in the group"
    (mt/when-ee-evailable
     (mt/with-temp [:model/User {user-id :id} {:email "reasserted-analyst@metabase.com"}]
       (mt/with-premium-features #{:advanced-permissions}
         (mt/user-http-request :crowberto :put 200 (str "user/" user-id) {:is_data_analyst true})
         (testing "is a no-op while the feature is available"
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id) {:is_data_analyst true})
           (is (user-is-data-analyst? user-id))))
       (mt/with-premium-features #{}
         (testing "and still a no-op after a downgrade: nothing is being added"
           (mt/user-http-request :crowberto :put 200 (str "user/" user-id) {:is_data_analyst true})
           (is (user-is-data-analyst? user-id))
           (is (true? (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))))))

(deftest invite-user-into-data-analyst-group-requires-advanced-permissions-test
  (testing "POST /api/user cannot put a new user in the Data Analysts group without :advanced-permissions"
    (let [email    (format "invited-analyst-%s@metabase.com" (random-uuid))
          group-id (:id (perms-group/data-analyst))]
      (try
        (mt/with-premium-features #{}
          (is (= (str perms/fail-to-add-data-analyst-msg)
                 (mt/user-http-request :crowberto :post 402 "user"
                                       {:first_name             "Invited"
                                        :last_name              "Analyst"
                                        :email                  email
                                        :user_group_memberships [{:id (:id (perms-group/all-users))}
                                                                 {:id group-id}]})))
          (testing "and no user is created at all, since the invite is transactional"
            (is (not (t2/exists? :model/User :email email)))))
        (finally
          (t2/delete! :model/User :email email))))))

(mt/when-ee-evailable
 (deftest invite-user-into-data-analyst-group-with-advanced-permissions-test
   (testing "POST /api/user can put a new user in the Data Analysts group with :advanced-permissions"
     (let [email    (format "invited-analyst-%s@metabase.com" (random-uuid))
           group-id (:id (perms-group/data-analyst))]
       (try
         (mt/with-premium-features #{:advanced-permissions}
           (let [{user-id :id} (mt/user-http-request :crowberto :post 200 "user"
                                                     {:first_name             "Invited"
                                                      :last_name              "Analyst"
                                                      :email                  email
                                                      :user_group_memberships [{:id (:id (perms-group/all-users))}
                                                                               {:id group-id}]})]
             (is (user-is-data-analyst? user-id))
             (is (true? (boolean (t2/select-one-fn :is_data_analyst :model/User :id user-id))))))
         (finally
           (t2/delete! :model/User :email email)))))))

(deftest filter-by-data-analyst-test
  (testing "GET /api/user"
    (testing "Filter users by is_data_analyst=true includes data analysts group members"
      (mt/with-temp [:model/User {analyst-id :id} {:first_name "Analyst" :last_name "User"
                                                   :email "analyst-filter@metabase.com"
                                                   :is_data_analyst true}
                     :model/User {non-analyst-id :id} {:first_name "NonAnalyst" :last_name "User"
                                                       :email "non-analyst-filter@metabase.com"}]
        (let [result (:data (mt/user-http-request :crowberto :get 200 "user" :is_data_analyst true))
              result-ids (set (map :id result))]
          (testing "data analyst group member is included"
            (is (contains? result-ids analyst-id)))
          (testing "non-analyst is excluded"
            (is (not (contains? result-ids non-analyst-id)))))))
    (testing "Filter users by is_data_analyst=false excludes data analysts group members"
      (mt/with-temp [:model/User {analyst-id :id} {:first_name "Analyst2"
                                                   :last_name "User"
                                                   :email "analyst-filter2@metabase.com"
                                                   :is_data_analyst true}
                     :model/User {non-analyst-id :id} {:first_name "NonAnalyst2" :last_name "User"
                                                       :email "non-analyst-filter2@metabase.com"}]
        (let [result (:data (mt/user-http-request :crowberto :get 200 "user" :is_data_analyst false))
              result-ids (set (map :id result))]
          (testing "data analyst group member is excluded"
            (is (not (contains? result-ids analyst-id))))
          (testing "non-analyst is included"
            (is (contains? result-ids non-analyst-id))))))))

(deftest data-analyst-user-list-access-follows-the-advanced-permissions-feature-test
  (testing "GET /api/user is open to a data analyst only while advanced-permissions is available"
    (mt/with-temp [:model/User {analyst-id :id} {:email           "list-analyst@metabase.com"
                                                 :is_data_analyst true}]
      (mt/when-ee-evailable
       (mt/with-premium-features #{:advanced-permissions}
         (is (map? (mt/user-http-request analyst-id :get 200 "user")))))
      (mt/with-premium-features #{}
        (is (= "You don't have permissions to do that."
               (mt/user-http-request analyst-id :get 403 "user")))))))

(deftest filter-by-can-access-data-studio-test
  (testing "GET /api/user"
    (mt/with-temp [:model/User {analyst-id :id} {:email           "data-studio-analyst@metabase.com"
                                                 :is_data_analyst true}
                   :model/User {plain-id :id}   {:email "data-studio-plain@metabase.com"}]
      (letfn [(matching-ids [can-access?]
                (set (map :id (:data (mt/user-http-request :crowberto :get 200 "user"
                                                           :can_access_data_studio can-access?)))))]
        (mt/when-ee-evailable
         (testing "a data analyst can access Data Studio while advanced-permissions is available"
           (mt/with-premium-features #{:advanced-permissions}
             (is (contains? (matching-ids true) analyst-id))
             (is (not (contains? (matching-ids true) plain-id))))))
        (testing "but not once the feature is gone"
          (mt/with-premium-features #{}
            (is (not (contains? (matching-ids true) analyst-id)))
            (is (contains? (matching-ids false) analyst-id))
            (testing "while superusers still can"
              (is (contains? (matching-ids true) (mt/user->id :crowberto))))))))))

(deftest update-permissions-test
  (testing "PUT /api/user/:id"
    (testing "Check that a non-superuser CANNOT update someone else's user details"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 (str "user/" (mt/user->id :trashbird))
                                   {:email "toucan@metabase.com"}))))
    (testing "We should get a 404 when trying to access a disabled account"
      (is (= "Not found."
             (mt/user-http-request :crowberto :put 404 (str "user/" (mt/user->id :trashbird))
                                   {:email "toucan@metabase.com"}))))
    (testing "Google auth users shouldn't be able to change their own password as we get that from Google"
      (mt/with-temp [:model/User user {:email "anemail@metabase.com"
                                       :password "def123"
                                       :sso_source "google"}]
        (auth-identity/set-password! (u/the-id user) "def123")
        (let [creds {:username "anemail@metabase.com"
                     :password "def123"}]
          (is (= "You don't have permissions to do that."
                 (client/client creds :put 403 (format "user/%d" (u/the-id user))
                                {:email "adifferentemail@metabase.com"}))))))
    (testing (str "Similar to Google auth accounts, we should not allow LDAP users to change their own email address "
                  "as we get that from the LDAP server")
      (mt/with-temp [:model/User user {:email "anemail@metabase.com"
                                       :password "def123"
                                       :sso_source "ldap"}]
        (auth-identity/set-password! (u/the-id user) "def123")
        (let [creds {:username "anemail@metabase.com"
                     :password "def123"}]
          (is (= "You don't have permissions to do that."
                 (client/client creds :put 403 (format "user/%d" (u/the-id user))
                                {:email "adifferentemail@metabase.com"}))))))))

(deftest update-permissions-test-2
  (testing "PUT /api/user/:id"
    (testing "Google auth users can change their locale"
      (mt/with-temp [:model/User user {:email "anemail@metabase.com"
                                       :password "def123"
                                       :sso_source "google"}]
        (auth-identity/set-password! (u/the-id user) "def123")
        (let [creds {:username "anemail@metabase.com"
                     :password "def123"}]
          (client/client creds :put 200 (format "user/%d" (u/the-id user))
                         {:locale "id"}))))
    (testing "LDAP users can change their locale"
      (mt/with-temp [:model/User user {:email "anemail@metabase.com"
                                       :password "def123"
                                       :sso_source "ldap"}]
        (auth-identity/set-password! (u/the-id user) "def123")
        (let [creds {:username "anemail@metabase.com"
                     :password "def123"}]
          (client/client creds :put 200 (format "user/%d" (u/the-id user))
                         {:locale "id"}))))))

(defn- do-with-preserved-rasta-personal-collection-name! [thunk]
  (let [{collection-name :name, :keys [slug id]} (collection/user->personal-collection (mt/user->id :rasta))]
    (mt/with-temp-vals-in-db :model/Collection id {:name collection-name, :slug slug}
      (thunk))))

(defmacro ^:private with-preserved-rasta-personal-collection-name!
  "Preserve the name of Rasta's personal collection inside a body that might cause it to change (e.g. changing user name
  via the API.)"
  [& body]
  `(do-with-preserved-rasta-personal-collection-name! (fn [] ~@body)))

(deftest update-groups-test
  (testing "PUT /api/user/:id"
    (testing "Check that we can update the groups a User belongs to -- if we are a superuser"
      (mt/with-premium-features #{}
        (mt/with-model-cleanup [:model/User]
          (let [[user] (user/create-users! [{:email "blue-man-group-member@example.com"}])]
            (mt/with-temp [:model/PermissionsGroup group {:name "Blue Man Group"}]
              (mt/user-http-request :crowberto :put 200 (str "user/" (u/the-id user))
                                    {:user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users) group])})
              (is (= #{"All Users" "Blue Man Group"}
                     (user-test/user-group-names user))))))))))

(deftest update-groups-test-2
  (testing "PUT /api/user/:id"
    (testing "if we pass user_group_memberships, and are updating ourselves as a non-superuser, the entire call should fail"
      ;; By wrapping the test in this macro even if the test fails it will restore the original values
      (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:first_name "Rasta"}
        (mt/test-helpers-set-global-values!
          (with-preserved-rasta-personal-collection-name!
            (mt/with-temp [:model/PermissionsGroup group {:name "Blue Man Group"}]
              (mt/user-http-request :rasta :put 403 (str "user/" (mt/user->id :rasta))
                                    {:user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users) group])
                                     :first_name "Reggae"}))))
        (testing "groups"
          (is (= #{"All Users"}
                 (user-test/user-group-names (mt/user->id :rasta)))))
        (testing "first name"
          (is (= "Rasta"
                 (t2/select-one-fn :first_name :model/User :id (mt/user->id :rasta)))))))))

(deftest update-groups-test-3
  (testing "PUT /api/user/:id"
    (testing "if we pass user_group_memberships as a non-superuser the call should succeed, so long as the value doesn't change"
      (mt/with-premium-features #{}
        (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:first_name "Rasta"}
          (with-preserved-rasta-personal-collection-name!
            (is (=? {:id (mt/user->id :rasta)}
                    (mt/user-http-request :rasta :put 200 (str "user/" (mt/user->id :rasta))
                                          {:user_group_memberships [{:id (:id (perms-group/all-users))}]
                                           :first_name "Reggae"}))))
          (testing "groups"
            (is (= #{"All Users"}
                   (user-test/user-group-names (mt/user->id :rasta)))))
          (testing "first name"
            (is (= "Reggae"
                   (t2/select-one-fn :first_name :model/User :id (mt/user->id :rasta))))))))))

(deftest update-groups-test-4
  (testing "PUT /api/user/:id"
    (testing (str "We should be able to put someone in the Admin group when we update them them (is_superuser TRUE? "
                  "and user_group_memberships including admin group ID)")
      (mt/with-premium-features #{}
        (mt/with-model-cleanup [:model/User]
          (let [[{:keys [email id]}] (user/create-users! [{:email "admin-membership-and-flag@example.com"}])]
            (mt/user-http-request :crowberto :put 200 (str "user/" id)
                                  {:is_superuser true
                                   :user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users) (perms-group/admin)])})
            (is (= {:is-superuser? true, :pgm-exists? true}
                   (superuser-and-admin-pgm-info email)))))))))

(deftest update-groups-test-5
  (testing "PUT /api/user/:id"
    (testing (str "if we try to create a new user with is_superuser FALSE but user_group_memberships that includes the Admin group "
                  "ID, the entire call should fail")
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/User {:keys [email id]} {:first_name "Old First Name"}]
          (mt/user-http-request :crowberto :put 400 (str "user/" id)
                                {:is_superuser false
                                 :user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users) (perms-group/admin)])
                                 :first_name "Cool New First Name"})
          (is (= {:is-superuser? false, :pgm-exists? false, :first-name "Old First Name"}
                 (assoc (superuser-and-admin-pgm-info email)
                        :first-name (t2/select-one-fn :first_name :model/User :id id)))))))))

(deftest update-groups-test-6
  (testing "PUT /api/user/:id"
    (testing (str "if we try to create a new user with is_superuser TRUE but user_group_memberships that does not include the Admin "
                  "group ID, things should fail")
      (mt/test-helpers-set-global-values!
        (mt/with-temp [:model/User {:keys [email id]}]
          (mt/user-http-request :crowberto :put 400 (str "user/" id)
                                {:is_superuser true
                                 :user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users)])})
          (is (= {:is-superuser? false, :pgm-exists? false}
                 (superuser-and-admin-pgm-info email))))))))

(deftest update-groups-test-7
  (testing "PUT /api/user/:id"
    (testing "if we PUT a user with is_superuser TRUE but don't specify user_group_memberships, we should be ok"
      (mt/with-temp [:model/User {:keys [email id]}]
        (mt/user-http-request :crowberto :put 200 (str "user/" id)
                              {:is_superuser true})
        (is (= {:is-superuser? true, :pgm-exists? true}
               (superuser-and-admin-pgm-info email)))))))

(deftest update-groups-test-8
  (testing "PUT /api/user/:id"
    (testing "if we include Admin in user_group_memberships but don't specify is_superuser we should be ok"
      (mt/with-premium-features #{}
        (mt/with-model-cleanup [:model/User]
          (let [[{:keys [email id]}] (user/create-users! [{:email "admin-membership-only@example.com"}])]
            (is (=? {:id id
                     :is_superuser true}
                    (mt/user-http-request :crowberto :put 200 (str "user/" id)
                                          {:user_group_memberships (group-or-ids->user-group-memberships [(perms-group/all-users) (perms-group/admin)])})))
            (is (= {:is-superuser? true, :pgm-exists? true}
                   (superuser-and-admin-pgm-info email)))))))))

(deftest ^:parallel update-groups-test-9
  (testing "Double-check that the tests above cleaned up after themselves"
    (is (= "Rasta"
           (t2/select-one-fn :first_name :model/User :id (mt/user->id :rasta))))
    (is (= {:name "Rasta Toucan's Personal Collection"
            :slug "rasta_toucan_s_personal_collection"}
           (t2/select-one [:model/Collection :name :slug] :personal_owner_id (mt/user->id :rasta))))))

(deftest update-locale-test
  (testing "PUT /api/user/:id\n"
    (mt/with-temp [:model/User {user-id :id, email :email} {}]
      (auth-identity/set-password! user-id "p@ssw0rd")
      (letfn [(set-locale! [expected-status-code new-locale]
                (mt/client {:username email, :password "p@ssw0rd"}
                           :put expected-status-code (str "user/" user-id)
                           {:locale new-locale}))
              (locale-from-db []
                (t2/select-one-fn :locale :model/User :id user-id))]
        (let [url (str "user/" user-id)]
          (testing "normal Users should be able to update their own locale"
            (doseq [[message locale] {"to a language-country locale (with dash)" "es-MX"
                                      "to a language-country locale (with underscore)" "es_MX"
                                      "to a language-only locale" "es"
                                      "to `nil` (use system default)" nil}]
              (testing message
                (testing "response"
                  (is (= (i18n/normalized-locale-string locale)
                         (:locale (set-locale! 200 locale)))))
                (testing "value in DB should be updated to new locale"
                  (is (= (i18n/normalized-locale-string locale)
                         (locale-from-db)))))))
          (testing "admins should be able to update someone else's locale"
            (testing "response"
              (is (= "en_US"
                     (:locale (mt/user-http-request :crowberto :put 200 url {:locale "en-US"})))))
            (testing "value in DB should be updated and normalized"
              (is (= "en_US"
                     (locale-from-db)))))
          (testing "normal Users should not be able to update someone else's locale"
            (testing "response"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :lucky :put 403 url {:locale "en-GB"}))))
            (testing "value in DB should be unchanged"
              (is (= "en_US"
                     (locale-from-db)))))
          (testing "attempting to set an invalid locales should result in an error"
            (doseq [[group locales] {"invalid input" [nil "" 100 "ab/cd" "USA!"]
                                     "3-letter codes" ["eng" "eng-USA"]
                                     "languages that don't exist" ["zz" "xx" "xx-yy"]}
                    new-locale locales]
              (testing group
                (testing (format "attempt to set locale to %s" new-locale)
                  (testing "response"
                    (is (=? {:errors {:locale #".*String must be a valid two-letter ISO language or language-country code.*"}}
                            (set-locale! 400 {:locale new-locale}))))
                  (testing "value in DB should be unchanged"
                    (is (= "en_US"
                           (locale-from-db)))))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              Reactivating a User -- PUT /api/user/:id/reactivate                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest reactivate-user-test
  (testing "PUT /api/user/:id/reactivate"
    (testing "Test that reactivating a disabled account works"
      (mt/with-temp [:model/User user {:is_active false}]
        ;; now try creating the same user again, should re-activiate the original
        (mt/user-http-request :crowberto :put 200 (format "user/%s/reactivate" (u/the-id user))
                              {:first_name (:first_name user)
                               :last_name "whatever"
                               :email (:email user)})
        (is (true?
             (t2/select-one-fn :is_active :model/User :id (:id user)))
            "the user should now be active")))
    (testing "error conditions"
      (testing "Attempting to reactivate a non-existant user should return a 404"
        (is (= "Not found."
               (mt/user-http-request :crowberto :put 404 (format "user/%s/reactivate" Integer/MAX_VALUE)))))
      (testing " Attempting to reactivate an already active user should fail"
        (is (=? {:message "Not able to reactivate an active user"}
                (mt/user-http-request :crowberto :put 400 (format "user/%s/reactivate" (mt/user->id :rasta)))))))
    (testing (str "test that when disabling Google auth if a user gets disabled and re-enabled they are no longer "
                  "Google Auth (#3323)")
      (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                         google-auth-enabled true]
        (mt/with-temp [:model/User user {:sso_source :google}]
          (t2/update! :model/User :id (u/the-id user)
                      {:is_active false})
          (mt/with-temporary-setting-values [google-auth-enabled false]
            (mt/user-http-request :crowberto :put 200 (format "user/%s/reactivate" (u/the-id user)))
            (is (= {:is_active true, :sso_source nil}
                   (mt/derecordize (t2/select-one [:model/User :is_active :sso_source] :id (u/the-id user)))))))))))

(deftest reactivate-second-to-last-admin-test
  (mt/with-single-admin-user! [{id :id}]
    (testing "With two admins, one deactivated"
      (mt/with-temp [:model/User {other-user :id} {:is_superuser true}]
        (mt/user-http-request id :delete 200 (format "user/%d" other-user))
        (testing "We can reactivate the other admin"
          (mt/user-http-request id :put 200 (format "user/%d/reactivate" other-user)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                               Updating a Password -- PUT /api/user/:id/password                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- user-can-reset-password! [superuser?]
  (mt/with-temp [:model/User user {:is_superuser (boolean superuser?)}]
    (auth-identity/set-password! (:id user) "def")
    (let [creds {:username (:email user), :password "def"}
          password-hash (fn [] (:password_hash (t2/select-one-fn :credentials :model/AuthIdentity
                                                                 :user_id (:id user), :provider "password")))
          original-hash (password-hash)]
      (mt/client creds :put 200 (format "user/%d/password" (:id user)) {:password "abc123!!DEF"
                                                                        :old_password "def"})
      (not= original-hash (password-hash)))))

(deftest can-reset-password-test
  (testing "PUT /api/user/:id/password"
    (testing "Test that we can reset our own password. If user is a"
      (testing "superuser"
        (is (true?
             (user-can-reset-password! :superuser))))
      (testing "non-superuser"
        (is (true?
             (user-can-reset-password! (not :superuser))))))))

(deftest reset-password-permissions-test
  (testing "PUT /api/user/:id/password"
    (testing "Check that a non-superuser CANNOT update someone else's password"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :put 403 (format "user/%d/password" (mt/user->id :trashbird))
                                   {:password "whateverUP12!!"
                                    :old_password "whatever"}))))))

(deftest reset-password-sso-user-not-found-test
  (testing "PUT /api/user/:id/password as an admin for a user whose SSO provider is enabled gets a 404"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                              :last_name  "User"
                                              :email      "ssouser@test.com"
                                              :sso_source "google"}]
      (let [set-password! (fn [expected-status]
                            (mt/user-http-request :crowberto :put expected-status (format "user/%d/password" user-id)
                                                  {:password "whateverUP12!!"}))
            password-hash (fn []
                            (:password_hash (t2/select-one-fn :credentials :model/AuthIdentity
                                                              :user_id user-id, :provider "password")))
            original-hash (password-hash)]
        (mt/with-premium-features #{}
          (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled   true]
            (set-password! 404)
            (is (= original-hash (password-hash))))
          (testing "once the provider is disabled the admin can set a password again"
            (set-password! 204)
            (is (not= original-hash (password-hash)))))))))

(deftest reset-password-audit-log-test
  (testing "PUT /api/user/:id/password records who changed whose password in the audit log"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/User {user-id :id} {}]
        (auth-identity/set-password! user-id "oldPASSWORD12!!")
        (testing "when an admin sets another user's password"
          (mt/user-http-request :crowberto :put 204 (format "user/%d/password" user-id)
                                {:password "adminSET12!!pw"})
          (is (= {:topic    :password-changed
                  :user_id  (mt/user->id :crowberto)
                  :model    "User"
                  :model_id user-id
                  :details  {}}
                 (mt/latest-audit-log-entry :password-changed user-id))))
        (testing "when a user changes their own password"
          (mt/user-http-request user-id :put 200 (format "user/%d/password" user-id)
                                {:password     "selfSET12!!pw"
                                 :old_password "adminSET12!!pw"})
          (is (= {:topic    :password-changed
                  :user_id  user-id
                  :model    "User"
                  :model_id user-id
                  :details  {}}
                 (mt/latest-audit-log-entry :password-changed user-id)))))
      (testing "nothing is recorded when the change is refused"
        (mt/with-temp [:model/User {sso-user-id :id} {:sso_source "google"}]
          (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                             google-auth-enabled   true]
            (mt/user-http-request :crowberto :put 404 (format "user/%d/password" sso-user-id)
                                  {:password "whateverUP12!!"})
            (is (nil? (mt/latest-audit-log-entry :password-changed sso-user-id)))))))))

(deftest reset-password-input-validation-test
  (testing "PUT /api/user/:id/password"
    (testing "Test input validations on password change"
      (is (=? {:errors {:password "password is too common."}}
              (mt/user-http-request :rasta :put 400 (format "user/%d/password" (mt/user->id :rasta)) {}))))
    (testing "Make sure that if current password doesn't match we get a 400"
      (is (=? {:errors {:old_password "Invalid password"}}
              (mt/user-http-request :rasta :put 400 (format "user/%d/password" (mt/user->id :rasta))
                                    {:password "whateverUP12!!"
                                     :old_password "mismatched"}))))))

(deftest reset-password-old-password-check-is-throttled-test
  (testing "PUT /api/user/:id/password - repeated wrong old_password attempts are throttled"
    (mt/with-temp [:model/User user {:is_superuser false}]
      (auth-identity/set-password! (:id user) "correct-horse-1!")
      (let [creds     {:username (:email user) :password "correct-horse-1!"}
            wrong     (fn [] (mt/client creds :put 400 (format "user/%d/password" (:id user))
                                        {:password "abc123!!DEF" :old_password "wrong"}))
            throttler (throttle/make-throttler :user-id :attempts-threshold 3)]
        (with-redefs [api.user/password-change-throttler throttler]
          (testing "attempts up to the threshold return the normal Invalid password error"
            (dotimes [_ 3]
              (is (=? {:errors {:old_password "Invalid password"}} (wrong)))))
          (testing "the next attempt is throttled, not a fresh password check"
            (is (re-find #"^Too many attempts!"
                         (get-in (mt/client creds :put 400 (format "user/%d/password" (:id user))
                                            {:password "abc123!!DEF" :old_password "wrong"})
                                 [:errors :user-id] "")))))))))

(deftest reset-password-verifies-old-password-against-auth-identity-test
  (testing "PUT /api/user/:id/password"
    (testing "old_password is checked against the password AuthIdentity, like login, not the legacy core_user columns"
      (mt/with-temp [:model/User user {:is_superuser false}]
        (auth-identity/set-password! (:id user) "def")
        (t2/update! (t2/table-name :model/User) :id (:id user) {:password "not-a-bcrypt-hash", :password_salt "stale"})
        (is (=? {:success true}
                (mt/client {:username (:email user), :password "def"}
                           :put 200 (format "user/%d/password" (:id user))
                           {:password "abc123!!DEF", :old_password "def"})))
        (testing "the new password authenticates and the stale core_user columns are left untouched"
          (is (some? (mt/client :post 200 "session" {:username (:email user), :password "abc123!!DEF"})))
          (is (= {:password "not-a-bcrypt-hash", :password_salt "stale"}
                 (into {} (t2/select-one [:model/User :password :password_salt] :id (:id user))))))))))

(deftest reset-password-session-test
  (testing "PUT /api/user/:id/password"
    (testing "Test that we return a session if we are changing our own password"
      (mt/with-temp [:model/User user {:is_superuser false}]
        (auth-identity/set-password! (:id user) "def")
        (let [creds {:username (:email user), :password "def"}]
          (is (=? {:session_id u/uuid-string?
                   :success true}
                  (mt/client creds :put 200 (format "user/%d/password" (:id user)) {:password "abc123!!DEF"
                                                                                    :old_password "def"}))))))
    (testing "Test that we don't return a session if we are changing our someone else's password as a superuser"
      (mt/with-temp [:model/User user {:is_superuser false}]
        (auth-identity/set-password! (:id user) "def")
        (is (nil? (mt/user-http-request :crowberto :put 204 (format "user/%d/password" (:id user)) {:password "abc123!!DEF"
                                                                                                    :old_password "def"})))))))

(defn- generate-session!
  [user-id auth-identity-id & {:keys [mfa_auth_identity_id]}]
  (let [session-id (session/generate-session-id)
        session-key (str (random-uuid))
        session-key-hashed (session/hash-session-key session-key)]
    (t2/insert! :model/Session {:id session-id
                                :key_hashed session-key-hashed
                                :user_id user-id
                                :auth_identity_id auth-identity-id
                                :mfa_auth_identity_id mfa_auth_identity_id})
    session-key))

(deftest reset-password-propagates-mfa-test
  (testing "PUT /api/user/:id/password"
    (testing "Test that the session returned has the same MFA method as the initial session"
      (mt/when-ee-evailable
       (mt/with-premium-features #{:multi-factor-auth}
         (mt/with-temp [:model/User user {:is_superuser false}]
           (auth-identity/set-password! (:id user) "def")
           (let [user-id               (:id user)
                 auth-identity         (t2/select-one :model/AuthIdentity :user_id user-id)
                 totp-auth-identity-id (t2/insert-returning-pk! :model/AuthIdentity {:user_id  user-id
                                                                                     :provider "totp"})
                 original-session-key  (generate-session! user-id
                                                          (:id auth-identity)
                                                          :mfa_auth_identity_id totp-auth-identity-id)
                 original-session      (t2/select-one
                                        :model/Session
                                        :key_hashed (session/hash-session-key original-session-key))
                 resp                  (mt/client original-session-key
                                                  :put 200 (format "user/%d/password" user-id)
                                                  {:password "abc123!!DEF"
                                                   :old_password "def"})]
             (is (=? {:session_id u/uuid-string?
                      :success true}
                     resp))
             ;; Original session should be ended: its key destroyed, the change attributed to the user
             (is (not (t2/exists?
                       :model/Session
                       :key_hashed (session/hash-session-key original-session-key))))
             (is (=? {:end_reason "password-change", :ended_by_user_id user-id, :key_hashed nil}
                     (t2/select-one :model/Session :id (:id original-session))))
             (let [new-session-key  (:session_id resp)
                   new-session      (t2/select-one
                                     :model/Session
                                     :key_hashed (session/hash-session-key new-session-key))]
               ;; Both the new and the old session should have an mfa id
               (is (some? (:mfa_auth_identity_id original-session)))
               (is (some? (:mfa_auth_identity_id new-session)))
               ;; Which is the same
               (is (= (:mfa_auth_identity_id original-session)
                      (:mfa_auth_identity_id new-session)))
               ;; But they should be distinct sessions
               (is (not= (:id original-session) (:id new-session)))))))))))

(deftest reset-password-invalidates-existing-sessions-test
  (testing "PUT /api/user/:id/password invalidates the user's existing sessions"
    (mt/with-temp [:model/User user {:is_superuser false}]
      (auth-identity/set-password! (:id user) "def")
      (let [session (auth-identity/create-session-with-auth-tracking!
                     user
                     {:device_id "test-device" :embedded false :token_exchange false
                      :device_description "Test" :ip_address "127.0.0.1"}
                     :provider/password)]
        (is (some? (t2/select-one :model/Session :id (:id session)))
            "sanity check: the session exists before the password change")
        (mt/user-http-request :crowberto :put 204 (format "user/%d/password" (:id user))
                              {:password "abc123!!DEF", :old_password "def"})
        (is (=? {:end_reason "password-change", :ended_by_user_id (mt/user->id :crowberto), :key_hashed nil}
                (t2/select-one :model/Session :id (:id session)))
            "the user's pre-existing session should be ended by the admin after the password change")))))

(deftest reset-password-self-service-revokes-other-sessions-test
  (testing "PUT /api/user/:id/password changing your own password revokes your other live sessions"
    (mt/with-temp [:model/User user {:is_superuser false}]
      (auth-identity/set-password! (:id user) "def")
      (let [creds     {:username (:email user), :password "def"}
            session-a (:id (mt/client :post 200 "session" creds))
            session-b (:id (mt/client :post 200 "session" creds))]
        (testing "sanity check: both sessions are usable before the password change"
          (is (=? {:id (:id user)} (mt/client session-a :get 200 "user/current")))
          (is (=? {:id (:id user)} (mt/client session-b :get 200 "user/current"))))
        (let [{new-session :session_id} (mt/client session-b :put 200 (format "user/%d/password" (:id user))
                                                   {:password "abc123!!DEF", :old_password "def"})]
          (testing "the other session is dead"
            (mt/client session-a :get 401 "user/current"))
          (testing "the session that made the change is dead too — it is replaced, not kept"
            (mt/client session-b :get 401 "user/current"))
          (testing "the replacement session handed back by the endpoint works"
            (is (=? {:id (:id user)} (mt/client new-session :get 200 "user/current")))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                             Deleting (Deactivating) a User -- DELETE /api/user/:id                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest deactivate-user-test
  (testing "DELETE /api/user/:id"
    (mt/with-temp [:model/User user]
      (is (= {:success true}
             (mt/user-http-request :crowberto :delete 200 (format "user/%d" (:id user)) {})))
      (testing "User should still exist, but be inactive"
        (is (= {:is_active false}
               (mt/derecordize (t2/select-one [:model/User :is_active] :id (:id user)))))))
    (testing "Check that the last superuser cannot deactivate themselves"
      (mt/with-single-admin-user! [{id :id}]
        (is (= "You cannot remove the last member of the 'Admin' group!"
               (mt/user-http-request id :delete 400 (format "user/%d" id))))))
    (testing "Check that the last non-archived superuser cannot deactivate themselves"
      (mt/with-single-admin-user! [{id :id}]
        (mt/with-temp [:model/User _ {:is_active false
                                      :is_superuser true}]
          (is (= "You cannot remove the last member of the 'Admin' group!"
                 (mt/user-http-request id :delete 400 (format "user/%d" id)))))))
    (testing "Check that a non-superuser CANNOT deactivate themselves"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :delete 403 (format "user/%d" (mt/user->id :rasta)) {}))))))

(deftest deactivate-missing-user-fails
  (testing "DELETE /api/user/:id"
    (let [max-id (:max_id (t2/query-one {:select [[[:max :id] :max_id]]
                                         :from (t2/table-name :model/User)}))]
      (is (= "Not found." (mt/user-http-request :crowberto :delete 404 (format "user/%d" (* 2 max-id))))))))

(deftest deactivate-deactivated-user-again-succeeds
  (testing "DELETE /api/user/:id"
    (mt/with-temp [:model/User user {:is_active false}]
      (is (= {:success true}
             (mt/user-http-request :crowberto :delete 200 (format "user/%d" (:id user)) {}))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Other Endpoints                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest update-user-modal-test
  (doseq [[endpoint property] [["qbnewb" :is_qbnewb]
                               ["datasetnewb" :is_datasetnewb]]]
    (testing (str "PUT /api/user/:id/modal/" endpoint)
      (testing "Test that we can set the QB newb status of ourselves"
        (mt/with-temp [:model/User {:keys [id]} {:first_name (mt/random-name)
                                                 :last_name (mt/random-name)
                                                 :email "def@metabase.com"
                                                 :password "def123"}]
          (auth-identity/set-password! id "def123")
          (let [creds {:username "def@metabase.com"
                       :password "def123"}]
            (testing "defaults to true"
              (is (true? (t2/select-one-fn property :model/User, :id id))))
            (testing "response"
              (is (= {:success true}
                     (mt/client creds :put 200 (format "user/%d/modal/%s" id endpoint)))))
            (testing (str endpoint "?")
              (is (false? (t2/select-one-fn property :model/User, :id id)))))))
      (testing "shouldn't be allowed to set someone else's status"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403
                                     (format "user/%d/modal/%s"
                                             (mt/user->id :trashbird)
                                             endpoint))))))))

(deftest user-activate-deactivate-event-test
  (testing "User Deactivate/Reactivate events via the API are recorded in the audit log"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/User {:keys [id]} {:first_name "John"
                                               :last_name "Cena"}]
        (testing "DELETE /api/user/:id and PUT /api/user/:id/reactivate"
          (mt/user-http-request :crowberto :delete 200 (format "user/%s" id))
          (mt/user-http-request :crowberto :put 200 (format "user/%s/reactivate" id))
          (is (= [{:topic :user-deactivated
                   :user_id (mt/user->id :crowberto)
                   :model "User"
                   :model_id id
                   :details {}}
                  {:topic :user-reactivated
                   :user_id (mt/user->id :crowberto)
                   :model "User"
                   :model_id id
                   :details {}}]
                 [(mt/latest-audit-log-entry :user-deactivated id)
                  (mt/latest-audit-log-entry :user-reactivated id)])))))))

(deftest user-update-event-test
  (testing "User Updates via the API are recorded in the audit log"
    (mt/with-temp [:model/User {:keys [id]} {:first_name "John"
                                             :last_name "Cena"}]
      (mt/with-premium-features #{:audit-app}
        (testing "PUT /api/user/:id"
          (mt/user-http-request :crowberto :put 200 (format "user/%s" id)
                                {:first_name "Johnny" :last_name "Appleseed"})
          (is (= {:topic :user-update
                  :user_id (mt/user->id :crowberto)
                  :model "User"
                  :model_id id
                  :details {:first_name             "Johnny"
                            :last_name              "Appleseed"
                            :email                  (t2/select-one-fn :email :model/User :id id)
                            :sso_source             nil
                            :tenant_id              nil
                            :user_group_memberships []
                            :new                    {:first_name "Johnny"
                                                     :last_name "Appleseed"}
                            :previous               {:first_name "John"
                                                     :last_name "Cena"}}}
                 (mt/latest-audit-log-entry :user-update id))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                  Password Reset URL -- POST /api/user/:id/password-reset-url                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest password-reset-url-admin-can-generate-test
  (testing "POST /api/user/:id/password-reset-url admin can generate a password reset URL"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                              :last_name "User"
                                              :email "reseturl@test.com"}]
      (let [response (mt/user-http-request :crowberto :post 200
                                           (format "user/%d/password-reset-url" user-id))]
        (is (contains? response :password_reset_url))
        (is (string? (:password_reset_url response)))
        (is (re-find #"/auth/reset_password/" (:password_reset_url response)))))))

(deftest password-reset-url-non-admin-forbidden-test
  (testing "POST /api/user/:id/password-reset-url non-admin gets 403"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                              :last_name "User"
                                              :email "reseturl2@test.com"}]
      (mt/user-http-request :rasta :post 403
                            (format "user/%d/password-reset-url" user-id)))))

(deftest password-reset-url-inactive-user-not-found-test
  (testing "POST /api/user/:id/password-reset-url inactive user gets 404"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                              :last_name "User"
                                              :email "reseturl3@test.com"
                                              :is_active false}]
      (mt/user-http-request :crowberto :post 404
                            (format "user/%d/password-reset-url" user-id)))))

(deftest password-reset-url-sso-user-not-found-test
  (testing "POST /api/user/:id/password-reset-url with a user having sso configured gets a 404"
    (mt/with-temp [:model/User {user-id :id} {:first_name "Test"
                                              :last_name "User"
                                              :email "ssouser@test.com"
                                              :sso_source "google"}]
      (mt/with-premium-features #{}
        (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                           google-auth-enabled   true]
          (mt/user-http-request :crowberto :post 404
                                (format "user/%d/password-reset-url" user-id)))
        (mt/user-http-request :crowberto :post 200
                              (format "user/%d/password-reset-url" user-id)))
      (mt/user-http-request :crowberto :post 200
                            (format "user/%d/password-reset-url" user-id)))))

(deftest sso-user-with-used-password-can-be-given-password-test
  (testing "admin can set or reset password of SSO user with enabled provider only when password is used, expired or not"
    (doseq [[password-attrs expected-status] [[{:last_used_at (t/offset-date-time)} 200]
                                              [{} 404]
                                              [{:last_used_at (t/offset-date-time)
                                                :expires_at   (t/minus (t/offset-date-time) (t/days 1))} 200]]]
      (testing (pr-str password-attrs)
        (mt/with-temp [:model/User {user-id :id} {:sso_source "google"}
                       :model/AuthIdentity _ (merge {:user_id     user-id
                                                     :provider    "password"
                                                     :credentials {:plaintext_password "oldPassword12!!"}}
                                                    password-attrs)]
          (mt/with-premium-features #{}
            (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                               google-auth-enabled   true]
              (mt/user-http-request :crowberto :post expected-status (format "user/%d/password-reset-url" user-id))
              (mt/user-http-request :crowberto :put (if (= 200 expected-status) 204 404)
                                    (format "user/%d/password" user-id)
                                    {:password "newPassword12!!"}))))))))

(deftest ldap-user-password-reset-url-test
  (testing "admin can create reset link for LDAP user with used password only when directory lacks them"
    (ldap.test/with-ldap-server!
      (doseq [[email expected-status] [["sally.brown@metabase.com" 404]
                                       ["removed-ldap-user@metabase.com" 200]]]
        (testing email
          (mt/with-temp [:model/User {user-id :id} {:email email :sso_source "ldap"}
                         :model/AuthIdentity _ {:user_id      user-id
                                                :provider     "password"
                                                :credentials  {:plaintext_password "somePassword12!!"}
                                                :last_used_at (t/offset-date-time)}]
            (mt/user-http-request :crowberto :post expected-status (format "user/%d/password-reset-url" user-id))
            (mt/user-http-request :crowberto :put (if (= 200 expected-status) 204 404)
                                  (format "user/%d/password" user-id)
                                  {:password "newPassword12!!"})))))))

(deftest has-used-password-test
  (testing "GET /api/user and GET /api/user/:id report to admins whether user has used password"
    (mt/with-temp [:model/User {expired-user-id :id} {}
                   :model/AuthIdentity _ {:user_id      expired-user-id
                                          :provider     "password"
                                          :credentials  {:plaintext_password "somePassword12!!"}
                                          :last_used_at (t/offset-date-time)
                                          :expires_at   (t/minus (t/offset-date-time) (t/days 1))}
                   :model/User {used-user-id :id} {}
                   :model/AuthIdentity _ {:user_id      used-user-id
                                          :provider     "password"
                                          :credentials  {:plaintext_password "somePassword12!!"}
                                          :last_used_at (t/offset-date-time)}
                   :model/User {unused-user-id :id} {}
                   :model/AuthIdentity _ {:user_id     unused-user-id
                                          :provider    "password"
                                          :credentials {:plaintext_password "somePassword12!!"}}]
      (is (=? {:has_used_password true} (mt/user-http-request :crowberto :get 200 (format "user/%d" expired-user-id))))
      (is (=? {:has_used_password true} (mt/user-http-request :crowberto :get 200 (format "user/%d" used-user-id))))
      (is (=? {:has_used_password false} (mt/user-http-request :crowberto :get 200 (format "user/%d" unused-user-id))))
      (let [id->has-used-password (into {}
                                        (map (juxt :id :has_used_password))
                                        (:data (mt/user-http-request :crowberto :get 200 "user")))]
        (is (true? (id->has-used-password expired-user-id)))
        (is (true? (id->has-used-password used-user-id)))
        (is (false? (id->has-used-password unused-user-id))))
      (testing "GET /api/user/current reports it to user themself"
        (is (=? {:has_used_password false} (mt/user-http-request unused-user-id :get 200 "user/current")))
        (is (=? {:has_used_password true} (mt/user-http-request used-user-id :get 200 "user/current")))))))

(mt/when-ee-evailable
 (deftest has-used-password-hidden-from-group-managers-test
   (testing "GET /api/user/:id does not show group managers whether another user has used password"
     (mt/with-premium-features #{:advanced-permissions}
       (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                      :model/PermissionsGroupMembership _ {:user_id          (mt/user->id :rasta)
                                                           :group_id         group-id
                                                           :is_group_manager true}]
         (let [response (mt/user-http-request :rasta :get 200 (format "user/%d" (mt/user->id :crowberto)))]
           (is (= "crowberto@metabase.com" (:email response)))
           (is (not (contains? response :has_used_password)))))))))

(deftest password-reset-url-nonexistent-user-not-found-test
  (testing "POST /api/user/:id/password-reset-url nonexistent user gets 404"
    (mt/user-http-request :crowberto :post 404
                          "user/999999/password-reset-url")))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                         Forcing a Password Reset -- POST /api/user/force-password-reset                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- clear-forced-password-resets!
  "Undo every forced password reset, so a test that resets everyone leaves the shared test users able to log in."
  []
  (t2/update! :model/AuthIdentity :provider "password" :expires_at [:not= nil] {:expires_at nil}))

(deftest force-password-reset-locks-user-out-test
  (testing "POST /api/user/force-password-reset ends sessions, blocks the current password, and needs a new one"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/User user {:is_superuser false}]
        (auth-identity/set-password! (:id user) "old-pw-1!Abc")
        (let [creds       {:username (:email user), :password "old-pw-1!Abc"}
              session-id  (:id (mt/client :post 200 "session" creds))
              stale-token (auth-identity/create-password-reset! (:id user))]
          (is (=? {:id (:id user)} (mt/client session-id :get 200 "user/current")))
          (is (= {:users_reset 1, :emails_queued 0}
                 (mt/user-http-request :crowberto :post 200 "user/force-password-reset"
                                       {:user_ids [(:id user)], :send_email false})))
          (testing "the admin's action is in the audit log"
            (is (=? {:topic    :password-reset-forced
                     :user_id  (mt/user->id :crowberto)
                     :model    "User"
                     :model_id (:id user)}
                    (mt/latest-audit-log-entry :password-reset-forced (:id user)))))
          (testing "the existing session is ended, by the admin"
            (mt/client session-id :get 401 "user/current")
            (is (=? {:end_reason "forced-password-change", :ended_by_user_id (mt/user->id :crowberto), :key_hashed nil}
                    (t2/select-one :model/Session :user_id (:id user)))))
          (testing "the current password no longer logs in: it is told a reset is required, and gets no session"
            (is (= {:password_reset_required true}
                   (mt/client :post 200 "session" creds))))
          (testing "a wrong password still gets the generic failure, so it learns nothing about the account"
            (mt/client :post 401 "session" {:username (:email user), :password "not-the-pw-1!Abc"}))
          (testing "a reset link sent before the forced reset no longer works"
            (mt/client :post 400 "session/reset_password" {:token stale-token, :password "new-pw-2!Abc"}))
          (let [token (auth-identity/create-password-reset! (:id user))]
            (testing "the reset page is told an admin required the reset"
              (is (= {:valid true, :password_reset_required true}
                     (mt/client :get 200 "session/password_reset_token_valid" :token token))))
            (testing "a fresh reset link refuses the current password"
              (mt/client :post 400 "session/reset_password" {:token token, :password "old-pw-1!Abc"}))
            (testing "a fresh reset link sets a new password, which logs in"
              (mt/client :post 200 "session/reset_password" {:token token, :password "new-pw-2!Abc"})
              (is (some? (:id (mt/client :post 200 "session" {:username (:email user)
                                                              :password "new-pw-2!Abc"}))))
              (is (false? (auth-identity/password-reset-required? (:id user)))
                  "setting the new password clears the expiry"))))))))

(deftest password-reset-token-valid-ordinary-reset-test
  (testing "GET /api/session/password_reset_token_valid does not report an ordinary reset as admin-required"
    (mt/with-temp [:model/User user {}]
      (auth-identity/set-password! (:id user) "old-pw-1!Abc")
      (is (= {:valid true, :password_reset_required false}
             (mt/client :get 200 "session/password_reset_token_valid"
                        :token (auth-identity/create-password-reset! (:id user)))))
      (is (= {:valid false, :password_reset_required false}
             (mt/client :get 200 "session/password_reset_token_valid" :token (str (:id user) "_not-a-token")))))))

(deftest force-password-reset-emails-reset-link-test
  (testing "POST /api/user/force-password-reset emails the user a working reset link by default"
    (mt/with-temp [:model/User user {:is_superuser false}]
      (auth-identity/set-password! (:id user) "old-pw-1!Abc")
      (mt/with-fake-inbox
        (is (= {:users_reset 1, :emails_queued 1}
               (mt/with-expected-messages 1
                 (mt/user-http-request :crowberto :post 200 "user/force-password-reset" {:user_ids [(:id user)]}))))
        (let [body  (-> (get @mt/inbox (:email user)) first :body first :content)
              token (second (re-find #"/auth/reset_password/([^\"<\s]+)" body))]
          (is (some? token))
          (testing "says an administrator reset it, rather than that it's safe to ignore"
            (is (str/includes? body "An administrator has reset the password"))
            (is (not (str/includes? body "safe to ignore"))))
          (mt/client :post 200 "session/reset_password" {:token token, :password "new-pw-2!Abc"}))))))

(deftest force-password-reset-sso-user-test
  (testing "POST /api/user/force-password-reset on someone who signs in with SSO"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temporary-setting-values [google-auth-client-id "pretend-client-id.apps.googleusercontent.com"
                                         google-auth-enabled   true]
        (mt/with-temp [:model/User {sso-only :id} {:sso_source :google}
                       :model/User {with-pw :id :as with-pw-user} {:sso_source :google}]
          (t2/delete! :model/AuthIdentity :user_id sso-only :provider "password")
          (auth-identity/set-password! with-pw "old-pw-1!Abc")
          (mt/with-temp [:model/Session _ {:user_id sso-only, :session_key (session/generate-session-key)}]
            (mt/with-fake-inbox
              (testing "logs them out and is audited, even with no password to block"
                (is (= {:users_reset 1, :emails_queued 0}
                       (mt/user-http-request :crowberto :post 200 "user/force-password-reset" {:user_ids [sso-only]})))
                (is (=? {:end_reason "forced-password-change", :ended_by_user_id (mt/user->id :crowberto)}
                        (t2/select-one :model/Session :user_id sso-only)))
                (is (=? {:topic :password-reset-forced, :model_id sso-only}
                        (mt/latest-audit-log-entry :password-reset-forced sso-only))))
              (testing "sends no reset link while their provider is enabled, even if they also have a password"
                (is (= {:users_reset 1, :emails_queued 0}
                       (mt/user-http-request :crowberto :post 200 "user/force-password-reset" {:user_ids [with-pw]})))
                (is (true? (auth-identity/password-reset-required? with-pw)))
                (is (empty? (get @mt/inbox (:email with-pw-user))))))))))))

(deftest force-password-reset-bulk-test
  (testing "POST /api/user/force-password-reset"
    (mt/with-temp [:model/User {a :id} {}
                   :model/User {b :id} {}
                   :model/User {inactive-id :id} {:is_active false}]
      (auth-identity/set-password! a "old-pw-1!Abc")
      (auth-identity/set-password! b "old-pw-1!Abc")
      (testing "is superuser only"
        (mt/user-http-request :rasta :post 403 "user/force-password-reset" {:user_ids [a]}))
      (testing "needs exactly one of user_ids and all"
        (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {})
        (testing "an empty user_ids is refused, so it can never be read as everyone or as nobody"
          (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids []})
          (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids [], :all true}))
        (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids [a], :all true}))
      (testing "only takes include_self with all"
        (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids [a], :include_self true}))
      (testing "refuses inactive or missing users in user_ids"
        (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids [a inactive-id]})
        (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:user_ids [a 999999]}))
      (testing "user_ids resets exactly those users, and emails each of them"
        (mt/with-fake-inbox
          (is (= {:users_reset 2, :emails_queued 2}
                 (mt/with-expected-messages 2
                   (mt/user-http-request :crowberto :post 200 "user/force-password-reset" {:user_ids [a b a]}))))
          (is (= (t2/select-fn-set :email :model/User :id [:in [a b]])
                 (set (keys @mt/inbox)))))
        (is (= {:password_reset_required true}
               (mt/client :post 200 "session" {:username (t2/select-one-fn :email :model/User :id a)
                                               :password "old-pw-1!Abc"}))))
      (testing "all is refused when email is not set up, and resets nobody"
        (mt/with-temporary-setting-values [email-smtp-host nil]
          (let [expired-passwords #(t2/count :model/AuthIdentity :provider "password" :expires_at [:not= nil])
                before            (expired-passwords)]
            (is (= "Email must be set up to force everyone to reset their password."
                   (mt/user-http-request :crowberto :post 400 "user/force-password-reset" {:all true})))
            (is (= before (expired-passwords))))))
      (testing "all resets every active user but the caller, who stays logged in"
        (let [expected (t2/count :model/User :type "personal" :is_active true :id [:not= (mt/user->id :crowberto)])]
          (try
            (is (=? {:users_reset expected}
                    (mt/with-fake-inbox
                      (mt/user-http-request :crowberto :post 200 "user/force-password-reset"
                                            {:all true, :send_email false}))))
            (is (=? {:id (mt/user->id :crowberto)} (mt/user-http-request :crowberto :get 200 "user/current")))
            (finally
              ;; the shared test users must be able to log in again
              (clear-forced-password-resets!))))))))

(deftest force-password-reset-self-test
  (testing "POST /api/user/force-password-reset with the caller's own id resets them, emails them, and signs them out"
    (mt/with-temp [:model/User admin {:is_superuser true}]
      (auth-identity/set-password! (:id admin) "admin-pw-1!Abc")
      (let [admin-creds {:username (:email admin), :password "admin-pw-1!Abc"}
            session-key (:id (mt/client :post 200 "session" admin-creds))]
        (mt/with-fake-inbox
          (let [response (mt/with-expected-messages 1
                           (mt/client-full-response session-key :post 200 "user/force-password-reset"
                                                    {:user_ids [(:id admin)]}))]
            (is (= {:users_reset 1, :emails_queued 1} (:body response)))
            (testing "the response clears the caller's session cookie"
              (is (str/includes? (str/join " " (u/one-or-many (get-in response [:headers "Set-Cookie"])))
                                 "metabase.SESSION=;")))
            (is (contains? @mt/inbox (:email admin)) "they are emailed a link to set a new password")))
        (testing "their session is ended and their password asks for a reset"
          (mt/client session-key :get 401 "user/current")
          (is (= {:password_reset_required true} (mt/client :post 200 "session" admin-creds))))))))

(deftest force-password-reset-include-self-test
  (testing "POST /api/user/force-password-reset with all and include_self resets the caller too, last, and signs them out"
    (mt/with-temp [:model/User admin {:is_superuser true}
                   :model/User other {}]
      (auth-identity/set-password! (:id admin) "admin-pw-1!Abc")
      (auth-identity/set-password! (:id other) "other-pw-1!Abc")
      (let [admin-creds {:username (:email admin), :password "admin-pw-1!Abc"}
            session-key (:id (mt/client :post 200 "session" admin-creds))]
        (try
          (let [response (mt/with-fake-inbox
                           (mt/client-full-response session-key :post 200 "user/force-password-reset"
                                                    {:all true, :include_self true, :send_email false}))]
            (is (=? {:users_reset (t2/count :model/User :type "personal" :is_active true)
                     :emails_queued 0}
                    (:body response)))
            (testing "the response clears the caller's session cookie"
              (is (str/includes? (str/join " " (u/one-or-many (get-in response [:headers "Set-Cookie"])))
                                 "metabase.SESSION=;"))))
          (testing "the caller's session is ended and their password no longer works"
            (mt/client session-key :get 401 "user/current")
            (is (= {:password_reset_required true} (mt/client :post 200 "session" admin-creds))))
          (testing "everyone else was reset too"
            (is (= {:password_reset_required true}
                   (mt/client :post 200 "session" {:username (:email other), :password "other-pw-1!Abc"}))))
          (finally
            ;; the shared test users must be able to log in again
            (clear-forced-password-resets!)))))))

(deftest create-user-without-names-test
  (testing "POST /api/user succeeds when first and last name are omitted (#22754)"
    (mt/with-model-cleanup [:model/User]
      (mt/with-fake-inbox
        (let [email (mt/random-email)
              resp  (mt/user-http-request :crowberto :post 200 "user" {:email email})]
          (is (=? {:first_name nil
                   :last_name  nil
                   :email      email}
                  resp)))))))

(deftest update-blank-name-rejected-test
  (testing "PUT /api/user/:id rejects a blank/whitespace first_name (#46449)"
    (mt/with-temp [:model/User {id :id} {}]
      (let [resp (mt/user-http-request :crowberto :put 400 (str "user/" id) {:first_name " "})]
        (is (contains? (:errors resp) :first_name))))))

(deftest invite-email-links-to-password-reset-test
  (testing "POST /api/user with SMTP configured sends an invite email linking to the set-a-password flow (#23630)"
    (mt/with-model-cleanup [:model/User]
      (notification.tu/with-send-notification-sync
        (mt/with-fake-inbox
          (let [email (mt/random-email)]
            (mt/user-http-request :crowberto :post 200 "user"
                                  {:first_name "Inv" :last_name "Itee" :email email})
            (let [body (-> @mt/inbox (get email) first :body first :content)]
              (is (some? body))
              (is (re-find #"/auth/reset_password/" body)))))))))

(deftest update-user-group-memberships-keeps-unchanged-all-users-test
  (testing "PUT /api/user/:id with the full set of groups, All Users included and unchanged, adds the other groups"
    (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                   :model/PermissionsGroup {group-2 :id} {}]
      (mt/with-model-cleanup [:model/User]
        (let [[{user-id :id}] (user/create-users! [{:email      "keeps-all-users@example.com"
                                                    :first_name "Test"
                                                    :last_name  "User"}])
              all-users-id    (:id (perms-group/all-users))]
          (is (contains? (user/group-ids user-id) all-users-id))
          (mt/user-http-request :crowberto :put 200 (str "user/" user-id)
                                {:user_group_memberships [{:id all-users-id} {:id group-1} {:id group-2}]})
          (is (= #{all-users-id group-1 group-2} (user/group-ids user-id))))))))
