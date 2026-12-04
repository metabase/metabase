(ns ^:synchronized metabase-enterprise.http-actions.provider-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.impl :as http-actions.impl]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.test-util :refer [app-grant create! do-with-http-setup! execute! json-response thrown]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2])
  (:import
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (mt/with-model-cleanup [:model/Action]
                          (thunk)))))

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
  "Call `f` with the base URL of a server answering as [[github-mock]] and an atom of the requests it got, with
  `github_api_url` pointing at its `/github` and the secret `secret-name` holding the mock's token."
  [secret-name f]
  (do-with-http-setup! github-mock
                       {:env-name "github_api_url" :env-path "/github" :secret-name secret-name :secret-value "github-test-token"}
                       f))

(defn- saved!
  "`action`, created through the API, as the model selects it."
  [action]
  (actions/select-action :id (:id (create! action))))

(deftest resolve-github-test
  (testing "the fixture resolves to an `http_action`: its config filled in, its slots named, its parameters narrowed"
    (let [action     (update (fixture) :type keyword)
          definition (http-actions.impl/resolve-definition action)]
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
        (is (nil? (http-actions.impl/validate! {:name "fileBugReport" :type :http_action :http_action definition} false))))))
  (testing "config values are filled in as data: url-encoded in the URL, typed where a value is the whole string"
    (is (=? {:request {:url "{{env.github_api_url}}/repos/a%2Fb%20c/x%3Fy/issues"}}
            (http-actions.impl/resolve-definition
             (update (template-action "github/create_issue" {:config {:owner "a/b c" :repo "x?y"}}) :type keyword)))))
  (testing "a config value may name an env value, which the resolved definition declares"
    (is (=? {:env     ["github_api_url" "support_repo"]
             :request {:url "{{env.github_api_url}}/repos/metabase/{{env.support_repo}}/issues"}}
            (http-actions.impl/resolve-definition
             (update (template-action "github/create_issue" {:config {:owner "metabase" :repo "{{env.support_repo}}"}})
                     :type keyword)))))
  (testing "the action's timeout and identity override the template's, in the request"
    (is (=? {:request {:timeout_ms 5000 :sign_identity true}}
            (http-actions.impl/resolve-definition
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
                 (execute! :rasta action {"title" "Broken"} app-grant))))
        (is (= "https://api.github.com/repos/metabase/support/issues" (:url @sent))))))
  (testing "with `github_api_url` set, the request goes there"
    (do-with-github-mock!
     "github_token"
     (fn [_base-url requests]
       (let [action (saved! (template-action "github/create_issue" {:config {:owner "metabase" :repo "support"}}))]
         (is (=? {:number 1} (execute! :rasta action {"title" "Broken"} app-grant)))
         (is (= "/github/repos/metabase/support/issues" (:uri (last @requests)))))))))

(deftest binding-test
  (testing "a secret slot bound to another secret reads that one"
    (do-with-github-mock!
     "github_token_support"
     (fn [_base-url requests]
       (mt/with-temp [:model/HttpRequestSecret _ {:name "github_token" :value "other-token" :allowed_hosts ["https://x.example"]}]
         (let [action (saved! (template-action "github/create_issue"
                                               {:config  {:owner "metabase" :repo "support"}
                                                :secrets {:github_token "github_token_support"}}))]
           (is (=? {:secrets ["github_token_support"]
                    :request {:headers {:Authorization "Bearer {{secrets.github_token_support}}"}}}
                   (http-actions.impl/resolve-definition action)))
           (is (=? {:number 1} (execute! :rasta action {"title" "Broken"} app-grant)))
           (is (= "Bearer github-test-token" (get-in (last @requests) [:headers "authorization"])))))))))

(def ^:private tracker-query
  "query Issues($team: String!, $first: Int) {\n  team(key: $team) {issues(first: $first) {nodes {title}}}}")

