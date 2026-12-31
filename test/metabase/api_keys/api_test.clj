(ns metabase.api-keys.api-test
  "Tests for /api/api-key endpoints"
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-keys.core :as-alias api-keys]
   [metabase.api-keys.models.api-key :as api-key]
   [metabase.notification.core :as notification]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.encryption :as encryption]
   [metabase.util.password :as u.password]
   [metabase.util.secret :as u.secret]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(defn- do-with-api-key-emails! [f]
  (mt/with-fake-inbox
    ;; Let the requests commit so their after-commit callbacks run.
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/User creator {:is_superuser true :last_login [:now]}
                     :model/User admin   {:is_superuser true :last_login [:now]}]
        (mt/with-model-cleanup [:model/ApiKey :model/User]
          (f creator admin))))))

(deftest api-key-email-test
  (mt/with-temporary-setting-values [site-name "Birdhouse" site-url "https://birds.example.com"]
    (do-with-api-key-emails!
     (fn [creator admin]
       (mt/with-temp [:model/User             pending  {:is_superuser true}
                      :model/User             inactive {:is_superuser true :is_active false :last_login [:now]}
                      :model/PermissionsGroup group    {:name "Birdwatchers"}]
         (let [result (mt/user-http-request creator :post 200 "api-key"
                                            {:request-options {:headers {"x-forwarded-for" "192.0.2.1"}}}
                                            {:name "Finch <test>" :group_id (:id group)})
               body   (get-in @mt/inbox [(:email admin) 0 :body 0 :content] "")]
           (doseq [user [creator admin]]
             (is (= ["[Birdhouse] API key created"] (map :subject (@mt/inbox (:email user))))))
           (is (empty? (select-keys @mt/inbox [(:email pending) (:email inactive)])))
           (doseq [detail ["Finch &lt;test&gt;" "Birdwatchers" (:email creator) "192.0.2.1" "UTC"
                           "https://birds.example.com/admin/settings/authentication/api-keys"]]
             (is (str/includes? body detail)))
           (is (not (str/includes? body (api-key/prefix (:unmasked_key result)))))))))))

(deftest api-key-regeneration-email-test
  (do-with-api-key-emails!
   (fn [creator admin]
     (let [params {:name (mt/random-name) :group_id (:id (perms-group/all-users))}
           path   (str "api-key/" (:id (mt/user-http-request creator :post 200 "api-key" params)))]
       (mt/reset-inbox!)
       (testing "Failures and edits do not send email"
         (mt/user-http-request creator :post 400 "api-key" params)
         (mt/user-http-request creator :put 200 path {:name "Wren" :group_id (:id (perms-group/admin))})
         (is (empty? @mt/inbox)))
       (testing "Regeneration identifies the acting admin and the current group. Deletion sends nothing."
         (mt/user-http-request admin :put 200 (str path "/regenerate"))
         (mt/user-http-request admin :delete 204 path)
         (let [emails (@mt/inbox (:email creator))]
           (is (=? [{:subject #".* API key regenerated"}] emails))
           (doseq [detail ["Wren" "Administrators" (:email admin)]]
             (is (str/includes? (get-in emails [0 :body 0 :content] "") detail)))))))))

(deftest api-key-email-rollback-test
  (do-with-api-key-emails!
   (fn [creator _]
     (t2/with-transaction [_conn nil {:rollback-only true}]
       (mt/user-http-request creator :post 200 "api-key" {:name (mt/random-name) :group_id (:id (perms-group/admin))}))
     (is (empty? @mt/inbox)))))

(deftest api-key-email-automation-test
  (do-with-api-key-emails!
   (fn [creator admin]
     (let [params {:name "Automation" :group_id (:id (perms-group/admin))}
           queued (atom nil)
           fail!  (fn [message]
                    (reset! queued message)
                    (throw (ex-info "Queue unavailable" {})))
           result (mt/with-dynamic-fn-redefs [notification/send-notification! fail!]
                    (mt/with-log-level [metabase.app-db.connection :fatal]
                      (mt/user-http-request creator :post 200 "api-key" params)))]
       (testing "A queue failure leaves a working key and no key material in the notification"
         (is (some? @queued))
         (is (not (str/includes? (pr-str @queued) (api-key/prefix (:unmasked_key result)))))
         (client/client :post 200 "api-key" {:request-options {:headers {"x-api-key" (:unmasked_key result)}}}
                        {:name "Finch" :group_id (:id (perms-group/all-users))}))
       (testing "The email names the source key and goes only to people"
         (is (str/includes? (get-in @mt/inbox [(:email admin) 0 :body 0 :content] "") "Automation"))
         (is (not-any? #(str/ends-with? % "@api-key.invalid") (keys @mt/inbox))))))))

(deftest api-key-creation-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Cool Friends"}]
    (testing "POST /api/api-key works"
      (let [name (str (random-uuid))
            resp (mt/user-http-request :crowberto :post 200 "api-key"
                                       {:group_id group-id
                                        :name     name})]
        (is (= #{:name :group :unmasked_key :masked_key :id :created_at :updated_at :updated_by :last_used_at}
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
        (is (= #{:unmasked_key :masked_key :group :name :id :created_at :updated_at :updated_by :last_used_at}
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
          (is (= #{:created_at :updated_at :updated_by :id :group :name :masked_key :last_used_at}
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
    (is (= "Not found."
           (mt/user-http-request :crowberto :put 404 "api-key/13371337" {:name "Renamed API Key"})))))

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
            (is (= #{:name :group :key_prefix :user_id}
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
