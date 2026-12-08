(ns metabase-enterprise.remote-sync.settings-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(deftest old-env-vars-set-git-settings-test
  (testing "each git-* setting takes its value from the env var of its old remote-sync-* name"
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
        (is (= {:git-enabled            true
                :git-url                "https://example.com/repo.git"
                :git-token              "github_pat_example"
                :git-branch             "develop"
                :git-type               :read-write
                :git-branch-read-only   true
                :git-auto-import        true
                :git-auto-import-rate   7
                :git-task-time-limit-ms 1000
                :git-timeout-seconds    9}
               (into {} (map (juxt identity setting/get))
                     [:git-enabled :git-url :git-token :git-branch :git-type :git-branch-read-only :git-auto-import
                      :git-auto-import-rate :git-task-time-limit-ms :git-timeout-seconds])))))))