(def ^:private tracker
  "A provider whose template sends a GraphQL query, with a config value in its variables."
  {:id        "tracker"
   :name      "Tracker"
   :icon      "list"
   :secrets   [{:slot          "tracker_token"
                :name          "Tracker token"
                :description   "An API key"
                :allowed_hosts ["https://tracker.example.com"]}]
   :env       [{:slot        "tracker_api_url"
                :name        "Tracker API URL"
                :description "The API root"
                :default     "https://tracker.example.com"}]
   :templates [{:id          "team_issues"
                :name        "Team issues"
                :description "The issues of a team"
                :config      [{:slug "team" :name "Team" :type "string" :required true}]
                :parameters  [{:slug "first" :type "integer" :min 1 :max 50}]
                :request     {:method  "POST"
                              :url     "{{env.tracker_api_url}}/graphql"
                              :headers {:Authorization "{{secrets.tracker_token}}"}
                              :body    {:type      "graphql"
                                        :query     tracker-query
                                        :variables {:team "{{config.team}}" :first "{{params.first}}"}}}
                :response    {:result {:issues {:path "data.team.issues.nodes" :type "json"}}}}]})

(deftest graphql-template-config-test
  (let [team-issues #(update (template-action "tracker/team_issues" {:config {:team "ENG"}}) :type keyword)]
    (with-redefs [providers/extra-providers [tracker]]
      (testing "a template with a graphql body is checked as an http_action is"
        (is (= nil (http-actions.impl/provider-errors tracker))))
      (testing "a config value in the variables is filled in as data, the query is as written, and the response gets
                the defaults of a graphql body"
        (is (=? {:request  {:body {:type      "graphql"
                                   :query     tracker-query
                                   :variables {:team "ENG" :first "{{params.first}}"}}}
                 :response {:failure_when  [{:path "errors"}]
                            :error_message "errors[0].message"
                            :result        {:issues {:path "data.team.issues.nodes" :type "json"}}}}
                (http-actions.impl/resolve-definition (team-issues))))))
    (testing "a config placeholder in the query stays text, and is refused"
      (let [query  "query { team(key: \"{{config.team}}\") {name} }"
            broken (assoc-in tracker [:templates 0 :request :body :query] query)]
        (is (= query (get-in (http-request/fill-config (get-in broken [:templates 0 :request]) {"team" "ENG"} {})
                             [:body :query])))
        (is (contains? (http-actions.impl/provider-errors broken) (keyword "templates[0].request.body.query")))
        (testing "and an action using the template is refused under the key of the resolved definition's query"
          (with-redefs [providers/extra-providers [broken]]
            (is (contains? (:errors (thrown #(http-actions.impl/validate! (team-issues) false)))
                           :http_action_provider.request.body.query))))))))

(def ^:private notes
  "A provider whose template's JSON body holds escapes, in its own text and next to its config values."
  {:id        "notes"
   :name      "Notes"
   :icon      "document"
   :templates [{:id          "add_note"
                :name        "Add a note"
                :description "A note whose text holds braces"
                :config      [{:slug "label" :name "Label" :type "string" :required true}
                              {:slug "dir" :name "Directory" :type "string" :required true}
                              {:slug "tag" :name "Tag" :type "string" :required true}
                              {:slug "labels" :name "Labels" :type "string"}
                              {:slug "kind" :name "Kind" :type "enum" :values ["a" "b"]}
                              {:slug "day" :name "Day" :type "date"}]
                :parameters  [{:slug "p" :type "string"}
                              {:slug "file" :type "string" :required true}]
                :request     {:method "POST"
                              :url    "https://notes.example.com/notes[[?labels={{config.labels}}]]"
                              :body   {:type    "json"
                                       :content {:kind   "{{config.kind}}"
                                                 :day    "{{config.day}}"
                                                 :label  "{{config.label}}"
                                                 :path   "{{config.dir}}{{params.file}}"
                                                 :brace  "\\\\{{{params.file}}"
                                                 :tagged "[[{{config.tag}} {{params.p}}]]"}}}
                :response    {}}]})

(deftest fill-config-keeps-escapes-test
  (with-redefs [providers/extra-providers [notes]]
    (let [add-note   #(template-action "notes/add_note" {:config %})
          resolve    #(http-actions.impl/resolve-definition (update (add-note %) :type keyword))
          body       (fn [definition params]
                       (json/decode (String. ^bytes (:body-bytes (http-request/render-request (:request definition)
                                                                                              {:params params}))
                                             StandardCharsets/UTF_8)))
          config     {:label "\\{{x}}" :dir "C:\\files\\" :tag "a]]b}}"}
          definition (resolve config)
          rendered   (body definition {"p" "1" "file" "notes.txt"})]
      (testing "the template is one a provider may have"
        (is (nil? (http-actions.impl/provider-errors notes))))
      (testing "the template's own escaped text before a placeholder renders as text"
        (is (= "\\{notes.txt" (get rendered "brace"))))
      (testing "a config value's escaped pair renders as text"
        (is (= "{{x}}" (get rendered "label"))))
      (testing "a config value can't name a secret through an escaped placeholder"
        (let [definition (resolve (assoc config :label "\\{{secrets.other}}"))]
          (is (= "{{secrets.other}}" (get (body definition {"file" "f"}) "label")))
          (is (= [] (:secrets definition))))
        (testing "nor through an escaped pair in the name of an env placeholder"
          (let [label   "{{env.a\\}}\\{{secrets.other}}"
                request (http-request/fill-config (get-in notes [:templates 0 :request])
                                                  (update-keys (assoc config :label label) name)
                                                  {})]
            (is (= {:env #{"a}}{{secrets.other"} :secrets #{}}
                   (select-keys (http-request/template-names request) [:env :secrets])))
            (is (=? {:error-code "not-configured"}
                    (thrown #(resolve (assoc config :label label))))))))
      (testing "a block whose only placeholder is a config one is its text when the value is set, and saves"
        (let [config (assoc config :labels "bug,ui")]
          (is (= "https://notes.example.com/notes?labels=bug%2Cui"
                 (get-in (resolve config) [:request :url])))
          (is (nil? (http-actions.impl/validate! (-> (add-note config) (assoc :name "addNote") (update :type keyword))
                                                 false)))))
      (testing "a config value ending in a backslash, before a placeholder, keeps the backslash"
        (is (= "C:\\files\\notes.txt" (get rendered "path"))))
      (testing "a config value's lone ]] and }} are text, the ]] escaped where it sits in a block"
        (is (= "[[a\\]]b}} {{params.p}}]]" (get-in definition [:request :body :content :tagged])))
        (is (= "a]]b}} 1" (get rendered "tagged"))))
      (testing "a bare {{x}} in a config value is refused"
        (is (=? {:errors {:http_action_provider.config.label some?}}
                (thrown #(http-actions.impl/validate! (-> (add-note (assoc config :label "{{x}}"))
                                                          (assoc :name "addNote")
                                                          (update :type keyword))
                                                      false))))))))

(deftest config-value-literal-text-test
  (with-redefs [providers/extra-providers [notes]]
    (let [errors (fn [template-ref config]
                   (:errors (thrown #(http-actions.impl/validate! {:name                 "addNote"
                                                                   :type                 :http_action_provider
                                                                   :http_action_provider {:template template-ref
                                                                                          :config   config}}
                                                                  false))))
          config {:label "l" :dir "d" :tag "t"}]
      (testing "a value whose pairs are escaped is checked as the text it stands for, as its entry's type says"
        (is (=? {:http_action_provider.config.channel #".*65536.*"}
                (errors "slack/post_message" {:channel (str "\\{{" (apply str (repeat 70000 "a")))})))
        (is (= {:http_action_provider.config.kind "This value must be one of a, b."}
               (errors "notes/add_note" (assoc config :kind "\\{{x}}"))))
        (is (= {:http_action_provider.config.day "This value must be a date, as YYYY-MM-DD."}
               (errors "notes/add_note" (assoc config :day "\\{{x}}"))))
        (is (nil? (errors "notes/add_note" (assoc config :kind "a" :day "2026-12-03" :label "\\{{x}}")))))
      (testing "a value with a placeholder is for a string entry only"
        (is (=? {:http_action_provider.config.kind #"Only a string config entry.*"}
                (errors "notes/add_note" (assoc config :kind "{{env.k}}"))))
        (is (nil? (errors "notes/add_note" (assoc config :label "{{env.k}}"))))))))

(defn- error-keys!
  "The keys of the `:errors` of the 400 that creating `action` gives."
  [action]
  (set (keys (:errors (create! action 400)))))

(def ^:private github-config
  {:owner "metabase" :repo "support"})

(deftest narrowing-accepted-test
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
                                                      :reason       {:values ["completed"] :hidden true}}})))))))

