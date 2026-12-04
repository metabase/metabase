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
    (testing "a config entry can't be a list"
      (is (contains? (actions.http/provider-errors
                      (assoc-in (github) [:templates 0 :config 0]
                                {:slug "owner" :name "Owner" :type "list" :items {:type "string"}}))
                     (keyword "templates[0].config[0]"))))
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

(defn- do-with-provider-server!
  "Call `f` with an atom of the requests that a local server answering with `handler` gets, set up as
  [[actions-rest.tu/do-with-http-setup!]] says with `opts`, and every call granted as a data app's."
  [handler opts f]
  (actions-rest.tu/do-with-http-setup!
   handler opts
   (fn [_base-url requests]
     (mt/with-model-cleanup [:model/Action]
       (mt/with-dynamic-fn-redefs [data-apps/http-action-grant
                                   (fn [_request _action _action-id] actions-rest.tu/app-grant)]
         (f requests))))))

(defn- template-runner
  "Create an action of the template `template-ref` with `config` as an admin, and return a function of an expected
  status and parameters that runs it as Rasta and returns the response."
  [template-ref config]
  (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "action"
                                           {:name                 (str "a" (mt/random-name))
                                            :type                 "http_action_provider"
                                            :http_action_provider (cond-> {:template template-ref}
                                                                    config (assoc :config config))})]
    (fn [status parameters]
      (mt/user-http-request :rasta :post status (format "action/%d/execute" id) {:parameters parameters}))))

(deftest slack-failure-when-test
  (testing "Slack's post_message fails on a 200 that says `ok: false`, and keeps its whole result on a success"
    (let [answer (atom nil)]
      (actions-rest.tu/do-with-http-action!
       {:name                 (str "a" (mt/random-name))
        :type                 "http_action_provider"
        :http_action_provider {:template "slack/post_message" :config {:channel "C1"}}}
       (fn [_request] @answer)
       {:env-name "slack_api_url" :secret-name "slack_bot_token" :secret-value "xoxb-test"}
       (fn [{:keys [id]} _requests]
         (let [post! (fn [status]
                       (mt/user-http-request :rasta :post status (format "action/%d/execute" id)
                                             {:parameters {"text" "hi"}}))]
           (mt/with-dynamic-fn-redefs [data-apps/http-action-grant
                                       (fn [_request _action _action-id] actions-rest.tu/app-grant)]
             (reset! answer (actions-rest.tu/json-response 200 {:ok false :error "not_in_channel"}))
             (is (= {:message "not_in_channel" :error-code "upstream-rejected" :upstream-status 200}
                    (post! 400)))
             (reset! answer (actions-rest.tu/json-response 200 {:ok true :channel "C1" :ts "1.2"}))
             (is (= {:ok true :channel "C1" :ts "1.2"}
                    (post! 200))))))))))

(def ^:private linear-list-projects-query
  "The query of `linear/list_projects`. Linear's API answered it with a 401, not a 400, when sent with no key, so it is
  valid against Linear's schema: a change to it needs that check again."
  "query ListProjects($first: Int!, $after: String, $includeArchived: Boolean, $statusType: String) {
  projects(
    first: $first
    after: $after
    includeArchived: $includeArchived
    filter: { status: { type: { eq: $statusType } } }
  ) {
    pageInfo { hasNextPage endCursor }
    nodes {
      id
      name
      description
      url
      icon
      color
      status { name type }
      health
      progress
      startDate
      targetDate
      createdAt
      updatedAt
      completedAt
      canceledAt
      lead { id name email }
      teams(first: 10) { pageInfo { hasNextPage } nodes { id key name } }
      initiatives(first: 10) { pageInfo { hasNextPage } nodes { id name } }
      projectUpdates(first: 1, orderBy: createdAt) { nodes { id createdAt health body url user { name } } }
    }
  }
}
")

(def ^:private linear-list-project-updates-query
  "The query of `linear/list_project_updates`, checked as [[linear-list-projects-query]] was."
  "query ListProjectUpdates($first: Int!, $after: String, $projectId: ID, $projectStatusType: String) {
  projectUpdates(
    first: $first
    after: $after
    orderBy: createdAt
    filter: { project: { id: { eq: $projectId }, status: { type: { eq: $projectStatusType } } } }
  ) {
    pageInfo { hasNextPage endCursor }
    nodes {
      id
      createdAt
      updatedAt
      health
      body
      url
      user { id name email }
      project { id name url }
    }
  }
}
")

(def ^:private linear-list-issues-query
  "The query of `linear/list_issues`, checked as [[linear-list-projects-query]] was."
  "query ListIssues($first: Int!, $after: String, $includeArchived: Boolean, $projectId: ID, $projectStatusType: String) {
  issues(
    first: $first
    after: $after
    includeArchived: $includeArchived
    filter: { project: { id: { eq: $projectId }, status: { type: { eq: $projectStatusType } } } }
  ) {
    pageInfo { hasNextPage endCursor }
    nodes {
      id
      identifier
      title
      url
      priority
      priorityLabel
      estimate
      createdAt
      updatedAt
      startedAt
      completedAt
      canceledAt
      archivedAt
      dueDate
      trashed
      state { id name type }
      team { id key name }
      project { id name }
      assignee { id name email }
      labels(first: 10) { pageInfo { hasNextPage } nodes { id name } }
    }
  }
}
")

(def ^:private linear-status-types
  "The types of a Linear project status, `ProjectStatusType` in Linear's schema, in lifecycle order."
  ["backlog" "planned" "started" "paused" "completed" "canceled"])

