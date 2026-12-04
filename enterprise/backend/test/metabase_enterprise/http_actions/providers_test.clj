(ns metabase-enterprise.http-actions.providers-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.impl :as http-actions.impl]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.data-apps.core :as data-apps]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest all-built-ins-valid-test
  (testing "Metabase ships the Slack provider only"
    (is (= ["slack"]
           (map :id (providers/all))))
    (is (nil? (providers/template "github/create_issue"))))
  (testing "each provider is one its schema accepts, and each of its templates is checked like an http_action"
    (doseq [provider (providers/all)]
      (testing (:id provider)
        (is (= nil (http-actions.impl/provider-errors provider)))))))

(defn- github
  "The GitHub fixture provider, which only tests have."
  []
  (first (provider-tu/fixture-providers)))

(deftest provider-errors-test
  (let [broken (fn [f & args] (apply update-in (github) [:templates 0] f args))]
    (testing "the fixture itself is valid"
      (is (= nil (http-actions.impl/provider-errors (github)))))
    (testing "each rule refuses the provider, naming where"
      (are [k provider] (contains? (http-actions.impl/provider-errors provider) k)
        :templates
        (update (github) :templates conj (first (:templates (github))))

        :secrets
        (update (github) :secrets conj (first (:secrets (github))))

        :env
        (update (github) :env conj (first (:env (github))))

        (keyword "templates[0].secrets")
        (broken assoc-in [:request :headers :Authorization] "Bearer {{secrets.other_token}}")

        (keyword "templates[0].env")
        (broken assoc-in [:request :url] "{{env.other_url}}/repos")

        (keyword "templates[0].config")
        (broken assoc-in [:request :url] "{{env.github_api_url}}/repos/{{config.org}}")

        (keyword "templates[0].config")
        (broken update :config conj {:slug "owner" :name "Owner" :type "string"})

        (keyword "templates[0].parameters")
        (broken assoc-in [:request :body :content :labels] "{{params.labels}}")

        (keyword "templates[0].request.url")
        (broken assoc-in [:request :url] "https://{{config.owner}}.example.com/issues")

        (keyword "templates[0].request.timeout_ms")
        (broken assoc-in [:request :timeout_ms] 5000)

        (keyword "templates[0].response.failure_when[0].equals")
        (broken assoc-in [:response :failure_when] [{:path "ok" :equals nil}])

        (keyword "templates[0].response.failure_when[0]")
        (broken assoc-in [:response :failure_when] [{:path "ok" :equals false :absent true}])

        (keyword "templates[0].config[0].name")
        (broken update-in [:config 0] dissoc :name)

        (keyword "env[0].default")
        (assoc-in (github) [:env 0 :default] "https://api.github.com?v=3")

        (keyword "env[0].default")
        (assoc-in (github) [:env 0 :default] "https://api.github.com/")

        (keyword "secrets[0].allowed_hosts[0]")
        (assoc-in (github) [:secrets 0 :allowed_hosts] ["api.github.com"])

        :id
        (assoc (github) :id "GitHub")))
    (testing "a template's own timeout and identity, which an action may override, are accepted"
      (is (= nil (http-actions.impl/provider-errors (broken assoc :timeout_ms 5000 :sign_identity false)))))
    (testing "a template's failure conditions are accepted"
      (is (= nil (http-actions.impl/provider-errors
                  (broken assoc-in [:response :failure_when] [{:path "ok" :equals false}
                                                              {:path "data" :absent true}
                                                              {:path "errors"}])))))))

(deftest slots-prefixed-test
  (doseq [{provider-id :id :keys [secrets env]} (providers/all)
          {:keys [slot]}                        (concat secrets env)]
    (testing slot
      (is (str/starts-with? slot (str provider-id "_"))))))

(deftest env-slot-defaults-test
  (testing "the Slack API root defaults to the public API"
    (is (= "https://slack.com/api"
           (some #(when (= "slack_api_url" (:slot %)) (:default %)) (:env (providers/provider "slack"))))))
  (testing "each secret of a provider may be sent to the default root of its env slots, so a provider works once its
            secrets are set"
    (doseq [{provider-id :id :keys [secrets env]} (providers/all)
            {:keys [slot default]}                env
            :when                                 default
            {:keys [allowed_hosts] :as secret}    secrets]
      (testing [provider-id slot (:slot secret)]
        (is (http-request/allowed-origin? (http-request/origin default) allowed_hosts))))))

(deftest slack-failure-when-test
  (testing "Slack's post_message fails on a 200 that says `ok: false`, and keeps its whole result on a success"
    (let [answer (atom nil)]
      (actions-rest.tu/do-with-fresh-http-action-throttle!
       (fn []
         (mt/with-premium-features #{:data-apps}
           (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
             (actions-rest.tu/do-with-server
              (fn [_request] @answer)
              (fn [base-url _requests]
                (mt/with-temp [:model/HttpRequestEnv    _ {:name "slack_api_url" :value base-url}
                               :model/HttpRequestSecret _ {:name          "slack_bot_token"
                                                           :value         "xoxb-test"
                                                           :allowed_hosts [base-url]}]
                  (mt/with-model-cleanup [:model/Action]
                    (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "action"
                                                             {:name                 (str "a" (mt/random-name))
                                                              :type                 "http_action_provider"
                                                              :http_action_provider {:template "slack/post_message"
                                                                                     :config   {:channel "C1"}}})
                          post!        (fn [status]
                                         (mt/user-http-request :rasta :post status (format "action/%d/execute" id)
                                                               {:parameters {"text" "hi"}}))]
                      (mt/with-dynamic-fn-redefs [data-apps/http-action-grant
                                                  (fn [_request _action _action-id]
                                                    {:http-grant :data-app
                                                     :data-app   {:id 1 :slug "ops" :entity_id "app_entity_id_0"}})]
                        (reset! answer (actions-rest.tu/json-response 200 {:ok false :error "not_in_channel"}))
                        (is (= {:message "not_in_channel" :error-code "upstream-rejected" :upstream-status 200}
                               (post! 400)))
                        (reset! answer (actions-rest.tu/json-response 200 {:ok true :channel "C1" :ts "1.2"}))
                        (is (= {:ok true :channel "C1" :ts "1.2"}
                               (post! 200))))))))))))))))

(deftest template-lookup-test
  (provider-tu/with-fixture-providers
    (testing "a template by `provider/template`"
      (is (=? {:id "create_issue" :request {:url "{{env.github_api_url}}/repos/{{config.owner}}/{{config.repo}}/issues"}}
              (providers/template "github/create_issue"))))
    (testing "an unknown template or provider, or a reference that isn't `provider/template`"
      (are [template-ref] (nil? (providers/template template-ref))
        "github/no_such_template"
        "no_such_provider/create_issue"
        "github"
        "github/create_issue/x"
        ""))))

(deftest endpoint-test
  (provider-tu/with-fixture-providers
    (mt/with-premium-features #{:data-apps}
      (testing "an admin lists the providers, with their slots and templates"
        (let [response (mt/user-http-request :crowberto :get 200 "ee/http-action/template")]
          (is (= (map :id (providers/all))
                 (map :id response)))
          (is (=? {:id        "github"
                   :name      "GitHub"
                   :icon      "github"
                   :secrets   [{:slot "github_token" :allowed_hosts ["https://api.github.com"]}]
                   :env       [{:slot "github_api_url" :default "https://api.github.com"}]
                   :templates #(some (comp #{"create_issue"} :id) %)}
                  (first response))))))))
