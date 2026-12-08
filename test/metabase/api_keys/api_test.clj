(ns metabase.api-keys.api-test
  "Tests for /api/api-key endpoints"
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.api-keys.core :as-alias api-keys]
   [metabase.api-keys.models.api-key :as api-key]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.encryption :as encryption]
   [metabase.util.password :as u.password]
   [metabase.util.secret :as u.secret]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(deftest api-key-creation-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "POST /api/api-key works"
      (let [name (str (random-uuid))
            resp (mt/user-http-request :crowberto :post 200 "api-key"
                                       {:group_id group-id
                                        :name     name})]
        (is (= #{:name :group :unmasked_key :masked_key :id :created_at :updated_at :updated_by :last_used_at
                 :paused_at :paused_by}
               (-> resp keys set)))
        (is (= (select-keys (mt/fetch-user :crowberto) [:id :common_name])
               (:updated_by resp)))
        (is (= {:name "Cool Friends" :id group-id} (:group resp)))
        (is (= name (:name resp)))))))

(deftest api-key-creation-test-2
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "Trying to create another API key with the same name fails"
      (let [key-name (str (random-uuid))]
        ;; works once...
        (is (= #{:unmasked_key :masked_key :group :name :id :created_at :updated_at :updated_by :last_used_at
                 :paused_at :paused_by}
               (set (keys (mt/user-http-request :crowberto :post 200 "api-key"
                                                {:group_id group-id
                                                 :name     key-name})))))
        (is (= {:errors {:name "An API key with this name already exists."}}
               (mt/user-http-request :crowberto :post 400 "api-key"
                                     {:group_id group-id
                                      :name     key-name})))))))

(deftest api-key-creation-test-3
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "API key generation is retried if a prefix collision occurs"
      ;; mock out the `api-key/generate-key` function to generate the same key (with the same prefix) repeatedly
      (let [generated-key  (api-key/generate-key)
            generated-keys (atom [generated-key
                                  generated-key
                                  generated-key
                                  generated-key
                                  (api-key/generate-key)])]
        (mt/with-dynamic-fn-redefs [api-key/generate-key (fn [] (let [next-val (first @generated-keys)]
                                                                  (swap! generated-keys next)
                                                                  next-val))]
          ;; put an API Key in the database with that key.
          (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key generated-key
                                          :name                   "my cool name"
                                          :user_id                (mt/user->id :crowberto)
                                          :creator_id             (mt/user->id :crowberto)
                                          :updated_by_id          (mt/user->id :crowberto)}]
            ;; this will try to generate a new API key
            (mt/user-http-request :crowberto :post 200 "api-key"
                                  {:group_id group-id
                                   :name     (str (random-uuid))})
            ;; we've exhausted the `generated-keys` we mocked
            (is (empty? @generated-keys))))))))

(deftest api-key-creation-test-4
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "We don't retry forever if prefix collision keeps happening"
      (let [generated-key (api-key/generate-key)]
        (mt/with-dynamic-fn-redefs [api-key/generate-key (constantly generated-key)]
          (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key generated-key
                                          :name                   "my cool name"
                                          :user_id                (mt/user->id :crowberto)
                                          :creator_id             (mt/user->id :crowberto)
                                          :updated_by_id          (mt/user->id :crowberto)}]
            (is (= "could not generate key with unique prefix"
                   (:message (mt/user-http-request :crowberto :post 500 "api-key"
                                                   {:group_id group-id
                                                    :name     (str (random-uuid))}))))))))))

(deftest api-key-creation-test-5
  (testing "POST /api/api-key"
    (testing "A group is required"
      (is (= {:errors          {:group_id "value must be an integer greater than zero."}
              :specific-errors {:group_id ["value must be an integer greater than zero., received: nil"]}}
             (mt/user-http-request :crowberto :post 400 "api-key"
                                   {:group_id nil
                                    :name     (str (random-uuid))}))))))

(deftest api-key-creation-test-6
  (testing "POST /api/api-key"
    (testing "The group can be 'All Users'"
      (is (mt/user-http-request :crowberto :post 200 "api-key"
                                {:group_id (:id (perms-group/all-users))
                                 :name     (str (random-uuid))}))
      (is (= "All Users"
             (get-in (mt/user-http-request :crowberto :post 200 "api-key"
                                           {:group_id (:id (perms-group/all-users))
                                            :name (str (random-uuid))})
                     [:group :name]))))))

(deftest api-key-creation-test-7
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "A non-empty name is required"
      (is (= {:errors          {:name "value must be a non-blank string."}
              :specific-errors {:name ["should be at least 1 character, received: \"\"" "non-blank string, received: \"\""]}}
             (mt/user-http-request :crowberto :post 400 "api-key"
                                   {:group_id group-id
                                    :name     ""}))))))

