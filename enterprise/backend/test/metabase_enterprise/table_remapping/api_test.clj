(ns metabase-enterprise.table-remapping.api-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private url "ee/table-remapping")

(defn- body [& {:as overrides}]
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
    (mt/with-additional-premium-features #{:table-remapping}
      (mdb/with-worktree-scope worktree-id
        (f (fn [user method status path & args]
             (apply mt/user-http-request user method status path
                    (worktree.tu/worktree-request-options worktree-id) args)))))))

(deftest ^:synchronized create-list-delete-test
  (do-in-worktree!
   (fn [request]
     (let [created (request :crowberto :post 200 url (body))]
       (is (=? (assoc (body)
                      :creator {:id (mt/user->id :crowberto), :common_name "Crowberto Corv"})
               created))
       (testing "neither table has to exist"
         (request :crowberto :post 200 url (body :from_table_name "NOT_THERE" :to_table_name "NOT_THERE_EITHER")))
       (is (=? [created {:from_table_name "NOT_THERE"}]
               (request :crowberto :get 200 url)))
       (request :crowberto :delete 204 (str url "/" (:id created)))
       (is (=? [{:from_table_name "NOT_THERE"}]
               (request :crowberto :get 200 url)))
       (request :crowberto :delete 404 (str url "/" (:id created)))))))

(deftest ^:synchronized permissions-test
  (do-in-worktree!
   (fn [request]
     (mt/with-temp [:model/TableRemapping {:keys [id]} (body)]
       (testing "requires the feature"
         (mt/with-premium-features #{:remote-sync}
           (request :crowberto :get 402 url)))
       (testing "requires an admin"
         (request :rasta :get 403 url)
         (request :rasta :post 403 url (body :from_table_name "USERS"))
         (request :rasta :delete 403 (str url "/" id))
         (is (t2/exists? :model/TableRemapping :id id)))))))

(deftest ^:synchronized refused-remappings-test
  (do-in-worktree!
   (fn [request]
     (mt/with-temp [:model/TableRemapping _ (body)
                    :model/Database {mongo-id :id} {:engine :mongo}]
       (are [message overrides] (= message (request :crowberto :post 400 url (merge (body) overrides)))
         "A table can't replace itself."
         {:from_table_name "USERS" :to_table_name "USERS"}

         "PUBLIC.VENUES already has a remapping."
         {:to_table_name "USERS"}

         "PUBLIC.CATEGORIES already replaces another table."
         {:from_table_name "CATEGORIES" :to_table_name "USERS"}

         "PUBLIC.VENUES has a remapping, so it can't replace another table."
         {:from_table_name "USERS" :to_table_name "VENUES"}

         "Choose the schema of each table."
         {:from_table_name "USERS" :to_schema nil}

         "Tables can only be remapped in a SQL database."
         {:database_id mongo-id})
       (testing "in a database with routing"
         (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db"}]
           (is (= "Tables can't be remapped in a database with database routing."
                  (request :crowberto :post 400 url (body :from_table_name "USERS"))))))))))

(deftest ^:synchronized default-worktree-test
  (do-in-worktree!
   (fn [_request]
     (mt/with-temp [:model/TableRemapping _ (body)]
       (mdb/with-default-worktree-scope
         (testing "the default worktree does not list the remappings of others"
           (is (= [] (mt/user-http-request :crowberto :get 200 url))))
         (testing "and can't have its own"
           (is (= "Tables can only be remapped in a worktree."
                  (mt/user-http-request :crowberto :post 400 url (body))))))))))
