(ns ^:synchronized metabase-enterprise.http-actions.http-action-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.impl :as http-actions.impl]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu :refer [create! request-discount thrown]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (mt/with-model-cleanup [:model/Action]
                          (thunk)))))

(def ^:private file-bug-report
  "The test backend's `actions/file_bug_report.yaml`, a template action, as the API takes it, binding its token slot to
  another secret."
  {:name                 "fileBugReport"
   :type                 "http_action_provider"
   :http_action_provider {:template   "github/create_issue"
                          :config     {:owner "metabase" :repo "support"}
                          :secrets    {:github_token "github_token_support"}
                          :parameters {:title {:max_length 120}}}})

(defn- named
  "`action` with a name no other action has."
  [action]
  (assoc action :name (str "a" (mt/random-name))))

(def ^:private as-data-app
  "Request options that mark a request as a data app's."
  {:request-options {:headers {"x-metabase-client" "data-app"}}})

(defn- data-actions-root
  "The data actions root Collection, for granting permissions on it."
  []
  (assoc collection/root-collection :namespace (name collection/data-actions-ns)))

(deftest insert-and-select-test
  (testing "an http_action round-trips, with NULL parameters, mappings and settings stored and its parameters computed"
    (let [action (request-discount)
          {:keys [id]} (create! action)]
      (is (= {:parameters nil :parameter_mappings nil :visualization_settings nil :http_action_provider nil}
             (t2/query-one {:select [:parameters :parameter_mappings :visualization_settings :http_action_provider]
                            :from   [:action]
                            :where  [:= :id id]})))
      (testing "and the model reads the NULLs back as nil, not as empty values"
        (is (= {:parameters nil :parameter_mappings nil :visualization_settings nil}
               (select-keys (t2/select-one :model/Action :id id)
                            [:parameters :parameter_mappings :visualization_settings]))))
      (is (=? {:id          id
               :name        (:name action)
               :type        :http_action
               :http_action (:http_action action)
               :parameters  [{:id       "deal_id"
                              :slug     "deal_id"
                              :name     "Deal ID"
                              :type     :number/=
                              :target   [:variable [:template-tag "deal_id"]]
                              :required true}
                             {:id "discount_pct" :type :number/= :required true}
                             {:id "reason" :type :string/= :required false}
                             {:id                   "priority"
                              :type                 :string/=
                              :values_source_type   :static-list
                              :values_source_config {:values ["low" "normal" "high"]}}]}
              (actions/select-action :id id)))))
  (testing "parameters map their types, and a hidden one is left out"
    (is (= [{:id "flag" :slug "flag" :name "Flag" :type :boolean/= :target [:variable [:template-tag "flag"]]
             :required false}
            {:id "day" :slug "day" :name "Day" :type :date/single :target [:variable [:template-tag "day"]]
             :required false}
            {:id "at" :slug "at" :name "When" :type :date/single :target [:variable [:template-tag "at"]]
             :required true}]
           (http-actions.impl/computed-parameters
            {:parameters [{:slug "flag" :type "boolean"}
                          {:slug "day" :type "date"}
                          {:slug "fixed" :type "string" :hidden true :default "x"}
                          {:slug "at" :type "datetime" :name "When" :required true}]}))))
  (testing "a template action is stored too"
    (let [action (named file-bug-report)
          {:keys [id]} (create! action)]
      (is (=? {:type                 :http_action_provider
               :http_action          nil
               :http_action_provider (:http_action_provider action)}
              (actions/select-action :id id))))))

(defn- error-keys!
  "The keys of the `:errors` of the 400 that creating `action` gives."
  [action]
  (set (keys (:errors (create! action 400)))))

