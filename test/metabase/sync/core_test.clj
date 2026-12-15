(ns metabase.sync.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.sync :as sync.sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest sync-runs-in-main-app-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [scopes  (atom [])
            record! (fn [& _] (swap! scopes conj (mdb/worktree-scope)) nil)]
        (mt/with-dynamic-fn-redefs [sync.sync/sync-table!                                 record!
                                    sync.field-values/update-field-values-for-on-demand-dbs! record!]
          (mdb/with-worktree-scope worktree-id
            (sync/sync-table! (t2/select-one :model/Table :id (mt/id :venues)))
            (sync/update-field-values-for-on-demand-dbs! #{(mt/id :venues :name)})))
        (testing "sync runs in the default worktree, on the stored rows"
          (let [stored-rows-scope (mdb/with-stored-rows-scope (mdb/worktree-scope))]
            (is (= [stored-rows-scope stored-rows-scope] @scopes))))))))
