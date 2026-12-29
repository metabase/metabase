(ns metabase-enterprise.remote-sync.table-remapping-lists-test
  "Tests that lists of Tables leave out the schema for the replacement tables of remote sync worktrees."
  (:require
   [clojure.test :refer :all]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]))

(deftest ^:synchronized lists-leave-out-replacements-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}  {}
                   :model/Table    {orders :id} {:db_id db-id :schema "public" :name "orders"}
                   :model/Table    {other :id}  {:db_id db-id :schema "dev" :name "other"}
                   :model/Table    {new-id :id} {:db_id db-id :schema "dev" :name "new_orders"}
                   :model/Table    {users :id}  {:db_id db-id :schema "public" :name "users"}]
      (let [lists (fn [options]
                    (let [request (fn [path & args]
                                    (apply mt/user-http-request :crowberto :get 200 path (concat options args)))]
                      {:tables   (into #{}
                                       (comp (filter #(= db-id (:db_id %))) (map :id))
                                       (request "table"))
                       :database (into #{}
                                       (comp (filter #(= db-id (:id %))) (mapcat :tables) (map :id))
                                       (:data (request "database" :include "tables")))
                       :metadata (into #{} (map :id) (:tables (request (format "database/%d/metadata" db-id)
                                                                       :include_hidden true)))
                       :schemas  (request (format "database/%d/schemas" db-id))
                       :listed   (into []
                                       (comp (filter #(= db-id (:id %))) (mapcat :schemas))
                                       (:data (request "database" :include "schemas")))}))
            ids   #{orders users}
            all   {:tables (conj ids other new-id), :database (conj ids other new-id), :metadata (conj ids other new-id)
                   :schemas ["dev" "public"], :listed ["dev" "public"]}
            kept  {:tables ids, :database ids, :metadata ids
                   :schemas ["public"], :listed ["public"]}]
        (testing "a schema is listed while it is not the one for replacement tables"
          (is (= all (lists nil)))
          (mt/with-temp-vals-in-db :model/Database db-id
                                   {:settings {:database-transform-table-remapping-enabled false
                                               :database-transform-table-remapping-schema  "dev"}}
            (is (= all (lists nil)))))
        (mt/with-temp-vals-in-db :model/Database db-id {:settings {:database-transform-table-remapping-enabled true
                                                                   :database-transform-table-remapping-schema  "dev"}}
          (testing "a worktree lists neither the schema for replacement tables nor a table in it"
            (is (= kept (lists [(worktree.tu/worktree-request-options worktree-id)]))))
          (testing "and neither does the main app"
            (is (= kept (lists nil)))
            (mt/user-http-request :crowberto :get 404 (format "database/%d/schema/dev" db-id)))
          (testing "a request for such a table itself still finds it"
            (is (=? {:id new-id :name "new_orders"}
                    (mt/user-http-request :crowberto :get 200 (str "table/" new-id))))))))))
