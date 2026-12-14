(ns ^:synchronized metabase-enterprise.custom-viz-plugin.api.guest-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin :as custom-viz-plugin]
   [metabase-enterprise.custom-viz-plugin.test-util :as cvp.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.random :as u.random]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(def ^:private secret-key (u.random/secure-hex 32))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:custom-viz}
      (mt/with-temporary-setting-values [csp-img-enabled         true
                                         custom-viz-enabled      true
                                         enable-embedding-modular true
                                         embedding-secret-key    secret-key]
        (thunk)))))

(defn- question-token
  [card-id & {:as claims}]
  (jwt/sign (merge {:resource {:question card-id} :params {}} claims) secret-key))

(defn- dashboard-token
  [dashboard-id]
  (jwt/sign {:resource {:dashboard dashboard-id} :params {}} secret-key))

(defn- guest-get
  "GET `path` under the guest endpoints of `token`, without a session."
  [status token path]
  (client/client :get status (format "ee/custom-viz-plugin/guest/%s/%s" token path)))

(defn- listed-identifiers
  [token]
  (map :identifier (guest-get 200 token "list")))

(defn- do-with-plugins!
  "Install one uploaded plugin per identifier, and call `thunk` with a map of identifier to plugin id."
  [identifiers thunk]
  (mt/with-model-cleanup [:model/CustomVizPlugin]
    (thunk (into {}
                 (map (fn [identifier]
                        [identifier (:id (custom-viz-plugin/insert-bundle!
                                          identifier
                                          (cache/validate-bundle! (cvp.tu/valid-bundle-bytes identifier))))]))
                 identifiers))))

(deftest question-token-test
  (do-with-plugins!
   ["guest-a" "guest-b"]
   (fn [{plugin-a "guest-a" plugin-b "guest-b"}]
     (mt/with-temp [:model/Card {card-id :id entity-id :entity_id} {:display "custom:guest-a" :enable_embedding true}]
       (let [token (question-token card-id)]
         (testing "the list holds only the plugin of the signed question"
           (is (=? [{:id           plugin-a
                     :identifier   "guest-a"
                     :display_name "guest-a"
                     :bundle_url   (format "/api/ee/custom-viz-plugin/guest/%s/%d/bundle" token plugin-a)
                     :bundle_hash  string?}]
                   (guest-get 200 token "list"))))
         (testing "an entity id in the token works like a numeric id"
           (is (= ["guest-a"] (listed-identifiers (question-token entity-id)))))
         (testing "the bundle is JSON, so no page can load it as a script"
           (let [response (client/client-full-response
                           :get 200 (format "ee/custom-viz-plugin/guest/%s/%d/bundle" token plugin-a))]
             (is (= {:source "console.log('hi')"} (:body response)))
             (is (re-find #"^application/json" (get-in response [:headers "Content-Type"])))))
         (testing "a plugin that the signed question does not use is not served"
           (is (= "Not found." (guest-get 404 token (str plugin-b "/bundle"))))))))))

(deftest dashboard-token-test
  (do-with-plugins!
   ["guest-a" "guest-b"]
   (fn [_]
     (mt/with-temp [:model/Dashboard {dashboard-id :id} {:enable_embedding true}
                    ;; only the dashboard is published, as in an embedded dashboard
                    :model/Card {card-a :id} {:display "custom:guest-a" :enable_embedding false}
                    :model/Card {card-b :id} {:display "custom:guest-b" :archived true}
                    :model/Card {card-table :id} {:display :table}
                    :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-a}
                    :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-b}
                    :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-table}
                    :model/DashboardCard _ {:dashboard_id dashboard-id :card_id nil}]
       (testing "the list holds the plugins of the cards that the signed dashboard shows"
         (is (= ["guest-a"] (listed-identifiers (dashboard-token dashboard-id)))))))))

(deftest refused-token-test
  (do-with-plugins!
   ["guest-a"]
   (fn [{plugin-id "guest-a"}]
     (mt/with-temp [:model/Card {published :id} {:display "custom:guest-a" :enable_embedding true}
                    :model/Card {unpublished :id} {:display "custom:guest-a" :enable_embedding false}
                    :model/Card {archived :id} {:display "custom:guest-a" :enable_embedding true :archived true}]
       (doseq [path ["list" (str plugin-id "/bundle")]]
         (testing path
           (testing "a token signed with another key"
             (guest-get 400 (jwt/sign {:resource {:question published} :params {}} (u.random/secure-hex 32)) path))
           (testing "an expired token"
             (guest-get 400 (question-token published :exp 1) path))
           (testing "a token without a question or a dashboard"
             (guest-get 400 (jwt/sign {:resource {:collection 1}} secret-key) path))
           (testing "a question that is not published"
             (is (= "Embedding is not enabled for this object." (guest-get 400 (question-token unpublished) path))))
           (testing "an archived question"
             (guest-get 404 (question-token archived) path))
           (testing "a question that does not exist"
             (guest-get 404 (question-token Integer/MAX_VALUE) path))
           (testing "embedding turned off"
             (mt/with-temporary-setting-values [enable-embedding-modular false]
               (is (= "Embedding is not enabled." (guest-get 400 (question-token published) path)))))
           (testing "no custom visualization feature"
             (mt/with-premium-features #{}
               (guest-get 402 (question-token published) path)))
           (testing "control: the same question is served when nothing is wrong"
             (guest-get 200 (question-token published) path))))))))

(deftest unservable-plugin-test
  (do-with-plugins!
   ["guest-a"]
   (fn [{plugin-id "guest-a"}]
     (mt/with-temp [:model/Card {card-id :id} {:display "custom:guest-a" :enable_embedding true}]
       (let [token (question-token card-id)]
         (testing "custom visualizations turned off: an empty list, so that the embed shows its default chart"
           (mt/with-temporary-setting-values [custom-viz-enabled false]
             (is (= [] (guest-get 200 token "list")))
             (guest-get 404 token (str plugin-id "/bundle"))))
         (testing "a disabled plugin"
           (t2/update! :model/CustomVizPlugin :id plugin-id {:enabled false})
           (is (= [] (guest-get 200 token "list")))
           (guest-get 404 token (str plugin-id "/bundle")))
         (testing "a plugin that has only a dev URL"
           (t2/query-one {:update (t2/table-name :model/CustomVizPlugin)
                          :set    {:enabled true :bundle_hash nil :dev_bundle_url "http://localhost:5174"}
                          :where  [:= :id plugin-id]})
           (is (= [] (guest-get 200 token "list")))
           (guest-get 404 token (str plugin-id "/bundle"))))))))

(deftest admin-preview-test
  (testing "an admin can preview an embed before publishing it, and nobody else can"
    (do-with-plugins!
     ["guest-a"]
     (fn [_]
       (mt/with-temp [:model/Card {card-id :id} {:display "custom:guest-a" :enable_embedding false}]
         (let [path (format "ee/custom-viz-plugin/guest/%s/list" (question-token card-id))]
           (is (= ["guest-a"] (map :identifier (mt/user-http-request :crowberto :get 200 path))))
           (mt/user-http-request :rasta :get 400 path)))))))
