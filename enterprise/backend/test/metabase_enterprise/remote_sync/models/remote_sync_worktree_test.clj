(ns metabase-enterprise.remote-sync.models.remote-sync-worktree-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase.events.core :as events]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest create-remote-sync-worktree-publishes-event-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (let [published (atom [])]
      ;; `with-redefs`, since `publish-event!` is a multimethod
      (with-redefs [events/publish-event! (fn [topic event]
                                            (swap! published conj [topic event])
                                            event)]
        (let [{worktree-id :id} (remote-sync-worktree/create-remote-sync-worktree! {:branch "event-test-branch"})]
          (testing "creating a worktree publishes its creation"
            (is (= [[:event/remote-sync-worktree-create {:worktree-id worktree-id}]]
                   (filterv (comp #{:event/remote-sync-worktree-create} first) @published)))))))))

(deftest create-remote-sync-worktree-is-all-or-nothing-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (testing "a worktree whose built-in rows can't be created is not stored, so its branch can be tried again"
      (mt/with-dynamic-fn-redefs [remote-sync/ensure-built-ins! (fn [] (throw (ex-info "No built-in rows" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No built-in rows"
                              (remote-sync-worktree/create-remote-sync-worktree! {:branch "tasks"}))))
      (is (not (t2/exists? :model/RemoteSyncWorktree :branch "tasks")))
      (is (=? {:branch "tasks"} (remote-sync-worktree/create-remote-sync-worktree! {:branch "tasks"}))))))
