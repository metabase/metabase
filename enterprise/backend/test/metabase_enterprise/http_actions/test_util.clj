(ns metabase-enterprise.http-actions.test-util
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-request.test-util :as http-request.tu]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.data-apps.core :as data-apps]
   [metabase.global-system.mutable-component :as mc]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn do-with-limits
  "Call `thunk` with new limits on calls of HTTP actions, no action held back, whose throttles take the thresholds
  `tier->threshold` gives the tiers, `:calls` and `:upstream`, a minute per user."
  [tier->threshold thunk]
  (mc/with-bindings* {@#'limits/limits (into (limits/new-limits) (update-vals tier->threshold #'limits/per-user))}
    thunk))

(defmacro with-limits
  "Run `body` with the limits of [[do-with-limits]]."
  {:style/indent 1}
  [tier->threshold & body]
  `(do-with-limits ~tier->threshold (fn [] ~@body)))

(defn do-with-fresh-http-action-throttle!
  "Call `thunk` with new limits on calls of HTTP actions and no result stored, so the calls of earlier tests in the JVM
  don't count."
  [thunk]
  (do-with-limits {} #(mc/with-bindings* {@#'http-cache/store (http-cache/new-store)} thunk)))

(defn do-with-stopped-clock!
  "Call `f` with an atom of the nanos of [[http-cache/now-nanos]], the clock of the result cache and of the upstream
  holds, which stands still unless `f` moves it, as [[move-clock!]] does."
  [f]
  (let [clock (atom (System/nanoTime))]
    (mt/with-dynamic-fn-redefs [http-cache/now-nanos (fn [] @clock)]
      (f clock))))

(defn move-clock!
  "Move `clock`, a [[do-with-stopped-clock!]] clock, `seconds` ahead."
  [clock seconds]
  (swap! clock + (long (* seconds 1e9))))

(def crm-service-eid
  "The entity id of the test CRM's service, which [[request-discount]] names."
  "crmservicehttpaction1")

(def crm-service-yaml
  "The text of `services/crm.yaml`, the test CRM's service as git holds it, whose URL is the variable `crm_base_url`
  and which sends the secret `crm_api_token` as a bearer token."
  (delay (slurp (io/resource "http_actions/services/crm.yaml"))))

(def crm-service
  "The columns of the service of [[crm-service-yaml]]."
  (dissoc (yaml/parse-string @crm-service-yaml) :serdes/meta))

(defn do-with-crm-service
  "Call `f` with the HttpService [[crm-service]] stored: the one a fixture stored, else one created while `f` runs."
  [f]
  (mt/initialize-if-needed! :db)
  (if (t2/exists? :model/HttpService :entity_id crm-service-eid)
    (f)
    (mt/with-temp [:model/HttpService _ crm-service]
      (f))))

(defmacro with-crm-service
  "Run `body` with the HttpService [[crm-service]] stored."
  [& body]
  `(do-with-crm-service (fn [] ~@body)))

(defn do-with-committed-crm-service!
  "Call `f` with the HttpService [[crm-service]] stored outside a test transaction, so that what `f` writes commits and
  the checks at the commit run, deleting the services, actions, secrets and variables stored meanwhile afterwards."
  [f]
  (mt/initialize-if-needed! :db)
  (mt/with-model-cleanup [:model/Action :model/HttpService :model/HttpRequestSecret :model/HttpRequestVariable]
    (t2/insert! :model/HttpService crm-service)
    (f)))

