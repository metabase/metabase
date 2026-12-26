(ns metabase-enterprise.permission-debug.stand-in-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [metabase-enterprise.scim.v2.api-test :as scim.test]
   [metabase-enterprise.sso.test-setup :as sso.test-setup]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.collections.models.collection :as collection]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.session.core :as session]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(use-fixtures :once (fn [thunk]
                      (mt/with-premium-features #{:advanced-permissions :sandboxes :tenants :audit-app}
                        (thunk))))

(defn- admin-session-key
  "Insert a login session of the admin and return its key."
  []
  (let [session-key (session/generate-session-key)]
    (t2/insert! :model/Session {:id         (session/generate-session-id)
                                :key_hashed (session/hash-session-key session-key)
                                :user_id    (mt/user->id :crowberto)})
    session-key))

(defn- start-group-preview!
  "Start a preview of the group `group-id` with `attributes` from the admin session `session-key`, expecting `status`,
  and return the response."
  ([session-key group-id attributes]
   (start-group-preview! session-key group-id attributes 200))
  ([session-key group-id attributes status]
   (client/client session-key :post status "ee/permission_debug/preview/session"
                  (cond-> {:group_id group-id}
                    attributes (assoc :attributes attributes)))))

(defn- as-preview
  "Call `endpoint` with the preview `token` and no other credential, expecting `status`."
  [token method status endpoint & args]
  (apply client/client method status endpoint {:request-options {:headers {"x-metabase-preview-token" token}}} args))

(defn- stand-in-of
  "The stand-in user of the preview `id`."
  [preview-id]
  (t2/select-one [:model/User :id :type :is_active :tenant_id :email]
                 :id (t2/select-one-fn :user_id :model/PermissionPreviewSession :id preview-id)))

(defn- venues-count-query
  "An MBQL query that counts the venues, of the category `category-id` when given."
  [category-id]
  {:database (mt/id)
   :type     :query
   :query    (cond-> {:source-table (mt/id :venues)
                      :aggregation  [[:count]]}
               category-id (assoc :filter [:= [:field (mt/id :venues :category_id) nil] category-id]))})

(defn- preview-venue-count
  "The number of venues the preview `token` sees."
  [token]
  (ffirst (mt/rows (as-preview token :post 202 "dataset" (venues-count-query nil)))))

(defn- category-venue-count
  "The number of venues of the category `category-id`, as an admin counts them."
  [category-id]
  (ffirst (mt/rows (mt/user-http-request :crowberto :post 202 "dataset" (venues-count-query category-id)))))

(defn- grant-venues! [group]
  (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
  (data-perms/set-table-permission! group (mt/id :venues) :perms/create-queries :query-builder))

(deftest group-preview-sees-what-the-group-grants-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/PermissionsGroup {granted-id :id :as granted} {}
                     :model/PermissionsGroup {other-id :id} {}
                     :model/Collection {readable-id :id :as readable} {}
                     :model/Collection {hidden-id :id} {}]
        (grant-venues! granted)
        (perms/grant-collection-read-permissions! granted readable)
        (let [session-key (admin-session-key)
              token       (:token (start-group-preview! session-key granted-id nil))
              other-token (:token (start-group-preview! session-key other-id nil))]
          (testing "the group's data permission lets the preview run the query"
            (is (= 100 (preview-venue-count token))))
          (testing "the group's collection permission lets the preview read that collection, and no other"
            (is (= readable-id (:id (as-preview token :get 200 (str "collection/" readable-id)))))
            (as-preview token :get 403 (str "collection/" hidden-id)))
          (testing "a group that grants nothing sees nothing the first group grants"
            (as-preview other-token :post 403 "dataset" (venues-count-query nil))
            (as-preview other-token :get 403 (str "collection/" readable-id))))))))