(deftest loosening-refused-test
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
      "github/create_issue" {:config (assoc github-config :repo "a[[b")}

      :http_action_provider.config.repo
      "github/create_issue" {:config (assoc github-config :repo 5)}

      :http_action_provider.secrets.slack_bot_token
      "github/create_issue" {:config github-config :secrets {:slack_bot_token "x"}}

      :http_action_provider.env.slack_api_url
      "github/create_issue" {:config github-config :env {:slack_api_url "x"}})))

(deftest loosening-refused-in-import-test
  (testing "an import is refused too"
    (is (=? {:status-code 400 :errors {:http_action_provider.parameters.title some?}}
            (thrown #(actions.models/create-actions!
                      [(-> (template-action "github/create_issue"
                                            {:config github-config :parameters {:title {:max_length 300}}})
                           (update :type keyword))]
                      {:writer :import}))))))

(def ^:private tagged
  "A provider whose template takes a list of strings of at most 50 characters, 20 at most."
  {:id        "tagged"
   :name      "Tagged"
   :icon      "document"
   :templates [{:id          "add_tags"
                :name        "Add tags"
                :description "Tags on an entry"
                :parameters  [{:slug "ids" :type "list" :items {:type "string" :max_length 50} :max_items 20}
                              {:slug "more" :type "list" :items {:type "integer"} :min_items 2}
                              {:slug "nums" :type "list" :items {:type "integer" :min 1 :max 10}}
                              {:slug "kinds" :type "list" :items {:type "enum" :values ["a" "b" "c"]}}
                              {:slug "plain" :type "string"}]
                :request     {:method "POST"
                              :url    "https://tags.example.com/tags"
                              :body   {:type    "json"
                                       :content {:ids   "{{params.ids}}"
                                                 :more  "{{params.more}}"
                                                 :nums  "{{params.nums}}"
                                                 :kinds "{{params.kinds}}"
                                                 :plain "{{params.plain}}"}}}
                :response    {}}]})

