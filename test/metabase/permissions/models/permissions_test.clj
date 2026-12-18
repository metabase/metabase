(ns metabase.permissions.models.permissions-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.impl :as audit.impl]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.path :as permissions.path]
   [metabase.permissions.util :as perms.u]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections))

;;; This originally lived in [[metabase.permissions.models.permissions]] but it is only used in tests these days so I moved it here.
(defn is-permissions-set?
  "Is `permissions-set` a valid set of permissions object paths?"
  ^Boolean [permissions-set]
  (and (set? permissions-set)
       (every? (fn [path]
                 (or (= path "/")
                     (perms.u/valid-path? path)))
               permissions-set)))

(deftest ^:parallel is-permissions-set?-test
  (testing "valid permissions sets"
    (are [perms-set] (is-permissions-set? perms-set)
      #{}
      #{"/"}))
  (testing "invalid permissions sets"
    (testing "things that aren't sets"
      (are [perms-set] (not (is-permissions-set? perms-set))
        nil {} [] true false "" 1234 :wow))
    (testing "things that contain invalid paths"
      (are [perms-set] (not (is-permissions-set? perms-set))
        #{"/" "/toucans/"}
        #{"/db/1/" "/"}
        #{"/db/1/native/schema/"}
        #{"/db/1/schema/public/" "/parroty/"}
        #{"/db/1/schema/public/table/1/" "/ocean/"}))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                 Granting/Revoking Permissions Helper Functions                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest revoke-permissions-helper-function-test
  (testing "Make sure if you try to use the helper function to *revoke* perms for a Personal Collection, you get an Exception"
    (is (thrown-with-msg?
         Exception
         #"You cannot edit permissions for a Personal Collection or its descendants."
         (perms/revoke-collection-permissions!
          (perms-group/all-users)
          (u/the-id (t2/select-one :model/Collection :personal_owner_id (mt/user->id :lucky))))))
    (testing "(should apply to descendants as well)"
      (mt/with-temp [:model/Collection collection {:location (collection/children-location
                                                              (collection/user->personal-collection
                                                               (mt/user->id :lucky)))}]
        (is (thrown-with-msg?
             Exception
             #"You cannot edit permissions for a Personal Collection or its descendants."
             (perms/revoke-collection-permissions! (perms-group/all-users) collection)))))))

(deftest revoke-collection-permissions-test
  (testing "Should be able to revoke permissions for non-personal Collections"
    (mt/with-temp [:model/Collection {collection-id :id}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
      (testing "Collection should still exist"
        (is (some? (t2/select-one :model/Collection :id collection-id)))))))

(deftest disallow-granting-personal-collection-perms-test
  (mt/with-temp [:model/Collection collection {:location (collection/children-location
                                                          (collection/user->personal-collection
                                                           (mt/user->id :lucky)))}]
    (doseq [[perms-type f] {"read"  perms/grant-collection-read-permissions!
                            "write" perms/grant-collection-readwrite-permissions!}]
      (testing (format "Should throw Exception if you use the helper function to grant %s perms for a Personal Collection"
                       perms-type)
        (is (thrown?
             Exception
             (f (perms-group/all-users)
                (u/the-id (t2/select-one :model/Collection :personal_owner_id (mt/user->id :lucky))))))
        (testing "(should apply to descendants as well)"
          (is (thrown?
               Exception
               (f (perms-group/all-users) collection))))))))

(deftest grant-revoke-root-collection-permissions-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}]
    (letfn [(perms []
              (t2/select-fn-set :object :model/Permissions {:where [:and
                                                                    [:like :object "/collection/%"]
                                                                    [:= :group_id group-id]]}))]
      (is (= nil
             (perms)))
      (testing "Should be able to grant Root Collection perms"
        (perms/grant-collection-read-permissions! group-id collection/root-collection)
        (is (= #{"/collection/root/read/"}
               (perms))))
      (testing "Should be able to grant non-default namespace Root Collection read perms"
        (perms/grant-collection-read-permissions! group-id (assoc collection/root-collection :namespace "currency"))
        (is (= #{"/collection/root/read/" "/collection/namespace/currency/root/read/"}
               (perms))))
      (testing "Should be able to revoke Root Collection perms (shouldn't affect other namespaces)"
        (perms/revoke-collection-permissions! group-id collection/root-collection)
        (is (= #{"/collection/namespace/currency/root/read/"}
               (perms))))
      (testing "Should be able to grant Root Collection readwrite perms"
        (perms/grant-collection-readwrite-permissions! group-id collection/root-collection)
        (is (= #{"/collection/root/" "/collection/namespace/currency/root/read/"}
               (perms))))
      (testing "Should be able to grant non-default namespace Root Collection readwrite perms"
        (perms/grant-collection-readwrite-permissions! group-id (assoc collection/root-collection :namespace "currency"))
        (is (= #{"/collection/root/" "/collection/namespace/currency/root/read/" "/collection/namespace/currency/root/"}
               (perms))))
      (testing "Should be able to revoke non-default namespace Root Collection perms (shouldn't affect default namespace)"
        (perms/revoke-collection-permissions! group-id (assoc collection/root-collection :namespace "currency"))
        (is (= #{"/collection/root/"}
               (perms)))))))

(deftest grant-revoke-application-permissions-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id}]
    (letfn [(perms []
              (t2/select-fn-set :object :model/Permissions
                                {:where [:and [:= :group_id group-id]
                                         [:like :object "/application/%"]]}))]
      (is (= nil (perms)))
      (doseq [[perm-type perm-path] [[:subscription "/application/subscription/"]
                                     [:monitoring "/application/monitoring/"]
                                     [:setting "/application/setting/"]]]
        (testing (format "Able to grant `%s` permission" (name perm-type))
          (perms/grant-application-permissions! group-id perm-type)
          (is (= (perms)  #{perm-path})))
        (testing (format "Able to revoke `%s` permission" (name perm-type))
          (perms/revoke-application-permissions! group-id perm-type)
          (is (not (= (perms) #{perm-path}))))))))

(deftest maybe-break-out-permission-data-test
  (testing "We can break out a collection permission"
    (are [object m] (= m (select-keys (#'perms/maybe-break-out-permission-data {:object object})
                                      [:collection_id :perm_type :perm_value]))
      "/collection/123/" {:collection_id 123
                          :perm_type :perms/collection-access
                          :perm_value :read-and-write}
      "/collection/123/read/" {:collection_id 123
                               :perm_type :perms/collection-access
                               :perm_value :read}

      ;; We only do this for collection permissions right now.
      "/foo/1234/" {}

      ;; Note that WE DON'T break out the root collection bits at this point. Maybe we will down the road, but we need
      ;; to think about how this works since the collection ID will be `NULL`.
      "/collection/root/" {})))

(deftest cannot-grant-non-subscription-application-permissions-to-tenant-groups
  (mt/with-temp [:model/PermissionsGroup {tenant-group-id :id} {:is_tenant_group true}]
    (testing "Setting and monitoring permissions should still be blocked"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot grant application permission to a tenant group\."
                            (perms/grant-application-permissions! tenant-group-id :setting)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot grant application permission to a tenant group\."
                            (perms/grant-application-permissions! tenant-group-id :monitoring))))
    (testing "Subscription permissions should be allowed"
      (is (nil? (perms/grant-application-permissions! tenant-group-id :subscription))))))

(deftest cannot-grant-collection-permissions-to-tenant-group
  ;; right now, with no tenant collections, you can't grant any permissions on any collection to a tenant group
  (mt/with-temp [:model/PermissionsGroup {tenant-group-id :id} {:is_tenant_group true}
                 :model/Collection {coll-id :id} {:location "/" :type "library-data"}]
    (perms/revoke-collection-permissions! tenant-group-id coll-id)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tenant groups cannot receive access to non-tenant collections\."
                          (perms/grant-collection-read-permissions! tenant-group-id coll-id)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tenant groups cannot have write access to any collections\."
                          (perms/grant-collection-readwrite-permissions! tenant-group-id coll-id)))))

(deftest tenant-group-reads-data-actions-collections-test
  (mt/with-temp [:model/PermissionsGroup {tenant-group-id :id} {:is_tenant_group true}
                 :model/Collection       {folder-id :id}       {:namespace "data-actions"}]
    (let [actions-root (assoc collection/root-collection :namespace "data-actions")
          granted?     #(t2/exists? :model/Permissions
                                    :group_id tenant-group-id
                                    :object (permissions.path/collection-read-path %))]
      (testing "a tenant group may read a data actions folder, so the data apps that list its actions run them"
        (perms/grant-collection-read-permissions! tenant-group-id folder-id)
        (is (granted? folder-id)))
      (testing "and the data actions root"
        (perms/grant-collection-read-permissions! tenant-group-id actions-root)
        (is (granted? actions-root)))
      (testing "but never write there"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tenant groups cannot have write access to any collections\."
                              (perms/grant-collection-readwrite-permissions! tenant-group-id folder-id)))))))

(deftest tenant-group-rows-insert-test
  (mt/with-temp [:model/PermissionsGroup {tenant-group-id :id} {:is_tenant_group true}
                 :model/PermissionsGroup {normal-group-id :id} {}
                 :model/Collection       {coll-id :id}         {}]
    (testing "inserting write access to collection for tenant group is refused with 400"
      (is (=? {:status-code 400}
              (try
                (perms/create-permissions! [{:group_id tenant-group-id :object (format "/collection/%d/" coll-id)}])
                (catch clojure.lang.ExceptionInfo e
                  (ex-data e))))))
    (testing "inserting non-subscription application permission for tenant group is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot grant application permission to a tenant group\."
                            (perms/create-permissions! [{:group_id tenant-group-id :object "/application/setting/"}]))))
    (testing "tenant group may hold subscription application permission and read access"
      (perms/create-permissions! [{:group_id tenant-group-id :object "/application/subscription/"}
                                  {:group_id tenant-group-id :object (format "/collection/%d/read/" coll-id)}])
      (is (= #{"/application/subscription/" (format "/collection/%d/read/" coll-id)}
             (t2/select-fn-set :object :model/Permissions :group_id tenant-group-id))))
    (testing "other groups may hold write access and application permissions"
      (perms/create-permissions! [{:group_id normal-group-id :object (format "/collection/%d/" coll-id)}
                                  {:group_id normal-group-id :object "/application/setting/"}])
      (is (= #{"/application/setting/" (format "/collection/%d/" coll-id)}
             (t2/select-fn-set :object :model/Permissions :group_id normal-group-id
                               :object [:in ["/application/setting/" (format "/collection/%d/" coll-id)]]))))))

(deftest delete-permissions-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Collection       {coll-id :id}  {}]
    (perms/create-permissions! [{:group_id group-id :object (format "/collection/%d/read/" coll-id)}])
    (testing "matching row of Admin group is refused and nothing is deleted"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot create or revoke permissions for the 'Admin' group"
                            (perms/delete-permissions! (t2/select-pks-vec :model/Permissions :group_id [:in [group-id (u/the-id (perms-group/admin))]]))))
      (is (t2/exists? :model/Permissions :group_id group-id))
      (is (t2/exists? :model/Permissions :group_id (u/the-id (perms-group/admin)) :object "/")))
    (testing "rows of other groups are deleted"
      (perms/delete-permissions! (t2/select-pks-vec :model/Permissions :group_id group-id))
      (is (not (t2/exists? :model/Permissions :group_id group-id))))))

