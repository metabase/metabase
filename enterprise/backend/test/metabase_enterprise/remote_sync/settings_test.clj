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

(deftest git-sync-mark-official-not-exported-test
  (testing "git-sync-mark-official is left out of a SerDes export of the settings"
    (mt/with-premium-features #{:remote-sync}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temporary-setting-values [git-sync-mark-official false
                                           site-name              "Test Site"]
          (let [exported (set (map :key (setting/exportable-settings)))]
            (testing "premise: the export holds a setting that is exported"
              (is (contains? exported :site-name)))
            (is (not (contains? exported :git-sync-mark-official)))))))))

(deftest git-sync-mark-official-requires-remote-sync-feature-test
  (testing "git-sync-mark-official can be set only with the remote-sync feature"
    (mt/with-temporary-setting-values [git-sync-mark-official nil]
      (mt/with-premium-features #{:remote-sync}
        (setting/set! :git-sync-mark-official false)
        (is (false? (setting/get :git-sync-mark-official))))
      (mt/with-premium-features #{}
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"feature :remote-sync is not available"
                              (setting/set! :git-sync-mark-official true)))))))

(deftest changing-git-sync-settings-clears-original-settings-test
  (mt/with-premium-features #{:remote-sync}
    (doseq [[setting-key value originals] [[:git-sync-type :read-write [:read-only true]]
                                           [:git-sync-type :read-only [nil nil]]
                                           [:git-sync-auto-import true [:read-only nil]]]]
      (testing (str "setting " setting-key " to " value)
        (mt/with-temporary-raw-setting-values [git-sync-type                 "read-write"
                                               git-sync-auto-import          nil
                                               git-sync-original-type        "read-only"
                                               git-sync-original-auto-import "true"]
          (setting/set! setting-key value)
          (is (= originals (map setting/get [:git-sync-original-type :git-sync-original-auto-import]))))))))
