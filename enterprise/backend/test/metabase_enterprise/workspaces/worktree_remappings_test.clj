(ns metabase-enterprise.workspaces.worktree-remappings-test
  "Each remote sync worktree follows its own TableRemappings."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.app-db.core :as mdb]
   [metabase.query-processor :as qp]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as next.jdbc]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private from {:schema "public" :table "orders"})

(def ^:private to {:schema "mb__isolation_x" :table "public__orders"})

(defn- lookups
  "What the remapping store answers for the Database with `db` in the scope of this thread."
  [db]
  {:enabled?   (ws.remapping/enabled-for-db? db)
   :remappings (ws.remapping/remappings-for-db db)
   :mapping    (ws.remapping/get-mapping db from)})

(def ^:private none {:enabled? false :remappings {} :mapping nil})

(def ^:private remapped {:enabled? true :remappings {from to} :mapping to})

(deftest remapping-lookups-keep-to-the-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree :id} {:branch "remap-branch"}
                 :model/RemoteSyncWorktree {other :id}    {:branch "other-branch"}
                 :model/Database           {db :id}       {}]
    (mdb/with-worktree-scope worktree
      (testing "before any remapping, a worktree reads none"
        (is (= none (lookups db))))
      (ws.remapping/insert-mapping! db from to)
      (testing "the worktree that wrote a remapping follows it at once"
        (is (= remapped (lookups db)))))
    (testing "the default worktree and another worktree do not"
      (is (= none (mdb/with-default-worktree-scope (lookups db))))
      (is (= none (mdb/with-worktree-scope other (lookups db)))))
    (testing "the scope of every worktree follows none"
      (is (= none (mdb/with-all-worktrees-scope (lookups db)))))))

(deftest worktrees-remap-one-table-each-its-own-way-test
  (testing "two worktrees and the default one each read their own table under one name"
    (let [warehouse (mt/random-name)
          details   {:db (str "mem:" warehouse ";DB_CLOSE_DELAY=-1")}
          spec      {:jdbcUrl (str "jdbc:h2:" (:db details))}
          target    {:schema "PUBLIC" :table "ORDERS"}
          copy      (fn [schema] {:schema schema :table "PUBLIC__ORDERS"})]
      (doseq [sql ["CREATE TABLE PUBLIC.ORDERS AS SELECT 'main' AS WHO"
                   "CREATE SCHEMA \"mb__isolation_a\""
                   "CREATE TABLE \"mb__isolation_a\".PUBLIC__ORDERS AS SELECT 'a' AS WHO"
                   "CREATE SCHEMA \"mb__isolation_b\""
                   "CREATE TABLE \"mb__isolation_b\".PUBLIC__ORDERS AS SELECT 'b' AS WHO"]]
        (next.jdbc/execute! spec [sql]))
      (try
        (mt/with-temp [:model/RemoteSyncWorktree {a :id}     {:branch "branch-a"}
                       :model/RemoteSyncWorktree {b :id}     {:branch "branch-b"}
                       :model/RemoteSyncWorktree {other :id} {:branch "branch-other"}
                       :model/Database           {db :id}    {:engine :h2 :details details}]
          (mdb/with-worktree-scope a (ws.remapping/insert-mapping! db target (copy "mb__isolation_a")))
          (mdb/with-worktree-scope b (ws.remapping/insert-mapping! db target (copy "mb__isolation_b")))
          (let [who (fn [worktree]
                      (mdb/with-worktree-scope worktree
                        (ffirst (mt/rows (qp/process-query {:database db
                                                            :type     :native
                                                            :native   {:query "SELECT WHO FROM PUBLIC.ORDERS"}})))))]
            (is (= {:main "main" :a "a" :b "b" :other "main"}
                   {:main (who mdb/default-worktree-id) :a (who a) :b (who b) :other (who other)}))))
        (finally
          (next.jdbc/execute! spec ["DROP ALL OBJECTS"]))))))

(deftest cached-results-keep-to-the-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree :id} {:branch "remap-branch"}
                 :model/RemoteSyncWorktree {other :id}    {:branch "other-branch"}]
    (let [query {:database 1 :type :native :native {:query "SELECT * FROM public.orders"}}
          key   #(vec (#'cache/cache-key query))]
      (testing "the key of the default worktree, and of the scope of every worktree, is the hash of the query"
        (is (= (vec (qp.util/query-hash query))
               (mdb/with-default-worktree-scope (key))
               (mdb/with-all-worktrees-scope (key)))))
      (testing "every other worktree has a key of its own"
        (is (apply distinct? (for [id [mdb/default-worktree-id worktree other]]
                               (mdb/with-worktree-scope id (key)))))))))
