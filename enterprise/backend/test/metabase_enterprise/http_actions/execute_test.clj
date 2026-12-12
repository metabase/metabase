(ns metabase-enterprise.http-actions.execute-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.execute :as http-actions.execute]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu
    :refer [app-grant approved call! crm-service-eid do-with-http-action! do-with-stopped-clock! execute!
            import-unchecked! json-response move-clock! request-discount saved! thrown with-app-grant with-limits]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.permissions.core :as perms]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.users.core :as users]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- execute-path [action]
  (format "action/%d/execute" (:id action)))

(deftest grant-required-test
  (testing "a run without the grant its caller checks, as an in-process caller might pass, is refused and sends nothing"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (let [params      {"deal_id" 5 "discount_pct" 10}
             not-allowed {:status-code 403 :error-code "not-allowed"}]
         (doseq [[desc run grant bad-grants]
                 [["execute-action!" #(actions/execute-action! action params %) app-grant
                   [nil {:context :action-execute} {:http-grant :superuser} {:http-grant :data-app}
                    {:http-grant :data-app :data-app {:slug "crm"}}]]
                  ["test-http-action!" #(http-actions.execute/test-http-action! action params %)
                   {:http-grant :admin-test}
                   [nil {} {:http-grant :data-app} {:http-grant :superuser}]]]
                 :let [sent (count @requests)]]
           (testing desc
             (doseq [opts bad-grants]
               (testing (pr-str opts)
                 (is (=? not-allowed (thrown #(mt/with-test-user :crowberto (run opts)))))
                 (testing "under request/as-admin, as the public endpoints run"
                   (is (=? not-allowed (thrown #(request/as-admin (run opts))))))))
             (testing "the grant with no current user, as under request/as-admin on a public link"
               (is (=? not-allowed (thrown #(request/as-admin (run grant))))))
             (is (= sent (count @requests)))
             (testing "the grant, for its caller's user"
               (is (some? (mt/with-test-user :crowberto (run grant))))
               (is (= (inc sent) (count @requests)))))))))))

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

(deftest identity-header-test
  (testing "an action of a service that signs the user's identity sends it, signed for the rendered request"
    (mt/with-temp [:model/Tenant {tenant-id :id} {:name "Acme" :slug "acme"}]
      (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:tenant_id tenant-id}
        (do-with-http-action!
         (request-discount) approved
         (fn [action requests]
           (let [signed               (atom nil)
                 {:keys [id request]} (t2/select-one [:model/HttpService :id :request] :entity_id crm-service-eid)]
             (mt/with-temp-vals-in-db :model/HttpService id {:request (assoc request :sign_identity true)}
               (mt/with-dynamic-fn-redefs [http-request/sign-identity (fn [identity-request]
                                                                        (reset! signed identity-request)
                                                                        {:token "signed-token" :claims {}})]
                 (is (= approved-result (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))))
             (let [sent (last @requests)]
               (is (= "signed-token" (get-in sent [:headers "x-metabase-identity"])))
               (is (mr/validate ::http-request.schema/identity-request @signed))
               (is (=? {:user       {:id         (mt/user->id :rasta)
                                     :email      "rasta@metabase.com"
                                     :first_name "Rasta"
                                     :tenant_id  tenant-id}
                        :method     :post
                        :url        #".*/api/v2/deals/5/discounts"
                        :app        "crm"
                        :action     (:entity_id action)
                        :request-id (get-in sent [:headers "x-idempotency-key"])}
                       @signed))
               (testing "with the names of the user's groups"
                 (is (some #{"All Users"} (get-in @signed [:user :groups]))))))))))))

(def ^:private list-action
  "An action with a list of integers and a list of strings, and a hidden list of integers, each sent as a whole value."
  (-> (request-discount)
      (assoc-in [:http_action :parameters]
                [{:slug "ids" :type "list" :items {:type "integer"} :required true}
                 {:slug "tags" :type "list" :items {:type "string"}}
                 {:slug "fixed" :type "list" :items {:type "integer"} :hidden true :default [3 4]}])
      (assoc-in [:http_action :request :path] "/api/v2/search")
      (assoc-in [:http_action :request :query] {:tag "{{params.tags}}"})
      (assoc-in [:http_action :request :body :content] {:ids "{{params.ids}}" :fixed "{{params.fixed}}"})))

(deftest list-values-test
  (do-with-http-action!
   list-action approved
   (fn [action requests]
     (let [sent-body #(json/decode (:body (last @requests)))]
       (testing "a list reaches the request, in a JSON body as an array, and a hidden one as its default"
         (is (= approved-result (execute! :rasta action {"ids" [1 2] "tags" ["a" "b"]} app-grant)))
         (is (= {"ids" [1 2] "fixed" [3 4]} (sent-body))))
       (testing "an empty list is a value, sent as an empty array"
         (is (= approved-result (execute! :rasta action {"ids" []} app-grant)))
         (is (= {"ids" [] "fixed" [3 4]} (sent-body))))))))

(deftest groups-read-only-when-sent-test
  (testing "a call reads the user's groups only when its request names `{{user.groups}}` or sends their identity"
    (let [reads (atom 0)]
      (mt/with-dynamic-fn-redefs [users/user-group-names (fn [_user-id]
                                                           (swap! reads inc)
                                                           ["All Users" "Sales"])]
        (testing "neither"
          (do-with-http-action!
           (request-discount) approved
           (fn [action _requests]
             (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)
             (is (zero? @reads)))))
        (testing "a header that names them"
          (do-with-http-action!
           (assoc-in (request-discount) [:http_action :request :headers :X-Groups] "{{user.groups}}") approved
           (fn [action requests]
             (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)
             (is (= 1 @reads))
             (is (= "All Users,Sales" (get-in (last @requests) [:headers "x-groups"]))))))))))

(deftest ^:parallel request-id-test
  (let [client (str (random-uuid))]
    (testing "one user and one client UUID give one id, a name-based UUID"
      (is (= (http-actions.execute/request-id 1 client) (http-actions.execute/request-id 1 client)))
      (is (= 3 (.version ^java.util.UUID (parse-uuid (http-actions.execute/request-id 1 client))))))
    (testing "another user gets another id"
      (is (not= (http-actions.execute/request-id 1 client) (http-actions.execute/request-id 2 client))))
    (testing "a header that isn't a canonical UUID, or none, gives a fresh id"
      (doseq [header ["not-a-uuid" "" nil "1-2-3-4-5" (str client "0")]]
        (is (not= (http-actions.execute/request-id 1 header) (http-actions.execute/request-id 1 header)))))
    (testing "the id isn't the client's UUID itself"
      (is (not= client (http-actions.execute/request-id 1 client))))))

(deftest double-submit-same-key-test
  ;; committed, since the two requests run on threads of their own, which would share a test transaction's connection
  (do-with-http-action!
   (request-discount) approved {:commit? true}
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
           (is (apply = (http-actions.execute/request-id (mt/user->id :rasta) client) keys-sent)))
         (testing "a call without the header gets a key of its own"
           (mt/user-http-request :rasta :post 200 (execute-path action) {:parameters {"deal_id" 5 "discount_pct" 10}})
           (is (not= (get-in (first @requests) [:headers "x-idempotency-key"])
                     (get-in (last @requests) [:headers "x-idempotency-key"])))))))))

(deftest endpoint-response-contract-test
  (let [answer (atom nil)]
    (do-with-http-action!
     (request-discount) #(@answer %)
     (fn [action _requests]
       (testing "an upstream refusal carries its message and status"
         (reset! answer (constantly (json-response 422 {:error {:message "Discount too large"}})))
         (is (= {:message "Discount too large" :error-code "upstream-rejected" :upstream-status 422}
                (:body (call! :rasta 400 action)))))
       (testing "an upstream failure is a 502"
         (reset! answer (constantly (json-response 503 {})))
         (is (=? {:error-code "upstream-unavailable" :upstream-status 503}
                 (:body (call! :rasta 502 action)))))))))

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
                                                ["POST /api/ee/http-action/test" :crowberto "ee/http-action/test"
                                                 {:action_id (:id action) :parameters params}]]]
               (testing endpoint
                 (let [response (mt/user-http-request user :post 400 path body)]
                   (is (=? {:message string? :error-code "invalid-parameters"} response))
                   (is (= errors (:errors response)))))))))
       (is (empty? @requests))))))

(deftest ring-shaped-result-test
  (testing "what the upstream answers, result fields named like a Ring response too, is in the 200's body alone"
    (let [action (assoc-in (request-discount) [:http_action :response :result]
                           {:status "integer" :body "string" :headers "json"})
          echoed {:status  302
                  :body    "pwned"
                  :headers {"Set-Cookie" "session=attacker" "Location" "https://evil.example.com"}}
          result {:status  302
                  :body    "pwned"
                  :headers {:Set-Cookie "session=attacker" :Location "https://evil.example.com"}}]
      (do-with-http-action!
       action (constantly (update (json-response 201 echoed) :headers merge (:headers echoed)))
       (fn [action _requests]
         (doseq [[endpoint {:keys [status headers body]} expected]
                 [["POST /api/action/:id/execute" (call! :rasta 200 action) result]
                  ["POST /api/ee/http-action/test"
                   (mt/user-http-request-full-response :crowberto :post 200 "ee/http-action/test"
                                                       {:action_id  (:id action)
                                                        :parameters {"deal_id" 5 "discount_pct" 10}})
                   {:result result :response {:status 201 :headers {:Location "https://evil.example.com"}}}]]]
           (testing endpoint
             (is (= 200 status))
             (is (=? expected body))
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
       (is (= {:request_id "req-1" :status "approved"} (:body (call! :rasta 200 action)))))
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
       (let [other (saved! (request-discount))
             since (mt/latest-query-execution-id)]
         (doseq [a [action other]]
           (execute! :rasta a {"deal_id" 5 "discount_pct" 10} app-grant))
         (let [hashes (map :hash (mt/action-executions since))]
           (is (= 2 (count (distinct (map seq hashes)))))
           (is (= [(:id action) (:id other)]
                  (for [hash hashes]
                    (:action-id (t2/select-one-fn :query :model/Query :query_hash hash)))))))))))

(deftest throttle-tiers-test
  (doseq [[tier limit refused message]
          [["per call: every call counts, one with invalid parameters too"
            {:calls 3} :other
            "You made more than 120 calls of HTTP actions in a minute."]
           ["upstream budget: only a call that reaches the upstream counts"
            {:upstream 2} :action
            "You made more than 60 calls in a minute that reach the services HTTP actions call."]]]
    (testing tier
      (do-with-http-action!
       (request-discount) approved
       (fn [action requests]
         (with-limits limit
           (let [other (saved! (request-discount))]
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
                 (is (= (get headers "Retry-After") (str (:retry-after body))))
                 (testing "its message names the limit, and says to wait as long as Retry-After does"
                   (is (= (str message " Try again in " (get headers "Retry-After") " seconds.")
                          (:message body))))
                 (is (empty? (mt/action-executions since)))))
             (is (= 2 (count @requests)))
             (testing "per user: another user isn't refused"
               (call! :lucky 200 action)))))))))

(defn- retrying
  "An upstream that answers `status`, with `Retry-After: retry-after` unless it is nil."
  [status retry-after]
  (constantly (cond-> (json-response status {:error {:message "Slow down"}})
                retry-after (assoc-in [:headers "Retry-After"] retry-after))))

(deftest upstream-hold-test
  (doseq [[status retry-after endpoint-status error-code] [[429 "5" 429 "too-many-requests"]
                                                           [503 "2" 502 "upstream-unavailable"]]]
    (testing (str "an upstream " status " with Retry-After " retry-after)
      (let [answer (atom (retrying status retry-after))]
        (do-with-http-action!
         (request-discount) #(@answer %)
         (fn [action requests]
           (do-with-stopped-clock!
            (fn [clock]
              (testing "is answered with its status, the upstream's Retry-After, and its row"
                (let [since                  (mt/latest-query-execution-id)
                      {:keys [body headers]} (call! :rasta endpoint-status action)]
                  (is (= {:message     "Slow down" :error-code error-code :upstream-status status
                          :retry-after (parse-long retry-after)}
                         body))
                  (is (= retry-after (get headers "Retry-After")))
                  (is (=? [{:action_id (:id action) :error "Slow down"}] (mt/action-executions since)))))
              (reset! answer approved)
              (testing "holds the action, a write too, for every user: a 429 that sends nothing and records nothing"
                (let [since                  (mt/latest-query-execution-id)
                      {:keys [body headers]} (call! :lucky 429 action)]
                  (is (=? {:error-code "too-many-requests" :message string? :retry-after (parse-long retry-after)}
                          body))
                  (is (not (contains? body :upstream-status)))
                  (is (= retry-after (get headers "Retry-After")))
                  (is (empty? (mt/action-executions since)))
                  (is (= 1 (count @requests)))))
              (testing "but not another action"
                (call! :rasta 200 (saved! (request-discount))))
              (testing "until the hold's clock has moved past it"
                (move-clock! clock (parse-long retry-after))
                (call! :lucky 200 action)
                (is (= 3 (count @requests)))))))))))
  (testing "a 503 without Retry-After holds nothing"
    (do-with-http-action!
     (request-discount) (retrying 503 nil)
     (fn [action requests]
       (dotimes [_ 2]
         (is (nil? (get (:headers (call! :rasta 502 action)) "Retry-After"))))
       (is (= 2 (count @requests)))))))

(deftest not-configured-test
  (doseq [[desc action policy error-code named generic]
          [["an unset secret"
            (assoc-in (request-discount) [:http_action :request :headers :X-Key] "{{secrets.crm_extra_token}}")
            "allow-all" "not-configured" "crm_extra_token" "This action isn't set up on this instance."]
           ["a host the network policy refuses" (request-discount) "external-only" "host-not-allowed" "127.0.0.1"
            "This action calls a host that this instance doesn't allow."]]]
    (testing desc
      (do-with-http-action!
       action approved
       (fn [action requests]
         (mt/with-temp-env-var-value! [mb-http-request-allowed-networks policy]
           (testing "a viewer gets a message that names nothing"
             (let [error (thrown #(execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))]
               (is (=? {:status-code 400 :error-code error-code} error))
               (is (not (str/includes? (:message error) named)))))
           (testing "an admin gets what is wrong"
             (let [error (thrown #(execute! :crowberto action {"deal_id" 5 "discount_pct" 10} app-grant))]
               (is (=? {:status-code 400 :error-code error-code} error))
               (is (str/includes? (:message error) named))))
           (testing "the error keeps the original as its cause, for the server log"
             (let [e (try
                       (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)
                       nil
                       (catch ExceptionInfo e e))]
               (is (str/includes? (str (some-> e ex-cause ex-message)) named))))
           (testing "the response holds only the generic message and the code"
             (is (= {:message generic :error-code error-code} (:body (call! :rasta 400 action))))))
         (is (empty? @requests)))))))

(deftest missing-service-not-configured-test
  (testing "an imported HTTP action whose service isn't there is not configured, and sends nothing"
    (do-with-http-action!
     (request-discount) approved
     (fn [_action requests]
       (mt/with-model-cleanup [:model/Action]
         (let [[{:keys [id]}] (actions.models/create-actions!
                               [(-> (request-discount)
                                    (update :type keyword)
                                    (assoc :collection_id (:resource_collection_id http-actions.tu/*app*))
                                    (assoc-in [:http_action :service] "missingservice0000001"))]
                               {:writer :import})]
           (is (=? {:status-code 400 :error-code "not-configured" :message #".*service.*missing.*"}
                   (thrown #(execute! :crowberto (actions/select-action :id id) {"deal_id" 5 "discount_pct" 10}
                                      app-grant))))
           (is (empty? @requests))))))))

(deftest variable-default-test
  (testing "a variable that isn't set takes the default its service lists, and a set one wins over it"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (let [base-url (t2/select-one-fn :value :model/HttpRequestVariable :name "crm_base_url")]
         (t2/update! :model/HttpService :entity_id crm-service-eid
                     {:variables [{:name "crm_base_url" :default "http://unreachable.example"}]})
         (testing "set"
           (is (= {:request_id "req-1" :status "approved"}
                  (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))))
         (testing "not set"
           (t2/delete! :model/HttpRequestVariable :name "crm_base_url")
           (t2/update! :model/HttpService :entity_id crm-service-eid {:variables [{:name "crm_base_url" :default base-url}]})
           (is (= {:request_id "req-1" :status "approved"}
                  (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant))))
         (is (= 2 (count @requests))))))))

(deftest unchecked-import-not-configured-test
  (testing "an HTTP action that an import without the data apps feature stored unchecked is not configured"
    (do-with-http-action!
     (request-discount) approved
     (fn [action requests]
       (let [imported (import-unchecked!)]
         (is (=? {:status-code 400 :error-code "not-configured" :message #".*http_action\.request\.path.*"}
                 (thrown #(execute! :crowberto (actions/select-action :id (:id imported))
                                    {"deal_id" 5 "discount_pct" 10 "host" "127.0.0.1"} app-grant))))
         (is (empty? @requests))
         (testing "while a valid one still runs"
           (is (= {:request_id "req-1" :status "approved"}
                  (execute! :rasta action {"deal_id" 5 "discount_pct" 10} app-grant)))))))))

(deftest tenant-reads-only-http-actions-of-data-actions-folders-test
  (testing "a tenant user who reads a data actions folder, as its HTTP actions need, can't read or run another action
           without a model there, which would write to tables the user can't query"
    (mt/with-temp [:model/Tenant     {tenant-id :id} {:name "Acme" :slug "acme"}
                   :model/Collection {folder-id :id} {:namespace "data-actions"}]
      (mt/with-model-cleanup [:model/Action]
        (let [[{action-id :id}] (actions.models/create-actions! [{:type          :implicit
                                                                  :name          "Add venue"
                                                                  :kind          :row/create
                                                                  :table_id      (mt/id :venues)
                                                                  :collection_id folder-id}])]
          (perms/grant-collection-read-permissions! (perms/all-users-group) folder-id)
          (testing "while a user outside a tenant reads it"
            (is (=? {:id action-id} (mt/user-http-request :rasta :get 200 (str "action/" action-id)))))
          (mt/with-additional-premium-features #{:tenants}
            (mt/with-temporary-setting-values [use-tenants true]
              (mt/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:tenant_id tenant-id}
                (mt/user-http-request :rasta :get 403 (str "action/" action-id))
                (mt/user-http-request :rasta :post 403 (format "action/%d/execute" action-id)
                                      {:parameters {"name" "Tenant's venue"}})))))))))
