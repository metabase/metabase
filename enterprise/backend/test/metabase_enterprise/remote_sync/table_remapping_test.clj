(ns metabase-enterprise.remote-sync.table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:synchronized worktree-views-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}      {}
                   :model/Table    {orders :id}     {:db_id db-id :schema "public" :name "orders" :display_name "All orders"}
                   :model/Table    {new-orders :id} {:db_id db-id :schema "dev" :name "feature_orders"}
                   :model/Table    {items :id}      {:db_id db-id :schema "public" :name "items"}
                   :model/Field    {orders-id :id}  {:table_id orders :name "id"}
                   :model/Field    {new-id :id}     {:table_id new-orders :name "id"}
                   :model/Field    {item-order :id} {:table_id items :name "order_id" :fk_target_field_id orders-id}]
      (let [fields  (fn [] (t2/select-pks-set :model/Field :id [:in [orders-id new-id item-order]]))
            tables  (fn []
                      (into {} (map (juxt :id (juxt :schema :name :display_name)))
                            (t2/select :model/Table :db_id db-id)))
            stored  {orders     ["public" "orders" "All orders"]
                     new-orders ["dev" "feature_orders" "Feature Orders"]
                     items      ["public" "items" "Items"]}]
        (mdb/with-worktree-scope worktree-id
          (remote-sync-table-remapping/create-remote-sync-table-remapping!
           {:from_table_id orders :to_table_id new-orders})
          (testing "the replacement has the schema and names of the original, which the worktree leaves out"
            (is (= {new-orders ["public" "orders" "All orders"]
                    items      ["public" "items" "Items"]}
                   (tables)))
            (is (= new-orders (t2/select-one-pk :model/Table :db_id db-id :schema "public" :name "orders")))
            (is (nil? (t2/select-one :model/Table :id orders)))
            (is (nil? (t2/select-one :model/Table :db_id db-id :schema "dev" :name "feature_orders"))))
          (testing "the worktree gets the fields of the replacement, and not those of the original"
            (is (= #{new-id item-order} (fields))))
          (testing "a foreign key keeps its stored target"
            (is (= orders-id (t2/select-one-fn :fk_target_field_id :model/Field :id item-order))))
          (testing "a name that a user set in the worktree wins"
            (t2/insert! :model/TableUserSettings {:table_id new-orders :display_name "New orders"})
            (is (= "New orders" (t2/select-one-fn :display_name :model/Table :id new-orders)))))
        (testing "the stored rows are all tables, under their own names"
          (is (= stored (tables)))
          (is (= #{orders-id new-id item-order} (fields))))
        (testing "a person in the main app doesn't find the replacement"
          (mdb/with-main-app-scope
            (is (= (dissoc stored new-orders) (tables)))
            (is (nil? (t2/select-one :model/Table :id new-orders)))
            (is (= #{orders-id item-order} (fields)))))
        (testing "and neither does another worktree"
          (mt/with-temp [:model/RemoteSyncWorktree {other-worktree-id :id} {:branch "other-branch"}]
            (mdb/with-worktree-scope other-worktree-id
              (is (= (dissoc stored new-orders) (tables)))
              (is (= #{orders-id item-order} (fields))))))))))

(deftest ^:synchronized cached-metadata-is-kept-apart-test
  (testing "a request that works in a worktree and in the main app, as one that starts a sync, caches the metadata of each"
    (worktree.tu/with-worktree [worktree-id]
      (let [venues     (mt/id :venues)
            categories (mt/id :categories)
            table-name #(:name (lib.metadata/table (lib-be/application-database-metadata-provider (mt/id)) categories))]
        (mdb/with-worktree-scope worktree-id
          (remote-sync-table-remapping/create-remote-sync-table-remapping!
           {:from_table_id venues :to_table_id categories})
          (lib-be/with-metadata-provider-cache
            (is (= ["VENUES" "CATEGORIES" "VENUES"]
                   [(table-name) (mdb/with-default-worktree-scope (table-name)) (table-name)]))))))))

(deftest ^:synchronized sync-table-from-worktree-test
  (testing "a sync of a replacement that starts in a worktree reads the stored table, not the original that it shows"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp-copy-of-db
        (let [venues     (mt/id :venues)
              categories (mt/id :categories)
              fields     #(t2/select-fn-set :name :model/Field :table_id categories :active true)
              stored     (fields)]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id venues :to_table_id categories})
            (let [replacement (t2/select-one :model/Table :id categories)]
              (is (= "VENUES" (:name replacement)))
              (sync/sync-table! replacement)))
          (is (= stored (fields))))))))

(deftest ^:synchronized main-app-requests-test
  (testing "a request of the main app doesn't find the replacement of a worktree, by id or in a list"
    (mt/with-premium-features #{:remote-sync}
      (worktree.tu/with-worktree [worktree-id]
        (mt/with-temp [:model/Database {db-id :id}       {}
                       :model/Table    {original :id}    {:db_id db-id :schema "public" :name "orders"}
                       :model/Table    {replacement :id} {:db_id db-id :schema "dev" :name "feature_orders"}]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id original :to_table_id replacement}))
          (let [worktree (worktree.tu/worktree-request-options worktree-id)
                table-ids (fn [& options]
                            (into #{} (map :id)
                                  (:tables (apply mt/user-http-request :crowberto :get 200
                                                  (str "database/" db-id "?include=tables") options))))]
            (is (= #{original} (table-ids)))
            (mt/user-http-request :crowberto :get 404 (str "table/" replacement))
            (testing "the worktree finds it in place of the original"
              (is (= #{replacement} (table-ids worktree)))
              (is (=? {:schema "public" :name "orders"}
                      (mt/user-http-request :crowberto :get 200 (str "table/" replacement) worktree))))))))))

(deftest ^:synchronized main-app-edits-reach-stored-rows-test
  (testing "while another worktree exists, an edit in the main app is written to the stored Table and Field"
    (mt/with-premium-features #{:remote-sync}
      (worktree.tu/with-worktree [_worktree-id]
        (mt/with-temp [:model/Database {db-id :id}    {}
                       :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders"}
                       :model/Field    {field-id :id} {:table_id table-id :name "total"}]
          (mt/user-http-request :crowberto :put 200 (str "table/" table-id) {:description "All orders"})
          (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:visibility_type "sensitive"})
          (mdb/with-default-worktree-scope
            (is (= "All orders" (t2/select-one-fn :description :model/Table :id table-id)))
            (is (= :sensitive (t2/select-one-fn :visibility_type :model/Field :id field-id)))))))))

(deftest ^:synchronized sync-from-worktree-test
  (testing "a sync that starts in a worktree reads the stored tables under their own names, and no worktree's settings"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp-copy-of-db
        (let [db-id       (mt/id)
              venues      (mt/id :venues)
              categories  (mt/id :categories)
              category-id (mt/id :categories :name)
              names       #(t2/select-pk->fn :name :model/Table :db_id db-id)
              stored      (names)]
          (mdb/with-worktree-scope worktree-id
            (remote-sync-table-remapping/create-remote-sync-table-remapping!
             {:from_table_id venues :to_table_id categories})
            (t2/insert! :model/FieldUserSettings
                        {:field_id category-id :semantic_type :type/Category :semantic_type_set true}))
          (t2/update! :model/Table :id [:in [venues categories]] {:active false})
          (t2/update! :model/Field :id category-id {:base_type :type/Integer})
          (mdb/with-worktree-scope worktree-id
            (sync/sync-database! db-id {:scan :schema}))
          (is (= stored (names)))
          (is (= {venues true, categories true}
                 (t2/select-pk->fn :active :model/Table :id [:in [venues categories]])))
          (is (= :type/Text (t2/select-one-fn :base_type :model/Field :id category-id))))))))