(deftest permissions-row-update-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Collection       {coll-id :id}  {}]
    (t2/insert! :model/Permissions {:group_id group-id :object (format "/collection/%d/read/" coll-id)})
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot update a permissions entry"
                          (t2/update! :model/Permissions {:group_id group-id :collection_id coll-id}
                                      {:object (format "/collection/%d/" coll-id)})))))

(deftest cannot-grant-read-or-write-permissions-on-analytics-to-tenant-group
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/PermissionsGroup {tenant-group-id :id} {:is_tenant_group true}
                 :model/PermissionsGroup {normal-group-id :id} {:is_tenant_group false}]
    (mt/with-dynamic-fn-redefs [audit.impl/is-collection-id-audit? (constantly true)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tenant groups cannot receive access to non-tenant collections\."
                            (perms/grant-collection-read-permissions! tenant-group-id coll-id)))
      ;; does not throw - it's not a tenant group
      (perms/grant-collection-read-permissions! normal-group-id coll-id))))

(deftest can-create-use-parent-collection-perms-test
  (testing "can-create? for models using :perms/use-parent-collection-perms checks parent collection write permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection coll {:name "Test Collection"}]
        (testing "can create in collection when user has write permissions"
          (mt/with-temp [:model/PermissionsGroup group {}
                         :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta)
                                                              :group_id (:id group)}]
            (perms/grant-collection-readwrite-permissions! group coll)
            (mt/with-current-user (mt/user->id :rasta)
              (is (true? (mi/can-create? :model/Card {:collection_id (:id coll)}))))))
        (testing "cannot create in collection when user lacks write permissions"
          (mt/with-current-user (mt/user->id :rasta)
            (is (false? (mi/can-create? :model/Card {:collection_id (:id coll)})))))
        (testing "cannot create without collection_id (root collection)"
          (mt/with-current-user (mt/user->id :rasta)
            (is (false? (mi/can-create? :model/Card {})))
            (is (false? (mi/can-create? :model/Card {:collection_id nil})))))))
    (testing "with root collection perms"
      (testing "can create without collection_id (root collection)"
        (mt/with-current-user (mt/user->id :rasta)
          (is (true? (mi/can-create? :model/Card {})))
          (is (true? (mi/can-create? :model/Card {:collection_id nil}))))))))

