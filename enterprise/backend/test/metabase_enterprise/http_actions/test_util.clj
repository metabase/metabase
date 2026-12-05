(ns metabase-enterprise.http-actions.test-util
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-request.test-util :as http-request.tu]
   [metabase.actions.core :as actions]
   [metabase.data-apps.core :as data-apps]
   [metabase.global-system.mutable-component :as mc]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml])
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

(defn request-discount
  "An HTTP action modelled on the test backend's `actions/request_discount.yaml`, with a hidden parameter, and a name no
  other action has."
  []
  {:name        (str "a" (mt/random-name))
   :type        "http_action"
   :http_action {:parameters [{:slug "deal_id" :type "integer" :required true}
                              {:slug "discount_pct" :type "number" :required true :min 0 :max 50}
                              {:slug "reason" :type "string"}
                              {:slug "priority" :type "enum" :values ["low" "normal" "high"] :default "normal"}
                              {:slug "source" :type "string" :hidden true :default "metabase"}]
                 :secrets    ["crm_api_token"]
                 :env        ["crm_base_url"]
                 :request    {:method  "POST"
                              :url     "{{env.crm_base_url}}/api/v2/deals/{{params.deal_id}}/discounts"
                              :headers {:Authorization     "Bearer {{secrets.crm_api_token}}"
                                        :X-Idempotency-Key "{{request.id}}"}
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

(def github-config
  "The config of the GitHub templates the tests use."
  {:owner "metabase" :repo "support"})

(defn template-action
  "An action that uses the template `template-ref` with `definition`, the rest of its `http_action_provider` map, as the
  API takes it, with a name no other action has."
  [template-ref definition]
  {:name                 (str "a" (mt/random-name))
   :type                 "http_action_provider"
   :http_action_provider (assoc definition :template template-ref)})

(def file-bug-report
  "The test backend's `actions/file_bug_report.yaml`, a template action, as the API takes it, binding its token slot to
  another secret."
  {:name                 "fileBugReport"
   :type                 "http_action_provider"
   :http_action_provider {:template   "github/create_issue"
                          :config     github-config
                          :secrets    {:github_token "github_token_support"}
                          :parameters {:title {:max_length 120}}}})

(def ^:private graphql-query
  "A GraphQL query that reads."
  "query Issues($team: String!, $first: Int) {\n  issues(team: $team, first: $first) {nodes {title}}}")

(defn graphql-action
  "An HTTP action, with a name no other action has, that sends [[graphql-query]] to the CRM test server and reads its
  answer with `response`, or has no `response` when it is nil."
  [response]
  {:name        (str "a" (mt/random-name))
   :type        "http_action"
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
                  response (assoc :response response))})

(def request-discount-yaml
  "The text of the test backend's `actions/request_discount.yaml`, an HTTP action as git holds it, on which
  [[request-discount]] is modelled."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(defn request-discount-entity
  "The HTTP action of [[request-discount-yaml]], or of the file `file-name` beside it in the test backend's `actions/`
  folder."
  ([]
   (yaml/parse-string @request-discount-yaml))
  ([file-name]
   (yaml/parse-string (slurp (io/resource (str "http_actions/" file-name))))))

(defn load-request-discount!
  "Load the HTTP action of [[request-discount-entity]] as an import does, returning its row."
  []
  (first (serialization/load :model/Action [(request-discount-entity)])))

(defn import-unchecked!
  "Import, without the data apps feature that checks them, an HTTP action modelled on [[request-discount]] whose URL
  host is a parameter, which [[metabase-enterprise.http-actions.resolve/validate!]] refuses, and return its row."
  []
  (let [entity (-> (request-discount)
                   (assoc-in [:http_action :request :url]
                             "http://{{params.host}}/api/v2/deals/{{params.deal_id}}/discounts")
                   (update-in [:http_action :parameters] conj {:slug "host" :type "string" :required true})
                   (assoc :entity_id (u/generate-nano-id) :serdes/meta [{:model "Action"}]))]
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

(defn create!
  "Create `action` through the API as an admin, expecting `status`, 200 by default."
  ([action]
   (create! action 200))
  ([action status]
   (mt/user-http-request :crowberto :post status "action" action)))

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
                              (fn [_request _action _action-id]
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

(defn thrown
  "The ex-data of what `thunk` throws, with its `:message`, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(defn do-with-http-setup!
  "Calls `f` with the base URL of a local server answering with `handler` and an atom of the requests it got, the
  server being reachable and the calls of HTTP actions that earlier tests made not counting toward the throttle. The
  env value `:env-name` holds the server's URL followed by `:env-path`, and the secret `:secret-name` holds
  `:secret-value`, bound to the server; the defaults are those [[request-discount]] uses."
  [handler {:keys [env-name env-path secret-name secret-value]
            :or   {env-name     "crm_base_url"
                   env-path     ""
                   secret-name  "crm_api_token"
                   secret-value "token-123"}} f]
  (do-with-fresh-http-action-throttle!
   (fn []
     (mt/with-premium-features #{:data-apps}
       (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
         (http-request.tu/do-with-server
          handler
          (fn [base-url requests]
            (mt/with-temp [:model/HttpRequestEnv    _ {:name env-name :value (str base-url env-path)}
                           :model/HttpRequestSecret _ {:name          secret-name
                                                       :value         secret-value
                                                       :allowed_hosts [base-url]}]
              (f base-url requests)))))))))

(defn do-with-http-action!
  "Calls `f` with `action`, saved, and an atom of the requests a local server answering with `handler` got, set up as
  [[do-with-http-setup!]] says with `opts`."
  ([action handler f]
   (do-with-http-action! action handler {} f))
  ([action handler opts f]
   (do-with-http-setup!
    handler opts
    (fn [_base-url requests]
      (mt/with-model-cleanup [:model/Action]
        (let [{:keys [id]} (create! action)]
          (f (actions/select-action :id id) requests)))))))