(deftest list-narrowing-test
  (is (nil? (actions.http/provider-errors tagged)))
  (with-redefs [providers/extra-providers [tagged]]
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (testing "overrides that narrow are accepted, and merge into the template's items"
          (let [action (template-action "tagged/add_tags"
                                        {:parameters {:ids {:max_items 10 :min_items 1 :items {:max_length 10}}}})]
            (create! action)
            (is (=? {:parameters [{:slug "ids" :type "list" :max_items 10 :min_items 1
                                   :items {:type "string" :max_length 10}}
                                  {:slug "more"}
                                  {:slug "nums"}
                                  {:slug "kinds"}
                                  {:slug "plain"}]}
                    (actions.http/resolve-definition (update (assoc action :id 1) :type keyword))))))
        (testing "each override that loosens or doesn't fit is refused with its message"
          (are [message parameter override]
               (= message (get-in (create! (template-action "tagged/add_tags" {:parameters {parameter override}}) 400)
                                  [:errors (keyword (str "http_action_provider.parameters." (name parameter)))]))
            "max_items can only lower the template's 20."          :ids   {:max_items 30}
            "min_items can only raise the template's 2."           :more  {:min_items 1}
            "items.max_length can only lower the template's 50."   :ids   {:items {:max_length 60}}
            "items.min can only raise the template's 1."           :nums  {:items {:min 0}}
            "items.max can only lower the template's 10."          :nums  {:items {:max 11}}
            "items.values can only keep some of the template's: a, b, c." :kinds {:items {:values ["a" "d"]}}
            "max_items doesn't apply to a parameter of type string." :plain {:max_items 5}))
        (testing "a min_items above the narrowed list's max_items, or above 100 without one, is refused under its slug"
          (are [message parameter override]
               (= {(keyword (str "http_action_provider.parameters." (name parameter) ".min_items")) message}
                  (:errors (create! (template-action "tagged/add_tags" {:parameters {parameter override}}) 400)))
            "min_items can't be more than max_items."            :ids  {:min_items 30}
            "min_items can't be more than max_items."            :ids  {:min_items 10 :max_items 5}
            "min_items can't be more than 100 without max_items." :more {:min_items 150}))
        (testing "an items map can't change the item type"
          (is (contains? (:errors (create! (template-action "tagged/add_tags" {:parameters {:ids {:items {:type "integer"}}}})
                                           400))
                         :http_action_provider.parameters.ids.items.type)))
        (testing "without a max_items on the template, a list can't be raised above 100"
          (is (= "max_items can only lower the template's 100."
                 (get-in (create! (template-action "tagged/add_tags" {:parameters {:more {:max_items 101}}}) 400)
                         [:errors :http_action_provider.parameters.more])))
          (is (create! (template-action "tagged/add_tags" {:parameters {:more {:max_items 100}}}))))))))

