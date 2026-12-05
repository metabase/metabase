(ns ^:synchronized metabase-enterprise.http-actions.definition-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.definition :as http-actions.definition]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util
    :refer [file-bug-report github-config request-discount template-action thrown]]
   [metabase.test :as mt])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(defn- errors-of! [action]
  (:errors (thrown #(http-actions.resolve/validate! action false))))

(deftest validation-matrix-test
  (let [valid   (request-discount)
        request (fn [f & args] (apply update-in valid [:http_action :request] f args))]
    (testing "the fixture and the file bug report are valid"
      (is (nil? (http-actions.resolve/validate! valid false)))
      (is (nil? (http-actions.resolve/validate! file-bug-report false))))
    (testing "each rule refuses the definition, naming where"
      (doseq [[k action]
              [[:http_action.secrets (request assoc-in [:headers :X-Key] "{{secrets.undeclared}}")]
               [:http_action.env (request assoc :url "{{env.undeclared}}/x")]
               [:http_action.parameters (request assoc-in [:query :q] "{{params.undeclared}}")]
               [:http_action.request.url (request assoc :url "https://{{params.deal_id}}.example.com/x")]
               [:http_action.request.body (request assoc :method "GET")]
               [:http_action.response.error_message
                (assoc-in valid [:http_action :response :error_message] "errors.0.text")]
               [:name (assoc valid :name "9x")]
               [:http_action.request.timeout_ms (request assoc :timeout_ms 40000)]
               [:http_action.request.headers.X-B (request assoc :headers {:X-B "a\r\nHost: evil"})]
               [:http_action.request (request assoc :url "{{env.crm_base_url}}/{{config.x}}")]
               [:http_action.request.body (request update :body dissoc :type)]
               [:http_action.request.body.content (request update :body dissoc :content)]
               [:http_action.request.body.content (request assoc :body {:type "form" :content "a=b"})]
               [:http_action.request.method (request assoc :method "TRACE")]
               [:http_action.request.query
                (request assoc :url "{{env.crm_base_url}}/x?source=web" :query {:source "metabase"})]
               [:http_action.parameters
                (update-in valid [:http_action :parameters] conj {:slug "deal_id" :type "string"})]
               [(keyword "http_action.parameters[3]")
                (assoc-in valid [:http_action :parameters 3]
                          {:slug "priority" :type "enum" :values ["low"] :hidden true})]
               [(keyword "http_action.parameters[0].max_length")
                (assoc-in valid [:http_action :parameters 0 :max_length] 5)]
               [(keyword "http_action.parameters[3].default")
                (assoc-in valid [:http_action :parameters 3 :values] ["low" "high"])]
               [(keyword "http_action.parameters[1].default") (assoc-in valid [:http_action :parameters 1 :default] 60)]
               [(keyword "http_action.parameters[2].default")
                (update-in valid [:http_action :parameters 2]
                           assoc :max_length 500 :default (apply str (repeat 501 "x")))]
               [:http_action_provider (assoc valid :http_action_provider (:http_action_provider file-bug-report))]
               [:http_action_provider.template
                (assoc-in file-bug-report [:http_action_provider :template] "create_issue")]
               [:http_action_provider.secrets.github_token
                (assoc-in file-bug-report [:http_action_provider :secrets :github_token] "github token")]]]
        (testing (pr-str k)
          (is (contains? (errors-of! action) k)))))
    (testing "the messages of one key are joined as sentences"
      (is (= {:name (str "Should be at most 254 characters. "
                         "Must start with a letter and hold only letters, digits and underscores.")}
             (errors-of! (assoc valid :name (apply str "9" (repeat 300 "x")))))))))

(deftest hidden-parameter-needs-default-test
  (let [action (-> (request-discount)
                   (assoc-in [:http_action :parameters 3] {:slug "priority" :type "enum" :values ["low"] :hidden true})
                   (assoc-in [:http_action :request :headers :X-Key] "{{secrets.undeclared}}"))]
    (testing "a hidden parameter without a default is refused next to the definition's other errors"
      (is (=? {(keyword "http_action.parameters[3]") "A hidden parameter needs a default."
               :http_action.secrets                  #".*secrets\.undeclared.*"}
              (errors-of! action))))
    (testing "in the user's language"
      (mt/with-mock-i18n-bundles! {"es" {:messages {"A hidden parameter needs a default." "Falta un valor."}}}
        (mt/with-user-locale "es"
          (is (= "Falta un valor." (get (errors-of! action) (keyword "http_action.parameters[3]")))))))))

(deftest narrowing-test
  (testing "overrides that narrow are accepted, and name and require the action's parameters"
    (doseq [[template-ref definition parameters]
            [["github/create_issue"
              {:config     github-config
               :parameters {:title {:max_length 120 :name "Issue title"}
                            :body  {:required true :max_length 1000}}}
              [{:id "title" :name "Issue title" :required true} {:id "body" :required true}]]
             ;; a hidden parameter with the template's default is a fixed value, which the caller doesn't see
             ["github/close_issue"
              {:config     github-config
               :parameters {:issue_number {:min 10 :max 20}
                            :reason       {:values ["completed"] :hidden true}}}
              [{:id "issue_number"}]]]]
      (let [action (template-action template-ref definition)]
        (is (nil? (http-actions.resolve/validate! action false)))
        (is (=? parameters (http-actions.resolve/action-parameters action))))))
  (testing "each override that loosens or doesn't fit the template is refused, naming where"
    (doseq [[k template-ref definition]
            [[:http_action_provider.parameters.title "github/create_issue" {:parameters {:title {:max_length 300}}}]
             [:http_action_provider.parameters.body "github/create_issue" {:parameters {:body {:max_length 70000}}}]
             [:http_action_provider.parameters.reason "github/close_issue"
              {:parameters {:reason {:values ["completed" "duplicate"]}}}]
             [:http_action_provider.parameters.title "github/create_issue" {:parameters {:title {:required false}}}]
             [:http_action_provider.parameters.body "github/create_issue" {:parameters {:body {:hidden true}}}]
             [:http_action_provider.parameters.issue_number "github/close_issue" {:parameters {:issue_number {:min 0}}}]
             [:http_action_provider.parameters.title "github/create_issue" {:parameters {:title {:min 1}}}]
             [:http_action_provider.parameters.labels "github/create_issue" {:parameters {:labels {:required true}}}]
             [:http_action_provider.parameters.title.default "github/create_issue" {:parameters {:title {:default 5}}}]
             [:http_action_provider.parameters.reason.default "github/close_issue"
              {:parameters {:reason {:values ["not_planned"] :hidden true}}}]
             [:http_action_provider.parameters.title.default "github/create_issue"
              {:parameters {:title {:max_length 3 :default "Broken"}}}]
             [:http_action_provider.config.repo "github/create_issue" {:config {:owner "metabase"}}]
             [:http_action_provider.config.team "github/create_issue" {:config (assoc github-config :team "core")}]
             [:http_action_provider.config.repo "github/create_issue"
              {:config (assoc github-config :repo "{{params.title}}")}]
             [:http_action_provider.config.repo "github/create_issue"
              {:config (assoc github-config :repo "{{secrets.github_token}}")}]
             [:http_action_provider.config.repo "github/create_issue" {:config (assoc github-config :repo "a[[b")}]
             [:http_action_provider.config.repo "github/create_issue" {:config (assoc github-config :repo 5)}]
             [:http_action_provider.secrets.slack_bot_token "github/create_issue" {:secrets {:slack_bot_token "x"}}]
             [:http_action_provider.env.slack_api_url "github/create_issue" {:env {:slack_api_url "x"}}]]]
      (testing (pr-str k)
        (is (contains? (errors-of! (template-action template-ref (merge {:config github-config} definition))) k)))))
  (testing "a slot that the provider doesn't have is named as Data Studio names it"
    (is (= {:http_action_provider.env.slack_api_url "The provider has no variable slot slack_api_url."}
           (errors-of! (template-action "github/create_issue" {:config github-config :env {:slack_api_url "x"}}))))))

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
  (is (nil? (http-actions.definition/provider-errors stamped)))
  (with-redefs [providers/extra-providers [stamped]]
    (testing "a parameter the template hides, which fixes its value, can't be shown"
      (doseq [override [{:hidden false} {:hidden false :default "ops"}]]
        (testing (pr-str override)
          (is (= "The template hides this parameter, which fixes its value."
                 (get (errors-of! (template-action "stamped/add_entry" {:parameters {:source override}}))
                      :http_action_provider.parameters.source))))))
    (testing "while it can still be named, as any parameter can"
      (is (nil? (http-actions.resolve/validate!
                 (template-action "stamped/add_entry" {:parameters {:source {:name "Source"}}}) false))))))

(def ^:private notes
  "A provider whose template's URL has a block of a config value only."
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
                              {:slug "kind" :name "Kind" :type "enum" :values ["a" "b"]}]
                :parameters  [{:slug "file" :type "string" :required true}]
                :request     {:method "POST"
                              :url    "https://notes.example.com/notes[[?labels={{config.labels}}]]"
                              :body   {:type    "json"
                                       :content {:kind  "{{config.kind}}"
                                                 :label "{{config.label}}"
                                                 :path  "{{config.dir}}{{params.file}}"
                                                 :tag   "{{config.tag}}"}}}
                :response    {}}]})

