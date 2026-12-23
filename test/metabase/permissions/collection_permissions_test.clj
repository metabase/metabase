(ns metabase.permissions.collection-permissions-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- user-info
  "The `::permissions.schema/collection-user-info` of the test user `user`."
  [user]
  {:user-id          (mt/user->id user)
   :is-superuser?    (= user :crowberto)
   :is-data-analyst? (boolean (t2/select-one-fn :is_data_analyst :model/User :id (mt/user->id user)))})

(def ^:private root-namespaces
  [nil :data-actions :snippets :transforms])

(defn- check-permissions
  "Checks `collection-permissions-for-user` for the test user `user` against `expected` on the Collections and
  `expected-roots` on the root Collections."
  [user expected expected-roots]
  (let [user-info (user-info user)]
    (testing "Collections"
      (is (= expected
             (perms/collection-permissions-for-user user-info (vec (keys expected)) {:root-namespace nil}))))
    (doseq [root-namespace root-namespaces]
      (testing (str "root of " root-namespace)
        (is (= {nil (get expected-roots root-namespace)}
               (perms/collection-permissions-for-user user-info [nil] {:root-namespace root-namespace})))))))

(deftest collection-permissions-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (let [rasta-id    (mt/user->id :rasta)
          personal-id (:id (collection/user->personal-collection rasta-id))]
      (mt/with-temp [:model/Collection {read-id :id}           {}
                     :model/Collection {write-id :id}          {}
                     :model/Collection {none-id :id}           {}
                     :model/Collection {child-id :id}          {:location (str "/" write-id "/")}
                     :model/Collection {archived-id :id}       {:archived true}
                     :model/Collection {transforms-id :id}     {:namespace "transforms"}
                     :model/Collection {personal-child-id :id} {:location (str "/" personal-id "/")}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) read-id)
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) write-id)
        (perms/grant-collection-read-permissions! (perms/all-users-group) child-id)
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) archived-id)
        (let [trash-id    (collection/trash-collection-id)
              user-expect {read-id :read, write-id :read-and-write, none-id :none, child-id :read,
                           archived-id :read-and-write, transforms-id :none, personal-id :read-and-write,
                           personal-child-id :read-and-write, trash-id :read-and-write}
              no-roots    {nil :none, :data-actions :none, :snippets :read-and-write, :transforms :none}]
          (testing "a user"
            (check-permissions :rasta user-expect no-roots))
          (testing "a data analyst"
            (perms.tu/with-data-analyst-role! rasta-id
              (check-permissions :rasta
                                 (assoc user-expect transforms-id :read-and-write)
                                 (assoc no-roots :transforms :read-and-write))))
          (testing "a superuser"
            (check-permissions :crowberto
                               (update-vals user-expect (constantly :read-and-write))
                               (update-vals no-roots (constantly :read-and-write))))
          (testing "with root Collection permissions"
            (perms/grant-collection-readwrite-permissions! (perms/all-users-group) collection/root-collection)
            (mt/with-all-users-permission "/collection/namespace/data-actions/root/read/"
              (check-permissions :rasta user-expect (assoc no-roots nil :read-and-write :data-actions :read)))))))))

(deftest collection-permissions-answer-every-id-asked-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {read-id :id}  {}
                   :model/Collection {write-id :id} {}
                   :model/Collection {none-id :id}  {}]
      (perms/grant-collection-read-permissions! (perms/all-users-group) read-id)
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) write-id)
      (let [rasta-id   (user-info :rasta)
            missing-id (inc (:max (t2/select-one [:model/Collection [[:max :id] :max]])))]
        (testing "every id asked has an entry, repeated ids and ids of no Collection included"
          (is (= {read-id :read, write-id :read-and-write, none-id :none, missing-id :none, nil :none}
                 (perms/collection-permissions-for-user rasta-id
                                                        [read-id write-id none-id read-id missing-id nil nil]
                                                        {:root-namespace nil}))))
        (testing "no ids"
          (is (= {} (perms/collection-permissions-for-user rasta-id [] {:root-namespace nil}))))
        (testing "no user has nothing"
          (is (= {read-id :none, nil :none}
                 (perms/collection-permissions-for-user {:user-id nil :is-superuser? false :is-data-analyst? false}
                                                        [read-id nil]
                                                        {:root-namespace nil}))))
        (testing "no user in a superuser context has everything"
          (is (= {none-id :read-and-write, nil :read-and-write}
                 (perms/collection-permissions-for-user {:user-id nil :is-superuser? true :is-data-analyst? false}
                                                        [none-id nil]
                                                        {:root-namespace nil}))))))))

(deftest collection-permissions-query-count-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {a :id} {}
                   :model/Collection {b :id} {}
                   :model/Collection {c :id} {}]
      (perms/grant-collection-read-permissions! (perms/all-users-group) a)
      (mt/with-current-user (mt/user->id :rasta)
        (testing "many Collections are answered by one permission query, and two cost as much as three"
          (let [queries (fn [ids]
                          (t2/with-call-count [call-count]
                            (perms/collection-permissions-for-user (user-info :rasta) ids {:root-namespace nil})
                            (call-count)))]
            (queries [a])
            (is (= (queries [a b]) (queries [a b c])))
            (testing "and so it is with the root among them"
              (is (= (queries [a b nil]) (queries [a b c nil]))))))))))

(deftest some-collection-permission-for-user-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (testing "a user always writes their personal Collection"
      (is (= :read-and-write (perms/some-collection-permission-for-user (user-info :rasta)))))
    (testing "a superuser writes"
      (is (= :read-and-write (perms/some-collection-permission-for-user (user-info :crowberto)))))))

(deftest collection-permissions-in-a-worktree-test
  (when config/ee-available?
    (testing "in a worktree other than the default one, a user reads every Collection and writes none"
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Collection {child-id :id}      {:location (str "/" collection-id "/")}
                         :model/Collection {transforms-id :id} {:namespace "transforms"}]
            (let [ids       [collection-id child-id transforms-id]
                  all       #(zipmap ids (repeat %))
                  all-roots #(zipmap root-namespaces (repeat %))
                  listed    (fn [user permission-level]
                              (t2/select-pks-set :model/Collection
                                                 {:where [:and
                                                          [:in :id ids]
                                                          (perms/visible-collections-filter-clause
                                                           :collection.id (user-info user)
                                                           {:root-namespace nil, :permission-level permission-level})]}))]
              (perms.tu/with-data-analyst-role! (mt/user->id :rasta)
                (check-permissions :rasta (all :read) (all-roots :read)))
              (check-permissions :rasta (all :read) (all-roots :read))
              (check-permissions :crowberto (all :read-and-write) (all-roots :read-and-write))
              (is (= (set ids) (listed :rasta :read)))
              (is (empty? (listed :rasta :write)))
              (is (= (set ids) (listed :crowberto :write)))
              (is (= :read (perms/some-collection-permission-for-user (user-info :rasta))))
              (testing "but the answer for several users is what their groups hold, as they don't work there"
                (is (= {(mt/user->id :rasta) (all :none)}
                       (perms/collection-permissions-for-users [(user-info :rasta)] ids {:root-namespace nil})))))))))))
