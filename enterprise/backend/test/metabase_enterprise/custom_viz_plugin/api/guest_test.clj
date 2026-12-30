(ns ^:synchronized metabase-enterprise.custom-viz-plugin.api.guest-test
  "Tests for the `/api/ee/custom-viz-plugin/guest` endpoints: the custom visualizations a guest embed needs, authorized
  by the embed's signed token."
  (:require
   [buddy.sign.util :as buddy-util]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.custom-viz-plugin.test-util :as cvp.tu]
   [metabase.embedding-rest.api.embed-test :as embed-test]
   [metabase.embedding.jwt-test :as jwt-test]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- bundle-code [identifier]
  (str "console.log('" identifier "')"))

(defn- plugin-row
  "A CustomVizPlugin row that an admin uploaded: active, enabled, with a bundle that reads `(bundle-code identifier)`."
  [identifier & [{:keys [code] :as overrides}]]
  (let [bundle (cvp.tu/make-tgz-bytes [["metabase-plugin.json" (json/encode {:name identifier})]
                                       ["dist/index.js" (or code (bundle-code identifier))]])]
    (merge {:identifier   identifier
            :display_name identifier
            :status       :active
            :enabled      true
            :bundle       bundle
            :bundle_hash  (cvp.tu/bundle-hash bundle)}
           (dissoc overrides :code))))

(defn- do-with-guest-embedding! [f]
  (mt/with-premium-features #{:custom-viz}
    (mt/with-temporary-setting-values [csp-img-enabled true
                                       custom-viz-enabled true]
      (embed-test/with-embedding-enabled-and-new-secret-key!
        (f)))))

