(ns metabase-enterprise.table-remapping.api-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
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

(deftest ^:synchronized create-list-delete-test
  (mt/with-premium-features #{:table-remapping}
    (mt/with-model-cleanup [:model/TableRemapping]
      (let [created (mt/user-http-request :crowberto :post 200 url (body))]
        (is (=? (assoc (body)
                       :creator {:id (mt/user->id :crowberto), :common_name "Crowberto Corv"})
                created))
        (testing "neither table has to exist"
          (mt/user-http-request :crowberto :post 200 url
                                (body :from_table_name "NOT_THERE" :to_table_name "NOT_THERE_EITHER")))
        (is (=? [created {:from_table_name "NOT_THERE"}]
                (mt/user-http-request :crowberto :get 200 url)))
        (mt/user-http-request :crowberto :delete 204 (str url "/" (:id created)))
        (is (=? [{:from_table_name "NOT_THERE"}]
                (mt/user-http-request :crowberto :get 200 url)))
        (mt/user-http-request :crowberto :delete 404 (str url "/" (:id created)))))))

(deftest ^:synchronized permissions-test
  (mt/with-temp [:model/TableRemapping {:keys [id]} (body)]
    (testing "requires the feature"
      (mt/with-premium-features #{}
        (mt/user-http-request :crowberto :get 402 url)))
    (testing "requires an admin"
      (mt/with-premium-features #{:table-remapping}
        (mt/user-http-request :rasta :get 403 url)
        (mt/user-http-request :rasta :post 403 url (body :from_table_name "USERS"))
        (mt/user-http-request :rasta :delete 403 (str url "/" id))
        (is (t2/exists? :model/TableRemapping :id id))))))

(deftest ^:synchronized refused-remappings-test
  (mt/with-premium-features #{:table-remapping}
    (mt/with-temp [:model/TableRemapping _ (body)
                   :model/Database {mongo-id :id} {:engine :mongo}]
      (are [message overrides] (= message (mt/user-http-request :crowberto :post 400 url (merge (body) overrides)))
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
                 (mt/user-http-request :crowberto :post 400 url (body :from_table_name "USERS")))))))))

(deftest ^:synchronized worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:table-remapping}
      (mt/with-temp [:model/TableRemapping _ (body)]
        (let [options (worktree.tu/worktree-request-options worktree-id)]
          (is (= [] (mt/user-http-request :crowberto :get 200 url options)))
          (testing "a worktree can remap a table that the main app remaps"
            (is (=? {:id pos-int?} (mt/user-http-request :crowberto :post 200 url options (body)))))
          (is (= 1 (mdb/with-worktree-scope worktree-id (t2/count :model/TableRemapping)))))))))

(deftest ^:synchronized statements-do-not-grow-test
  (letfn [(rows [n]
            (for [i (range n)]
              (body :from_table_name (str "ORIGINAL_" i) :to_table_name (str "REPLACEMENT_" i))))
          (statements [n]
            (let [ids (atom nil)]
              [(events.tu/statement-count! #(reset! ids (map :id (table-remapping/create-table-remappings! (rows n)))))
               (events.tu/statement-count! #(doall (t2/hydrate (t2/select :model/TableRemapping :id [:in @ids])
                                                               :creator)))
               (events.tu/statement-count! #(table-remapping/delete-table-remappings! @ids))]))]
    (statements 1)
    (is (= (statements 2) (statements 20)))))