(deftest each-preview-keeps-its-picked-values-test
  (mt/with-no-data-perms-for-all-users!
    (mt/with-temp [:model/PermissionsGroup {group-id :id :as group} {}
                   :model/Sandbox _ {:group_id             group-id
                                     :table_id             (mt/id :venues)
                                     :card_id              nil
                                     :attribute_remappings {"category" [:dimension
                                                                        [:field (mt/id :venues :category_id) nil]]}}]
      (grant-venues! group)
      (let [session-key   (admin-session-key)
            first-preview (start-group-preview! session-key group-id {"category" "2"})]
        (testing "the picked value reaches the group's row and column security"
          (is (= (category-venue-count 2) (preview-venue-count (:token first-preview)))))
        (testing "with a second preview of the group open with another value"
          (is (not= (category-venue-count 2) (category-venue-count 3)))
          (let [second-preview (start-group-preview! session-key group-id {"category" "3"})]
            (testing "each preview sees the rows of its own value"
              (is (= (category-venue-count 2) (preview-venue-count (:token first-preview))))
              (is (= (category-venue-count 3) (preview-venue-count (:token second-preview)))))
            (testing "explaining a question reads each preview's own value"
              (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-count-query nil)}]
                (doseq [[preview value] [[first-preview "2"] [second-preview "3"]]]
                  (is (=? {:segment ["sandboxed"]
                           :reasons {:tables [{:sandboxes [{:filters [{:attribute "category" :value value}]}]}]}}
                          (mt/user-http-request :crowberto :get 200 "ee/permission_debug"
                                                :user_id (:user_id preview)
                                                :preview_id (:id preview)
                                                :model_id card-id
                                                :action_type "card/query"))))))))
        (testing "a start without values picks none, so its query is refused"
          (let [preview (start-group-preview! session-key group-id nil)]
            (is (=? {:error #".*requires user attribute.*"}
                    (as-preview (:token preview) :post 400 "dataset" (venues-count-query nil))))))))))

;; Explain access takes the preview's id from the request, so the server must check it: the admin must have started that
;; preview, and it must run as the user being explained. Otherwise the explanation would use another preview's values.
(deftest explain-takes-only-the-admins-own-preview-of-the-user-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/PermissionsGroup {other-group-id :id} {}
                 :model/User {other-admin-id :id} {:is_superuser true}]
    (let [session-key   (admin-session-key)
          preview       (start-group-preview! session-key group-id {"category" "2"})
          other-preview (start-group-preview! session-key other-group-id {"category" "3"})
          explain       (fn [admin status user-id preview-id]
                          (mt/user-http-request admin :get status "ee/permission_debug"
                                                :user_id user-id
                                                :preview_id preview-id
                                                :model_id "root"
                                                :action_type "collection/read"))]
      (testing "another admin's preview is a 404"
        (explain other-admin-id 404 (:user_id preview) (:id preview)))
      (testing "a preview of another group is a 404"
        (explain :crowberto 404 (:user_id preview) (:id other-preview)))
      (testing "an ended preview is a 404"
        (mt/user-http-request :crowberto :delete 204 (str "ee/permission_debug/preview/session/" (:id preview)))
        (explain :crowberto 404 (:user_id preview) (:id preview))))))

(deftest one-stand-in-per-group-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/PermissionsGroup {other-group-id :id} {}]
    (let [session-key  (admin-session-key)
          first-start  (start-group-preview! session-key group-id nil)
          second-start (start-group-preview! session-key group-id nil)
          other-start  (start-group-preview! session-key other-group-id nil)
          stand-in     (stand-in-of (:id first-start))]
      (testing "the start returns the stand-in as the person the preview runs as"
        (is (= (:id stand-in) (:user_id first-start))))
      (testing "a group's first preview creates its stand-in, an inactive user of its own type"
        (is (= {:type :permission-preview, :is_active false, :tenant_id nil}
               (select-keys stand-in [:type :is_active :tenant_id]))))
      (testing "a later preview of the group reuses it, and another group has its own"
        (is (= (:id stand-in) (:id (stand-in-of (:id second-start)))))
        (is (not= (:id stand-in) (:id (stand-in-of (:id other-start))))))
      (testing "it is in the group and All Users only"
        (is (= #{group-id (:id (perms/all-users-group))}
               (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id (:id stand-in)))))
      (testing "the preview runs as it, and it is no admin"
        (is (=? {:id (:id stand-in), :is_superuser false}
                (as-preview (:token first-start) :get 200 "user/current")))))))

(deftest stand-in-stays-out-of-lists-and-counts-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
    (let [stand-in-id (:id (stand-in-of (:id (start-group-preview! (admin-session-key) group-id nil))))]
      (testing "user lists don't show it, even with deactivated users"
        (is (not (contains? (set (map :id (:data (mt/user-http-request :crowberto :get 200 "user" :status "all"))))
                            stand-in-id))))
      (testing "the group's member count doesn't count it"
        (is (= 0 (->> (mt/user-http-request :crowberto :get 200 "permissions/group")
                      (some #(when (= group-id (:id %)) %))
                      :member_count)))))))

