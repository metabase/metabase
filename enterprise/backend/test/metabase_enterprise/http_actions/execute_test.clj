(ns metabase-enterprise.http-actions.execute-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.api :as http-actions.api]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.impl :as http-actions.impl]
   [metabase-enterprise.http-actions.test-util
    :refer [app-grant approved create! do-with-http-action! execute! import-unchecked! json-response request-discount
            thrown user-throttle with-upstream-budget]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.actions.core :as actions]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.data-apps.core :as data-apps]
   [metabase.global-system.mutable-component :as mc]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [metabase.util.throttle :as u.throttle]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io IOException)
   (java.net InetAddress ServerSocket)))

(set! *warn-on-reflection* true)

(defn- sent-body [requests]
  (json/decode (:body (last @requests))))

(defn- execute-path [action]
  (format "action/%d/execute" (:id action)))

(defmacro ^:private with-app-grant
  "Run `body` with every request granted as a data app's."
  [& body]
  `(mt/with-dynamic-fn-redefs [data-apps/http-action-grant (fn [_request# _action# _action-id#] app-grant)]
     ~@body))

(deftest no-grant-refused-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (doseq [[desc opts] [["no opts" nil]
                          ["a context only" {:context :action-execute}]
                          ["an unknown grant" {:http-grant :superuser}]
                          ["a data-app grant without an app" {:http-grant :data-app}]
                          ["a data-app grant for a dev preview" {:http-grant :data-app :data-app {:slug "crm"}}]]]
       (testing desc
         (is (=? {:status-code 403 :error-code "not-allowed"}
                 (thrown #(execute! :crowberto action {"deal_id" 5 "discount_pct" 10} opts))))
         (testing "under request/as-admin, as the public endpoints run"
           (is (=? {:status-code 403 :error-code "not-allowed"}
                   (thrown #(request/as-admin
                              (actions/execute-action! action {"deal_id" 5 "discount_pct" 10} opts))))))))
     (testing "a valid grant with no current user, as under request/as-admin on a public link"
       (is (=? {:status-code 403 :error-code "not-allowed"}
               (thrown #(request/as-admin
                          (actions/execute-action! action {"deal_id" 5 "discount_pct" 10} app-grant))))))
     (is (empty? @requests)))))

(deftest public-dashcard-refused-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                    :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id :action_id (:id action)}]
       (is (=? {:status-code 403 :error-code "not-allowed"}
               (thrown #(request/as-admin
                          (actions/execute-dashcard! dashboard-id dashcard-id {"deal_id" 5 "discount_pct" 10}
                                                     {:context :public-action-execute})))))
       (is (empty? @requests))))))

(deftest adhoc-refused-test
  (mt/with-premium-features #{:data-apps}
    (testing "an ad-hoc HTTP action is refused, even for an admin, as an invalid `action`"
      (is (=? {:message    #".*ad hoc.*"
               :error-code "invalid-parameters"
               :errors     {:action #".*ad hoc.*"}}
              (mt/user-http-request :crowberto :post 400 "action/execute"
                                    {:action (request-discount) :parameters {}}))))))

(def ^:private approved-result
  "The result of [[request-discount]] when the upstream answers with [[approved]]."
  {:request_id "req-1" :status "approved"})

(deftest execute-test
  (do-with-http-action!
   (assoc-in (request-discount) [:http_action :response :result :token] "string") approved
   (fn [action requests]
     (testing "the result holds only the declared fields, with secrets masked"
       (is (= {:request_id "req-1" :status "approved" :token "***"}
              (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))))
     (let [sent (last @requests)]
       (is (= "/api/v2/deals/5/discounts" (:uri sent)))
       (is (= "Bearer token-123" (get-in sent [:headers "authorization"])))
       (is (= {"discount"     10
               "priority"     "normal"
               "source"       "metabase"
               "requested_by" {"id" (mt/user->id :rasta) "email" "rasta@metabase.com"}}
              (json/decode (:body sent))))))))

(defn- hold-next-loopback-ports!
  "Server sockets that never answer, on 127.0.0.1 alone, at the `n` ports after the one the OS handed out last, as an
  IDE or another tool holds some there. macOS hands out ports in turn, and gives a server bound to every address one
  of these too."
  [n]
  (let [last-port (with-open [probe (ServerSocket. 0)] (.getLocalPort probe))
        loopback  (InetAddress/getByName "127.0.0.1")]
    (into []
          (keep #(try
                   (ServerSocket. (int %) 50 loopback)
                   (catch IOException _ nil)))
          (range (inc last-port) (min 65536 (+ last-port 1 n))))))

(deftest upstream-owns-its-port-test
  (testing "the upstream gets the request though other processes listen on 127.0.0.1 at the ports the OS hands out next"
    (let [held (hold-next-loopback-ports! 20)]
      (try
        (do-with-http-action!
         (request-discount) approved
         (fn [action requests]
           (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))
           (is (= 1 (count @requests)))))
        (finally
          (run! #(.close ^ServerSocket %) held))))))

(deftest identity-header-test
  (testing "an action that signs the user's identity sends it, signed for the rendered request"
    (do-with-http-action!
     (assoc-in (request-discount) [:http_action :request :sign_identity] true) approved
     (fn [action requests]
       (let [signed (atom nil)]
         (mt/with-dynamic-fn-redefs [http-request/sign-identity (fn [identity-request]
                                                                  (reset! signed identity-request)
                                                                  "signed-token")]
           (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))))
         (let [sent (last @requests)]
           (is (= "signed-token" (get-in sent [:headers "x-metabase-identity"])))
           (is (mr/validate ::http-request.schema/identity-request @signed))
           (is (=? {:user       {:id (mt/user->id :rasta) :email "rasta@metabase.com" :first_name "Rasta"}
                    :method     :post
                    :url        #".*/api/v2/deals/5/discounts"
                    :app        "crm"
                    :action     (:entity_id action)
                    :request-id (get-in sent [:headers "x-idempotency-key"])}
                   @signed))
           (testing "with the names of the user's groups"
             (is (some #{"All Users"} (get-in @signed [:user :groups]))))))))))

(deftest param-validation-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (let [call! #(thrown (fn [] (execute! :rasta action % app-grant)))]
       (testing "a value over its max"
         (is (=? {:status-code 400 :error-code "invalid-parameters" :errors {"discount_pct" string?}}
                 (call! {"deal_id" 5 "discount_pct" 60}))))
       (testing "a value of the wrong type"
         (is (=? {:errors {"deal_id" string? "reason" string? "priority" string?}}
                 (call! {"deal_id" "5" "discount_pct" 10 "reason" 7 "priority" "urgent"}))))
       (testing "a missing required value"
         (is (=? {:errors {"deal_id" string?}}
                 (call! {"discount_pct" 10}))))
       (testing "an unknown key"
         (is (=? {:error-code "invalid-parameters" :errors {"coupon" string?}}
                 (call! {"deal_id" 5 "discount_pct" 10 "coupon" "X"}))))
       (testing "a hidden parameter the caller sends"
         (is (=? {:error-code "invalid-parameters" :errors {"source" string?}}
                 (call! {"deal_id" 5 "discount_pct" 10 "source" "evil"}))))
       (testing "a hidden parameter the caller sends as null"
         (is (=? {:error-code "invalid-parameters" :errors {"source" string?}}
                 (call! {"deal_id" 5 "discount_pct" 10 "source" nil}))))
       (is (empty? @requests) "nothing invalid is sent")
       (testing "a default is applied, also in place of a null"
         (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10 "priority" nil} app-grant)))
         (is (=? {"priority" "normal" "source" "metabase"} (sent-body requests))))
       (testing "a value the caller sends replaces the default"
         (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10 "priority" "high"} app-grant)))
         (is (=? {"priority" "high"} (sent-body requests))))))))

(deftest misconfigured-hidden-parameter-test
  (testing "a hidden parameter the action sets up wrong is not configured, since the caller can't send it"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (doseq [[desc hidden admin-message]
               [["a default that breaks its own limits"
                 {:slug "source" :type "string" :hidden true :default "metabase" :max_length 3}
                 #".*http_action\.parameters\[4\]\.default.*"]
                ;; the definition check finds both, as it would have refused to save them
                ["a required one without a default"
                 {:slug "source" :type "string" :hidden true :required true}
                 #".*http_action\.parameters\[4\].*"]]]
         (testing desc
           (let [action (assoc-in action [:http_action :parameters 4] hidden)]
             (testing "a viewer gets a message that names nothing"
               (let [error (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))]
                 (is (=? {:status-code 400 :error-code "not-configured"} error))
                 (is (not (str/includes? (:message error) "source")))))
             (testing "an admin gets the parameter"
               (is (=? {:status-code 400 :error-code "not-configured" :message admin-message}
                       (thrown #(execute! :crowberto action {"deal_id" 5 "discount_pct" 10} app-grant))))))))
       (is (empty? @requests))))))

(deftest typed-values-test
  (let [action (-> (request-discount)
                   (assoc-in [:http_action :parameters]
                             [{:slug "deal_id" :type "integer" :required true}
                              {:slug "flag" :type "boolean"}
                              {:slug "day" :type "date"}
                              {:slug "at" :type "datetime"}
                              {:slug "n" :type "number" :min 1}])
                   (assoc-in [:http_action :request :body :content]
                             {:flag "{{params.flag}}" :day "{{params.day}}" :at "{{params.at}}" :n "{{params.n}}"}))]
    (do-with-http-action!
     action approved
     (fn [action requests]
       (is (= approved-result
              (execute! :rasta action {"deal_id" 5 "flag" false "day" "2026-12-02" "at" "2026-12-02T10:15:00Z" "n" 1.5}
                        app-grant)))
       (is (= {"flag" false "day" "2026-12-02" "at" "2026-12-02T10:15:00Z" "n" 1.5} (sent-body requests)))
       (is (=? {:error-code "invalid-parameters"
                :errors     {"flag" string? "day" string? "at" string? "n" string?}}
               (thrown #(execute! :rasta action {"deal_id" 5 "flag" "yes" "day" "12/02/2026" "at" "noon" "n" 0}
                                  app-grant))))))))

(deftest string-default-cap-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (testing "a string without max_length takes at most 65536 characters"
       (is (=? {:status-code 400 :error-code "invalid-parameters" :errors {"reason" string?}}
               (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10 "reason" (str/join (repeat 70000 "x"))}
                                  app-grant))))
       (is (empty? @requests))
       (is (= approved-result
              (execute! :rasta action {"deal_id" 5 "discount_pct" 10 "reason" (str/join (repeat 65536 "x"))}
                        app-grant)))
       (is (= 65536 (count (get (sent-body requests) "reason"))))))))

(deftest empty-path-parameter-test
  (testing "an empty string, an empty list or a list of an empty string for a parameter in the URL's path is refused,
            as it would make an empty segment"
    (let [action (-> (request-discount)
                     (assoc-in [:http_action :parameters] [{:slug "note" :type "string" :required true}
                                                           {:slug "tags" :type "list" :items {:type "string"}}])
                     (assoc-in [:http_action :request :url] "{{env.crm_base_url}}/notes/{{params.note}}/{{params.tags}}/x")
                     (assoc-in [:http_action :request :body :content] {:note "{{params.note}}"}))]
      (do-with-http-action!
       action approved
       (fn [action requests]
         (doseq [[slug value] [["note" ""] ["tags" []] ["tags" [""]]]]
           (testing (pr-str slug value)
             (is (=? {:status-code 400
                      :error-code  "invalid-parameters"
                      :errors      {slug "This value can't be empty, as it goes in the URL's path."}}
                     (thrown #(execute! :rasta action (assoc {"note" "n" "tags" ["t"]} slug value) app-grant))))))
         (is (empty? @requests)))))))

(def ^:private list-action
  "An action with a list of integers and a list of strings, each sent as a whole value."
  (-> (request-discount)
      (assoc-in [:http_action :parameters]
                [{:slug "ids" :type "list" :items {:type "integer"} :required true}
                 {:slug "tags" :type "list" :items {:type "string"}}])
      (assoc-in [:http_action :request :url] "{{env.crm_base_url}}/api/v2/search")
      (assoc-in [:http_action :request :query] {:tag "{{params.tags}}"})
      (assoc-in [:http_action :request :body :content] {:ids "{{params.ids}}"})))

(deftest list-values-test
  (do-with-http-action!
   list-action approved
   (fn [action requests]
     (let [call! #(thrown (fn [] (execute! :rasta action % app-grant)))]
       (testing "a list reaches the request, in a JSON body as an array"
         (is (= approved-result (execute! :rasta action {"ids" [1 2] "tags" ["a" "b"]} app-grant)))
         (is (= {"ids" [1 2]} (sent-body requests))))
       (testing "an empty list is a value, sent as an empty array"
         (is (= approved-result (execute! :rasta action {"ids" []} app-grant)))
         (is (= {"ids" []} (sent-body requests))))
       (testing "a null item is refused, naming the item"
         (is (=? {:status-code 400 :error-code "invalid-parameters"
                  :errors      {"ids" "Item 2: This value must be an integer."}}
                 (call! {"ids" [1 nil]}))))
       (testing "a list over the cap of 100 without max_items"
         (is (=? {:errors {"ids" "This list can hold at most 100 items."}}
                 (call! {"ids" (vec (range 101))}))))
       (testing "a value that isn't a list"
         (is (=? {:errors {"ids" "This value must be a list."}}
                 (call! {"ids" 1}))))))))

(deftest list-min-items-test
  (do-with-http-action!
   (assoc-in list-action [:http_action :parameters 0 :min_items] 2) approved
   (fn [action requests]
     (is (=? {:errors {"ids" "This list must hold at least 2 items."}}
             (thrown #(execute! :rasta action {"ids" [1]} app-grant))))
     (is (empty? @requests)))))

(deftest hidden-list-test
  (do-with-http-action!
   (-> list-action
       (assoc-in [:http_action :parameters 1] {:slug "tags" :type "list" :items {:type "integer"}
                                               :hidden true :default [3 4]})
       (assoc-in [:http_action :request :body :content :tags] "{{params.tags}}"))
   approved
   (fn [action requests]
     (is (= approved-result (execute! :rasta action {"ids" [1]} app-grant)))
     (is (= {"ids" [1] "tags" [3 4]} (sent-body requests)))
     (is (=? {:error-code "invalid-parameters" :errors {"tags" string?}}
             (thrown #(execute! :rasta action {"ids" [1] "tags" [5]} app-grant)))))))

(deftest ^:parallel request-id-test
  (let [client (str (random-uuid))]
    (testing "one user and one client UUID give one id, a name-based UUID"
      (is (= (http-actions.impl/request-id 1 client) (http-actions.impl/request-id 1 client)))
      (is (= 3 (.version ^java.util.UUID (parse-uuid (http-actions.impl/request-id 1 client))))))
    (testing "another user gets another id"
      (is (not= (http-actions.impl/request-id 1 client) (http-actions.impl/request-id 2 client))))
    (testing "a header that isn't a canonical UUID, or none, gives a fresh id"
      (doseq [header ["not-a-uuid" "" nil "1-2-3-4-5" (str client "0")]]
        (is (not= (http-actions.impl/request-id 1 header) (http-actions.impl/request-id 1 header)))))
    (testing "the id isn't the client's UUID itself"
      (is (not= client (http-actions.impl/request-id 1 client))))))

(deftest double-submit-same-key-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (with-app-grant
       (let [client  (str (random-uuid))
             submit! #(future
                        (mt/user-http-request :rasta :post 200 (execute-path action)
                                              {:request-options {:headers {"x-metabase-request-id" client}}}
                                              {:parameters {"deal_id" 5 "discount_pct" 10}}))
             results (mapv deref [(submit!) (submit!)])]
         (is (= [{:request_id "req-1" :status "approved"} {:request_id "req-1" :status "approved"}] results))
         (let [keys-sent (map #(get-in % [:headers "x-idempotency-key"]) @requests)]
           (is (= 2 (count keys-sent)))
           (is (apply = (http-actions.impl/request-id (mt/user->id :rasta) client) keys-sent)))
         (testing "a call without the header gets a key of its own"
           (mt/user-http-request :rasta :post 200 (execute-path action) {:parameters {"deal_id" 5 "discount_pct" 10}})
           (is (not= (get-in (first @requests) [:headers "x-idempotency-key"])
                     (get-in (last @requests) [:headers "x-idempotency-key"])))))))))

(deftest endpoint-response-contract-test
  (let [answer (atom approved)]
    (do-with-http-action!
     (request-discount) #(@answer %)
     (fn [action _requests]
       (with-app-grant
         (let [call! (fn [status params]
                       (mt/user-http-request :rasta :post status (execute-path action) {:parameters params}))]
           (testing "success is a 200 with the declared result fields alone"
             (is (= {:request_id "req-1" :status "approved"} (call! 200 {"deal_id" 5 "discount_pct" 10}))))
           (testing "invalid parameters carry a message and the errors by slug"
             (is (=? {:message    string?
                      :error-code "invalid-parameters"
                      :errors     {:discount_pct string?}}
                     (call! 400 {"deal_id" 5 "discount_pct" 60}))))
           (testing "an upstream refusal carries its message and status"
             (reset! answer (constantly (json-response 422 {:error {:message "Discount too large"}})))
             (is (= {:message "Discount too large" :error-code "upstream-rejected" :upstream-status 422}
                    (call! 400 {"deal_id" 5 "discount_pct" 10}))))
           (testing "an upstream failure is a 502"
             (reset! answer (constantly (json-response 503 {})))
             (is (=? {:error-code "upstream-unavailable" :upstream-status 503}
                     (call! 502 {"deal_id" 5 "discount_pct" 10}))))))))))

(deftest endpoint-nested-value-refused-test
  (testing "the endpoints refuse a value that is an object, or a list holding a list or an object, by its slug, and
           send nothing"
    (do-with-http-action!
     (-> list-action
         (update-in [:http_action :parameters] conj {:slug "reason" :type "string"})
         (assoc-in [:http_action :request :body :content :reason] "{{params.reason}}"))
     approved
     (fn [action requests]
       (with-app-grant
         (doseq [[desc params errors] [["a list item that is a list" {"ids" [1] "tags" ["a" ["b"]]}
                                        {:tags "Item 2: This value must be a string."}]
                                       ["a list item that is an object" {"ids" [1] "tags" ["a" {"b" 1}]}
                                        {:tags "Item 2: This value must be a string."}]
                                       ["a scalar that is an object" {"ids" [1] "reason" {"k" 1}}
                                        {:reason "This value must be a string."}]]]
           (testing desc
             (doseq [[endpoint user path body] [["POST /api/action/:id/execute" :rasta (execute-path action)
                                                 {:parameters params}]
                                                ["POST /api/action/test" :crowberto "action/test"
                                                 {:action_id (:id action) :parameters params}]]]
               (testing endpoint
                 (let [response (mt/user-http-request user :post 400 path body)]
                   (is (= "invalid-parameters" (:error-code response)))
                   (is (= errors (:errors response)))))))))
       (is (empty? @requests))))))

(deftest ring-shaped-result-test
  (testing "result fields named like a Ring response are the 200's body, not the response"
    (let [action (assoc-in (request-discount) [:http_action :response :result]
                           {:status "integer" :body "string" :headers "json"})
          echoed {:status  302
                  :body    "pwned"
                  :headers {"Set-Cookie" "session=attacker" "Location" "https://evil.example.com"}}]
      (do-with-http-action!
       action (constantly (json-response 201 echoed))
       (fn [action _requests]
         (with-app-grant
           (let [{:keys [status headers body]} (mt/user-http-request-full-response
                                                :rasta :post 200 (execute-path action)
                                                {:parameters {"deal_id" 5 "discount_pct" 10}})]
             (is (= 200 status))
             (is (= {:status  302
                     :body    "pwned"
                     :headers {:Set-Cookie "session=attacker" :Location "https://evil.example.com"}}
                    body))
             (testing "and none of the upstream's headers are Metabase's, whose own cookies remain"
               (is (not-any? #{"location"} (map u/lower-case-en (keys headers))))
               (is (not-any? #(re-find #"attacker|evil\.example\.com" (str %)) (vals headers)))))))))))

(deftest endpoint-grant-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (testing "without a grant, the endpoint refuses even an admin"
       (is (=? {:error-code "not-allowed"}
               (mt/user-http-request :crowberto :post 403 (execute-path action) {:parameters {"deal_id" 5}}))))
     (testing "the grant is asked before any read check: a viewer who can't read the action runs it under one"
       (with-app-grant
         (is (= {:request_id "req-1" :status "approved"}
                (mt/user-http-request :rasta :post 200 (execute-path action)
                                      {:parameters {"deal_id" 5 "discount_pct" 10}})))))
     (testing "by entity id too"
       (with-app-grant
         (mt/user-http-request :rasta :post 200 (format "action/%s/execute" (:entity_id action))
                               {:parameters {"deal_id" 5 "discount_pct" 10}})))
     (is (= 2 (count @requests))))))

(deftest audit-row-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action _requests]
     (testing "one row, with the action and the execute context, and no values"
       (let [since (mt/latest-query-execution-id)]
         (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))
         (is (=? [{:action_id    (:id action)
                   :context      :action-execute
                   :executor_id  (mt/user->id :rasta)
                   :database_id  nil
                   :native       false
                   :parameters   nil
                   :error        nil}]
                 (mt/action-executions since)))))
     (testing "a failed call is recorded with its error"
       (let [since (mt/latest-query-execution-id)]
         (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
           (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))
         (is (=? [{:action_id (:id action) :error #".*127\.0\.0\.1.*"}]
                 (mt/action-executions since)))))
     (testing "the values are recorded once PII retention is on"
       (mt/with-premium-features #{:data-apps :audit-app}
         (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
           (let [since (mt/latest-query-execution-id)]
             (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))
             (is (= [{"deal_id" 5 "discount_pct" 10}]
                    (json/decode (:parameters (first (mt/action-executions since))))))))))
     (testing "each action gets its own hash, and a Query row that names it"
       (let [other (actions/select-action :id (:id (create! (request-discount))))
             since (mt/latest-query-execution-id)]
         (doseq [a [action other]]
           (execute! :rasta a {"deal_id" 5 "discount_pct" 10} app-grant))
         (let [hashes (map :hash (mt/action-executions since))]
           (is (= 2 (count (distinct (map seq hashes)))))
           (is (= [(:id action) (:id other)]
                  (for [hash hashes]
                    (:action-id (t2/select-one-fn :query :model/Query :query_hash hash)))))))))))

(defn- other-action
  "Another HTTP action, saved, that calls the same server: within [[do-with-http-action!]], which deletes it."
  []
  (actions/select-action :id (:id (mt/user-http-request :crowberto :post 200 "action" (request-discount)))))

(defn- call!
  "Run `action` through the execute endpoint as `user` under an app's grant, expecting `status`, and return the
  response, with `params` or valid ones."
  ([user status action]
   (call! user status action {"deal_id" 5 "discount_pct" 10}))
  ([user status action params]
   (with-app-grant
     (mt/user-http-request-full-response user :post status (execute-path action) {:parameters params}))))

(deftest throttle-tiers-test
  (doseq [[tier handle threshold refused message]
          [["per call: every call counts, one with invalid parameters too"
            (http-actions.api/http-action-throttle-handle) 3 :other
            "You made more than 120 calls of HTTP actions in a minute."]
           ["upstream budget: only a call that reaches the upstream counts"
            (http-actions.impl/upstream-budget-handle) 2 :action
            "You made more than 60 calls in a minute that reach the services HTTP actions call."]]]
    (testing tier
      (do-with-http-action!
       (request-discount) approved
       (fn [action requests]
         (mc/with-bindings* {handle (user-throttle threshold)}
           (fn []
             (let [other (other-action)]
               (testing "across HTTP actions"
                 (call! :rasta 400 action {"deal_id" "five"})
                 (call! :rasta 200 action)
                 (call! :rasta 200 other))
               (testing (str "the next, on " (name refused) ", is a 429 with Retry-After, which sends nothing and "
                             "records nothing")
                 (let [since                  (mt/latest-query-execution-id)
                       {:keys [body headers]} (call! :rasta 429 ({:action action :other other} refused))]
                   (is (=? {:error-code "too-many-requests" :message string?} body))
                   (is (not (contains? body :upstream-status)))
                   (is (re-matches #"\d+" (get headers "Retry-After")))
                   (testing "its message names the limit, and says to wait as long as Retry-After does"
                     (is (= (str message " Try again in " (get headers "Retry-After") " seconds.")
                            (:message body))))
                   (is (empty? (mt/action-executions since)))))
               (is (= 2 (count @requests)))
               (testing "per user: another user isn't refused"
                 (call! :lucky 200 action))))))))))

(deftest upstream-budget-retry-after-at-least-one-test
  (testing "in the last half second of its wait, the upstream budget's 429 still says to wait at least 1 s"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (with-redefs [actions.http/upstream-budget (user-throttle 1)]
         (let [start (u.throttle/now-ms)]
           (with-redefs [throttle/now-ms (constantly start)]
             (call! :rasta 200 action))
           ;; 0.3 s before the first wait, throttle.core's 15 s, ends
           (with-redefs [throttle/now-ms (constantly (+ start 14700))]
             (let [{:keys [body headers]} (call! :rasta 429 action)]
               (is (<= 1 (parse-long (get headers "Retry-After"))))
               (is (not (re-find #" 0 seconds" (:message body))))))
           (is (= 1 (count @requests)))))))))

(deftest per-call-tier-retry-after-at-least-one-test
  (testing "in the last half second of its wait, the per-call tier's 429 still says to wait at least 1 s"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (with-redefs [actions-rest.api/http-action-throttle (user-throttle 1)]
         (let [start (u.throttle/now-ms)]
           (with-redefs [throttle/now-ms (constantly start)]
             (call! :rasta 200 action))
           ;; 0.3 s before the first wait, throttle.core's 15 s, ends
           (with-redefs [throttle/now-ms (constantly (+ start 14700))]
             (let [{:keys [body headers]} (call! :rasta 429 action)]
               (is (<= 1 (parse-long (get headers "Retry-After"))))
               (is (not (re-find #" 0 seconds" (:message body))))))
           (is (= 1 (count @requests)))))))))

(deftest secret-origin-refusal-uncharged-test
  (testing "a call refused because a secret isn't bound to its origin spends no upstream budget"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (with-upstream-budget 1
         (let [bound (t2/select-one-fn :allowed_hosts :model/HttpRequestSecret :name "crm_api_token")]
           (t2/update! :model/HttpRequestSecret {:name "crm_api_token"}
                       {:value "token-123" :allowed_hosts ["https://other.example.com"]})
           (is (=? {:error-code "not-configured"} (:body (call! :rasta 400 action))))
           (t2/update! :model/HttpRequestSecret {:name "crm_api_token"} {:value "token-123" :allowed_hosts bound})
           (call! :rasta 200 action)
           (is (= 1 (count @requests)))))))))

(deftest admin-test-unthrottled-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (with-upstream-budget 1
       (mc/with-bindings* {(http-actions.api/http-action-throttle-handle) (user-throttle 1)}
         (fn []
           (dotimes [_ 3]
             (is (= approved-result
                    (:result (mt/user-http-request :crowberto :post 200 "ee/http-action/test"
                                                   {:action_id (:id action) :parameters {:deal_id 5 :discount_pct 10}})))))
           (is (= 3 (count @requests)))))))))

(deftest tier-limits-test
  (testing "per call: 120 calls a minute per user"
    (let [tier (http-actions.api/new-http-action-throttle)]
      (dotimes [_ 120]
        (u.throttle/check-per-key tier 1))
      (is (thrown-with-msg? ExceptionInfo #"Too many attempts" (u.throttle/check-per-key tier 1)))
      (u.throttle/check-per-key tier 2)))
  (testing "upstream budget: 60 calls a minute per user"
    (mc/with-bindings* {(http-actions.impl/upstream-budget-handle) (http-actions.impl/new-upstream-budget)}
      (fn []
        (mt/with-test-user :rasta
          (dotimes [_ 60]
            (http-actions.impl/charge-upstream-budget! app-grant))
          (is (=? {:status-code 429 :error-code "too-many-requests" :retry-after pos-int?
                   :metabase.actions.audit/unrecorded? true}
                  (thrown #(http-actions.impl/charge-upstream-budget! app-grant))))
          (testing "never under the admin test"
            (http-actions.impl/charge-upstream-budget! {:http-grant :admin-test})))
        (mt/with-test-user :lucky
          (http-actions.impl/charge-upstream-budget! app-grant))))))

(deftest snowplow-on-budget-refusal-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action _requests]
     (with-upstream-budget 1
       (snowplow-test/with-fake-snowplow-collector
         (call! :rasta 200 action)
         (snowplow-test/pop-event-data-and-user-id!)
         (call! :rasta 429 action)
         (is (=? [{"event" "action_executed" "source" "data_app" "action_id" (:id action)}]
                 (filter #(= "action_executed" (get % "event"))
                         (map :data (snowplow-test/pop-event-data-and-user-id!))))))))))

(defn- retrying
  "An upstream that answers `status`, with `Retry-After: retry-after` unless it is nil."
  [status retry-after]
  (constantly (cond-> (json-response status {:error {:message "Slow down"}})
                retry-after (assoc-in [:headers "Retry-After"] retry-after))))

(defn- later
  "`now-nanos` moved `seconds` ahead."
  [now-nanos seconds]
  #(+ (now-nanos) (* seconds 1000000000)))

(defmacro ^:private with-clock-moved
  "Run `body` with the clock of the upstream holds, which the result cache shares, `seconds` ahead."
  {:style/indent 1}
  [seconds & body]
  `(with-redefs [http-cache/now-nanos (later http-cache/now-nanos ~seconds)]
     ~@body))

