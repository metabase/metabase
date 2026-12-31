(ns metabase.users.models.user-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as schema-migrations-test.impl]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.auth-identity.provider :as provider]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.premium-features.core :as premium-features]
   [metabase.premium-features.token-check :as token-check]
   [metabase.request.core :as request]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.sso.ldap-test-util :as ldap.test]
   [metabase.tenants.core :as tenants]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.users.db :as users.db]
   [metabase.users.models.user :as user]
   [metabase.users.schema :as users.schema]
   [metabase.users.settings :as users.settings]
   [metabase.util :as u]
   [metabase.util.encryption :as encryption]
   [metabase.util.log.capture :as log.capture]
   [metabase.util.malli.registry :as mr]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures
  :once
  (fixtures/initialize :test-users :notifications))

;;; Tests for invite-user and SSO user provisioning

(defn- maybe-accept-invite!
  "Accept an invite if applicable. Look in the body of the content of the invite email for the reset token since this is
  the only place to get it (the token stored in the DB is an encrypted hash)."
  [new-user-email-address]
  (when-let [[{[{invite-email :content}] :body}] (get @mt/inbox new-user-email-address)]
    (let [[_ reset-token] (re-find #"/auth/reset_password/(\d+_[\w_-]+)\?.+#new" invite-email)]
      (client/client :post 200 "session/reset_password" {:token    reset-token
                                                         :password "p@ssword1"}))))

(defn sent-emails
  "Fetch the emails that have been sent in the form of a map of email address -> sequence of email subjects.
  For test-writing convenience the random email and names assigned to the new user are replaced with `<New User>`."
  [new-user-email-address new-user-first-name new-user-last-name]
  (into {} (for [[address emails] @mt/inbox
                 :let             [address (if (= address new-user-email-address)
                                             "<New User>"
                                             address)]]
             [address (for [{subject :subject} emails]
                        (str/replace subject (str new-user-first-name " " new-user-last-name) "<New User>"))])))

(def ^:private ^:dynamic *sso-user-data* nil)

(methodical/defmethod provider/authenticate :provider/test-sso
  [_provider _request]
  {:success? true :user-data *sso-user-data*})

(defn- sso-login!
  "Provision `user-data` by logging in through `:provider/test-sso`. The provider joins the auth-identity hierarchy only
  for this call, so tests that check every registered provider (e.g. the MFA gate's) never see it."
  [user-data]
  (auth-identity/derive! :provider/test-sso ::provider/provider)
  (auth-identity/derive! :provider/test-sso ::provider/create-user-if-not-exists)
  (try
    (binding [*sso-user-data* user-data]
      (provider/login! :provider/test-sso {:session/skip? true}))
    (finally
      (auth-identity/underive! :provider/test-sso ::provider/create-user-if-not-exists)
      (auth-identity/underive! :provider/test-sso ::provider/provider))))

(defn- invite-user-accept-and-check-inboxes!
  "Create user by passing `invite-user-args` to `create-and-invite-user!`, or via a dummy sso provider,
  and return a map of each email address to the subjects of the emails sent to it."
  [& {:keys [sso-auth? accept-invite? password invitor]
      :or   {accept-invite? true}}]
  (mt/with-temporary-setting-values [site-name "Metabase"]
    (mt/with-fake-inbox
      (let [new-user-email      (mt/random-email)
            new-user-first-name (mt/random-name)
            new-user-last-name  (mt/random-name)
            new-user            {:first_name new-user-first-name
                                 :last_name  new-user-last-name
                                 :email      new-user-email
                                 :password   password}]
        (try
          (if sso-auth?
            (sso-login! (-> new-user (dissoc :password) (assoc :sso_source :google)))
            (user/create-and-invite-user! new-user invitor false))
          (when accept-invite?
            (maybe-accept-invite! new-user-email))
          (sent-emails new-user-email new-user-first-name new-user-last-name)
          ;; Clean up after ourselves
          (finally
            (t2/delete! :model/User :email new-user-email)))))))

(def ^:private default-invitor
  {:id 1, :email "crowberto@metabase.com", :is_active true, :first_name "Crowberto"})

;; Admins are notified of new joins via `all-admin-recipients`, which excludes admins who haven't yet accepted their
;; own invitation (i.e. `last_login` is still nil). These tests therefore construct fresh admin users with explicit
;; `last_login` state — relying on seeded users like `:crowberto` is fragile because their `last_login` is set as a
;; side effect of earlier tests authenticating as them.

(defn- with-fresh-accepted-admin!
  "Create a temp admin User with `last_login` set (representing an admin who has accepted their invitation), pass them
  to `f`, then let `mt/with-temp` clean them up."
  [f]
  (mt/with-temp [:model/User admin {:is_superuser true, :email "accepted-admin@example.com"}]
    (t2/update! :model/User :id (:id admin) {:last_login [:now]})
    (f admin)))

(deftest new-user-invite-email-test
  (notification.tu/with-send-notification-sync
    (testing "New user should get an invite email"
      (is (= {"<New User>" ["You're invited to join Metabase's Metabase"]}
             (invite-user-accept-and-check-inboxes! :invitor default-invitor, :accept-invite? false))))))

(deftest admin-email-on-user-acceptance-test
  (notification.tu/with-send-notification-sync
    (testing "admin should get an email when a new user joins"
      (with-fresh-accepted-admin!
        (fn [admin]
          (is (= {"<New User>"     ["You're invited to join Metabase's Metabase"]
                  (:email admin)   ["<New User> accepted their Metabase invite"]}
                 (-> (invite-user-accept-and-check-inboxes! :invitor default-invitor)
                     (select-keys ["<New User>" (:email admin)])))))))))

(deftest admin-email-with-site-admin-test
  (notification.tu/with-send-notification-sync
    (testing "site admin should also get email when user joins"
      (with-fresh-accepted-admin!
        (fn [admin]
          (mt/with-temporary-setting-values [admin-email "cam2@metabase.com"]
            (is (= {"<New User>"          ["You're invited to join Metabase's Metabase"]
                    (:email admin)        ["<New User> accepted their Metabase invite"]
                    "cam2@metabase.com"   ["<New User> accepted their Metabase invite"]}
                   (-> (invite-user-accept-and-check-inboxes! :invitor default-invitor)
                       (select-keys ["<New User>" (:email admin) "cam2@metabase.com"]))))))))))

(deftest inactive-admin-no-email-test
  (notification.tu/with-send-notification-sync
    (testing "inactive admin should not get email when user joins"
      (with-fresh-accepted-admin!
        (fn [admin]
          (mt/with-temp [:model/User inactive-admin {:is_superuser true, :is_active false}]
            (is (= {"<New User>"   ["You're invited to join Metabase's Metabase"]
                    (:email admin) ["<New User> accepted their Metabase invite"]}
                   (-> (invite-user-accept-and-check-inboxes! :invitor (assoc inactive-admin :is_active false))
                       (select-keys ["<New User>" (:email admin) (:email inactive-admin)]))))))))))

(deftest pending-admin-no-email-test
  (notification.tu/with-send-notification-sync
    (testing "an admin who hasn't yet accepted their own invitation should not receive user-joined emails"
      (with-fresh-accepted-admin!
        (fn [accepted-admin]
          (mt/with-temp [:model/User pending-admin {:is_superuser true
                                                    :email        "pending-admin@example.com"}]
            ;; pending-admin keeps last_login = nil — they've been invited but haven't accepted.
            (let [inboxes (invite-user-accept-and-check-inboxes! :invitor default-invitor)]
              (is (nil? (get inboxes (:email pending-admin)))
                  "pending admin should not be notified")
              (is (= ["<New User> accepted their Metabase invite"]
                     (get inboxes (:email accepted-admin)))
                  "accepted admin should still be notified"))))))))

(deftest google-auth-admin-emails-test
  (notification.tu/with-send-notification-sync
    (testing "for google auth, all accepted admins should get an email"
      (mt/with-temporary-raw-setting-values [send-new-sso-user-admin-email? "true"]
        (mt/with-temp [:model/User admin-1 {:is_superuser true, :email "accepted-admin-1@example.com"}
                       :model/User admin-2 {:is_superuser true, :email "accepted-admin-2@example.com"}]
          (t2/update! :model/User :id (:id admin-1) {:last_login [:now]})
          (t2/update! :model/User :id (:id admin-2) {:last_login [:now]})
          (is (= {(:email admin-1) ["<New User> created a Metabase account"]
                  (:email admin-2) ["<New User> created a Metabase account"]}
                 (-> (invite-user-accept-and-check-inboxes! :sso-auth? true)
                     (select-keys [(:email admin-1) (:email admin-2)])))))))))

(deftest google-auth-site-admin-email-test
  (notification.tu/with-send-notification-sync
    (testing "for google auth, site admin should also get email"
      (mt/with-temporary-raw-setting-values [send-new-sso-user-admin-email? "true"]
        (mt/with-temporary-raw-setting-values [admin-email "cam2@metabase.com"]
          (with-fresh-accepted-admin!
            (fn [admin]
              (is (= {(:email admin)      ["<New User> created a Metabase account"]
                      "cam2@metabase.com" ["<New User> created a Metabase account"]}
                     (-> (invite-user-accept-and-check-inboxes! :sso-auth? true)
                         (select-keys [(:email admin) "cam2@metabase.com"])))))))))))

(deftest google-auth-inactive-admin-no-email-test
  (notification.tu/with-send-notification-sync
    (testing "for google auth, inactive admin should not get email"
      (mt/with-temporary-raw-setting-values [send-new-sso-user-admin-email? "true"]
        (with-fresh-accepted-admin!
          (fn [admin]
            (mt/with-temp [:model/User inactive {:is_superuser true, :is_active false}]
              (is (= {(:email admin) ["<New User> created a Metabase account"]}
                     (-> (invite-user-accept-and-check-inboxes! :sso-auth? true)
                         (select-keys [(:email admin) (:email inactive)])))))))))))

(deftest google-auth-setting-disabled-test
  (notification.tu/with-send-notification-sync
    (testing "for google auth, no emails sent if setting is disabled"
      (mt/with-premium-features #{:sso-ldap}
        (mt/with-temporary-raw-setting-values [send-new-sso-user-admin-email? "false"]
          (with-fresh-accepted-admin!
            (fn [admin]
              (is (= (if config/ee-available?
                       {}
                       {(:email admin) ["<New User> created a Metabase account"]})
                     (-> (invite-user-accept-and-check-inboxes! :sso-auth? true)
                         (select-keys [(:email admin)])))))))))))

(deftest sso-login-link-email-test
  (notification.tu/with-send-notification-sync
    (testing "if sso enabled and password login is disabled, email should send a link to sso login"
      (mt/with-premium-features #{:disable-password-login}
        (mt/with-temporary-setting-values [enable-password-login false]
          (ldap.test/with-ldap-server!
            (invite-user-accept-and-check-inboxes! :invitor default-invitor , :accept-invite? false)
            (is (seq (mt/regex-email-bodies #"/auth/login")))))))))

(deftest new-admin-user-test
  (testing (str "when you create a new user with `is_superuser` set to `true`, it should create a "
                "PermissionsGroupMembership object")
    (mt/with-model-cleanup [:model/User]
      (let [[user] (user/create-users! [{:email "new-admin-user-test-1@example.com" :is_superuser true}])]
        (is (true?
             (t2/exists? :model/PermissionsGroupMembership :user_id (u/the-id user), :group_id (u/the-id (perms-group/admin)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            New Group IDs Functions                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn group-names [groups-or-ids]
  (when (seq groups-or-ids)
    (t2/select-fn-set :name :model/PermissionsGroup :id [:in (map u/the-id groups-or-ids)])))

(defn- do-with-group! [group-properties group-members f]
  (mt/with-temp [:model/PermissionsGroup group group-properties]
    (perms-group-membership/add-users-to-groups! (for [member group-members]
                                                   {:user (if (keyword? member)
                                                            (mt/user->id member)
                                                            (u/the-id member))
                                                    :group group}))
    (f group)))

(defmacro ^:private with-groups! [[group-binding group-properties members & more-groups] & body]
  (if (seq more-groups)
    `(with-groups! [~group-binding ~group-properties ~members]
       (with-groups! ~more-groups
         ~@body))
    `(do-with-group! ~group-properties ~members (fn [~group-binding] ~@body))))

(deftest group-ids-test
  (testing "the `group-ids` hydration function"
    (testing "should work as expected"
      (with-groups! [_ {:name "Group 1"} #{:lucky :rasta}
                     _ {:name "Group 2"} #{:lucky}
                     _ {:name "Group 3"} #{}]
        (is (= #{"All Users" "Group 2" "Group 1"}
               (group-names (user/group-ids (mt/user->id :lucky)))))))
    (testing "should take the same number of DB calls for a User in 2 groups and in 6"
      (with-groups! [_ {:name "Group 1"} #{:lucky :rasta}
                     _ {:name "Group 2"} #{:lucky}
                     _ {:name "Group 3"} #{:lucky}
                     _ {:name "Group 4"} #{:lucky}
                     _ {:name "Group 5"} #{:lucky}]
        (let [counted (fn [user-id]
                        (t2/with-call-count [call-count]
                          (let [group-ids (user/group-ids user-id)]
                            [(count group-ids) (call-count)])))
              _               (counted (mt/user->id :crowberto))
              [small-groups small-calls] (counted (mt/user->id :rasta))
              [large-groups large-calls] (counted (mt/user->id :lucky))]
          (is (= [2 6] [small-groups large-groups]))
          (is (= small-calls large-calls)))))
    (testing "shouldn't barf if passed `nil`"
      (is (= nil
             (user/group-ids nil))))))

(deftest add-group-ids-test
  (testing "the `add-group-ids` hydration function"
    (testing "should do a batched hydate"
      (with-groups! [_ {:name "Group 1"} #{:lucky :rasta}
                     _ {:name "Group 2"} #{:lucky}
                     _ {:name "Group 3"} #{}]
        (let [users (user/add-group-ids (map test.users/fetch-user [:lucky :rasta]))]
          (is (= {"Lucky" #{"All Users" "Group 1" "Group 2"}
                  "Rasta" #{"All Users" "Group 1"}}
                 (zipmap (map :first_name users)
                         (map (comp group-names :group_ids) users)))))))
    (testing "should be the hydrate function for `:group_ids`"
      (mt/with-dynamic-fn-redefs [user/group-ids     (constantly '(user/group-ids <user>))
                                  user/add-group-ids (fn [users]
                                                       (for [user users]
                                                         (assoc user :group_ids '(user/add-group-ids <users>))))]
        (testing "for a single User"
          (is (= '(user/add-group-ids <users>)
                 (-> (t2/hydrate (t2/select-one :model/User :id (mt/user->id :lucky)) :group_ids)
                     :group_ids))))
        (testing "for multiple Users"
          (is (= '[(user/add-group-ids <users>)
                   (user/add-group-ids <users>)]
                 (as-> (map test.users/fetch-user [:rasta :lucky]) users
                   (t2/hydrate users :group_ids)
                   (mapv :group_ids users)))))))
    (testing "should take the same number of DB calls for 2 Users and for 6"
      (with-groups! [_ {:name "Group 1"} #{:lucky :rasta}
                     _ {:name "Group 2"} #{:lucky}
                     _ {:name "Group 3"} #{}]
        (mt/with-temp [:model/User user-1 {}
                       :model/User user-2 {}
                       :model/User user-3 {}
                       :model/User user-4 {}]
          (let [users   (into (mapv test.users/fetch-user [:lucky :rasta]) [user-1 user-2 user-3 user-4])
                counted (fn [users]
                          (t2/with-call-count [call-count]
                            (dorun (user/add-group-ids users))
                            (call-count)))]
            (counted (take 1 users))
            (is (= (counted (take 2 users)) (counted users)))))))
    (testing "shouldn't barf if passed an empty seq"
      (is (= nil
             (user/add-group-ids []))))))

(defn user-group-names [user-or-id-or-kw]
  (group-names (user/group-ids (if (keyword? user-or-id-or-kw)
                                 (test.users/fetch-user user-or-id-or-kw)
                                 user-or-id-or-kw))))

(deftest set-permissions-groups-test
  (testing "set-permissions-groups!"
    (testing "should be able to add a User to new groups"
      (with-groups! [group-1 {:name "Group 1"} #{}
                     group-2 {:name "Group 2"} #{}]
        (user/set-permissions-groups! (mt/user->id :lucky) #{(perms-group/all-users) group-1 group-2})
        (is (= #{"All Users" "Group 1" "Group 2"}
               (user-group-names :lucky)))))
    (testing "should be able to remove a User from groups"
      (with-groups! [_group-1 {:name "Group 1"} #{:lucky}
                     _group-2 {:name "Group 2"} #{:lucky}]
        (user/set-permissions-groups! (mt/user->id :lucky) #{(perms-group/all-users)})
        (is (= #{"All Users"}
               (user-group-names :lucky)))))
    (testing "should be able to add & remove groups at the same time! :wow:"
      (with-groups! [_group-1 {:name "Group 1"} #{:lucky}
                     group-2 {:name "Group 2"} #{}]
        (user/set-permissions-groups! (mt/user->id :lucky) #{(perms-group/all-users) group-2})
        (is (= #{"All Users" "Group 2"}
               (user-group-names :lucky)))))
    (testing "should throw an Exception if you attempt to remove someone from All Users"
      (with-groups! [group-1 {:name "Group 1"} #{}]
        (is (thrown? Exception
                     (user/set-permissions-groups! (mt/user->id :lucky) #{group-1})))))
    (testing "should be able to add someone to the Admin group"
      (mt/with-model-cleanup [:model/User]
        (let [[user] (user/create-users! [{:email "set-permissions-groups-test-1@example.com"}])]
          (user/set-permissions-groups! user #{(perms-group/all-users) (perms-group/admin)})
          (is (= #{"Administrators" "All Users"}
                 (user-group-names user)))
          (testing "their is_superuser flag should be set to true"
            (is (true?
                 (t2/select-one-fn :is_superuser :model/User :id (u/the-id user))))))))
    (testing "should be able to remove someone from the Admin group"
      (mt/with-model-cleanup [:model/User]
        (let [[user] (user/create-users! [{:email "set-permissions-groups-test-2@example.com" :is_superuser true}])]
          (user/set-permissions-groups! user #{(perms-group/all-users)})
          (is (= #{"All Users"}
                 (user-group-names user)))
          (testing "their is_superuser flag should be set to false"
            (is (= false
                   (t2/select-one-fn :is_superuser :model/User :id (u/the-id user))))))))
    (testing "should run all changes in a transaction -- if one set of changes fails, others should not be persisted"
      (testing "Invalid ADD operation"
        ;; User should not be removed from the admin group because the attempt to add them to the Integer/MAX_VALUE group
        ;; should fail, causing the entire transaction to fail
        (mt/test-helpers-set-global-values!
          (mt/with-model-cleanup [:model/User]
            (let [[user] (user/create-users! [{:email "set-permissions-groups-test-3@example.com" :is_superuser true}])]
              (u/ignore-exceptions
                (user/set-permissions-groups! user #{(perms-group/all-users) Integer/MAX_VALUE}))
              (is (true?
                   (t2/select-one-fn :is_superuser :model/User :id (u/the-id user))))))))
      (testing "Invalid REMOVE operation"
        ;; Attempt to remove someone from All Users + add to a valid group at the same time -- neither should persist
        (mt/with-temp [:model/User _]
          (with-groups! [group {:name "Group"} {}]
            (u/ignore-exceptions
              (user/set-permissions-groups! (test.users/fetch-user :lucky) #{group})))
          (is (= #{"All Users"}
                 (user-group-names :lucky))
              "If an INVALID REMOVE is attempted, valid adds should not be persisted"))))))

(deftest store-locale-test
  (testing "`:locale` is stored on creation and update"
    (mt/with-temp [:model/User {user-id :id} {:locale "en_US"}]
      (is (= "en_US"
             (t2/select-one-fn :locale :model/User :id user-id)))
      (t2/update! :model/User :id user-id {:locale "en_GB"})
      (is (= "en_GB"
             (t2/select-one-fn :locale :model/User :id user-id))))))

(deftest normalize-locale-test
  (testing "`:locale` should be normalized"
    (mt/with-temp [:model/User {user-id :id} {:locale "EN-us"}]
      (testing "creating a new User"
        (is (= "en_US"
               (t2/select-one-fn :locale :model/User :id user-id))))
      (testing "updating a User"
        (t2/update! :model/User :id user-id {:locale "en-GB"})
        (is (= "en_GB"
               (t2/select-one-fn :locale :model/User :id user-id)))))))

(deftest delete-pulse-subscriptions-when-archived-test
  (testing "Delete a User's Pulse/Alert/Dashboard Subscription subscriptions when they get archived"
    (mt/with-temp [:model/User                  {user-id :id}          {}
                   :model/Pulse                 {pulse-id :id}         {}
                   :model/PulseChannel          {pulse-channel-id :id} {:pulse_id pulse-id}
                   :model/PulseChannelRecipient _ {:pulse_channel_id pulse-channel-id, :user_id user-id}]
      (letfn [(subscription-exists? []
                (t2/exists? :model/PulseChannelRecipient :pulse_channel_id pulse-channel-id, :user_id user-id))]
        (testing "Sanity check: subscription should exist"
          (is (subscription-exists?)))
        (testing "user is updated but not archived: don't delete the subscription"
          (is (nil? (user/update-users! [{:id user-id :is_active true :first_name "New name"}])))
          (is (subscription-exists?)))
        (testing "archive the user"
          (is (nil? (user/update-users! [{:id user-id :is_active false}]))))
        (testing "subscription should no longer exist"
          (is (not (subscription-exists?))))))))

(deftest last-acknowledged-version-can-be-read-and-set
  (testing "last-acknowledged-version can be read and set"
    (mt/with-test-user :rasta
      (let [old-version (setting/get :last-acknowledged-version)
            new-version "v0.47.1"]
        (try
          (is (not= new-version old-version))
          (setting/set! :last-acknowledged-version new-version)
          (is (= new-version (setting/get :last-acknowledged-version)))
          ;; Ensure it's saved on the user, not globally:
          (is (= new-version (:last-acknowledged-version (t2/select-one-fn :settings :model/User :id (mt/user->id :rasta)))))
          (finally
            (setting/set! :last-acknowledged-version old-version)))))))

(deftest last-acknowledged-version-is-set-on-create
  (testing "last-acknowledged-version is automatically set for new users"
    (with-redefs [config/mb-version-info (assoc config/mb-version-info :tag "v0.47.1")]
      (mt/with-temp [:model/User {user-id :id} {}]
        (request/with-current-user user-id
          (is (= "v0.47.1" (setting/get :last-acknowledged-version))))))))

(defn- group-ids-of
  "The ids of the groups the User with `user-id` belongs to."
  [user-id]
  (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id))

(deftest create-user-joins-default-groups-test
  (let [email (mt/random-email)]
    (try
      (testing "personal user joins All Users only"
        (let [[{user-id :id}] (user/create-users! [{:email email}])]
          (is (= #{(:id (perms-group/all-users))} (group-ids-of user-id)))))
      (finally
        (t2/delete! :model/User :email email))))
  (let [email (mt/random-email)]
    (try
      (testing "superuser joins All Users and Administrators"
        (let [[{user-id :id}] (user/create-users! [{:email email :is_superuser true}])]
          (is (= #{(:id (perms-group/all-users)) (:id (perms-group/admin))} (group-ids-of user-id)))
          (is (true? (t2/select-one-fn :is_superuser :model/User :id user-id)))))
      (finally
        (t2/delete! :model/User :email email)))))

(deftest create-user-refused-over-user-limit-test
  (let [email (mt/random-email)]
    (mt/with-dynamic-fn-redefs [token-check/max-users-allowed (constantly 1)]
      (testing "personal user over limit is refused"
        (is (thrown-with-msg? Exception #"Adding another user would exceed the maximum"
                              (first (user/create-users! [{:email email}]))))
        (is (not (t2/exists? :model/User :email email))))
      (testing "api-key user is not counted"
        (try
          (is (some? (first (user/create-users! [{:email email :type :api-key}]))))
          (finally
            (t2/delete! :model/User :email email)))))))

(deftest stand-in-email-domain-is-only-for-stand-ins-test
  (let [stand-in-email (str "permission-preview-group-1@" user/stand-in-email-domain)]
    (testing "a personal user can't be created with a stand-in address, in any case"
      (doseq [email [stand-in-email (u/upper-case-en stand-in-email)]]
        (is (thrown-with-msg? Exception #"Invalid email"
                              (user/create-users! [{:email email}])))
        (is (not (t2/exists? :model/User :email (u/lower-case-en email))))))
    (testing "a personal user can't change their email to a stand-in address"
      (mt/with-temp [:model/User {user-id :id} {}]
        (is (thrown-with-msg? Exception #"Invalid email"
                              (user/update-users! [{:id user-id :email stand-in-email}])))
        (is (not= stand-in-email (t2/select-one-fn :email :model/User :id user-id)))))
    (testing "guard: a stand-in can be created and keeps its address on update"
      (mt/with-model-cleanup [:model/User]
        (let [[{user-id :id}] (user/create-users! [{:email stand-in-email :type :permission-preview :is_active false}])]
          (is (nil? (user/update-users! [{:id user-id :email stand-in-email :first_name "Stand-in"}]))))))))

(deftest create-users-with-different-columns-keeps-defaults-test
  (mt/with-model-cleanup [:model/User]
    (let [emails [(mt/random-email) (mt/random-email)]
          users  (user/create-users! [{:email (first emails) :is_qbnewb false :type :api-key}
                                      {:email (second emails)}])]
      (testing "rows come back in order"
        (is (= emails (map :email users))))
      (testing "row without a column keeps its default"
        (is (= [{:type :api-key :is_qbnewb false} {:type :personal :is_qbnewb true}]
               (for [{id :id} users]
                 (into {} (t2/select-one [:model/User :type :is_qbnewb] :id id)))))))))

(deftest import-created-users-join-all-users-test
  (let [emails [(mt/random-email) (mt/random-email)]]
    (try
      (let [users (serialization/insert-stub-users! (mapv #(hash-map :email % :is_active false) emails))]
        (is (= (set emails) (set (map :email users))))
        (doseq [{user-id :id} users]
          (is (= #{(:id (perms-group/all-users))} (group-ids-of user-id)))))
      (finally
        (t2/delete! :model/User :email [:in emails])))))

(defn- same-change
  "The update rows that give each of the Users with `user-ids` the same `changes`."
  [user-ids changes]
  (mapv (fn [row-id] (assoc changes :id row-id)) user-ids))

(def ^:private per-row-update-statements
  "The statements Toucan runs for each row it writes separately from the others of one update, because the row already
  holds part of the changes: the SELECT for the before-update hook and the UPDATE, so 2."
  2)

(defn- grows-at-most-per-row?
  "Whether the update count `six` at 6 rows in mixed stored state exceeds the count `two` at 2 rows by no more than the
  per-row cost."
  [two six]
  (<= (- six two) (* 4 per-row-update-statements)))

(deftest update-users-over-mixed-stored-state-test
  (mt/with-model-cleanup [:model/User]
    (let [users    (user/create-users! (mapv (fn [i] {:email        (str (random-uuid) "@example.com")
                                                      :is_superuser (odd? i)})
                                             (range 6)))
          user-ids (mapv :id users)]
      (user/update-users! (same-change (take-nth 2 user-ids) {:is_active false}))
      (let [stamps (t2/select-pk->fn :deactivated_at :model/User :id [:in (take-nth 2 user-ids)])]
        (testing "deactivating and renaming Users, half of them inactive already and half of them admins"
          (user/update-users! (same-change user-ids {:is_active false :first_name "Renamed"}))
          (is (= #{[false "Renamed"]}
                 (t2/select-fn-set (juxt :is_active :first_name) :model/User :id [:in user-ids])))
          (is (every? some? (t2/select-fn-vec :deactivated_at :model/User :id [:in user-ids])))
          (is (= stamps (t2/select-pk->fn :deactivated_at :model/User :id [:in (take-nth 2 user-ids)]))
              "Users inactive already keep their stamp"))
        (testing "reactivating them clears every stamp"
          (user/update-users! (same-change user-ids {:is_active true}))
          (is (= #{nil} (t2/select-fn-set :deactivated_at :model/User :id [:in user-ids]))))))))

(deftest update-users-of-unguarded-columns-runs-fixed-statements-test
  (mt/with-model-cleanup [:model/User]
    (let [counted (fn [n]
                    (let [user-ids (t2/insert-returning-pks! :model/User (repeatedly n #(mt/with-temp-defaults :model/User)))]
                      (t2/with-call-count [call-count]
                        (user/update-users! (same-change user-ids {:first_name "Renamed"}))
                        (is (= #{"Renamed"} (t2/select-fn-set :first_name :model/User :id [:in user-ids])))
                        (call-count))))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest update-user-refuses-last-admin-test
  (mt/with-model-cleanup [:model/User]
    (let [[{user-id :id}] (user/create-users! [{:email "update-user-refuses-last-admin-test-1@example.com" :is_superuser true}])]
      (mt/with-dynamic-fn-redefs [perms-group-membership/throw-if-last-admins! (fn [_] (throw (ex-info "last admin" {:status-code 400})))]
        (testing "deactivating"
          (is (thrown-with-msg? Exception #"last admin" (user/update-users! [{:id user-id :is_active false}])))
          (is (true? (t2/select-one-fn :is_active :model/User :id user-id))))
        (testing "demoting"
          (is (thrown-with-msg? Exception #"last admin" (user/update-users! [{:id user-id :is_superuser false}])))
          (is (contains? (group-ids-of user-id) (:id (perms-group/admin))))
          (is (true? (t2/select-one-fn :is_superuser :model/User :id user-id))))))))

(deftest common-name-test
  (testing "common_name should be present depending on what is selected"
    (mt/with-temp [:model/User user {:first_name "John"
                                     :last_name  "Smith"
                                     :email      "john.smith@gmail.com"}]
      (is (= "John Smith"
             (:common_name (t2/select-one [:model/User :first_name :last_name] :id (:id user)))))
      (is (= "John Smith"
             (:common_name (t2/select-one :model/User :id (:id user)))))
      (is (nil? (:common_name (t2/select-one [:model/User :first_name :email] :id (:id user)))))
      (is (nil? (:common_name (t2/select-one [:model/User :email] :id (:id user)))))))
  (testing "common_name should be present if first_name and last_name are selected but nil and email is also selected"
    (mt/with-temp [:model/User user {:first_name nil
                                     :last_name  nil
                                     :email      "john.smith@gmail.com"}]
      (is (= "john.smith@gmail.com"
             (:common_name (t2/select-one [:model/User :email :first_name :last_name] :id (:id user)))))
      (is (nil? (:common_name (t2/select-one [:model/User :first_name :last_name] :id (:id user))))))))

(deftest block-sso-provisioning-if-instance-not-set-up
  (testing "SSO users should not be created if an admin user has not already been created (metabase-private#201)"
    (schema-migrations-test.impl/with-temp-empty-app-db [_conn :h2]
      (mdb/setup-db! :create-sample-content? true)
      (is (thrown-with-msg?
           Exception
           #"Metabase instance has not been initialized"
           (user/create-and-invite-user! {:first_name "John"
                                          :last_name  "Smith"
                                          :email      "john.smith@gmail.com"
                                          :sso_source "jwt"}
                                         default-invitor
                                         false))))))

(deftest deactivated-at-test
  (testing "deactivated_at is set when a user is deactivated and unset when reactivated (#51728)"
    (mt/with-temp [:model/User {user-id :id :as user} {}]
      (is (nil? (:deactivated_at user)))
      (t2/update! :model/User :id user-id {:is_active false})
      (let [deactivated-at (t2/select-one-fn :deactivated_at :model/User :id user-id)]
        (is (instance? java.time.OffsetDateTime deactivated-at)))
      (t2/update! :model/User :id user-id {:is_active true})
      (let [deactivated-at (t2/select-one-fn :deactivated_at :model/User :id user-id)]
        (is (nil? deactivated-at))))))

(deftest add-attributes-merges-login-and-jwt-attributes-test
  (testing "add-attributes should add :attributes key with merged login attributes"
    (let [user {:id 1, :login_attributes {"user_attr" "user_value"}
                :jwt_attributes {"jwt_attr" "jwt_value"}
                :email "test@example.com", :type :personal}
          result (user/add-attributes user)]
      (is (= {"jwt_attr" "jwt_value"
              "user_attr" "user_value"}
             (:attributes result)))
      (is (= user (dissoc result :attributes))))))

(deftest add-attributes-handles-nil-login-attributes-test
  (testing "add-attributes should handle nil login_attributes"
    (let [user {:id 1, :email "test@example.com", :type :personal
                :jwt_attributes {"jwt_attr" "jwt_value"}}
          result (user/add-attributes user)]
      (is (= {"jwt_attr" "jwt_value"}
             (:attributes result))))))

(deftest add-attributes-handles-empty-login-attributes-test
  (testing "add-attributes should handle empty login_attributes"
    (let [user {:id 1, :login_attributes {}
                :jwt_attributes {"jwt_attr" "jwt_value"}
                :email "test@example.com", :type :personal}
          result (user/add-attributes user)]
      (is (= {"jwt_attr" "jwt_value"}
             (:attributes result))))))

(deftest add-attributes-user-overrides-jwt-test
  (testing "add-attributes: user attributes should override jwt attributes with same keys"
    (let [user {:id 1, :login_attributes {"shared_key" "user_value"
                                          "user_only" "user_val"}
                :jwt_attributes   {"shared_key" "jwt_value"
                                   "jwt_only" "jwt_val"}
                :email "test@example.com", :type :personal}
          result (user/add-attributes user)]
      (is (= {"shared_key" "user_value"
              "jwt_only" "jwt_val"
              "user_only" "user_val"}
             (:attributes result))))))

(deftest add-attributes-preserves-user-fields-test
  (testing "add-attributes should preserve all other user fields"
    (let [user {:id 123
                :email "test@example.com", :type :personal
                :first_name "John"
                :last_name "Doe"
                :jwt_attributes {"jwt_attr" "jwt_value"}
                :login_attributes {"user_attr" "user_value"}}
          result (user/add-attributes user)]
      (is (= 123 (:id result)))
      (is (= "test@example.com" (:email result)))
      (is (= "John" (:first_name result)))
      (is (= "Doe" (:last_name result)))
      (is (= {"user_attr" "user_value"} (:login_attributes result)))
      (is (= {"jwt_attr" "jwt_value"
              "user_attr" "user_value"}
             (:attributes result))))))

(deftest add-attributes-merges-tenant-attributes-test
  (testing "add-attributes should merge tenant attributes"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"tenant_attr" "tenant_value"})]
      (let [user {:id 1, :login_attributes {"user_attr" "user_value"}
                  :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {"tenant_attr" "tenant_value"
                "user_attr" "user_value"}
               (:attributes result)))
        (is (= user (dissoc result :attributes)))))))

(deftest add-attributes-tenant-handles-nil-login-attributes-test
  (testing "add-attributes with tenant attributes should handle nil login_attributes"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"tenant_attr" "tenant_value"})]
      (let [user {:id 1, :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {"tenant_attr" "tenant_value"}
               (:attributes result)))))))

(deftest add-attributes-tenant-handles-empty-login-attributes-test
  (testing "add-attributes with tenant attributes should handle empty login_attributes"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"tenant_attr" "tenant_value"})]
      (let [user {:id 1, :login_attributes {}
                  :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {"tenant_attr" "tenant_value"}
               (:attributes result)))))))

(deftest add-attributes-handles-nil-tenant-attributes-test
  (testing "add-attributes should handle nil tenant attributes"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly nil)]
      (let [user {:id 1, :login_attributes {"user_attr" "user_value"}
                  :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {"user_attr" "user_value"}
               (:attributes result)))))))

(deftest add-attributes-handles-both-nil-tenant-and-user-attributes-test
  (testing "add-attributes should handle both nil tenant and user attributes"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly nil)]
      (let [user {:id 1, :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {}
               (:attributes result)))))))

(deftest add-attributes-only-personal-users-test
  (testing "add-attributes gives non-personal users NO attributes, even with stored login_attributes (UXW-4240)"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"tenant_attr" "tenant_value"})]
      (doseq [user-type [:api-key :internal]]
        (testing user-type
          (is (= {}
                 (:attributes (user/add-attributes {:id 1, :email "test@example.com"
                                                    :type user-type
                                                    :login_attributes {"user_attr" "user_value"}
                                                    :jwt_attributes {"jwt_attr" "jwt_value"}}))))))
      (testing "throws (in dev) when :type is missing from the user map, so callers can't forget to select it"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"Invalid input"
                              (user/add-attributes {:id 1, :email "test@example.com"
                                                    :login_attributes {"user_attr" "user_value"}})))))))

(deftest add-attributes-user-overrides-tenant-test
  (testing "add-attributes: user attributes should override tenant attributes with same keys"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"shared_key" "tenant_value"
                                                                      "tenant_only" "tenant_val"})]
      (let [user {:id 1, :login_attributes {"shared_key" "user_value"
                                            "user_only" "user_val"}
                  :email "test@example.com", :type :personal}
            result (user/add-attributes user)]
        (is (= {"shared_key" "user_value"
                "tenant_only" "tenant_val"
                "user_only" "user_val"}
               (:attributes result)))))))

(deftest add-attributes-tenant-preserves-user-fields-test
  (testing "add-attributes with tenant attributes should preserve all other user fields"
    (mt/with-dynamic-fn-redefs [tenants/login-attributes (constantly {"tenant_attr" "tenant_value"})]
      (let [user {:id 123
                  :email "test@example.com", :type :personal
                  :first_name "John"
                  :last_name "Doe"
                  :login_attributes {"user_attr" "user_value"}}
            result (user/add-attributes user)]
        (is (= 123 (:id result)))
        (is (= "test@example.com" (:email result)))
        (is (= "John" (:first_name result)))
        (is (= "Doe" (:last_name result)))
        (is (= {"user_attr" "user_value"} (:login_attributes result)))
        (is (= {"tenant_attr" "tenant_value"
                "user_attr" "user_value"}
               (:attributes result)))))))

;;; ------------------------------------------- Unparseable settings column --------------------------------------------

(def ^:private unparseable-settings-plaintext "not-json")

(defn- corrupt-settings-column!
  "Write a value straight into `core_user.settings` that [[metabase.models.interface/encrypted-json-out]] hands back
  un-parsed. The value is run through [[encryption/maybe-encrypt]] so it is encrypted exactly the way the column
  expects: since #80785 the encrypted read is strict and a plaintext value would throw inside `t2/select` when
  `MB_ENCRYPTION_SECRET_KEY` is set, never reaching the code under test. What is left after decryption is not JSON, so
  the transform falls back to returning the raw column value (a String) instead of a map."
  [user-id]
  (t2/query {:update (t2/table-name :model/User)
             :set    {:settings (encryption/maybe-encrypt unparseable-settings-plaintext)}
             :where  [:= :id user-id]}))

(deftest user-local-settings-unparseable-column-test
  (testing "a `settings` column that can't be decrypted or parsed is treated as empty (#76900)"
    (mt/with-temp [:model/User {user-id :id} {}]
      (corrupt-settings-column! user-id)
      (testing "looked up by user id"
        (is (= {} (user/user-local-settings user-id))))
      (testing "looked up from an already-selected user"
        (is (= {} (user/user-local-settings (t2/select-one [:model/User :settings] :id user-id))))))))

(deftest user-local-settings-unparseable-column-read-write-test
  (testing "user-local Settings still work for a user whose `settings` column can't be decrypted or parsed (#76900)"
    (mt/with-temp [:model/User {user-id :id} {}]
      (corrupt-settings-column! user-id)
      (testing "reads fall back to the Setting's default instead of throwing"
        (request/with-current-user user-id
          (is (nil? (users.settings/last-acknowledged-version)))))
      (testing "writes replace the unusable value instead of throwing"
        (request/with-current-user user-id
          (users.settings/last-acknowledged-version! "v0.99.0")
          (is (= "v0.99.0" (users.settings/last-acknowledged-version))))
        (is (= {:last-acknowledged-version "v0.99.0"}
               (user/user-local-settings user-id)))))))

(deftest user-local-settings-unparseable-column-warns-on-overwrite-test
  (testing "discarding an unreadable `settings` column is logged, because the write destroys it permanently (#76900)"
    (mt/with-temp [:model/User {user-id :id} {}]
      (corrupt-settings-column! user-id)
      (testing "reading user-local settings does not warn -- nothing is destroyed, and this runs on every request"
        (log.capture/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
          (request/with-current-user user-id
            (users.settings/last-acknowledged-version))
          (is (empty? (messages)))))
      (testing "the write that overwrites it warns, naming the user"
        (log.capture/with-log-messages-for-level [messages [metabase.settings.models.setting :warn]]
          (request/with-current-user user-id
            (users.settings/last-acknowledged-version! "v0.99.0")
            (users.settings/dismissed-browse-models-banner! true))
          (let [msgs (mapv :message (messages))]
            (testing "only once, no matter how many Settings are written in the same request"
              (is (= 1 (count msgs))))
            (is (str/includes? (str (first msgs))
                               (str "Discarding unreadable settings for user " user-id)))
            (testing "without leaking the unreadable column contents, which are user data"
              (is (not (str/includes? (str (first msgs)) unparseable-settings-plaintext))))))))))

(deftest internal-user-update-test
  (testing "internal user cannot be updated"
    (let [before (t2/select-one :model/User :id config/internal-mb-user-id)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not able to modify the internal user"
                            (t2/update! :model/User :id config/internal-mb-user-id {:first_name "Changed"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not able to modify the internal user"
                            (t2/update! :model/User :id config/internal-mb-user-id {:is_active true})))
      (is (= before (t2/select-one :model/User :id config/internal-mb-user-id))))))

(deftest schema-checks-type-test
  (is (mr/validate ::users.schema/user.type :api-key))
  (is (mr/validate ::users.schema/user.type "personal"))
  (is (not (mr/validate ::users.schema/user.type :robot))))

(deftest update-check-test
  (mt/with-temp [:model/User {self-id :id}   {}
                 :model/User other           {}
                 :model/User {google-id :id} {:sso_source :google}]
    (let [self   (t2/select-one [:model/User :id :email :sso_source] :id self-id)
          google (t2/select-one [:model/User :id :email :sso_source] :id google-id)]
      (testing "a user changes their own profile columns and nothing else"
        (mt/with-current-user (:id self)
          (is (api/update-check self {:first_name "Changed" :email "changed@example.com" :is_qbnewb false}))
          (doseq [changes [{:is_superuser true} {:login_attributes {"key" "value"}} {:tenant_id 1}
                           {:is_data_analyst true} {:is_active false}]]
            (testing changes
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                    (api/update-check self changes)))))))
      (testing "a user changes nothing of another user"
        (mt/with-current-user (:id self)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                (api/update-check other {:first_name "Changed"})))))
      (testing "a Google user does not change their own email"
        (mt/with-current-user google-id
          (is (api/update-check google {:email (:email google)}))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                (api/update-check google {:email "changed@example.com"})))))
      (testing "a user of any other SSO source, known or not, does not change their own email"
        (mt/with-current-user google-id
          (doseq [sso-source [:ldap :jwt :saml :oidc :slack :scim :some-future-source]
                  :let       [user (assoc google :sso_source sso-source)]]
            (testing sso-source
              (is (api/update-check user {:email (:email user)}))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                    (api/update-check user {:email "changed@example.com"})))))))
      (testing "a user selected without its SSO source does not change their email"
        (mt/with-current-user google-id
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                                (api/update-check (dissoc google :sso_source) {:email "changed@example.com"})))))
      (testing "a superuser changes admin columns of another user"
        (mt/with-current-user (mt/user->id :crowberto)
          (is (api/update-check google {:email "changed@example.com" :is_superuser true :login_attributes {}})))))))

(deftest read-and-write-check-test
  (mt/with-temp [:model/User self  {}
                 :model/User other {}]
    (mt/with-current-user (:id self)
      (is (api/read-check self))
      (is (api/write-check self))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                            (api/read-check other)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                            (api/write-check other))))
    (mt/with-current-user (mt/user->id :crowberto)
      (is (api/read-check other))
      (is (api/write-check other)))))

(deftest create-check-test
  (mt/with-current-user (mt/user->id :rasta)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions to do that."
                          (api/create-check :model/User {:email "user@example.com"}))))
  (mt/with-current-user (mt/user->id :crowberto)
    (is (api/create-check :model/User {:email "user@example.com"}))))

(defn- bulk-write-counts!
  "The number of statements that each bulk write of `n` new Users runs, but their deactivation, whose deletes of
  subscription recipients go one User at a time."
  [n]
  (mt/with-model-cleanup [:model/User]
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
      (let [rows  (vec (for [_ (range n)] {:email (mt/random-email) :first_name "Bulk" :last_name "User"}))
            count (fn [thunk] (t2/with-call-count [call-count] (thunk) (call-count)))
            ids   (atom nil)]
        {:create     (count #(reset! ids (mapv :id (user/create-users! rows))))
         :rename     (count #(user/update-users! (same-change @ids {:first_name "Renamed"})))
         :join       (count #(perms-group-membership/add-users-to-groups! (for [id @ids] {:user id :group group-id})))
         :promote    (count #(user/update-users! (same-change @ids {:is_superuser true})))
         :demote     (count #(user/update-users! (same-change @ids {:is_superuser false})))}))))

(deftest bulk-user-writes-run-fixed-statement-counts-test
  (testing "after a first run that fills the caches"
    (bulk-write-counts! 1)
    (is (= (bulk-write-counts! 2) (bulk-write-counts! 6)))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/User]
    (let [create! (fn [n]
                    (user/create-users! (mapv (fn [i] (cond-> {:email      (str (mt/random-name) "@example.com")
                                                               :first_name "Test"
                                                               :last_name  "User"}
                                                        (odd? i) (assoc :is_superuser true)))
                                              (range n))))
          counted (fn [prepare! changes n]
                    (let [user-ids (mapv :id (create! n))]
                      (prepare! (vec (take-nth 2 user-ids)))
                      (events.tu/statement-count! #(user/update-users! (same-change user-ids changes)))))]
      (testing "creating users and admins"
        (events.tu/statement-count! #(create! 1))
        (is (= (events.tu/statement-count! #(create! 2))
               (events.tu/statement-count! #(create! 6)))))
      (doseq [[description changes] [["renaming users, half of them with the new name already" {:first_name "Renamed"}]
                                     ["deactivating users, half of them inactive already"      {:is_active false}]
                                     ["making users admins, half of them admins already"       {:is_superuser true}]
                                     ["demoting admins, half of them demoted already"          {:is_superuser false}]]]
        (testing description
          (let [prepare! #(user/update-users! (same-change % changes))]
            (counted prepare! changes 1)
            (is (grows-at-most-per-row? (counted prepare! changes 2) (counted prepare! changes 6)))))))))

(deftest update-users-publishes-same-events-at-two-and-six-rows-test
  (mt/with-model-cleanup [:model/User]
    (let [published (fn [n]
                      (let [users (user/create-users! (mapv (fn [i] {:email        (str (random-uuid) "@example.com")
                                                                     :is_superuser (odd? i)})
                                                            (range n)))
                            rows  (vec (map-indexed (fn [i {id :id}]
                                                      (if (odd? i)
                                                        {:id id :is_superuser false}
                                                        {:id id :is_active false :first_name "Renamed"}))
                                                    users))]
                        (events.tu/published-topics! #(user/update-users! rows))))]
      (testing "rows with different changes publish one update event for the call"
        (is (= 1 (count (filter #{:event/user-update} (published 2)))))
        (is (= (published 2) (published 6)))))))

(deftest create-users-publishes-same-events-at-two-and-six-rows-test
  (mt/with-model-cleanup [:model/User]
    (let [published (fn [n]
                      (events.tu/published-topics!
                       #(user/create-users! (mapv (fn [i] {:email        (str (random-uuid) "@example.com")
                                                           :is_superuser (odd? i)})
                                                  (range n)))))]
      (is (= 1 (count (filter #{:event/user-create} (published 2)))))
      (is (= (published 2) (published 6))))))

(deftest update-users-across-partitions-test
  (mt/with-model-cleanup [:model/User]
    (let [users (user/create-users! (vec (for [_ (range 5)] {:email (str (random-uuid) "@example.com")})))
          ids   (mapv :id users)]
      (let [read-sizes (atom [])
            read-users (mt/original-fn #'users.db/users-with-all-columns)]
        (mt/with-partition-size 2
          (mt/with-dynamic-fn-redefs [users.db/users-with-all-columns (fn [user-ids]
                                                                        (swap! read-sizes conj (count user-ids))
                                                                        (read-users user-ids))]
            (let [topics (events.tu/published-topics!
                          #(is (nil? (user/update-users! (vec (for [[i id] (map-indexed vector ids)]
                                                                {:id id :first_name (str "Test User " i)}))))))]
              (testing "five rows in batches of two publish one event"
                (is (= [:event/user-update] topics))))))
        (testing "each of three batches reads its stored rows and rereads them after its write"
          (is (= [2 2 2 2 1 1] @read-sizes))))
      (testing "every row gets its own change"
        (is (= (vec (for [i (range 5)] (str "Test User " i)))
               (mapv #(t2/select-one-fn :first_name :model/User :id %) ids)))))))

(deftest create-users-across-partitions-test
  (mt/with-model-cleanup [:model/User]
    (mt/with-partition-size 2
      (let [emails      (vec (for [_ (range 5)] (str (random-uuid) "@example.com")))
            created     (atom nil)
            check-sizes (atom [])
            read-emails (mt/original-fn #'users.db/user-ids-by-emails)
            topics      (mt/with-dynamic-fn-redefs [users.db/user-ids-by-emails (fn [lower-case-emails]
                                                                                  (swap! check-sizes conj (count lower-case-emails))
                                                                                  (read-emails lower-case-emails))]
                          (events.tu/published-topics!
                           #(reset! created (user/create-users! (mapv (fn [email] {:email email}) emails)))))]
        (testing "each of three batches checks its own emails"
          (is (= [2 2 1] @check-sizes)))
        (testing "rows come back in input order"
          (is (= emails (mapv :email @created))))
        (testing "five rows in batches of two publish one create event and one membership event"
          (is (= [:event/user-create :event/group-membership-create] topics)))
        (testing "every new User joins All Users"
          (is (every? #(contains? (group-ids-of (:id %)) (:id (perms-group/all-users))) @created)))))))

(deftest update-users-refuses-two-rows-for-one-user-test
  (mt/with-model-cleanup [:model/User]
    (let [[{id :id}] (user/create-users! [{:email (str (random-uuid) "@example.com") :first_name "Test"}])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only once"
                            (user/update-users! [{:id id :first_name "One"} {:id id :first_name "Two"}])))
      (is (= "Test" (t2/select-one-fn :first_name :model/User :id id))))))

(deftest users-with-same-email-are-refused-test
  (mt/with-model-cleanup [:model/User]
    (let [email (str (random-uuid) "@example.com")]
      (testing "creating"
        (is (= 400 (:status-code (try (user/create-users! [{:email email} {:email (u/upper-case-en email)}])
                                      nil
                                      (catch clojure.lang.ExceptionInfo e (ex-data e))))))
        (is (not (t2/exists? :model/User :email email))))
      (testing "updating"
        (let [users (user/create-users! [{:email (str (random-uuid) "@example.com")}
                                         {:email (str (random-uuid) "@example.com")}])]
          (is (= 400 (:status-code (try (user/update-users! (for [{id :id} users] {:id id :email email}))
                                        nil
                                        (catch clojure.lang.ExceptionInfo e (ex-data e))))))
          (is (= (set (map :email users))
                 (t2/select-fn-set :email :model/User :id [:in (map :id users)]))))))))

(deftest create-users-counts-every-new-row-against-user-limit-test
  (mt/with-model-cleanup [:model/User]
    (let [stored (t2/count :model/User :is_active true :type "personal")
          limit  (constantly (+ stored 2))
          emails (vec (for [_ (range 3)] (str (random-uuid) "@example.com")))]
      (mt/with-dynamic-fn-redefs [token-check/max-users-allowed       limit
                                  premium-features/max-users-allowed limit]
        (testing "third personal row is over limit, so no row is created"
          (is (thrown-with-msg? Exception #"Adding another user would exceed the maximum"
                                (user/create-users! (mapv #(hash-map :email %) emails))))
          (is (not (t2/exists? :model/User :email [:in emails]))))
        (testing "inactive rows before last personal row do not count"
          (is (= 3 (count (user/create-users! [{:email (first emails) :is_active false}
                                               {:email (second emails) :is_active false}
                                               {:email (nth emails 2)}])))))))))

(deftest users-with-malformed-email-or-unknown-locale-are-refused-test
  (mt/with-temp [:model/User {user-id :id} {:email "stored@localhost" :locale nil}]
    (mt/with-model-cleanup [:model/User]
      (let [status #(:status-code (try (%) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
        (testing "creating"
          (is (= 400 (status #(user/create-users! [{:email "not-an-email"}]))))
          (is (= 400 (status #(user/create-users! [{:email "new-user@example.com" :locale "xx_YY_ZZ"}]))))
          (is (not (t2/exists? :model/User :email [:in ["not-an-email" "new-user@example.com"]]))))
        (testing "updating to new value"
          (is (= 400 (status #(user/update-users! [{:id user-id :email "not-an-email"}]))))
          (is (= 400 (status #(user/update-users! [{:id user-id :locale "xx_YY_ZZ"}]))))
          (is (= "stored@localhost" (t2/select-one-fn :email :model/User :id user-id))))
        (testing "updating with stored email given again"
          (is (nil? (status #(user/update-users! [{:id user-id :email "stored@localhost" :first_name "Test"}]))))
          (is (= "Test" (t2/select-one-fn :first_name :model/User :id user-id))))))))

(deftest user-update-event-holds-only-columns-it-may-carry-test
  (mt/with-temp [:model/User {user-id :id} {}]
    (t2/update! (t2/table-name :model/User) :id user-id {:password "stored-value" :password_salt "stored-value" :reset_token "stored-value"})
    (let [events  (events.tu/published-events! #(user/update-users! [{:id user-id :first_name "Test"}]))
          objects (for [[topic event] events
                        :when         (= :event/user-update topic)
                        change        (:changes event)
                        object        [(:object change) (:previous-object change)]]
                    object)]
      (is (seq objects))
      (is (every? #(empty? (select-keys % [:password :password_salt :reset_token :reset_triggered :settings])) objects)))))

(deftest users-are-not-added-in-worktree-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Users can only be added in the default worktree"
                              (mt/with-temp [:model/User _ {}])))))))

(deftest demoted-admin-loses-worktree-checkout-test
  (when config/ee-available?
    (testing "admin demoted by user update"
      (mt/with-temp [:model/User                   {user-id :id}     {:is_superuser true}
                     :model/RemoteSyncWorktree     {worktree-id :id} {:branch "test-branch"}
                     :model/RemoteSyncWorktreeUser _                 {:user_id user-id :worktree_id worktree-id}]
        (user/update-users! [{:id user-id :is_superuser false}])
        (is (not (t2/exists? :model/RemoteSyncWorktreeUser :user_id user-id)))))
    (testing "admin removed from Administrators group"
      (mt/with-temp [:model/User                   {user-id :id}     {}
                     :model/RemoteSyncWorktree     {worktree-id :id} {:branch "test-branch"}
                     :model/RemoteSyncWorktreeUser _                 {:user_id user-id :worktree_id worktree-id}]
        (perms-group-membership/add-users-to-groups! [{:user user-id :group (perms-group/admin)}])
        (is (true? (t2/select-one-fn :is_superuser :model/User :id user-id)))
        (perms-group-membership/remove-users-from-groups! [user-id] [(perms-group/admin)])
        (is (false? (t2/select-one-fn :is_superuser :model/User :id user-id)))
        (is (not (t2/exists? :model/RemoteSyncWorktreeUser :user_id user-id)))))))

(deftest visible-user-ids-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:email-restrict-recipients}
     (mt/with-temp [:model/User                       {caller-id :id}   {}
                    :model/User                       {sharing-id :id}  {}
                    :model/User                       {other-id :id}    {}
                    :model/User                       {inactive-id :id} {:is_active false}
                    :model/User                       {loner-id :id}    {}
                    :model/PermissionsGroup           {group-id :id}    {}
                    :model/PermissionsGroupMembership _                 {:user_id caller-id, :group_id group-id}
                    :model/PermissionsGroupMembership _                 {:user_id sharing-id, :group_id group-id}
                    :model/PermissionsGroupMembership _                 {:user_id inactive-id, :group_id group-id}]
       (let [ids      #{caller-id sharing-id other-id inactive-id loner-id Integer/MAX_VALUE}
             visible  (fn [user-id visibility]
                        (mt/with-temporary-setting-values [user-visibility visibility]
                          (mt/with-current-user user-id
                            (user/visible-user-ids ids))))]
         (is (= #{caller-id sharing-id other-id loner-id} (visible caller-id :all)))
         (is (= #{caller-id sharing-id} (visible caller-id :group)))
         (is (= #{caller-id} (visible caller-id :none)))
         (testing "a user in no group but All Users sees only themselves, not everyone"
           (is (= #{loner-id} (visible loner-id :group))))
         (testing "the setting doesn't narrow what a superuser sees"
           (is (= #{caller-id sharing-id other-id loner-id} (visible (mt/user->id :crowberto) :none))))
         (testing "no ids match no users"
           (mt/with-current-user caller-id
             (is (= #{} (user/visible-user-ids #{}))))))))))
