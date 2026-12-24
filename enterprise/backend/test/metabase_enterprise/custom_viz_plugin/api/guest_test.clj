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

(defn- bodies-leak?
  "Does the response of `url` give out the code of one of the `identifiers`, or a list that names one?"
  [url identifiers]
  (let [body (pr-str (:body (client/client-full-response :get url)))]
    (boolean (some #(str/includes? body %) identifiers))))

(defn- refused?
  "Do both endpoints answer `token` with a 4xx, for the plugin with `plugin-id`, and give out none of the `identifiers`?"
  [token plugin-id identifiers]
  (every? (fn [url]
            (and (<= 400 (status url) 499)
                 (not (bodies-leak? url identifiers))))
          [(list-url token) (bundle-url token plugin-id)]))

(deftest guest-list-and-bundle-of-a-question-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {heatmap-id :id} (plugin-row "heatmap")
                   :model/CustomVizPlugin {gauge-id :id}   (plugin-row "gauge")
                   :model/Card             card            {:display          "custom:heatmap"
                                                            :enable_embedding true}]
      (testing "the list has only the custom visualization that the question draws, found by numeric ID or entity ID"
        (is (= #{"heatmap"} (listed-identifiers (embed-test/card-token (:id card)))))
        (is (= #{"heatmap"} (listed-identifiers (embed-test/card-token (:entity_id card))))))
      (testing "an entry names the guest URL of its bundle, and gives nothing beyond what the browser needs"
        (let [token (embed-test/card-token (:id card))]
          (is (= [{:id           heatmap-id
                   :identifier   "heatmap"
                   :display_name "heatmap"
                   :bundle_url   (str "/api/ee/custom-viz-plugin/guest/" token "/" heatmap-id "/bundle")
                   :bundle_hash  (t2/select-one-fn :bundle_hash :model/CustomVizPlugin :id heatmap-id)
                   :icon         nil
                   :warnings     []}]
                 (client/client :get 200 (list-url token))))))
      (testing "the code of the custom visualization that the question draws"
        (let [response (client/client-full-response :get (bundle-url (embed-test/card-token (:id card)) heatmap-id))]
          (is (= 200 (:status response)))
          (is (= (bundle-code "heatmap") (:body response)))
          (is (= {"Content-Type"                 "text/plain; charset=utf-8"
                  "X-Content-Type-Options"       "nosniff"
                  "Cross-Origin-Resource-Policy" "same-origin"
                  "Referrer-Policy"              "no-referrer"}
                 (select-keys (:headers response)
                              ["Content-Type" "X-Content-Type-Options" "Cross-Origin-Resource-Policy" "Referrer-Policy"])))))
      (testing "the code of an enabled custom visualization that the question doesn't draw is a 404 without the code"
        (let [response (client/client-full-response :get (bundle-url (embed-test/card-token (:id card)) gauge-id))]
          (is (= 404 (:status response)))
          (is (not (str/includes? (pr-str (:body response)) (bundle-code "gauge")))))))))

(deftest guest-dashboard-list-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin _              (plugin-row "first-viz")
                   :model/CustomVizPlugin _              (plugin-row "second-viz")
                   :model/CustomVizPlugin _              (plugin-row "archived-viz")
                   :model/CustomVizPlugin _              (plugin-row "unused-viz")
                   :model/Card            first-card     {:display "custom:first-viz"}
                   :model/Card            second-card    {:display "custom:second-viz"}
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
      (testing "the list has the custom visualizations of the cards that are drawn, not those of the table, text card, archived question or unused plugin; the questions themselves are not published"
        (is (false? (t2/select-one-fn :enable_embedding :model/Card :id (:id first-card))))
        (is (= #{"first-viz" "second-viz"} (listed-identifiers (embed-test/dash-token (:id dashboard)))))
        (is (= #{"first-viz" "second-viz"} (listed-identifiers (embed-test/dash-token (:entity_id dashboard)))))))))

(deftest guest-plugin-state-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {disabled-id :id} (plugin-row "disabled-viz" {:enabled false})
                   :model/CustomVizPlugin {on-id :id}       (plugin-row "on-viz")
                   :model/Card            disabled-card     {:display "custom:disabled-viz" :enable_embedding true}
                   :model/Card            on-card           {:display "custom:on-viz" :enable_embedding true}]
      (testing "a disabled custom visualization"
        (let [token (embed-test/card-token (:id disabled-card))]
          (is (= [] (client/client :get 200 (list-url token))))
          (is (= 404 (status (bundle-url token disabled-id))))))
      (testing "custom visualizations turned off for the whole Metabase"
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
      (let [leaks   ["heatmap" "console.log"]
            good    (embed-test/card-token (:id card))
            refuse? #(refused? % plugin-id leaks)]
        (testing "guard: a valid token gets a 200 from both endpoints"
          (is (= #{"heatmap"} (listed-identifiers good)))
          (is (= 200 (status (bundle-url good plugin-id)))))
        (testing "guard: a valid dashboard token gets a 200 from both endpoints"
          (let [token (embed-test/dash-token (:id published-dashboard))]
            (is (= #{"heatmap"} (listed-identifiers token)))
            (is (= 200 (status (bundle-url token plugin-id))))))
        (testing "an expired token"
          (is (refuse? (embed-test/card-token (:id card) {:exp (buddy-util/to-timestamp (t/minus (t/instant) (t/days 1)))}))))
        (testing "a token signed with the wrong key"
          (is (refuse? (binding [embed-test/*secret-key* (embed-test/random-embedding-secret-key)]
                         (embed-test/card-token (:id card))))))
        (testing "a question that is not published"
          (is (refuse? (embed-test/card-token (:id unpublished)))))
        (testing "a dashboard that is not published"
          (is (refuse? (embed-test/dash-token (:id unpublished-dashboard)))))
        (testing "an archived question"
          (is (refuse? (embed-test/card-token (:id archived)))))
        (testing "an archived dashboard"
          (is (refuse? (embed-test/dash-token (:id archived-dashboard)))))
        (testing "embedding turned off"
          (mt/with-temporary-setting-values [enable-embedding-modular false]
            (is (refuse? good))))
        (testing "a Metabase without the custom visualizations feature"
          (mt/with-premium-features #{}
            (is (= [402 402] (map status [(list-url good) (bundle-url good plugin-id)])))))))))

(deftest guest-preview-token-is-refused-test
  (with-guest-embedding!
    (mt/with-temp [:model/CustomVizPlugin {plugin-id :id} (plugin-row "heatmap")
                   :model/Card            card            {:display "custom:heatmap" :enable_embedding true}]
      (let [preview-token (jwt-test/unsecured-token {:resource {:question (:id card)} :params {}})]
        (testing "an admin who asks with the embed wizard's unsigned preview token"
          (is (= 400 (:status (mt/user-http-request-full-response :crowberto :get (list-url preview-token)))))
          (is (= 400 (:status (mt/user-http-request-full-response :crowberto :get (bundle-url preview-token plugin-id))))))))))