(deftest upstream-429-hold-test
  (let [answer (atom (retrying 429 "5"))]
    (do-with-http-action!
     (request-discount) #(@answer %)
     (fn [action requests]
       (testing "an upstream 429 is a 429 that says to slow down, with the upstream's Retry-After, and its row"
         (let [since                  (mt/latest-query-execution-id)
               {:keys [body headers]} (call! :rasta 429 action)]
           (is (= {:message "Slow down" :error-code "too-many-requests" :upstream-status 429} body))
           (is (= "5" (get headers "Retry-After")))
           (is (=? [{:action_id (:id action) :error "Slow down"}] (mt/action-executions since)))))
       (reset! answer approved)
       (testing "it holds the action, a write too, for every user: a 429 that sends nothing and records nothing"
         (let [since                  (mt/latest-query-execution-id)
               {:keys [body headers]} (call! :lucky 429 action)]
           (is (=? {:error-code "too-many-requests" :message string?} body))
           (is (not (contains? body :upstream-status)))
           (is (<= 1 (parse-long (get headers "Retry-After")) 5))
           (is (empty? (mt/action-executions since)))
           (is (= 1 (count @requests)))))
       (testing "another action isn't held"
         (call! :rasta 200 (other-action)))
       (testing "once the hold's clock has moved 5 s, the next call reaches the upstream"
         (with-clock-moved 5
           (call! :lucky 200 action))
         (is (= 3 (count @requests))))))))

