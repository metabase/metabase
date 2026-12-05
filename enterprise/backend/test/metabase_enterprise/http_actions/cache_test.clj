(ns metabase-enterprise.http-actions.cache-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.test-util
    :refer [app-grant call! do-with-http-action! do-with-stopped-clock! execute! json-response move-clock!
            with-limits]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.audit :as actions.audit]
   [metabase.actions.core :as actions]
   [metabase.analytics.core :as analytics]
   [metabase.driver.util :as driver.u]
   [metabase.global-system.mutable-component :as mc]
   [metabase.server.middleware.security :as mw.security]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache)
   (java.lang Thread$State)
   (java.time Instant)
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(defn- read-deal
  "An HTTP action that reads a deal and keeps its result for `ttl` seconds, or for none when `ttl` is nil."
  ([]
   (read-deal 300))
  ([ttl]
   (cond-> {:name        (str "a" (mt/random-name))
            :type        "http_action"
            :http_action {:parameters [{:slug "deal_id" :type "integer" :required true}]
                          :secrets    ["crm_api_token"]
                          :env        ["crm_base_url"]
                          :request    {:method  "GET"
                                       :url     "{{env.crm_base_url}}/api/v2/deals/{{params.deal_id}}"
                                       :headers {:Authorization "Bearer {{secrets.crm_api_token}}"}}
                          :response   {:result {:name  "string"
                                                :owner {:path "owner" :type "json"}}}}}
     ttl (assoc-in [:http_action :response :cache] {:ttl_seconds ttl}))))

(defn- counting-deal
  "An upstream that answers each request with a deal whose name counts the requests it got: `Acme 1`, `Acme 2`..."
  []
  (let [n (atom 0)]
    (fn [_request]
      (json-response 200 {:name (str "Acme " (swap! n inc)) :owner {:first_name "Ann"} :token "token-123"}))))