(deftest ^:parallel can-create-use-parent-collection-perms-dashboard-test
  (testing "can-create? works for dashboards using parent collection permissions"
    (mt/with-temp [:model/Collection coll {:name "Dashboard Collection"}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "admin can create dashboard in any collection"
          (is (true? (mi/can-create? :model/Dashboard {:collection_id (:id coll)}))))
        (testing "admin can create dashboard in root collection"
          (is (true? (mi/can-create? :model/Dashboard {}))))))))

(deftest content-of-a-data-apps-collection-is-admin-only-test
  (testing "Only administrators write what takes its permissions from a collection of the data apps namespace"
    (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}]
      (doseq [model [:model/Dashboard :model/Timeline]
              :let  [instance (t2/instance model {:collection_id collection-id})]]
        (testing model
          (mt/with-test-user :crowberto
            (is (true? (mi/can-write? (t2/hydrate instance :can_write)))))
          (mt/with-test-user :rasta
            (is (false? (mi/can-write? (t2/hydrate instance :can_write))))
            (is (false? (mi/can-read? (t2/hydrate instance :can_read))))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-temp [:model/Collection {c-1 :id} {}
                 :model/Collection {c-2 :id} {}
                 :model/Collection {c-3 :id} {}
                 :model/Collection {c-4 :id} {}
                 :model/Collection {c-5 :id} {}
                 :model/Collection {c-6 :id} {}]
    (mt/with-model-cleanup [:model/PermissionsGroup]
      (let [rows    (fn [n]
                      (let [[group tenant-group] (perms-group/create-permissions-groups!
                                                  [{:name (mt/random-name)} {:name (mt/random-name) :is_tenant_group true}])]
                        (vec (map-indexed (fn [i collection-id]
                                            (if (even? i)
                                              {:group_id (:id group) :object (format "/collection/%d/" collection-id)}
                                              {:group_id (:id tenant-group) :object (format "/collection/%d/read/" collection-id)}))
                                          (take n [c-1 c-2 c-3 c-4 c-5 c-6])))))
            ids     (fn [rows] (t2/select-pks-vec :model/Permissions :group_id [:in (map :group_id rows)]))
            counted (fn [write! n]
                      (let [created (rows n)]
                        (events.tu/statement-count! #(write! created))))]
        (testing "creating Permissions of regular and tenant groups, with write paths a tenant group cannot hold"
          (counted perms/create-permissions! 1)
          (is (= (counted perms/create-permissions! 2) (counted perms/create-permissions! 6))))
        (testing "deleting Permissions"
          (let [delete! (fn [created] (perms/create-permissions! created) (perms/delete-permissions! (ids created)))]
            (counted delete! 1)
            (is (= (counted delete! 2) (counted delete! 6)))))
        (testing "deleting the Permissions of objects"
          (let [delete! (fn [created] (perms/create-permissions! created) (perms/delete-permissions-for-objects! (mapv :object created)))]
            (counted delete! 1)
            (is (= (counted delete! 2) (counted delete! 6)))))))))

(deftest create-permissions!-refuses-worktree-collection-test
  (when config/ee-available?
    (mt/with-temp [:model/PermissionsGroup   {group-id :id}    {}
                   :model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/Collection {collection-id :id} {}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only be granted on a Collection of the default worktree"
                                (perms/create-permissions! [{:group_id group-id
                                                             :object   (format "/collection/%d/" collection-id)}]))))))))
