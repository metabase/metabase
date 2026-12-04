(ns metabase.actions.http-provider-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.actions-rest.test-util :refer [do-with-fresh-http-action-throttle! do-with-server json-response]]
   [metabase.actions.core :as actions]
   [metabase.actions.http :as actions.http]
   [metabase.actions.models :as actions.models]
   [metabase.actions.providers :as providers]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.http-request.core :as http-request]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(defn- fixture
  "The test backend's `actions/file_bug_report.yaml`, an action that uses the GitHub `create_issue` template, as git
  holds it."
  []
  (yaml/parse-string (slurp (io/resource "http_actions/file_bug_report.yaml"))))

(defn- template-action
  "An action that uses the template `template-ref` with `definition`, the rest of its `http_action_provider` map, as the
  API takes it, with a name no other action has."
  [template-ref definition]
  {:name                 (str "a" (mt/random-name))
   :type                 "http_action_provider"
   :http_action_provider (assoc definition :template template-ref)})

(defn- create!
  "Create `action` through the API as an admin, expecting `status`, 200 by default."
  ([action]
   (create! action 200))
  ([action status]
   (mt/user-http-request :crowberto :post status "action" action)))

(defn- thrown
  "The ex-data of what `thunk` throws, with its `:message`, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(def ^:private app-grant
  "The grant a data app gives."
  {:http-grant :data-app :data-app {:id 1 :slug "ops" :entity_id "app_entity_id_00000000"}})

(defn- execute!
  "Run `action` with `params` as Rasta under [[app-grant]]."
  [action params]
  (mt/with-test-user :rasta
    (actions/execute-action! action params app-grant)))

(defn- github-mock
  "GitHub's create-issue as the test backend mocks it under `/github`: 201 with the issue for the token
  `github-test-token`, 401 otherwise."
  [{:keys [uri headers]}]
  (cond
    (not= "Bearer github-test-token" (get headers "authorization"))
    (json-response 401 {:message "Bad credentials"})

    (= "/github/repos/metabase/support/issues" uri)
    (json-response 201 {:number 1 :state "open" :html_url "https://github.example/metabase/support/issues/1"})

    :else
    (json-response 404 {:message "Not Found"})))

(defn- do-with-github-mock!
  "Call `f` with the base URL of a server answering as [[github-mock]] and an atom of the requests it got, the server
  being reachable, with the data apps feature, `github_api_url` pointing at its `/github`, and the secret
  `secret-name` holding the mock's token, bound to the server."
  [secret-name f]
  (do-with-fresh-http-action-throttle!
   (fn []
     (mt/with-premium-features #{:data-apps}
       (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
         (do-with-server
          github-mock
          (fn [base-url requests]
            (mt/with-temp [:model/HttpRequestEnv    _ {:name "github_api_url" :value (str base-url "/github")}
                           :model/HttpRequestSecret _ {:name          secret-name
                                                       :value         "github-test-token"
                                                       :allowed_hosts [base-url]}]
              (f base-url requests)))))))))

(defn- saved!
  "`action`, created through the API, as the model selects it."
  [action]
  (actions/select-action :id (:id (create! action))))

