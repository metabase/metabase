(ns metabase-enterprise.http-actions.run-test
  "Running the definition of an HTTP action in a data app's dev preview, without saving it."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.http-actions.execute :as http-actions.execute]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private params
  {"deal_id" 5 "discount_pct" 10})

(def ^:private preview-slug
  "The slug of the app a dev preview previews, which no app on the instance has."
  "app-not-on-instance")

(def ^:private preview
  "The headers of the dev preview of an app that isn't on the instance."
  (data-apps.tu/preview-headers preview-slug))

(defn- run
  "The response to a run of `definition` with `parameters` and the other body keys `more`, sent with `api-key` and
  `headers`, expecting `status`."
  ([api-key headers status definition parameters]
   (run api-key headers status definition parameters {}))
  ([api-key headers status definition parameters more]
   (client/client-full-response :post status "ee/http-action/run"
                                {:request-options {:headers (assoc headers "x-api-key" api-key)}}
                                (merge {:definition definition :parameters parameters} more))))

(defn- execute!
  "The response to a run of the saved action with the entity id `eid` through the app whose collection holds it,
  [[actions-rest.tu/*app*]], with `parameters` and the other body keys `more`, sent with `api-key`, expecting
  `status`."
  ([api-key status eid parameters]
   (execute! api-key status eid parameters {}))
  ([api-key status eid parameters more]
   (client/client-full-response :post status (format "action/%s/execute" eid)
                                {:request-options {:headers (assoc (data-apps.tu/app-headers (:slug actions-rest.tu/*app*))
                                                                   "x-api-key" api-key)}}
                                (merge {:parameters parameters} more))))

(defn- answer
  "What a client reads of `response`."
  [response]
  (select-keys response [:status :body]))

(defn- import-definition!
  "Import the action that `definition` defines, in the collection of [[actions-rest.tu/*app*]], as a pull of its file
  does."
  [definition]
  (serialization/load :model/Action [(-> (assoc definition :serdes/meta [{:model "Action"}])
                                         actions-rest.tu/in-app-collection)]))

(defn- do-with-admin-key!
  "Call `f` with an admin's API key and the requests that the test CRM, answering with `handler` as
  [[actions-rest.tu/do-with-http-setup!]] sets it up with `opts`, got, deleting the actions `f` imports afterwards."
  [handler opts f]
  (actions-rest.tu/do-with-http-setup!
   handler opts
   (fn [_base-url requests]
     (data-apps.tu/do-with-admin-api-key!
      (fn [api-key _key-user-id]
        (mt/with-model-cleanup [:model/Action]
          (f api-key requests)))))))

(deftest run-answers-what-execute-answers-test
  (do-with-admin-key!
   actions-rest.tu/approved {}
   (fn [api-key _requests]
     (let [definition (actions-rest.tu/request-discount-definition)]
       (import-definition! definition)
       (doseq [[case-name status parameters] [["a result" 200 params]
                                              ["invalid parameters" 400 (assoc params "discount_pct" 60)]]]
         (testing (str case-name ": the same status and body as a run of the imported action")
           (is (= (answer (execute! api-key status (:entity_id definition) parameters))
                  (answer (run api-key preview status definition parameters))))))
       (snowplow-test/with-fake-snowplow-collector
         (run api-key preview 200 definition params)
         (testing "a run sends the Snowplow event of a dev preview's run, of no saved action"
           (let [[data :as events] (filterv #(= "action_executed" (get % "event"))
                                            (map :data (snowplow-test/pop-event-data-and-user-id!)))]
             (is (= [{"event" "action_executed" "source" "dev_preview" "type" "http_action"}] events))
             (is (nil? (snowplow-test/schema-violation :snowplow/action data))))))))))

(deftest run-request-context-test
  (actions-rest.tu/do-with-http-setup!
   actions-rest.tu/approved {}
   (fn [_base-url requests]
     (data-apps.tu/do-with-admin-api-key!
      (fn [api-key key-user-id]
        (let [definition (assoc-in (actions-rest.tu/request-discount-definition)
                                   [:http_action :request :body :content :app]
                                   {:slug "{{app.slug}}" :entity_id "{{app.entity_id}}"})
              client-id  (str (random-uuid))
              ;; the headers the dev server's relay adds, and a request id
              headers    (assoc preview "x-metabase-embedded-preview" "true" "x-metabase-request-id" client-id)
              since      (mt/latest-query-execution-id)]
          (dotimes [_ 2]
            (run api-key headers 200 definition params))
          (testing "each run is recorded as a preview of its app, of no saved action, which usage analytics leaves out"
            (is (= {:execution (repeat 2 {:embedding_client            "data-app-preview"
                                          :embedding_client_identifier preview-slug})
                    :log       (repeat 2 {:embedding_client            "data-app-preview"
                                          :embedding_client_identifier preview-slug
                                          :is_preview                  true})}
                   (actions-rest.tu/usage-rows #(and (= key-user-id (:executor_id %)) (nil? (:action_id %))) since))))
          (let [bodies (map (comp json/decode :body) @requests)]
            (testing "the user placeholders name the key's user"
              (is (= [key-user-id key-user-id] (map #(get-in % ["requested_by" "id"]) bodies))))
            (testing "{{app.slug}} is the preview's slug, and {{app.entity_id}} has no value, as the app needn't exist"
              (is (= [{"slug" preview-slug} {"slug" preview-slug}] (map #(get % "app") bodies)))))
          (testing "each run gets a fresh request id, whatever the request id header"
            (let [sent (map #(get-in % [:headers "x-idempotency-key"]) @requests)]
              (is (= 2 (count (distinct sent))))
              (is (not-any? #{(http-actions.execute/request-id key-user-id client-id)} sent))))))))))

(def ^:private cache-headers ["Cache-Status" "X-Metabase-Result-Age" "X-Metabase-Result-TTL"])

(defn- read-deal-definition
  "The definition of an action that reads a deal from the test CRM, keeping a result for as long as its service does."
  []
  {:entity_id   (u/generate-nano-id)
   :name        "readDeal"
   :type        "http_action"
   :http_action {:service    actions-rest.tu/crm-service-eid
                 :parameters [{:slug "deal_id" :type "integer" :required true}]
                 :request    {:method "GET" :path "/api/v2/deals/{{params.deal_id}}"}
                 :response   {:result {:name "string"}}}})

(deftest run-skips-cache-test
  (do-with-admin-key!
   (constantly (actions-rest.tu/json-response 200 {:name "Acme"})) {:service-cache {:ttl_seconds 60}}
   (fn [api-key requests]
     (let [definition (read-deal-definition)
           responses  (doall (repeatedly 2 #(run api-key preview 200 definition {"deal_id" 5})))]
       (testing "a definition whose service keeps a result reaches the upstream on every run"
         (is (= [{:name "Acme"} {:name "Acme"}] (map :body responses)))
         (is (= 2 (count @requests))))
       (testing "and answers no header of the result cache"
         (is (= [] (for [response responses
                         header   cache-headers
                         :when    (get-in response [:headers header])]
                     header))))))))

(deftest run-read-test
  (do-with-admin-key!
   (constantly (actions-rest.tu/json-response 200 {:name "Acme"})) {:service-cache {:ttl_seconds 60}}
   (fn [api-key requests]
     (let [cached   (read-deal-definition)
           uncached (assoc-in (read-deal-definition) [:http_action :response :cache] false)
           read     {:read true}]
       (run! import-definition! [cached uncached])
       (testing "a read hook's run answers what its read of the imported action answers"
         (is (= (answer (execute! api-key 200 (:entity_id cached) {"deal_id" 5} read))
                (answer (run api-key preview 200 cached {"deal_id" 5} read))))
         (is (=? {:body {:error-code "not-cacheable"}} (run api-key preview 400 uncached {"deal_id" 5} read)))
         (is (= (answer (execute! api-key 400 (:entity_id uncached) {"deal_id" 5} read))
                (answer (run api-key preview 400 uncached {"deal_id" 5} read)))))
       (testing "and a read of a definition that keeps no result sends nothing"
         (is (= 2 (count @requests))))))))

(deftest run-shares-hold-test
  (do-with-admin-key!
   (constantly (assoc-in (actions-rest.tu/json-response 429 {}) [:headers "Retry-After"] "5")) {}
   (fn [api-key requests]
     (let [definition (actions-rest.tu/request-discount-definition)]
       (import-definition! definition)
       (run api-key preview 429 definition params)
       (testing "an upstream's 429 to a run holds back the saved action with the definition's entity id"
         (is (=? {:headers {"Retry-After" #"\d+"} :body {:error-code "too-many-requests"}}
                 (execute! api-key 429 (:entity_id definition) params)))
         (is (= 1 (count @requests))))
       (testing "and the runs of the definition after it"
         (run api-key preview 429 definition params)
         (is (= 1 (count @requests))))))))

(deftest run-refused-test
  (do-with-admin-key!
   actions-rest.tu/approved {}
   (fn [admin-key requests]
     (let [body {:definition (actions-rest.tu/request-discount-definition) :parameters params}
           path "ee/http-action/run"]
       (testing "for a regular user's session, in a dev preview or not"
         (mt/user-http-request :rasta :post 403 path {:request-options {:headers preview}} body)
         (mt/user-http-request :rasta :post 403 path body))
       (testing "for an admin's session, which isn't a dev preview's key, with the dev-preview headers or without"
         (is (=? {:error-code "not-allowed"}
                 (mt/user-http-request :crowberto :post 403 path {:request-options {:headers preview}} body)))
         (is (=? {:error-code "not-allowed"} (mt/user-http-request :crowberto :post 403 path body))))
       (testing "for an admin's API key outside a dev preview"
         (is (=? {:body {:error-code "not-allowed"}}
                 (run admin-key (data-apps.tu/app-headers "app-not-on-instance") 403 (:definition body) params)))
         (is (=? {:body {:error-code "not-allowed"}} (run admin-key {} 403 (:definition body) params))))
       (testing "for a non-admin's API key in a dev preview"
         (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
           (data-apps.tu/do-with-api-key!
            group-id
            (fn [user-key _key-user-id]
              (run user-key preview 403 (:definition body) params)))))
       (testing "without the data apps feature"
         (mt/with-premium-features #{}
           (run admin-key preview 402 (:definition body) params))))
     (is (empty? @requests)))))

(deftest run-unset-value-test
  (do-with-admin-key!
   actions-rest.tu/approved {}
   (fn [api-key requests]
     (let [definition (assoc-in (actions-rest.tu/request-discount-definition) [:http_action :request :headers :X-Key]
                                "{{secrets.crm_extra_token}}")
           ran        (run api-key preview 400 definition params)]
       (import-definition! definition)
       (testing "a definition that uses a secret with no value answers what a run of the imported action answers"
         (is (=? {:body {:error-code "not-configured" :message #".*crm_extra_token.*"}} ran))
         (is (= (answer (execute! api-key 400 (:entity_id definition) params)) (answer ran))))
       (is (empty? @requests))))))

(deftest run-invalid-definition-test
  (do-with-admin-key!
   actions-rest.tu/approved {}
   (fn [api-key requests]
     (testing "a definition a save refuses answers its errors"
       (is (=? {:body {:errors {:http_action.parameters #".*\{\{params\.x\}\}.*"}}}
               (run api-key preview 400
                    (assoc-in (actions-rest.tu/request-discount-definition) [:http_action :request :path]
                              "/{{params.x}}")
                    params))))
     (is (empty? @requests)))))
