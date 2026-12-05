(ns ^:synchronized metabase-enterprise.http-actions.definition-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.definition :as http-actions.definition]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util
    :refer [file-bug-report github-config graphql-action request-discount template-action thrown]]
   [metabase.test :as mt])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(defn- errors-of! [action]
  (:errors (thrown #(http-actions.resolve/validate! action false))))

(defn- refuses!
  "Whether `action` is refused with an error under the key `k`, a keyword, or a string of the start of its name."
  [k action]
  (some #(if (keyword? k) (= k %) (str/starts-with? (name %) k)) (keys (errors-of! action))))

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

(deftest list-parameter-validation-test
  (let [ids  {:slug "ids" :type "list" :items {:type "integer" :min 1}}
        with (fn [parameter] (update-in (request-discount) [:http_action :parameters] conj parameter))]
    (testing "a list parameter is accepted"
      (doseq [parameter [ids
                         (assoc ids :max_items 50)
                         (assoc ids :default [1 2])
                         {:slug "kinds" :type "list" :items {:type "enum" :values ["a" "b"]}}]]
        (testing (pr-str parameter)
          (is (nil? (http-actions.resolve/validate! (with parameter) false))))))
    (testing "each rule refuses the parameter, naming where"
      (doseq [[k message parameter]
              [["http_action.parameters[5].default" "Item 2: This value must be an integer."
                (assoc ids :default [1 "x"])]
               ["http_action.parameters[5].min_items" "min_items can't be more than max_items."
                (assoc ids :min_items 5 :max_items 2)]
               ["http_action.parameters[5].min_items" "min_items can't be more than 100 without max_items."
                (assoc ids :min_items 150)]]]
        (is (= message (get (errors-of! (with parameter)) (keyword k))))))
    (testing "a parameter the schema refuses is keyed under the parameter"
      (doseq [parameter [(assoc ids :items {:type "boolean"})
                         (assoc ids :items {:type "list" :items {:type "string"}})
                         (dissoc ids :items)
                         (assoc ids :items {:type "integer" :slug "x"})
                         (assoc ids :max_items 1001)
                         (assoc ids :min_items -1)
                         (assoc ids :default "a")]]
        (testing (pr-str parameter)
          (is (refuses! "http_action.parameters[5]" (with parameter))))))))

(deftest failure-when-schema-test
  (let [with-conditions #(assoc-in (request-discount) [:http_action :response :failure_when] %)]
    (testing "each form of condition, and none, is accepted"
      (doseq [conditions [[{:path "errors"}
                           {:path "ok" :equals false}
                           {:path "a" :equals {:b [1 "x"]}}
                           {:path "data.projects" :absent true}]
                          []]]
        (is (nil? (http-actions.resolve/validate! (with-conditions conditions) false)))))
    (testing "a condition that isn't one of the three forms is refused under its index"
      (doseq [condition [{:path "a..b"} {:path "ok" :equal false} {:path "ok" :absent false}]]
        (testing (pr-str condition)
          (is (refuses! "http_action.response.failure_when[0]" (with-conditions [condition]))))))
    (testing "a null equals is refused under its equals, and equals with absent under the condition"
      (doseq [[k condition] [["http_action.response.failure_when[0].equals" {:path "ok" :equals nil}]
                             ["http_action.response.failure_when[0]" {:path "ok" :equals false :absent true}]]]
        (is (contains? (errors-of! (with-conditions [condition])) (keyword k)))))
    (testing "a template action can't set the template's response"
      (is (contains? (errors-of! (assoc-in file-bug-report [:http_action_provider :response] {:failure_when []}))
                     :http_action_provider.response)))))

(deftest graphql-body-validation-test
  (let [valid (graphql-action {})
        body  (fn [f & args] (apply update-in valid [:http_action :request :body] f args))]
    (testing "a graphql body is valid"
      (is (nil? (http-actions.resolve/validate! valid false))))
    (testing "each rule refuses the body, naming where"
      (doseq [[k action] [[:http_action.request.body.query (body assoc :query " ")]
                          [:http_action.request.body.query (body dissoc :query)]
                          [:http_action.request.body.variables (body assoc :variables ["{{params.team}}"])]
                          [:http_action.request.body.content (body assoc :content {})]
                          [:http_action.parameters (body assoc-in [:variables :x] "{{params.undeclared}}")]
                          [:http_action.secrets (body assoc-in [:variables :x] "{{secrets.undeclared}}")]
                          [:http_action.env (body assoc-in [:variables :x] {:y ["{{env.undeclared}}"]})]
                          [:http_action.request.body.variables.x (body assoc-in [:variables :x] "{{foo.x}}")]]]
        (testing (pr-str k)
          (is (contains? (errors-of! action) k)))))))

(deftest cache-save-rules-test
  (let [read-discount (update-in (request-discount) [:http_action :request :headers] dissoc :X-Idempotency-Key)
        with-cache    (fn [action cache] (assoc-in action [:http_action :response :cache] cache))
        request       #(update-in read-discount [:http_action :request] %)
        graphql       #(assoc-in (graphql-action {}) [:http_action :request :body :query] %)
        ttl           {:ttl_seconds 300}]
    (testing "a cache of 1 to 3600 seconds is saved, for a GET, a POST with a JSON body, or a GraphQL query that reads"
      (doseq [[action cache] [[read-discount {:ttl_seconds 1}]
                              [read-discount ttl]
                              [read-discount {:ttl_seconds 3600}]
                              [(request #(-> % (assoc :method "GET") (dissoc :body))) ttl]
                              [(graphql "query Q { issue(note: \"mutation\") { id } }") ttl]]]
        (is (nil? (http-actions.resolve/validate! (with-cache action cache) false)))))
    (testing "any other cache is refused under its key"
      (doseq [cache [{:ttl_seconds 0} {:ttl_seconds 3601} {:ttl_seconds "300"} {:ttl_seconds 300 :scope "user"}
                     {} false]]
        (testing (pr-str cache)
          (is (refuses! "http_action.response.cache" (with-cache read-discount cache))))))
    (testing "a request that saves without a cache, but sends an idempotency key or writes, is refused one"
      (doseq [[desc action message]
              [["{{request.id}}" (request-discount) #".*\{\{request\.id\}\}.*"]
               ["PUT" (request #(assoc % :method "PUT")) #".*\bPUT\b.*"]
               ["PATCH" (request #(assoc % :method "PATCH")) #".*\bPATCH\b.*"]
               ["DELETE" (request #(assoc % :method "DELETE")) #".*\bDELETE\b.*"]
               ["a GraphQL mutation" (graphql "mutation M { a }")
                "A GraphQL mutation or subscription writes, so it can't cache its result."]]]
        (testing desc
          (is (nil? (http-actions.resolve/validate! action false)))
          (is (=? {:http_action.response.cache message} (errors-of! (with-cache action ttl)))))))))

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

(deftest list-narrowing-test
  (is (nil? (http-actions.definition/provider-errors tagged)))
  (with-redefs [providers/extra-providers [tagged]]
    (testing "overrides that narrow are accepted, and merge into the template's items"
      (let [ids    {:max_items 10 :min_items 1 :items {:max_length 10}}
            action (template-action "tagged/add_tags" {:parameters {:ids ids}})]
        (is (nil? (http-actions.resolve/validate! action false)))
        (is (=? {:parameters [(assoc ids :slug "ids" :type "list" :items {:type "string" :max_length 10})
                              {:slug "more"} {:slug "nums"} {:slug "kinds"} {:slug "plain"}]}
                (http-actions.resolve/resolve-definition (update action :type keyword))))))
    (testing "each override that loosens or doesn't fit is refused with its message"
      (doseq [[message parameter override]
              [["max_items can only lower the template's 20." :ids {:max_items 30}]
               ["min_items can only raise the template's 2." :more {:min_items 1}]
               ["items.max_length can only lower the template's 50." :ids {:items {:max_length 60}}]
               ["items.min can only raise the template's 1." :nums {:items {:min 0}}]
               ["items.max can only lower the template's 10." :nums {:items {:max 11}}]
               ["items.values can only keep some of the template's: a, b, c." :kinds {:items {:values ["a" "d"]}}]
               ["max_items doesn't apply to a parameter of type string." :plain {:max_items 5}]
               ;; without a max_items on the template, a list can't be raised above 100
               ["max_items can only lower the template's 100." :more {:max_items 101}]]]
        (is (= message (get (errors-of! (template-action "tagged/add_tags" {:parameters {parameter override}}))
                            (keyword (str "http_action_provider.parameters." (name parameter))))))))
    (testing "a min_items above the template's max_items is refused under its slug, and a default it refuses too"
      (is (= {:http_action_provider.parameters.ids.min_items "min_items can't be more than max_items."}
             (errors-of! (template-action "tagged/add_tags" {:parameters {:ids {:min_items 30}}}))))
      (is (= {:http_action_provider.parameters.ids.min_items "min_items can't be more than max_items."
              :http_action_provider.parameters.ids.default   "This list must hold at least 30 items."}
             (errors-of! (template-action "tagged/add_tags" {:parameters {:ids {:min_items 30 :default ["a"]}}})))))
    (testing "an items map can't change the item type"
      (is (contains? (errors-of! (template-action "tagged/add_tags" {:parameters {:ids {:items {:type "integer"}}}}))
                     :http_action_provider.parameters.ids.items.type)))
    (is (nil? (http-actions.resolve/validate!
               (template-action "tagged/add_tags" {:parameters {:more {:max_items 100}}}) false)))))

(deftest hidden-parameter-fixed-test
  (is (nil? (http-actions.definition/provider-errors stamped)))
  (with-redefs [providers/extra-providers [stamped]]
    (testing "a parameter the template hides, which fixes its value, can't be shown or given another default"
      (doseq [override [{:default "ops"} {:default "metabase"} {:hidden false} {:hidden false :default "ops"}]]
        (testing (pr-str override)
          (is (= "The template hides this parameter, which fixes its value."
                 (get (errors-of! (template-action "stamped/add_entry" {:parameters {:source override}}))
                      :http_action_provider.parameters.source))))))
    (testing "while it can still be named, as any parameter can"
      (is (nil? (http-actions.resolve/validate!
                 (template-action "stamped/add_entry" {:parameters {:source {:name "Source"}}}) false))))))

(deftest template-cache-narrowing-test
  (is (nil? (http-actions.definition/provider-errors catalog)))
  (testing "a template that writes or sends {{request.id}} can't cache its result"
    (doseq [[path value message] [[[:method] "PUT" #".*\bPUT\b.*"]
                                  [[:headers :X-Idempotency-Key] "{{request.id}}" #".*\{\{request\.id\}\}.*"]]]
      (is (=? {(keyword "templates[0].response.cache") message}
              (http-actions.definition/provider-errors (assoc-in catalog (into [:templates 0 :request] path) value))))))
  (with-redefs [providers/extra-providers [catalog]]
    (let [get-item   #(update (template-action "catalog/get_item" %) :type keyword)
          definition #(http-actions.resolve/resolve-definition (get-item %))]
      (testing "a template action keeps its template's cache, or lowers it, or turns it off"
        (is (= 300 (http-actions.resolve/cache-ttl-seconds (definition {}))))
        (is (= 300 (http-actions.resolve/cache-ttl-seconds (definition {:cache {:ttl_seconds 300}}))))
        (is (= {:ttl_seconds 60} (:cache (:response (definition {:cache {:ttl_seconds 60}})))))
        (is (= {:result {:name "string"}} (:response (definition {:cache false}))))
        (is (nil? (http-actions.resolve/cache-ttl-seconds (definition {:cache false})))))
      (testing "it can't raise it"
        (is (=? {:http_action_provider.cache #".*can only lower the template's 300.*"}
                (errors-of! (template-action "catalog/get_item" {:cache {:ttl_seconds 600}})))))
      (testing "it can't add one to a template that doesn't cache"
        (is (=? {:http_action_provider.cache #".*doesn't cache.*"}
                (errors-of! (template-action "slack/post_message" {:config {:channel "C0123456789"}
                                                                  :cache  {:ttl_seconds 60}})))))
      (testing "turning off a cache that the template doesn't have changes nothing"
        (is (nil? (http-actions.resolve/validate!
                   (template-action "slack/post_message" {:config {:channel "C0123456789"} :cache false}) false))))
      (testing "a cache is false or a TTL, and a value that is neither gets the message of each, as sentences"
        (is (= {:http_action_provider.cache "Should be false. Invalid type."}
               (errors-of! (template-action "catalog/get_item" {:cache true}))))))))

(def ^:private notes
  "A provider whose template's JSON body holds escapes, in its own text and next to its config values, and whose URL has
  a block of a config value only."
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
                :parameters  [{:slug "file" :type "string" :required true}]
                :request     {:method "POST"
                              :url    "https://notes.example.com/notes[[?labels={{config.labels}}]]"
                              :body   {:type    "json"
                                       :content {:kind  "{{config.kind}}"
                                                 :day   "{{config.day}}"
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
      (testing "a value whose pairs are escaped is checked as the text it stands for, as its entry's type says"
        (is (=? {:http_action_provider.config.channel #".*65536.*"}
                (errors "slack/post_message" {:channel (str "\\{{" (apply str (repeat 70000 "a")))})))
        (is (= {:http_action_provider.config.kind "This value must be one of a, b."}
               (errors "notes/add_note" (assoc config :kind "\\{{x}}"))))
        (is (= {:http_action_provider.config.day "This value must be a date, as YYYY-MM-DD."}
               (errors "notes/add_note" (assoc config :day "\\{{x}}"))))
        (is (nil? (errors "notes/add_note" (assoc config :kind "a" :day "2026-12-03" :label "\\{{x}}")))))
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
        config   {:label "l" :dir "d" :tag "t"}
        graphql  (assoc-in notes [:templates 0 :request :body]
                           {:type      "graphql"
                            :query     "query { note(label: \"{{config.label}}\") { id } }"
                            :variables {:file "{{params.file}}"}})]
    (with-redefs [providers/extra-providers [notes]]
      (testing "the definition a template action resolves to is checked as an http_action's: a config value can't name a
                secret through an escaped pair in the name of an env placeholder"
        (let [action (add-note (assoc config :label "{{env.a\\}}\\{{secrets.other}}"))]
          (is (=? {(keyword "http_action_provider.env[0]") #"must start with a letter.*"} (errors-of! action)))
          (is (=? {:status-code 400 :error-code "not-configured"}
                  (thrown #(http-actions.resolve/resolve-definition action))))))
      (testing "a block whose only placeholder is a config one is its text when the value is set, and saves"
        (let [action (add-note (assoc config :labels "bug,ui"))]
          (is (= "https://notes.example.com/notes?labels=bug%2Cui"
                 (get-in (http-actions.resolve/resolve-definition action) [:request :url])))
          (is (nil? (http-actions.resolve/validate! action false))))))
    (testing "a config placeholder in a template's GraphQL query stays text, which refuses the template and an action
              that uses it"
      (is (contains? (http-actions.definition/provider-errors graphql) (keyword "templates[0].request.body.query")))
      (with-redefs [providers/extra-providers [graphql]]
        (is (contains? (errors-of! (add-note config)) :http_action_provider.request.body.query))))))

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