(deftest resolve-github-test
  (testing "the fixture resolves to an `http_action`: its config filled in, its slots named, its parameters narrowed"
    (let [action     (update (fixture) :type keyword)
          definition (actions.http/resolve-definition action)]
      (is (= {:parameters [{:slug "title" :type "string" :required true :max_length 120}
                           {:slug "body" :type "string" :max_length 65536}]
              :secrets    ["github_token"]
              :env        ["github_api_url"]
              :request    {:method  "POST"
                           :url     "{{env.github_api_url}}/repos/metabase/support/issues"
                           :headers {:Accept               "application/vnd.github+json"
                                     :Authorization        "Bearer {{secrets.github_token}}"
                                     :X-GitHub-Api-Version "2022-11-28"}
                           :body    {:type "json" :content {:title "{{params.title}}" :body "{{params.body}}"}}}
              :response   {:success_status [201]
                           :error_message  "message"
                           :result         {:number "integer"
                                            :url    {:path "html_url" :type "string"}}}}
             definition))
      (testing "which an `http_action` with that definition is too"
        (is (nil? (actions.http/validate! {:name "fileBugReport" :type :http_action :http_action definition} false))))))
  (testing "config values are filled in as data: url-encoded in the URL, typed where a value is the whole string"
    (is (=? {:request {:url "{{env.github_api_url}}/repos/a%2Fb%20c/x%3Fy/issues"}}
            (actions.http/resolve-definition
             (update (template-action "github/create_issue" {:config {:owner "a/b c" :repo "x?y"}}) :type keyword)))))
  (testing "a config value may name an env value, which the resolved definition declares"
    (is (=? {:env     ["github_api_url" "support_repo"]
             :request {:url "{{env.github_api_url}}/repos/metabase/{{env.support_repo}}/issues"}}
            (actions.http/resolve-definition
             (update (template-action "github/create_issue" {:config {:owner "metabase" :repo "{{env.support_repo}}"}})
                     :type keyword)))))
  (testing "the action's timeout and identity override the template's, in the request"
    (is (=? {:request {:timeout_ms 5000 :sign_identity true}}
            (actions.http/resolve-definition
             (update (template-action "github/create_issue" {:config        {:owner "metabase" :repo "support"}
                                                             :timeout_ms    5000
                                                             :sign_identity true})
                     :type keyword))))))

(def ^:private issue-response
  "The response GitHub's create-issue gives."
  {:status     201
   :headers    {"Content-Type" "application/json"}
   :body-bytes (.getBytes (json/encode {:number 7 :html_url "https://github.com/metabase/support/issues/7"})
                          StandardCharsets/UTF_8)
   :truncated? false})

(deftest env-default-test
  (testing "without an instance value, an env slot reads its default"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/HttpRequestSecret _ {:name          "github_token"
                                                   :value         "github-test-token"
                                                   :allowed_hosts ["https://api.github.com"]}]
          (let [action (saved! (template-action "github/create_issue" {:config {:owner "metabase" :repo "support"}}))
                sent   (atom nil)]
            (is (not (t2/exists? :model/HttpRequestEnv :name "github_api_url")))
            (mt/with-dynamic-fn-redefs [http-request/send! (fn [rendered _opts]
                                                             (reset! sent rendered)
                                                             issue-response)]
              (is (= {:number 7 :url "https://github.com/metabase/support/issues/7"}
                     (execute! action {"title" "Broken"}))))
            (is (= "https://api.github.com/repos/metabase/support/issues" (:url @sent))))))))
  (testing "with `github_api_url` set, the request goes there"
    (do-with-github-mock!
     "github_token"
     (fn [_base-url requests]
       (mt/with-model-cleanup [:model/Action]
         (let [action (saved! (template-action "github/create_issue" {:config {:owner "metabase" :repo "support"}}))]
           (is (=? {:number 1} (execute! action {"title" "Broken"})))
           (is (= "/github/repos/metabase/support/issues" (:uri (last @requests))))))))))

(deftest binding-test
  (testing "a secret slot bound to another secret reads that one"
    (do-with-github-mock!
     "github_token_support"
     (fn [_base-url requests]
       (mt/with-temp [:model/HttpRequestSecret _ {:name "github_token" :value "other-token" :allowed_hosts ["https://x.example"]}]
         (mt/with-model-cleanup [:model/Action]
           (let [action (saved! (template-action "github/create_issue"
                                                 {:config  {:owner "metabase" :repo "support"}
                                                  :secrets {:github_token "github_token_support"}}))]
             (is (=? {:secrets ["github_token_support"]
                      :request {:headers {:Authorization "Bearer {{secrets.github_token_support}}"}}}
                     (actions.http/resolve-definition action)))
             (is (=? {:number 1} (execute! action {"title" "Broken"})))
             (is (= "Bearer github-test-token" (get-in (last @requests) [:headers "authorization"]))))))))))

