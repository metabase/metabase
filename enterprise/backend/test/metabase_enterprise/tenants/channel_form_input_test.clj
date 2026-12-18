(ns metabase-enterprise.tenants.channel-form-input-test
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]))

(deftest tenant-users-dont-see-slack-channels-in-channel-form-input-test
  (testing "GET /api/channel/form-input"
    (mt/with-premium-features #{:tenants}
      (mt/with-temporary-setting-values [use-tenants true]
        (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Tenant" :slug "tenant-slug"}
                       :model/User {tenant-user-id :id} {:tenant_id tenant-id}
                       :model/User {internal-user-id :id} {}]
          (testing "a tenant user is not served the Slack channel type at all"
            (is (not (contains? (:channels (mt/user-http-request tenant-user-id :get 200 "channel/form-input"))
                                :slack))))
          (testing "an internal user still is"
            (is (contains? (:channels (mt/user-http-request internal-user-id :get 200 "channel/form-input"))
                           :slack))))))))