(deftest upstream-503-hold-test
  (let [answer (atom (retrying 503 "2"))]
    (do-with-http-action!
     (request-discount) #(@answer %)
     (fn [action requests]
       (testing "a 503 with Retry-After stays a 502, with the header"
         (let [{:keys [body headers]} (call! :rasta 502 action)]
           (is (=? {:error-code "upstream-unavailable" :upstream-status 503} body))
           (is (= "2" (get headers "Retry-After")))))
       (testing "and holds the action"
         (is (<= 1 (parse-long (get (:headers (call! :rasta 429 action)) "Retry-After")) 2))
         (is (= 1 (count @requests))))
       (testing "a 503 without Retry-After holds nothing"
         (reset! answer (retrying 503 nil))
         (with-clock-moved 2
           (is (nil? (get (:headers (call! :rasta 502 action)) "Retry-After")))
           (call! :rasta 502 action))
         (is (= 3 (count @requests))))))))

(deftest upstream-hold-cap-test
  (doseq [[desc retry-after held] [["delta-seconds a day ahead" "86400" 300]
                                   ["no Retry-After" nil 30]]]
    (testing (str desc ": a hold of " held " s")
      (do-with-http-action!
       (request-discount) (retrying 429 retry-after)
       (fn [action requests]
         (let [run! #(thrown (fn [] (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))]
           (is (=? {:status-code 429 :upstream-status 429 :retry-after held} (run!)))
           (with-clock-moved (dec held)
             (is (=? {:status-code 429 :retry-after 1} (run!))))
           (is (= 1 (count @requests)))
           (with-clock-moved held
             (is (=? {:status-code 429 :upstream-status 429} (run!))))
           (is (= 2 (count @requests)))))))))

(deftest admin-test-ignores-hold-test
  (do-with-http-action!
   (request-discount) (retrying 429 "5")
   (fn [action requests]
     (let [test-run! #(mt/user-http-request :crowberto :post 200 "ee/http-action/test"
                                            {:action_id (:id action) :parameters {:deal_id 5 :discount_pct 10}})]
       (testing "the admin test's own 429 starts no hold"
         (is (=? {:error {:error-code "too-many-requests"}} (test-run!)))
         (is (=? {:error-code "too-many-requests" :upstream-status 429} (:body (call! :rasta 429 action))))
         (is (= 2 (count @requests))))
       (testing "during a hold, the admin test reaches the upstream"
         (is (not (contains? (:body (call! :rasta 429 action)) :upstream-status)))
         (is (= 2 (count @requests)))
         (test-run!)
         (is (= 3 (count @requests))))))))

