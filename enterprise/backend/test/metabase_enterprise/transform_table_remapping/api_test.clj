(ns metabase-enterprise.transform-table-remapping.api-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private url "ee/transform-table-remapping")

(defn- remapping [& {:as overrides}]
  (merge {:database_id     (mt/id)
          :from_schema     "PUBLIC"
          :from_table_name "VENUES"
          :to_schema       "PUBLIC"
          :to_table_name   "CATEGORIES"}
         overrides))

(defn- do-in-worktree!
  "Calls `f` in a new worktree, with a function like [[mt/user-http-request]] whose requests work in that worktree."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:transform-table-remapping}
      (mdb/with-worktree-scope worktree-id
        (f (fn [user method status path & args]
             (apply mt/user-http-request user method status path
                    (worktree.tu/worktree-request-options worktree-id) args)))))))

(deftest ^:synchronized list-and-delete-test
  (do-in-worktree!
   (fn [request]
     (mt/with-temp [:model/TransformTableRemapping {id :id} (remapping :creator_id (mt/user->id :crowberto))
                    :model/TransformTableRemapping _        (remapping :from_table_name "NOT_THERE"
                                                                       :to_table_name "NOT_THERE_EITHER")]
       (is (=? [(remapping :id id, :creator {:id (mt/user->id :crowberto), :common_name "Crowberto Corv"})
                {:from_table_name "NOT_THERE", :creator nil}]
               (request :crowberto :get 200 url)))
       (request :crowberto :delete 204 (str url "/" id))
       (is (=? [{:from_table_name "NOT_THERE"}]
               (request :crowberto :get 200 url)))
       (request :crowberto :delete 404 (str url "/" id))))))

(deftest ^:synchronized list-statements-do-not-grow-test
  (do-in-worktree!
   (fn [request]
     (mt/with-temp [:model/TransformTableRemapping _ (remapping :creator_id (mt/user->id :crowberto))]
       (let [statements #(t2/with-call-count [call-count]
                           (request :crowberto :get 200 url)
                           (call-count))
             one-row    (do (statements) (statements))]
         (mt/with-temp [:model/TransformTableRemapping _ (remapping :from_table_name "USERS" :creator_id (mt/user->id :rasta))
                        :model/TransformTableRemapping _ (remapping :from_table_name "CHECKINS"
                                                                    :creator_id (mt/user->id :lucky))]
           (is (= one-row (statements)))))))))

(deftest ^:synchronized permissions-test
  (do-in-worktree!
   (fn [request]
     (mt/with-temp [:model/TransformTableRemapping {:keys [id]} (remapping)]
       (testing "requires the feature"
         (mt/with-premium-features #{:remote-sync}
           (request :crowberto :get 402 url)))
       (testing "only an admin can choose a worktree"
         (request :rasta :get 403 url)
         (request :rasta :delete 403 (str url "/" id))
         (is (t2/exists? :model/TransformTableRemapping :id id))))))
  (testing "requires an admin in the default worktree too"
    (mt/with-additional-premium-features #{:transform-table-remapping}
      (mt/with-temp [:model/TransformTableRemapping {:keys [id]} (remapping)]
        (mt/user-http-request :rasta :get 403 url)
        (testing "and tells others nothing about which remappings exist"
          (doseq [id [id Integer/MAX_VALUE]]
            (mt/user-http-request :rasta :delete 403 (str url "/" id))))
        (is (t2/exists? :model/TransformTableRemapping :id id))))))

(deftest ^:synchronized worktrees-are-kept-apart-test
  (do-in-worktree!
   (fn [_request]
     (mt/with-temp [:model/TransformTableRemapping {:keys [id]} (remapping)]
       (testing "the default worktree neither lists nor deletes the remappings of others"
         (mdb/with-default-worktree-scope
           (is (= [] (mt/user-http-request :crowberto :get 200 url)))
           (mt/user-http-request :crowberto :delete 404 (str url "/" id))))
       (is (t2/exists? :model/TransformTableRemapping :id id))))))
