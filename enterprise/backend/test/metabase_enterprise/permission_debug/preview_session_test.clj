(ns metabase-enterprise.permission-debug.preview-session-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.permissions.core :as perms]
   [metabase.session.core :as session]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions}
                        (thunk))))

(def ^:private start-endpoint "ee/permission_debug/preview/session")

(defn- insert-admin-session!
  "Insert a login session of the admin and return its key."
  []
  (session.tu/insert-session! (mt/user->id :crowberto)))

(defn- start-preview!
  "Start a preview as the user `user-id` from the admin session `admin-session-key`, and return the response."
  [admin-session-key user-id]
  (client/client admin-session-key :post 200 start-endpoint {:user_id user-id}))

(defn- refused-start
  "The `:error-code` and `:message` of the 400 that refuses a preview of the user `user-id`."
  [admin-session-key user-id]
  (select-keys (client/client admin-session-key :post 400 start-endpoint {:user_id user-id})
               [:error-code :message]))

(def ^:private not-previewable-message
  "Only active users who aren't admins can be previewed.")

(deftest start-preview-test
  (let [admin-session-key                    (insert-admin-session!)
        session-count-before                 (t2/count :model/Session)
        {:keys [id token expires_at] :as response} (start-preview! admin-session-key (mt/user->id :rasta))]
    (testing "the response carries only the preview's id, its token and its expiry"
      (is (= #{:id :token :expires_at} (set (keys response))))
      (is (pos-int? id))
      (is (re-matches #"mbpv_[0-9a-f-]{36}" token)))
    (testing "the preview is stored by the token's hash, with the person, the admin and the admin's session"
      (let [row (t2/select-one :model/PermissionPreviewSession :id id)]
        (is (= {:user_id          (mt/user->id :rasta)
                :admin_user_id    (mt/user->id :crowberto)
                :token_hash       (session/hash-session-key token)
                :admin_session_id (t2/select-one-fn :id :model/Session
                                                    :key_hashed (session/hash-session-key admin-session-key))}
               (select-keys row [:user_id :admin_user_id :token_hash :admin_session_id])))))
    (testing "it lasts 10 minutes"
      (is (<= 9 (t/time-between (t/offset-date-time) (t/offset-date-time expires_at) :minutes) 10)))
    (testing "no core_session row is written"
      (is (= session-count-before (t2/count :model/Session))))))

(deftest tenant-user-start-test
  (mt/with-premium-features #{:advanced-permissions :tenants}
    (mt/with-temporary-setting-values [use-tenants true]
      (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Preview tenant" :slug "preview-tenant"}
                     :model/User   {user-id :id}   {:tenant_id tenant-id}]
        (testing "a guard: a tenant user who can sign in can be previewed"
          (is (pos-int? (:id (start-preview! (insert-admin-session!) user-id)))))))))

(deftest start-preview-refusals-test
  (let [admin-session-key (insert-admin-session!)]
    (testing "a non-admin can't start a preview"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 start-endpoint {:user_id (mt/user->id :lucky)}))))
    (testing "an admin can't be previewed"
      (is (= {:error-code "preview-target-admin"
              :message    "Admins can't be previewed: they see everything."}
             (refused-start admin-session-key (mt/user->id :crowberto)))))
    (testing "a deactivated user can't be previewed"
      (mt/with-temp [:model/User {user-id :id} {:is_active false}]
        (is (= {:error-code "preview-target-deactivated"
                :message    not-previewable-message}
               (refused-start admin-session-key user-id)))))
    (testing "a user who isn't a person can't be previewed"
      (is (= {:error-code "preview-target-not-a-person"
              :message    not-previewable-message}
             (refused-start admin-session-key (t2/select-one-pk :model/User :type :internal)))))
    (testing "a user that doesn't exist is a 404"
      (client/client admin-session-key :post 404 start-endpoint {:user_id Integer/MAX_VALUE}))))

(deftest tenant-user-who-cant-sign-in-refusals-test
  (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Preview tenant" :slug "preview-tenant"}
                 :model/User   {user-id :id}   {:tenant_id tenant-id}]
    (let [admin-session-key (insert-admin-session!)
          refusal           {:error-code "preview-target-tenant-unavailable"
                             :message    not-previewable-message}]
      (testing "a tenant user can't be previewed while the instance doesn't have the tenants feature"
        (is (= refusal (refused-start admin-session-key user-id))))
      (mt/with-premium-features #{:advanced-permissions :tenants}
        (mt/with-temporary-setting-values [use-tenants true]
          (testing "a tenant user of a deactivated tenant can't be previewed, even when they are still active themself"
            (t2/update! :model/Tenant :id tenant-id {:is_active false})
            (t2/update! :model/User :id user-id {:is_active true})
            (is (= refusal (refused-start admin-session-key user-id)))))
        (testing "a tenant user can't be previewed while the instance doesn't use tenants"
          (mt/with-temporary-setting-values [use-tenants false]
            (t2/update! :model/Tenant :id tenant-id {:is_active true})
            (t2/update! :model/User :id user-id {:is_active true})
            (is (= refusal (refused-start admin-session-key user-id)))))))))

