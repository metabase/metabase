(ns metabase-enterprise.remote-sync.isolated-schema-test
  "Remote sync leaves out the settings of a Table of a workspace isolation schema, which the app DB sandbox hides from
  every reader but sync, even when they are published into a synced Collection."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase.app-db.core :as mdb]
   [metabase.test :as mt]))

(defn- synced-settings []
  (remote-sync.db/synced-rows :model/TableUserSettings {:library-synced? false :transforms-synced? false}))

(deftest synced-table-user-settings-leave-out-isolated-tables-test
  (mt/with-temp [:model/Collection {coll :id} {:name "Synced" :location "/" :is_remote_synced true}
                 :model/Database   {db :id}   {}
                 :model/Table      {t :id}    {:db_id db :schema "public" :name "orders"}]
    (mdb/with-warehouse-tables
      (mt/with-temp [:model/Table             {h :id} {:db_id db :schema "mb__isolation_x" :name "orders"}
                     :model/TableUserSettings _       {:table_id h :collection_id coll :is_published true}
                     :model/TableUserSettings _       {:table_id t :collection_id coll :is_published true}]
        (mdb/with-default-worktree-scope
          (let [table-ids (set (map :table_id (synced-settings)))]
            (is (contains? table-ids t) "control: the visible Table's settings are synced")
            (is (not (contains? table-ids h))))
          (is (= 1 (count (filter #(contains? #{t h} (:table_id %))
                                  (synced-settings))))))))))
