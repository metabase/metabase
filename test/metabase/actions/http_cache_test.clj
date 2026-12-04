(ns metabase.actions.http-cache-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.actions-rest.test-util :refer [do-with-http-action! json-response]]
   [metabase.actions.core :as actions]
   [metabase.actions.http :as actions.http]
   [metabase.actions.http-cache :as http-cache]
   [metabase.analytics.core :as analytics]
   [metabase.data-apps.core :as data-apps]
   [metabase.http-request.core :as http-request]
   [metabase.lib-be.core :as lib-be]
   [metabase.server.middleware.security :as mw.security]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.throttle :as u.throttle]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache)
   (java.lang Thread$State)
   (java.nio.charset StandardCharsets)
   (java.time Instant)
   (java.util Base64)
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

(def ^:private apps
  "The apps a request names in its `x-test-app` header: A and B list every action, C none."
  {"a" {:id 1 :slug "app_a" :entity_id "app_a_entity_id_0000000"}
   "b" {:id 2 :slug "app_b" :entity_id "app_b_entity_id_0000000"}})

(defn- grant
  "The grant of the app `request` names, as [[data-apps/http-action-grant]] answers it."
  [request _action _action-id]
  (if-let [app (apps (get-in request [:headers "x-test-app"] "a"))]
    {:http-grant :data-app :data-app app}
    (throw (ex-info "This action can't be run here." {:status-code 403 :error-code "not-allowed"}))))