(defmacro ^:private with-guest-embedding!
  "Embedding is on, the secret key is new, and custom visualizations are on."
  [& body]
  `(do-with-guest-embedding! (fn [] ~@body)))

(defn- list-url [token] (str "ee/custom-viz-plugin/guest/" token "/list"))
(defn- bundle-url [token plugin-id] (str "ee/custom-viz-plugin/guest/" token "/" plugin-id "/bundle"))

(defn- listed-identifiers [token]
  (into #{} (map :identifier) (client/client :get 200 (list-url token))))

(defn- status [url]
  (:status (client/client-full-response :get url)))

(defn- refusals
  "The distinct error messages of both endpoints for `token`, which they must refuse with a 400."
  [token plugin-id]
  (distinct (map #(client/client :get 400 %)
                 [(list-url token) (bundle-url token plugin-id)])))

(deftest guest-list-and-bundle-of-a-question-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {heatmap-id :id} (plugin-row "heatmap")
                   :model/CustomVizPlugin {gauge-id :id}   (plugin-row "gauge")
                   :model/Card             card            {:display          "custom:heatmap"
                                                            :enable_embedding true}]
      (testing "a question found by entity ID lists only the custom visualization that it draws"
        (is (= #{"heatmap"} (listed-identifiers (embed-test/card-token (:entity_id card))))))
      (testing "an entry has the guest URL of its bundle, and nothing beyond what the browser needs"
        (let [token (embed-test/card-token (:id card))]
          (is (= [{:id           heatmap-id
                   :identifier   "heatmap"
                   :display_name "heatmap"
                   :bundle_url   (str "/api/ee/custom-viz-plugin/guest/" token "/" heatmap-id "/bundle")
                   :bundle_hash  (t2/select-one-fn :bundle_hash :model/CustomVizPlugin :id heatmap-id)
                   :icon         nil
                   :warnings     []}]
                 (client/client :get 200 (list-url token))))))
      (testing "returns the code of the custom visualization that the question draws, with safe headers"
        (let [response (client/client-full-response :get (bundle-url (embed-test/card-token (:id card)) heatmap-id))]
          (is (= 200 (:status response)))
          (is (= (bundle-code "heatmap") (:body response)))
          (is (= {"Content-Type"                 "text/plain; charset=utf-8"
                  "X-Content-Type-Options"       "nosniff"
                  "Cross-Origin-Resource-Policy" "same-origin"
                  "Referrer-Policy"              "no-referrer"}
                 (select-keys (:headers response)
                              ["Content-Type" "X-Content-Type-Options" "Cross-Origin-Resource-Policy" "Referrer-Policy"])))))
      (testing "refuses the code of a custom visualization that the question doesn't use"
        (let [response (client/client-full-response :get (bundle-url (embed-test/card-token (:id card)) gauge-id))]
          (is (= 404 (:status response)))
          (is (not (str/includes? (pr-str (:body response)) (bundle-code "gauge")))))))))

(deftest guest-dashboard-list-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin _              (plugin-row "first-viz")
                   :model/CustomVizPlugin _              (plugin-row "second-viz")
                   :model/CustomVizPlugin _              (plugin-row "archived-viz")
                   :model/Card            first-card     {:display "custom:first-viz" :enable_embedding false}
                   :model/Card            second-card    {:display "custom:second-viz" :enable_embedding false}
                   :model/Card            table-card     {:display "table"}
                   :model/Card            archived-card  {:display "custom:archived-viz" :archived true}
                   :model/Dashboard       dashboard      {:enable_embedding true}
                   :model/DashboardCard   _              {:dashboard_id (:id dashboard) :card_id (:id first-card)}
                   :model/DashboardCard   _              {:dashboard_id (:id dashboard) :card_id (:id second-card)}
                   :model/DashboardCard   _              {:dashboard_id (:id dashboard) :card_id (:id table-card)}
                   :model/DashboardCard   _              {:dashboard_id (:id dashboard) :card_id nil
                                                          :visualization_settings {:virtual_card {:display "text"}
                                                                                   :text         "hello"}}
                   :model/DashboardCard   _              {:dashboard_id (:id dashboard) :card_id (:id archived-card)}]
      (testing "lists only the custom visualizations of the cards that are drawn, even though the questions are not published"
        (is (= #{"first-viz" "second-viz"} (listed-identifiers (embed-test/dash-token (:id dashboard)))))
        (is (= #{"first-viz" "second-viz"} (listed-identifiers (embed-test/dash-token (:entity_id dashboard)))))))))

(deftest guest-plugin-state-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {disabled-id :id} (plugin-row "disabled-viz" {:enabled false})
                   :model/CustomVizPlugin {on-id :id}       (plugin-row "on-viz")
                   :model/Card            disabled-card     {:display "custom:disabled-viz" :enable_embedding true}
                   :model/Card            on-card           {:display "custom:on-viz" :enable_embedding true}]
      (testing "a disabled custom visualization is not listed, and its code is a 404"
        (let [token (embed-test/card-token (:id disabled-card))]
          (is (= [] (client/client :get 200 (list-url token))))
          (is (= 404 (status (bundle-url token disabled-id))))))
      (testing "turning custom visualizations off empties the list, and the code is a 404"
        (let [token (embed-test/card-token (:id on-card))]
          (is (= #{"on-viz"} (listed-identifiers token)) "guard: on, the same question lists its plugin")
          (mt/with-temporary-setting-values [custom-viz-enabled false]
            (is (= [] (client/client :get 200 (list-url token))))
            (is (= 404 (status (bundle-url token on-id))))))))))

(deftest guest-refused-requests-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {plugin-id :id} (plugin-row "heatmap")
                   :model/Card            card            {:display "custom:heatmap" :enable_embedding true}
                   :model/Card            unpublished     {:display "custom:heatmap"}
                   :model/Card            archived        {:display "custom:heatmap" :enable_embedding true :archived true}
                   :model/Dashboard       published-dashboard   {:enable_embedding true}
                   :model/Dashboard       unpublished-dashboard {}
                   :model/Dashboard       archived-dashboard    {:enable_embedding true :archived true}
                   :model/DashboardCard   _                     {:dashboard_id (:id published-dashboard) :card_id (:id card)}
                   :model/DashboardCard   _                     {:dashboard_id (:id unpublished-dashboard) :card_id (:id card)}
                   :model/DashboardCard   _                     {:dashboard_id (:id archived-dashboard) :card_id (:id card)}]
      (let [good (embed-test/card-token (:id card))]
        (testing "a valid question token opens both endpoints"
          (is (= #{"heatmap"} (listed-identifiers good)))
          (is (= 200 (status (bundle-url good plugin-id)))))
        (testing "a valid dashboard token opens both endpoints"
          (let [token (embed-test/dash-token (:id published-dashboard))]
            (is (= #{"heatmap"} (listed-identifiers token)))
            (is (= 200 (status (bundle-url token plugin-id))))))
        (testing "refuses an expired token"
          (is (=? [#"Token is expired.*"]
                  (refusals (embed-test/card-token (:id card) {:exp (buddy-util/to-timestamp (t/minus (t/instant) (t/days 1)))})
                            plugin-id))))
        (testing "refuses a token signed with the wrong key"
          (is (= ["Message seems corrupt or manipulated"]
                 (refusals (embed-test/with-new-secret-key! (embed-test/card-token (:id card))) plugin-id))))
        (testing "refuses a question that is not published"
          (is (= ["Embedding is not enabled for this object."]
                 (refusals (embed-test/card-token (:id unpublished)) plugin-id))))
        (testing "refuses a dashboard that is not published"
          (is (= ["Embedding is not enabled for this object."]
                 (refusals (embed-test/dash-token (:id unpublished-dashboard)) plugin-id))))
        (testing "refuses an archived question"
          (is (= ["The object has been archived."]
                 (refusals (embed-test/card-token (:id archived)) plugin-id))))
        (testing "refuses an archived dashboard"
          (is (= ["The object has been archived."]
                 (refusals (embed-test/dash-token (:id archived-dashboard)) plugin-id))))
        (testing "refuses a valid token when embedding is off"
          (mt/with-temporary-setting-values [enable-embedding-modular false]
            (is (= ["Embedding is not enabled."]
                   (refusals good plugin-id)))))
        (testing "returns 402 without the custom visualizations feature"
          (mt/with-premium-features #{}
            (doseq [url [(list-url good) (bundle-url good plugin-id)]]
              (mt/assert-has-premium-feature-error "Custom Visualizations" (client/client :get 402 url)))))))))

(deftest guest-preview-token-is-refused-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {plugin-id :id} (plugin-row "heatmap")
                   :model/Card            card            {:display "custom:heatmap" :enable_embedding true}]
      (let [preview-token (jwt-test/unsecured-token {:resource {:question (:id card)} :params {}})]
        (testing "refuses the embed wizard's unsigned preview token, even from an admin"
          (doseq [url [(list-url preview-token) (bundle-url preview-token plugin-id)]]
            (is (= "JWT `alg` cannot be `none`." (mt/user-http-request :crowberto :get 400 url)))))))))
