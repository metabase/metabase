(ns metabase-enterprise.http-actions.test-util
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.http-request.test-util :as http-request.tu]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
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

(defn saved!
  "`action`, an HTTP action, created as an import creates it, as the model selects it."
  [action]
  (actions/select-action :id (:id (first (actions.models/create-actions! [(update action :type keyword)]
                                                                         {:writer :import})))))