(defmacro with-committed-crm-service
  "Run `body` with the HttpService [[crm-service]] stored as [[do-with-committed-crm-service!]] stores it."
  [& body]
  `(do-with-committed-crm-service! (fn [] ~@body)))

(defn request-discount
  "An HTTP action of the test CRM's service, modelled on the test backend's `request_discount.yaml`, with a hidden
  parameter, and a name no other action has."
  []
  {:name        (str "a" (mt/random-name))
   :type        "http_action"
   :http_action {:service    crm-service-eid
                 :parameters [{:slug "deal_id" :type "integer" :required true}
                              {:slug "discount_pct" :type "number" :required true :min 0 :max 50}
                              {:slug "reason" :type "string"}
                              {:slug "priority" :type "enum" :values ["low" "normal" "high"] :default "normal"}
                              {:slug "source" :type "string" :hidden true :default "metabase"}]
                 :request    {:method  "POST"
                              :path    "/api/v2/deals/{{params.deal_id}}/discounts"
                              :headers {:X-Idempotency-Key "{{request.id}}"}
                              :body    {:type    "json"
                                        :content {:discount     "{{params.discount_pct}}"
                                                  :reason       "{{params.reason}}"
                                                  :priority     "{{params.priority}}"
                                                  :source       "{{params.source}}"
                                                  :requested_by {:id "{{user.id}}" :email "{{user.email}}"}}}}
                 :response   {:success_status [201]
                              :error_message  "error.message"
                              :result         {:request_id {:path "id" :type "string"}
                                               :status     "string"}}}})

(def ^:private graphql-query
  "A GraphQL query that reads."
  "query Issues($team: String!, $first: Int) {\n  issues(team: $team, first: $first) {nodes {title}}}")

(defn graphql-action
  "An HTTP action of the CRM service, with a name no other action has, that sends [[graphql-query]] to the CRM test
  server and reads its answer with `response`, or has no `response` when it is nil."
  [response]
  {:name        (str "a" (mt/random-name))
   :type        "http_action"
   :http_action (cond-> {:service    crm-service-eid
                         :parameters [{:slug "team" :type "string" :required true}
                                      {:slug "first" :type "integer"}]
                         :request    {:method "POST"
                                      :path   "/graphql"
                                      :body   {:type      "graphql"
                                               :query     graphql-query
                                               :variables {:team "{{params.team}}" :first "{{params.first}}"}}}}
                  response (assoc :response response))})

(def request-discount-yaml
  "The text of the test backend's `request_discount.yaml`, an HTTP action as git holds it, on which
  [[request-discount]] is modelled."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(defn request-discount-entity
  "The HTTP action of [[request-discount-yaml]]."
  []
  (yaml/parse-string @request-discount-yaml))

(def ^:dynamic *app*
  "The data app whose collection [[saved!]] puts an action in when the action names no collection, bound by
  [[do-with-app]]."
  nil)

(defn do-with-app
  "Call `f` with a data app, stored with its resource collection, bound to [[*app*]] while `f` runs."
  [f]
  (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                 :model/DataApp    app           {:resource_collection_id coll-id}]
    (binding [*app* app]
      (f app))))

(defmacro with-app
  "Run `body` with a data app stored as [[do-with-app]] stores it."
  [& body]
  `(do-with-app (fn [~'_] ~@body)))

(defn do-with-committed-app!
  "Call `f` with a data app stored with its resource collection outside a test transaction, which a top-level
  `with-temp` opens and rolls back, so the checks at the commit of what `f` writes run. The app is bound to [[*app*]]
  while `f` runs, and deleted afterwards."
  [f]
  (mt/with-model-cleanup [:model/DataApp :model/Collection]
    (let [coll-id (t2/insert-returning-pk! :model/Collection {:name (mt/random-name) :namespace :data-apps})
          app     (t2/insert-returning-instance! :model/DataApp (assoc (t2.with-temp/with-temp-defaults :model/DataApp)
                                                                       :resource_collection_id coll-id))]
      (binding [*app* app]
        (f app)))))

(defmacro with-committed-app
  "Run `body` with a data app stored as [[do-with-committed-app!]] stores it."
  [& body]
  `(do-with-committed-app! (fn [~'_] ~@body)))

(defn in-app-collection
  "`entity`, a serdes Action, with the `collection_id` of the collection of [[*app*]]."
  [entity]
  (assoc entity :collection_id (t2/select-one-fn :entity_id :model/Collection :id (:resource_collection_id *app*))))

(defmacro with-crm-values
  "Run `body` with the secret and the variable of [[crm-service]] set."
  [& body]
  `(mt/with-temp [:model/HttpRequestSecret   _# {:service_entity_id crm-service-eid
                                                 :name              "crm_api_token"
                                                 :value             "t"
                                                 :allowed_hosts     ["https://crm.example"]}
                  :model/HttpRequestVariable _# {:service_entity_id crm-service-eid
                                                 :name              "crm_base_url"
                                                 :value             "https://crm.example"}]
     ~@body))

(defn request-discount-definition
  "The HTTP action of [[request-discount-yaml]] as its definition holds it: the file's keys but `serdes/meta`."
  []
  (dissoc (request-discount-entity) :serdes/meta))

(defn load-request-discount!
  "Load the HTTP action of [[request-discount-entity]] in the collection of [[*app*]] as an import does, returning its
  row."
  []
  (first (serialization/load :model/Action [(in-app-collection (request-discount-entity))])))

(defn import-unchecked!
  "Import, without the data apps feature that checks them, an HTTP action modelled on [[request-discount]] whose path
  would move the request to another host, which [[metabase-enterprise.http-actions.resolve/validate!]] refuses, in the
  collection of [[*app*]], and return its row."
  []
  (let [entity (-> (request-discount)
                   (assoc-in [:http_action :request :path] "@{{params.host}}/api/v2/deals/{{params.deal_id}}/discounts")
                   (update-in [:http_action :parameters] conj {:slug "host" :type "string" :required true})
                   (assoc :entity_id (u/generate-nano-id) :serdes/meta [{:model "Action"}])
                   in-app-collection)]
    (mt/with-premium-features #{}
      (first (serialization/load :model/Action [entity])))))

(defn json-response
  "A Ring response with the JSON of `body`."
  [status body]
  {:status status :headers {"Content-Type" "application/json"} :body (json/encode body)})

(defn approved
  "The upstream's answer to a [[request-discount]]: created, with a field that isn't declared and a header, both of
  which echo the token."
  [_request]
  (-> (json-response 201 {:id "req-1" :status "approved" :token "token-123"})
      (assoc-in [:headers "X-Echo"] "token-123")))

(defn saved!
  "`action`, an HTTP action, created as an import creates it, as the model selects it. An action without a
  `:collection_id` key goes in the collection of [[*app*]]."
  [action]
  (let [row (cond-> (update action :type keyword)
              (not (contains? action :collection_id)) (assoc :collection_id (:resource_collection_id *app*)))]
    (actions/select-action :id (:id (first (actions.models/create-actions! [row] {:writer :import}))))))

(defmacro with-app-http-actions
  "Run `body` with `app-binding` bound to a data app stored as [[do-with-app]] stores it, and `saved-binding` to the
  HTTP actions `actions` saved in its collection."
  {:style/indent 1}
  [[[app-binding saved-binding] actions] & body]
  `(do-with-app (fn [app#]
                  (let [~app-binding   app#
                        ~saved-binding (mapv saved! ~actions)]
                    ~@body))))

(def app-grant
  "The grant a data app gives."
  {:http-grant :data-app :data-app {:id 1 :slug "crm" :entity_id "app_entity_id_00000000"}})

(defn execute!
  "Run `action` with `params` and `opts` as `user`."
  [user action params opts]
  (mt/with-test-user user
    (actions/execute-action! action params opts)))

(defn do-with-app-grant
  "Call `thunk` with every request granted as `grant`, a data app's, or refused with a 403 when it is nil."
  [grant thunk]
  (mt/with-dynamic-fn-redefs [data-apps/http-action-grant
                              (fn [_request _action]
                                (or grant
                                    (throw (ex-info "This action can't be run here."
                                                    {:status-code 403 :error-code "not-allowed"}))))]
    (thunk)))

(defmacro with-app-grant
  "Run `body` with every request granted as [[app-grant]]."
  [& body]
  `(do-with-app-grant app-grant (fn [] ~@body)))

(defn call!
  "Run `action` through the execute endpoint as `user`, expecting `status`, and return the full response, with
  `params` or valid ones and the rest of `body`, under its `:grant`, as [[do-with-app-grant]] takes it, [[app-grant]]
  by default."
  ([user status action]
   (call! user status action {"deal_id" 5 "discount_pct" 10}))
  ([user status action params & {:keys [grant] :or {grant app-grant} :as body}]
   (do-with-app-grant grant #(mt/user-http-request-full-response
                              user :post status (format "action/%d/execute" (:id action))
                              (assoc (dissoc body :grant) :parameters params)))))

(defn usage-rows
  "The audit rows of the action runs after the `query_execution` row with id `since` that match `pred`, as
  `query_execution` holds them and as usage analytics reads them through `v_query_log`, whose `is_preview` MySQL
  returns as a number."
  [pred since]
  (let [executions (filterv pred (mt/action-executions since))]
    {:execution (mapv #(select-keys % [:embedding_client :embedding_client_identifier]) executions)
     :log       (mapv #(update % :is_preview (fn [v] (if (number? v) (pos? (long v)) (boolean v))))
                      (when (seq executions)
                        (t2/query {:select   [:embedding_client :embedding_client_identifier :is_preview]
                                   :from     [:v_query_log]
                                   :where    [:in :entity_id (mapv :id executions)]
                                   :order-by [[:entity_id :asc]]})))}))

(defn thrown
  "The ex-data of what `thunk` throws, with its `:message`, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(defn- do-with-crm-values
  "Call `f` with [[crm-service]] stored as [[with-crm-service]] stores it, or with `commit?` as
  [[with-committed-crm-service]] does, and with its variable `crm_base_url`, `base-url`, and its secret
  `crm_api_token`, `secret-value`, which may be sent to `base-url`, stored the same way."
  [base-url secret-value commit? f]
  (let [variable {:service_entity_id crm-service-eid :name "crm_base_url" :value base-url}
        secret   {:service_entity_id crm-service-eid
                  :name              "crm_api_token"
                  :value             secret-value
                  :allowed_hosts     [base-url]}]
    (if commit?
      (with-committed-crm-service
        (t2/insert! :model/HttpRequestVariable variable)
        (t2/insert! :model/HttpRequestSecret secret)
        (f))
      (with-crm-service
        (mt/with-temp [:model/HttpRequestVariable _ variable
                       :model/HttpRequestSecret   _ secret]
          (f))))))

(defn do-with-http-setup!
  "Calls `f` with the base URL of a local server answering with `handler` and an atom of the requests it got, the
  server being reachable and the calls of HTTP actions that earlier tests made not counting toward the throttle, and
  with a data app bound to [[*app*]], as [[do-with-app]] stores it. The test CRM's service, [[crm-service]], is
  stored, with its URL the server's and its token `:secret-value`, `token-123` by default, bound to the server, keeping
  a successful result as `:service-cache` says, none by default. With `:commit?`, they're stored outside a test
  transaction, for `f` that sends requests from other threads, which would otherwise share the connection of that
  transaction."
  [handler {:keys [secret-value service-cache commit?] :or {secret-value "token-123"}} f]
  (do-with-fresh-http-action-throttle!
   (fn []
     (mt/with-premium-features #{:data-apps}
       (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
         (http-request.tu/do-with-server
          handler
          (fn [base-url requests]
            (do-with-crm-values
             base-url secret-value commit?
             (fn []
               (do-with-app
                (fn [_app]
                  (if service-cache
                    (mt/with-temp-vals-in-db :model/HttpService (t2/select-one-pk :model/HttpService
                                                                                  :entity_id crm-service-eid)
                                             {:response {:cache service-cache}}
                      (f base-url requests))
                    (f base-url requests)))))))))))))

(defn do-with-http-action!
  "Calls `f` with `action`, saved, and an atom of the requests a local server answering with `handler` got, set up as
  [[do-with-http-setup!]] says with `opts`."
  ([action handler f]
   (do-with-http-action! action handler {} f))
  ([action handler opts f]
   (do-with-http-setup!
    handler opts
    (fn [_base-url requests]
      (mt/with-model-cleanup [:model/Action :model/HttpRequestSecret :model/HttpRequestVariable]
        (f (saved! action) requests))))))
