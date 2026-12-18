(ns metabase.search.appdb.worktree-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- metadata-worktree-ids
  "The worktree of each SearchIndexMetadata row naming one of `tables`, read across every worktree."
  [tables]
  (mdb/with-all-worktrees-scope
    (into {}
          (map (juxt (comp keyword :index_name) :worktree_id))
          (t2/query {:select [:index_name :worktree_id]
                     :from   [:search_index_metadata]
                     :where  [:in :index_name (map name tables)]}))))

(deftest ^:synchronized worktree-indexes-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [main-table     (search.index/active-table)
          ;; Committed, unlike a row of `mt/with-temp`, because the index metadata that references it is written on
          ;; a connection of its own.
          worktree-id    (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "search-index-test-branch"})
          worktree-table (try
                           (let [worktree-table (mdb/with-worktree-scope worktree-id
                                                  (search.index/reset-index!)
                                                  (search.index/active-table))]
                             (testing "each worktree's tracked state names its own index, before any sync"
                               (is (= {:main main-table, :worktree worktree-table}
                                      {:main     (search.index/active-table)
                                       :worktree (mdb/with-worktree-scope worktree-id (search.index/active-table))})))
                             (testing "a worktree builds and activates its own index, and main keeps its own"
                               (is (=? {:main-active     main-table
                                        :worktree-active (every-pred some? #(not= main-table %))
                                        :worktree-table  true
                                        :metadata        {main-table     mdb/default-worktree-id
                                                          worktree-table worktree-id}}
                                       {:main-active     (:active (#'search.index/sync-tracking-atoms!))
                                        :worktree-active worktree-table
                                        :worktree-table  (search.index/exists? worktree-table)
                                        :metadata        (metadata-worktree-ids [main-table worktree-table])})))
                             (testing "a thread working in every worktree tracks only main's index"
                               ;; A pending index that only the worktree has shows a leak whatever order the rows come
                               ;; back in, unlike the active index that both have.
                               (let [{:keys [engine version lang_code]} (mdb/with-default-worktree-scope
                                                                          (t2/select-one :model/SearchIndexMetadata
                                                                                         :index_name (name main-table)))]
                                 (mdb/with-worktree-scope worktree-id
                                   (t2/insert! :model/SearchIndexMetadata {:engine     engine
                                                                           :version    version
                                                                           :lang_code  lang_code
                                                                           :status     :pending
                                                                           :index_name "search_index__worktree_only_pending"})))
                               (is (= {:active main-table}
                                      (-> (mdb/with-all-worktrees-scope (#'search.index/sync-tracking-atoms!))
                                          (dissoc :next-sync-at)))))
                             (testing "the missing-index error of a thread working in every worktree shows only main's metadata"
                               (let [index-names (mdb/with-all-worktrees-scope
                                                   (try
                                                     (#'search.index/index-not-found! nil nil)
                                                     (catch clojure.lang.ExceptionInfo e
                                                       (into #{} (map (comp keyword :index_name)) (:index-metadata (ex-data e))))))]
                                 (is (= {:main true, :worktree false}
                                        {:main     (contains? index-names main-table)
                                         :worktree (contains? index-names worktree-table)}))))
                             worktree-table)
                           (finally
                             (t2/delete! :model/RemoteSyncWorktree :id worktree-id)))]
      (testing "deleting a worktree deletes its index metadata, and the sweep then drops its table"
        (search.index/delete-obsolete-tables!)
        (is (= {:metadata       {main-table mdb/default-worktree-id}
                :main-table     true
                :worktree-table false}
               {:metadata       (metadata-worktree-ids [main-table worktree-table])
                :main-table     (search.index/exists? main-table)
                :worktree-table (boolean (search.index/exists? worktree-table))}))))))

(deftest ^:synchronized late-initialization-runs-in-the-default-worktree-test
  (testing "a late initialization from a thread working in every worktree builds main's index, and the call still throws"
    (let [init-scope (promise)]
      (with-redefs [config/is-prod?    true
                    search.engine/init! (fn [_engine _opts] (deliver init-scope (mdb/worktree-scope)))]
        (is (=? {:search/index-not-found? true}
                (mdb/with-all-worktrees-scope
                  (try
                    (#'search.index/index-not-found! nil nil)
                    (catch clojure.lang.ExceptionInfo e
                      (ex-data e))))))
        (is (= mdb/default-worktree-scope (deref init-scope 10000 ::timed-out)))))))

(deftest ^:synchronized index-metadata-writes-stay-in-their-worktree-test
  (when (and config/ee-available? (search.engine/supported-engine? :search.engine/appdb))
    (search.index/ensure-ready!)
    (let [{:keys [engine version lang_code]} (mdb/with-default-worktree-scope
                                               (t2/select-one :model/SearchIndexMetadata
                                                              :index_name (name (search.index/active-table))))
          worktree-id      (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "search-index-scope-test-branch"})
          worktree-pending :search_index__worktree_scope_pending]
      (try
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/SearchIndexMetadata {:engine     engine
                                                  :version    version
                                                  :lang_code  lang_code
                                                  :status     :pending
                                                  :index_name (name worktree-pending)}))
        (testing "a thread working in every worktree creates main's own pending index, whatever another worktree has"
          (mc/with-bindings {(search.index/indexes-handle) {}}
            (let [pending (mdb/with-all-worktrees-scope (search.index/maybe-create-pending!))]
              (try
                (is (= {pending mdb/default-worktree-id, worktree-pending worktree-id}
                       (metadata-worktree-ids [pending worktree-pending])))
                (finally
                  (mdb/with-default-worktree-scope
                    (t2/delete! :model/SearchIndexMetadata :index_name (name pending)))
                  (search.db/drop-search-index-table-if-exists! pending))))))
        (testing "the cleanup of expired pending indexes reaches every worktree"
          (mdb/with-worktree-scope worktree-id
            (t2/update! :model/SearchIndexMetadata {:index_name (name worktree-pending)}
                        {:created_at (t/minus (t/offset-date-time) (t/days 3))}))
          (mdb/with-default-worktree-scope
            (search.db/delete-expired-pending-index-metadata! lang_code (t/minus (t/offset-date-time) (t/days 2))))
          (is (= {} (metadata-worktree-ids [worktree-pending]))))
        (finally
          (t2/delete! :model/RemoteSyncWorktree :id worktree-id))))))
