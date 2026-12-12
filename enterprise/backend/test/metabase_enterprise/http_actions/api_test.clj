(ns metabase-enterprise.http-actions.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase.actions.core :as actions]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.app-db.core :as mdb]
   [metabase.dashboards.models.dashboard-card :as dashboard-card]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk] (actions-rest.tu/with-crm-service (thunk))))

(def ^:private params
  {:deal_id 5 :discount_pct 10})

(defn- draft
  "[[actions-rest.tu/request-discount]] as the editor sends a draft: its type and definition."
  []
  (select-keys (actions-rest.tu/request-discount) [:type :http_action]))

(defn- test-run [user status body & request-options]
  (apply mt/user-http-request user :post status "ee/http-action/test" (concat request-options [body])))

(deftest test-draft-test
  (testing "a draft runs: the request as sent, the raw response and the result, with the secret masked"
    (actions-rest.tu/do-with-http-setup!
     actions-rest.tu/approved {}
     (fn [base-url requests]
       (let [action-count (t2/count :model/Action)
             run          (test-run :crowberto 200 {:action (draft) :parameters params})]
         (is (=? {:request  {:method  "POST"
                             :url     (str base-url "/api/v2/deals/5/discounts")
                             :headers {:Authorization     "Bearer ***"
                                       :X-Idempotency-Key string?
                                       :Content-Type      "application/json"}
                             :body         {:discount 10 :priority "normal" :source "metabase"
                                            :requested_by {:id (mt/user->id :crowberto) :email "crowberto@metabase.com"}}
                             :content_type "application/json"}
                  :response {:status       201
                             :headers      {:Content-Type #"application/json.*" :X-Echo "***"}
                             :body         {:id "req-1" :status "approved" :token "***"}
                             :content_type "application/json"
                             :truncated    false}
                  :result   {:request_id "req-1" :status "approved"}}
                 run))
         (is (not (contains? run :error)))
         (testing "the upstream got the real secret"
           (is (= "Bearer token-123" (get-in (last @requests) [:headers "authorization"]))))
         (testing "nothing is saved"
           (is (= action-count (t2/count :model/Action)))))))))

(deftest test-upstream-error-test
  (testing "an upstream failure is a 200 with the request, the raw response and the error, all masked"
    (actions-rest.tu/do-with-http-setup!
     (constantly (actions-rest.tu/json-response 422 {:error {:message "Too large for token-123"}})) {}
     (fn [_base-url _requests]
       (let [run (test-run :crowberto 200 {:action (draft) :parameters params})]
         (is (=? {:request  {:headers {:Authorization "Bearer ***"}}
                  :response {:status 422}
                  :error    {:message "Too large for ***" :error-code "upstream-rejected"}}
                 run))
         (is (not (str/includes? (json/encode (:response run)) "token-123")))
         (is (not (contains? run :result))))))))

(deftest test-response-body-test
  (testing "a whole body of a JSON media type comes as JSON; any other comes as text, with its media type"
    (doseq [[case-name response expected]
            [["JSON"
              (actions-rest.tu/json-response 201 {:n 12})
              {:body {:n 12} :content_type "application/json"}]
             ["JSON null"
              {:status 201 :headers {"Content-Type" "application/json"} :body "null"}
              {:body nil :content_type "application/json"}]
             ["a +json media type, with parameters"
              {:status 201 :headers {"Content-Type" "Application/Problem+JSON; charset=utf-8"} :body "{\"title\":\"t\"}"}
              {:body {:title "t"} :content_type "application/json"}]
             ["HTML"
              {:status 201 :headers {"Content-Type" "text/html; charset=utf-8"} :body "<p>Hi</p>"}
              {:body "<p>Hi</p>" :content_type "text/html"}]
             ["JSON text under another media type"
              {:status 201 :headers {"Content-Type" "text/plain"} :body "{\"n\":12}"}
              {:body "{\"n\":12}" :content_type "text/plain"}]
             ["JSON that doesn't parse"
              {:status 201 :headers {"Content-Type" "application/json"} :body "{\"n\":"}
              {:body "{\"n\":" :content_type "text/plain"}]
             ["JSON with more after it"
              {:status 201 :headers {"Content-Type" "application/json"} :body "{\"n\":1} {\"n\":2}"}
              {:body "{\"n\":1} {\"n\":2}" :content_type "text/plain"}]
             ["a secret in a key that escapes it"
              {:status 201 :headers {"Content-Type" "application/json"} :body "{\"\\u0074oken-123\":1}"}
              {:body {:*** 1} :content_type "application/json"}]
             ["no media type"
              {:status 201 :body "ok"}
              {:body "ok" :content_type nil}]]]
      (testing case-name
        (actions-rest.tu/do-with-http-setup!
         (constantly response) {}
         (fn [_base-url _requests]
           (is (= expected (select-keys (:response (test-run :crowberto 200 {:action (draft) :parameters params}))
                                        [:body :content_type])))))))))

(deftest test-cut-or-masked-json-body-test
  (testing "JSON cut at the cap, as text"
    (actions-rest.tu/do-with-http-setup!
     (constantly (actions-rest.tu/json-response 201 {:s (apply str (repeat (* 3 1024 1024) "a"))})) {}
     (fn [_base-url _requests]
       (let [{:keys [body] :as response} (:response (test-run :crowberto 200 {:action (draft) :parameters params}))]
         (is (=? {:content_type "text/plain" :truncated true} response))
         (is (str/starts-with? body "{\"s\":\"aaa"))))))
  (testing "a secret in a number, which masking leaves as text"
    (actions-rest.tu/do-with-http-setup!
     (constantly (actions-rest.tu/json-response 201 {:n 12345})) {:secret-value "12345"}
     (fn [_base-url _requests]
       (is (= {:body "{\"n\":***}" :content_type "text/plain"}
              (select-keys (:response (test-run :crowberto 200 {:action (draft) :parameters params}))
                           [:body :content_type])))))))

(deftest test-request-body-test
  (testing "a request without a body has no media type, and a text body its own"
    (actions-rest.tu/do-with-http-setup!
     (constantly (actions-rest.tu/json-response 201 {})) {}
     (fn [_base-url _requests]
       (doseq [[case-name body expected] [["no body" nil {:body nil :content_type nil}]
                                          ["a text body" {:type "text" :content "Hi"}
                                           {:body "Hi" :content_type "text/plain"}]]]
         (testing case-name
           (is (= expected
                  (select-keys (:request (test-run :crowberto 200
                                                   {:action     (update-in (draft) [:http_action :request]
                                                                           #(if body (assoc % :body body) (dissoc % :body)))
                                                    :parameters params}))
                               [:body :content_type])))))))))

(deftest test-before-the-request-test
  (testing "what stops the request from being built is an error of the endpoint, and nothing is sent"
    (actions-rest.tu/do-with-http-setup!
     actions-rest.tu/approved {}
     (fn [_base-url requests]
       (testing "invalid parameters"
         (is (=? {:error-code "invalid-parameters" :errors {:discount_pct string?}}
                 (test-run :crowberto 400 {:action (draft) :parameters (assoc params :discount_pct 60)}))))
       (testing "an invalid draft, which needs no name"
         (let [errors (:errors (test-run :crowberto 400 {:action (assoc-in (draft) [:http_action :request :path]
                                                                           "/{{params.nope}}")
                                                         :parameters params}))]
           (is (=? {:http_action.parameters string?} errors))
           (is (not (contains? errors :name)))))
       (testing "a secret that isn't set"
         (is (=? {:error-code "not-configured" :message #".*crm_extra_token.*"}
                 (test-run :crowberto 400 {:action     (assoc-in (draft) [:http_action :request :headers :X-Key]
                                                                 "{{secrets.crm_extra_token}}")
                                           :parameters params}))))
       (is (empty? @requests))))))

(deftest test-request-shape-test
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) actions-rest.tu/approved
   (fn [action requests]
     (testing "a saved action or a draft, not neither nor both"
       (doseq [body [{:parameters params}
                     {:action_id (:id action) :action (draft) :parameters params}]]
         (is (= "Give either action_id or action, not both." (test-run :crowberto 400 body)))))
     (testing "an action that isn't an HTTP action"
       (mt/with-temp [:model/Action {other-id :id} {:type :implicit :name "Create venue"}
                      :model/ImplicitAction _ {:action_id other-id :kind "row/create" :table_id (mt/id :venues)}]
         (test-run :crowberto 400 {:action_id other-id})))
     (testing "an action that doesn't exist"
       (test-run :crowberto 404 {:action_id Integer/MAX_VALUE}))
     (is (empty? @requests)))))

(defn- generate-service [status contents]
  (mt/user-http-request :crowberto :post status "ee/http-action/generate-service" {:contents contents}))

(defn- crm-service-entity
  "The test CRM's service as a pull reads its file."
  []
  (serialization/parse-entity-yaml @actions-rest.tu/crm-service-yaml))

(deftest generate-service-test
  (mt/with-premium-features #{:data-apps}
    (testing "the file remote sync writes for the service once a pull reads its hand-written file, at its path"
      (is (= {:path     "services/crm.yaml"
              :contents (serialization/entity-yaml
                         (first (serialization/export-batch
                                 :model/HttpService
                                 (t2/select (into [:model/HttpService] (serialization/columns :model/HttpService))
                                            :entity_id actions-rest.tu/crm-service-eid))))}
             (generate-service 200 @actions-rest.tu/crm-service-yaml))))))

(deftest generate-service-breaks-actions-test
  (mt/with-premium-features #{:data-apps}
    (let [put-definition {:service actions-rest.tu/crm-service-eid :request {:method "PUT" :path "/deals/1"}}]
      (mt/with-temp [:model/Action {put-eid :entity_id}      {:type        :http_action
                                                              :name        "updateDeal"
                                                              :http_action put-definition}
                     :model/Action {archived-eid :entity_id} {:type        :http_action
                                                              :name        "archivedUpdate"
                                                              :archived    true
                                                              :http_action put-definition}
                     :model/Action {get-eid :entity_id}      {:type        :http_action
                                                              :name        "readDeal"
                                                              :http_action (assoc-in put-definition
                                                                                     [:request :method] "GET")}]
        (let [cached (serialization/entity-yaml (assoc-in (crm-service-entity) [:response :cache :ttl_seconds] 60))
              errors (:errors (generate-service 400 cached))]
          (testing "a service that keeps results refuses the actions that call it and write, naming each"
            (is (=? {(keyword put-eid) #"updateDeal: .*response\.cache.*"} errors)))
          (testing "but for an archived one, and one that reads"
            (is (= [(keyword put-eid)] (keys errors)))
            (is (not-any? #{(keyword archived-eid) (keyword get-eid)} (keys errors)))))))))

(deftest generate-service-new-test
  (mt/with-premium-features #{:data-apps}
    (let [entity    (assoc (crm-service-entity) :entity_id "newservicehttpaction1" :name "New CRM")
          generated (generate-service 200 (serialization/entity-yaml entity))]
      (testing "a service that no action calls, which the instance doesn't have yet, gets its file"
        (is (= "services/new_crm.yaml" (:path generated)))
        (is (= (dissoc entity :serdes/meta)
               (dissoc (serialization/parse-entity-yaml (:contents generated)) :serdes/meta))))
      (testing "and isn't saved"
        (is (not (t2/exists? :model/HttpService :entity_id "newservicehttpaction1")))))))

(deftest generate-service-refused-test
  (mt/with-premium-features #{:data-apps}
    (testing "a service a save refuses, with its errors"
      (is (=? {:errors {:request.url string?}}
              (generate-service 400 (serialization/entity-yaml
                                     (assoc-in (crm-service-entity) [:request :url] "https://crm.example?a=1"))))))
    (testing "a key that a service's file doesn't hold"
      (generate-service 400 (serialization/entity-yaml (assoc (crm-service-entity) :builtin "crm"))))
    (testing "the file of another entity"
      (generate-service 400 (serialization/entity-yaml (actions-rest.tu/request-discount-entity))))
    (testing "text that isn't YAML"
      (generate-service 400 "name: [CRM"))))

(defn- admin-only-routes
  "Each admin-only route of the HTTP action endpoints, as `[method path body]`, one clearing the cache of `action`."
  [action]
  [[:post "ee/http-action/test" {:action (draft) :parameters params}]
   [:post (format "ee/http-action/%d/cache/invalidate" (:id action)) {}]
   [:post "ee/http-action/generate-service" {:contents @actions-rest.tu/crm-service-yaml}]])

(deftest admin-only-routes-refused-test
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) actions-rest.tu/approved
   (fn [action requests]
     (doseq [[method path body] (admin-only-routes action)]
       (testing (str method " " path)
         (testing "for a non-admin"
           (mt/user-http-request :rasta method 403 path body))
         (testing "for a request a data app sends, even an admin's"
           (mt/user-http-request :crowberto method 403 path
                                 {:request-options {:headers {"x-metabase-client" "data-app"}}} body))
         (testing "without the data apps feature"
           (mt/with-premium-features #{}
             (mt/user-http-request :crowberto method 402 path body)
             (testing "to a non-admin too, as every /api/ee/ route checks the feature first"
               (mt/user-http-request :rasta method 402 path body))))))
     (is (empty? @requests))
     (is (nil? (t2/select-one-fn :cache_invalidated_at :model/Action :id (:id action)))))))

(defn- action-events!
  "The data of the action events the fake collector got since the last call, which clears it."
  []
  (filterv #(str/starts-with? (get % "event") "action_") (map :data (snowplow-test/pop-event-data-and-user-id!))))

(deftest snowplow-test
  (testing "running an HTTP action sends an event its schema accepts"
    (actions-rest.tu/do-with-http-action!
     (actions-rest.tu/request-discount) actions-rest.tu/approved
     (fn [action _requests]
       (snowplow-test/with-fake-snowplow-collector
         (testing "from a data app, for a call that fails after it too"
           (actions-rest.tu/call! :rasta 200 action)
           (actions-rest.tu/call! :rasta 400 action {"deal_id" "five"})
           (let [[data :as events] (action-events!)]
             (is (= (repeat 2 {"event"     "action_executed"
                               "source"    "data_app"
                               "type"      "http_action"
                               "action_id" (:id action)})
                    events))
             (is (nil? (snowplow-test/schema-violation :snowplow/action data)))))
         (testing "from the test of a saved action, and of a draft, which has no id"
           (test-run :crowberto 200 {:action_id (:id action) :parameters params})
           (test-run :crowberto 200 {:action (draft) :parameters params})
           (let [[saved drafted :as events] (action-events!)]
             (is (= [{"event" "action_executed" "source" "admin_test" "type" "http_action" "action_id" (:id action)}
                     {"event" "action_executed" "source" "admin_test" "type" "http_action"}]
                    events))
             (is (nil? (snowplow-test/schema-violation :snowplow/action saved)))
             (is (nil? (snowplow-test/schema-violation :snowplow/action drafted)))))))))
  (testing "the action schema accepts every action type"
    (doseq [action-type ["implicit" "query" "http_action"]]
      (is (nil? (snowplow-test/schema-violation :snowplow/action
                                                {"event" "action_created" "type" action-type "action_id" 1}))))))

(defn- dashcard
  [action-id]
  {:id -1 :size_x 4 :size_y 4 :row 0 :col 0 :card_id nil :action_id action-id})

(deftest dashcard-save-refused-test
  (testing "a dashcard can't hold an HTTP action, which runs only in data apps"
    (actions-rest.tu/do-with-http-action!
     (actions-rest.tu/request-discount) actions-rest.tu/approved
     (fn [action _requests]
       (mt/with-temp [:model/Dashboard     {dashboard-id :id}           {}
                      :model/Action        {implicit-id :id}            {:type :implicit :name "Create venue"}
                      :model/ImplicitAction _                           {:action_id implicit-id :kind "row/create"
                                                                         :table_id  (mt/id :venues)}
                      :model/DashboardCard {dashcard-id :id :as stored} {:dashboard_id dashboard-id
                                                                         :action_id    implicit-id}]
         (let [path (str "dashboard/" dashboard-id)]
           (testing "when added"
             (is (=? #".*HTTP action.*"
                     (mt/user-http-request :crowberto :put 400 path
                                           {:dashcards [(select-keys stored [:id :size_x :size_y :row :col :action_id])
                                                        (dashcard (:id action))]
                                            :tabs      []}))))
           (testing "when an existing dashcard is pointed at one"
             (mt/user-http-request :crowberto :put 400 path
                                   {:dashcards [(assoc (dashcard (:id action)) :id dashcard-id)] :tabs []}))
           (is (= [implicit-id] (t2/select-fn-vec :action_id :model/DashboardCard :dashboard_id dashboard-id)))
           (testing "when imported"
             (is (=? {:status-code 400}
                     (try
                       (dashboard-card/create-dashboard-cards! [{:dashboard_id dashboard-id :action_id (:id action)
                                                                 :row 0 :col 0 :size_x 4 :size_y 4}]
                                                               {:writer :import})
                       nil
                       (catch ExceptionInfo e
                         (ex-data e))))))
           (testing "while other actions still go on dashcards"
             (mt/user-http-request :crowberto :put 200 path {:dashcards [(dashcard implicit-id)] :tabs []}))))))))

(deftest dependencies-test
  (testing "an HTTP action depends on its service only, not on the secrets and env values it names"
    (actions-rest.tu/do-with-http-action!
     (actions-rest.tu/request-discount) actions-rest.tu/approved
     (fn [action _requests]
       (let [{:keys [hydrate] :as spec} (dependencies/entity-spec :action)
             hydrated                   (first (hydrate [(actions/select-action :id (:id action))]))]
         (is (= {:http-action-service #{(t2/select-one-pk :model/HttpService :entity_id actions-rest.tu/crm-service-eid)}}
                ((:dependencies spec) hydrated))))))))

(defn- invalidate-cache
  "The answer to `user`'s request to clear the result cache of the action with `id`, its id or entity id."
  [user status id & request-options]
  (apply mt/user-http-request user :post status (format "ee/http-action/%s/cache/invalidate" id) request-options))

(defn- answered-at
  "The `cache_invalidated_at` of the API answer `response`, as an instant."
  [response]
  (t/instant (t/offset-date-time (:cache_invalidated_at response))))

(defn- cache-invalidated-at
  "When the result cache of the action with `id` was last cleared, as an instant, or nil."
  [id]
  (some-> (t2/select-one-fn :cache_invalidated_at :model/Action :id id) t/instant))

(deftest invalidate-cache-endpoint-test
  (mt/with-premium-features #{:data-apps}
    ;; a past update time, since the test's transaction would give a write through the model the same `now()`
    (mt/with-temp [:model/Action {id :id eid :entity_id} (assoc (actions-rest.tu/request-discount)
                                                                :updated_at (t/offset-date-time "2026-01-01T00:00:00Z"))
                   :model/Action {query-id :id}          {:type :query :name "Query action"}]
      (let [updated-at (t2/select-one-fn :updated_at :model/Action :id id)]
        (testing "a superuser's clear sets the time to now and answers it"
          (let [before   (t/instant)
                response (volatile! nil)
                topics   (events.tu/published-topics! #(vreset! response (invalidate-cache :crowberto 200 id)))
                cleared  (answered-at @response)]
            (is (= [:cache_invalidated_at] (keys @response)))
            (is (not (t/before? cleared (t/minus before (t/millis 1)))))
            (is (not (t/after? cleared (t/instant))))
            (is (= cleared (cache-invalidated-at id)))
            (testing "as runtime state: the action's update time stays and no update event is published"
              (is (= updated-at (t2/select-one-fn :updated_at :model/Action :id id)))
              (is (not (some #{:event/action-update} topics))))
            (testing "a later clear, by entity id, moves it forward"
              (let [later (answered-at (invalidate-cache :crowberto 200 eid))]
                (is (t/after? later cleared))
                (is (= later (cache-invalidated-at id)))))))
        (testing "the action shows when its cache was last cleared"
          (is (= (cache-invalidated-at id) (answered-at (mt/user-http-request :crowberto :get 200 (str "action/" id))))))
        (testing "only for an HTTP action"
          (invalidate-cache :crowberto 404 query-id)
          (is (nil? (cache-invalidated-at query-id))))
        (testing "only for an action that exists"
          (invalidate-cache :crowberto 404 Integer/MAX_VALUE))
        (testing "an instance where remote sync keeps HTTP actions read-only still clears, as the time isn't synced"
          (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
            (is (false? (:can_write (mt/user-http-request :crowberto :get 200 (str "action/" id)))))
            (invalidate-cache :crowberto 200 id)))))))

(deftest invalidate-cache-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:data-apps}
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/Action {id :id} (actions-rest.tu/request-discount)]
          (testing "the main app finds no action of another worktree to clear"
            (invalidate-cache :crowberto 404 id)
            (is (nil? (cache-invalidated-at id))))
          (testing "a request in the worktree clears it there"
            (invalidate-cache :crowberto 200 id (worktree.tu/worktree-request-options worktree-id))
            (is (some? (cache-invalidated-at id)))))))))
