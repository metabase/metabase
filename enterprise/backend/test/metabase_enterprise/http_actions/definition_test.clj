(ns metabase-enterprise.http-actions.definition-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.definition :as http-actions.definition]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util
    :refer [crm-service-eid graphql-action request-discount thrown with-crm-service]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.net URL)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:data-apps} (with-crm-service (thunk)))))

(defn- errors-of!
  ([action]
   (errors-of! action false))
  ([action import?]
   (:errors (thrown #(http-actions.resolve/validate! [action] import?)))))

(def ^:private bad-paths
  "Paths a save refuses: one without a leading `/`, which would extend the service's host, one that starts a new
  authority, and one with a query or a fragment."
  ["chat.postMessage" "@evil.example" ".evil.example/x" "//evil.example/x" "/x?y=1" "/x#top"])

(defn- refuses!
  "Whether `action` is refused with an error under the key `k`, a keyword, or a string of the start of its name."
  [k action]
  (some #(if (keyword? k) (= k %) (str/starts-with? (name %) k)) (keys (errors-of! action))))

(deftest validation-matrix-test
  (let [valid   (request-discount)
        request (fn [f & args] (apply update-in valid [:http_action :request] f args))]
    (testing "the fixture is valid"
      (is (nil? (http-actions.resolve/validate! [valid] false))))
    (testing "each rule refuses the definition, naming where"
      (doseq [[k action]
              (concat
               [[:http_action.service (update valid :http_action dissoc :service)]
                [:http_action.service (assoc-in valid [:http_action :service] "not an entity id")]
                [:http_action.service (assoc-in valid [:http_action :service] "missingservice0000001")]
                [:http_action.parameters (request assoc-in [:query :q] "{{params.undeclared}}")]
                [:http_action.request.url (request assoc :url "https://api.example.com/x")]
                ;; `env.*`, the old name of `variables.*`, is no placeholder
                [:http_action.request.path (request assoc :path "/{{env.crm_base_url}}")]
                [:http_action.response.error_message
                 (assoc-in valid [:http_action :response :error_message] "errors.0.text")]
                [:name (assoc valid :name "9x")]
                [:http_action.request.timeout_ms (request assoc :timeout_ms 40000)]
                [:http_action.request.sign_identity (request assoc :sign_identity true)]
                [:http_action.request.body (request update :body dissoc :type)]
                [:http_action.request.body.content (request update :body dissoc :content)]
                [:http_action.request.body.content (request assoc :body {:type "form" :content "a=b"})]
                [:http_action.request.method (request assoc :method "TRACE")]
                [:http_action.parameters
                 (update-in valid [:http_action :parameters] conj {:slug "deal_id" :type "string"})]
                [(keyword "http_action.parameters[0].max_length")
                 (assoc-in valid [:http_action :parameters 0 :max_length] 5)]
                [:http_action.secrets (assoc-in valid [:http_action :secrets] ["crm_api_token"])]]
               (for [path bad-paths]
                 [:http_action.request.path (request assoc :path path)]))]
        (testing (pr-str k action)
          (is (contains? (errors-of! action) k)))))
    (testing "the messages of one key are joined as sentences"
      (is (= {:name (str "Should be at most 254 characters. "
                         "Must start with a letter and hold only letters, digits and underscores.")}
             (errors-of! (assoc valid :name (apply str "9" (repeat 300 "x")))))))))

(deftest hidden-parameter-needs-default-test
  (let [action (-> (request-discount)
                   (assoc-in [:http_action :parameters 3] {:slug "priority" :type "enum" :values ["low"] :hidden true})
                   (assoc-in [:http_action :request :query :q] "{{params.undeclared}}"))]
    (testing "a hidden parameter without a default is refused next to the definition's other errors"
      (is (=? {(keyword "http_action.parameters[3]") "A hidden parameter needs a default."
               :http_action.parameters               #".*params\.undeclared.*"}
              (errors-of! action))))
    (testing "in the user's language"
      (mt/with-mock-i18n-bundles! {"es" {:messages {"A hidden parameter needs a default." "Falta un valor."}}}
        (mt/with-user-locale "es"
          (is (= "Falta un valor." (get (errors-of! action) (keyword "http_action.parameters[3]")))))))))

(deftest merge-definition-test
  (let [service {:secrets   [{:name "token" :description "The token"}]
                 :variables [{:name "base" :default "https://api.example"}]
                 :request   {:url           "{{variables.base}}/v1"
                             :headers       {:Authorization "Bearer {{secrets.token}}" :Accept "application/json"}
                             :timeout_ms    5000
                             :sign_identity true}
                 :response  {:error_message "error" :success_status [200]}}
        action  {:service crm-service-eid
                 :request {:method "GET" :path "/items"}}
        merged  #(http-actions.resolve/merge-definition service (update action :request merge %))]
    (testing "the URL is the service's followed by the action's path"
      (is (= "{{variables.base}}/v1/items" (get-in (merged {}) [:request :url])))
      (is (= "{{variables.base}}/v1" (get-in (merged {:path ""}) [:request :url])))
      (is (= "{{variables.base}}/v1" (get-in (http-actions.resolve/merge-definition
                                              service (update action :request dissoc :path))
                                             [:request :url]))))
    (testing "the action's headers are added, and one named as a service's header, ignoring case, replaces it"
      (is (= {:authorization "b" :Accept "application/json" :X "c"}
             (get-in (merged {:headers {:authorization "b" :X "c"}}) [:request :headers]))))
    (testing "each response key the action sets replaces the service's"
      (is (= {:error_message "error" :success_status [200] :result {:id "string"}}
             (:response (http-actions.resolve/merge-definition
                         service (assoc action :response {:result {:id "string"}})))))
      (is (= {:error_message "message" :success_status [200]}
             (:response (http-actions.resolve/merge-definition
                         service (assoc action :response {:error_message "message"}))))))
    (testing "the timeout is the action's when it sets one, else the service's"
      (is (=? {:timeout_ms 5000} (:request (merged {}))))
      (is (=? {:timeout_ms 1000} (:request (merged {:timeout_ms 1000})))))
    (testing "the identity is the service's alone, whatever a stored action says"
      (is (true? (get-in (merged {:sign_identity false}) [:request :sign_identity])))
      (is (not (contains? (:request (http-actions.resolve/merge-definition
                                     (update service :request dissoc :sign_identity)
                                     (assoc-in action [:request :sign_identity] true)))
                          :sign_identity))))
    (testing "the secrets and variables are the names the merged request uses"
      (is (=? {:service crm-service-eid :secrets ["other" "token"] :variables ["base"]}
              (merged {:query {:key "{{secrets.other}}"}}))))))

(deftest list-parameter-validation-test
  (let [ids  {:slug "ids" :type "list" :items {:type "integer" :min 1}}
        with (fn [parameter] (update-in (request-discount) [:http_action :parameters] conj parameter))]
    (testing "a list parameter is accepted"
      (doseq [parameter [ids
                         (assoc ids :max_items 50)
                         (assoc ids :default [1 2])
                         {:slug "kinds" :type "list" :items {:type "enum" :values ["a" "b"]}}]]
        (testing (pr-str parameter)
          (is (nil? (http-actions.resolve/validate! [(with parameter)] false))))))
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
        (is (nil? (http-actions.resolve/validate! [(with-conditions conditions)] false)))))
    (testing "a condition that isn't one of the three forms is refused under its index"
      (doseq [condition [{:path "a..b"} {:path "ok" :equal false} {:path "ok" :absent false}]]
        (testing (pr-str condition)
          (is (refuses! "http_action.response.failure_when[0]" (with-conditions [condition]))))))
    (testing "a null equals is refused under its equals, and equals with absent under the condition"
      (doseq [[k condition] [["http_action.response.failure_when[0].equals" {:path "ok" :equals nil}]
                             ["http_action.response.failure_when[0]" {:path "ok" :equals false :absent true}]]]
        (is (contains? (errors-of! (with-conditions [condition])) (keyword k)))))))

(deftest graphql-body-validation-test
  (let [valid (graphql-action {})
        body  (fn [f & args] (apply update-in valid [:http_action :request :body] f args))]
    (testing "a graphql body is valid"
      (is (nil? (http-actions.resolve/validate! [valid] false))))
    (testing "each rule refuses the body, naming where"
      (doseq [[k action] [[:http_action.request.body.query (body assoc :query " ")]
                          [:http_action.request.body.query (body dissoc :query)]
                          [:http_action.request.body.variables (body assoc :variables ["{{params.team}}"])]
                          [:http_action.request.body.content (body assoc :content {})]
                          [:http_action.parameters (body assoc-in [:variables :x] "{{params.undeclared}}")]
                          [:http_action.request.body.variables.x (body assoc-in [:variables :x] "{{foo.x}}")]]]
        (testing (pr-str k)
          (is (contains? (errors-of! action) k)))))))

(deftest path-cannot-move-host-test
  (testing "a path that could move the request off the service's host is refused"
    (doseq [path bad-paths]
      (testing path
        (is (contains? (errors-of! (assoc-in (request-discount) [:http_action :request :path] path))
                       :http_action.request.path)))))
  (testing "every path a save accepts keeps the service's origin, whatever the values"
    (let [service {:request {:url "https://api.example.com"}}]
      (doseq [path  ["" "/" "/x" "/x/{{params.a}}" "/{{params.a}}" "/%2F%2Fevil.example" "/x@evil.example"
                     "/.evil.example" "/\\evil.example"]
              value ["evil.example" "/evil.example" "@evil.example" "//evil.example"]]
        (testing [path value]
          (let [definition (http-actions.resolve/merge-definition
                            service
                            {:service    crm-service-eid
                             :parameters [{:slug "a" :type "string"}]
                             :request    {:method "GET" :path path}})]
            (when (empty? (http-actions.definition/effective-problems [:http_action] definition))
              (when-let [rendered (try
                                    (http-request/render-request (:request definition) {:params {"a" value}})
                                    (catch ExceptionInfo _ nil))]
                (is (= "api.example.com" (.getHost (URL. ^String (:url rendered)))))))))))))

(deftest missing-service-test
  (let [action (assoc-in (request-discount) [:http_action :service] "missingservice0000001")]
    (testing "an API write refuses an action whose service is missing"
      (is (=? {:http_action.service #".*missing.*"} (errors-of! action))))
    (testing "an import stores it"
      (is (nil? (http-actions.resolve/validate! [action] true))))
    (testing "running it answers not-configured"
      (is (=? {:status-code 400 :error-code "not-configured" :missing-service true}
              (thrown #(http-actions.resolve/resolve-action (update action :type keyword))))))
    (testing "its status is broken, saying the service is missing"
      (is (=? [{:status :broken :reasons [#".*service.*missing.*"]}]
              (http-actions.resolve/statuses [action]))))))

(defmacro ^:private with-crm-cache
  "Run `body` with the CRM service keeping a successful result for `ttl-seconds`."
  [ttl-seconds & body]
  `(mt/with-temp-vals-in-db :model/HttpService (t2/select-one-pk :model/HttpService :entity_id crm-service-eid)
                            {:response {:cache {:ttl_seconds ~ttl-seconds}}}
     ~@body))

(deftest service-cache-test
  (let [read-discount (update-in (request-discount) [:http_action :request :headers] dissoc :X-Idempotency-Key)
        with-cache    (fn [action cache] (assoc-in action [:http_action :response :cache] cache))
        cache-of      #(get-in (http-actions.resolve/resolve-action (update % :type keyword))
                               [:definition :response :cache])
        reading-graphql #(assoc-in (graphql-action {}) [:http_action :request :body :query] %)]
    (with-crm-cache 300
      (testing "an action of a service that caches 300 seconds caches 300 seconds"
        (is (nil? (http-actions.resolve/validate! [read-discount] false)))
        (is (= {:ttl_seconds 300} (cache-of read-discount))))
      (testing "an action's TTL lowers the service's, and false keeps no result"
        (is (= {:ttl_seconds 60} (cache-of (with-cache read-discount {:ttl_seconds 60}))))
        (is (nil? (cache-of (with-cache read-discount false)))))
      (testing "raising the service's TTL is a save error at the action's cache"
        (is (=? {:http_action.response.cache #".*300.*"}
                (errors-of! (with-cache read-discount {:ttl_seconds 600})))))
      (testing "any value but false or a TTL of 1 to 3600 seconds is refused under its key"
        (doseq [cache [{:ttl_seconds 0} {:ttl_seconds 3601} {:ttl_seconds "300"} {:ttl_seconds 300 :scope "user"}
                       {} true]]
          (testing (pr-str cache)
            (is (refuses! "http_action.response.cache" (with-cache read-discount cache))))))
      (testing "an action that writes, of a service that caches, is refused unless it turns the cache off, as the
                message says"
        (doseq [action [(request-discount)
                        (assoc-in read-discount [:http_action :request :method] "PUT")
                        (reading-graphql "mutation M { close(id: 1) { id } }")]]
          (testing (pr-str (get-in action [:http_action :request :method]))
            (is (=? {:http_action.response.cache #".*cache to false.*"} (errors-of! action)))
            (is (nil? (http-actions.resolve/validate! [(with-cache action false)] false))))))
      (testing "a GraphQL query that reads keeps the service's cache"
        (is (nil? (http-actions.resolve/validate! [(reading-graphql "query Q { issue(note: \"mutation\") { id } }")]
                                                  false)))))
    (with-crm-cache 30
      (testing "a service later lowered below the action's TTL gives the action the service's"
        (is (= {:ttl_seconds 30} (cache-of (with-cache read-discount {:ttl_seconds 60}))))))
    (testing "an action of a service that doesn't cache can't set a TTL, and false changes nothing"
      (is (=? {:http_action.response.cache #".*doesn't cache.*"}
              (errors-of! (with-cache read-discount {:ttl_seconds 60}))))
      (is (nil? (http-actions.resolve/validate! [(with-cache read-discount false)] false))))))

(deftest unexpected-resolve-error-propagates-test
  (testing "an error that isn't a refusal of the definition doesn't make the action valid: it propagates"
    (mt/with-dynamic-fn-redefs [http-actions.definition/effective-problems (fn [_ _] (throw (ex-info "a defect" {})))]
      (let [action (update (request-discount) :type keyword)]
        (doseq [f [#(http-actions.resolve/validate! [%] false) http-actions.resolve/check-draft]]
          (is (thrown-with-msg? ExceptionInfo #"a defect" (f action))))))))

(defn- status-of [action]
  (first (http-actions.resolve/statuses [action])))

(deftest needs-setup-status-test
  (testing "an action whose service's secret and variable have no value needs setup, each named"
    (is (=? {:status :needs-setup :reasons [#".*crm_api_token.*" #".*crm_base_url.*"]}
            (status-of (request-discount)))))
  (mt/with-temp [:model/HttpRequestSecret _ {:service_entity_id crm-service-eid :name "crm_api_token" :allowed_hosts []}
                 :model/HttpRequestVariable _ {:service_entity_id crm-service-eid :name "crm_base_url"}]
    (testing "a row without a value isn't set"
      (is (=? {:status :needs-setup :reasons [#".*crm_api_token.*" #".*crm_base_url.*"]}
              (status-of (request-discount))))))
  (mt/with-temp [:model/HttpRequestSecret _ {:service_entity_id crm-service-eid :name "crm_api_token" :value "t"
                                             :allowed_hosts     ["https://crm.example"]}]
    (testing "with the secret set, only the variable is missing"
      (is (=? {:status :needs-setup :reasons [#".*crm_base_url.*"]} (status-of (request-discount)))))
    (mt/with-temp [:model/HttpRequestVariable _ {:service_entity_id crm-service-eid :name "crm_base_url"
                                                 :value             "https://crm.example"}]
      (testing "with both set it is ok"
        (is (= {:status :ok :reasons []} (status-of (request-discount)))))
      (testing "a value of the same name on another service doesn't count"
        (mt/with-temp [:model/HttpService {other :entity_id} {:name    "Other CRM"
                                                              :request {:url "{{variables.crm_base_url}}"}}]
          (is (=? {:status :needs-setup :reasons [#".*crm_base_url.*"]}
                  (status-of (assoc-in (request-discount) [:http_action :service] other)))))))))

(deftest variable-default-counts-as-set-test
  (mt/with-temp [:model/HttpService {service :entity_id}
                 {:name      "Defaulted"
                  :variables [{:name "api_url" :default "https://api.example"}]
                  :request   {:url "{{variables.api_url}}"}}]
    (is (= {:status :ok :reasons []}
           (status-of {:name        "defaulted"
                       :type        :http_action
                       :http_action {:service service :request {:method "GET" :path "/x"}}})))))

(deftest identity-status-test
  (mt/with-temp [:model/HttpService {service :entity_id} {:name    "Identity"
                                                          :request {:url "https://api.example" :sign_identity true}}]
    (let [action {:name "signs" :type :http_action :http_action {:service service :request {:method "GET"}}}]
      (testing "an action that sends the identity needs setup while JWT SSO isn't on the plan"
        (is (=? {:status :needs-setup :reasons [#".*JWT SSO.*"]} (status-of action))))
      (mt/with-premium-features #{:data-apps :sso-jwt}
        (testing "and while the JWT SSO secret isn't set"
          (mt/with-temporary-setting-values [jwt-shared-secret nil]
            (is (=? {:status :needs-setup :reasons [#".*secret.*"]} (status-of action)))))
        (testing "it is ok once the secret is set"
          (mt/with-temporary-setting-values [jwt-shared-secret (apply str (repeat 64 "a"))]
            (is (= {:status :ok :reasons []} (status-of action)))))))))

(deftest statuses-read-once-test
  (testing "the statuses of many actions take as many statements as of one"
    (let [count-of (fn [n] (t2/with-call-count [calls]
                             (http-actions.resolve/statuses (vec (repeatedly n request-discount)))
                             (calls)))]
      (is (= (count-of 1) (count-of 6))))))