(deftest api-key-creation-test-8
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "A non-blank name is required"
      (is (= {:errors          {:name "value must be a non-blank string."}
              :specific-errors {:name ["non-blank string, received: \"   \""]}}
             (mt/user-http-request :crowberto :post 400 "api-key"
                                   {:group_id group-id
                                    :name     "   "}))))))

(deftest api-count-works
  (mt/with-empty-h2-app-db!
    (is ((fnil zero? -1) (mt/user-http-request :crowberto :get 200 "api-key/count")))
    (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key (api-key/generate-key)
                                    :name                   "my cool name"
                                    :user_id                (mt/user->id :crowberto)
                                    :creator_id             (mt/user->id :crowberto)
                                    :updated_by_id          (mt/user->id :crowberto)}]
      (is (= 1 (mt/user-http-request :crowberto :get 200 "api-key/count")))
      (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key (api-key/generate-key)
                                      :name                   "my cool OTHER name"
                                      :user_id                (mt/user->id :crowberto)
                                      :creator_id             (mt/user->id :crowberto)
                                      :updated_by_id          (mt/user->id :crowberto)}]
        (is (= 2 (mt/user-http-request :crowberto :get 200 "api-key/count"))))
      (testing "API keys with non-default scopes, like SCIM, are excluded"
        (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key (api-key/generate-key)
                                        :name                   "my cool OTHER name"
                                        :user_id                (mt/user->id :crowberto)
                                        :creator_id             (mt/user->id :crowberto)
                                        :updated_by_id          (mt/user->id :crowberto)
                                        :scope                  :scim}]
          (is (= 1 (mt/user-http-request :crowberto :get 200 "api-key/count"))))))))

(deftest api-keys-work-e2e
  (testing "We can create a new API key and then use it for authentication"
    (let [{api-key :unmasked_key
           id      :id} (mt/user-http-request :crowberto :post 200 "api-key"
                                              {:group_id (:id (perms-group/all-users))
                                               :name     (str (random-uuid))})]
      ;; the exact endpoint here doesn't really matter - we just want to make an API call that requires auth
      (is (client/client :get 200 "user/current" {:request-options {:headers {"x-api-key" api-key}}}))
      (is (= "Unauthenticated"
             (client/client :get 401 "user/current" {:request-options {:headers {"x-api-key" "mb_not_an_api_key"}}})))
      (let [user-id (:id (client/client :get 200 "user/current" {:request-options {:headers {"x-api-key" api-key}}}))]
        (is (not (t2/exists? :model/Collection :personal_owner_id user-id))))
      (testing "A deleted API Key can no longer be used"
        (mt/user-http-request :crowberto :delete 204 (format "api-key/%s" id))
        (is (= "Unauthenticated"
               (client/client :get 401 "user/current" {:request-options {:headers {"x-api-key" api-key}}})))))))

