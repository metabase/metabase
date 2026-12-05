(ns metabase-enterprise.http-actions.definition-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.definition :as http-actions.definition]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util
    :refer [file-bug-report github-config request-discount template-action thrown]]
   [metabase.test :as mt])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- errors-of! [action]
  (:errors (thrown #(http-actions.resolve/validate! action))))

(deftest validation-matrix-test
  (let [valid   (request-discount)
        request (fn [f & args] (apply update-in valid [:http_action :request] f args))]
    (testing "the fixture and the file bug report are valid"
      (is (nil? (http-actions.resolve/validate! valid)))
      (is (nil? (http-actions.resolve/validate! file-bug-report))))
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

(deftest stored-template-action-is-checked-at-run-time-test
  (testing "a stored template action that its schema refuses isn't configured, as an invalid http_action isn't"
    (let [action (-> (template-action "github/create_issue" {:config github-config :bogus 1})
                     (update :type keyword))]
      (is (=? {:status-code 400 :error-code "not-configured" :message #".*bogus.*"}
              (thrown #(http-actions.resolve/resolve-definition action)))))))

(deftest unexpected-resolve-error-propagates-test
  (testing "an error that isn't a refusal of the definition doesn't make the action valid: it propagates"
    (mt/with-dynamic-fn-redefs [http-actions.definition/own-problems (fn [_ _] (throw (ex-info "a defect" {})))]
      (let [action (update (request-discount) :type keyword)]
        (doseq [f [http-actions.resolve/validate! http-actions.resolve/check-draft]]
          (is (thrown-with-msg? ExceptionInfo #"a defect" (f action))))))))
