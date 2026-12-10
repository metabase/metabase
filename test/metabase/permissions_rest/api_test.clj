(ns metabase.permissions-rest.api-test
  "Tests for `/api/permissions` endpoints."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.permissions-rest.api :as api.permissions]
   [metabase.permissions-rest.api-test-util :as perm-test-util]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

;; there are some issues where it doesn't look like the hydrate function for `member_count` is being added (?)
(comment api.permissions/keep-me)

;; make sure test users are created first, otherwise we're possibly going to have some WEIRD results
(use-fixtures :once (fixtures/initialize :test-users))

;; GET /permissions/group
;; Should *not* include inactive users in the counts.
(defn- fetch-groups
  ([]
   (fetch-groups {}))
  ([& query-params]
   (set (apply mt/user-http-request
               :crowberto :get 200 "permissions/group" query-params))))

(deftest fetch-groups-test
  (testing "GET /api/permissions/group"
    (letfn [(check-default-groups-returned [id->group]
              (testing "All Users Group should be returned"
                (is (malli= [:map
                             [:id           [:= (:id (perms-group/all-users))]]
                             [:name         [:= "All Users"]]
                             [:member_count ms/PositiveInt]]
                            (get id->group (:id (perms-group/all-users))))))
              (testing "Administrators Group should be returned"
                (is (malli= [:map
                             [:id           [:= (:id (perms-group/admin))]]
                             [:name         [:= "Administrators"]]
                             [:member_count ms/PositiveInt]]
                            (get id->group (:id (perms-group/admin)))))))]
      (let [id->group (m/index-by :id (fetch-groups))]
        (check-default-groups-returned id->group))
      (testing "should return empty groups"
        (mt/with-temp [:model/PermissionsGroup group]
          (let [id->group (m/index-by :id (fetch-groups))]
            (check-default-groups-returned id->group)
            (testing "empty group should be returned"
              (is (malli= [:map
                           [:id           ms/PositiveInt]
                           [:name         ms/NonBlankString]
                           [:member_count [:= 0]]]
                          (get id->group (:id group)))))))))
    (testing "requires superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "permissions/group"))))))

(defn- data-analyst-group-id []
  (u/the-id (perms-group/data-analyst)))

(defn- add-to-data-analyst-group-with-feature!
  "Add `user-id` to the Data Analysts group, temporarily enabling `advanced-permissions` to get past the addition gate."
  [user-id]
  (mt/with-premium-features #{:advanced-permissions}
    (perms-group-membership/add-users-to-groups! [{:user user-id :group (data-analyst-group-id)}])))

(defn- data-analyst-group-listed? []
  (contains? (set (map :id (fetch-groups))) (data-analyst-group-id)))

(mt/when-ee-evailable
 (deftest data-analyst-group-listed-with-feature-test
   (testing "GET /api/permissions/group lists the Data Analysts group with advanced-permissions, even when empty"
     (mt/with-premium-features #{:advanced-permissions}
       (is (data-analyst-group-listed?))))))

(deftest data-analyst-group-hidden-without-feature-when-empty-test
  (testing "GET /api/permissions/group omits an empty Data Analysts group without advanced-permissions"
    (mt/with-premium-features #{}
      (is (not (data-analyst-group-listed?))))))

(mt/when-ee-evailable
 (deftest data-analyst-group-listed-without-feature-when-populated-test
   (testing "GET /api/permissions/group lists a populated Data Analysts group without advanced-permissions"
     (mt/with-temp [:model/User {user-id :id} {}]
       (add-to-data-analyst-group-with-feature! user-id)
       (mt/with-premium-features #{}
         (let [group (m/find-first #(= (data-analyst-group-id) (:id %)) (fetch-groups))]
           (is (some? group))
           (testing "with its member count"
             (is (= 1 (:member_count group))))))))))

(mt/when-ee-evailable
 (deftest data-analyst-group-hidden-without-feature-after-last-member-removed-test
   (testing "GET /api/permissions/group omits the Data Analysts group once its last member is removed"
     (mt/with-temp [:model/User {user-id :id} {}]
       (add-to-data-analyst-group-with-feature! user-id)
       (mt/with-premium-features #{}
         (is (data-analyst-group-listed?))
         (perms-group-membership/remove-users-from-groups! [user-id] [(data-analyst-group-id)])
         (is (not (data-analyst-group-listed?))))))))

(mt/when-ee-evailable
 (deftest data-analyst-group-visibility-counts-active-members-only-test
   (testing "GET /api/permissions/group counts only active members when deciding to list the Data Analysts group"
     (mt/with-temp [:model/User {user-id :id} {}]
       (add-to-data-analyst-group-with-feature! user-id)
       (mt/with-premium-features #{}
         (is (data-analyst-group-listed?))
         (testing "deactivating the only member hides the group"
           (t2/update! :model/User :id user-id {:is_active false})
           (is (not (data-analyst-group-listed?))))
         (testing "reactivating them brings it back, the membership having survived"
           (t2/update! :model/User :id user-id {:is_active true})
           (is (data-analyst-group-listed?))
           (is (t2/exists? :model/PermissionsGroupMembership
                           :user_id user-id :group_id (data-analyst-group-id)))))))))

(mt/when-ee-evailable
 (deftest data-analyst-group-membership-listing-test
   (testing "GET /api/permissions/membership"
     (testing "without advanced-permissions, memberships of a populated Data Analysts group are listed"
       (mt/with-temp [:model/User {user-id :id} {}]
         (add-to-data-analyst-group-with-feature! user-id)
         (mt/with-premium-features #{}
           (let [memberships (mt/user-http-request :crowberto :get 200 "permissions/membership")]
             (is (contains? (set (keep (fn [{:keys [user_id group_id]}]
                                         (when (= user-id user_id) group_id))
                                       (mapcat val memberships)))
                            (data-analyst-group-id))))))))))

(deftest fetch-data-analyst-group-by-id-test
  (testing "GET /api/permissions/group/:id returns the Data Analysts group regardless of feature or membership"
    (doseq [features [#{:advanced-permissions} #{}]]
      (testing (str "premium features: " features)
        (testing "empty group"
          (mt/with-premium-features features
            (is (= (data-analyst-group-id)
                   (:id (mt/user-http-request :crowberto :get 200
                                              (format "permissions/group/%d" (data-analyst-group-id))))))))
        (mt/when-ee-evailable
         (testing "populated group"
           (mt/with-temp [:model/User {user-id :id} {}]
             (add-to-data-analyst-group-with-feature! user-id)
             (mt/with-premium-features features
               (let [group (mt/user-http-request :crowberto :get 200
                                                 (format "permissions/group/%d" (data-analyst-group-id)))]
                 (is (= (data-analyst-group-id) (:id group)))
                 (is (contains? (set (map :user_id (:members group))) user-id)))))))))))

(deftest data-analyst-group-data-model-permission-is-locked-test
  (testing "the Data Analysts group's data-model permission is rendered as enforced and cannot be edited"
    (doseq [features [#{:advanced-permissions} #{}]]
      (testing (str "premium features: " features)
        (mt/with-premium-features features
          (testing "GET /api/permissions/graph renders the locked value"
            (is (= {:schemas "all"}
                   (get-in (mt/user-http-request :crowberto :get 200 "permissions/graph")
                           [:groups (data-analyst-group-id) (mt/id) :data-model]))))
          (testing "PUT /api/permissions/graph refuses to change it"
            (is (= "You cannot modify the data model permission for the 'Data Analysts' group."
                   (mt/user-http-request
                    :crowberto :put 400 "permissions/graph"
                    (assoc-in (data-perms.graph/api-graph)
                              [:groups (data-analyst-group-id) (mt/id) :data-model]
                              {:schemas :none}))))))))))

(deftest data-analyst-group-cannot-be-renamed-or-deleted-test
  (testing "the Data Analysts group is neither renameable nor deletable"
    (let [error   (format "You cannot edit or delete the '%s' permissions group!"
                          (t2/select-one-fn :name :model/PermissionsGroup :id (data-analyst-group-id)))
          locked? (fn []
                    (is (= error
                           (mt/user-http-request :crowberto :put 400
                                                 (format "permissions/group/%d" (data-analyst-group-id))
                                                 {:name "Renamed Analysts"})))
                    (is (= error
                           (mt/user-http-request :crowberto :delete 400
                                                 (format "permissions/group/%d" (data-analyst-group-id)))))
                    (is (t2/exists? :model/PermissionsGroup
                                    :id (data-analyst-group-id)
                                    :magic_group_type perms-group/data-analyst-magic-group-type)))]
      (doseq [features [#{:advanced-permissions} #{}]]
        (testing (str "premium features: " features)
          (testing "empty group"
            (mt/with-premium-features features
              (locked?)))
          (mt/when-ee-evailable
           (testing "populated group"
             (mt/with-temp [:model/User {user-id :id} {}]
               (add-to-data-analyst-group-with-feature! user-id)
               (mt/with-premium-features features
                 (locked?))))))))))

(deftest groups-list-limit-test
  (testing "GET /api/permissions/group?limit=1&offset=1"
    (testing "Limit and offset pagination have defaults"
      (is (= (mt/user-http-request :crowberto :get 200 "permissions/group" :limit "1" :offset "0")
             (mt/user-http-request :crowberto :get 200 "permissions/group" :limit "1")))
      (is (= (mt/user-http-request :crowberto :get 200 "permissions/group" :offset "1" :limit 50)
             (mt/user-http-request :crowberto :get 200 "permissions/group" :offset "1"))))
    (testing "Limit and offset pagination works for permissions list"
      (is (partial= [{:id (:id (perms-group/all-users)), :name "All Users"}]
                    (mt/user-http-request :crowberto :get 200 "permissions/group" :limit "1" :offset "1"))))))

(deftest fetch-groups-tenancy-filter-test
  (testing "GET /api/permissions/group with tenancy filter"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/PermissionsGroup regular-group {:name "Regular Group" :is_tenant_group false}
                       :model/PermissionsGroup tenant-group {:name "Tenant Group" :is_tenant_group true}]
          (let [all-groups (fetch-groups)
                internal-groups (fetch-groups :tenancy "internal")
                external-groups (fetch-groups :tenancy "external")
                regular-id (:id regular-group)
                tenant-id (:id tenant-group)]
            (testing "default behavior (no tenancy param) returns all groups"
              (is (some #(= regular-id (:id %)) all-groups))
              (is (some #(= tenant-id (:id %)) all-groups)))
            (testing "tenancy=internal returns only non-tenant groups"
              (is (some #(= regular-id (:id %)) internal-groups))
              (is (not (some #(= tenant-id (:id %)) internal-groups))))
            (testing "tenancy=external returns only tenant groups"
              (is (not (some #(= regular-id (:id %)) external-groups)))
              (is (some #(= tenant-id (:id %)) external-groups)))
            (testing "magic groups are handled correctly"
              (let [all-internal-users-id (:id (perms-group/all-users))
                    find-group-by-type (fn [groups magic-type]
                                         (some #(when (= magic-type (:magic_group_type %)) %) groups))]
                (testing "all-internal-users appears in internal filter"
                  (is (some #(= all-internal-users-id (:id %)) internal-groups)))
                (testing "all-external-users appears in external filter when available"
                  (when-let [external-users-group (find-group-by-type all-groups "all-external-users")]
                    (is (some #(= (:id external-users-group) (:id %)) external-groups))))))))))
    (testing "when tenants feature is disabled"
      (mt/with-temporary-setting-values [use-tenants false]
        (mt/with-temp [:model/PermissionsGroup regular-group {:name "Regular Group" :is_tenant_group false}
                       :model/PermissionsGroup tenant-group {:name "Tenant Group" :is_tenant_group true}]
          (let [all-groups (fetch-groups)
                internal-groups (fetch-groups :tenancy "internal")
                external-groups (fetch-groups :tenancy "external")
                regular-id (:id regular-group)
                tenant-id (:id tenant-group)
                all-external-users-id (:id (perms-group/all-external-users))]
            (testing "default behavior excludes tenant groups when tenants disabled"
              (is (some #(= regular-id (:id %)) all-groups))
              (is (not (some #(= tenant-id (:id %)) all-groups)))
              (is (not (some #(= all-external-users-id (:id %)) all-groups))))
            (testing "tenancy=internal also excludes tenant groups"
              (is (not (some #(= tenant-id (:id %)) internal-groups))))
            (testing "tenancy=internal still works when tenants disabled"
              (is (some #(= regular-id (:id %)) internal-groups)))
            (testing "tenancy=external returns empty when tenants disabled"
              (is (empty? external-groups)))))))
    (testing "invalid tenancy value returns 400"
      (:status (mt/user-http-request :crowberto :get 400 "permissions/group" :tenancy "invalid")))))

(deftest fetch-group-test
  (testing "GET /permissions/group/:id"
    (let [{:keys [members]} (mt/user-http-request
                             :crowberto :get 200 (format "permissions/group/%d" (:id (perms-group/all-users))))
          id->member        (m/index-by :user_id members)]
      (is (malli= [:map
                   [:first_name    [:= "Crowberto"]]
                   [:last_name     [:= "Corv"]]
                   [:email         [:= "crowberto@metabase.com"]]
                   [:user_id       [:= (mt/user->id :crowberto)]]
                   [:membership_id ms/PositiveInt]]
                  (get id->member (mt/user->id :crowberto))))
      (is (malli= [:map
                   [:first_name    [:= "Lucky"]]
                   [:last_name     [:= "Pigeon"]]
                   [:email         [:= "lucky@metabase.com"]]
                   [:user_id       [:= (mt/user->id :lucky)]]
                   [:membership_id ms/PositiveInt]]
                  (get id->member (mt/user->id :lucky))))
      (is (malli= [:map
                   [:first_name    [:= "Rasta"]]
                   [:last_name     [:= "Toucan"]]
                   [:email         [:= "rasta@metabase.com"]]
                   [:user_id       [:= (mt/user->id :rasta)]]
                   [:membership_id ms/PositiveInt]]
                  (get id->member (mt/user->id :rasta))))
      (testing "Should *not* include inactive users"
        (is (nil?
             (get id->member :trashbird)))))
    (testing "returns 404 for nonexistent id"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 "permissions/group/10000"))))
    (testing "requires superuers"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 (format "permissions/group/%d" (:id (perms-group/all-users)))))))))

(deftest invite-group-ids-test
  (testing "GET /api/permissions/invite-group-ids"
    (mt/with-temp [:model/Collection       coll      {}
                   :model/Dashboard        dash      {:collection_id (u/the-id coll)}
                   :model/PermissionsGroup readers   {:name "Readers"}
                   :model/PermissionsGroup writers   {:name "Writers"}
                   :model/PermissionsGroup no-access {:name "No access"}]
      (perms/grant-collection-read-permissions! readers coll)
      (perms/grant-collection-readwrite-permissions! writers coll)
      (perms/grant-collection-read-permissions! (perms-group/all-users) coll)
      (perms/grant-collection-read-permissions! (perms-group/data-analyst) coll)
      (let [fetch-ids (fn [] (set (mt/user-http-request :crowberto :get 200 "permissions/invite-group-ids"
                                                        :type "dashboard" :id (u/the-id dash))))]
        (mt/with-premium-features #{:advanced-permissions}
          (let [ids (fetch-ids)]
            (testing "includes ids of groups with read or read-write access to the item's collection"
              (is (contains? ids (u/the-id readers)))
              (is (contains? ids (u/the-id writers)))
              (is (contains? ids (u/the-id (perms-group/all-users)))))
            (mt/when-ee-evailable
             (testing "includes the Data Analysts group when it holds a grant"
               (is (contains? ids (u/the-id (perms-group/data-analyst))))))
            (testing "excludes groups without access"
              (is (not (contains? ids (u/the-id no-access)))))
            (testing "excludes the Administrators group, whose access is implicit rather than granted"
              (is (not (contains? ids (u/the-id (perms-group/admin))))))))
        (testing "without advanced-permissions the Data Analysts group is dropped, even when it holds a grant"
          (mt/with-premium-features #{}
            (let [ids (fetch-ids)]
              (is (not (contains? ids (u/the-id (perms-group/data-analyst)))))
              (is (contains? ids (u/the-id readers))))))
        (mt/when-ee-evailable
         (testing "without advanced-permissions the Data Analysts group is dropped even when populated"
           (mt/with-temp [:model/User {user-id :id} {}]
             (add-to-data-analyst-group-with-feature! user-id)
             (mt/with-premium-features #{}
               (is (not (contains? (fetch-ids) (u/the-id (perms-group/data-analyst)))))))))))
    (testing "works for questions, resolving the card's collection"
      (mt/with-temp [:model/Collection       coll {}
                     :model/Card             card {:collection_id (u/the-id coll)}
                     :model/PermissionsGroup g    {:name "Q Readers"}]
        (perms/grant-collection-read-permissions! g coll)
        (is (contains? (set (mt/user-http-request :crowberto :get 200 "permissions/invite-group-ids"
                                                  :type "question" :id (u/the-id card)))
                       (u/the-id g)))))
    (testing "resolves the Root collection for items with no collection_id"
      (mt/with-temp [:model/PermissionsGroup g    {:name "Root Readers"}
                     :model/Dashboard        dash {:collection_id nil}
                     :model/Permissions      _    {:group_id (u/the-id g), :object "/collection/root/read/"}]
        (is (contains? (set (mt/user-http-request :crowberto :get 200 "permissions/invite-group-ids"
                                                  :type "dashboard" :id (u/the-id dash)))
                       (u/the-id g)))))
    (testing "returns no ids for an item in a personal collection (no permission rows exist)"
      (let [personal-coll (collection/user->personal-collection (mt/user->id :crowberto))]
        (mt/with-temp [:model/Dashboard dash {:collection_id (u/the-id personal-coll)}]
          (is (= [] (mt/user-http-request :crowberto :get 200 "permissions/invite-group-ids"
                                          :type "dashboard" :id (u/the-id dash)))))))
    (testing "requires superuser, even for users who can read the item"
      (mt/with-temp [:model/Collection coll {}
                     :model/Dashboard  dash {:collection_id (u/the-id coll)}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll)
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403 "permissions/invite-group-ids"
                                     :type "dashboard" :id (u/the-id dash))))))
    (testing "returns 404 for a nonexistent item"
      (is (= "Not found."
             (mt/user-http-request :crowberto :get 404 "permissions/invite-group-ids"
                                   :type "dashboard" :id Integer/MAX_VALUE))))))

(deftest create-group-test
  (testing "POST /permissions/group"
    (testing "happy path"
      (mt/with-model-cleanup [:model/PermissionsGroup]
        (mt/user-http-request :crowberto :post 200 "permissions/group" {:name "Test Group"})
        (is (some? (t2/select :model/PermissionsGroup :name "Test Group")))))
    (testing "requires superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :post 403 "permissions/group" {:name "Test Group"}))))
    (testing "group name is required"
      (is (= {:errors          {:name "value must be a non-blank string."},
              :specific-errors {:name ["should be a string, received: nil" "non-blank string, received: nil"]}}
             (mt/user-http-request :crowberto :post 400 "permissions/group" {:name nil}))))
    (testing "creates regular group by default"
      (mt/with-model-cleanup [:model/PermissionsGroup]
        (mt/user-http-request :crowberto :post 200 "permissions/group" {:name "Regular Group"})
        (let [group (t2/select-one :model/PermissionsGroup :name "Regular Group")]
          (is (some? group))
          (is (false? (:is_tenant_group group))))))
    (testing "creates regular group when is_tenant_group is explicitly false"
      (mt/with-model-cleanup [:model/PermissionsGroup]
        (mt/user-http-request :crowberto :post 200 "permissions/group" {:name "Explicit Regular Group" :is_tenant_group false})
        (let [group (t2/select-one :model/PermissionsGroup :name "Explicit Regular Group")]
          (is (some? group))
          (is (false? (:is_tenant_group group))))))
    (testing "creates regular group when is_tenant_group is nil"
      (mt/with-model-cleanup [:model/PermissionsGroup]
        (mt/user-http-request :crowberto :post 200 "permissions/group" {:name "Nil Tenant Group" :is_tenant_group nil})
        (let [group (t2/select-one :model/PermissionsGroup :name "Nil Tenant Group")]
          (is (some? group))
          (is (false? (:is_tenant_group group))))))))

(deftest create-group-test-enterprise-features
  (testing "POST /permissions/group enterprise feature enforcement"
    (testing "throws ee-feature-error when trying to create tenant group without tenants feature"
      (mt/with-premium-features #{}
        (is (=? {:message "Tenants is a paid feature not currently available to your instance. Please upgrade to use it. Learn more at metabase.com/upgrade/"}
                (mt/user-http-request :crowberto :post 402 "permissions/group" {:name "Tenant Group" :is_tenant_group true})))))))

(deftest delete-group-test
  (testing "DELETE /permissions/group/:id"
    (testing "happy path"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Test group"}]
        (mt/user-http-request :crowberto :delete 204 (format "permissions/group/%d" group-id))
        (is (= 0 (t2/count :model/PermissionsGroup :name "Test group")))))
    (testing "requires superuser"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Test group"}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :delete 403 (format "permissions/group/%d" group-id))))))))

(deftest create-group-audit-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/PermissionsGroup]
      (let [initial-audit-count (t2/count :model/AuditLog)]
        (testing "permissions group create is audited"
          (let [{group-id :id} (mt/user-http-request :crowberto :post 200 "permissions/group" {:name "Test Group"})]
            (is (= (inc initial-audit-count) (t2/count :model/AuditLog)))
            (let [audit-entry (t2/select-one :model/AuditLog
                                             :topic "group-create"
                                             :model_id group-id
                                             {:order-by [[:id :desc]]})]
              (is (some? audit-entry))
              (is (= "PermissionsGroup" (:model audit-entry)))
              (is (= group-id (:model_id audit-entry)))
              (is (= "Test Group" (get-in audit-entry [:details :name]))))))))))

(deftest delete-group-audit-test
  (mt/with-premium-features #{:audit-app}
    (testing "permissions group delete is audited"
      (let [[{group-id :id}] (perms-group/create-permissions-groups! [{:name "Delete Me"}])
            before-delete-count (t2/count :model/AuditLog)]
        (mt/user-http-request :crowberto :delete 204 (format "permissions/group/%d" group-id))
        (is (= (inc before-delete-count) (t2/count :model/AuditLog)))
        (let [audit-entry (t2/select-one :model/AuditLog
                                         :topic "group-delete"
                                         :model_id group-id
                                         {:order-by [[:id :desc]]})]
          (is (some? audit-entry))
          (is (= "PermissionsGroup" (:model audit-entry)))
          (is (= group-id (:model_id audit-entry)))
          (is (= "Delete Me" (get-in audit-entry [:details :name]))))))))

(deftest update-group-audit-test
  (mt/with-premium-features #{:audit-app}
    (testing "permissions group update is audited"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "Test Group"}]
        (let [before-update-count (t2/count :model/AuditLog)]
          (mt/user-http-request :crowberto :put 200 (format "permissions/group/%d" group-id) {:name "Updated Group"})
          (is (= (inc before-update-count) (t2/count :model/AuditLog)))
          (let [audit-entry (t2/select-one :model/AuditLog
                                           :topic "group-update"
                                           :model_id group-id
                                           {:order-by [[:id :desc]]})]
            (is (some? audit-entry))
            (is (= "PermissionsGroup" (:model audit-entry)))
            (is (= group-id (:model_id audit-entry)))
            (is (= "Updated Group" (get-in audit-entry [:details :new :name])))
            (is (= "Test Group" (get-in audit-entry [:details :previous :name])))))))))

(deftest fetch-perms-graph-test
  (testing "GET /api/permissions/graph"
    (testing "make sure we can fetch the perms graph from the API"
      (mt/with-temp [:model/Database {db-id :id}]
        (let [graph (mt/user-http-request :crowberto :get 200 "permissions/graph")]
          (is (partial= {:groups {(u/the-id (perms-group/admin))
                                  {db-id {:view-data "unrestricted"
                                          :create-queries "query-builder-and-native"}}}}
                        graph)))))
    (testing "make sure a non-admin cannot fetch the perms graph from the API"
      (mt/user-http-request :rasta :get 403 "permissions/graph"))))

(deftest fetch-perms-graph-by-group-id-test
  (testing "GET /api/permissions/graph"
    (testing "make sure we can fetch the perms graph from the API"
      (mt/with-temp [:model/PermissionsGroup {group-id :id :as group}    {}
                     :model/Database         db                          {}]
        (data-perms/set-database-permission! group db :perms/view-data :unrestricted)
        (let [graph (mt/user-http-request :crowberto :get 200 (format "permissions/graph/group/%s" group-id))]
          (is (mr/validate nat-int? (:revision graph)))
          (is (perm-test-util/validate-graph-api-groups (:groups graph)))
          (is (= #{group-id} (set (keys (:groups graph))))))))))

(deftest fetch-perms-graph-by-db-id-test
  (testing "GET /api/permissions/graph"
    (testing "make sure we can fetch the perms graph from the API"
      (mt/with-temp [:model/PermissionsGroup group       {}
                     :model/Database         {db-id :id} {}]
        (data-perms/set-database-permission! group db-id :perms/view-data :unrestricted)
        (let [graph (mt/user-http-request :crowberto :get 200 (format "permissions/graph/db/%s" db-id))]
          (is (mr/validate nat-int? (:revision graph)))
          (is (perm-test-util/validate-graph-api-groups (:groups graph)))
          (is (= #{db-id} (->> graph :groups vals (mapcat keys) set))))))))

(deftest update-perms-graph-test
  (testing "PUT /api/permissions/graph"
    (testing "make sure we can update the perms graph from the API"
      (mt/with-temp [:model/PermissionsGroup group]
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph)
                   [:groups (u/the-id group) (mt/id) :view-data]
                   :unrestricted))
        (is (= :unrestricted
               (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id) :view-data])))))))

(deftest update-perms-graph-transforms-needs-native-in-whole-request-test
  (testing "PUT /api/permissions/graph refuses a request whose transforms grant lacks native access, even when that grant is already stored"
    (mt/with-temp [:model/PermissionsGroup group]
      (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
      (data-perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
      (data-perms/set-database-permission! group (mt/id) :perms/transforms :yes)
      (is (= "Transforms permission requires \"Query builder and native\" data access for the database."
             (mt/user-http-request
              :crowberto :put 400 "permissions/graph"
              (assoc-in (data-perms.graph/api-graph)
                        [:groups (u/the-id group) (mt/id) :create-queries]
                        :query-builder))))
      (is (=? {:create-queries :query-builder-and-native :transforms :yes}
              (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id)])))
      (testing "lowering both together is applied"
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (update-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id)]
                    assoc :create-queries :query-builder :transforms :no))
        (let [perms (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id)])]
          (is (= :query-builder (:create-queries perms)))
          (is (not= :yes (:transforms perms))))))))

(deftest update-perms-graph-table-specific-perms-test
  (testing "PUT /api/permissions/graph"
    (testing "make sure we can update the perms graph from the API"
      (testing "Table-specific perms"
        (mt/with-temp [:model/PermissionsGroup group]
          (data-perms/set-database-permission! group (mt/id) :perms/create-queries :no)
          (mt/user-http-request
           :crowberto :put 200 "permissions/graph"
           (assoc-in (data-perms.graph/api-graph)
                     [:groups (u/the-id group) (mt/id) :create-queries]
                     {"PUBLIC" {(mt/id :venues) :query-builder
                                (mt/id :orders) :query-builder}}))
          (is (= {(mt/id :venues) :query-builder
                  (mt/id :orders) :query-builder}
                 (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) (mt/id) :create-queries "PUBLIC"]))))))))

(deftest update-perms-graph-perms-for-new-db-test
  (testing "PUT /api/permissions/graph"
    (testing "permissions for new db"
      (mt/with-temp [:model/PermissionsGroup group       {}
                     :model/Database         {db-id :id} {}
                     :model/Table            _           {:db_id db-id}]
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph)
                   [:groups (u/the-id group) db-id]
                   {:view-data :unrestricted
                    :create-queries :query-builder}))
        (is (partial=
             {:view-data :unrestricted
              :create-queries :query-builder}
             (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) db-id])))))))

(deftest update-perms-graph-perms-for-new-db-with-no-tables-test
  (testing "PUT /api/permissions/graph"
    (testing "permissions for new db with no tables"
      (mt/with-temp [:model/PermissionsGroup group       {}
                     :model/Database         {db-id :id} {}]
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph)
                   [:groups (u/the-id group) db-id]
                   {:view-data :unrestricted
                    :create-queries :query-builder}))
        (is (partial=
             {:view-data :unrestricted
              :create-queries :query-builder}
             (get-in (data-perms.graph/api-graph) [:groups (u/the-id group) db-id])))))))

(deftest update-perms-graph-with-skip-graph-test
  (testing "PUT /api/permissions/graph"
    (testing "permissions graph is not returned when skip-graph"
      (mt/with-temp [:model/PermissionsGroup group       {}
                     :model/Database         {db-id :id} {}]
        (let [do-perm-put    (fn [url] (mt/user-http-request
                                        :crowberto :put 200 url
                                        (assoc-in (data-perms.graph/api-graph)
                                                  ;; Get a new revision number each time
                                                  [:groups (u/the-id group) db-id :view-data] :unrestricted)))
              returned-g     (do-perm-put "permissions/graph")
              returned-g-two (do-perm-put "permissions/graph?skip-graph=false")
              no-returned-g  (do-perm-put "permissions/graph?skip-graph=true")]
          (testing "returned-g"
            (is (perm-test-util/validate-graph-api-groups (:groups returned-g)))
            (is (mr/validate [:map [:revision pos-int?]] returned-g)))
          (testing "return-g-two"
            (is (perm-test-util/validate-graph-api-groups (:groups returned-g-two)))
            (is (mr/validate [:map [:revision pos-int?]] returned-g-two)))
          (testing "no returned g"
            (is (not (perm-test-util/validate-graph-api-groups (:groups no-returned-g))))
            (is (mr/validate [:map {:closed true}
                              [:revision pos-int?]] no-returned-g))))))))

(deftest update-perms-graph-force-test
  (testing "PUT /api/permissions/graph"
    (testing "permissions graph does not check revision number when force=true"
      (let [do-perm-put    (fn [url status] (mt/user-http-request
                                             :crowberto :put status url
                                             (-> (data-perms.graph/api-graph)
                                                 (update :revision dec))))]
        (is (= (str "Looks like someone else edited the permissions and your data is out of date. "
                    "Please fetch new data and try again.")
               (do-perm-put "permissions/graph?force=false" 409)))
        (do-perm-put "permissions/graph?force=true" 200)))))

;; NOTE: `oss-preserves-sandboxed-view-data-test` lives in
;; `metabase-enterprise.sandbox.api.permissions-test`: it references the EE-only `:model/Sandbox` model,
;; which is not on the OSS classpath. It exercises OSS-token graph semantics under `with-premium-features #{}`.

(deftest oss-edit-create-queries-on-blocked-row-test
  (testing "PUT /api/permissions/graph in OSS: a create-queries-only edit on a :blocked database returns 200 and bumps view-data to :unrestricted"
    (mt/with-temp [:model/PermissionsGroup {gid :id} {}
                   :model/Database {db-id :id} {}]
      (mt/with-premium-features #{:advanced-permissions}
        (data-perms/set-database-permission! gid db-id :perms/view-data :blocked))
      (mt/with-premium-features #{}
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph) [:groups gid db-id :create-queries] :query-builder-and-native))
        (is (= :unrestricted (get (data-perms/table-permissions-for-groups #{gid} :perms/view-data {0 db-id}) 0)))))))

(deftest update-graph-response-echoes-only-modified-groups-test
  (testing "PUT /api/permissions/graph response :groups map contains only the request's modified group ids"
    (mt/with-temp [:model/PermissionsGroup g1 {} :model/PermissionsGroup g2 {}]
      (let [body (assoc-in (data-perms.graph/api-graph)
                           [:groups (u/the-id g1) (mt/id) :view-data] :unrestricted)
            resp (mt/user-http-request :crowberto :put 200 "permissions/graph"
                                       (update body :groups select-keys [(u/the-id g1)]))]
        (is (= #{(u/the-id g1)} (set (keys (:groups resp)))))
        (is (not (contains? (:groups resp) (u/the-id g2))))))))

(deftest can-revoke-permsissions-via-graph-test
  (testing "PUT /api/permissions/graph"
    (let [table-id (mt/id :venues)]
      (mt/with-temp [:model/PermissionsGroup group]
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph)
                   [:groups (u/the-id group) (mt/id) :view-data] :unrestricted))
        (is (= #{:unrestricted}
               (set (t2/select-fn-set :perm_value :model/DataPermissions
                                      :group_id  (u/the-id group)
                                      :perm_type :perms/view-data))))
        (mt/user-http-request
         :crowberto :put 200 "permissions/graph"
         (assoc-in (data-perms.graph/api-graph)
                   [:groups (u/the-id group) (mt/id)]
                   {:view-data :unrestricted
                    :create-queries :no}))
        (is (= #{:unrestricted}
               (set (t2/select-fn-set :perm_value :model/DataPermissions
                                      :group_id  (u/the-id group)
                                      :db_id     (mt/id)
                                      :perm_type :perms/view-data))))
        (is (= #{:no}
               (set (t2/select-fn-set :perm_value :model/DataPermissions
                                      :group_id  (u/the-id group)
                                      :db_id     (mt/id)
                                      :perm_type :perms/create-queries))))
        (is (= #{}
               (set (t2/select-fn-set :perm_value :model/DataPermissions
                                      :group_id  (u/the-id group)
                                      :table_id  table-id
                                      :perm_type :perms/view-data))))))))

(deftest update-perms-graph-error-test
  (testing "PUT /api/permissions/graph"
    (testing "make sure an error is thrown if the :sandboxes key is included in an OSS request"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Table            {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
        (mt/with-premium-features #{}
          (mt/assert-has-premium-feature-error
           "Sandboxes"
           (mt/user-http-request :crowberto :put 402 "permissions/graph"
                                 (assoc (data-perms.graph/api-graph)
                                        :sandboxes [{:group_id group-id, :table_id table-id, :card_id 1}]))))))))

(deftest update-perms-graph-blocked-view-data-test
  (testing "PUT /api/permissions/graph"
    (testing "setting view-data to blocked automatically sets download-results to no, even if requested otherwise"
      (mt/with-temp [:model/PermissionsGroup group       {}
                     :model/Database         {db-id :id}  {}
                     :model/Table            {table-id :id} {:db_id db-id, :schema "PUBLIC"}]
        (mt/with-no-data-perms-for-all-users!
          (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group}])
          ;; First set both permissions to unrestricted/full
          (mt/user-http-request
           :crowberto :put 200 "permissions/graph"
           (-> (data-perms.graph/api-graph)
               (assoc-in [:groups (u/the-id group) db-id :view-data]
                         {"PUBLIC" {table-id :unrestricted}})
               (assoc-in [:groups (u/the-id group) db-id :download :schemas]
                         {"PUBLIC" {table-id :full}})))
          ;; Verify initial state
          (is (= :unrestricted
                 (get (data-perms/table-permissions-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/view-data {table-id db-id}) table-id)))
          (is (= :one-million-rows
                 (get (data-perms/table-permissions-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/download-results {table-id db-id}) table-id)))
          ;; Now try to set view-data to blocked while keeping download-results as full
          (mt/user-http-request
           :crowberto :put 200 "permissions/graph"
           (-> (data-perms.graph/api-graph)
               (assoc-in [:groups (u/the-id group) db-id :view-data]
                         {"PUBLIC" {table-id :blocked}})
               (assoc-in [:groups (u/the-id group) db-id :download :schemas]
                         {"PUBLIC" {table-id :full}})))
          ;; Verify that download-results was automatically set to no
          (is (= :blocked
                 (get (data-perms/table-permissions-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/view-data {table-id db-id}) table-id)))
          (is (= :no
                 (get (data-perms/table-permissions-for-user (data-perms/user-info (mt/user->id :rasta)) :perms/download-results {table-id db-id}) table-id))))))))

(deftest get-group-membership-test
  (testing "GET /api/permissions/membership"
    (testing "requires superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "permissions/membership"))))
    (testing "Return a graph of membership"
      (let [result (mt/user-http-request :crowberto :get 200 "permissions/membership")]
        (is (malli= [:map-of ms/PositiveInt [:sequential [:map
                                                          [:membership_id    ms/PositiveInt]
                                                          [:group_id         ms/PositiveInt]
                                                          [:user_id          ms/PositiveInt]
                                                          [:is_group_manager :boolean]]]]
                    result))
        (is (= (t2/select-fn-set :id 'User)
               (conj (set (keys result)) config/internal-mb-user-id)))))))

(deftest add-group-membership-test
  (testing "POST /api/permissions/membership"
    (mt/with-temp [:model/User             user  {}
                   :model/PermissionsGroup group {}]
      (testing "requires superuser"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "permissions/membership" {:group_id (:id group)
                                                                                :user_id  (:id user)}))))
      (testing "Add membership successfully"
        (mt/user-http-request :crowberto :post 200 "permissions/membership"
                              {:group_id         (:id group)
                               :user_id          (:id user)})))))

(deftest update-group-membership-test
  (testing "PUT /api/permissions/membership/:id"
    (mt/with-temp [:model/User                       user     {}
                   :model/PermissionsGroup           group    {}
                   :model/PermissionsGroupMembership {id :id} {:group_id (:id group)
                                                               :user_id  (:id user)}]
      (testing "This API is for EE only"
        (mt/with-premium-features #{}
          (is (= "The group manager permissions functionality is only enabled if you have a premium token with the advanced-permissions feature."
                 (mt/user-http-request :crowberto :put 402 (format "permissions/membership/%d" id) {:is_group_manager false}))))))))

(deftest clear-group-membership-test
  (testing "PUT /api/permissions/membership/:group-id/clear"
    (mt/with-temp [:model/User                       {user-id :id}  {}
                   :model/PermissionsGroup           {group-id :id} {}
                   :model/PermissionsGroupMembership _              {:group_id group-id
                                                                     :user_id  user-id}]
      (testing "requires superuser permissions"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :put 403 (format "permissions/membership/%d/clear" group-id)))))
      (testing "Membership of a group can be cleared succesfully, while preserving the group itself"
        (is (= 1 (t2/count :model/PermissionsGroupMembership :group_id group-id)))
        (mt/user-http-request :crowberto :put 204 (format "permissions/membership/%d/clear" group-id))
        (is (true? (t2/exists? :model/PermissionsGroup :id group-id)))
        (is (= 0 (t2/count :model/PermissionsGroupMembership :group_id group-id))))
      (testing "The admin group cannot be cleared using this endpoint"
        (mt/user-http-request :crowberto :put 400 (format "permissions/membership/%d/clear" (u/the-id (perms-group/admin))))))))

(deftest delete-group-membership-test
  (testing "DELETE /api/permissions/membership/:id"
    (mt/with-temp [:model/User                       user     {}
                   :model/PermissionsGroup           group    {}
                   :model/PermissionsGroupMembership {id :id} {:group_id (:id group)
                                                               :user_id  (:id user)}]
      (testing "requires superuser"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :delete 403 (format "permissions/membership/%d" id)))))
      (testing "Delete membership successfully"
        (mt/user-http-request :crowberto :delete 204 (format "permissions/membership/%d" id))))))

(deftest hide-tenant-groups-from-graph-test
  (testing "GET /api/permissions/graph hides tenant-group entries when use-tenants is off"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/PermissionsGroup tenant-group {:name "Acme Tenant" :is_tenant_group true}
                       :model/Database {db-id :id} {}]
          (data-perms/set-database-permission! tenant-group db-id :perms/view-data :unrestricted)
          (testing "tenant group is visible when use-tenants is on"
            (is (contains? (:groups (mt/user-http-request :crowberto :get 200 "permissions/graph"))
                           (:id tenant-group))))
          (testing "GET /graph/group/:tenant-id succeeds when use-tenants is on"
            (is (contains? (:groups (mt/user-http-request :crowberto :get 200
                                                          (format "permissions/graph/group/%d" (:id tenant-group))))
                           (:id tenant-group))))
          (mt/with-temporary-setting-values [use-tenants false]
            (testing "tenant group is hidden when use-tenants is off"
              (is (not (contains? (:groups (mt/user-http-request :crowberto :get 200 "permissions/graph"))
                                  (:id tenant-group)))))
            (testing "GET /graph/group/:tenant-id returns 404"
              (is (= "Not found."
                     (mt/user-http-request :crowberto :get 404
                                           (format "permissions/graph/group/%d" (:id tenant-group))))))))))))

(deftest fetch-group-by-id-hides-tenant-group-test
  (testing "GET /api/permissions/group/:id returns 404 for tenant groups when use-tenants is off"
    (mt/with-premium-features #{:tenants}
      (mt/with-temp [:model/PermissionsGroup tenant-group {:name "Acme Tenant" :is_tenant_group true}]
        (mt/with-temporary-setting-values [use-tenants true]
          (testing "visible when on"
            (is (=? {:id (:id tenant-group)}
                    (mt/user-http-request :crowberto :get 200 (format "permissions/group/%d" (:id tenant-group)))))))
        (mt/with-temporary-setting-values [use-tenants false]
          (testing "404 when off"
            (is (= "Not found."
                   (mt/user-http-request :crowberto :get 404 (format "permissions/group/%d" (:id tenant-group)))))))))))

(deftest update-and-delete-hide-tenant-group-test
  (testing "PUT and DELETE /api/permissions/group/:group-id return 404 for tenant groups when use-tenants is off"
    (mt/with-premium-features #{:tenants}
      (mt/with-temp [:model/PermissionsGroup tenant-group {:name "Acme Tenant" :is_tenant_group true}]
        (mt/with-temporary-setting-values [use-tenants false]
          (testing "PUT returns 404 and does not rename the group"
            (is (= "Not found."
                   (mt/user-http-request :crowberto :put 404 (format "permissions/group/%d" (:id tenant-group))
                                         {:name "Renamed"})))
            (is (= "Acme Tenant" (t2/select-one-fn :name :model/PermissionsGroup :id (:id tenant-group)))))
          (testing "DELETE returns 404 and does not delete the group"
            (is (= "Not found."
                   (mt/user-http-request :crowberto :delete 404 (format "permissions/group/%d" (:id tenant-group)))))
            (is (t2/exists? :model/PermissionsGroup :id (:id tenant-group)))))
        (mt/with-temporary-setting-values [use-tenants true]
          (testing "PUT succeeds when use-tenants is on"
            (is (=? {:name "Renamed Tenant"}
                    (mt/user-http-request :crowberto :put 200 (format "permissions/group/%d" (:id tenant-group))
                                          {:name "Renamed Tenant"}))))
          (testing "DELETE succeeds when use-tenants is on"
            (mt/user-http-request :crowberto :delete 204 (format "permissions/group/%d" (:id tenant-group)))
            (is (not (t2/exists? :model/PermissionsGroup :id (:id tenant-group))))))))))

(deftest update-perms-graph-rejects-tenant-groups-test
  (testing "PUT /api/permissions/graph rejects bodies referencing tenant groups when use-tenants is off"
    (mt/with-premium-features #{:tenants}
      (mt/with-temp [:model/PermissionsGroup tenant-group {:name "Acme Tenant" :is_tenant_group true}
                     :model/Database         {db-id :id}  {}]
        (mt/with-temporary-setting-values [use-tenants false]
          (let [base     (data-perms.graph/api-graph)
                attempt  (assoc-in base [:groups (:id tenant-group) db-id :view-data] :unrestricted)
                response (mt/user-http-request :crowberto :put 400 "permissions/graph" attempt)]
            (testing "response includes the offending group ID"
              (is (= [(:id tenant-group)] (get-in response [:errors :tenant-group-ids]))))))))))

(deftest enabling-tenants-changes-groups
  (let [get-magic-group (fn [group-type]
                          (->>
                           (mt/user-http-request :crowberto :get 200 "/permissions/group")
                           (filter #(= group-type (:magic_group_type %)))
                           first))]
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants false]
        (testing "When disabled, 'All Users' is 'All Users'"
          (is (=? {:magic_group_type "all-internal-users"
                   :name "All Users"}
                  (get-magic-group "all-internal-users"))))
        (testing "When disabled, 'All tenant users' is not visible"
          (is (nil? (get-magic-group "all-external-users")))))
      (mt/with-temporary-setting-values [use-tenants true]
        (testing "When enabled, 'All Users' is 'All internal users'"
          (is (=? {:magic_group_type "all-internal-users"
                   :name "All internal users"}
                  (get-magic-group "all-internal-users"))))
        (testing "When enabled, 'All tenant users' is visible"
          (is (=? {:magic_group_type "all-external-users"
                   :name "All tenant users"}
                  (get-magic-group "all-external-users"))))))))

;;; ---------------------------------------- Performance tests ------------------------------------------

(defn- count-db-calls
  "Execute `f` and return the number of database calls (queries) made during its execution."
  [f]
  (let [call-count (atom 0)]
    (methodical/add-aux-method-with-unique-key!
     #'t2.pipeline/transduce-execute-with-connection
     :around :default
     (fn [next-method rf conn query-type model query]
       (swap! call-count inc)
       (next-method rf conn query-type model query))
     ::query-counter)
    (try
      (f)
      (finally
        (methodical/remove-aux-method-with-unique-key!
         #'t2.pipeline/transduce-execute-with-connection
         :around :default
         ::query-counter)))
    @call-count))

(deftest permissions-graph-update-query-count-test
  (testing "PUT /api/permissions/graph should not make an excessive number of DB calls"
    (mt/with-premium-features #{:advanced-permissions :sandboxes}
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [num-groups 28
              num-tables 382
              now        (java.time.OffsetDateTime/now)
              table-ids  (t2/insert-returning-pks! (t2/table-name :model/Table)
                                                   (for [i (range num-tables)]
                                                     {:db_id      db-id
                                                      :name       (format "table_%d" i)
                                                      :schema     "PUBLIC"
                                                      :active     true
                                                      :created_at now
                                                      :updated_at now}))
              group-ids  (vec (for [i (range num-groups)]
                                (:id (first (perms-group/create-permissions-groups! [{:name (str "perf-test-group-" i "-" (random-uuid))}])))))]
          (try
            (let [base-graph    (data-perms.graph/api-graph {:group-ids group-ids})
                  view-perms    {"PUBLIC" (zipmap table-ids (repeat :unrestricted))}
                  cq-perms      {"PUBLIC" (zipmap table-ids (repeat :query-builder))}
                  updated-graph (reduce (fn [g gid]
                                          (-> g
                                              (assoc-in [:groups gid db-id :view-data] view-perms)
                                              (assoc-in [:groups gid db-id :create-queries] cq-perms)))
                                        base-graph
                                        group-ids)
                  num-calls     (count-db-calls
                                 #(mt/user-http-request :crowberto :put 200 "permissions/graph"
                                                        updated-graph))]
              (is (<= num-calls 100)
                  (format "Expected at most 100 database calls, got %d" num-calls)))
            (finally
              (t2/delete! :model/PermissionsGroup :id [:in group-ids]))))))))

(deftest add-data-analyst-group-membership-requires-advanced-permissions-test
  (testing "POST /api/permissions/membership for the Data Analysts group"
    (let [group-id (u/the-id (perms-group/data-analyst))
          member?  (fn [user-id]
                     (t2/exists? :model/PermissionsGroupMembership :user_id user-id :group_id group-id))]
      (mt/with-temp [:model/User {user-id :id} {}]
        (testing "is refused without the :advanced-permissions feature"
          (mt/with-premium-features #{}
            (is (= (str perms/fail-to-add-data-analyst-msg)
                   (mt/user-http-request :crowberto :post 402 "permissions/membership"
                                         {:group_id group-id, :user_id user-id})))
            (is (not (member? user-id)))
            (is (not (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))
        (mt/when-ee-evailable
         (testing "succeeds with the :advanced-permissions feature"
           (mt/with-premium-features #{:advanced-permissions}
             (mt/user-http-request :crowberto :post 200 "permissions/membership"
                                   {:group_id group-id, :user_id user-id})
             (is (member? user-id))
             (is (true? (boolean (t2/select-one-fn :is_data_analyst :model/User :id user-id))))))
         (testing "and the member can still be removed without the feature"
           (mt/with-premium-features #{}
             (let [membership-id (t2/select-one-pk :model/PermissionsGroupMembership
                                                   :user_id user-id :group_id group-id)]
               (mt/user-http-request :crowberto :delete 204 (format "permissions/membership/%d" membership-id))
               (is (not (member? user-id)))
               (is (not (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))))))))

(mt/when-ee-evailable
 (deftest clear-data-analyst-group-membership-without-advanced-permissions-test
   (testing "PUT /api/permissions/membership/:group-id/clear works for the Data Analysts group without the feature"
     (let [group-id (u/the-id (perms-group/data-analyst))]
       (mt/with-temp [:model/User {user-id :id} {}]
         (mt/with-premium-features #{:advanced-permissions}
           (perms-group-membership/add-users-to-groups! [{:user user-id :group group-id}]))
         (mt/with-premium-features #{}
           (mt/user-http-request :crowberto :put 204 (format "permissions/membership/%d/clear" group-id))
           (is (not (t2/exists? :model/PermissionsGroupMembership :user_id user-id :group_id group-id)))
           (is (not (t2/select-one-fn :is_data_analyst :model/User :id user-id)))))))))