(deftest workspace-manager-api-key-test
  (testing "POST /api/api-key with scope workspace-manager makes a key that is listed with its scope"
    (mt/with-empty-h2-app-db!
      (let [{api-key :unmasked_key, id :id, :as resp}
            (mt/user-http-request :crowberto :post 200 "api-key"
                                  {:group_id (:id (perms-group/admin))
                                   :name     "CI workspaces"
                                   :scope    "workspace-manager"})]
        (is (= "workspace-manager" (:scope resp)))
        (is (= :workspace-manager (t2/select-one-fn :scope :model/ApiKey :id id)))
        (is (= [{:name "CI workspaces", :scope "workspace-manager"}]
               (map #(select-keys % [:name :scope]) (mt/user-http-request :crowberto :get 200 "api-key"))))
        (is (= 1 (mt/user-http-request :crowberto :get 200 "api-key/count")))
        (testing "it authenticates, but only on endpoints tagged with its scope"
          (is (=? {:error "scope_not_permitted"}
                  (client/client :get 403 "setting" {:request-options {:headers {"x-api-key" api-key}}})))
          (is (=? {:error "unsupported_scope"}
                  (client/client :get 403 "user/current" {:request-options {:headers {"x-api-key" api-key}}}))))
        (testing "an unscoped admin key reaches an endpoint that has no scope tag"
          (let [{unscoped :unmasked_key} (mt/user-http-request :crowberto :post 200 "api-key"
                                                               {:group_id (:id (perms-group/admin))
                                                                :name     "full admin"})]
            (is (client/client :get 200 "user/current" {:request-options {:headers {"x-api-key" unscoped}}}))))))))

(defn- pre-scope-build-user-id
  "The user id a build from before the `workspace-manager` scope authenticates the raw key `raw-key` as, or nil. This
  copies that build's lookup: master before #86791 (`metabase.server.middleware.session/current-user-info-for-api-key`
  and `metabase.server.db/api-key-user-info`), the same on release-x.61.x to release-x.63.x. It checks that the key
  starts with `mb_`, finds the key of an active user by the key's first 7 characters, and checks the key against the
  stored bcrypt hash with an empty salt. It never reads `scope`. v1.50.0 does the same without the `mb_` check."
  [raw-key]
  (when (str/starts-with? raw-key "mb_")
    (when-let [{stored :key, user-id :user_id}
               (t2/query-one {:select    [:k.key :k.user_id]
                              :from      [[(t2/table-name :model/ApiKey) :k]]
                              :left-join [[(t2/table-name :model/User) :user] [:= :k.user_id :user.id]]
                              :where     [:and
                                          [:= :user.is_active true]
                                          [:= :k.key_prefix (subs raw-key 0 7)]]
                              :limit     [:inline 1]})]
      (when (u.password/verify-password raw-key "" (encryption/maybe-decrypt stored))
        user-id))))

(deftest workspace-manager-api-key-is-refused-by-a-build-without-scopes-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [create!  (fn [body]
                     (mt/user-http-request :crowberto :post 200 "api-key"
                                           (merge {:group_id (:id (perms-group/admin))} body)))
          as-key   (fn [k] {:request-options {:headers {"x-api-key" k}}})
          scoped   (create! {:name "CI workspaces, old build", :scope "workspace-manager"})
          unscoped (create! {:name "full admin, old build"})]
      (testing "a build without scopes authenticates an unscoped key"
        (is (= (:user_id (t2/select-one :model/ApiKey :id (:id unscoped)))
               (pre-scope-build-user-id (:unmasked_key unscoped)))))
      (testing "a build without scopes does not authenticate a workspace-manager key"
        (is (nil? (pre-scope-build-user-id (:unmasked_key scoped)))))
      (testing "this build authenticates the workspace-manager key, and keeps it to its scope"
        (is (=? {:error "scope_not_permitted"}
                (client/client :get 403 "setting" (as-key (:unmasked_key scoped))))))
      (testing "the key list shows the workspace-manager key"
        (is (contains? (set (map :id (mt/user-http-request :crowberto :get 200 "api-key"))) (:id scoped))))
      (testing "a regenerated workspace-manager key keeps the form a build without scopes refuses"
        (let [{regenerated :unmasked_key} (mt/user-http-request :crowberto :put 200
                                                                (format "api-key/%s/regenerate" (:id scoped)))]
          (is (nil? (pre-scope-build-user-id regenerated)))
          (is (=? {:error "scope_not_permitted"}
                  (client/client :get 403 "setting" (as-key regenerated))))
          (testing "and the old key no longer authenticates"
            (is (= "Unauthenticated"
                   (client/client :get 401 "setting" (as-key (:unmasked_key scoped)))))))))))

(deftest api-keys-with-an-unknown-scope-fail-closed-test
  (testing "a key whose scope the REST API does not know fails closed, even with a user (product SCIM keys have none)"
    (let [unhashed (api-key/generate-key)]
      (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key unhashed
                                      :name                   "SCIM key with a user"
                                      :user_id                (mt/user->id :crowberto)
                                      :creator_id             (mt/user->id :crowberto)
                                      :updated_by_id          (mt/user->id :crowberto)
                                      :scope                  :scim}]
        (is (= "Unauthenticated"
               (client/client :get 401 "user/current"
                              {:request-options {:headers {"x-api-key" (u.secret/expose unhashed)}}})))))))

(deftest api-keys-can-be-updated
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}
                 :model/PermissionsGroup {group-id-2 :id} {:name "Uncool Friends"}]
    ;; create the API Key
    (let [{id :id :as create-resp}
          (mt/user-http-request :crowberto
                                :post 200 "api-key"
                                {:group_id group-id-1
                                 :name     (str (random-uuid))})
          _                (assert (t2/exists? :model/ApiKey :id id))
          _                (is (= "Cool Friends" (-> create-resp :group :name)))
          api-user-id      (t2/select-one-fn :user_id :model/ApiKey :id id)
          member-of-group? (fn [group-id]
                             (t2/exists? :model/PermissionsGroupMembership
                                         :user_id api-user-id
                                         :group_id group-id))]
      (is (member-of-group? group-id-1))
      (is (not (member-of-group? group-id-2)))
      (testing "You can change the group of an API key"
        (is (=? {:group {:id group-id-2, :name "Uncool Friends"}}
                (mt/user-http-request :crowberto :put 200 (format "api-key/%s" id) {:group_id group-id-2})))
        (is (= "Uncool Friends"
               (t2/select-one-fn :name :model/PermissionsGroup :id group-id-2)))
        (is (not (member-of-group? group-id-1)))
        (is (member-of-group? group-id-2))))))