(def ^:private linear-templates
  "Each Linear template: its reference, its query, the path of the connection its result reads, its parameters, and
  `[parameters variables]` of calls, the variables being those a call with the parameters sends."
  [{:template-ref "linear/list_projects"
    :query        linear-list-projects-query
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
    :query        linear-list-project-updates-query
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
    :query        linear-list-issues-query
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

(deftest linear-templates-resolve-test
  (doseq [{:keys [template-ref query connection parameters]} linear-templates]
    (testing template-ref
      (let [definition (actions.http/resolve-definition {:name                 "linearPage"
                                                         :type                 :http_action_provider
                                                         :http_action_provider {:template template-ref}})]
        (testing "resolves to a POST of its GraphQL query to the API root, with the API key as it is, and a page of
                  results, failing on any GraphQL errors"
          (is (=? {:parameters parameters
                   :secrets    ["linear_api_key"]
                   :env        ["linear_api_url"]
                   :request    {:method  "POST"
                                :url     "{{env.linear_api_url}}/graphql"
                                :headers {:Authorization "{{secrets.linear_api_key}}"}
                                :body    {:type "graphql" :query query}}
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
          (is (not (http-request/graphql-writes? query)))
          (is (= 300 (actions.http/cache-ttl-seconds definition))))))))

(def ^:private linear-server
  "The options of [[do-with-provider-server!]] for the Linear provider, with an API key."
  {:env-name "linear_api_url" :secret-name "linear_api_key" :secret-value "lin_api_test"})

(deftest linear-request-test
  (testing "a Linear template sends the API key without `Bearer`, its query as written, and only the paging variables
            it has"
    (doseq [{:keys [template-ref query connection calls]} linear-templates
            :let                                           [[data-key connection-key] (str/split connection #"\.")]
            [parameters variables]                         calls]
      (testing [template-ref parameters]
        (do-with-provider-server!
         (fn [_request]
           (actions-rest.tu/json-response 200 {data-key {connection-key {:pageInfo {:hasNextPage true :endCursor "c2"}
                                                                         :nodes    [{:id "n1"}]}}}))
         linear-server
         (fn [requests]
           (is (= {:nodes [{:id "n1"}] :has_next_page true :end_cursor "c2"}
                  ((template-runner template-ref nil) 200 parameters)))
           (let [[sent & more] @requests]
             (is (empty? more))
             (is (= :post (:request-method sent)))
             (is (= "/graphql" (:uri sent)))
             (is (= "lin_api_test" (get-in sent [:headers "authorization"])))
             (is (= "application/json" (get-in sent [:headers "content-type"])))
             (is (= {"query" query "variables" variables}
                    (json/decode (:body sent)))))))))))

(deftest linear-page-size-test
  (testing "a Linear template refuses a page larger than its cap, which keeps a page under the 1 MB response cap, before
            calling Linear"
    (doseq [{:keys [template-ref parameters]} linear-templates
            :let                              [cap (some #(when (= "first" (:slug %)) (:max %)) parameters)]]
      (testing [template-ref cap]
        (do-with-provider-server!
         (fn [_request] (actions-rest.tu/json-response 200 {}))
         linear-server
         (fn [requests]
           (is (=? {:error-code "invalid-parameters" :errors {:first some?}}
                   ((template-runner template-ref nil) 400 {"first" (inc cap)})))
           (is (empty? @requests))))))))

(deftest linear-status-type-values-test
  (testing "a Linear template refuses a status type Linear doesn't have, before calling Linear"
    (doseq [[template-ref slug] [["linear/list_projects" "status_type"]
                                 ["linear/list_project_updates" "project_status_type"]
                                 ["linear/list_issues" "project_status_type"]]]
      (testing [template-ref slug]
        (do-with-provider-server!
         (fn [_request] (actions-rest.tu/json-response 200 {}))
         linear-server
         (fn [requests]
           (is (= {(keyword slug) "This value must be one of backlog, planned, started, paused, completed, canceled."}
                  (:errors ((template-runner template-ref nil) 400 {slug "live"}))))
           (is (empty? @requests))))))))

(deftest linear-last-page-test
  (testing "on the last page, whose cursor Linear answers as null, the call succeeds and its result leaves the cursor
            out, as it does any field the response doesn't have"
    (doseq [{:keys [template-ref connection]} linear-templates
            :let                              [[data-key connection-key] (str/split connection #"\.")]]
      (testing template-ref
        (do-with-provider-server!
         (fn [_request]
           (actions-rest.tu/json-response 200 {data-key {connection-key {:pageInfo {:hasNextPage false :endCursor nil}
                                                                         :nodes    []}}}))
         linear-server
         (fn [_requests]
           (is (= {:nodes [] :has_next_page false}
                  ((template-runner template-ref nil) 200 {"after" "c9"})))))))))

(deftest linear-graphql-errors-test
  (testing "a Linear answer with GraphQL errors fails with the first one's message, even with a 200, and isn't kept"
    (doseq [{:keys [template-ref]} linear-templates]
      (testing template-ref
        (do-with-provider-server!
         (fn [_request]
           (actions-rest.tu/json-response 200 {:data nil :errors [{:message "Entity not found: Project"}]}))
         linear-server
         (fn [requests]
           (let [run! (template-runner template-ref nil)]
             (dotimes [_ 2]
               (is (= {:message "Entity not found: Project" :error-code "upstream-rejected" :upstream-status 200}
                      (run! 400 {}))))
             (is (= 2 (count @requests))))))))))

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
