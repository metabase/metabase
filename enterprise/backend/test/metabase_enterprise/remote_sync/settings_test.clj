(ns metabase-enterprise.remote-sync.settings-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.search.task.search-index :as search.task.search-index]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest old-env-vars-set-git-sync-settings-test
  (testing "the git-sync-* settings take their values from the env vars of their old remote-sync-* names, and
           git-sync-enabled follows the URL"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temp-env-var-value! [mb-remote-sync-url                 "https://example.com/repo.git"
                                    mb-remote-sync-token               "github_pat_example"
                                    mb-remote-sync-branch              "develop"
                                    mb-remote-sync-type                "read-write"
                                    mb-remote-sync-branch-read-only    "true"
                                    mb-remote-sync-auto-import         "true"
                                    mb-remote-sync-auto-import-rate    "7"
                                    mb-remote-sync-task-time-limit-ms  "1000"
                                    mb-remote-sync-git-timeout-seconds "9"]
        (let [expected {:git-sync-enabled            true
                        :git-sync-url                "https://example.com/repo.git"
                        :git-sync-token              "github_pat_example"
                        :git-sync-branch             "develop"
                        :git-sync-type               :read-write
                        :git-sync-branch-read-only   true
                        :git-sync-auto-import        true
                        :git-sync-auto-import-rate   7
                        :git-sync-task-time-limit-ms 1000
                        :git-sync-timeout-seconds    9}]
          (is (= expected (into {} (map (juxt identity setting/get)) (keys expected)))))))))

(deftest setting-api-accepts-remote-sync-names-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temporary-setting-values [git-sync-branch nil]
      (testing "PUT /api/setting/:key under a remote-sync-* name sets the git-sync-* setting"
        (mt/user-http-request :crowberto :put 204 "setting/remote-sync-branch" {:value "via-old-name"})
        (is (= "via-old-name" (setting/get :git-sync-branch))))
      (testing "GET /api/setting/:key under a remote-sync-* name reads the git-sync-* setting"
        (is (= "via-old-name" (mt/user-http-request :crowberto :get 200 "setting/remote-sync-branch"))))
      (testing "PUT /api/setting with both names keeps the git-sync-* value"
        (mt/user-http-request :crowberto :put 204 "setting" {:git-sync-branch "current" :remote-sync-branch "old"})
        (is (= "current" (setting/get :git-sync-branch)))))))

(deftest turning-remote-sync-on-or-off-reindexes-search-test
  (testing "setting or clearing the repository URL reindexes search once the change commits, since the index counts
           official collections as curated only while remote sync is off (BOT-2955)"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-temporary-setting-values [git-sync-url nil git-sync-token nil git-sync-branch nil]
        (let [reindexes (atom 0)]
          (mt/with-dynamic-fn-redefs [remote-sync.settings/check-repository        (constantly nil)
                                      search.task.search-index/trigger-reindex! #(swap! reindexes inc)]
            (let [after (fn [f]
                          (f)
                          [(remote-sync.settings/git-sync-enabled) @reindexes])]
              (is (= [[true 1] [true 1] [true 1] [false 2]]
                     [(after #(remote-sync.settings/save! {:git-sync-url "https://github.com/test/repo.git"} "main"))
                      (after #(remote-sync.settings/save! {:git-sync-branch "develop"} "main"))
                      ;; a transaction that rolls back reindexes nothing
                      (after #(try
                                (t2/with-transaction [_conn]
                                  (setting/set! :git-sync-url nil)
                                  (throw (ex-info "rollback" {})))
                                (catch clojure.lang.ExceptionInfo _)))
                      (after #(mt/user-http-request :crowberto :put 204 "setting/git-sync-url" {:value nil}))])))))))))
