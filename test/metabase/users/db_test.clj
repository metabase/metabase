(ns metabase.users.db-test
  (:require
   [clojure.test :refer :all]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.users.db :as users.db]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest partitioned-reads-and-deletes-test
  (testing "reads of more users than one partition answer the same"
    (let [user-ids (set (map mt/user->id [:rasta :lucky :crowberto :trashbird]))
          reads    (fn []
                     {:memberships (set (users.db/group-memberships-for-users user-ids))
                      :personal    (set (users.db/user-ids-of-type (vec user-ids) :personal))})
          single   (reads)]
      (is (= user-ids (:personal single)))
      (is (= single (mt/with-partition-size 2 (reads))))))
  (testing "deleting more parameter values than one partition deletes and counts all of them"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (let [user-id    (mt/user->id :rasta)
            parameters (for [parameter-id ["a" "b" "c" "d" "e"]]
                         {:user_id user-id :dashboard_id dashboard-id :parameter_id parameter-id})]
        (users.db/insert-user-parameter-values! (map #(assoc % :value ["x"]) parameters))
        (is (= 5 (mt/with-partition-size 2
                   (users.db/delete-user-parameter-values! parameters))))
        (is (zero? (t2/count :model/UserParameterValue :dashboard_id dashboard-id)))))))

(deftest users-matching-test
  (let [token (u/lower-case-en (mt/random-name))]
    (mt/with-temp [:model/User {amy :id} {:first_name "Amy" :last_name (str "Heron " token)}
                   :model/User {bob :id} {:first_name "bob" :last_name "Smith" :email (str "bob." token "@example.com")}
                   :model/User {cat :id} {:first_name "Cat" :last_name (str "Heron " token) :is_active false}
                   :model/User _         {:first_name "Api" :last_name (str "Key " token) :type :api-key}]
      (mt/with-current-user (mt/user->id :crowberto)
        (testing "the personal Users whose name or email holds the text, ignoring case, also deactivated, by first name"
          (is (= [amy bob cat] (map :id (users.db/users-matching [:id] (u/upper-case-en token) 10)))))
        (testing "at most `limit` of them"
          (is (= [amy bob] (map :id (users.db/users-matching [:id] token 2)))))
        (testing "the given columns"
          (is (= [{:first_name "Amy"}]
                 (map #(into {} %) (users.db/users-matching [:first_name] (str "amy heron " token) 10))))))
      (testing "a sandboxed or impersonated current user matches only their own account"
        (mt/with-current-user cat
          (mt/with-dynamic-fn-redefs [perms/sandboxed-or-impersonated-user? (constantly true)]
            (is (= [cat] (map :id (users.db/users-matching [:id] token 10))))
            (is (= [] (map :id (users.db/users-matching [:id] (str "bob." token) 10))))))))))

(deftest user-group-names-test
  (testing "the names of the groups of a user, in order"
    (mt/with-temp [:model/PermissionsGroup           {zebras :id}    {:name "Zebras"}
                   :model/PermissionsGroup           {aardvarks :id} {:name "Aardvarks"}
                   :model/User                       {user-id :id}   {}
                   :model/PermissionsGroupMembership _               {:user_id user-id :group_id zebras}
                   :model/PermissionsGroupMembership _               {:user_id user-id :group_id aardvarks}]
      (is (= ["Aardvarks" "Zebras"]
             (users.db/user-group-names user-id))))))
