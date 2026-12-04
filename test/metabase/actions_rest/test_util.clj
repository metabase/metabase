(ns metabase.actions-rest.test-util
  (:require
   [metabase.actions-rest.api :as actions-rest.api]
   [metabase.actions.core :as actions]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [ring.adapter.jetty :as jetty])
  (:import
   (org.eclipse.jetty.server Server)))

(set! *warn-on-reflection* true)

(defn do-with-fresh-http-action-throttle!
  "Call `thunk` with a new throttle on calls of HTTP actions, so the calls of earlier tests in the JVM don't count."
  [thunk]
  (with-redefs [actions-rest.api/http-action-throttle (#'actions-rest.api/new-http-action-throttle)]
    (thunk)))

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

(defn json-response
  "A Ring response with the JSON of `body`."
  [status body]
  {:status status :headers {"Content-Type" "application/json"} :body (json/encode body)})

(defn do-with-server
  "Calls `f` with the base URL of a local server that answers with `handler`, and an atom of the requests it got."
  [handler f]
  (let [requests       (atom [])
        ^Server server (jetty/run-jetty (fn [req]
                                          (swap! requests conj (update req :body slurp))
                                          (handler req))
                                        {:port 0 :join? false})]
    (try
      (f (str "http://localhost:" (.. server getURI getPort)) requests)
      (finally
        (.stop server)))))

(defn do-with-http-setup!
  "Calls `f` with the base URL of a local server answering with `handler` and an atom of the requests it got, the
  server being reachable, `crm_base_url` its URL and `crm_api_token` a secret bound to it, unless `opts` say
  `:secret? false`. The calls of HTTP actions that earlier tests made don't count toward the throttle."
  [handler {:keys [secret?] :or {secret? true}} f]
  (do-with-fresh-http-action-throttle!
   (fn []
     (mt/with-premium-features #{:data-apps}
       (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
         (do-with-server
          handler
          (fn [base-url requests]
            (mt/with-temp [:model/HttpRequestEnv    _ {:name "crm_base_url" :value base-url}
                           :model/HttpRequestSecret _ {:name          (if secret? "crm_api_token" "other_token")
                                                       :value         "token-123"
                                                       :allowed_hosts [base-url]}]
              (f base-url requests)))))))))

(defn do-with-http-action!
  "Calls `f` with `action`, saved, and an atom of the requests a local server answering with `handler` got, set up as
  [[do-with-http-setup!]] says."
  ([action handler f]
   (do-with-http-action! action handler {} f))
  ([action handler opts f]
   (do-with-http-setup!
    handler opts
    (fn [_base-url requests]
      (mt/with-model-cleanup [:model/Action]
        (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "action" action)]
          (f (actions/select-action :id id) requests)))))))
