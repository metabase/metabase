(ns metabase-enterprise.http-actions.providers-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.definition :as http-actions.definition]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.data-apps.core :as data-apps]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(deftest all-built-ins-valid-test
  (testing "Metabase ships the Linear and Slack providers"
    (is (= ["linear" "slack"]
           (map :id (providers/all))))
    (is (nil? (providers/template "github/create_issue"))))
  (testing "each provider is one its schema accepts, and each of its templates is checked like an http_action"
    (doseq [provider (providers/all)]
      (testing (:id provider)
        (is (= nil (http-actions.definition/provider-errors provider)))))))

(defn- github
  "The GitHub fixture provider, which only tests have."
  []
  (first (provider-tu/fixture-providers)))

(deftest provider-errors-test
  (let [broken (fn [f & args] (apply update-in (github) [:templates 0] f args))]
    (testing "the fixture itself is valid"
      (is (= nil (http-actions.definition/provider-errors (github)))))
    (testing "each rule refuses the provider, naming where"
      (are [k provider] (contains? (http-actions.definition/provider-errors provider) k)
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
    (testing "a slot named twice is named as Data Studio names it"
      (is (= "Each variable slot needs its own name: github_api_url."
             (:env (http-actions.definition/provider-errors (update (github) :env conj (first (:env (github)))))))))
    (testing "a config entry can't be a list"
      (is (contains? (http-actions.definition/provider-errors
                      (assoc-in (github) [:templates 0 :config 0]
                                {:slug "owner" :name "Owner" :type "list" :items {:type "string"}}))
                     (keyword "templates[0].config[0]"))))
    (testing "a template's own timeout and identity, which an action may override, are accepted"
      (is (= nil (http-actions.definition/provider-errors (broken assoc :timeout_ms 5000 :sign_identity false)))))
    (testing "a template's failure conditions are accepted"
      (is (= nil (http-actions.definition/provider-errors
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

(defn- do-with-template-action!
  "Calls `f` with a function of an expected status and parameters that runs, as Rasta in a data app, a saved action of
  the template `template-ref` with `config`, and an atom of the requests a local server answering with `handler` got,
  set up as [[actions-rest.tu/do-with-http-setup!]] says with `opts`."
  [template-ref config handler opts f]
  (actions-rest.tu/do-with-http-action!
   {:name                 (str "a" (mt/random-name))
    :type                 "http_action_provider"
    :http_action_provider (cond-> {:template template-ref}
                            config (assoc :config config))}
   handler opts
   (fn [{:keys [id]} requests]
     (mt/with-dynamic-fn-redefs [data-apps/http-action-grant (fn [_request _action _action-id] actions-rest.tu/app-grant)]
       (f (fn [status parameters]
            (mt/user-http-request :rasta :post status (format "action/%d/execute" id) {:parameters parameters}))
          requests)))))

(deftest slack-failure-when-test
  (testing "Slack's post_message fails on a 200 that says `ok: false`, and keeps its whole result on a success"
    (let [answer (atom nil)]
      (do-with-template-action!
       "slack/post_message" {:channel "C1"}
       (fn [_request] @answer)
       {:env-name "slack_api_url" :secret-name "slack_bot_token" :secret-value "xoxb-test"}
       (fn [call! _requests]
         (reset! answer (actions-rest.tu/json-response 200 {:ok false :error "not_in_channel"}))
         (is (= {:message "not_in_channel" :error-code "upstream-rejected" :upstream-status 200}
                (call! 400 {"text" "hi"})))
         (reset! answer (actions-rest.tu/json-response 200 {:ok true :channel "C1" :ts "1.2"}))
         (is (= {:ok true :channel "C1" :ts "1.2"}
                (call! 200 {"text" "hi"}))))))))

(def ^:private linear-status-types
  "The types of a Linear project status, `ProjectStatusType` in Linear's schema, in lifecycle order."
  ["backlog" "planned" "started" "paused" "completed" "canceled"])

(def ^:private linear-templates
  "Each Linear template: its reference, the path of the connection its result reads, its parameters, and
  `[parameters variables]` of calls, the variables being those a call with the parameters sends."
  [{:template-ref "linear/list_projects"
    :connection   "data.projects"
    :parameters   [{:slug "first" :type "integer" :min 1 :max 50 :default 50}
                   {:slug "after" :type "string"}
                   {:slug "include_archived" :type "boolean" :default false}
                   {:slug "status_type" :type "enum" :values linear-status-types}]
    :calls        [[{}
                    {"first" 50 "includeArchived" false}]
                   [{"first" 2 "after" "c1" "include_archived" true}
                    {"first" 2 "after" "c1" "includeArchived" true}]
                   [{"status_type" "started"}
                    {"first" 50 "includeArchived" false "statusType" "started"}]]}
   {:template-ref "linear/list_project_updates"
    :connection   "data.projectUpdates"
    :parameters   [{:slug "first" :type "integer" :min 1 :max 50 :default 50}
                   {:slug "after" :type "string"}
                   {:slug "project_id" :type "string"}
                   {:slug "project_status_type" :type "enum" :values linear-status-types}]
    :calls        [[{}
                    {"first" 50}]
                   [{"first" 2 "after" "c1"}
                    {"first" 2 "after" "c1"}]
                   [{"project_id" "p1"}
                    {"first" 50 "projectId" "p1"}]
                   [{"project_status_type" "started"}
                    {"first" 50 "projectStatusType" "started"}]
                   [{"project_id" "p1" "project_status_type" "planned"}
                    {"first" 50 "projectId" "p1" "projectStatusType" "planned"}]]}
   {:template-ref "linear/list_issues"
    :connection   "data.issues"
    :parameters   [{:slug "first" :type "integer" :min 1 :max 250 :default 50}
                   {:slug "after" :type "string"}
                   {:slug "include_archived" :type "boolean" :default false}
                   {:slug "project_id" :type "string"}
                   {:slug "project_status_type" :type "enum" :values linear-status-types}]
    :calls        [[{}
                    {"first" 50 "includeArchived" false}]
                   [{"first" 250 "after" "c1" "include_archived" true}
                    {"first" 250 "after" "c1" "includeArchived" true}]
                   [{"project_id" "p1"}
                    {"first" 50 "includeArchived" false "projectId" "p1"}]
                   [{"project_status_type" "started"}
                    {"first" 50 "includeArchived" false "projectStatusType" "started"}]
                   [{"project_id" "p1" "project_status_type" "planned"}
                    {"first" 50 "includeArchived" false "projectId" "p1" "projectStatusType" "planned"}]]}])

(defn- linear-definition
  "The definition an action of the Linear template `template-ref` resolves to."
  [template-ref]
  (http-actions.resolve/resolve-definition {:name                 "linearPage"
                                            :type                 :http_action_provider
                                            :http_action_provider {:template template-ref}}))

(deftest linear-templates-resolve-test
  (doseq [{:keys [template-ref connection parameters]} linear-templates]
    (testing template-ref
      (let [definition (linear-definition template-ref)]
        (testing "resolves to a POST of a GraphQL query to the API root, with the API key as it is, and a page of
                  results, failing on any GraphQL errors"
          (is (=? {:parameters parameters
                   :secrets    ["linear_api_key"]
                   :env        ["linear_api_url"]
                   :request    {:method  "POST"
                                :url     "{{env.linear_api_url}}/graphql"
                                :headers {:Authorization "{{secrets.linear_api_key}}"}
                                :body    {:type "graphql" :query string?}}
                   :response   {:failure_when  [{:path "errors"}]
                                :error_message "errors[0].message"
                                :result        {:nodes         {:path (str connection ".nodes") :type "json"}
                                                :has_next_page {:path (str connection ".pageInfo.hasNextPage")
                                                                :type "boolean"}
                                                :end_cursor    {:path (str connection ".pageInfo.endCursor")
                                                                :type "string"}}}}
                  definition))
          (is (= (count parameters) (count (:parameters definition)))))
        (testing "only reads, so it keeps its result for 5 minutes"
          (is (nil? (http-request/write-reason (:request definition) (http-request/template-names (:request definition)))))
          (is (= 300 (http-actions.resolve/cache-ttl-seconds definition))))))))

(def ^:private linear-server
  "The options of [[do-with-template-action!]] for the Linear provider, with an API key."
  {:env-name "linear_api_url" :secret-name "linear_api_key" :secret-value "lin_api_test"})

(deftest linear-request-test
  (testing "a Linear template sends its query as written, and only the paging variables it has"
    (doseq [{:keys [template-ref connection calls]} linear-templates
            :let [[data-key connection-key] (str/split connection #"\.")
                  query                     (get-in (linear-definition template-ref) [:request :body :query])]
            [parameters variables] calls]
      (testing [template-ref parameters]
        (do-with-template-action!
         template-ref nil
         (fn [_request]
           (actions-rest.tu/json-response 200 {data-key {connection-key {:pageInfo {:hasNextPage true :endCursor "c2"}
                                                                         :nodes    [{:id "n1"}]}}}))
         linear-server
         (fn [call! requests]
           (is (= {:nodes [{:id "n1"}] :has_next_page true :end_cursor "c2"}
                  (call! 200 parameters)))
           (let [[sent & more] @requests]
             (is (empty? more))
             (is (= {"query" query "variables" variables}
                    (json/decode (:body sent)))))))))))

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