(defn- error-keys!
  "The keys of the `:errors` of the 400 that creating `action` gives."
  [action]
  (set (keys (:errors (create! action 400)))))

(def ^:private github-config
  {:owner "metabase" :repo "support"})

(deftest narrowing-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (testing "overrides that narrow are accepted"
        (is (=? {:parameters [{:id "title" :name "Issue title" :required true}
                              {:id "body" :required true}]}
                (create! (template-action "github/create_issue"
                                          {:config     github-config
                                           :parameters {:title {:max_length 120 :name "Issue title"}
                                                        :body  {:required true :max_length 1000}}}))))
        (testing "a hidden parameter with the template's default is a fixed value"
          (is (=? {:parameters [{:id "issue_number"}]}
                  (create! (template-action "github/close_issue"
                                            {:config     github-config
                                             :parameters {:issue_number {:min 10 :max 20}
                                                          :reason       {:values ["completed"] :hidden true}}}))))))
      (testing "each override that loosens or doesn't fit the template is refused, naming where"
        (are [k template-ref definition] (contains? (error-keys! (template-action template-ref definition)) k)
          :http_action_provider.parameters.title
          "github/create_issue" {:config github-config :parameters {:title {:max_length 300}}}

          :http_action_provider.parameters.body
          "github/create_issue" {:config github-config :parameters {:body {:max_length 70000}}}

          :http_action_provider.parameters.reason
          "github/close_issue" {:config github-config :parameters {:reason {:values ["completed" "duplicate"]}}}

          :http_action_provider.parameters.title
          "github/create_issue" {:config github-config :parameters {:title {:required false}}}

          :http_action_provider.parameters.body
          "github/create_issue" {:config github-config :parameters {:body {:hidden true}}}

          :http_action_provider.parameters.issue_number
          "github/close_issue" {:config github-config :parameters {:issue_number {:min 0}}}

          :http_action_provider.parameters.title
          "github/create_issue" {:config github-config :parameters {:title {:min 1}}}

          :http_action_provider.parameters.labels
          "github/create_issue" {:config github-config :parameters {:labels {:required true}}}

          :http_action_provider.parameters.title.default
          "github/create_issue" {:config github-config :parameters {:title {:default 5}}}

          :http_action_provider.parameters.reason.default
          "github/close_issue" {:config github-config :parameters {:reason {:values ["not_planned"] :hidden true}}}

          :http_action_provider.parameters.title.default
          "github/create_issue" {:config github-config :parameters {:title {:max_length 3 :default "Broken"}}}

          :http_action_provider.config.repo
          "github/create_issue" {:config {:owner "metabase"}}

          :http_action_provider.config.team
          "github/create_issue" {:config (assoc github-config :team "core")}

          :http_action_provider.config.repo
          "github/create_issue" {:config (assoc github-config :repo "{{params.title}}")}

          :http_action_provider.config.repo
          "github/create_issue" {:config (assoc github-config :repo "{{secrets.github_token}}")}

          :http_action_provider.config.repo
          "github/create_issue" {:config (assoc github-config :repo "a]]b")}

          :http_action_provider.config.repo
          "github/create_issue" {:config (assoc github-config :repo 5)}

          :http_action_provider.secrets.slack_bot_token
          "github/create_issue" {:config github-config :secrets {:slack_bot_token "x"}}

          :http_action_provider.env.slack_api_url
          "github/create_issue" {:config github-config :env {:slack_api_url "x"}}))
      (testing "an import is refused too"
        (is (=? {:status-code 400 :errors {:http_action_provider.parameters.title some?}}
                (thrown #(actions.models/create-actions!
                          [(-> (template-action "github/create_issue"
                                                {:config github-config :parameters {:title {:max_length 300}}})
                               (update :type keyword))]
                          {:writer :import}))))))))

