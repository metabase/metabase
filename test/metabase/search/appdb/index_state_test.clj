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
   (java.util.concurrent.atomic AtomicBoolean)))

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
    (testing "checking for a worktree's index, when it has none, reads the database without waiting behind a writer"
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "slot-lock-test-branch"}]
        (let [handle  (search.index/indexes-handle)
              release (promise)
              held    (promise)]
          (mc/with-bindings {handle {worktree-id {:active nil, :pending nil, :next-sync-at Long/MAX_VALUE}}}
            (let [holder (future (mc/with-slot-lock handle
                                   (deliver held true)
                                   @release))]
              @held
              (try
                (is (false? (deref (future (mdb/with-worktree-scope worktree-id
                                             (search.index/tracks-a-table?)))
                                   5000 ::waited)))
                (finally
                  (deliver release true)
                  @holder)))))))))

(deftest ^:synchronized one-stale-read-waits-for-the-slot-lock-test
  (testing "when a sync is due while a writer holds the slot lock, one reader waits to sync and the others read on"
    (let [handle   (search.index/indexes-handle)
          claiming ^AtomicBoolean @#'search.index/claiming-sync?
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
              (let [claimed?    (boolean (u/poll {:thunk       #(.get claiming)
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