(def ^:private stamped
  "A provider whose template hides a parameter, which fixes its value."
  {:id        "stamped"
   :name      "Stamped"
   :icon      "document"
   :templates [{:id          "add_entry"
                :name        "Add an entry"
                :description "An entry stamped with where it comes from"
                :parameters  [{:slug "text" :type "string" :required true}
                              {:slug "source" :type "string" :hidden true :default "metabase"}]
                :request     {:method "POST"
                              :url    "https://entries.example.com/entries"
                              :body   {:type    "json"
                                       :content {:text "{{params.text}}" :source "{{params.source}}"}}}
                :response    {}}]})

(deftest hidden-parameter-fixed-test
  (testing "a parameter the template hides, which fixes its value, can't be shown or given another default"
    (is (nil? (http-actions.impl/provider-errors stamped)))
    (with-redefs [providers/extra-providers [stamped]]
      (mt/with-premium-features #{:data-apps}
        (mt/with-model-cleanup [:model/Action]
          (doseq [override [{:default "ops"} {:default "metabase"} {:hidden false} {:hidden false :default "ops"}]
                  :let     [action (template-action "stamped/add_entry" {:parameters {:source override}})]]
            (testing (pr-str override)
              (is (= "The template hides this parameter, which fixes its value."
                     (get-in (create! action 400) [:errors :http_action_provider.parameters.source])))))
          (testing "while it can still be named, as any parameter can"
            (create! (template-action "stamped/add_entry" {:parameters {:source {:name "Source"}}}))))))))

(def ^:private catalog
  "A provider whose template reads an item and caches its result for 300 seconds."
  {:id        "catalog"
   :name      "Catalog"
   :icon      "list"
   :secrets   [{:slot          "catalog_token"
                :name          "Catalog token"
                :description   "An API key"
                :allowed_hosts ["https://catalog.example.com"]}]
   :templates [{:id          "get_item"
                :name        "Get an item"
                :description "An item by its id"
                :parameters  [{:slug "item_id" :type "integer" :required true}]
                :request     {:method  "GET"
                              :url     "https://catalog.example.com/items/{{params.item_id}}"
                              :headers {:Authorization "Bearer {{secrets.catalog_token}}"}}
                :response    {:result {:name "string"} :cache {:ttl_seconds 300}}}]})

