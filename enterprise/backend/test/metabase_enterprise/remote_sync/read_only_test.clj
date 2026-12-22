(ns metabase-enterprise.remote-sync.read-only-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private url "file:///tmp/remote-sync-read-only-test")

(deftest read-only-test
  (mt/with-premium-features #{:remote-sync}
    (testing "remote sync is off without a repository"
      (mt/with-temporary-setting-values [git-sync-url nil]
        (is (false? (remote-sync/current-worktree-read-only?)))))
    (testing "read-only instance syncs from the remote"
      (remote-sync.tu/with-remote-sync [url :read-only]
        (is (true? (remote-sync/current-worktree-read-only?)))))
    (testing "read-write instance pushes to the remote"
      (remote-sync.tu/with-remote-sync [url :read-write]
        (is (false? (remote-sync/current-worktree-read-only?)))))
    (testing "read-write instance with read-only synced branch keeps only main app read-only"
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temporary-setting-values [git-sync-branch-read-only true]
          (is (true? (remote-sync/current-worktree-read-only?)))
          (is (true? (remote-sync/worktrees-enabled?)))
          (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "feature"}]
            (mdb/with-worktree-scope worktree-id
              (is (false? (remote-sync/current-worktree-read-only?))))))))
    (testing "read-write instance with read-only worktrees keeps only worktrees read-only"
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temporary-setting-values [git-sync-worktrees-read-only true]
          (is (false? (remote-sync/current-worktree-read-only?)))
          (is (true? (remote-sync/worktrees-enabled?)))
          (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "feature"}]
            (mdb/with-worktree-scope worktree-id
              (is (true? (remote-sync/current-worktree-read-only?))))))))
    (testing "read-only instance works in no worktree, whatever its synced branch"
      (remote-sync.tu/with-remote-sync [url :read-only]
        (doseq [branch-read-only? [false true]]
          (mt/with-temporary-setting-values [git-sync-branch-read-only branch-read-only?]
            (is (false? (remote-sync/worktrees-enabled?)))))))
    (testing "type other than read-write from environment variable reads as read-only"
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temp-env-var-value! [mb-git-sync-type "production"]
          (is (= :read-only (remote-sync.settings/git-sync-type)))
          (is (true? (remote-sync/current-worktree-read-only?))))))))

(deftest can-write-test
  (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                 :model/Collection unsynced {:name "Unsynced" :location "/"}
                 :model/Card       card     {:name "Synced card" :collection_id (:id synced)}
                 :model/Card       other    {:name "Unsynced card" :collection_id (:id unsynced)}]
    (let [writable-ids #(into #{}
                              (comp (filter mi/can-write?) (map :id))
                              (t2/hydrate [card other] :can_write))]
      (mt/with-test-user :crowberto
        (testing "on read-only instance, synced rows can't be written"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (is (= #{(:id other)} (writable-ids)))))
        (testing "on read-write instance, every row can be written"
          (remote-sync.tu/with-remote-sync [url :read-write]
            (is (= #{(:id card) (:id other)} (writable-ids)))))))))

(deftest synced-changes-test
  (mt/with-temp [:model/Card card {:name "Card"}]
    (testing "changes to exported columns are synced changes"
      (is (true? (remote-sync/synced-changes? :model/Card card {:name "Renamed"}))))
    (testing "changes that keep exported columns as they are, or change other columns, are not"
      (is (false? (remote-sync/synced-changes? :model/Card card {:name "Card"})))
      (is (false? (remote-sync/synced-changes? :model/Card card {:view_count 10}))))))

(deftest create-synced-collection-test
  (let [create! (fn [user status body]
                  (mt/user-http-request user :post status "collection" (merge {:name "Official"} body)))]
    (mt/with-model-cleanup [:model/Collection]
      (mt/with-premium-features #{:remote-sync}
        (remote-sync.tu/with-remote-sync [url :read-write]
          (testing "an admin creates a synced collection in the root"
            (let [{:keys [id]} (create! :crowberto 200 {:is_remote_synced true})]
              (is (=? {:is_remote_synced true :location "/"}
                      (t2/select-one :model/Collection :id id)))))
          (testing "a collection that doesn't ask to be synced is not"
            (let [{:keys [id]} (create! :crowberto 200 {})]
              (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id id)))))
          (testing "anyone who can write the parent repeats the default value, and null is stored as the default"
            (doseq [user  [:crowberto :rasta]
                    value [false nil]]
              (let [{:keys [id]} (create! user 200 {:is_remote_synced value})]
                (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id id))))))
          (testing "a synced collection can't be in a collection that isn't synced"
            (mt/with-temp [:model/Collection unsynced {:name "Unsynced" :location "/"}]
              (is (=? {:errors {:location string?}}
                      (create! :crowberto 400 {:is_remote_synced true :parent_id (:id unsynced)})))))
          (testing "only an admin sets whether a collection is synced"
            (create! :rasta 200 {})
            (create! :rasta 403 {:is_remote_synced true})))
        (testing "no synced collection is created on a read-only instance"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (create! :crowberto 200 {})
            (create! :crowberto 403 {:is_remote_synced true})))))))

(deftest update-synced-flag-test
  (mt/with-temp [:model/Collection collection {:name "Unsynced" :is_remote_synced false :location "/"}]
    (let [can-update? #(mi/can-update? (t2/hydrate collection :can_write) {:is_remote_synced %})]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (testing "only an admin changes whether a collection is synced"
          (mt/with-test-user :crowberto
            (is (true? (can-update? true))))
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-temp [:model/PermissionsGroup           group {}
                           :model/PermissionsGroupMembership _     {:user_id (mt/user->id :rasta) :group_id (:id group)}]
              (perms/grant-collection-readwrite-permissions! group collection)
              (mt/with-test-user :rasta
                (is (false? (can-update? true)))
                (testing "but anyone who can write it repeats the stored value"
                  (is (true? (can-update? false)))))))))
      (testing "no collection becomes synced on a read-only instance"
        (remote-sync.tu/with-remote-sync [url :read-only]
          (mt/with-test-user :crowberto
            (is (false? (can-update? true)))))))))

(deftest transform-tag-create-test
  (testing "transform tags can't be created on read-only instance"
    (remote-sync.tu/with-remote-sync [url :read-only]
      (mt/with-test-user :crowberto
        (is (false? (mi/can-create? :model/TransformTag {:name "New tag"})))))
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-test-user :crowberto
        (is (true? (mi/can-create? :model/TransformTag {:name "New tag"})))))))