(defmacro ^:private with-read-deal
  "Run `body` with `action`, a saved [[read-deal]], and `requests`, the requests its [[counting-deal]] upstream got."
  [[action requests] & body]
  `(do-with-http-action! (read-deal) (counting-deal) (fn [~action ~requests] ~@body)))

(defn- header [response header-name]
  (get-in response [:headers header-name]))

(def ^:private cache-headers ["X-Metabase-Result-Age" "X-Metabase-Result-TTL" "Cache-Status"])

(deftest lookup-scenario-test
  (with-read-deal [action requests]
    (do-with-stopped-clock!
     (fn [clock]
       (let [lookup (fn [user & body]
                      (let [response (apply call! user 200 action {"deal_id" 5} body)]
                        (into [(:name (:body response))] (map #(header response %)) cache-headers)))]
         (testing "a miss reaches the upstream and keeps the result for its TTL"
           (let [response (call! :rasta 200 action {"deal_id" 5})]
             (is (= {:name "Acme 1" :owner {:first_name "Ann"}} (:body response)))
             (is (= {"X-Metabase-Result-Age" "0"
                     "X-Metabase-Result-TTL" "300"
                     "Cache-Status"          "metabase-http-action; fwd=miss; stored; ttl=300"}
                    (select-keys (:headers response) cache-headers)))))
         (testing "a hit answers the same, its age on the monotonic clock rounded up, with the seconds left"
           (move-clock! clock 1.2)
           (let [response (call! :rasta 200 action {"deal_id" 5})]
             (is (= {:name "Acme 1" :owner {:first_name "Ann"}} (:body response)))
             (is (= {"X-Metabase-Result-Age" "2"
                     "X-Metabase-Result-TTL" "300"
                     "Cache-Status"          "metabase-http-action; hit; ttl=298"}
                    (select-keys (:headers response) cache-headers)))))
         (testing "an age is never below 0"
           (move-clock! clock -5)
           (is (= ["Acme 1" "0" "300" "metabase-http-action; hit; ttl=300"] (lookup :rasta))))
         (testing "a fresh call by anyone but a superuser is a hit"
           (is (= ["Acme 1" "0" "300" "metabase-http-action; hit; ttl=300"] (lookup :rasta :fresh true)))
           (is (= 1 (count @requests))))
         (testing "a superuser's reaches the upstream and keeps its result"
           (is (= ["Acme 2" "0" "300" "metabase-http-action; fwd=request; stored; ttl=300"]
                  (lookup :crowberto :fresh true)))
           (is (= "Acme 2" (first (lookup :rasta)))))
         (testing "which answers until its TTL has passed"
           (move-clock! clock 299.999)
           (is (= "Acme 2" (first (lookup :rasta))))
           (move-clock! clock 0.002)
           (is (= ["Acme 3" "0" "300" "metabase-http-action; fwd=miss; stored; ttl=300"] (lookup :rasta)))
           (is (= 3 (count @requests))))
         (testing "a hit returns what the miss returned: keyword keys at the top, string keys below"
           (let [miss (execute! :rasta action {"deal_id" 6} app-grant)]
             (is (= {:name "Acme 4" :owner {"first_name" "Ann"}} miss))
             (is (= miss (execute! :rasta action {"deal_id" 6} app-grant)))
             (is (= 4 (count @requests))))))))))

(deftest miss-cases-test
  (testing "other parameters miss"
    (with-read-deal [action requests]
      (call! :rasta 200 action {"deal_id" 5})
      (is (= {:name "Acme 2" :owner {:first_name "Ann"}} (:body (call! :rasta 200 action {"deal_id" 6}))))
      (is (= 2 (count @requests)))))
  (testing "an action without a cache reaches the upstream every time, and sends none of the cache's headers"
    (do-with-http-action!
     (read-deal nil) (counting-deal)
     (fn [action requests]
       (dotimes [_ 2]
         (is (= {} (select-keys (:headers (call! :rasta 200 action {"deal_id" 5})) cache-headers))))
       (is (= 2 (count @requests)))))))

(deftest shared-and-user-scoped-test
  (testing "a request that names no user shares its entry between users"
    (with-read-deal [action requests]
      (call! :rasta 200 action {"deal_id" 5})
      (is (= "Acme 1" (:name (:body (call! :lucky 200 action {"deal_id" 5})))))
      (is (= 1 (count @requests)))))
  (doseq [placeholder ["{{user.email}}" "{{user.groups}}"]]
    (testing (str "a request that names the user, with " placeholder ", keys each user apart, even where both render it the same")
      (do-with-http-action!
       (assoc-in (read-deal) [:http_action :request :headers :X-User] placeholder) (counting-deal)
       (fn [action requests]
         (call! :rasta 200 action {"deal_id" 5})
         (is (= "Acme 2" (:name (:body (call! :lucky 200 action {"deal_id" 5})))))
         (is (= "Acme 1" (:name (:body (call! :rasta 200 action {"deal_id" 5})))))
         (is (= 2 (count @requests))))))))

(defn- sign-identity
  "What the EE signer returns for `identity-request`: a JWT with a new `jti`, `iat` and `exp` on each call, and its other
  claims."
  [{:keys [user app action]}]
  (let [now    (u/now-epoch-seconds)
        claims {"sub" (str (:id user)) "email" (:email user) "groups" (:groups user) "app" app "action" action}]
    {:token  (jwt/sign (assoc claims "jti" (str (random-uuid)) "iat" now "exp" (+ now 60)) "test-secret")
     :claims claims}))

(defn- echo-identity
  "An upstream that answers with the claims of the identity it got."
  [request]
  (json-response 200 (driver.u/jwt-claims (get-in request [:headers "x-metabase-identity"]))))

(deftest identity-scoped-test
  (do-with-http-action!
   (-> (read-deal)
       (assoc-in [:http_action :request :sign_identity] true)
       (assoc-in [:http_action :response :result] {:sub "string" :app "string" :groups "json"}))
   echo-identity
   (fn [action requests]
     (mt/with-dynamic-fn-redefs [http-request/sign-identity sign-identity]
       (let [claims-of (fn [user grant] (:body (call! user 200 action {"deal_id" 5} :grant grant)))
             other-app (update app-grant :data-app assoc :id 2 :slug "other")
             rasta     (str (mt/user->id :rasta))]
         (testing "each user gets their own claims"
           (is (=? {:sub rasta :app "crm"} (claims-of :rasta app-grant)))
           (is (=? {:sub (str (mt/user->id :lucky)) :app "crm"} (claims-of :lucky app-grant)))
           (is (=? {:sub rasta :app "crm"} (claims-of :rasta app-grant)))
           (is (= 2 (count @requests))))
         (testing "a user who joins a group gets the claims of their new groups"
           (mt/with-temp [:model/PermissionsGroup           {group-id :id} {:name "Deal desk"}
                          :model/PermissionsGroupMembership _              {:user_id  (mt/user->id :rasta)
                                                                            :group_id group-id}]
             (is (contains? (set (:groups (claims-of :rasta app-grant))) "Deal desk")))
           (is (= 3 (count @requests))))
         (testing "the same user through another app gets that app's claims"
           (is (=? {:sub rasta :app "other"} (claims-of :rasta other-app)))
           (is (= 4 (count @requests)))))))))

(deftest failures-not-cached-test
  (doseq [[desc definition failing status body]
          [["an upstream error" (read-deal) (json-response 503 {}) 502 {:error-code "upstream-unavailable"}]
           ["a success status that a failure_when condition matches"
            (assoc-in (read-deal) [:http_action :response :failure_when] [{:path "ok" :equals false}])
            (json-response 200 {:ok false :error "ratelimited"}) 400 {:error-code "upstream-rejected"}]
           ["a GraphQL answer with errors, a failure by default"
            (-> (read-deal)
                (assoc-in [:http_action :request :method] "POST")
                (assoc-in [:http_action :request :body] {:type "graphql" :query "query { deal { name } }"}))
            (json-response 200 {:errors [{:message "Rate limited"}]}) 400
            {:error-code "upstream-rejected" :message "Rate limited"}]]]
    (testing (str desc " isn't kept")
      (let [answer (atom (constantly failing))]
        (do-with-http-action!
         definition #(@answer %)
         (fn [action requests]
           (is (=? body (:body (call! :rasta status action {"deal_id" 5}))))
           (reset! answer (counting-deal))
           (is (= "Acme 1" (:name (:body (call! :rasta 200 action {"deal_id" 5})))))
           (is (= 2 (count @requests)))))))))

(def ^:private keyed-definition
  "A definition whose request has a method, a URL with a query, a header, a content type and a body, and whose
  response has every key."
  {:request  {:method     "POST"
              :url        "https://crm.example.com/api/deals"
              :query      {:page "1"}
              :headers    {:X-Team "sales"}
              :body       {:type "json" :content {:a 1}}
              :timeout_ms 10000}
   :response {:success_status [200]
              :failure_when   [{:path "error"}]
              :result         {:a "string"}
              :cache          {:ttl_seconds 300}}})

(defn- definition-key
  "The cache key of a call of the action with id 1 whose definition is `definition`, rendered with no values."
  [{:keys [request response]}]
  (http-cache/cache-key 1 (http-request/render-request request {}) response nil))

(deftest ^:parallel key-completeness-test
  (let [base (definition-key keyed-definition)]
    (doseq [[desc path value] [["method"         [:request :method] "PUT"]
                               ["URL"            [:request :url] "https://crm.example.com/api/leads"]
                               ["query"          [:request :query :page] "2"]
                               ["a header value" [:request :headers :X-Team] "support"]
                               ["content type"   [:request :headers :Content-Type] "application/vnd.api+json"]
                               ["body"           [:request :body :content :a] 2]
                               ["success_status" [:response :success_status] [201]]
                               ["failure_when"   [:response :failure_when 0 :path] "errors"]
                               ["result"         [:response :result :b] "string"]
                               ["TTL"            [:response :cache :ttl_seconds] 60]]]
      (testing (str "a change of the " desc " changes the key")
        (is (not= base (definition-key (assoc-in keyed-definition path value))))))
    (testing "a change of timeout_ms doesn't"
      (is (= base (definition-key (assoc-in keyed-definition [:request :timeout_ms] 5000)))))
    (testing "a secret's value is in the key, through the request it renders"
      (let [key-with (fn [value]
                       (http-cache/cache-key 1
                                             (http-request/render-request
                                              {:method "GET" :url "https://crm.example.com/deals"
                                               :headers {:Authorization "Bearer {{secrets.t}}"}}
                                              {:secrets {"t" value}})
                                             (:response keyed-definition)
                                             nil))]
        (is (not= (key-with "token-123") (key-with "token-456")))))
    (testing "the action and the scope are in the key"
      (let [rendered (http-request/render-request (:request keyed-definition) {})
            response (:response keyed-definition)]
        (is (not= (http-cache/cache-key 1 rendered response nil) (http-cache/cache-key 2 rendered response nil)))
        (is (not= (http-cache/cache-key 1 rendered response 1) (http-cache/cache-key 1 rendered response 2)))
        (is (not= (http-cache/cache-key 1 rendered response nil) (http-cache/cache-key 1 rendered response 1)))))))


(deftest cleared-test
  (with-read-deal [action requests]
    (call! :rasta 200 action {"deal_id" 5})
    (mt/user-http-request :crowberto :post 200 (format "ee/http-action/%d/cache/invalidate" (:id action)))
    (let [action (actions/select-action :id (:id action))]
      (testing "an entry stored before the clear is a miss"
        (is (= "Acme 2" (:name (:body (call! :rasta 200 action {"deal_id" 5})))))
        (is (= 2 (count @requests))))
      (testing "and one stored after it is served"
        (is (= "Acme 2" (:name (:body (call! :rasta 200 action {"deal_id" 5})))))
        (is (= 2 (count @requests)))))))

(defn- big-deal
  "An upstream that answers with a deal whose result, its name twice, is over 1 MiB, though its body isn't."
  [_request]
  (json-response 200 {:name (apply str (repeat 600000 "x"))}))

(defn- parked? [^Thread thread]
  (contains? #{Thread$State/WAITING Thread$State/TIMED_WAITING} (.getState thread)))

(defn- await-parked!
  "Wait until `threads`, an atom of the threads of the calls that missed, holds `n`, each parked twice in a row: the
  call that loads on its upstream, the others on that load."
  [threads n]
  (let [all-parked? #(and (= n (count @threads)) (every? parked? @threads))]
    (is (u/poll {:thunk       #(and (all-parked?) (do (Thread/sleep 10) (all-parked?)))
                 :done?       true?
                 :timeout-ms  10000
                 :interval-ms 5}))))

(defn- do-with-committed-http-action!
  "[[do-with-http-action!]] outside the test's rollback-only transaction, its rows and the calls' audit rows committed
  and deleted afterwards, so that calls on other threads each get a connection of their own. On the test's connection,
  which they would inherit, two calls at once interleave their savepoints, and on Postgres one failed statement, as
  when both insert the action's Query row, aborts the transaction for every statement after it."
  [action handler f]
  (mt/test-helpers-set-global-values!
    (mt/with-model-cleanup [:model/QueryExecution]
      (do-with-http-action!
       action handler
       (fn [action requests]
         (let [query-hash (#'actions.audit/template-hash {:type :internal :action :http-action/execute :action-id (:id action)})
               new-query? (not (t2/exists? :model/Query :query_hash query-hash))]
           (try
             (f action requests)
             (finally
               (when new-query?
                 (t2/delete! :model/Query :query_hash query-hash))))))))))

(defn- concurrently!
  "Run `call` twice at once, and return both answers once the upstream, which waits on `release`, has the request and
  the other call waits on it, both calls having been charged the upstream budget, which `charged` records. Its callers
  wrap it in [[do-with-committed-http-action!]], since the calls run on two other threads."
  [call release charged]
  (let [results (mapv (fn [_] (future (call))) (range 2))]
    (await-parked! charged 2)
    (deliver release true)
    (mapv #(deref % 10000 ::timeout) results)))

(defn- do-with-charges-counted!
  "Call `f` with an atom of the threads charged the upstream budget, one per charge."
  [f]
  (let [charged (atom [])
        charge! (mt/original-fn #'limits/charge-upstream!)]
    (mt/with-dynamic-fn-redefs [limits/charge-upstream! (fn []
                                                          (swap! charged conj (Thread/currentThread))
                                                          (charge!))]
      (f charged))))

(defn- waiting
  "An upstream that answers as `answer` does once `release` is delivered."
  [release answer]
  (fn [request]
    (deref release 10000 nil)
    (answer request)))

(deftest oversize-result-test
  (testing "a result over 1 MiB isn't stored"
    (do-with-http-action!
     (assoc-in (read-deal) [:http_action :response :result] {:name "string" :again {:path "name" :type "string"}})
     big-deal
     (fn [action requests]
       (is (= "metabase-http-action; fwd=miss" (header (call! :rasta 200 action {"deal_id" 5}) "Cache-Status")))
       (call! :rasta 200 action {"deal_id" 5})
       (is (= 2 (count @requests)))))))

(deftest origins-checked-on-hit-test
  (testing "a secret no longer bound to the origin refuses a stored entry's call, without spending the upstream budget"
    (with-read-deal [action requests]
      (with-limits {:upstream 2}
        (call! :rasta 200 action {"deal_id" 5})
        (let [bound (t2/select-one-fn :allowed_hosts :model/HttpRequestSecret :name "crm_api_token")
              since (mt/latest-query-execution-id)]
          (t2/update! :model/HttpRequestSecret {:name "crm_api_token"}
                      {:value "token-123" :allowed_hosts ["https://other.example.com"]})
          (is (=? {:error-code "not-configured"} (:body (call! :rasta 400 action {"deal_id" 5}))))
          (is (=? [{:action_id (:id action) :error #".*can't be sent to.*" :cache_hit false}]
                  (mt/action-executions since)))
          (t2/update! :model/HttpRequestSecret {:name "crm_api_token"} {:value "token-123" :allowed_hosts bound})
          (call! :rasta 200 action {"deal_id" 6})
          (is (= 2 (count @requests))))))))

(deftest one-load-per-key-test
  (let [gate   (atom (promise))
        answer (counting-deal)]
    (do-with-committed-http-action!
     (read-deal) (fn [request] (deref @gate 10000 nil) (answer request))
     (fn [action requests]
       ;; a first call adds the action's Query row, which two first calls at once would both insert, and the loser
       ;; would record no audit row
       (deliver @gate true)
       (call! :rasta 200 action {"deal_id" 4})
       (reset! gate (promise))
       (do-with-charges-counted!
        (fn [charged]
          (let [since   (mt/latest-query-execution-id)
                results (concurrently! #(call! :rasta 200 action {"deal_id" 5}) @gate charged)]
            (is (= [{:name "Acme 2" :owner {:first_name "Ann"}} {:name "Acme 2" :owner {:first_name "Ann"}}]
                   (map :body results)))
            (is (= 2 (count @requests)))
            (testing "the call that joined the other's load says so"
              (is (= #{"metabase-http-action; fwd=miss; stored; ttl=300"
                       "metabase-http-action; fwd=miss; stored; ttl=300; collapsed"}
                     (set (map #(header % "Cache-Status") results)))))
            (testing "each call is charged the upstream budget, and neither row is a hit"
              (is (= 2 (count @charged)))
              (is (=? [{:cache_hit false :error nil} {:cache_hit false :error nil}]
                      (mt/action-executions since)))))))))))

(deftest one-failing-load-test
  (let [release (promise)]
    (do-with-committed-http-action!
     (read-deal) (waiting release (constantly (json-response 503 {})))
     (fn [action requests]
       (do-with-charges-counted!
        (fn [charged]
          (let [results (concurrently! #(call! :rasta 502 action {"deal_id" 5}) release charged)]
            (is (=? [{:error-code "upstream-unavailable" :upstream-status 503}
                     {:error-code "upstream-unavailable" :upstream-status 503}]
                    (map :body results)))
            (is (= 1 (count @requests))))))))))

(deftest read-flag-test
  (testing "a read of an action that doesn't cache is refused before anything runs"
    (do-with-http-action!
     (read-deal nil) (counting-deal)
     (fn [action requests]
       (let [since (mt/latest-query-execution-id)]
         (is (= {:message    "This action doesn't cache its result, so it can't run as a read."
                 :error-code "not-cacheable"}
                (:body (call! :rasta 400 action {"deal_id" 5} :read true))))
         (is (empty? @requests))
         (is (empty? (mt/action-executions since)))))))
  (testing "a read of an action that caches runs"
    (with-read-deal [action requests]
      (is (= "Acme 1" (:name (:body (call! :rasta 200 action {"deal_id" 5} :read true)))))
      (is (= 1 (count @requests)))))
  (testing "an implicit action ignores both flags"
    (mt/with-actions-test-data-tables #{"categories"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-model-cleanup [:model/Action]
          (let [{action-id :id} (mt/user-http-request :crowberto :post 200 "action"
                                                      {:name "Add category" :type "implicit" :kind "row/create"
                                                       :table_id (mt/id :categories)})
                since           (mt/latest-query-execution-id)]
            (is (=? {:created-row map?}
                    (mt/user-http-request :crowberto :post 200 (format "action/%d/execute" action-id)
                                          {:parameters {:name "Birds"} :read true :fresh true})))
            (is (=? [{:action_id action-id :cache_hit false :error nil}] (mt/action-executions since)))))))))

(deftest admin-test-run-test
  (let [answer (atom (counting-deal))]
    (do-with-http-action!
     (read-deal) #(@answer %)
     (fn [action requests]
       (let [test-run! (fn [deal-id]
                         (mt/user-http-request :crowberto :post 200 "ee/http-action/test"
                                               {:action_id (:id action) :parameters {:deal_id deal-id}}))]
         (with-limits {:calls 1 :upstream 1}
           (testing "a test run doesn't read the cache, and isn't throttled"
             (call! :rasta 200 action {"deal_id" 5})
             (is (= ["Acme 2" "Acme 3"] (map #(get-in (test-run! %) [:result :name]) [5 5]))))
           (testing "nor store in it"
             (is (= "Acme 4" (get-in (test-run! 6) [:result :name])))
             (is (= "Acme 5" (:name (:body (call! :lucky 200 action {"deal_id" 6}))))))
           (testing "its upstream's 429 starts no hold"
             (reset! answer (constantly (assoc-in (json-response 429 {}) [:headers "Retry-After"] "5")))
             (is (=? {:error {:error-code "too-many-requests"}} (test-run! 7)))
             (is (nil? (limits/check-hold! (:id action)))))
           (testing "and during a hold it still reaches the upstream"
             (limits/hold! (:id action) 5)
             (test-run! 7)
             (is (= 7 (count @requests))))))))))

(deftest hits-and-budget-test
  (with-read-deal [action requests]
    (with-limits {:upstream 2}
      (testing "hits aren't charged"
        (dotimes [_ 6]
          (call! :rasta 200 action {"deal_id" 5})))
      (testing "misses are"
        (call! :rasta 200 action {"deal_id" 6})
        (is (=? {:error-code "too-many-requests"} (:body (call! :rasta 429 action {"deal_id" 7})))))
      (is (= 2 (count @requests))))))

(deftest audit-hit-test
  (let [slow (counting-deal)]
    (do-with-http-action!
     (read-deal) (fn [request] (Thread/sleep 200) (slow request))
     (fn [action _requests]
       (let [query-hash   (#'actions.audit/template-hash {:type :internal :action :http-action/execute :action-id (:id action)})
             average      #(t2/select-one-fn :average_execution_time :model/Query :query_hash query-hash)
             query-caches (t2/count :model/QueryCache)
             since        (mt/latest-query-execution-id)]
         (call! :rasta 200 action {"deal_id" 5})
         (let [after-miss (average)]
           (is (<= 200 after-miss))
           (call! :rasta 200 action {"deal_id" 5})
           (testing "a hit writes its row, and stays out of the average running time"
             (is (=? [{:cache_hit false :cache_hash nil} {:cache_hit true :cache_hash nil :error nil}]
                     (mt/action-executions since)))
             (is (= after-miss (average))))
           (testing "and nothing goes to the query cache"
             (is (= query-caches (t2/count :model/QueryCache))))))))))


(defn- fetch!
  "[[http-cache/fetch!]] of `result` under `k`, for `ttl` seconds."
  ([k result]
   (fetch! k result 300))
  ([k result ttl]
   (http-cache/fetch! k ttl {:on-miss! (constantly nil)} (constantly result))))

(defn- do-with-store!
  "Call `f` with a new store of at most `max-bytes`, the one every lookup uses meanwhile."
  [max-bytes f]
  (let [store (http-cache/new-store :max-bytes max-bytes)]
    (mc/with-bindings* {@#'http-cache/store store} f store)))

(defn- stored? [^Cache store k]
  (some? (.getIfPresent store k)))

(defn- result-of
  "A result whose JSON is `n` bytes."
  [n]
  {:a (apply str (repeat (- n 8) "x"))})

(defn- joined-loads!
  "Two lookups of `k` at once, of a load that answers `result` once the other lookup waits on it."
  [k result]
  (let [release (promise)
        missed  (atom [])
        calls   (mapv (fn [_]
                        (future (http-cache/fetch! k 300 {:on-miss! #(swap! missed conj (Thread/currentThread))}
                                                   #(do (deref release 10000 nil) result))))
                      (range 2))]
    (await-parked! missed 2)
    (deliver release true)
    (mapv #(deref % 10000 ::timeout) calls)))

(deftest budget-test
  (testing "past its budget, the store evicts the least recently used entry first, an eviction of size"
    (mt/with-prometheus-system! [_ system]
      (do-with-store!
       10240
       (fn [store]
         ;; four of 2560 bytes fill it
         (doseq [k [:a :b :c :d]]
           (is (= :miss (:outcome (fetch! k (result-of 2048))))))
         (is (= :hit (:outcome (fetch! :a nil))))
         (fetch! :e (result-of 2048))
         (is (= [true false true true true] (map #(stored? store %) [:a :b :c :d :e])))
         (is (= 1.0 (mt/metric-value system :metabase-http-action/cache-evictions {:cause "size"}))))))))

(def ^:private oversize
  "A result whose JSON is over 1 MiB."
  (result-of (inc 1048576)))

(deftest oversize-test
  (mt/with-prometheus-system! [_ system]
    (do-with-store!
     (* 3 1024 1024)
     (fn [store]
       (let [evictions #(mt/metric-value system :metabase-http-action/cache-evictions {:cause "size"})
             big       (result-of 1048576)]
         (fetch! :a big)
         (fetch! :b big)
         (let [evicted (evictions)
               calls   (joined-loads! :c oversize)]
           (testing "a result over 1 MiB reaches every caller of its load"
             (is (= [oversize oversize] (map :result calls)))
             (is (= #{:miss :joined} (set (map :outcome calls))))
             (is (= [false false] (map :stored? calls))))
           (testing "but isn't kept, and evicts nothing"
             (is (= [true true false] (map #(stored? store %) [:a :b :c])))
             (is (= evicted (evictions))))
           (testing "it counts as oversize"
             (is (= 1.0 (mt/metric-value system :metabase-http-action/cache-lookups {:outcome "oversize"}))))))))))

(deftest metrics-test
  (mt/with-prometheus-system! [_ system]
    (let [lookups   #(mt/metric-value system :metabase-http-action/cache-lookups {:outcome %})
          evictions #(mt/metric-value system :metabase-http-action/cache-evictions {:cause %})]
      (testing "a miss, a hit and a join each count"
        (do-with-store!
         10240
         (fn [_store]
           (fetch! :a {})
           (fetch! :a {})
           (joined-loads! :b {})
           (is (= [2.0 1.0 1.0] (map lookups ["miss" "hit" "joined"]))))))
      (testing "an entry that fetch! removes past its TTL, as explicit"
        (do-with-store!
         10240
         (fn [_store]
           (do-with-stopped-clock!
            (fn [clock]
              (fetch! :f {} 1)
              (move-clock! clock 2)
              (fetch! :f {} 1)
              (is (= 1.0 (evictions "explicit"))))))))
      (testing "one past the store's own 3600 s, as expired"
        (do-with-store!
         10240
         (fn [_store]
           (do-with-stopped-clock!
            (fn [clock]
              (fetch! :g {} 3600)
              (move-clock! clock 3601)
              (fetch! :g {} 3600)
              (is (= 1.0 (evictions "expired"))))))))
      (testing "the gauges report the entries and the sum of their weights"
        (do-with-store!
         10240
         (fn [store]
           (fetch! :h {})
           (fetch! :i (result-of 2048))
           ((:f (analytics/pull-collector ::http-cache/store-size)))
           (let [entries (vals (.asMap ^Cache store))]
             (is (= 2.0 (mt/metric-value system :metabase-http-action/cache-entries)))
             (is (= (double (reduce + (map #(+ 512 (alength ^bytes (:bytes %))) entries)))
                    (mt/metric-value system :metabase-http-action/cache-bytes))))))))))

(deftest upstream-hold-on-miss-test
  (let [answer (atom (counting-deal))]
    (do-with-http-action!
     (read-deal) #(@answer %)
     (fn [action requests]
       (call! :rasta 200 action {"deal_id" 5})
       (reset! answer (constantly (assoc-in (json-response 429 {}) [:headers "Retry-After"] "60")))
       (call! :rasta 429 action {"deal_id" 6})
       (testing "during the hold, a stored entry still answers"
         (is (= "Acme 1" (:name (:body (call! :lucky 200 action {"deal_id" 5}))))))
       (testing "and a miss is refused without a request"
         (is (=? {:error-code "too-many-requests"} (:body (call! :lucky 429 action {"deal_id" 7}))))
         (is (= 2 (count @requests))))))))

(deftest grant-before-cache-test
  (with-read-deal [action requests]
    (call! :rasta 200 action {"deal_id" 5})
    (testing "an app that doesn't list the action can't read another app's entry"
      (is (=? {:error-code "not-allowed"} (:body (call! :rasta 403 action {"deal_id" 5} :grant nil)))))
    (testing "nor can any app once the action is archived"
      (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
      (call! :rasta 404 action {"deal_id" 5}))
    (is (= 1 (count @requests)))))

(deftest ^:parallel expose-headers-test
  (let [exposed (set (str/split (get (mw.security/access-control-headers "https://example.com" "https://example.com")
                                     "Access-Control-Expose-Headers")
                                #",\s*"))]
    (is (every? exposed (conj cache-headers "Retry-After")))))

(deftest clobbered-load-test
  (testing "a superuser's fresh result stored while a load of the same key runs replaces that load's result"
    (mt/with-prometheus-system! [_ system]
      (do-with-store!
       10240
       (fn [_store]
         (let [loading (CountDownLatch. 1)
               release (promise)
               load    (future (http-cache/fetch! :k 300 {:on-miss! (constantly nil)}
                                                  #(do (.countDown loading)
                                                       (deref release 10000 nil)
                                                       (result-of 1024))))]
           (.await loading 10 TimeUnit/SECONDS)
           (is (=? {:outcome :fresh :stored? true}
                   (http-cache/fetch! :k 300 {:fresh? true :on-miss! (constantly nil)} (constantly {}))))
           (deliver release true)
           (testing "which the load still reports as stored, and the store counts as replaced"
             (is (=? {:outcome :miss :stored? true} (deref load 10000 nil)))
             (is (= 1.0 (mt/metric-value system :metabase-http-action/cache-evictions {:cause "replaced"}))))
           (testing "the fresh result answers next"
             (is (=? {:outcome :hit :result {}} (fetch! :k nil))))))))))

(deftest cleared-join-test
  (testing "a call that joins a load which began before the action's clear gets that load's result"
    (do-with-store!
     10240
     (fn [_store]
       (let [wall    (atom (Instant/parse "2026-12-03T10:00:00Z"))
             cleared (.plusSeconds ^Instant @wall 1)
             release (promise)
             missed  (atom [])
             on-miss #(swap! missed conj (Thread/currentThread))
             lookup  (fn [opts load!] (future (http-cache/fetch! :k 300 (assoc opts :on-miss! on-miss) load!)))]
         (mt/with-dynamic-fn-redefs [http-cache/now-instant (fn [] @wall)]
           (let [first-call (lookup {} #(do (deref release 10000 nil) {:a "before"}))
                 _          (await-parked! missed 1)
                 _          (reset! wall (.plusSeconds ^Instant @wall 2))
                 joined     (lookup {:invalidated-at cleared} (constantly {:a "after"}))]
             (await-parked! missed 2)
             (deliver release true)
             (is (=? {:result {:a "before"} :outcome :miss} (deref first-call 10000 nil)))
             (is (=? {:result {:a "before"} :outcome :joined} (deref joined 10000 nil)))
             (testing "which the next lookup, as the entry is stamped before the clear, doesn't take"
               (is (=? {:result {:a "after"} :outcome :miss}
                       (http-cache/fetch! :k 300 {:invalidated-at cleared :on-miss! (constantly nil)}
                                          (constantly {:a "after"}))))))))))))

(deftest fetch-unwraps-load-errors-test
  (do-with-store!
   10240
   (fn [store]
     (testing "the loader's own error, not Guava's wrapper"
       (is (thrown-with-msg? ExceptionInfo #"boom"
                             (http-cache/fetch! :a 300 {:on-miss! (constantly nil)}
                                                #(throw (ex-info "boom" {:status-code 502}))))))
     (is (not (stored? store :a))))))
