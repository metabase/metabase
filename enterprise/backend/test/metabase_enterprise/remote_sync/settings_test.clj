(ns metabase-enterprise.remote-sync.settings-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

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
        (is (= {:git-sync-enabled            true
                :git-sync-url                "https://example.com/repo.git"
                :git-sync-token              "github_pat_example"
                :git-sync-branch             "develop"
                :git-sync-type               :read-write
                :git-sync-branch-read-only   true
                :git-sync-auto-import        true
                :git-sync-auto-import-rate   7
                :git-sync-task-time-limit-ms 1000
                :git-sync-timeout-seconds    9}
               (into {} (map (juxt identity setting/get))
                     [:git-sync-enabled :git-sync-url :git-sync-token :git-sync-branch :git-sync-type :git-sync-branch-read-only
                      :git-sync-auto-import :git-sync-auto-import-rate :git-sync-task-time-limit-ms :git-sync-timeout-seconds])))))))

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
