(ns metabase-enterprise.workspaces.api.worktree-workspace-test
  "Who can call the endpoints of a worktree's workspace, and what every response of theirs carries.
  [[metabase-enterprise.workspaces.worktree-workspace-test]] tests what they do."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.worktree-workspace :as worktree-workspace]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:remote-sync :workspaces} (thunk))))

(deftest access-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree :id} {:branch "access"}]
    (let [path (format "ee/remote-sync/worktree/%d/workspace" worktree)]
      (doseq [[method body] [[:get nil]
                             [:put {:databases [{:name "a" :engine "postgres" :output_namespace "b"
                                                 :input_schemas ["public"] :details {:user "c" :password "d"}}]}]
                             [:delete nil]]]
        (testing method
          (testing "401 without a session"
            (mt/client method 401 path (or body {})))
          (testing "403 for a user who is not a superuser"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta method 403 path (or body {})))))
          (testing "402 without either of the two features"
            (doseq [features [#{:remote-sync} #{:workspaces}]]
              (mt/with-premium-features features
                (mt/user-http-request :crowberto method 402 path (or body {}))))))))))

(deftest release-version-header-test
  (testing "every response carries the release in x-metabase-version"
    (mt/with-temp [:model/RemoteSyncWorktree {worktree :id} {:branch "release"}]
      (let [path    (format "ee/remote-sync/worktree/%d/workspace" worktree)
            tag     (:tag config/mb-version-info)
            release (fn [response] (get-in response [:headers "x-metabase-version"]))]
        (is (string? tag) "premise: the build has a release tag")
        (testing "200"
          (mt/with-dynamic-fn-redefs [worktree-workspace/worktree-workspace (fn [id] {:worktree_id id :databases []})]
            (is (= tag (release (mt/user-http-request-full-response :crowberto :get 200 path))))))
        (testing "errors that an endpoint throws"
          (is (= tag (release (mt/user-http-request-full-response :rasta :get 403 path))))
          (is (= tag (release (mt/user-http-request-full-response :crowberto :get 404 path))))
          (mt/with-dynamic-fn-redefs [worktree-workspace/worktree-workspace (fn [_id] (throw (ex-info "boom" {})))]
            (is (= tag (release (mt/user-http-request-full-response :crowberto :get 500 path))))))
        (testing "responses that no endpoint builds"
          (is (= tag (release (mt/client-full-response :get 401 path))))
          (mt/with-premium-features #{}
            (is (= tag (release (mt/user-http-request-full-response :crowberto :get 402 path)))))
          (is (= tag (release (mt/user-http-request-full-response :crowberto :get 404 (str path "/no-such-route"))))))))))
