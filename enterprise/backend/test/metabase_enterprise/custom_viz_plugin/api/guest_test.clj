(ns ^:synchronized metabase-enterprise.custom-viz-plugin.api.guest-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin :as custom-viz-plugin]
   [metabase-enterprise.custom-viz-plugin.test-util :as cvp.tu]
   [metabase.embedding.jwt-test :as jwt-test]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.random :as u.random]))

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
     (mt/with-temp [:model/Card {card-id :id entity-id :entity_id} {:display "custom:guest-a" :enable_embedding true
                                                                    :embedding_type "guest-embed"}]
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
         (testing "the bundle is served as plain text that no page can load as a script"
           (let [response (client/client-full-response
                           :get 200 (format "ee/custom-viz-plugin/guest/%s/%d/bundle" token plugin-a))]
             (is (= "console.log('hi')" (:body response)))
             (is (= "text/plain; charset=utf-8" (get-in response [:headers "Content-Type"])))
             (is (= "nosniff" (get-in response [:headers "X-Content-Type-Options"])))
             (is (= "same-origin" (get-in response [:headers "Cross-Origin-Resource-Policy"])))))
         (testing "a plugin that the signed question does not use is not served"
           (is (= "Not found." (guest-get 400 token (str plugin-b "/bundle"))))))))))

(deftest dashboard-token-test
  (do-with-plugins!
   ["guest-a" "guest-b"]
   (fn [_]
     (mt/with-temp [:model/Dashboard {dashboard-id :id} {:enable_embedding true :embedding_type "guest-embed"}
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
     (mt/with-temp [:model/Card {published :id} {:display "custom:guest-a" :enable_embedding true
                                                 :embedding_type "guest-embed"}
                    :model/Card {unpublished :id} {:display "custom:guest-a" :enable_embedding false
                                                   :embedding_type "guest-embed"}
                    :model/Card {archived :id} {:display "custom:guest-a" :enable_embedding true :archived true
                                                :embedding_type "guest-embed"}]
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
             (guest-get 400 (question-token archived) path))
           (testing "a question that does not exist"
             (guest-get 400 (question-token Integer/MAX_VALUE) path))
           (testing "embedding turned off"
             (mt/with-temporary-setting-values [enable-embedding-modular false]
               (is (= "Embedding is not enabled." (guest-get 400 (question-token published) path)))))
           (testing "no custom visualization feature"
             (mt/with-premium-features #{}
               (guest-get 402 (question-token published) path)))
           (testing "control: the same question is served when nothing is wrong"
             (guest-get 200 (question-token published) path))))))))

(deftest only-guest-embeds-get-plugins-test
  (do-with-plugins!
   ["guest-a"]
   (fn [{plugin-id "guest-a"}]
     (doseq [embedding-type ["guest-embed" "static-legacy" nil]
             :let [served? (= "guest-embed" embedding-type)]]
       (testing (str "embedding_type " (pr-str embedding-type))
         (mt/with-temp [:model/Card {card-id :id} {:display "custom:guest-a" :enable_embedding true
                                                   :embedding_type embedding-type}
                        :model/Dashboard {dashboard-id :id} {:enable_embedding true :embedding_type embedding-type}
                        :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
           (doseq [token [(question-token card-id) (dashboard-token dashboard-id)]]
             (is (= (if served? ["guest-a"] []) (listed-identifiers token)))
             (if served?
               (is (= "console.log('hi')" (guest-get 200 token (str plugin-id "/bundle"))))
               (is (= "Not found." (guest-get 400 token (str plugin-id "/bundle")))))))))
     (testing "a dashboard's own embedding_type counts, not that of its cards"
       (mt/with-temp [:model/Card {card-id :id} {:display "custom:guest-a" :enable_embedding true
                                                 :embedding_type "guest-embed"}
                      :model/Dashboard {dashboard-id :id} {:enable_embedding true :embedding_type "static-legacy"}
                      :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
         (is (= [] (listed-identifiers (dashboard-token dashboard-id)))))))))

(deftest guest-endpoints-refuse-previews-test
  (do-with-plugins!
   ["guest-a"]
   (fn [{plugin-id "guest-a"}]
     (mt/with-temp [:model/Card {published :id} {:display "custom:guest-a" :enable_embedding true
                                                 :embedding_type "guest-embed"}
                    :model/Card {unpublished :id} {:display "custom:guest-a" :enable_embedding false
                                                   :embedding_type "guest-embed"}]
       (doseq [path ["list" (str plugin-id "/bundle")]
               :let [url #(format "ee/custom-viz-plugin/guest/%s/%s" % path)]]
         (testing path
           (testing "an unsigned preview token is refused, an admin's included"
             (let [token (jwt-test/unsecured-token {:resource {:question published} :params {}})]
               (is (= "JWT `alg` cannot be `none`." (guest-get 400 token path)))
               (is (= "JWT `alg` cannot be `none`." (mt/user-http-request :crowberto :get 400 (url token))))))
           (testing "an admin gets no unpublished question"
             (is (= "Embedding is not enabled for this object."
                    (mt/user-http-request :crowberto :get 400 (url (question-token unpublished))))))))))))

(deftest preview-test
  (do-with-plugins!
   ["guest-a" "guest-b"]
   (fn [{plugin-a "guest-a" plugin-b "guest-b"}]
     (mt/with-temp [:model/Card {card-id :id} {:display "custom:guest-a" :enable_embedding false}
                    :model/Dashboard {dashboard-id :id} {:enable_embedding false}
                    :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
       (doseq [resource [{:question card-id} {:dashboard dashboard-id}]
               :let [token  (jwt-test/unsecured-token {:resource resource :params {}})
                     prefix (str "preview_embed/custom-viz-plugin/" token)
                     bundle (format "%s/%d/bundle" prefix plugin-a)]]
         (testing resource
           (testing "an admin gets the plugin of an unpublished item with an unsigned token"
             (is (=? [{:identifier "guest-a" :bundle_url (str "/api/" bundle)}]
                     (mt/user-http-request :crowberto :get 200 (str prefix "/list"))))
             (is (= "console.log('hi')" (mt/user-http-request :crowberto :get 200 bundle))))
           (testing "a plugin that the item does not use is not served"
             (mt/user-http-request :crowberto :get 404 (format "%s/%d/bundle" prefix plugin-b)))
           (doseq [path [(str prefix "/list") bundle]]
             (testing "anyone but an admin is refused"
               (is (= "You don't have permissions to do that." (mt/user-http-request :rasta :get 403 path)))
               (is (= "Unauthenticated" (client/client :get 401 path))))
             (testing "embedding turned off"
               (mt/with-temporary-setting-values [enable-embedding-modular false]
                 (is (= "Embedding is not enabled." (mt/user-http-request :crowberto :get 400 path)))))))
         (testing "without the feature there are no plugins"
           (mt/with-premium-features #{}
             (is (= [] (mt/user-http-request :crowberto :get 200 (str prefix "/list"))))
             (mt/user-http-request :crowberto :get 404 bundle))))))))