(deftest config-value-literal-text-test
  (with-redefs [providers/extra-providers [notes]]
    (let [errors (fn [template-ref config]
                   (errors-of! {:name                 "addNote"
                                :type                 :http_action_provider
                                :http_action_provider {:template template-ref :config config}}))
          config {:label "l" :dir "d" :tag "t"}]
      (is (nil? (http-actions.definition/provider-errors notes)))
      (testing "a bare {{x}} in a config value is refused"
        (is (contains? (errors "notes/add_note" (assoc config :label "{{x}}")) :http_action_provider.config.label)))
      (testing "a value with a placeholder is for a string entry only"
        (is (=? {:http_action_provider.config.kind #"Only a string config entry.*"}
                (errors "notes/add_note" (assoc config :kind "{{env.k}}"))))
        (is (nil? (errors "notes/add_note" (assoc config :label "{{env.k}}"))))))))

(deftest resolved-definition-is-checked-test
  (let [add-note (fn [config]
                   {:name                 "addNote"
                    :type                 :http_action_provider
                    :http_action_provider {:template "notes/add_note" :config config}})
        config   {:label "l" :dir "d" :tag "t"}]
    (with-redefs [providers/extra-providers [notes]]
      (testing "a block whose only placeholder is a config one is its text when the value is set, and saves"
        (let [action (add-note (assoc config :labels "bug,ui"))]
          (is (= "https://notes.example.com/notes?labels=bug%2Cui"
                 (get-in (http-actions.resolve/resolve-definition action) [:request :url])))
          (is (nil? (http-actions.resolve/validate! action false))))))))

(deftest stored-template-action-is-checked-at-run-time-test
  (testing "a stored template action that its schema refuses isn't configured, as an invalid http_action isn't"
    (let [action (-> (template-action "github/create_issue" {:config github-config :bogus 1})
                     (update :type keyword))]
      (is (=? {:status-code 400 :error-code "not-configured" :message #".*bogus.*"}
              (thrown #(http-actions.resolve/resolve-definition action))))
      (is (=? {:status :broken :reasons [#".*bogus.*"]} (http-actions.resolve/status action))))))

(deftest unexpected-resolve-error-propagates-test
  (testing "an error that isn't a refusal of the definition doesn't make the action broken: it propagates"
    (mt/with-dynamic-fn-redefs [http-actions.definition/own-problems (fn [_ _] (throw (ex-info "a defect" {})))]
      (let [action (update (request-discount) :type keyword)]
        (doseq [f [http-actions.resolve/status http-actions.resolve/action-parameters]]
          (is (thrown-with-msg? ExceptionInfo #"a defect" (f action))))))))
