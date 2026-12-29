(ns metabase-enterprise.remote-sync.models.remote-sync-worktree-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase.events.core :as events]
   [metabase.test :as mt]))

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
