(ns metabase.session.models.permission-preview-session-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.session.core :as session]
   [metabase.session.models.permission-preview-session :as preview-session]
   [metabase.session.models.session :as models.session]
   [metabase.session.settings :as session.settings]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions}
                        (thunk))))

(defn- start-as-admin!
  "Start a preview as `user-id` from a new login session of the admin `admin-id`, and return it."
  [admin-id user-id]
  (session.tu/start-preview! (session.tu/insert-session! admin-id) admin-id user-id))

(defn- start-as-crowberto!
  "Start a preview as `user-id` from a new login session of the admin crowberto, and return it."
  [user-id]
  (start-as-admin! (mt/user->id :crowberto) user-id))

(defn- expires-at [preview-id]
  (t2/select-one-fn :expires_at :model/PermissionPreviewSession :id preview-id))

(defn- set-expiry-in-minutes! [preview-id minutes]
  (t2/update! :model/PermissionPreviewSession :id preview-id
              {:expires_at (t/plus (t/offset-date-time) (t/minutes minutes))}))

(defn- thrown-status
  "The `:status-code` of the exception that `thunk` throws."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:status-code (ex-data e)))))

;;; A preview needs the advanced permissions feature, which only a build with the enterprise code has: the tests that
;;; find a live preview run there only.

(deftest preview-user-info-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (let [admin-session-key (session.tu/insert-session! (mt/user->id :crowberto))
            {:keys [token]}   (session.tu/start-preview! admin-session-key (mt/user->id :crowberto) (mt/user->id :rasta))]
        (is (= {:metabase-user-id     (mt/user->id :rasta)
                :is-superuser?        false
                :is-data-analyst?     false
                :is-group-manager?    false
                :user-locale          nil
                :previewing-admin-id  (mt/user->id :crowberto)
                :embedding/auth-method "preview"}
               (session/preview-user-info token)))))))

(deftest preview-user-info-never-renews-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (let [{:keys [id token]} (start-as-crowberto! (mt/user->id :rasta))]
        (testing "a preview lasts 10 minutes"
          (is (<= 9 (t/time-between (t/offset-date-time) (t/offset-date-time (expires-at id)) :minutes) 10)))
        (testing "a lookup near the end doesn't extend it"
          (set-expiry-in-minutes! id 1)
          (let [expires-before (expires-at id)]
            (is (some? (session/preview-user-info token)))
            (is (= expires-before (expires-at id)))))
        (testing "a lookup after the end finds nothing"
          (set-expiry-in-minutes! id -1)
          (is (nil? (session/preview-user-info token))))))))

(deftest ended-admin-session-voids-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (let [admin-session-key (session.tu/insert-session! (mt/user->id :crowberto))
            {:keys [token]}   (session.tu/start-preview! admin-session-key (mt/user->id :crowberto) (mt/user->id :rasta))]
        (is (some? (session/preview-user-info token)))
        (models.session/end-session-for-key! (session/hash-session-key admin-session-key) "logout" :self)
        (is (nil? (session/preview-user-info token)))))))

(deftest required-multi-factor-voids-a-password-only-admins-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (mt/with-temp [:model/User         {admin-id :id}    {:is_superuser true}
                     :model/AuthIdentity {identity-id :id} {:user_id     admin-id
                                                            :provider    "password"
                                                            :credentials {:password_hash "hash", :password_salt "salt"}}]
        (let [admin-session-key (session.tu/insert-session! admin-id)
              key-hash          (session/hash-session-key admin-session-key)
              _                 (t2/update! :core_session {:key_hashed key-hash} {:auth_identity_id identity-id})
              {:keys [token]}   (session.tu/start-preview! admin-session-key admin-id (mt/user->id :rasta))]
          (mt/with-dynamic-fn-redefs [session.settings/mfa-required? (constantly true)]
            (testing "the admin signed in with only a password"
              (is (nil? (session/preview-user-info token))))
            (testing "the admin passed a second factor"
              (t2/update! :core_session {:key_hashed key-hash} {:mfa_auth_identity_id identity-id})
              (is (some? (session/preview-user-info token))))))))))

(deftest demoted-admin-voids-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (testing "once the admin's flag is off, the token finds nothing, though the admin's session is still live"
        (mt/with-temp [:model/User {admin-id :id} {:is_superuser true}]
          (let [{:keys [token]} (start-as-admin! admin-id (mt/user->id :rasta))]
            (is (some? (session/preview-user-info token)))
            (t2/update! :model/User :id admin-id {:is_superuser false})
            (is (nil? (session/preview-user-info token)))))))))

(deftest lost-advanced-permissions-voids-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (let [{:keys [token]} (start-as-crowberto! (mt/user->id :rasta))]
        (is (some? (session/preview-user-info token)))
        (mt/with-premium-features #{}
          (is (nil? (session/preview-user-info token))))))))