(deftest start-preview-needs-a-browser-session-test
  (testing "an API key of an admin can't start a preview"
    (let [{api-key :unmasked_key} (mt/user-http-request :crowberto :post 200 "api-key"
                                                        {:group_id (:id (perms/admin-group))
                                                         :name     (str (random-uuid))})]
      (is (= "preview-requires-browser-session"
             (:error-code (client/client :post 403 start-endpoint
                                         {:request-options {:headers {"x-api-key" api-key}}}
                                         {:user_id (mt/user->id :rasta)}))))))
  (testing "a full-app embedding session of an admin can't start a preview"
    (let [anti-csrf-token (apply str (repeat 32 "a"))
          session-key     (session.tu/insert-session! (mt/user->id :crowberto) {:anti_csrf_token anti-csrf-token})]
      (is (= "preview-requires-browser-session"
             (:error-code (client/client :post 403 start-endpoint
                                         {:request-options {:headers {"cookie"                     (str "metabase.EMBEDDED_SESSION=" session-key)
                                                                      "x-metabase-anti-csrf-token" anti-csrf-token}}}
                                         {:user_id (mt/user->id :rasta)})))))))

(deftest start-preview-needs-advanced-permissions-test
  (mt/with-premium-features #{}
    (testing "starting a preview without the advanced permissions feature is refused"
      (client/client (insert-admin-session!) :post 402 start-endpoint {:user_id (mt/user->id :rasta)}))))

(deftest end-preview-test
  (let [admin-session-key (insert-admin-session!)
        {:keys [id]}      (start-preview! admin-session-key (mt/user->id :rasta))
        end-endpoint      (str start-endpoint "/" id)]
    (testing "a non-admin can't end a preview"
      (mt/user-http-request :rasta :delete 403 end-endpoint)
      (is (t2/exists? :model/PermissionPreviewSession :id id)))
    (testing "another admin can't end it: the preview is a 404 to them"
      (mt/with-temp [:model/User {other-admin-id :id} {:is_superuser true}]
        (client/client (session.tu/insert-session! other-admin-id) :delete 404 end-endpoint)
        (is (t2/exists? :model/PermissionPreviewSession :id id))))
    (testing "the admin ends it"
      (client/client admin-session-key :delete 204 end-endpoint)
      (is (not (t2/exists? :model/PermissionPreviewSession :id id))))
    (testing "a preview that is gone is a 404"
      (client/client admin-session-key :delete 404 end-endpoint))))

(deftest token-is-not-a-session-key-test
  (let [{:keys [token]} (start-preview! (insert-admin-session!) (mt/user->id :rasta))]
    (testing "the token sent as a session key doesn't authenticate"
      (is (= "Unauthenticated"
             (client/client token :get 401 "user/current"))))))