(deftest api-keys-can-be-updated-2
  (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}]
    (testing "You can change the name of an API key"
      (let [name-1      (str "My First Name" (random-uuid))
            name-2      (str "My Second Name" (random-uuid))
            {id :id}    (mt/user-http-request :crowberto
                                              :post 200 "api-key"
                                              {:group_id group-id-1
                                               :name     name-1})
            api-user-id (-> (t2/select-one :model/ApiKey :id id) (t2/hydrate :user) :user :id)]
        (testing "before the change..."
          (is (= name-1 (:common_name (t2/select-one :model/User :id api-user-id)))))
        (testing "after the change..."
          (mt/user-http-request :crowberto :put 200 (str "api-key/" id)
                                {:name name-2})
          (is (= name-2 (:common_name (t2/select-one :model/User :id api-user-id)))))
        (testing "the shape of the response is correct"
          (is (= #{:created_at :updated_at :updated_by :id :group :name :masked_key :last_used_at :paused_at :paused_by}
                 (set (keys (mt/user-http-request :crowberto :put 200 (str "api-key/" id)
                                                  {:name name-1}))))))))))

(deftest api-key-can-be-moved-to-all-users-group-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (let [all-users-id (:id (perms-group/all-users))
          new-name     (str "Renamed " (random-uuid))
          {id :id}     (mt/user-http-request :crowberto :post 200 "api-key"
                                             {:group_id group-id
                                              :name     (str (random-uuid))})
          api-user-id  (t2/select-one-fn :user_id :model/ApiKey :id id)]
      (testing "You can move an API key to All Users and rename it in the same request"
        (is (=? {:group {:id all-users-id} :name new-name}
                (mt/user-http-request :crowberto :put 200 (str "api-key/" id)
                                      {:group_id all-users-id :name new-name})))
        (is (= #{all-users-id}
               (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id api-user-id)))))))

(deftest api-keys-can-be-updated-3
  (testing "A nonexistent API Key can't be updated"
    (mt/user-http-request :crowberto :put 404 (format "api-key/%s/regenerate" (+ 13371337 (rand-int 100))))))

(deftest api-keys-can-be-regenerated
  (testing "You can regenerate an API key"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
      (let [{id :id old-key :unmasked_key, :as response}
            (mt/user-http-request :crowberto
                                  :post 200 "api-key"
                                  {:group_id group-id
                                   :name (str (random-uuid))})

            _ (is (=? {:id pos-int?}
                      response))
            _ (is (client/client :get 200 "user/current" {:request-options {:headers {"x-api-key" old-key}}}))

            {new-key :unmasked_key, :as response}
            (mt/user-http-request :crowberto
                                  :put 200 (format "api-key/%s/regenerate" id))]
        (is (= #{:id :unmasked_key :masked_key :prefix}
               (cond-> response
                 (map? response) (-> keys set))))
        (is (= "Unauthenticated"
               (client/client :get 401 "user/current" {:request-options {:headers {"x-api-key" old-key}}})))
        (is (=? {}
                (client/client :get 200 "user/current" {:request-options {:headers {"x-api-key" new-key}}})))))))

(deftest api-keys-can-be-regenerated-2
  (testing "A nonexistent API Key can't be regenerated"
    (mt/user-http-request :crowberto
                          :put 404 (format "api-key/%s/regenerate" (+ 13371337 (rand-int 100))))))

(deftest api-keys-can-be-listed
  (mt/with-empty-h2-app-db!
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
      (is (= [] (mt/user-http-request :crowberto :get 200 "api-key")))
      (mt/user-http-request :crowberto
                            :post 200 "api-key"
                            {:group_id group-id
                             :name     "My First API Key"})
      (is (= [{:name       "My First API Key"
               :group      {:name "Cool Friends"
                            :id   group-id}
               :updated_by (select-keys (mt/fetch-user :crowberto) [:common_name :id])}]
             (map #(select-keys % [:name :group :updated_by])
                  (mt/user-http-request :crowberto :get 200 "api-key"))))
      (mt/user-http-request :crowberto
                            :post 200 "api-key"
                            {:group_id (:id (perms-group/all-users))
                             :name     "My Second API Key"})
      (is (= [{:name  "My First API Key"
               :group {:name "Cool Friends"
                       :id   group-id}}
              {:name  "My Second API Key"
               :group {:name "All Users"
                       :id   (:id (perms-group/all-users))}}]
             (map #(select-keys % [:name :group])
                  (mt/user-http-request :crowberto :get 200 "api-key"))))
      (testing "API keys with non-default scopes, like SCIM, are excluded"
        (mt/with-temp [:model/ApiKey _ {::api-keys/unhashed-key (api-key/generate-key)
                                        :name                   "SCIM API key"
                                        :user_id                (mt/user->id :crowberto)
                                        :creator_id             (mt/user->id :crowberto)
                                        :updated_by_id          (mt/user->id :crowberto)
                                        :scope                  :scim}]
          (is (= 2 (count (mt/user-http-request :crowberto :get 200 "api-key")))))))))

