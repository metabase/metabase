(ns metabase-enterprise.data-testing.api-e2e-test
  "End-to-end tests for `/api/ee/transform-test`: HTTP in, a real warehouse out. The unit tests pin what
  each piece does; these pin that the seams hold — that a test authored over the API is the test the
  runner runs, and that a refusal reaches the client as a refusal."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest run-is-gated-test
  (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id}]
      (let [run-path (format "ee/transform-test/%d/run" test-id)]
        (testing "the routes are behind +auth"
          (is (= "Unauthenticated" (mt/client :get 401 "ee/transform-test")))
          (is (= "Unauthenticated" (mt/client :post 401 run-path))))
        (testing "a user with no transform access cannot run someone else's test"
          (mt/user-http-request :rasta :post 403 run-path)
          (is (t2/exists? :model/TransformTest :id test-id)))))))
