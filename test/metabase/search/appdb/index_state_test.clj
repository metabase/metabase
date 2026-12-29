(ns metabase.search.appdb.index-state-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.engine :as search.engine]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u])
  (:import
   (java.util Set)))

(set! *warn-on-reflection* true)

;; a read of the index state syncs it from the app DB
(use-fixtures :once (fixtures/initialize :db))

(deftest ^:synchronized reset-tracking-in-a-binding-test
  (testing "resetting tracking inside a binding of the index state clears only the bound state, sync time included"
    ;; a read gives the root a time for its next sync, which the reset in the binding must leave alone
    (search.index/active-table)
    (let [handle (search.index/indexes-handle)
          root   @handle]
      (is (some? (get-in root [mdb/default-worktree-id :next-sync-at])))
      (is (= {:inside {}, :root-after root}
             {:inside     (mc/with-bindings {handle {mdb/default-worktree-id {:active ::bound-active, :pending nil}}}
                            (search.engine/reset-tracking! :search.engine/appdb)
                            @handle)
              :root-after @handle})))))

(deftest ^:synchronized index-writers-hold-the-slot-lock-test
  (testing "creating a pending index waits for the index state's slot lock, which a writer holds across its reads"
    (let [handle  (search.index/indexes-handle)
          created (atom [])
          release (promise)
          held    (promise)]
      (mc/with-bindings {handle {mdb/default-worktree-id {:active nil, :pending nil}}}
        (with-bindings {#'search.index/*mocking-tables* true}
          (mt/with-dynamic-fn-redefs [search.index/create-table! #(swap! created conj %)]
            (let [holder  (future (mc/with-slot-lock handle
                                    (deliver held true)
                                    @release))
                  _       @held
                  creator (future (search.index/maybe-create-pending!))]
              ;; gives the creator time to get as far as it can before reading what it did
              (let [finished? (not= ::waiting (deref creator 300 ::waiting))]
                (is (= {:created-while-held [], :finished? false}
                       {:created-while-held @created, :finished? finished?})))
              (deliver release true)
              @holder
              (is (= {:pending @creator, :created [@creator]}
                     {:pending (get-in @handle [mdb/default-worktree-id :pending]), :created @created})))))))))

(deftest ^:synchronized a-fresh-read-does-not-wait-for-the-slot-lock-test
  (testing "reading tables whose sync is not due takes no lock, so it does not wait behind a writer"
    (let [handle  (search.index/indexes-handle)
          release (promise)
          held    (promise)]
      (mc/with-bindings {handle {mdb/default-worktree-id
                                 {:active ::active, :pending nil, :next-sync-at Long/MAX_VALUE}}}
        (let [holder (future (mc/with-slot-lock handle
                               (deliver held true)
                               @release))]
          @held
          (try
            (is (= ::active (deref (future (search.index/active-table)) 1000 ::waited)))
            (finally
              (deliver release true)
              @holder)))))))

(deftest ^:synchronized a-worktree-without-an-index-does-not-wait-for-the-slot-lock-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "slot-lock-test-branch"}]
      (doseq [[description state] {"fresh"      {worktree-id {:active nil, :pending nil, :next-sync-at Long/MAX_VALUE}}
                                   "stale"      {worktree-id {:active nil, :pending nil, :next-sync-at nil}}
                                   "not loaded" {}}]
        (testing (format "checking for a worktree's index, when it has none and its state is %s, reads the database without waiting behind a writer"
                         description)
          (let [handle  (search.index/indexes-handle)
                release (promise)
                held    (promise)]
            (mc/with-bindings {handle state}
              (let [holder (future (mc/with-slot-lock handle
                                     (deliver held true)
                                     @release))]
                @held
                (try
                  (doseq [[check-name check] {"tracks-a-table?"   search.index/tracks-a-table?
                                              "has-active-table?" search.index/has-active-table?
                                              "serves-worktree?"  #(search.engine/serves-worktree? :search.engine/appdb)}]
                    (testing check-name
                      (is (false? (deref (future (mdb/with-worktree-scope worktree-id
                                                   (check)))
                                         5000 ::waited)))))
                  (finally
                    (deliver release true)
                    @holder))))))))))

(deftest ^:synchronized finding-an-untracked-index-makes-the-state-fresh-test
  (testing "when the lock-free read finds an index that was not tracked, the sync leaves a fresh state behind"
    (search.index/ensure-ready!)
    (let [handle (search.index/indexes-handle)]
      (mc/with-bindings {handle {}}
        (is (true? (search.index/tracks-a-table?)))
        (is (< (System/nanoTime) (or (get-in @handle [mdb/default-worktree-id :next-sync-at]) 0)))))))

(deftest ^:synchronized one-stale-read-waits-for-the-slot-lock-test
  (testing "when a sync is due while a writer holds the slot lock, one reader waits to sync and the others read on"
    (let [handle   (search.index/indexes-handle)
          claiming ^Set @#'search.index/claiming-syncs
          syncs    (atom 0)
          release  (promise)
          held     (promise)]
      (mc/with-bindings {handle {mdb/default-worktree-id {:active ::active, :pending nil, :next-sync-at nil}}}
        (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! #(swap! syncs inc)]
          (let [holder (future (mc/with-slot-lock handle
                                 (deliver held true)
                                 @release))
                _      @held
                waiter (future (search.index/active-table))]
            (try
              ;; the second reader starts only once the first has claimed the sync, so it cannot claim it
              (let [claimed?    (boolean (u/poll {:thunk       #(.contains claiming mdb/default-worktree-id)
                                                  :done?       true?
                                                  :timeout-ms  5000
                                                  :interval-ms 10}))
                    second-read (deref (future (search.index/active-table)) 1000 ::waited)]
                (is (= {:first-claimed? true
                        :first-done?    false
                        :second         ::active
                        :syncs          0}
                       {:first-claimed? claimed?
                        :first-done?    (realized? waiter)
                        :second         second-read
                        :syncs          @syncs})))
              (finally
                (deliver release true)
                @holder))
            (is (= {:first ::active, :syncs 1}
                   {:first (deref waiter 5000 ::waited), :syncs @syncs}))))))))

(deftest ^:synchronized another-worktrees-claim-does-not-stop-a-sync-test
  (testing "a stale read claims its worktree's sync while a thread of another worktree claims that worktree's"
    (let [claiming ^Set @#'search.index/claiming-syncs
          syncs    (atom 0)
          other-id Integer/MAX_VALUE]
      (mc/with-bindings {(search.index/indexes-handle) {mdb/default-worktree-id {:active ::active, :next-sync-at nil}}}
        (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! #(swap! syncs inc)]
          (.add claiming other-id)
          (try
            (search.index/active-table)
            (is (= 1 @syncs))
            (finally
              (.remove claiming other-id))))))))

(deftest ^:synchronized restoring-a-snapshot-keeps-the-tracked-tables-test
  (testing "after a snapshot restore, each worktree writes to the tables it tracked until its next read syncs them"
    (let [handle (search.index/indexes-handle)]
      (mc/with-bindings {handle {mdb/default-worktree-id {:active ::main, :next-sync-at Long/MAX_VALUE}
                                 Integer/MAX_VALUE       {:active ::other, :next-sync-at Long/MAX_VALUE}}}
        (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! (constantly nil)]
          (search.index/sync-from-restored-db!)
          (is (= {mdb/default-worktree-id {:active ::main, :next-sync-at nil}
                  Integer/MAX_VALUE       {:active ::other, :next-sync-at nil}}
                 @handle)))))))