(deftest validation-matrix-test
  (let [valid   (request-discount)
        request (fn [f & args] (named (apply update-in valid [:http_action :request] f args)))]
    (testing "the fixture itself is valid"
      (create! valid))
    (testing "each rule refuses the definition, naming where"
      (are [k action] (contains? (error-keys! action) k)
        :http_action.secrets
        (request assoc-in [:headers :X-Key] "{{secrets.undeclared}}")

        :http_action.env
        (request assoc :url "{{env.undeclared}}/x")

        :http_action.parameters
        (request assoc-in [:query :q] "{{params.undeclared}}")

        :http_action.request.url
        (request assoc :url "https://{{params.deal_id}}.example.com/x")

        :http_action.request.body
        (request assoc :method "GET")

        :http_action.response.error_message
        (named (assoc-in valid [:http_action :response :error_message] "errors.0.text"))

        :name
        (assoc valid :name "9x")

        :collection_id
        (named (assoc valid :collection_id (t2/select-one-pk :model/Collection
                                                             :personal_owner_id (mt/user->id :crowberto))))

        :http_action.request.timeout_ms
        (request assoc :timeout_ms 40000)

        :http_action.request.headers.X-B
        (request assoc :headers {:X-B "a\r\nHost: evil"})

        :http_action.request
        (request assoc :url "{{env.crm_base_url}}/{{config.x}}")

        :http_action.request.body
        (request update :body dissoc :type)

        :http_action.request.body.content
        (request update :body dissoc :content)

        :http_action.request.body.content
        (request assoc :body {:type "form" :content "a=b"})

        :http_action.request.method
        (request assoc :method "TRACE")

        :http_action.request.query
        (request assoc :url "{{env.crm_base_url}}/x?source=web" :query {:source "metabase"})

        :http_action.parameters
        (named (update-in valid [:http_action :parameters] conj {:slug "deal_id" :type "string"}))

        (keyword "http_action.parameters[3]")
        (named (assoc-in valid [:http_action :parameters 3]
                         {:slug "priority" :type "enum" :values ["low"] :hidden true}))

        (keyword "http_action.parameters[0].max_length")
        (named (assoc-in valid [:http_action :parameters 0 :max_length] 5))

        (keyword "http_action.parameters[3].default")
        (named (assoc-in valid [:http_action :parameters 3 :values] ["low" "high"]))

        (keyword "http_action.parameters[1].default")
        (named (assoc-in valid [:http_action :parameters 1 :default] 60))

        (keyword "http_action.parameters[2].default")
        (named (update-in valid [:http_action :parameters 2] assoc :max_length 500 :default (apply str (repeat 501 "x"))))

        :http_action_provider
        (named (assoc valid :http_action_provider (:http_action_provider file-bug-report)))

        :http_action_provider.template
        (named (assoc-in file-bug-report [:http_action_provider :template] "create_issue"))

        :http_action_provider.secrets.github_token
        (named (assoc-in file-bug-report [:http_action_provider :secrets :github_token] "github token"))))
    (testing "a duplicate name, ignoring case"
      (is (contains? (error-keys! (update valid :name #(.toUpperCase ^String %))) :name)))
    (testing "the write function checks the definition, so an import does too"
      (is (=? {:status-code 400 :errors {:http_action.secrets some?}}
              (thrown #(actions.models/create-actions! [(-> (request-discount)
                                                            (update :type keyword)
                                                            (assoc-in [:http_action :request :headers :X-Key]
                                                                      "{{secrets.undeclared}}"))]
                                                       {:writer :import})))))))

(defn- with-list-parameter
  "The fixture with `parameter` as a sixth parameter."
  [parameter]
  (update-in (request-discount) [:http_action :parameters] conj parameter))

(deftest list-parameter-validation-test
  (let [ids {:slug "ids" :type "list" :items {:type "integer" :min 1}}]
    (testing "a list parameter is accepted"
      (doseq [parameter [ids
                         (assoc ids :max_items 50)
                         (assoc ids :default [1 2])
                         {:slug "kinds" :type "list" :items {:type "enum" :values ["a" "b"]}}]]
        (testing (pr-str parameter)
          (create! (with-list-parameter parameter)))))
    (testing "each rule refuses the parameter, naming where"
      (are [k message parameter] (= message (get (:errors (create! (with-list-parameter parameter) 400)) k))
        (keyword "http_action.parameters[5].default")
        "Item 2: This value must be an integer."
        (assoc ids :default [1 "x"])

        (keyword "http_action.parameters[5].min_items")
        "min_items can't be more than max_items."
        (assoc ids :min_items 5 :max_items 2)

        (keyword "http_action.parameters[5].min_items")
        "min_items can't be more than 100 without max_items."
        (assoc ids :min_items 150)))
    (testing "a parameter the schema refuses is keyed under the parameter"
      (doseq [parameter [(assoc ids :items {:type "boolean"})
                         (assoc ids :items {:type "list" :items {:type "string"}})
                         (dissoc ids :items)
                         (assoc ids :items {:type "integer" :slug "x"})
                         (assoc ids :max_items 1001)
                         (assoc ids :min_items -1)
                         (assoc ids :default "a")]]
        (testing (pr-str parameter)
          (is (some #(str/starts-with? (name %) "http_action.parameters[5]")
                    (keys (:errors (create! (with-list-parameter parameter) 400))))))))))

(deftest list-computed-parameters-test
  (testing "a list is a multi-select of its item type's Metabase type"
    (is (=? [{:id "tags" :type :string/= :isMultiSelect true :required false}
             {:id "ids" :type :number/= :isMultiSelect true}
             {:id "kinds" :type :string/= :isMultiSelect true
              :values_source_type :static-list :values_source_config {:values ["a" "b"]}}]
            (http-actions.impl/computed-parameters
             {:parameters [{:slug "tags" :type "list" :items {:type "string"}}
                           {:slug "ids" :type "list" :items {:type "integer"}}
                           {:slug "kinds" :type "list" :items {:type "enum" :values ["a" "b"]}}]})))))

(deftest failure-when-schema-test
  (let [with-conditions #(assoc-in (request-discount) [:http_action :response :failure_when] %)]
    (testing "each form of condition, and none, is accepted"
      (is (=? {:http_action {:response {:failure_when [{:path "errors"}
                                                       {:path "ok" :equals false}
                                                       {:path "a" :equals {:b [1 "x"]}}
                                                       {:path "data.projects" :absent true}]}}}
              (create! (with-conditions [{:path "errors"}
                                         {:path "ok" :equals false}
                                         {:path "a" :equals {:b [1 "x"]}}
                                         {:path "data.projects" :absent true}]))))
      (create! (with-conditions [])))
    (testing "a condition that isn't one of the three forms is refused under its index"
      (doseq [condition [{:path "a..b"}
                         {:path "ok" :equal false}
                         {:path "ok" :absent false}]]
        (testing (pr-str condition)
          (is (some #(str/starts-with? (name %) "http_action.response.failure_when[0]")
                    (error-keys! (with-conditions [condition])))))))
    (testing "a null equals is refused under its equals, and equals with absent under the condition"
      (are [k condition] (contains? (error-keys! (with-conditions [condition])) (keyword k))
        "http_action.response.failure_when[0].equals" {:path "ok" :equals nil}
        "http_action.response.failure_when[0]"        {:path "ok" :equals false :absent true}))
    (testing "a template action can't set the template's response"
      (is (contains? (error-keys! (named (assoc-in file-bug-report [:http_action_provider :response]
                                                   {:failure_when []})))
                     :http_action_provider.response)))))

(defn- execute-in-app
  "Run `action` with `params` through the execute endpoint as Rasta in a data app that lists it, expecting `status`."
  [action params status]
  (mt/with-dynamic-fn-redefs [data-apps/http-action-grant (fn [_request _action _action-id] http-actions.tu/app-grant)]
    (mt/user-http-request :rasta :post status (format "action/%d/execute" (:id action)) {:parameters params})))

(deftest failure-condition-test-run-only-test
  (testing "a matched condition is named in the admin test's error, and not in the app's"
    (http-actions.tu/do-with-http-action!
     (assoc-in (request-discount) [:http_action :response]
               {:error_message "error" :failure_when [{:path "ok" :equals false}]})
     (constantly (http-actions.tu/json-response 200 {:ok false :error "not_in_channel"}))
     (fn [action _requests]
       (let [params {:deal_id 5 :discount_pct 10}]
         (is (= {:message "not_in_channel" :error-code "upstream-rejected" :upstream-status 200}
                (execute-in-app action params 400)))
         (is (=? {:response {:status 200}
                  :error    {:message           "not_in_channel"
                             :error-code        "upstream-rejected"
                             :failure-condition {:index 0 :path "ok"}}}
                 (mt/user-http-request :crowberto :post 200 "ee/http-action/test"
                                       {:action_id (:id action) :parameters params}))))))))

(def ^:private graphql-query
  "query Issues($team: String!, $first: Int) {\n  issues(team: $team, first: $first) {nodes {title}}}")

(defn- graphql-action
  "An HTTP action, with a name no other action has, that sends a GraphQL query to the CRM test server and reads its
  answer with `response`, or has no `response` when it is nil."
  [response]
  (named {:type        "http_action"
          :http_action (cond-> {:parameters [{:slug "team" :type "string" :required true}
                                             {:slug "first" :type "integer"}]
                                :secrets    ["crm_api_token"]
                                :env        ["crm_base_url"]
                                :request    {:method  "POST"
                                             :url     "{{env.crm_base_url}}/graphql"
                                             :headers {:Authorization "Bearer {{secrets.crm_api_token}}"}
                                             :body    {:type      "graphql"
                                                       :query     graphql-query
                                                       :variables {:team "{{params.team}}" :first "{{params.first}}"}}}}
                         response (assoc :response response))}))

(deftest graphql-body-validation-test
  (let [valid (graphql-action {})
        body  (fn [f & args] (named (apply update-in valid [:http_action :request :body] f args)))]
    (testing "a graphql body is saved as it is"
      (is (=? {:http_action (:http_action valid)} (create! valid))))
    (testing "each rule refuses the body, naming where"
      (are [k action] (contains? (error-keys! action) k)
        :http_action.request.body.query       (body assoc :query " ")
        :http_action.request.body.query       (body dissoc :query)
        :http_action.request.body.variables   (body assoc :variables ["{{params.team}}"])
        :http_action.request.body.content     (body assoc :content {})
        :http_action.parameters               (body assoc-in [:variables :x] "{{params.undeclared}}")
        :http_action.secrets                  (body assoc-in [:variables :x] "{{secrets.undeclared}}")
        :http_action.env                      (body assoc-in [:variables :x] {:y ["{{env.undeclared}}"]})
        :http_action.request.body.variables.x (body assoc-in [:variables :x] "{{foo.x}}")))))

(deftest graphql-query-placeholder-refused-test
  (testing "a graphql query is sent as written, so one that names a placeholder is refused, pointing to variables"
    (doseq [placeholder ["{{params.team}}" "{{secrets.crm_api_token}}" "{{env.crm_base_url}}"]]
      (testing placeholder
        (is (=? {:errors {:http_action.request.body.query #".* Pass values as \$name through variables\."}}
                (create! (assoc-in (graphql-action {}) [:http_action :request :body :query]
                                   (str "query { issues(team: \"" placeholder "\") {nodes {title}} }"))
                         400)))))))

(deftest graphql-get-refused-test
  (testing "a GET can't have a graphql body, as it can't have any"
    (is (= "A GET request can't have a body."
           (get-in (create! (assoc-in (graphql-action {}) [:http_action :request :method] "GET") 400)
                   [:errors :http_action.request.body])))))

(deftest graphql-defaults-test
  (let [resolved-response #(:response (http-actions.impl/resolve-definition
                                       {:type :http_action :http_action (:http_action (graphql-action %))}))
        result            {:a {:path "data.a" :type "integer"}}
        answer            (constantly (http-actions.tu/json-response 200 {:data {:a 1} :errors [{:message "x"}]}))
        params            {:team "ENG" :first 5}]
    (testing "a graphql body fails on any errors and reads its message from the first"
      (is (= {:failure_when [{:path "errors"}] :error_message "errors[0].message" :result result}
             (resolved-response {:result result})))
      (is (= {:failure_when [{:path "errors"}] :error_message "errors[0].message"}
             (resolved-response nil))))
    (testing "each default applies only where the response has no key of its own"
      (is (= {:error_message "message" :failure_when [{:path "errors"}]}
             (resolved-response {:error_message "message"})))
      (is (= {:failure_when [] :error_message "errors[0].message"}
             (resolved-response {:failure_when []}))))
    (testing "another body type gets neither"
      (let [definition (:http_action (request-discount))]
        (is (= (:response definition)
               (:response (http-actions.impl/resolve-definition {:type :http_action :http_action definition}))))))
    (testing "an answer with data and errors fails by default"
      (http-actions.tu/do-with-http-action!
       (graphql-action {:result result})
       answer
       (fn [action requests]
         (is (= {:message "x" :error-code "upstream-rejected" :upstream-status 200}
                (execute-in-app action params 400)))
         (testing "with the query as written and the variables typed, as JSON"
           (is (= {"query" graphql-query "variables" {"team" "ENG" "first" 5}}
                  (json/decode (:body (last @requests)))))
           (is (= "application/json" (get-in (last @requests) [:headers "content-type"])))))))
    (testing "failing only without data lets the errors through as a result field"
      (http-actions.tu/do-with-http-action!
       (graphql-action {:failure_when [{:path "data" :absent true}]
                        :result       (assoc result :errors {:path "errors" :type "json"})})
       answer
       (fn [action _requests]
         (is (= {:a 1 :errors [{:message "x"}]}
                (execute-in-app action params 200))))))))

(defn- read-discount
  "[[request-discount]] without its idempotency key, which a request that caches its result can't send."
  []
  (update-in (request-discount) [:http_action :request :headers] dissoc :X-Idempotency-Key))

(defn- with-cache
  "`action`, an `http_action` as the API takes it, with a name no other action has, keeping its result as `cache` says."
  [action cache]
  (named (assoc-in action [:http_action :response :cache] cache)))

(deftest cache-save-rules-test
  (let [request #(update-in (read-discount) [:http_action :request] %)
        graphql #(assoc-in (graphql-action {}) [:http_action :request :body :query] %)
        ttl     {:ttl_seconds 300}]
    (testing "a cache of 1 to 3600 seconds is saved, for a GET, a POST with a JSON body, or a GraphQL query that reads"
      (doseq [[action cache] [[(read-discount) {:ttl_seconds 1}]
                              [(read-discount) ttl]
                              [(read-discount) {:ttl_seconds 3600}]
                              [(request #(-> % (assoc :method "GET") (dissoc :body))) ttl]
                              [(graphql "query Q { issue(note: \"mutation\") { id } }") ttl]]]
        (is (=? {:http_action {:response {:cache cache}}} (create! (with-cache action cache))))))
    (testing "any other cache is refused under its key"
      (doseq [cache [{:ttl_seconds 0} {:ttl_seconds 3601} {:ttl_seconds "300"} {:ttl_seconds 300 :scope "user"} {}
                     false]]
        (testing (pr-str cache)
          (is (some #(str/starts-with? (name %) "http_action.response.cache")
                    (error-keys! (with-cache (read-discount) cache)))))))
    (testing "a request that saves without a cache, but sends an idempotency key or writes, is refused one"
      (doseq [[desc action message]
              [["{{request.id}}" (request-discount) #".*\{\{request\.id\}\}.*"]
               ["PUT" (request #(assoc % :method "PUT")) #".*\bPUT\b.*"]
               ["PATCH" (request #(assoc % :method "PATCH")) #".*\bPATCH\b.*"]
               ["DELETE" (request #(assoc % :method "DELETE")) #".*\bDELETE\b.*"]
               ["a GraphQL mutation" (graphql "mutation M { a }")
                (str "This query has the word mutation or subscription outside braces, so it counts as a write, which "
                     "can't cache its result. If it only reads, rename the operation, variable, fragment or type with "
                     "that name.")]]]
        (testing desc
          (create! (named action))
          (is (=? {:errors {:http_action.response.cache message}} (create! (with-cache action ttl) 400))))))))

(deftest header-names-equal-ignoring-case-test
  (testing "header names equal ignoring case are refused, keyed by each, as their order would matter"
    (let [with-headers #(assoc-in (read-discount) [:http_action :request :headers] %)]
      (doseq [action [(named (with-headers {:X-A "1" :x-a "2"}))
                      (with-cache (with-headers {:X-A "1" :x-a "2"}) {:ttl_seconds 300})]]
        (is (=? {:errors {:http_action.request.headers.X-A #".*X-A, x-a.*"
                          :http_action.request.headers.x-a #".*X-A, x-a.*"}}
                (create! action 400))))
      (testing "names that differ by more than case save"
        (create! (named (with-headers {:X-A "1" :X-B "2"})))))))

(deftest update-test
  (testing "PUT replaces the definition, checks it, and keeps an HTTP action one"
    (let [{:keys [id]} (create! (request-discount))
          path         (str "action/" id)
          definition   (assoc-in (:http_action (request-discount)) [:request :method] "PUT")]
      (is (=? {:http_action {:request {:method "PUT"}}}
              (mt/user-http-request :crowberto :put 200 path {:http_action definition})))
      (is (=? {:name "renamed"} (mt/user-http-request :crowberto :put 200 path {:name "renamed"})))
      (is (=? {:errors {:http_action.secrets some?}}
              (mt/user-http-request :crowberto :put 400 path
                                    {:http_action (assoc-in definition [:request :headers :X-Key]
                                                            "{{secrets.x}}")})))
      (is (=? {:errors {:type some?}}
              (mt/user-http-request :crowberto :put 400 path {:type "query"}))))))

(deftest detach-test
  (testing "PUT detaches a template action: it becomes an http_action with what the template resolves to"
    (let [{:keys [id]}          (create! (named file-bug-report))
          path                  (str "action/" id)
          {:keys [http_action]} (mt/user-http-request :crowberto :post 200 "ee/http-action/resolve"
                                                      {:action (select-keys file-bug-report
                                                                            [:type :http_action_provider])})]
      (testing "a PUT is refused while the template's map is still set, and changes nothing"
        (is (=? {:errors {:http_action_provider some?}}
                (mt/user-http-request :crowberto :put 400 path {:type "http_action" :http_action http_action})))
        (is (=? {:type                 :http_action_provider
                 :http_action          nil
                 :http_action_provider (:http_action_provider file-bug-report)}
                (t2/select-one [:model/Action :type :http_action :http_action_provider] :id id))))
      (is (=? {:type "http_action" :http_action http_action :http_action_provider nil}
              (mt/user-http-request :crowberto :put 200 path {:type                 "http_action"
                                                              :http_action          http_action
                                                              :http_action_provider nil})))
      (is (=? {:type :http_action :http_action http_action :http_action_provider nil}
              (t2/select-one [:model/Action :type :http_action :http_action_provider] :id id))))))

(deftest non-http-action-has-no-definition-test
  (testing "a query action can't be given the definition of an HTTP action"
    (mt/with-temp [:model/Action {:keys [id]} {:name "Plain" :type :query}]
      (testing "through the API"
        (is (=? {:errors {:http_action some?}}
                (mt/user-http-request :crowberto :put 400 (str "action/" id)
                                      {:http_action (:http_action (request-discount))}))))
      (testing "or by an import, which updates"
        (is (=? {:status-code 400 :errors {:http_action_provider some?}}
                (thrown #(actions.models/update-actions!
                          [{:id id :http_action_provider (:http_action_provider file-bug-report)}]
                          {:writer :import})))))
      (is (= {:http_action nil :http_action_provider nil}
             (t2/select-one [:model/Action :http_action :http_action_provider] :id id)))))
  (testing "or by an import that creates it"
    (is (=? {:status-code 400 :errors {:http_action some?}}
            (thrown #(actions.models/create-actions! [{:name        "Plain"
                                                       :type        :query
                                                       :http_action (:http_action (request-discount))}]
                                                     {:writer :import}))))))

(deftest archive-keeps-stored-definition-test
  (testing "archiving and restoring an HTTP action don't check its stored definition, which a later rule may refuse"
    (let [{:keys [id]} (create! (request-discount))
          path         (str "action/" id)]
      (t2/update! :action :id id {:http_action (json/encode (assoc-in (:http_action (request-discount))
                                                                      [:request :timeout_ms] 40000))})
      (is (=? {:archived true} (mt/user-http-request :crowberto :put 200 path {:archived true})))
      (is (=? {:archived false} (mt/user-http-request :crowberto :put 200 path {:archived false})))
      (is (=? {:description "Now described"}
              (mt/user-http-request :crowberto :put 200 path {:description "Now described"})))
      (testing "while a rename checks it"
        (is (=? {:errors {:http_action.request.timeout_ms some?}}
                (mt/user-http-request :crowberto :put 400 path {:name (str "a" (mt/random-name))})))))))

(deftest dashcard-hides-http-action-test
  (testing "a dashcard that points at an HTTP action shows no action, so no reader of the dashboard sees its definition"
    (let [{action-id :id} (create! (request-discount))]
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id :action_id action-id}]
        (doseq [user [:rasta :crowberto]]
          (testing user
            (let [[dashcard] (:dashcards (mt/user-http-request user :get 200 (str "dashboard/" dashboard-id)))]
              (is (= action-id (:action_id dashcard)))
              (is (not (contains? dashcard :action))))))))))

(deftest feature-gating-test
  (testing "without the data apps feature, creating an HTTP action is refused"
    (mt/with-premium-features #{}
      (create! (request-discount) 402)))
  (doseq [action [(request-discount) (named file-bug-report)]
          :let   [{:keys [id]} (create! action)
                  path         (str "action/" id)
                  stored       #(t2/select-one :model/Action :id id)
                  before       (stored)]]
    (testing (str "without the feature, a stored " (:type action) " is refused")
      (mt/with-premium-features #{}
        (doseq [[method route & args] [[:post (str path "/execute") {:parameters {}}]
                                       [:get "action" :type (:type action)]
                                       [:get path]
                                       [:put path {:name "renamed"}]
                                       [:delete path]]]
          (testing (str method " " route " " (pr-str args))
            (mt/assert-has-premium-feature-error
             "HTTP actions"
             (apply mt/user-http-request :crowberto method 402 route args))))
        (testing "to a non-admin as before"
          (mt/user-http-request :rasta :get 403 path)
          (mt/user-http-request :rasta :put 403 path {:name "mine"})
          (mt/user-http-request :rasta :delete 403 path)))
      (testing "and stays as it was"
        (is (= before (stored)))))
    (testing (str "with the feature, an admin deletes a stored " (:type action))
      (mt/user-http-request :crowberto :delete 204 path)
      (mt/user-http-request :crowberto :get 404 path)
      (is (nil? (stored))))))

(deftest hooks-without-feature-test
  (let [{:keys [id]} (create! (request-discount))
        stored       #(t2/select-one :model/Action :id id)
        before       (stored)
        new-action   #(update (request-discount) :type keyword)
        unchecked    (assoc-in (:http_action (request-discount)) [:request :headers :X-Key] "{{secrets.undeclared}}")]
    (mt/with-premium-features #{}
      (testing "without the data apps feature, the write functions refuse to create or update an HTTP action"
        (is (=? {:status-code 402} (thrown #(actions.models/create-actions! [(new-action)]))))
        (is (=? {:status-code 402}
                (thrown #(actions.models/update-actions!
                          [{:id id :http_action (assoc-in (:http_action (new-action)) [:request :method] "PUT")}]))))
        (is (= before (stored))))
      (testing "an import creates and updates one without checking it"
        (let [[{imported-id :id}] (actions.models/create-actions! [(assoc (new-action) :http_action unchecked)]
                                                                  {:writer :import})]
          (is (= unchecked (t2/select-one-fn :http_action :model/Action :id imported-id))))
        (actions.models/update-actions! [{:id id :http_action unchecked}] {:writer :import})
        (is (= unchecked (:http_action (stored)))))
      (testing "an HTTP action has no parameters, as nothing computes them"
        (is (= [] (:parameters (actions/select-action :id id)))))
      (testing "running one is refused, whatever the grant"
        (is (=? {:status-code 402}
                (thrown #(mt/with-test-user :crowberto
                           (actions/execute-action! (actions/select-action :id id) {} {:http-grant :admin-test}))))))
      (testing "the list of actions leaves HTTP actions out, and asking for them by type is refused"
        (is (not-any? (comp #{id} :id) (mt/user-http-request :crowberto :get 200 "action")))
        (mt/assert-has-premium-feature-error
         "HTTP actions"
         (mt/user-http-request :crowberto :get 402 "action" :type "http_action"))))))

(deftest query-action-without-feature-test
  (testing "a query action is created, read, listed, updated and deleted without the data apps feature"
    (mt/with-actions-enabled
      (mt/with-premium-features #{}
        (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "action"
                                                 {:name          "Rename venue"
                                                  :type          "query"
                                                  :dataset_query {:database (mt/id)
                                                                  :type     "native"
                                                                  :native   {:query "UPDATE venues SET name = 'x' WHERE id = 1"}}})
              path         (str "action/" id)]
          (is (=? {:id id :type "query"} (mt/user-http-request :crowberto :get 200 path)))
          (is (some #{id} (map :id (mt/user-http-request :crowberto :get 200 "action"))))
          (is (=? {:name "Renamed"} (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})))
          (testing "while making it an HTTP action is refused, with or without the feature"
            (mt/user-http-request :crowberto :put 400 path {:type "http_action"})
            (is (= :query (t2/select-one-fn :type :model/Action :id id))))
          (mt/user-http-request :crowberto :delete 204 path)
          (is (not (t2/exists? :model/Action :id id))))))))

(deftest admin-in-app-scope-test
  (let [action       (request-discount)
        {:keys [id]} (create! action)
        path         (str "action/" id)]
    (testing "outside the data-app scope, an admin reads the definition"
      (is (=? {:http_action (:http_action action)} (mt/user-http-request :crowberto :get 200 path))))
    (testing "inside it, even an admin is refused"
      (mt/user-http-request :crowberto :get 403 path as-data-app))
    (testing "and the list leaves it out"
      (is (not-any? #{id} (map :id (mt/user-http-request :crowberto :get 200 "action" as-data-app
                                                         :type "http_action")))))))

(deftest read-policy-test
  (testing "a user with read on the data actions root can't read an HTTP action"
    (perms.test-util/with-restored-perms!
      (perms/grant-collection-read-permissions! (perms/all-users-group) (data-actions-root))
      (let [{:keys [id]} (create! (request-discount))]
        (mt/user-http-request :rasta :get 403 (str "action/" id))
        (is (not-any? #{id} (map :id (mt/user-http-request :rasta :get 200 "action" :type "http_action"))))
        (testing "nor write it"
          (mt/user-http-request :rasta :put 403 (str "action/" id) {:name "mine"}))))))

(deftest read-only-remote-sync-test
  (testing "where remote sync keeps HTTP actions read-only, even an admin can't change or delete one"
    (let [{:keys [id]} (create! (request-discount))
          path         (str "action/" id)
          stored       #(t2/select-one :model/Action :id id)
          before       (stored)]
      (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
        (is (false? (:can_write (mt/user-http-request :crowberto :get 200 path))))
        (mt/user-http-request :crowberto :put 403 path {:archived true})
        (mt/user-http-request :crowberto :delete 403 path))
      (is (= before (stored))))))

(defn- listed!
  "The ids of the actions `GET /api/action` with `params` lists to an admin."
  [& params]
  (set (map :id (apply mt/user-http-request :crowberto :get 200 "action" params))))

(deftest list-filters-test
  (let [{:keys [id]} (create! (request-discount))]
    (testing "the action list and the data actions root have no HTTP actions"
      (is (not (contains? (listed!) id)))
      (is (not-any? #(= ["action" id] [(:model %) (:id %)])
                    (:data (mt/user-http-request :crowberto :get 200 "collection/root/items"
                                                 :namespace "data-actions")))))
    (testing "an admin lists them by their type"
      (is (contains? (listed! :type "http_action") id)))))

(deftest archive-test
  (let [{:keys [id]} (create! (request-discount))
        path         (str "action/" id)]
    (testing "archiving takes the action out of execution"
      (is (=? {:archived true :archived_directly true}
              (mt/user-http-request :crowberto :put 200 path {:archived true})))
      (is (nil? (actions/select-action :id id :archived false)))
      (is (contains? (listed! :type "http_action" :archived true) id))
      (is (not (contains? (listed! :type "http_action") id))))
    (testing "restoring brings it back"
      (is (=? {:archived false :archived_directly false}
              (mt/user-http-request :crowberto :put 200 path {:archived false})))
      (is (=? {:id id} (actions/select-action :id id :archived false))))
    (testing "an archived action uses nothing"
      (mt/user-http-request :crowberto :put 200 path {:archived true})
      (is (not-any? #{{:id id :name (t2/select-one-fn :name :model/Action :id id)}}
                    (get-in (http-request/usages :actions) [:secrets "crm_api_token"]))))))

(deftest read-archived-test
  (testing "an admin reads an archived HTTP action, whose page offers to restore or delete it"
    (let [{:keys [id]} (create! (request-discount))
          path         (str "action/" id)]
      (mt/user-http-request :crowberto :put 200 path {:archived true})
      (is (=? {:id id :archived true :can_write true :status {:status string?}}
              (mt/user-http-request :crowberto :get 200 path))))))

(deftest definitionless-action-broken-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (doseq [action-type ["http_action" "http_action_provider"]]
        (testing (str "an action of type " action-type " whose row holds no definition is broken")
          (let [id (t2/insert-returning-pk! :action {:type       action-type
                                                     :name       (str "a" (mt/random-name))
                                                     :entity_id  (u/generate-nano-id)
                                                     :created_at [:now]
                                                     :updated_at [:now]})]
            (is (=? {:status {:status "broken" :reasons [(re-pattern (str ".*needs its " action-type ".*"))]}}
                    (mt/user-http-request :crowberto :get 200 (str "action/" id))))))))))

(deftest public-uuid-refused-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (let [{:keys [id]} (create! (request-discount))]
      (testing "an HTTP action can't be made public"
        (mt/user-http-request :crowberto :post 400 (format "action/%d/public_link" id))
        (is (nil? (t2/select-one-fn :public_uuid :model/Action :id id))))
      (testing "nor written with a public UUID"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP action"
                              (actions.models/update-actions! [{:id id :public_uuid (str (random-uuid))}]
                                                              {:writer :import})))))))

(deftest usages-test
  (testing "an HTTP action uses the secrets and env values it declares, and a template action those it binds"
    (let [discount (create! (request-discount))
          bug      (create! (named file-bug-report))
          usages   (http-request/usages :actions)
          item     (fn [action] {:id (:id action) :name (:name action)})]
      (is (some #{(item discount)} (get-in usages [:secrets "crm_api_token"])))
      (is (some #{(item discount)} (get-in usages [:env "crm_base_url"])))
      (is (some #{(item bug)} (get-in usages [:secrets "github_token_support"])))
      (is (not-any? #{(item discount)} (get-in usages [:secrets "crm_base_url"])))
      (is (every? #(= #{:id :name} (set (keys %))) (mapcat val (:secrets usages))))
      (testing "an env value a template action reads carries the default of its slot, which applies while it isn't set"
        (is (some #{(assoc (item bug) :default "https://api.github.com")}
                  (get-in usages [:env "github_api_url"]))))
      (testing "an env value an HTTP request reads has no default"
        (is (some #{(item discount)} (get-in usages [:env "crm_base_url"])))
        (is (not-any? #(and (= (:id discount) (:id %)) (contains? % :default))
                      (mapcat val (:env usages))))))))

(deftest write-statement-counts-test
  (testing "creating HTTP actions runs as many statements for 2 as for 6"
    (let [create  (fn [n]
                    (actions.models/create-actions!
                     (mapv (fn [_] (-> (request-discount) (update :type keyword))) (range n))))
          counted (fn [n] (events.tu/statement-count! #(create n)))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))
