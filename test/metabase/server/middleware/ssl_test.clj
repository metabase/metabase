(ns metabase.server.middleware.ssl-test
  (:require
   [clojure.test :refer :all]
   [metabase.audit-app.events.audit-log]
   [metabase.server.middleware.ssl :as mw.ssl]
   [metabase.test.util :as tu]
   [ring.mock.request :as ring.mock]
   [ring.util.response :as response]))

(comment metabase.audit-app.events.audit-log/keep-me)

(defn- handler [request]
  ((mw.ssl/redirect-to-https-middleware
    (fn [_request respond _raise] (respond (response/response ""))))
   request
   identity
   (fn [e] (throw e))))

(deftest test-redirect-index
  (testing "does not redirect when disabled"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https false]
      (let [response (handler (ring.mock/request :get "/"))]
        (is (= 200 (:status response))))))
  (testing "redirects when enabled"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (let [response (handler (ring.mock/request :get "/"))]
        (is (= 301 (:status response)))
        (is (= "https://localhost/" (get-in response [:headers "Location"]))))))
  (testing "redirects with custom SSL port"
    (tu/with-temporary-setting-values [site-url "https://localhost:4444"
                                       redirect-all-requests-to-https true]
      (let [response (handler (ring.mock/request :get "/"))]
        (is (= 301 (:status response)))
        (is (= "https://localhost:4444/" (get-in response [:headers "Location"]))))))
  (testing "redirects under the site URL's path"
    (tu/with-temporary-setting-values [site-url "https://localhost/metabase"
                                       redirect-all-requests-to-https true]
      (let [response (handler (ring.mock/request :get "/question/1?a=b"))]
        (is (= 301 (:status response)))
        (is (= "https://localhost/metabase/question/1?a=b" (get-in response [:headers "Location"])))))))

(deftest test-do-not-redirect-healthcheck
  (testing "does not redirect when disabled"
    (tu/with-temporary-setting-values [redirect-all-requests-to-https false]
      (doseq [uri ["/api/health" "/livez" "/readyz"]]
        (let [response (handler (ring.mock/request :get uri))]
          (is (= 200 (:status response)))))))
  (testing "does not redirect when enabled"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (doseq [uri ["/api/health" "/livez" "/readyz"]]
        (let [response (handler (ring.mock/request :get uri))]
          (is (= 200 (:status response))))))))

(deftest test-do-not-redirect-loadbalancer-sessions
  (testing "does not redirect"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (let [response (handler (-> (ring.mock/request :get "/foo")
                                  (ring.mock/header :X-Forwarded-Proto "https")))]
        (is (= 200 (:status response))))
      (let [response (handler (-> (ring.mock/request :get "/foo")
                                  (ring.mock/header :X-URL-Scheme "https")))]
        (is (= 200 (:status response))))
      (let [response (handler (-> (ring.mock/request :get "/foo")
                                  (ring.mock/header :X-Forwarded-SSL "on")))]
        (is (= 200 (:status response))))
      (let [response (handler (-> (ring.mock/request :get "/foo")
                                  (ring.mock/header :Front-End-HTTPS "on")))]
        (is (= 200 (:status response)))))))

(deftest test-does-not-redirect-https-sessions
  (testing "does not redirect when disabled"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https false]
      (let [response (handler (ring.mock/request :get "https://localhost/foo"))]
        (is (= 200 (:status response))))))
  (testing "does not redirect when enabled"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (let [response (handler (ring.mock/request :get "https://localhost/foo"))]
        (is (= 200 (:status response)))))))

(deftest test-redirect-ignores-origin-header
  (testing "a plaintext request is redirected even when it claims an https Origin"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (doseq [origin ["https://localhost" "https://somewhere.else"]]
        (testing origin
          (let [response (handler (-> (ring.mock/request :get "/foo")
                                      (ring.mock/header :Origin origin)))]
            (is (= 301 (:status response)))
            (is (= "https://localhost/foo" (get-in response [:headers "Location"]))))))))
  (testing "a request a proxy reports as https is still not redirected"
    (tu/with-temporary-setting-values [site-url "https://localhost"
                                       redirect-all-requests-to-https true]
      (let [response (handler (-> (ring.mock/request :get "/foo")
                                  (ring.mock/header :X-Forwarded-Proto "https")
                                  (ring.mock/header :Origin "http://localhost")))]
        (is (= 200 (:status response)))))))
