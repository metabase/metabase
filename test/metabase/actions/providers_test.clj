(ns metabase.actions.providers-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.actions.http :as actions.http]
   [metabase.actions.providers :as providers]
   [metabase.http-request.core :as http-request]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest all-built-ins-valid-test
  (testing "Metabase ships the GitHub, Linear and Slack providers, by id"
    (is (= ["github" "linear" "slack"]
           (map :id (providers/all)))))
  (testing "each provider is one its schema accepts, and each of its templates is checked like an http_action"
    (doseq [provider (providers/all)]
      (testing (:id provider)
        (is (= nil (actions.http/provider-errors provider)))))))

(defn- github
  "The GitHub provider."
  []
  (providers/provider "github"))

(deftest provider-errors-test
  (let [broken (fn [f & args] (apply update-in (github) [:templates 0] f args))]
    (testing "the fixture itself is valid"
      (is (= nil (actions.http/provider-errors (github)))))
    (testing "each rule refuses the provider, naming where"
      (are [k provider] (contains? (actions.http/provider-errors provider) k)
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

        (keyword "templates[0].request.body")
        (broken assoc-in [:request :method] "GET")

        (keyword "templates[0].request.timeout_ms")
        (broken assoc-in [:request :timeout_ms] 5000)

        (keyword "templates[0].response.error_message")
        (broken assoc-in [:response :error_message] "errors.0.message")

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
      (is (= nil (actions.http/provider-errors (broken assoc :timeout_ms 5000 :sign_identity false)))))))

(deftest slots-prefixed-test
  (doseq [{provider-id :id :keys [secrets env]} (providers/all)
          {:keys [slot]}                        (concat secrets env)]
    (testing slot
      (is (str/starts-with? slot (str provider-id "_"))))))

(deftest env-slot-defaults-test
  (testing "the GitHub API root defaults to the public API"
    (is (= "https://api.github.com"
           (some #(when (= "github_api_url" (:slot %)) (:default %)) (:env (github))))))
  (testing "each secret of a provider may be sent to the default root of its env slots, so a provider works once its
            secrets are set"
    (doseq [{provider-id :id :keys [secrets env]} (providers/all)
            {:keys [slot default]}                env
            :when                                 default
            {:keys [allowed_hosts] :as secret}    secrets]
      (testing [provider-id slot (:slot secret)]
        (is (http-request/allowed-origin? (http-request/origin default) allowed_hosts))))))

(def ^:private draft-2-create-issue
  "The `create_issue` template of the GitHub provider, as the spec's Draft 2 writes it."
  {:id          "create_issue"
   :name        "Create an issue"
   :description "Open an issue in a repository"
   :config      [{:slug "owner" :name "Owner" :type "string" :required true}
                 {:slug "repo" :name "Repository" :type "string" :required true}]
   :parameters  [{:slug "title" :type "string" :required true :max_length 256}
                 {:slug "body" :type "string" :max_length 65536}]
   :request     {:method  "POST"
                 :url     "{{env.github_api_url}}/repos/{{config.owner}}/{{config.repo}}/issues"
                 :headers {:Accept               "application/vnd.github+json"
                           :Authorization        "Bearer {{secrets.github_token}}"
                           :X-GitHub-Api-Version "2022-11-28"}
                 :body    {:type "json" :content {:title "{{params.title}}" :body "{{params.body}}"}}}
   :response    {:success_status [201]
                 :error_message  "message"
                 :result         {:number "integer"
                                  :url    {:path "html_url" :type "string"}}}})

(deftest template-lookup-test
  (testing "a template by `provider/template`"
    (is (= draft-2-create-issue
           (providers/template "github/create_issue"))))
  (testing "an unknown template or provider, or a reference that isn't `provider/template`"
    (are [template-ref] (nil? (providers/template template-ref))
      "github/no_such_template"
      "no_such_provider/create_issue"
      "github"
      "github/create_issue/x"
      "")))

(deftest endpoint-test
  (mt/with-premium-features #{:data-apps}
    (testing "an admin lists the providers, with their slots and templates, at a route that no action id takes"
      (let [response (mt/user-http-request :crowberto :get 200 "action/template")]
        (is (= (map :id (providers/all))
               (map :id response)))
        (is (=? {:id        "github"
                 :name      "GitHub"
                 :icon      "github"
                 :secrets   [{:slot "github_token" :allowed_hosts ["https://api.github.com"]}]
                 :env       [{:slot "github_api_url" :default "https://api.github.com"}]
                 :templates #(some #{draft-2-create-issue} %)}
                (first response)))))
    (testing "only superusers list them"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "action/template"))))))

(deftest endpoint-feature-test
  (testing "without the data apps feature, which HTTP actions need, an admin can't list the providers"
    (mt/with-premium-features #{}
      (mt/user-http-request :crowberto :get 402 "action/template"))))

(deftest endpoint-not-in-data-app-scope-test
  (testing "a request a data app sends is refused, even an admin's"
    (mt/user-http-request :crowberto :get 403 "action/template"
                          {:request-options {:headers {"x-metabase-client" "data-app"}}})))