(deftest group-manager-cannot-add-a-stand-in-to-another-group-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/PermissionsGroup {previewed-id :id} {}
                   :model/PermissionsGroup {other-id :id :as other} {}
                   :model/PermissionsGroupMembership _ {:group_id         previewed-id
                                                        :user_id          (mt/user->id :rasta)
                                                        :is_group_manager true}
                   :model/PermissionsGroupMembership _ {:group_id         other-id
                                                        :user_id          (mt/user->id :rasta)
                                                        :is_group_manager true}
                   :model/User {ordinary-id :id} {}
                   :model/Collection {other-only-id :id :as other-only} {}]
      (perms/grant-collection-read-permissions! other other-only)
      (let [{:keys [token] stand-in-id :user_id} (start-group-preview! (admin-session-key) previewed-id nil)
            member-of-other?                     (fn [user-id]
                                                   (t2/exists? :model/PermissionsGroupMembership
                                                               :group_id other-id :user_id user-id))]
        (testing "the group manager adds an ordinary user to the other group"
          (mt/user-http-request :rasta :post 200 "permissions/membership" {:group_id other-id :user_id ordinary-id})
          (is (member-of-other? ordinary-id)))
        (testing "the group manager can't add the stand-in to the other group"
          (mt/user-http-request :rasta :post "permissions/membership" {:group_id other-id :user_id stand-in-id})
          (is (not (member-of-other? stand-in-id))))
        (testing "so the preview still can't read what only the other group reads"
          (as-preview token :get 403 (str "collection/" other-only-id)))))))