(deftest api-keys-can-be-deleted
  (mt/with-empty-h2-app-db!
    (is (= [] (mt/user-http-request :crowberto :get 200 "api-key")))
    (let [{id :id} (mt/user-http-request :crowberto
                                         :post 200 "api-key"
                                         {:group_id (:id (perms-group/all-users))
                                          :name     "My First API Key"})]
      (assert (pos-int? id))
      (is (= 1 (count (mt/user-http-request :crowberto :get 200 "api-key"))))
      (is (= 1 (mt/user-http-request :crowberto :get 200 "api-key/count")))
      (mt/user-http-request :crowberto :delete 204 (format "api-key/%s" id))
      (is (zero? (count (mt/user-http-request :crowberto :get 200 "api-key"))))
      (is (zero? (mt/user-http-request :crowberto :get 200 "api-key/count")))
      (testing "Deleting a nonexistent API Key returns a 404"
        (mt/user-http-request :crowberto :delete 404 (format "api-key/%s" id))))))

(deftest api-key-operations-are-audit-logged
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}]
        ;; create the API key
        (let [{id :id} (mt/user-http-request :crowberto
                                             :post 200 "api-key"
                                             {:group_id group-id-1
                                              :name     "My API Key"})]
          (testing "Creation was audit logged"
            (is (=? {:details  {:name    "My API Key"
                                :group   {:name "Cool Friends"}
                                :user_id (t2/select-one-fn :user_id :model/ApiKey :id id)}
                     :model    "ApiKey"
                     :model_id id
                     :user_id  (mt/user->id :crowberto)}
                    (mt/latest-audit-log-entry :api-key-create id)))
            (is (= #{:name :group :key_prefix :user_id :paused_at :paused_by_id}
                   (-> (mt/latest-audit-log-entry :api-key-create id) :details keys set)))))))))

(deftest workspace-manager-api-key-creation-audit-logs-its-scope-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (let [{id :id} (mt/user-http-request :crowberto :post 200 "api-key"
                                           {:group_id (:id (perms-group/admin))
                                            :name     "CI workspaces"
                                            :scope    "workspace-manager"})]
        (is (=? {:details {:name "CI workspaces", :scope "workspace-manager"}}
                (mt/latest-audit-log-entry :api-key-create id)))))))

(deftest api-key-operations-are-audit-logged-2
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}
                     :model/PermissionsGroup {group-id-2 :id} {:name "Less Cool Friends"}]
        ;; create the API key
        (let [{id :id} (mt/user-http-request :crowberto
                                             :post 200 "api-key"
                                             {:group_id group-id-1
                                              :name     "My API Key"})
              url      (fn [url] (format url id))]
          (testing "Update is audit logged"
            (is (=? {:id pos-int?}
                    (mt/user-http-request :crowberto
                                          :put 200 (url "api-key/%s")
                                          {:group_id group-id-2
                                           :name     "A New Name"})))
            (is (=? {:details  {:previous {:name  "My API Key"
                                           :group {:name "Cool Friends"}}
                                :new      {:name  "A New Name"
                                           :group {:name "Less Cool Friends"}}}
                     :model    "ApiKey"
                     :model_id id
                     :user_id  (mt/user->id :crowberto)}
                    (mt/latest-audit-log-entry :api-key-update id)))))))))

(deftest api-key-operations-are-audit-logged-3
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}]
        ;; create the API key
        (let [{id           :id
               unmasked-key :unmasked_key} (mt/user-http-request :crowberto
                                                                 :post 200 "api-key"
                                                                 {:group_id group-id-1
                                                                  :name     "My API Key"})
              old-prefix                   (api-key/prefix unmasked-key)
              url                          (fn [url] (format url id))]
          (testing "Regeneration is audit logged"
            (let [{unmasked-key :unmasked_key} (mt/user-http-request :crowberto :put 200 (url "api-key/%s/regenerate"))
                  _                            (assert (string? unmasked-key))
                  new-prefix                   (api-key/prefix unmasked-key)]
              (is (=? {:details  {:previous {:key_prefix old-prefix}
                                  :new      {:key_prefix new-prefix}}
                       :model    "ApiKey"
                       :model_id id
                       :user_id  (mt/user->id :crowberto)}
                      (mt/latest-audit-log-entry :api-key-regenerate id))))))))))

(deftest api-key-operations-are-audit-logged-4
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/PermissionsGroup {group-id-1 :id} {:name "Cool Friends"}]
        ;; create the API key
        (let [{id :id} (mt/user-http-request :crowberto
                                             :post 200 "api-key"
                                             {:group_id group-id-1
                                              :name     "My API Key"})
              url      (fn [url] (format url id))]
          (testing "Deletion is audit logged"
            (is (nil? (mt/user-http-request :crowberto
                                            :delete 204 (url "api-key/%s"))))
            (is (=? {:details  {:name  "My API Key"
                                :group {:name "Cool Friends"}}
                     :model    "ApiKey"
                     :model_id id
                     :user_id  (mt/user->id :crowberto)}
                    (mt/latest-audit-log-entry :api-key-delete id)))))))))