(deftest unhide-refused-test
  (testing "a parameter the template hides, which fixes its value, can't be shown"
    (let [hidden-body (update (providers/template "github/create_issue") :parameters
                              (fn [parameters]
                                (mapv #(cond-> % (= "body" (:slug %)) (assoc :hidden true :default "From Metabase"))
                                      parameters)))
          errors      (fn [overrides]
                        (mt/with-dynamic-fn-redefs [providers/template (constantly hidden-body)]
                          (:errors (thrown #(actions.http/validate!
                                             {:name                 "fileBugReport"
                                              :type                 :http_action_provider
                                              :http_action_provider {:template   "github/create_issue"
                                                                     :config     github-config
                                                                     :parameters overrides}}
                                             false)))))]
      (is (nil? (errors {:body {:default "From the Ops app"}})))
      (is (=? {:http_action_provider.parameters.body #".*fixes.*"}
              (errors {:body {:hidden false}}))))))

(deftest unknown-template-refused-test
  (testing "outside an import, an unknown template is refused, naming the template"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (is (=? {:errors {:http_action_provider.template #".*github/no_such_template.*"}}
                (create! (template-action "github/no_such_template" {}) 400)))
        (testing "on update"
          (let [{:keys [id]} (create! (template-action "github/create_issue" {:config github-config}))]
            (is (=? {:errors {:http_action_provider.template #".*github/no_such_template.*"}}
                    (mt/user-http-request :crowberto :put 400 (str "action/" id)
                                          {:http_action_provider {:template "github/no_such_template"}})))
            (is (= "github/create_issue" (:template (t2/select-one-fn :http_action_provider :model/Action :id id))))))
        (testing "and as a draft the test endpoint runs"
          (is (=? {:errors {:http_action_provider.template some?}}
                  (mt/user-http-request :crowberto :post 400 "action/test"
                                        {:action     {:type                 "http_action_provider"
                                                      :http_action_provider {:template "github/no_such_template"}}
                                         :parameters {}}))))))))

(deftest unknown-template-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [entity (-> (fixture)
                       (assoc :entity_id "unknownTemplateAction" :name (str "a" (mt/random-name)))
                       (assoc-in [:http_action_provider :template] "github/no_such_template"))
            id     (:id (first (serialization/load :model/Action [entity])))
            action (actions/select-action :id id)]
        (testing "an action whose template is unknown, as one from a newer Metabase, imports"
          (is (=? {:type :http_action_provider :http_action_provider {:template "github/no_such_template"}}
                  action)))
        (testing "flagged broken"
          (is (=? {:status :broken :reasons [#".*github/no_such_template.*"]}
                  (actions.http/status action))))
        (testing "and isn't configured when it runs"
          (is (=? {:status-code 400 :error-code "not-configured" :message #".*github/no_such_template.*"}
                  (thrown #(mt/with-test-user :crowberto
                             (actions/execute-action! action {} app-grant))))))))))

(deftest execute-against-mock-test
  (testing "an app runs the fixture end to end against GitHub's create-issue"
    (do-with-github-mock!
     "github_token"
     (fn [_base-url requests]
       (mt/with-model-cleanup [:model/Action]
         (let [action (saved! (-> (fixture)
                                  (select-keys [:description :type :http_action_provider])
                                  (assoc :name (str "a" (mt/random-name)))))]
           (mt/with-dynamic-fn-redefs [data-apps/http-action-grant (fn [_request _action _action-id] app-grant)]
             (is (= {:number 1 :url "https://github.example/metabase/support/issues/1"}
                    (mt/user-http-request :rasta :post 200 (format "action/%d/execute" (:id action))
                                          {:parameters {"title" "Broken" "body" "Steps"}}))))
           (let [sent (last @requests)]
             (is (= "/github/repos/metabase/support/issues" (:uri sent)))
             (is (= "application/vnd.github+json" (get-in sent [:headers "accept"])))
             (is (= "2022-11-28" (get-in sent [:headers "x-github-api-version"])))
             (is (= {"title" "Broken" "body" "Steps"} (json/decode (:body sent)))))))))))

(deftest status-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [action (saved! (template-action "github/create_issue"
                                            {:config {:owner "metabase" :repo "{{env.support_repo}}"}}))]
        (testing "a secret or an env value without a default that isn't set needs setup; an env slot with a default
                  counts as set"
          (is (=? {:status  :needs-setup
                   :reasons [#".*github_token.*" #".*support_repo.*"]}
                  (actions.http/status action)))
          (is (not-any? #(re-find #"github_api_url" %) (:reasons (actions.http/status action)))))
        (testing "with both set, it is ok"
          (mt/with-temp [:model/HttpRequestSecret _ {:name          "github_token"
                                                     :value         "t"
                                                     :allowed_hosts ["https://api.github.com"]}
                         :model/HttpRequestEnv    _ {:name "support_repo" :value "support"}]
            (is (= {:status :ok :reasons []} (actions.http/status action)))
            (testing "unless it signs the user's identity, which needs JWT SSO"
              (is (=? {:status :needs-setup :reasons [#".*JWT.*"]}
                      (actions.http/status
                       (saved! (template-action "github/create_issue" {:config        github-config
                                                                       :sign_identity true}))))))))))))

(defn- status-of
  "The `status` of the action with `id` in `actions`, as the API lists them."
  [actions id]
  (:status (some #(when (= id (:id %)) %) actions)))

(deftest status-in-api-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (mt/with-temp [:model/HttpRequestSecret _ {:name          "github_token"
                                                 :value         "t"
                                                 :allowed_hosts ["https://api.github.com"]}]
        (let [ok     (create! (template-action "github/create_issue" {:config github-config}))
              unset  (create! (template-action "github/create_issue" {:config  github-config
                                                                      :secrets {:github_token "unset_token"}}))
              broken (:id (first (actions.models/create-actions!
                                  [{:name                 (str "a" (mt/random-name))
                                    :type                 :http_action_provider
                                    :http_action_provider {:template "github/no_such_template"}}]
                                  {:writer :import})))]
          (testing "an admin reads an action with its status and the parameters its template resolves to"
            (is (=? {:status     {:status "ok" :reasons []}
                     :parameters [{:id "title" :required true} {:id "body" :required false}]}
                    (mt/user-http-request :crowberto :get 200 (str "action/" (:id ok)))))
            (is (=? {:status {:status "needs-setup" :reasons [#".*unset_token.*"]}}
                    (mt/user-http-request :crowberto :get 200 (str "action/" (:id unset)))))
            (is (=? {:status {:status "broken" :reasons [#".*no_such_template.*"]} :parameters []}
                    (mt/user-http-request :crowberto :get 200 (str "action/" broken)))))
          (testing "and lists them with theirs"
            (let [listed (mt/user-http-request :crowberto :get 200 "action" :type "http_action_provider")]
              (is (= {:status "ok" :reasons []} (status-of listed (:id ok))))
              (is (=? {:status "needs-setup"} (status-of listed (:id unset))))
              (is (=? {:status "broken"} (status-of listed broken))))))))))

(deftest list-status-statement-count-test
  (testing "listing HTTP actions with their statuses runs as many statements for 6 as for 2, each using secrets of its
            own"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [create  (fn [n]
                        (dotimes [_ n]
                          (create! (template-action "github/create_issue"
                                                    {:config  github-config
                                                     :secrets {:github_token (str "t" (mt/random-name))}
                                                     :env     {:github_api_url (str "u" (mt/random-name))}}))))
              counted (fn []
                        (events.tu/real-statement-count!
                         #(mt/user-http-request :crowberto :get 200 "action" :type "http_action_provider")))]
          (create 2)
          (counted)
          (let [two (counted)]
            (create 4)
            (is (= two (counted)))))))))
