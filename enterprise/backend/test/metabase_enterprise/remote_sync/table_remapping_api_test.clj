(ns metabase-enterprise.remote-sync.table-remapping-api-test
  "Tests of the `/api/ee/remote-sync/table-remapping` endpoint."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private url "ee/remote-sync/table-remapping")

(defn- remapping-of
  "The columns of a remapping of the Database `db-id` in which `mb__isolation.feature_<table-name>` replaces
  `public.<table-name>`."
  [db-id table-name]
  {:database_id     db-id
   :from_schema     "public"
   :from_table_name table-name
   :to_schema       "mb__isolation"
   :to_table_name   (str "feature_" table-name)})

(defn- do-with-remapping!
  "Calls `f` in a new worktree in which the table `mb__isolation.feature_orders` replaces `public.orders`,
  with the remapping and a function like [[mt/user-http-request]] whose requests work in that worktree."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {:name "Warehouse"}]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/RemoteSyncTableRemapping remapping (assoc (remapping-of db-id "orders")
                                                                        :creator_id (mt/user->id :crowberto))]
          (f remapping
             (fn [user method status path & args]
               (apply mt/user-http-request user method status path
                      (worktree.tu/worktree-request-options worktree-id) args))))))))

(deftest ^:synchronized list-test
  (do-with-remapping!
   (fn [{:keys [id], database-id :database_id} request]
     (testing "a remapping has the names of its tables, its database and its creator"
       (is (=? [{:id              id
                 :database_id     database-id
                 :database        {:id database-id :name "Warehouse"}
                 :from_schema     "public"
                 :from_table_name "orders"
                 :to_schema       "mb__isolation"
                 :to_table_name   "feature_orders"
                 :creator         {:id (mt/user->id :crowberto) :common_name "Crowberto Corv"}
                 :created_at      some?}]
               (request :crowberto :get 200 url)))))))

(deftest ^:synchronized list-database-keys-test
  (testing "the database of a remapping has only its id and name, without its connection details"
    (do-with-remapping!
     (fn [_remapping request]
       (is (= [#{:id :name}] (map (comp set keys :database) (request :crowberto :get 200 url))))))))

(deftest ^:synchronized list-without-creator-test
  (testing "a remapping without a known creator is listed too"
    (do-with-remapping!
     (fn [{:keys [id]} request]
       (t2/update! (t2/table-name :model/RemoteSyncTableRemapping) :id id {:creator_id nil})
       (is (=? [{:id id :creator nil}] (request :crowberto :get 200 url)))))))

(deftest ^:synchronized list-creator-without-names-test
  (testing "a remapping whose creator is deactivated and has no names is listed with the creator"
    (mt/with-temp [:model/User {user-id :id, email :email} {:first_name nil, :last_name nil, :is_active false}]
      (do-with-remapping!
       (fn [{database-id :database_id} request]
         (mt/with-temp [:model/RemoteSyncTableRemapping _ (assoc (remapping-of database-id "tickets")
                                                                 :creator_id user-id)]
           (is (=? [{} {:creator {:id user-id :email email :first_name nil :last_name nil}}]
                   (request :crowberto :get 200 url)))))))))

(deftest ^:synchronized main-app-test
  (testing "the main app does not list the remappings of a worktree"
    (do-with-remapping!
     (fn [_remapping _request]
       (mdb/with-default-worktree-scope
         (is (= [] (mt/user-http-request :crowberto :get 200 url))))))))

(deftest ^:synchronized other-worktree-test
  (testing "a worktree does not list the remappings of another worktree"
    (do-with-remapping!
     (fn [_remapping _request]
       (worktree.tu/with-worktree [other-worktree-id]
         (is (= [] (mt/user-http-request :crowberto :get 200 url
                                         (worktree.tu/worktree-request-options other-worktree-id)))))))))

(deftest ^:synchronized feature-test
  (testing "requires the feature"
    (do-with-remapping!
     (fn [_remapping _request]
       (mt/with-premium-features #{}
         (mdb/with-default-worktree-scope
           (mt/user-http-request :crowberto :get 402 url)))))))

(deftest ^:synchronized permissions-test
  (testing "requires an admin"
    (do-with-remapping!
     (fn [_remapping _request]
       ;; without the worktree header, which the middleware refuses for a non-admin before the endpoint runs
       (mdb/with-default-worktree-scope
         (is (= "You don't have permissions to do that."
                (mt/user-http-request :rasta :get 403 url))))))))

(deftest ^:synchronized list-order-test
  (testing "the list is by ascending id"
    (do-with-remapping!
     (fn [{:keys [id], database-id :database_id} request]
       (mt/with-temp [:model/RemoteSyncTableRemapping {later-id :id} (remapping-of database-id "tickets")]
         (is (< id later-id))
         ;; so PostgreSQL returns the first one last when a query has no order
         (t2/update! (t2/table-name :model/RemoteSyncTableRemapping) :id id {:creator_id nil})
         (is (= [id later-id] (map :id (request :crowberto :get 200 url)))))))))

(deftest ^:synchronized list-statement-count-test
  (testing "the list issues the same number of statements for one remapping as for three"
    (do-with-remapping!
     (fn [{database-id :database_id} request]
       (let [statements #(t2/with-call-count [call-count]
                           (request :crowberto :get 200 url)
                           (call-count))
             ;; discarded: the first request also logs the user in and fills caches
             _          (statements)
             one        (statements)]
         (mt/with-temp [:model/Database {other-database-id :id} {}
                        :model/RemoteSyncTableRemapping _ (assoc (remapping-of database-id "tickets")
                                                                 :creator_id (mt/user->id :rasta))
                        :model/RemoteSyncTableRemapping _ (assoc (remapping-of other-database-id "labels")
                                                                 :creator_id (mt/user->id :lucky))]
           (is (= 3 (count (request :crowberto :get 200 url))))
           (is (= one (statements)))))))))