(deftest do-not-mark-user-inactive-when-deleting-api-key-for-normal-user-test
  (mt/with-temp [:model/ApiKey {api-key-id :id} {::api-keys/unhashed-key "mb_1234567890"
                                                 :name                   (mt/random-name)
                                                 :user_id                (mt/user->id :crowberto)
                                                 :creator_id             (mt/user->id :crowberto)
                                                 :updated_by_id          (mt/user->id :crowberto)}]
    (is (nil? (mt/user-http-request :crowberto :delete 204 (format "api-key/%d" api-key-id))))
    (is (true? (t2/select-one-fn :is_active :model/User :id (mt/user->id :crowberto))))))

(deftest api-key-endpoints-are-admin-only-test
  (testing "every /api/api-key endpoint rejects non-admins with a 403"
    (doseq [[method path body] [[:get    "api-key"               nil]
                                [:get    "api-key/count"         nil]
                                [:post   "api-key"               {:group_id 1 :name "x"}]
                                [:put    "api-key/1"             {:name "x"}]
                                [:put    "api-key/1/regenerate"  nil]
                                [:put    "api-key/1/pause"       nil]
                                [:put    "api-key/1/resume"      nil]
                                [:post   "api-key/pause-all"     nil]
                                [:delete "api-key/1"             nil]]]
      (testing (format "%s /%s" method path)
        (is (= "You don't have permissions to do that."
               (if body
                 (mt/user-http-request :rasta method 403 path body)
                 (mt/user-http-request :rasta method 403 path))))))))

(deftest api-key-attributes-revisions-test
  (testing "content created via an API key attributes the revision to the API key's backing user"
    (mt/with-model-cleanup [:model/ApiKey :model/Dashboard :model/User]
      (let [{k :unmasked_key, api-key-id :id} (mt/user-http-request :crowberto :post 200 "api-key"
                                                                    {:group_id (:id (perms-group/admin))
                                                                     :name     (str (random-uuid))})
            api-user-id (t2/select-one-fn :user_id :model/ApiKey :id api-key-id)
            dashboard   (client/client :post 200 "dashboard"
                                       {:request-options {:headers {"x-api-key" k}}}
                                       {:name "API key dashboard"})]
        (is (= api-user-id
               (t2/select-one-fn :user_id :model/Revision :model "Dashboard" :model_id (:id dashboard))))))))

(defn- request-with-key
  [k status]
  (select-keys (client/client-full-response :get status "user/current" {:request-options {:headers {"x-api-key" k}}})
               [:status :body]))

(defn- create-key!
  [group-id]
  (mt/user-http-request :crowberto :post 200 "api-key" {:group_id group-id, :name (str (random-uuid))}))

(defn- deleted-key-response!
  []
  (let [{id :id k :unmasked_key} (create-key! (:id (perms-group/all-users)))]
    (mt/user-http-request :crowberto :delete 204 (format "api-key/%s" id))
    (request-with-key k 401)))

(deftest pause-and-resume-an-api-key-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
      (let [{id :id k :unmasked_key} (create-key! group-id)
            crowberto                (select-keys (mt/fetch-user :crowberto) [:id :common_name])]
        (is (= 200 (:status (request-with-key k 200))))
        (testing "pausing an active key returns it with when and by whom"
          (is (=? {:id        id
                   :group     {:id group-id :name "Cool Friends"}
                   :paused_at some?
                   :paused_by crowberto}
                  (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id)))))
        (testing "a request with a paused key is answered as one with a deleted key"
          (is (= (deleted-key-response!) (request-with-key k 401))))
        (testing "resuming it clears both values"
          (is (=? {:id        id
                   :paused_at nil
                   :paused_by nil}
                  (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id)))))
        (testing "the same secret authenticates again, with the same group"
          (let [{:keys [status body]} (request-with-key k 200)]
            (is (= 200 status))
            (is (contains? (set (:group_ids body)) group-id))))))))

(deftest pause-and-resume-are-idempotent-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/ApiKey :model/User]
      (let [{id :id} (create-key! (:id (perms-group/all-users)))
            {other-admin-key :unmasked_key} (create-key! (:id (perms-group/admin)))
            pause!   #(mt/user-http-request % :put 200 (format "api-key/%s/pause" id))
            resume!  #(mt/user-http-request % :put 200 (format "api-key/%s/resume" id))
            entries  (fn [topic] (t2/count :model/AuditLog :topic (name topic) :model_id id))]
        (testing "resuming an active key succeeds and records nothing"
          (is (=? {:paused_at nil :paused_by nil} (resume! :crowberto)))
          (is (zero? (entries :api-key-resume))))
        (let [first-pause (pause! :crowberto)]
          (testing "pausing a paused key succeeds and keeps the original instant and person"
            (is (= (select-keys first-pause [:paused_at :paused_by])
                   (select-keys (client/client :put 200 (format "api-key/%s/pause" id)
                                               {:request-options {:headers {"x-api-key" other-admin-key}}})
                                [:paused_at :paused_by])))
            (is (= 1 (entries :api-key-pause)))))
        (resume! :crowberto)
        (resume! :crowberto)
        (is (= 1 (entries :api-key-resume)))
        (testing "neither is recorded as an update"
          (is (zero? (entries :api-key-update))))))))