(deftest not-configured-test
  (do-with-http-action!
   (request-discount) approved {:secret-name "other_token"}
   (fn [action requests]
     (testing "an unset secret: a viewer gets a message that names nothing"
       (let [error (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))]
         (is (=? {:status-code 400 :error-code "not-configured"} error))
         (is (not (str/includes? (:message error) "crm_api_token")))))
     (testing "an admin gets what is missing"
       (is (=? {:status-code 400 :error-code "not-configured" :message #".*crm_api_token.*"}
               (thrown #(execute! :crowberto action {"deal_id" 5 "discount_pct" 10} app-grant)))))
     (testing "the error keeps the original as its cause, for the server log"
       (let [e (try
                 (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)
                 nil
                 (catch ExceptionInfo e e))]
         (is (=? #".*crm_api_token.*" (some-> e ex-cause ex-message)))))
     (testing "and the response holds only the generic message and the code"
       (with-app-grant
         (is (= {:message "This action isn't set up on this instance." :error-code "not-configured"}
                (mt/user-http-request :rasta :post 400 (execute-path action)
                                      {:parameters {"deal_id" 5 "discount_pct" 10}})))))
     (is (empty? @requests)))))

(deftest host-not-allowed-test
  (do-with-http-action!
   (request-discount) approved
   (fn [action requests]
     (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
       (testing "a host the network policy refuses: a viewer gets a message that names nothing"
         (let [error (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))]
           (is (=? {:status-code 400 :error-code "host-not-allowed"} error))
           (is (not (str/includes? (:message error) "127.0.0.1")))))
       (testing "an admin gets the host"
         (is (=? {:status-code 400 :error-code "host-not-allowed" :message #".*127\.0\.0\.1.*"}
                 (thrown #(execute! :crowberto action {"deal_id" 5 "discount_pct" 10} app-grant))))))
     (is (empty? @requests)))))

(deftest unchecked-import-not-configured-test
  (testing "an HTTP action that an import without the data apps feature stored unchecked is not configured"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (let [imported (import-unchecked!)]
         (is (=? {:status-code 400 :error-code "not-configured" :message #".*http_action\.request\.url.*"}
                 (thrown #(execute! :crowberto (actions/select-action :id (:id imported))
                                    {"deal_id" 5 "discount_pct" 10 "host" "127.0.0.1"} app-grant))))
         (is (empty? @requests))
         (testing "while a valid one still runs"
           (is (= {:request_id "req-1" :status "approved"}
                  (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))))))))

(deftest unchecked-import-status-test
  (testing "an HTTP action that an import without the data apps feature stored unchecked reads broken once the feature is on"
    (do-with-http-action!
     (request-discount) approved
     (fn [action _requests]
       (let [imported (import-unchecked!)
             broken   {:status "broken" :reasons [#".*http_action\.request\.url.*"]}
             listed   (u/index-by :id (mt/user-http-request :crowberto :get 200 "action" :type "http_action"))]
         (testing "in the list"
           (is (=? {:status broken} (listed (:id imported))))
           (is (=? {:status {:status "ok" :reasons []}} (listed (:id action)))))
         (testing "and in a single read"
           (is (=? {:status broken}
                   (mt/user-http-request :crowberto :get 200 (str "action/" (:id imported)))))
           (is (=? {:status {:status "ok" :reasons []}}
                   (mt/user-http-request :crowberto :get 200 (str "action/" (:id action)))))))))))