(deftest changed-person-voids-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (testing "a person who is deactivated"
        (mt/with-temp [:model/User {user-id :id} {}]
          (let [{:keys [token]} (start-as-crowberto! user-id)]
            (t2/update! :model/User :id user-id {:is_active false})
            (is (nil? (session/preview-user-info token))))))
      (testing "a person who becomes an admin"
        (mt/with-temp [:model/User {user-id :id} {}]
          (let [{:keys [token]} (start-as-crowberto! user-id)]
            (t2/update! :model/User :id user-id {:is_superuser true})
            (is (nil? (session/preview-user-info token)))))))))

(deftest tenant-user-who-stops-being-able-to-sign-in-voids-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (mt/with-premium-features #{:advanced-permissions :tenants}
        (mt/with-temporary-setting-values [use-tenants true]
          (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Preview tenant" :slug "preview-tenant"}
                         :model/User   {user-id :id}   {:tenant_id tenant-id}]
            (let [{:keys [token]} (start-as-crowberto! user-id)]
              (testing "a tenant user who can sign in is previewed as themself"
                (is (= user-id (:metabase-user-id (session/preview-user-info token)))))
              (testing "once the tenant is deactivated, the token finds nothing, even for a user still active themself"
                (t2/update! :model/Tenant :id tenant-id {:is_active false})
                (t2/update! :model/User :id user-id {:is_active true})
                (is (nil? (session/preview-user-info token))))
              (testing "once the instance loses the tenants feature, the token finds nothing"
                (t2/update! :model/Tenant :id tenant-id {:is_active true})
                (is (some? (session/preview-user-info token)))
                (mt/with-premium-features #{:advanced-permissions}
                  (is (nil? (session/preview-user-info token))))))))))))

(deftest group-manager-person-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (when config/ee-available?
      (testing "a person who manages a group is a group manager in the preview"
        (mt/with-temp [:model/User                       {user-id :id}  {}
                       :model/PermissionsGroup           {group-id :id} {}
                       :model/PermissionsGroupMembership _              {:user_id          user-id
                                                                         :group_id         group-id
                                                                         :is_group_manager true}]
          (let [{:keys [token]} (start-as-crowberto! user-id)]
            (is (true? (:is-group-manager? (session/preview-user-info token))))))))))

(deftest end-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (let [{:keys [id token]} (start-as-crowberto! (mt/user->id :rasta))]
      (testing "the admin who started it ends it, and the token finds nothing afterwards"
        (is (= 1 (session/end-preview! id (mt/user->id :crowberto))))
        (is (not (t2/exists? :model/PermissionPreviewSession :id id)))
        (is (nil? (session/preview-user-info token)))))))

(deftest start-needs-a-live-admin-session-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (testing "a session that has ended can't start a preview"
      (let [admin-session-key (session.tu/insert-session! (mt/user->id :crowberto))]
        (models.session/end-session-for-key! (session/hash-session-key admin-session-key) "logout" :self)
        (is (= 404 (thrown-status #(session.tu/start-preview! admin-session-key
                                                              (mt/user->id :crowberto)
                                                              (mt/user->id :rasta)))))))))

(deftest deleting-a-row-it-belongs-to-deletes-the-preview-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (testing "deleting the person"
      (mt/with-temp [:model/User {user-id :id} {}]
        (let [{:keys [id]} (start-as-crowberto! user-id)]
          (t2/delete! :model/User :id user-id)
          (is (not (t2/exists? :model/PermissionPreviewSession :id id))))))
    (testing "deleting the admin"
      (mt/with-temp [:model/User {admin-id :id} {:is_superuser true}]
        (let [{:keys [id]} (start-as-admin! admin-id (mt/user->id :rasta))]
          (t2/delete! :model/User :id admin-id)
          (is (not (t2/exists? :model/PermissionPreviewSession :id id))))))
    (testing "deleting the admin's session"
      (let [admin-session-key (session.tu/insert-session! (mt/user->id :crowberto))
            {:keys [id]}      (session.tu/start-preview! admin-session-key (mt/user->id :crowberto) (mt/user->id :rasta))]
        (t2/delete! :model/Session :key_hashed (session/hash-session-key admin-session-key))
        (is (not (t2/exists? :model/PermissionPreviewSession :id id)))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/Session :model/PermissionPreviewSession]
    (let [admin-session-key (session.tu/insert-session! (mt/user->id :crowberto))
          admin-session-id (t2/select-one-fn :id :model/Session :key_hashed (session/hash-session-key admin-session-key))
          rows             (fn [n]
                             (vec (repeatedly n (fn []
                                                  {:user_id          (mt/user->id :rasta)
                                                   :token_hash       (str (random-uuid))
                                                   :admin_user_id    (mt/user->id :crowberto)
                                                   :admin_session_id admin-session-id
                                                   :expires_at       (t/plus (t/offset-date-time) (t/minutes 10))}))))
          create-count     (fn [n] (events.tu/statement-count! #(preview-session/create-permission-preview-sessions! (rows n))))
          delete-count     (fn [n]
                             (let [ids (mapv :id (preview-session/create-permission-preview-sessions! (rows n)))]
                               (events.tu/statement-count! #(preview-session/delete-permission-preview-sessions! ids))))]
      (testing "creating"
        (create-count 1)
        (is (= (create-count 2) (create-count 6))))
      (testing "deleting"
        (delete-count 1)
        (is (= (delete-count 2) (delete-count 6)))))))