(defmacro ^:private with-app-grants [& body]
  `(mt/with-dynamic-fn-redefs [data-apps/http-action-grant grant]
     ~@body))

(defn- call!
  "Run `action` through the execute endpoint as `user`, from app A unless `app` names another, with `body`, expecting
  `status`, and return the response: `{:status :headers :body}`."
  ([user status action body]
   (call! user status action body "a"))
  ([user status action body app]
   (with-app-grants
     (mt/user-http-request-full-response user :post status (format "action/%d/execute" (:id action))
                                         {:request-options {:headers {"x-test-app" app}}}
                                         body))))

(defn- deal [deal-id]
  {:parameters {"deal_id" deal-id}})

(defn- execute!
  "Run `action` with `params` as `user` under app A's grant, without the endpoint."
  [user action params]
  (mt/with-test-user user
    (actions/execute-action! action params {:http-grant :data-app :data-app (apps "a")})))

(defn- header [response header-name]
  (get-in response [:headers header-name]))

(defn- do-with-stopped-clock!
  "Call `f` with an atom of the nanos of the cache's clock, which stands still unless `f` moves it."
  [f]
  (let [clock (atom (System/nanoTime))]
    (mt/with-dynamic-fn-redefs [http-cache/now-nanos (fn [] @clock)]
      (f clock))))

(def ^:private second-nanos 1000000000)

(deftest hit-skips-upstream-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (testing "two calls with equal parameters make one request"
       (let [miss (call! :rasta 200 action (deal 5))
             hit  (call! :rasta 200 action (deal 5))]
         (is (= 1 (count @requests)))
         (is (= {:name "Acme 1" :owner {:first_name "Ann"}} (:body miss) (:body hit)))
         (is (= "0" (header miss "X-Metabase-Result-Age")))
         (is (re-matches #"\d+" (header hit "X-Metabase-Result-Age")))
         (is (= "300" (header miss "X-Metabase-Result-TTL") (header hit "X-Metabase-Result-TTL")))))
     (testing "a hit returns what the miss returned: keyword keys at the top, string keys below"
       (let [miss (execute! :rasta action {"deal_id" 6})
             hit  (execute! :rasta action {"deal_id" 6})]
         (is (= {:name "Acme 2" :owner {"first_name" "Ann"}} miss))
         (is (= miss hit))
         (is (= 2 (count @requests))))))))

(deftest miss-cases-test
  (testing "other parameters miss"
    (do-with-http-action!
     (read-deal) (counting-deal)
     (fn [action requests]
       (call! :rasta 200 action (deal 5))
       (is (= {:name "Acme 2" :owner {:first_name "Ann"}} (:body (call! :rasta 200 action (deal 6)))))
       (is (= 2 (count @requests))))))
  (testing "an action without a cache reaches the upstream every time, and sends none of the cache's headers"
    (do-with-http-action!
     (read-deal nil) (counting-deal)
     (fn [action requests]
       (dotimes [_ 2]
         (let [response (call! :rasta 200 action (deal 5))]
           (is (nil? (header response "X-Metabase-Result-Age")))
           (is (nil? (header response "X-Metabase-Result-TTL")))
           (is (nil? (header response "Cache-Status")))))
       (is (= 2 (count @requests)))))))

(deftest shared-and-user-scoped-test
  (testing "a request that names no user shares its entry between users"
    (do-with-http-action!
     (read-deal) (counting-deal)
     (fn [action requests]
       (call! :rasta 200 action (deal 5))
       (is (= "Acme 1" (:name (:body (call! :lucky 200 action (deal 5))))))
       (is (= 1 (count @requests))))))
  (doseq [placeholder ["{{user.email}}" "{{user.groups}}"]]
    (testing (str "a request that names the user, with " placeholder ", keys each user apart, even where both render it the same")
      (do-with-http-action!
       (assoc-in (read-deal) [:http_action :request :headers :X-User] placeholder) (counting-deal)
       (fn [action requests]
         (call! :rasta 200 action (deal 5))
         (is (= "Acme 2" (:name (:body (call! :lucky 200 action (deal 5))))))
         (is (= "Acme 1" (:name (:body (call! :rasta 200 action (deal 5))))))
         (is (= 2 (count @requests))))))))

(defn- token-claims
  "The claims of the JWT `token`, read without a check."
  [^String token]
  (json/decode (String. (.decode (Base64/getUrlDecoder) ^String (second (str/split token #"\.")))
                        StandardCharsets/UTF_8)))

(defn- sign-identity
  "A JWT like the one the EE signer makes from `identity-request`, with a new `jti`, `iat` and `exp` on each call."
  [{:keys [user app action]}]
  (let [now (quot (System/currentTimeMillis) 1000)]
    (jwt/sign {:sub    (str (:id user))
               :email  (:email user)
               :groups (:groups user)
               :app    app
               :action action
               :jti    (str (random-uuid))
               :iat    now
               :exp    (+ now 60)}
              "test-secret")))

(defn- echo-identity
  "An upstream that answers with the claims of the identity it got."
  [request]
  (json-response 200 (token-claims (get-in request [:headers "x-metabase-identity"]))))

(deftest identity-scoped-test
  (do-with-http-action!
   (-> (read-deal)
       (assoc-in [:http_action :request :sign_identity] true)
       (assoc-in [:http_action :response :result] {:sub "string" :app "string" :groups "json"}))
   echo-identity
   (fn [action requests]
     (mt/with-dynamic-fn-redefs [http-request/sign-identity sign-identity]
       (let [claims-of (fn [user app] (:body (call! user 200 action (deal 5) app)))
             rasta     (str (mt/user->id :rasta))]
         (testing "each user gets their own claims"
           (is (=? {:sub rasta :app "app_a"} (claims-of :rasta "a")))
           (is (=? {:sub (str (mt/user->id :lucky)) :app "app_a"} (claims-of :lucky "a")))
           (is (=? {:sub rasta :app "app_a"} (claims-of :rasta "a")))
           (is (= 2 (count @requests))))
         (testing "a user who joins a group gets the claims of their new groups"
           (mt/with-temp [:model/PermissionsGroup           {group-id :id} {:name "Deal desk"}
                          :model/PermissionsGroupMembership _              {:user_id  (mt/user->id :rasta)
                                                                            :group_id group-id}]
             (is (contains? (set (:groups (claims-of :rasta "a"))) "Deal desk")))
           (is (= 3 (count @requests))))
         (testing "the same user through another app gets that app's claims"
           (is (=? {:sub rasta :app "app_b"} (claims-of :rasta "b")))
           (is (= 4 (count @requests)))))))))

(deftest errors-not-cached-test
  (let [answer (atom (constantly (json-response 503 {})))]
    (do-with-http-action!
     (read-deal) #(@answer %)
     (fn [action requests]
       (call! :rasta 502 action (deal 5))
       (reset! answer (counting-deal))
       (is (= "Acme 1" (:name (:body (call! :rasta 200 action (deal 5))))))
       (is (= 2 (count @requests)))))))

(deftest failure-not-cached-test
  (testing "a success status that a failure_when condition matches is a failure, which isn't kept"
    (let [answer (atom (constantly (json-response 200 {:ok false :error "ratelimited"})))]
      (do-with-http-action!
       (assoc-in (read-deal) [:http_action :response :failure_when] [{:path "ok" :equals false}])
       #(@answer %)
       (fn [action requests]
         (is (=? {:error-code "upstream-rejected"} (:body (call! :rasta 400 action (deal 5)))))
         (reset! answer (counting-deal))
         (call! :rasta 200 action (deal 5))
         (is (= 2 (count @requests)))))))
  (testing "a GraphQL answer with errors is a failure by default, which isn't kept"
    (let [answer (atom (constantly (json-response 200 {:errors [{:message "Rate limited"}]})))]
      (do-with-http-action!
       (-> (read-deal)
           (assoc-in [:http_action :request :method] "POST")
           (assoc-in [:http_action :request :body] {:type "graphql" :query "query { deal { name } }"}))
       #(@answer %)
       (fn [action requests]
         (is (=? {:error-code "upstream-rejected" :message "Rate limited"} (:body (call! :rasta 400 action (deal 5)))))
         (reset! answer (counting-deal))
         (call! :rasta 200 action (deal 5))
         (is (= 2 (count @requests))))))))

(deftest ttl-test
  (do-with-http-action!
   (read-deal 1) (counting-deal)
   (fn [action requests]
     (do-with-stopped-clock!
      (fn [clock]
        (call! :rasta 200 action (deal 5))
        (swap! clock + 999000000)
        (call! :rasta 200 action (deal 5))
        (is (= 1 (count @requests)))
        (swap! clock + 2000000)
        (is (= "Acme 2" (:name (:body (call! :rasta 200 action (deal 5))))))
        (is (= 2 (count @requests))))))))

(deftest monotonic-age-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (do-with-stopped-clock!
      (fn [clock]
        (let [stored @clock]
          (call! :rasta 200 action (deal 5))
          (mt/with-dynamic-fn-redefs [http-cache/now-instant #(.minusSeconds (Instant/now) 3600)]
            (testing "the age counts on the monotonic clock, whatever the wall clock says, and rounds up"
              (reset! clock (+ stored 1200000000))
              (is (= "2" (header (call! :rasta 200 action (deal 5)) "X-Metabase-Result-Age"))))
            (testing "and is never below 0"
              (reset! clock (- stored (* 5 second-nanos)))
              (is (= "0" (header (call! :rasta 200 action (deal 5)) "X-Metabase-Result-Age"))))
            (is (= 1 (count @requests)))
            (testing "the entry expires at its TTL on that clock"
              (reset! clock (+ stored (* 300 second-nanos)))
              (is (= "Acme 2" (:name (:body (call! :rasta 200 action (deal 5))))))
              (is (= 2 (count @requests)))))))))))

(deftest key-follows-changes-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (call! :rasta 200 action (deal 5))
     (testing "a saved change of the result's projection"
       (mt/user-http-request :crowberto :put 200 (str "action/" (:id action))
                             {:http_action (assoc-in (:http_action action) [:response :result :token] "string")})
       (let [action (actions/select-action :id (:id action))]
         (is (= {:name "Acme 2" :owner {:first_name "Ann"} :token "***"} (:body (call! :rasta 200 action (deal 5)))))
         (is (= 2 (count @requests)))
         (testing "a new value of the action's secret"
           (t2/update! :model/HttpRequestSecret {:name "crm_api_token"} {:value "token-456"})
           (is (= "Acme 3" (:name (:body (call! :rasta 200 action (deal 5))))))
           (is (= "Bearer token-456" (get-in (last @requests) [:headers "authorization"])))
           (is (= 3 (count @requests)))))))))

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

(deftest key-completeness-test
  (let [base (definition-key keyed-definition)]
    (testing "equal definitions give equal keys, whatever the order of their maps' keys"
      (is (= base (definition-key (update keyed-definition :response #(into (array-map) (reverse %)))))))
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
    (testing "the action and the scope are in the key"
      (let [rendered (http-request/render-request (:request keyed-definition) {})
            response (:response keyed-definition)]
        (is (not= (http-cache/cache-key 1 rendered response nil) (http-cache/cache-key 2 rendered response nil)))
        (is (not= (http-cache/cache-key 1 rendered response 1) (http-cache/cache-key 1 rendered response 2)))
        (is (not= (http-cache/cache-key 1 rendered response nil) (http-cache/cache-key 1 rendered response 1)))))))

(deftest cleared-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (call! :rasta 200 action (deal 5))
     (mt/user-http-request :crowberto :post 200 (format "action/%d/cache/invalidate" (:id action)))
     (let [action (actions/select-action :id (:id action))]
       (testing "an entry stored before the clear is a miss"
         (is (= "Acme 2" (:name (:body (call! :rasta 200 action (deal 5))))))
         (is (= 2 (count @requests))))
       (testing "and one stored after it is served"
         (is (= "Acme 2" (:name (:body (call! :rasta 200 action (deal 5))))))
         (is (= 2 (count @requests))))))))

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
    (loop [tries 0]
      (when (and (< tries 1000) (not (and (all-parked?) (do (Thread/sleep 10) (all-parked?)))))
        (Thread/sleep 5)
        (recur (inc tries))))
    (is (all-parked?))))

(defn- concurrently!
  "Run `call` twice at once, and return both answers once the upstream, which waits on `release`, has the request and
  the other call waits on it, both calls having been charged the upstream budget, which `charged` records."
  [call release charged]
  (let [results (mapv (fn [_] (future (call))) (range 2))]
    (await-parked! charged 2)
    (deliver release true)
    (mapv #(deref % 10000 ::timeout) results)))

(defn- do-with-charges-counted!
  "Call `f` with an atom of the threads charged the upstream budget, one per charge."
  [f]
  (let [charged (atom [])
        charge! (mt/original-fn #'actions.http/charge-upstream-budget!)]
    (mt/with-dynamic-fn-redefs [actions.http/charge-upstream-budget! (fn [opts]
                                                                       (swap! charged conj (Thread/currentThread))
                                                                       (charge! opts))]
      (f charged))))

(defn- waiting
  "An upstream that answers as `answer` does once `release` is delivered."
  [release answer]
  (fn [request]
    (deref release 10000 nil)
    (answer request)))

(deftest cache-status-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action _requests]
     (testing "a miss"
       (is (= "metabase-http-action; fwd=miss; stored; ttl=300"
              (header (call! :rasta 200 action (deal 5)) "Cache-Status"))))
     (testing "a hit, with the seconds left"
       (do-with-stopped-clock!
        (fn [clock]
          (call! :rasta 200 action (deal 6))
          (swap! clock + (* 10 second-nanos))
          (is (= "metabase-http-action; hit; ttl=290"
                 (header (call! :rasta 200 action (deal 6)) "Cache-Status"))))))
     (testing "a superuser's fresh call"
       (is (= "metabase-http-action; fwd=request; stored; ttl=300"
              (header (call! :crowberto 200 action (assoc (deal 5) :fresh true)) "Cache-Status"))))))
  (testing "a caller that joined another's load"
    (let [release (promise)]
      (do-with-http-action!
       (read-deal) (waiting release (counting-deal))
       (fn [action requests]
         (do-with-charges-counted!
          (fn [charged]
            (is (= #{"metabase-http-action; fwd=miss; stored; ttl=300"
                     "metabase-http-action; fwd=miss; stored; ttl=300; collapsed"}
                   (set (map #(header % "Cache-Status")
                             (concurrently! #(call! :rasta 200 action (deal 5)) release charged)))))
            (is (= 1 (count @requests)))))))))
  (testing "a result over 1 MiB isn't stored"
    (do-with-http-action!
     (assoc-in (read-deal) [:http_action :response :result] {:name "string" :again {:path "name" :type "string"}})
     big-deal
     (fn [action requests]
       (is (= "metabase-http-action; fwd=miss" (header (call! :rasta 200 action (deal 5)) "Cache-Status")))
       (call! :rasta 200 action (deal 5))
       (is (= 2 (count @requests))))))
  (testing "an action without a cache sends none"
    (do-with-http-action!
     (read-deal nil) (counting-deal)
     (fn [action _requests]
       (is (nil? (header (call! :rasta 200 action (deal 5)) "Cache-Status")))))))

(deftest origins-checked-on-hit-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (call! :rasta 200 action (deal 5))
     (t2/update! :model/HttpRequestSecret {:name "crm_api_token"}
                 {:value "token-123" :allowed_hosts ["https://other.example.com"]})
     (let [since (mt/latest-query-execution-id)]
       (is (=? {:error-code "not-configured"} (:body (call! :rasta 400 action (deal 5)))))
       (is (= 1 (count @requests)))
       (is (=? [{:action_id (:id action) :error #".*can't be sent to.*" :cache_hit false}]
               (mt/action-executions since)))))))

(deftest one-load-per-key-test
  (let [gate   (atom (promise))
        answer (counting-deal)]
    (do-with-http-action!
     (read-deal) (fn [request] (deref @gate 10000 nil) (answer request))
     (fn [action requests]
       ;; a first call adds the action's Query row, which two first calls at once would both insert, the loser rolling
       ;; the other's audit row back with its own, as both share the test's connection
       (deliver @gate true)
       (call! :rasta 200 action (deal 4))
       (reset! gate (promise))
       (do-with-charges-counted!
        (fn [charged]
          (let [since   (mt/latest-query-execution-id)
                results (concurrently! #(call! :rasta 200 action (deal 5)) @gate charged)]
            (is (= [{:name "Acme 2" :owner {:first_name "Ann"}} {:name "Acme 2" :owner {:first_name "Ann"}}]
                   (map :body results)))
            (is (= 2 (count @requests)))
            (testing "each call is charged the upstream budget, and neither row is a hit"
              (is (= 2 (count @charged)))
              (is (=? [{:cache_hit false :error nil} {:cache_hit false :error nil}]
                      (mt/action-executions since)))))))))))

(deftest one-failing-load-test
  (let [release (promise)]
    (do-with-http-action!
     (read-deal) (waiting release (constantly (json-response 503 {})))
     (fn [action requests]
       (do-with-charges-counted!
        (fn [charged]
          (let [results (concurrently! #(call! :rasta 502 action (deal 5)) release charged)]
            (is (=? [{:error-code "upstream-unavailable" :upstream-status 503}
                     {:error-code "upstream-unavailable" :upstream-status 503}]
                    (map :body results)))
            (is (= 1 (count @requests))))))))))

(deftest fresh-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (call! :rasta 200 action (deal 5))
     (testing "a superuser's fresh call reaches the upstream and stores its result"
       (is (= "Acme 2" (:name (:body (call! :crowberto 200 action (assoc (deal 5) :fresh true))))))
       (is (= "Acme 2" (:name (:body (call! :rasta 200 action (deal 5))))))
       (is (= 2 (count @requests))))
     (testing "anyone else's is ignored"
       (let [response (call! :rasta 200 action (assoc (deal 5) :fresh true))]
         (is (= "Acme 2" (:name (:body response))))
         (is (str/includes? (header response "Cache-Status") "; hit;")))
       (is (= 2 (count @requests)))))))

(deftest read-flag-test
  (testing "a read of an action that doesn't cache is refused before anything runs"
    (do-with-http-action!
     (read-deal nil) (counting-deal)
     (fn [action requests]
       (let [since (mt/latest-query-execution-id)]
         (is (= {:message    "This action doesn't cache its result, so it can't run as a read."
                 :error-code "not-cacheable"}
                (:body (call! :rasta 400 action (assoc (deal 5) :read true)))))
         (is (empty? @requests))
         (is (empty? (mt/action-executions since)))))))
  (testing "a read of an action that caches runs"
    (do-with-http-action!
     (read-deal) (counting-deal)
     (fn [action requests]
       (is (= "Acme 1" (:name (:body (call! :rasta 200 action (assoc (deal 5) :read true))))))
       (is (= 1 (count @requests))))))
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

(deftest admin-test-no-cache-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (let [test-run! (fn [deal-id]
                       (get-in (mt/user-http-request :crowberto :post 200 "action/test"
                                                     {:action_id (:id action) :parameters {:deal_id deal-id}})
                               [:result :name]))]
       (testing "an entry that execute stored doesn't answer a test"
         (call! :rasta 200 action (deal 5))
         (is (= "Acme 2" (test-run! 5)))
         (is (= "Acme 3" (test-run! 5))))
       (testing "a test stores nothing"
         (is (= "Acme 4" (test-run! 6)))
         (is (= "Acme 5" (:name (:body (call! :rasta 200 action (deal 6)))))))
       (is (= 5 (count @requests)))))))

(defn- user-throttle [threshold]
  (u.throttle/make-per-key-throttler :user-id :attempts-threshold threshold :attempt-ttl-ms 60000))

(deftest hits-and-budget-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (with-redefs [actions.http/upstream-budget (user-throttle 2)]
       (testing "hits aren't charged"
         (dotimes [_ 6]
           (call! :rasta 200 action (deal 5))))
       (testing "misses are"
         (call! :rasta 200 action (deal 6))
         (is (=? {:error-code "too-many-requests"} (:body (call! :rasta 429 action (deal 7))))))
       (is (= 2 (count @requests)))))))

(deftest audit-hit-test
  (let [slow (counting-deal)]
    (do-with-http-action!
     (read-deal) (fn [request] (Thread/sleep 200) (slow request))
     (fn [action _requests]
       (let [query-hash   (lib-be/query-hash {:type :internal :action :http-action/execute :action-id (:id action)})
             average      #(t2/select-one-fn :average_execution_time :model/Query :query_hash query-hash)
             query-caches (t2/count :model/QueryCache)
             since        (mt/latest-query-execution-id)]
         (call! :rasta 200 action (deal 5))
         (let [after-miss (average)]
           (is (<= 200 after-miss))
           (call! :rasta 200 action (deal 5))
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
  (let [store (#'http-cache/new-store {:max-bytes max-bytes})]
    (with-redefs [http-cache/store store]
      (f store))))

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

(defn- store-bytes-gauge
  "The `cache-bytes` gauge in `system` once the pull collector has run."
  [system]
  ((:f (analytics/pull-collector ::http-cache/store-size)))
  (mt/metric-value system :metabase-http-action/cache-bytes))

(deftest budget-test
  (testing "an entry of {} weighs 514 bytes"
    (mt/with-prometheus-system! [_ system]
      (do-with-store!
       10240
       (fn [_store]
         (fetch! :empty {})
         (is (= 514.0 (store-bytes-gauge system)))))))
  (testing "past its budget, the store evicts the least recently used entry first"
    (do-with-store!
     10240
     (fn [store]
       ;; four of 2560 bytes fill it
       (doseq [k [:a :b :c :d]]
         (is (= :miss (:outcome (fetch! k (result-of 2048))))))
       (is (= :hit (:outcome (fetch! :a nil))))
       (fetch! :e (result-of 2048))
       (is (= [true false true true true] (map #(stored? store %) [:a :b :c :d :e])))))))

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
      (testing "an eviction under the budget counts as size"
        (do-with-store!
         10240
         (fn [store]
           (fetch! :a {})
           (fetch! :b {})
           ;; 514 + 514 + 9500 bytes: :a, the least recently used, goes
           (fetch! :c (result-of 8988))
           (is (= [false true true] (map #(stored? store %) [:a :b :c])))
           (is (= 1.0 (evictions "size"))))))
      (testing "an entry that fetch! removes past its TTL, as explicit"
        (do-with-store!
         10240
         (fn [_store]
           (do-with-stopped-clock!
            (fn [clock]
              (fetch! :f {} 1)
              (swap! clock + (* 2 second-nanos))
              (fetch! :f {} 1)
              (is (= 1.0 (evictions "explicit"))))))))
      (testing "one past the store's own 3600 s, as expired"
        (do-with-store!
         10240
         (fn [_store]
           (do-with-stopped-clock!
            (fn [clock]
              (fetch! :g {} 3600)
              (swap! clock + (* 3601 second-nanos))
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
       (call! :rasta 200 action (deal 5))
       (reset! answer (constantly (assoc-in (json-response 429 {}) [:headers "Retry-After"] "60")))
       (call! :rasta 429 action (deal 6))
       (testing "during the hold, a stored entry still answers"
         (is (= "Acme 1" (:name (:body (call! :lucky 200 action (deal 5)))))))
       (testing "and a miss is refused without a request"
         (is (=? {:error-code "too-many-requests"} (:body (call! :lucky 429 action (deal 7)))))
         (is (= 2 (count @requests))))))))

(deftest grant-before-cache-test
  (do-with-http-action!
   (read-deal) (counting-deal)
   (fn [action requests]
     (call! :rasta 200 action (deal 5) "a")
     (testing "an app that doesn't list the action can't read another app's entry"
       (is (=? {:error-code "not-allowed"} (:body (call! :rasta 403 action (deal 5) "c")))))
     (testing "nor can any app once the action is archived"
       (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
       (call! :rasta 404 action (deal 5) "a"))
     (is (= 1 (count @requests))))))

(deftest expose-headers-test
  (let [exposed (set (str/split (get (mw.security/access-control-headers "https://example.com" "https://example.com")
                                     "Access-Control-Expose-Headers")
                                #",\s*"))]
    (is (every? exposed ["X-Metabase-Result-Age" "X-Metabase-Result-TTL" "Cache-Status" "Retry-After"]))))

(deftest identity-claims-test
  (testing "the claims of a token, without those that are new on each call"
    (is (= {"sub" "1" "app" "crm"}
           (http-cache/identity-claims (jwt/sign {:sub "1" :app "crm" :jti "x" :iat 1 :exp 61} "test-secret")))))
  (testing "a token that isn't a JWT is an error, not a key shared by everyone"
    (is (thrown? Exception (http-cache/identity-claims "signed-token")))))

(deftest clobbered-load-test
  (testing "a superuser's fresh result stored while a load of the same key runs discards that load's result"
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
           (testing "which isn't reported as stored"
             (is (=? {:outcome :miss :stored? false} (deref load 10000 nil))))
           (testing "and is no eviction"
             (is (= 0.0 (mt/metric-value system :metabase-http-action/cache-evictions {:cause "replaced"}))))
           (testing "the bytes are those of the fresh result alone, which answers next"
             (is (= 514.0 (store-bytes-gauge system)))
             (is (=? {:outcome :hit :result {}} (fetch! :k nil))))))))))

(deftest cleared-join-reloads-test
  (testing "a call that gets the result of a load that began before the action's clear loads its own"
    (do-with-store!
     10240
     (fn [_store]
       (let [wall    (atom (Instant/parse "2026-12-03T10:00:00Z"))
             release (promise)
             missed  (atom [])]
         (mt/with-dynamic-fn-redefs [http-cache/now-instant (fn [] @wall)]
           (let [first-call  (future (http-cache/fetch! :k 300 {:on-miss! #(swap! missed conj (Thread/currentThread))}
                                                        #(do (deref release 10000 nil) {:a "before"})))
                 _           (await-parked! missed 1)
                 cleared     (.plusSeconds ^Instant @wall 1)
                 _           (reset! wall (.plusSeconds ^Instant @wall 2))
                 second-call (future (http-cache/fetch! :k 300 {:invalidated-at cleared
                                                                :on-miss!       #(swap! missed conj
                                                                                        (Thread/currentThread))}
                                                        (constantly {:a "after"})))]
             (await-parked! missed 2)
             (deliver release true)
             (is (=? {:result {:a "before"} :outcome :miss} (deref first-call 10000 nil)))
             (is (=? {:result {:a "after"} :outcome :miss} (deref second-call 10000 nil))))))))))

(deftest write-never-cached-test
  (testing "a definition that writes, as one saved before the check or written past it, keeps nothing"
    (doseq [[desc request] [["a PUT"              {:method "PUT"}]
                            ["an idempotency key" {:headers {:X-Idempotency-Key "{{request.id}}"}}]
                            ["a GraphQL mutation" {:method "POST"
                                                   :body   {:type  "graphql"
                                                            :query "mutation { closeDeal(id: 5) { id } }"}}]]]
      (testing desc
        (do-with-http-action!
         (read-deal) (counting-deal)
         (fn [action requests]
           (let [written (update-in action [:http_action :request] #(merge-with (fn [old new] (if (map? old) (merge old new) new)) % request))]
             (dotimes [_ 2]
               (is (nil? (actions/cache-headers (execute! :rasta written {"deal_id" 5})))))
             (is (= 2 (count @requests)))
             (testing "and a read hook's call of it is refused"
               (is (=? {:status-code 400 :error-code "not-cacheable"}
                       (try
                         (mt/with-test-user :rasta
                           (actions/execute-action! written {"deal_id" 5}
                                                    {:http-grant :data-app :data-app (apps "a") :read? true}))
                         nil
                         (catch ExceptionInfo e
                           (ex-data e)))))
               (is (= 2 (count @requests)))))))))))

(deftest fetch-unwraps-load-errors-test
  (do-with-store!
   10240
   (fn [store]
     (testing "the loader's own error, not Guava's wrapper"
       (is (thrown-with-msg? ExceptionInfo #"boom"
                             (http-cache/fetch! :a 300 {:on-miss! (constantly nil)}
                                                #(throw (ex-info "boom" {:status-code 502}))))))
     (is (not (stored? store :a))))))