(deftest scim-group-push-keeps-the-stand-in-test
  (scim.test/with-scim-setup!
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/User {member-id :id} {}
                   :model/PermissionsGroupMembership _ {:group_id group-id :user_id member-id}]
      (let [group-entity-id  (t2/select-one-fn :entity_id :model/PermissionsGroup :id group-id)
            member-entity-id (t2/select-one-fn :entity_id :model/User :id member-id)
            stand-in-id      (:id (stand-in-of (:id (start-group-preview! (admin-session-key) group-id nil))))
            stand-in-entity  (t2/select-one-fn :entity_id :model/User :id stand-in-id)
            scim-client      (fn [method status & args]
                               (apply client/client method status (str "ee/scim/v2/Groups/" group-entity-id)
                                      {:request-options {:headers {"authorization"
                                                                   (str "Bearer " scim.test/*scim-api-key*)}}}
                                      args))]
        (testing "the identity provider sees the group's real member, and not its stand-in"
          (let [listed (set (map :value (:members (scim-client :get 200))))]
            (is (contains? listed member-entity-id))
            (is (not (contains? listed stand-in-entity)))))
        (testing "a push of the members the identity provider knows leaves the stand-in in the group"
          (scim-client :put 200 {:schemas     ["urn:ietf:params:scim:schemas:core:2.0:Group"]
                                 :id          group-entity-id
                                 :displayName (t2/select-one-fn :name :model/PermissionsGroup :id group-id)
                                 :members     [{:value member-entity-id}]})
          (is (= #{member-id stand-in-id}
                 (t2/select-fn-set :user_id :model/PermissionsGroupMembership :group_id group-id))))))))

(deftest clearing-a-group-keeps-the-stand-in-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/User {member-id :id} {}
                 :model/PermissionsGroupMembership _ {:group_id group-id :user_id member-id}]
    (let [stand-in-id (:id (stand-in-of (:id (start-group-preview! (admin-session-key) group-id nil))))]
      (mt/user-http-request :crowberto :put 204 (format "permissions/membership/%d/clear" group-id))
      (testing "clearing a group's members removes its real member and leaves its stand-in"
        (is (= #{stand-in-id}
               (t2/select-fn-set :user_id :model/PermissionsGroupMembership :group_id group-id)))))))

(deftest stand-in-has-no-personal-collection-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
    (let [{:keys [id token]} (start-group-preview! (admin-session-key) group-id nil)
          stand-in-id        (:id (stand-in-of id))]
      (testing "neither creating it nor a request as it, which checks its collection permissions, makes one"
        (as-preview token :get 200 "collection/root/items")
        (is (nil? (collection/user->personal-collection stand-in-id)))
        (is (not (t2/exists? :model/Collection :personal_owner_id stand-in-id)))))))

(defn- account
  "What a sign-in can change of the user with `user-id`: the user row, its groups, sign-in identities and sessions."
  [user-id]
  {:user            (t2/select-one [:model/User :email :first_name :last_name :type :is_active :is_superuser :tenant_id
                                    :sso_source :login_attributes :jwt_attributes :last_login]
                                   :id user-id)
   :group-ids       (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id)
   :auth-identities (t2/count :model/AuthIdentity :user_id user-id)
   :sessions        (t2/count :model/Session :user_id user-id)})

(defn- jwt-for
  "A JWT for `email` that gives another name and an attribute."
  [email]
  (jwt/sign {:email email :first_name "Renamed" :last_name "by SSO" :region "south"}
            sso.test-setup/default-jwt-secret))

(defn- jwt-sign-in
  "Sign in over JWT SSO with `email`, expecting `status`."
  [status email]
  (binding [client/*url-prefix* ""]
    (client/client-real-response :get status "/auth/sso" {:request-options {:redirect-strategy :none}}
                                 :return_to "/"
                                 :jwt (jwt-for email))))

(deftest stand-in-cannot-sign-in-through-sso-test
  (sso.test-setup/with-jwt-default-setup!
    (mt/with-additional-premium-features #{:advanced-permissions}
      (mt/with-temporary-setting-values [jwt-user-provisioning-enabled? true]
        (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
          (let [stand-in (stand-in-of (:id (start-group-preview! (admin-session-key) group-id {"region" "north"})))
                before   (account (:id stand-in))]
            (testing "a JWT with the stand-in's email is refused, with user provisioning on"
              (is (= "Your account is disabled. Please contact your administrator."
                     (:body (jwt-sign-in 401 (:email stand-in))))))
            (testing "nothing about the stand-in changes"
              (is (= before (account (:id stand-in)))))
            (testing "the refused login returns no user for a provider's later steps to change"
              (is (not (contains? (auth-identity/login! :provider/jwt {:token (jwt-for (:email stand-in))})
                                  :user))))))))))

(defn- audit-rows-but-starts
  "The number of Activity log rows, not counting the one that each preview's start records."
  []
  (t2/count :model/AuditLog {:where [:not= :topic "permission-preview-start"]}))

(deftest group-preview-start-writes-one-activity-log-row-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
    (let [session-key (admin-session-key)
          rows-before (audit-rows-but-starts)]
      ;; the first start creates the stand-in and sets its groups, and the second one reuses it
      (start-group-preview! session-key group-id {"category" "2"})
      (start-group-preview! session-key group-id {"category" "3"})
      (testing "nothing but the start rows is recorded"
        (is (= rows-before (audit-rows-but-starts))))
      (testing "each start row names the admin and the group"
        (is (= [{:user_id (mt/user->id :crowberto), :model "PermissionsGroup"}
                {:user_id (mt/user->id :crowberto), :model "PermissionsGroup"}]
               (map #(select-keys % [:user_id :model])
                    (t2/select :model/AuditLog :topic :permission-preview-start :model_id group-id))))))))

(deftest group-preview-refusals-test
  (let [session-key (admin-session-key)
        refusal     (fn [body]
                      (client/client session-key :post 400 "ee/permission_debug/preview/session" body))]
    (testing "the Administrators group is refused: its stand-in would become an admin"
      (is (= "Admins can't be previewed: they see everything."
             (refusal {:group_id (:id (perms/admin-group))})))
      (is (not (t2/exists? :model/User :type :permission-preview :is_superuser true))))
    (testing "All tenant users and any other tenant group are refused: a tenant is previewed through its users"
      (is (= "Preview a tenant through one of its users."
             (refusal {:group_id (:id (perms/all-external-users-group))})))
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {:is_tenant_group true}]
        (is (= "Preview a tenant through one of its users."
               (refusal {:group_id group-id})))))
    (testing "a group that doesn't exist is a 404"
      (start-group-preview! session-key Integer/MAX_VALUE nil 404))
    (testing "a body needs exactly one target"
      (is (= "Give either a user or a group to preview." (refusal {})))
      (is (= "Give either a user or a group to preview." (refusal {:group_id 1 :user_id 1}))))
    (testing "attribute values go with a group only"
      (is (= "Attribute values can only be picked for a group."
             (refusal {:user_id (mt/user->id :rasta) :attributes {"a" "b"}}))))
    (testing "a tenant's attributes (keys starting with @) can't be picked"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
        (start-group-preview! session-key group-id {"@tenant.slug" "x"} 400)))
    (testing "a stand-in can't be previewed as a user, so no one previews it without picking values"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
        (let [stand-in-id (:id (stand-in-of (:id (start-group-preview! session-key group-id nil))))]
          (is (= "Only people can be previewed, not API keys or the stand-in users of group previews."
                 (refusal {:user_id stand-in-id}))))))))
