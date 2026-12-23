(ns metabase-enterprise.http-actions.test-util
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.http-request.test-util :as http-request.tu]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.yaml :as yaml]
   [potemkin :as p]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(p/import-vars
 [http-request.tu
  thrown])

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

(def request-discount-yaml
  "The text of the test backend's `request_discount.yaml`, an HTTP action as git holds it, on which
  [[request-discount]] is modelled."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(defn request-discount-entity
  "The HTTP action of [[request-discount-yaml]]."
  []
  (yaml/parse-string @request-discount-yaml))

(defn load-request-discount!
  "Load the HTTP action of [[request-discount-entity]] as an import does, returning its row."
  []
  (first (serialization/load :model/Action [(request-discount-entity)])))

(defn import-unchecked!
  "Import, without the data apps feature that checks them, an HTTP action modelled on [[request-discount]] whose path
  would move the request to another host, which [[metabase-enterprise.http-actions.resolve/validate!]] refuses, and
  return its row."
  []
  (let [entity (-> (request-discount)
                   (assoc-in [:http_action :request :path] "@{{params.host}}/api/v2/deals/{{params.deal_id}}/discounts")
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

(defn saved!
  "`action`, an HTTP action, created as an import creates it, as the model selects it."
  [action]
  (actions/select-action :id (:id (first (actions.models/create-actions! [(update action :type keyword)]
                                                                         {:writer :import})))))

(def admin-grant
  "The grant the admin test gives."
  {:http-grant :admin-test})

(defn execute!
  "Run `action` with `params` and `opts` as `user`."
  [user action params opts]
  (mt/with-test-user user
    (actions/execute-action! action params opts)))

(defn- do-with-crm-values
  "Call `f` with [[crm-service]] stored as [[with-crm-service]] stores it, and with its variable `crm_base_url`,
  `base-url`, and its secret `crm_api_token`, `secret-value`, which may be sent to `base-url`."
  [base-url secret-value f]
  (let [variable {:service_entity_id crm-service-eid :name "crm_base_url" :value base-url}
        secret   {:service_entity_id crm-service-eid
                  :name              "crm_api_token"
                  :value             secret-value
                  :allowed_hosts     [base-url]}]
    (with-crm-service
      (mt/with-temp [:model/HttpRequestVariable _ variable
                     :model/HttpRequestSecret   _ secret]
        (f)))))

(defn do-with-http-setup!
  "Calls `f` with the base URL of a local server answering with `handler` and an atom of the requests it got, the
  server being reachable. The test CRM's service, [[crm-service]], is stored, with its URL the server's and its token
  `:secret-value`, `token-123` by default, bound to the server."
  [handler {:keys [secret-value] :or {secret-value "token-123"}} f]
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
      (http-request.tu/do-with-server
       handler
       (fn [base-url requests]
         (do-with-crm-values
          base-url secret-value
          (fn []
            (f base-url requests))))))))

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