(deftest pause-and-resume-are-audit-logged-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/ApiKey :model/User]
      (let [{id :id} (create-key! (:id (perms-group/all-users)))]
        (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id))
        (is (=? {:topic    :api-key-pause
                 :model    "ApiKey"
                 :model_id id
                 :user_id  (mt/user->id :crowberto)}
                (mt/latest-audit-log-entry :api-key-pause id)))
        (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id))
        (is (=? {:topic    :api-key-resume
                 :model    "ApiKey"
                 :model_id id
                 :user_id  (mt/user->id :crowberto)}
                (mt/latest-audit-log-entry :api-key-resume id)))))))

(deftest a-key-can-pause-itself-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{id :id k :unmasked_key} (create-key! (:id (perms-group/admin)))
          key-user                 (-> (request-with-key k 200) :body :id)]
      (is (=? {:paused_by {:id key-user}}
              (client/client :put 200 (format "api-key/%s/pause" id) {:request-options {:headers {"x-api-key" k}}})))
      (is (= (deleted-key-response!) (request-with-key k 401))))))

(deftest regenerating-a-paused-key-leaves-it-paused-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{id :id} (create-key! (:id (perms-group/all-users)))
          _        (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id))
          {new-key :unmasked_key} (mt/user-http-request :crowberto :put 200 (format "api-key/%s/regenerate" id))]
      (is (= (deleted-key-response!) (request-with-key new-key 401)))
      (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id))
      (is (= 200 (:status (request-with-key new-key 200)))))))

(deftest a-paused-key-can-be-renamed-moved-and-deleted-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
      (let [{id :id k :unmasked_key} (create-key! (:id (perms-group/all-users)))
            new-name                 (str (random-uuid))]
        (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id))
        (is (=? {:name      new-name
                 :group     {:id group-id}
                 :paused_at some?}
                (mt/user-http-request :crowberto :put 200 (format "api-key/%s" id)
                                      {:name new-name :group_id group-id})))
        (testing "the key's user stays active while the key is paused: the key authenticates once resumed"
          (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id))
          (is (= 200 (:status (request-with-key k 200)))))
        (mt/user-http-request :crowberto :delete 204 (format "api-key/%s" id))
        (is (not-any? #(= id (:id %)) (mt/user-http-request :crowberto :get 200 "api-key")))
        (is (= (deleted-key-response!) (request-with-key k 401)))))))

(deftest pause-and-resume-return-404-for-an-unknown-key-and-the-scim-key-test
  (mt/with-temp [:model/ApiKey {scim-id :id} {::api-keys/unhashed-key (api-key/generate-key)
                                              :name                   "SCIM API key"
                                              :creator_id             (mt/user->id :crowberto)
                                              :updated_by_id          (mt/user->id :crowberto)
                                              :scope                  :scim}]
    (doseq [action ["pause" "resume"]
            id     [scim-id Integer/MAX_VALUE]]
      (testing (format "%s %s" action id)
        (is (= "Not found." (mt/user-http-request :crowberto :put 404 (format "api-key/%s/%s" id action))))))))

(deftest list-includes-when-and-by-whom-a-key-was-paused-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{paused-id :id} (create-key! (:id (perms-group/all-users)))
          {active-id :id} (create-key! (:id (perms-group/all-users)))
          _               (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" paused-id))
          id->key         (into {} (map (juxt :id identity)) (mt/user-http-request :crowberto :get 200 "api-key"))]
      (is (=? {:paused_at some?
               :paused_by (select-keys (mt/fetch-user :crowberto) [:id :common_name])}
              (id->key paused-id)))
      (is (=? {:paused_at nil :paused_by nil} (id->key active-id))))))

(deftest update-rejects-a-paused-field-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{id :id} (create-key! (:id (perms-group/all-users)))]
      (doseq [body [{:paused_at "2026-01-01T00:00:00Z"}
                    {:paused true}
                    {:paused_by {:id (mt/user->id :crowberto)}}
                    {:paused_by_id (mt/user->id :crowberto)}]]
        (testing (pr-str body)
          (is (=? {:errors {(first (keys body)) "Set only by the pause and resume endpoints."}}
                  (mt/user-http-request :crowberto :put 400 (format "api-key/%s" id) body)))))
      (is (=? {:paused_at nil} (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id)))))))