(deftest api-test
  (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                 :model/Collection unsynced {:name "Unsynced" :location "/"}
                 :model/Card       card     {:name "Synced card" :collection_id (:id synced)}
                 :model/Card       other    {:name "Unsynced card" :collection_id (:id unsynced)}]
    (remote-sync.tu/with-remote-sync [url :read-only]
      (testing "synced content can't be changed or deleted through the API"
        (mt/user-http-request :crowberto :put 403 (str "card/" (:id card)) {:name "Renamed"})
        (mt/user-http-request :crowberto :delete 403 (str "card/" (:id card)))
        (mt/user-http-request :crowberto :post 403 "card"
                              {:name                   "New card"
                               :display                "table"
                               :visualization_settings {}
                               :collection_id          (:id synced)
                               :dataset_query          (let [mp (mt/metadata-provider)]
                                                         (lib/query mp (lib.metadata/table mp (mt/id :venues))))})
        (is (= "Synced card" (t2/select-one-fn :name :model/Card :id (:id card)))))
      (testing "unsynced content can be changed"
        (mt/user-http-request :crowberto :put 200 (str "card/" (:id other)) {:name "Renamed"})
        (is (= "Renamed" (t2/select-one-fn :name :model/Card :id (:id other))))))))

(deftest always-synced-namespace-root-test
  (collections.tu/with-library-synced
    (mt/with-model-cleanup [:model/Collection]
      (let [root-can-write #(:can_write (apply mt/user-http-request :crowberto :get 200 "collection/root"
                                               (when % [:namespace %])))
            create-folder  #(mt/user-http-request :crowberto :post %1 "collection"
                                                  (cond-> {:name "New folder"} %2 (assoc :namespace %2)))]
        (doseq [collection-namespace ["transforms" "snippets" "data-actions" "data-apps"]]
          (testing (str "the root of the " collection-namespace " namespace")
            (testing "is read-only where synced content is read-only"
              (remote-sync.tu/with-remote-sync [url :read-only]
                (is (false? (root-can-write collection-namespace)))
                (create-folder 403 collection-namespace)))
            (testing "is writable where synced content can be changed"
              (remote-sync.tu/with-remote-sync [url :read-write]
                (is (true? (root-can-write collection-namespace)))
                (create-folder 200 collection-namespace)))))
        (testing "the root of the default namespace stays writable where synced content is read-only"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (is (true? (root-can-write nil)))
            (create-folder 200 nil)))))))

