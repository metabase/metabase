(ns ^:synchronized metabase-enterprise.custom-viz-plugin.api.preview-embed-test
  "`/api/preview_embed/custom-viz-plugin`: the embed wizard's admin-only view of the guest endpoints, which also serves
  items that are not published."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin :as custom-viz-plugin]
   [metabase-enterprise.custom-viz-plugin.test-util :as cvp.tu]
   [metabase.embedding.jwt-test :as jwt-test]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:custom-viz}
      (mt/with-temporary-setting-values [csp-img-enabled         true
                                         custom-viz-enabled      true
                                         enable-embedding-modular true]
        (thunk)))))

(defn- install-plugin!
  "Install an uploaded custom visualization plugin and return its id."
  [identifier]
  (:id (custom-viz-plugin/insert-bundle! identifier (cache/validate-bundle! (cvp.tu/valid-bundle-bytes identifier)))))

(defn- preview-url
  [resource path]
  (str "preview_embed/custom-viz-plugin/" (jwt-test/unsecured-token {:resource resource :params {}}) "/" path))

(deftest preview-serves-unpublished-items-test
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (let [plugin-a (install-plugin! "preview-a")]
      (install-plugin! "preview-b")
      (mt/with-temp [:model/Card {card-id :id} {:display "custom:preview-a" :enable_embedding false}
                     :model/Dashboard {dashboard-id :id} {:enable_embedding false}
                     :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
        (doseq [resource [{:question card-id} {:dashboard dashboard-id}]]
          (testing resource
            (testing "the list has only the custom visualization that the item uses"
              (is (=? [{:id plugin-a :identifier "preview-a"}]
                      (mt/user-http-request :crowberto :get 200 (preview-url resource "list")))))
            (testing "its code is returned"
              (is (= "console.log('hi')"
                     (mt/user-http-request :crowberto :get 200 (preview-url resource (str plugin-a "/bundle"))))))))))))

(deftest preview-bundle-is-plain-text-test
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (let [plugin-id (install-plugin! "preview-a")]
      (mt/with-temp [:model/Card {card-id :id} {:display "custom:preview-a" :enable_embedding false}]
        (testing "no page can load the bundle as a script"
          (is (=? {:status  200
                   :headers {"Content-Type"           #"text/plain.*"
                             "X-Content-Type-Options" "nosniff"}}
                  (mt/user-http-request-full-response
                   :crowberto :get (preview-url {:question card-id} (str plugin-id "/bundle"))))))))))

(deftest preview-refuses-archived-items-test
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (let [plugin-id (install-plugin! "preview-a")]
      (mt/with-temp [:model/Card {card-id :id} {:display "custom:preview-a" :archived true}]
        (doseq [path ["list" (str plugin-id "/bundle")]]
          (testing path
            (mt/user-http-request :crowberto :get 404 (preview-url {:question card-id} path))))))))

(deftest preview-unused-custom-visualization-is-404-test
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (install-plugin! "preview-a")
    (let [unused (install-plugin! "preview-b")]
      (mt/with-temp [:model/Card {card-id :id} {:display "custom:preview-a" :enable_embedding false}]
        (testing "the code of a custom visualization that the item doesn't use is a 404 with no code"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404
                                       (preview-url {:question card-id} (str unused "/bundle"))))))))))

(deftest preview-is-admin-only-test
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (let [plugin-id (install-plugin! "preview-a")]
      (mt/with-temp [:model/Card {card-id :id} {:display "custom:preview-a" :enable_embedding false}]
        (doseq [path ["list" (str plugin-id "/bundle")]
                :let [url (preview-url {:question card-id} path)]]
          (testing path
            (testing "a signed-in person who is not an admin"
              (is (= "You don't have permissions to do that." (mt/user-http-request :rasta :get 403 url))))
            (testing "nobody signed in"
              (is (= "Unauthenticated" (client/client :get 401 url))))
            (testing "control: an admin gets it"
              (mt/user-http-request :crowberto :get 200 url))))))))