(deftest pause-all-pauses-every-active-managed-key-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-empty-h2-app-db!
      (let [{unscoped-id :id unscoped :unmasked_key} (create-key! (:id (perms-group/all-users)))
            {wm-id :id wm :unmasked_key}             (mt/user-http-request :crowberto :post 200 "api-key"
                                                                           {:group_id (:id (perms-group/admin))
                                                                            :name     (str (random-uuid))
                                                                            :scope    "workspace-manager"})
            {paused-id :id}                          (create-key! (:id (perms-group/all-users)))
            {other-admin-key :unmasked_key}          (create-key! (:id (perms-group/admin)))
            first-pause                              (mt/user-http-request :crowberto :put 200
                                                                           (format "api-key/%s/pause" paused-id))
            entries                                  (fn [id]
                                                       (t2/count :model/AuditLog :topic "api-key-pause" :model_id id))]
        (testing "the call returns the number of keys that were active"
          (is (= {:paused 3}
                 (client/client :post 200 "api-key/pause-all"
                                {:request-options {:headers {"x-api-key" other-admin-key}}}))))
        (testing "a request with any of their secrets fails as a deleted key's would"
          (doseq [k [unscoped wm other-admin-key]]
            (is (= (deleted-key-response!) (request-with-key k 401)))))
        (testing "both an unscoped and a workspace-manager key are paused"
          (is (every? :paused_at (filter (comp #{unscoped-id wm-id} :id)
                                         (mt/user-http-request :crowberto :get 200 "api-key")))))
        (testing "the key that was already paused keeps its original instant and person"
          (is (= (select-keys first-pause [:paused_at :paused_by])
                 (select-keys (m/find-first #(= paused-id (:id %)) (mt/user-http-request :crowberto :get 200 "api-key"))
                              [:paused_at :paused_by]))))
        (testing "one audit entry per key paused, none for the key already paused"
          (is (= 1 (entries unscoped-id)))
          (is (= 1 (entries wm-id)))
          (is (= 1 (entries paused-id))))
        (testing "a key created afterwards authenticates"
          (is (= 200 (:status (request-with-key (:unmasked_key (create-key! (:id (perms-group/all-users)))) 200)))))))))

(deftest pause-all-with-no-active-key-returns-zero-test
  (mt/with-empty-h2-app-db!
    (is (= {:paused 0} (mt/user-http-request :crowberto :post 200 "api-key/pause-all")))
    (let [{id :id} (create-key! (:id (perms-group/all-users)))]
      (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id))
      (is (= {:paused 0} (mt/user-http-request :crowberto :post 200 "api-key/pause-all"))))))

(deftest pause-and-resume-update-updated-at-and-updated-by-test
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{id :id :as created}         (create-key! (:id (perms-group/all-users)))
          {admin-key :unmasked_key}    (create-key! (:id (perms-group/admin)))
          admin-key-user               (-> (request-with-key admin-key 200) :body (select-keys [:id :common_name]))
          crowberto                    (select-keys (mt/fetch-user :crowberto) [:id :common_name])
          as-admin-key                 {:request-options {:headers {"x-api-key" admin-key}}}
          after?                       (fn [a b] (pos? (compare a b)))
          paused                       (client/client :put 200 (format "api-key/%s/pause" id) as-admin-key)]
      (testing "a pause updates the key, by the user who paused it"
        (is (= admin-key-user (:updated_by paused)))
        (is (after? (:updated_at paused) (:updated_at created))))
      (testing "a no-op pause changes neither"
        (is (= (select-keys paused [:updated_at :updated_by])
               (select-keys (mt/user-http-request :crowberto :put 200 (format "api-key/%s/pause" id))
                            [:updated_at :updated_by]))))
      (let [resumed (mt/user-http-request :crowberto :put 200 (format "api-key/%s/resume" id))]
        (testing "a resume updates the key, by the user who resumed it"
          (is (= crowberto (:updated_by resumed)))
          (is (after? (:updated_at resumed) (:updated_at paused))))
        (testing "a no-op resume changes neither"
          (is (= (select-keys resumed [:updated_at :updated_by])
                 (select-keys (client/client :put 200 (format "api-key/%s/resume" id) as-admin-key)
                              [:updated_at :updated_by]))))))))

(deftest pause-all-updates-updated-by-test
  (mt/with-empty-h2-app-db!
    (let [{id :id}                  (create-key! (:id (perms-group/all-users)))
          {admin-key :unmasked_key} (create-key! (:id (perms-group/admin)))
          admin-key-user            (-> (request-with-key admin-key 200) :body (select-keys [:id :common_name]))]
      (client/client :post 200 "api-key/pause-all" {:request-options {:headers {"x-api-key" admin-key}}})
      (is (= admin-key-user
             (:updated_by (m/find-first #(= id (:id %)) (mt/user-http-request :crowberto :get 200 "api-key"))))))))
