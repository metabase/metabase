(ns ^:synchronized metabase-enterprise.billing.api-test
  (:require
   [clj-http.client :as http]
   [clojure.core.memoize :as memoize]
   [clojure.test :refer :all]
   [metabase-enterprise.billing.api :as billing.api]
   [metabase.permissions.models.permissions :as perms]
   [metabase.test :as mt]))

(defn- clear-billing-status-cache!
  "Billing status is memoized per [token email language], so without this tests see each other's responses."
  []
  (memoize/memo-clear! @#'billing.api/fetch-billing-status*))

(use-fixtures :each (fn [thunk]
                      (clear-billing-status-cache!)
                      (thunk)))

(deftest fetch-billing-status-test
  (testing "Passes through billing status fetched from server"
    (mt/with-temporary-setting-values [premium-embedding-token nil]
      (binding [http/request (fn [& _]
                               {:status 200
                                :body   "{\"version\":\"v1\",\"content\":null}"})]
        (is (= {:version "v1"
                :content nil}
               (mt/user-http-request :crowberto :get 200 "/ee/billing")))))))

(deftest fetch-billing-status-permissions-test
  (testing "GET /api/ee/billing requires a superuser"
    (mt/with-temporary-setting-values [premium-embedding-token nil]
      (binding [http/request (fn [& _]
                               {:status 200
                                :body   "{\"version\":\"v1\",\"content\":null}"})]
        (mt/with-user-in-groups [group {:name "New Group"}
                                 user  [group]]
          (testing "a non-admin is refused"
            (mt/with-premium-features #{}
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request user :get 403 "/ee/billing")))))
          (testing "with `advanced-permissions`"
            (mt/with-premium-features #{:advanced-permissions}
              (perms/grant-application-permissions! group :setting)
              (testing "the `setting` application permission does not give access"
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request user :get 403 "/ee/billing"))))
              (testing "an admin still has access"
                (is (= {:version "v1"
                        :content nil}
                       (mt/user-http-request :crowberto :get 200 "/ee/billing")))))))))))

(deftest fetch-billing-status-error-test
  (testing "When receiving a non json result consume the error and return an empty content blob"
    (mt/with-temporary-setting-values [premium-embedding-token nil]
      (binding [http/request (fn [& _]
                               {:status 404
                                :body   "error"})]
        (is (= {:content nil}
               (mt/user-http-request :crowberto :get 200 "/ee/billing")))))))