(deftest content-writable-collection-ids-always-synced-namespace-root-test
  (collections.tu/with-library-synced
    (mt/with-test-user :crowberto
      (let [root-can-write #(:can_write (apply mt/user-http-request :crowberto :get 200 "collection/root"
                                               (when % [:namespace %])))
            root-writable? #(contains? (collection/content-writable-collection-ids
                                        [nil] {:root-namespace (some-> % keyword)})
                                       nil)]
        (doseq [collection-namespace ["transforms" "snippets" "data-actions" "data-apps"]]
          (testing (str "the root of the " collection-namespace " namespace")
            (testing "is not among the content-writable ids where synced content is read-only, as its can_write says"
              (remote-sync.tu/with-remote-sync [url :read-only]
                (is (false? (root-can-write collection-namespace)))
                (is (false? (root-writable? collection-namespace)))))
            (testing "is among them where synced content can be changed"
              (remote-sync.tu/with-remote-sync [url :read-write]
                (is (true? (root-can-write collection-namespace)))
                (is (true? (root-writable? collection-namespace)))))))
        (testing "the root of the default namespace stays among them where synced content is read-only"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (is (true? (root-can-write nil)))
            (is (true? (root-writable? nil)))))))))

(deftest library-api-test
  (collections.tu/with-library-synced
    (remote-sync.tu/with-remote-sync [url :read-only]
      (testing "glossary entries can't be created while the Library is synced"
        (mt/user-http-request :crowberto :post 403 "glossary" {:term "Term" :definition "Definition"})))))

(deftest built-in-rows-test
  (let [daily (t2/select-one :model/TransformTag :built_in_type "daily")]
    (mt/with-test-user :crowberto
      (testing "on read-only instance, built-in rows can't be written, though they are not synced"
        (remote-sync.tu/with-remote-sync [url :read-only]
          (is (false? (mi/can-write? (t2/hydrate daily :can_write))))))
      (testing "on read-write instance, they can"
        (remote-sync.tu/with-remote-sync [url :read-write]
          (is (true? (mi/can-write? (t2/hydrate daily :can_write)))))))))

(deftest archived-synced-content-stays-read-only-test
  (collections.tu/with-library-synced
    (mt/with-temp [:model/Collection         synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Collection         archived {:name             "Archived child"
                                                       :location         (str "/" (:id synced) "/")
                                                       :is_remote_synced true
                                                       :archived         true}
                   :model/Card               card     {:name "Card in archived child" :collection_id (:id archived)
                                                       :archived true :archived_directly false}
                   :model/NativeQuerySnippet snippet  {:name "Archived snippet" :content "1" :archived true}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "on read-only instance, archived content that unarchiving would sync can't be written"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (is (false? (mi/can-write? (t2/hydrate archived :can_write))))
            (is (false? (mi/can-write? (t2/hydrate card :can_write))))
            (is (false? (mi/can-write? (t2/hydrate snippet :can_write))))
            (is (false? (mi/can-update? (t2/hydrate snippet :can_write) {:archived false})))))
        (testing "on read-write instance, it can"
          (remote-sync.tu/with-remote-sync [url :read-write]
            (is (true? (mi/can-write? (t2/hydrate archived :can_write))))
            (is (true? (mi/can-write? (t2/hydrate card :can_write))))
            (is (true? (mi/can-update? (t2/hydrate snippet :can_write) {:archived false})))))))))

(deftest table-write-check-loads-publication-columns-test
  (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                 :model/Database   db        {}
                 :model/Table      published {:db_id (:id db)}
                 :model/TableUserSettings _ {:table_id (:id published) :is_published true :collection_id (:id synced)}
                 :model/Table      plain     {:db_id (:id db)}]
    (let [partial-row #(t2/instance :model/Table {:id (:id %) :db_id (:db_id %)})
          writable-ids #(into #{}
                              (comp (filter mi/can-write?) (map :id))
                              (t2/hydrate [(partial-row published) (partial-row plain)] :can_write))]
      (mt/with-test-user :crowberto
        (testing "on read-only instance, Table published into synced Collection can't be written"
          (remote-sync.tu/with-remote-sync [url :read-only]
            (is (= #{(:id plain)} (writable-ids)))))
        (testing "on read-write instance, both can be written"
          (remote-sync.tu/with-remote-sync [url :read-write]
            (is (= #{(:id published) (:id plain)} (writable-ids)))))))))
