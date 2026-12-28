(ns metabase-enterprise.remote-sync.table-remapping-api-test
  "Tests of the `/api/ee/remote-sync/table-remapping` endpoints."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private url "ee/remote-sync/table-remapping")

(defn- do-with-remapping!
  "Calls `f` in a new worktree in which the table `dev.new_orders` replaces `public.orders`, with the remapping and a
  function like [[mt/user-http-request]] whose requests work in that worktree."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}  {}
                   :model/Table    {orders :id} {:db_id db-id :schema "public" :name "orders"}
                   :model/Table    {new-id :id} {:db_id db-id :schema "dev" :name "new_orders"}]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/RemoteSyncTableRemapping remapping {:from_table_id orders
                                                                  :to_table_id   new-id
                                                                  :creator_id    (mt/user->id :crowberto)}]
          (f remapping
             (fn [user method status path & args]
               (apply mt/user-http-request user method status path
                      (worktree.tu/worktree-request-options worktree-id) args))))))))

(deftest ^:synchronized list-and-delete-test
  (do-with-remapping!
   (fn [{:keys [id from_table_id to_table_id]} request]
     (testing "the tables have their stored names, also the replacement, which the worktree shows as the original"
       (is (=? [{:id              id
                 :database_id     (t2/select-one-fn :db_id :model/Table :id to_table_id)
                 :from_schema     "public"
                 :from_table_name "orders"
                 :to_schema       "dev"
                 :to_table_name   "new_orders"
                 :creator         {:id (mt/user->id :crowberto) :common_name "Crowberto Corv"}
                 :created_at      some?}]
               (request :crowberto :get 200 url))))
     (testing "a remapping without a known creator is listed too"
       (t2/update! :model/RemoteSyncTableRemapping :id id {:creator_id nil})
       (is (=? [{:id id :creator nil}] (request :crowberto :get 200 url))))
     (request :crowberto :delete 204 (str url "/" id))
     (is (= [] (request :crowberto :get 200 url)))
     (is (=? {:name "orders"} (t2/select-one :model/Table :id from_table_id)))
     (request :crowberto :delete 404 (str url "/" id)))))

(deftest ^:synchronized other-worktrees-test
  (testing "the main app neither lists nor deletes the remappings of a worktree"
    (do-with-remapping!
     (fn [{:keys [id]} _request]
       (mdb/with-default-worktree-scope
         (is (= [] (mt/user-http-request :crowberto :get 200 url)))
         (mt/user-http-request :crowberto :delete 404 (str url "/" id)))
       (is (t2/exists? :model/RemoteSyncTableRemapping :id id))))))

(deftest ^:synchronized permissions-test
  (do-with-remapping!
   (fn [{:keys [id]} request]
     (testing "requires the feature"
       (mt/with-premium-features #{}
         (mdb/with-default-worktree-scope
           (mt/user-http-request :crowberto :get 402 url))))
     (testing "requires an admin, and tells others nothing about which remappings exist"
       (request :rasta :get 403 url)
       (doseq [remapping-id [id Integer/MAX_VALUE]]
         (request :rasta :delete 403 (str url "/" remapping-id))))
     (is (t2/exists? :model/RemoteSyncTableRemapping :id id)))))