(deftest provider-cache-refused-test
  (testing "a template that writes or sends {{request.id}} can't cache its result"
    (is (nil? (http-actions.impl/provider-errors catalog)))
    (doseq [[path value message] [[[:method] "PUT" #".*\bPUT\b.*"]
                                  [[:headers :X-Idempotency-Key] "{{request.id}}" #".*\{\{request\.id\}\}.*"]]]
      (is (=? {(keyword "templates[0].response.cache") message}
              (http-actions.impl/provider-errors (assoc-in catalog (into [:templates 0 :request] path) value)))))))

(deftest template-cache-narrowing-test
  (with-redefs [providers/extra-providers [catalog]]
    (let [get-item   #(update (template-action "catalog/get_item" %) :type keyword)
          definition #(http-actions.impl/resolve-definition (get-item %))]
      (testing "a template action keeps its template's cache, or lowers it, or turns it off"
        (is (= 300 (http-actions.impl/cache-ttl-seconds (definition {}))))
        (is (= 300 (http-actions.impl/cache-ttl-seconds (definition {:cache {:ttl_seconds 300}}))))
        (is (= {:ttl_seconds 60} (:cache (:response (definition {:cache {:ttl_seconds 60}})))))
        (is (= {:result {:name "string"}} (:response (definition {:cache false}))))
        (is (nil? (http-actions.impl/cache-ttl-seconds (definition {:cache false})))))
      (testing "it can't raise it"
        (is (=? {:errors {:http_action_provider.cache #".*can only lower the template's 300.*"}}
                (create! (template-action "catalog/get_item" {:cache {:ttl_seconds 600}}) 400))))
      (testing "it can't add one to a template that doesn't cache"
        (is (=? {:errors {:http_action_provider.cache #".*doesn't cache.*"}}
                (create! (template-action "slack/post_message" {:config {:channel "C0123456789"}
                                                                :cache  {:ttl_seconds 60}})
                         400))))
      (testing "turning off a cache that the template doesn't have changes nothing"
        (create! (template-action "slack/post_message" {:config {:channel "C0123456789"} :cache false})))
      (testing "a cache is false or a TTL"
        (is (contains? (error-keys! (template-action "catalog/get_item" {:cache true}))
                       :http_action_provider.cache))))))

(deftest unknown-template-refused-test
  (testing "outside an import, an unknown template is refused, naming the template"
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
              (mt/user-http-request :crowberto :post 400 "ee/http-action/test"
                                    {:action     {:type                 "http_action_provider"
                                                  :http_action_provider {:template "github/no_such_template"}}
                                     :parameters {}}))))))

(deftest unknown-template-test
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
              (http-actions.impl/status action))))
    (testing "and isn't configured when it runs"
      (is (=? {:status-code 400 :error-code "not-configured" :message #".*github/no_such_template.*"}
              (thrown #(mt/with-test-user :crowberto
                         (actions/execute-action! action {} app-grant))))))))

(deftest execute-against-mock-test
  (testing "an app runs the fixture end to end against GitHub's create-issue"
    (do-with-github-mock!
     "github_token"
     (fn [_base-url requests]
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
           (is (= {"title" "Broken" "body" "Steps"} (json/decode (:body sent))))))))))

(deftest status-test
  (let [action (saved! (template-action "github/create_issue"
                                        {:config {:owner "metabase" :repo "{{env.support_repo}}"}}))]
    (testing "a secret or an env value without a default that isn't set needs setup; an env slot with a default
              counts as set"
      (is (=? {:status  :needs-setup
               :reasons [#".*github_token.*" #".*support_repo.*"]}
              (http-actions.impl/status action)))
      (is (not-any? #(re-find #"github_api_url" %) (:reasons (http-actions.impl/status action)))))
    (testing "with both set, it is ok"
      (mt/with-temp [:model/HttpRequestSecret _ {:name          "github_token"
                                                 :value         "t"
                                                 :allowed_hosts ["https://api.github.com"]}
                     :model/HttpRequestEnv    _ {:name "support_repo" :value "support"}]
        (is (= {:status :ok :reasons []} (http-actions.impl/status action)))
        (testing "unless it signs the user's identity, which needs JWT SSO"
          (is (=? {:status :needs-setup :reasons [#".*JWT.*"]}
                  (http-actions.impl/status
                   (saved! (template-action "github/create_issue" {:config        github-config
                                                                   :sign_identity true}))))))))))

(deftest status-in-api-test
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
                (mt/user-http-request :crowberto :get 200 (str "action/" (:id ok))))))
      (testing "and lists them with theirs"
        (let [listed (u/index-by :id (mt/user-http-request :crowberto :get 200 "action" :type "http_action_provider"))]
          (is (= {:status "ok" :reasons []} (:status (listed (:id ok)))))
          (is (=? {:status {:status "needs-setup" :reasons [#".*unset_token.*"]}} (listed (:id unset))))
          (is (=? {:status {:status "broken" :reasons [#".*no_such_template.*"]} :parameters []}
                  (listed broken))))))))

(deftest list-status-statement-count-test
  (testing "listing HTTP actions with their statuses runs as many statements for 6 as for 2, each using secrets of its
            own"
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
        (is (= two (counted)))))))
