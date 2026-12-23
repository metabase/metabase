(ns metabase-enterprise.workspaces.api.workspace-instance-test
  "Smoke tests for the workspace-instance HTTP API.
   Behavioral logic is tested elsewhere — these just verify routing, auth, and
   request/response shape through the HTTP layer."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (thunk))))

(deftest table-remappings-superuser-only-test
  (testing "GET /ee/workspace-instance/table-remappings requires data analyst or superuser"
    (is (= "You don't have permissions to do that."
           (mt/user-http-request :rasta :get 403 "ee/workspace-instance/table-remappings")))))

(deftest table-remappings-smoke-test
  (testing "GET /ee/workspace-instance/table-remappings returns all rows"
    (mt/with-model-cleanup [:model/TableRemapping]
      (t2/insert! :model/TableRemapping {:database_id     (mt/id)
                                         :from_schema     "public"
                                         :from_table_name "orders"
                                         :to_schema       "mb_iso"
                                         :to_table_name   "orders"})
      (let [result (mt/user-http-request :crowberto :get 200 "ee/workspace-instance/table-remappings")]
        (is (some #(= "orders" (:from_table_name %)) result))))))

(deftest no-instance-can-become-a-workspace-test
  (doseq [method [:get :post :delete]]
    (testing (str method " /ee/workspace-instance/current is no endpoint")
      (mt/user-http-request :crowberto method 404 "ee/workspace-instance/current"))))

(deftest workspace-mode-settings-are-unknown-test
  (doseq [setting-name ["workspaces-enabled" "instance-workspace"]]
    (testing setting-name
      (is (= (format "Unknown setting: :%s" setting-name)
             (:message (mt/user-http-request :crowberto :put 500 (str "setting/" setting-name) {:value true})))))))

(deftest release-version-header-test
  (testing "characterization: a workspace-instance response carries the release in x-metabase-version and no X-Metabase-Workspaces-Version"
    (let [path      "ee/workspace-instance/table-remappings"
          release   (fn [resp] (get-in resp [:headers "x-metabase-version"]))
          ws-header (fn [resp] (get-in resp [:headers "X-Metabase-Workspaces-Version"]))
          tag       (:tag config/mb-version-info)]
      (is (string? tag) "premise: the build has a release tag")
      (testing "200"
        (let [resp (mt/user-http-request-full-response :crowberto :get 200 path)]
          (is (= tag (release resp)))
          (is (nil? (ws-header resp)))))
      (testing "errors an endpoint throws keep their status and body, and carry the release"
        (testing "403"
          (let [resp (mt/user-http-request-full-response :rasta :get 403 path)]
            (is (= "You don't have permissions to do that." (:body resp)))
            (is (= tag (release resp)))))
        (testing "500"
          (mt/with-dynamic-fn-redefs [ws/list-remappings (fn [] (throw (ex-info "boom" {})))]
            (let [resp (mt/user-http-request-full-response :crowberto :get 500 path)]
              (is (=? {:message "boom"} (:body resp)))
              (is (= tag (release resp)))))))
      (testing "responses no endpoint builds carry the release too"
        (testing "401 from the auth wrapper"
          (is (= tag (release (mt/client-full-response :get 401 path)))))
        (testing "402 for a missing :workspaces feature"
          (mt/with-premium-features #{}
            (is (= tag (release (mt/user-http-request-full-response :crowberto :get 402 path))))))
        (testing "404 of a path no route matches"
          (is (= tag (release (mt/user-http-request-full-response :crowberto :get 404
                                                                  "ee/workspace-instance/no-such-route")))))))))
