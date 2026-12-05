(ns ^:synchronized metabase-enterprise.http-actions.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.http-actions.execute :as http-actions.execute]
   [metabase-enterprise.http-actions.provider-test-util :as provider-tu]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu]
   [metabase.actions.core :as actions]
   [metabase.analytics.snowplow :as snowplow]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.app-db.core :as mdb]
   [metabase.dashboards.models.dashboard-card :as dashboard-card]
   [metabase.data-apps.core :as data-apps]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (com.github.erosb.jsonsKema FormatValidationPolicy JsonParser SchemaLoader Validator ValidatorConfig)))

(set! *warn-on-reflection* true)

(use-fixtures :once provider-tu/do-with-fixture-providers!)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (thunk))))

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
                             :body    string?}
                  :response {:status    201
                             :headers   {:Content-Type #"application/json.*" :X-Echo "***"}
                             :body      string?
                             :truncated false}
                  :result   {:request_id "req-1" :status "approved"}}
                 run))
         (is (not (contains? run :error)))
         (is (= {"id" "req-1" "status" "approved" "token" "***"} (json/decode (get-in run [:response :body]))))
         (testing "the upstream got the real secret"
           (is (= "Bearer token-123" (get-in (last @requests) [:headers "authorization"]))))
         (testing "nothing is saved"
           (is (= action-count (t2/count :model/Action)))))))))

(deftest test-saved-action-test
  (testing "a saved action runs by its id"
    (actions-rest.tu/do-with-http-action!
     (actions-rest.tu/request-discount) actions-rest.tu/approved
     (fn [action requests]
       (is (=? {:request  {:headers {:Authorization "Bearer ***"}}
                :response {:status 201}
                :result   {:request_id "req-1" :status "approved"}}
               (test-run :crowberto 200 {:action_id (:id action) :parameters params})))
       (is (= 1 (count @requests)))))))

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
         (is (not (str/includes? (get-in run [:response :body]) "token-123")))
         (is (not (contains? run :result))))))))

(deftest test-before-the-request-test
  (testing "what stops the request from being built is an error of the endpoint, and nothing is sent"
    (actions-rest.tu/do-with-http-setup!
     actions-rest.tu/approved {:secret-name "other_token"}
     (fn [_base-url requests]
       (testing "invalid parameters"
         (is (=? {:error-code "invalid-parameters" :errors {:discount_pct string?}}
                 (test-run :crowberto 400 {:action (draft) :parameters (assoc params :discount_pct 60)}))))
       (testing "an invalid draft, which needs no name"
         (let [errors (:errors (test-run :crowberto 400 {:action (assoc-in (draft) [:http_action :request :url]
                                                                           "{{env.crm_base_url}}/{{params.nope}}")
                                                         :parameters params}))]
           (is (=? {:http_action.parameters string?} errors))
           (is (not (contains? errors :name)))))
       (testing "a secret that isn't set"
         (is (=? {:error-code "not-configured" :message #".*crm_api_token.*"}
                 (test-run :crowberto 400 {:action (draft) :parameters params}))))
       (is (empty? @requests))))))

(deftest test-request-shape-test
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) actions-rest.tu/approved
   (fn [action requests]
     (testing "either a saved action or a draft"
       (test-run :crowberto 400 {:parameters params})
       (test-run :crowberto 400 {:action_id (:id action) :action (draft) :parameters params}))
     (testing "an action that isn't an HTTP action"
       (mt/with-temp [:model/Action {other-id :id} {:type :implicit :name "Create venue"}
                      :model/ImplicitAction _ {:action_id other-id :kind "row/create" :table_id (mt/id :venues)}]
         (test-run :crowberto 400 {:action_id other-id})))
     (testing "an action that doesn't exist"
       (test-run :crowberto 404 {:action_id Integer/MAX_VALUE}))
     (is (empty? @requests)))))

(defn- github-draft [definition]
  {:action {:type                 "http_action_provider"
            :http_action_provider (merge {:template "github/create_issue"
                                          :config   {:owner "metabase" :repo "support"}}
                                         definition)}})

(defn- admin-only-routes
  "Each admin-only route of the HTTP action endpoints, as `[method path body scope-checked-in-handler?]`: whether the
  handler itself refuses a request confined to the data-app scope, which the header check at the edge doesn't cover.
  `action` is the saved HTTP action whose cache one of them clears."
  [action]
  [[:post "ee/http-action/test" {:action (draft) :parameters params} true]
   [:post "ee/http-action/resolve" (github-draft {}) true]
   [:get "ee/http-action/template" {} true]
   [:post (format "ee/http-action/%d/cache/invalidate" (:id action)) {} true]])

(deftest admin-only-routes-refused-test
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) actions-rest.tu/approved
   (fn [action requests]
     (doseq [[method path body in-handler?] (admin-only-routes action)]
       (testing (str method " " path)
         (testing "for a non-admin"
           (mt/user-http-request :rasta method 403 path body))
         (testing "for a request a data app sends, even an admin's"
           (mt/user-http-request :crowberto method 403 path
                                 {:request-options {:headers {"x-metabase-client" "data-app"}}} body))
         (when in-handler?
           (testing "for any request confined to the data-app scope that gets to the endpoint"
             (mt/with-dynamic-fn-redefs [data-apps/data-app-request? (constantly true)]
               (mt/user-http-request :crowberto method 403 path body))))
         (testing "without the data apps feature"
           (mt/with-premium-features #{}
             (mt/user-http-request :crowberto method 402 path body)
             (testing "to a non-admin too, as every /api/ee/ route checks the feature first"
               (mt/user-http-request :rasta method 402 path body))))))
     (is (empty? @requests))
     (is (nil? (t2/select-one-fn :cache_invalidated_at :model/Action :id (:id action)))))))

(deftest test-grant-required-test
  (testing "a caller that doesn't pass the :admin-test grant, as an in-process caller might not, is refused"
    (actions-rest.tu/do-with-http-setup!
     actions-rest.tu/approved {}
     (fn [_base-url requests]
       (let [action      (update (draft) :type keyword)
             parameters  {"deal_id" 5 "discount_pct" 10}
             not-allowed {:status-code 403 :error-code "not-allowed"}]
         (doseq [[desc opts] [["no opts" nil]
                              ["no grant" {}]
                              ["a data app's grant" {:http-grant :data-app}]
                              ["an unknown grant" {:http-grant :superuser}]]]
           (testing desc
             (is (=? not-allowed
                     (actions-rest.tu/thrown #(mt/with-test-user :crowberto
                                                (http-actions.execute/test-http-action! action parameters opts)))))
             (testing "under request/as-admin, as the public endpoints run"
               (is (=? not-allowed
                       (actions-rest.tu/thrown #(request/as-admin
                                                  (http-actions.execute/test-http-action! action parameters opts))))))))
         (testing "the grant with no current user"
           (is (=? not-allowed
                   (actions-rest.tu/thrown #(request/as-admin
                                              (http-actions.execute/test-http-action! action parameters {:http-grant :admin-test}))))))
         (testing "the grant, for the endpoint's superuser"
           (is (=? {:result {:request_id "req-1"}}
                   (mt/with-test-user :crowberto
                     (http-actions.execute/test-http-action! action parameters {:http-grant :admin-test}))))))
       (is (= 1 (count @requests)))))))

(deftest test-ring-shaped-response-test
  (testing "what the upstream answers is in the 200's body, and none of it in Metabase's response"
    (let [echoed {:status  302
                  :body    "pwned"
                  :headers {"Set-Cookie" "session=attacker" "Location" "https://evil.example.com"}}
          action (assoc-in (draft) [:http_action :response :result] {:status "integer" :body "string" :headers "json"})]
      (actions-rest.tu/do-with-http-setup!
       (constantly (-> (actions-rest.tu/json-response 201 echoed)
                       (update :headers merge (:headers echoed))))
       {}
       (fn [_base-url _requests]
         (let [{:keys [status headers body]} (mt/user-http-request-full-response
                                              :crowberto :post 200 "ee/http-action/test" {:action action :parameters params})]
           (is (= 200 status))
           (is (=? {:result   {:status 302 :body "pwned" :headers {:Location "https://evil.example.com"}}
                    :response {:status 201 :headers {:Location "https://evil.example.com"}}}
                   body))
           (is (not-any? #{"location"} (map u/lower-case-en (keys headers))))
           (is (not-any? #(re-find #"attacker|evil\.example\.com" (str %)) (vals headers)))))))))

(defn- action-schema-violation
  "What is wrong with `event-data` under the schema of the action events that Metabase sends, or nil."
  [event-data]
  (let [path   (str "snowplow/iglu-client-embedded/schemas/com.metabase/action/jsonschema/"
                    (#'snowplow/schema->version :snowplow/action))
        ;; otherwise the loader would fetch the meta-schema that `$schema` names over the network
        schema (-> (json/decode (slurp path)) (dissoc "$schema") json/encode)]
    (.validate (Validator/create (.load (SchemaLoader. schema))
                                 (ValidatorConfig. FormatValidationPolicy/ALWAYS))
               (.parse (JsonParser. (json/encode event-data))))))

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
         (testing "from a data app"
           (mt/with-dynamic-fn-redefs [data-apps/http-action-grant
                                       (fn [_request _action _action-id]
                                         {:http-grant :data-app :data-app {:id 1 :slug "crm" :entity_id "e"}})]
             (mt/user-http-request :rasta :post 200 (format "action/%d/execute" (:id action)) {:parameters params}))
           (let [[data :as events] (action-events!)]
             (is (= [{"event" "action_executed" "source" "data_app" "type" "http_action" "action_id" (:id action)}]
                    events))
             (is (nil? (action-schema-violation data)))))
         (testing "from the test of a saved action, and of a draft, which has no id"
           (test-run :crowberto 200 {:action_id (:id action) :parameters params})
           (test-run :crowberto 200 {:action (draft) :parameters params})
           (let [[saved drafted :as events] (action-events!)]
             (is (= [{"event" "action_executed" "source" "admin_test" "type" "http_action" "action_id" (:id action)}
                     {"event" "action_executed" "source" "admin_test" "type" "http_action"}]
                    events))
             (is (nil? (action-schema-violation saved)))
             (is (nil? (action-schema-violation drafted)))))
         (testing "creating one sends an event its schema accepts too"
           (mt/with-model-cleanup [:model/Action]
             (mt/user-http-request :crowberto :post 200 "action" (actions-rest.tu/request-discount))
             (let [[created :as events] (action-events!)]
               (is (=? [{"event" "action_created" "type" "http_action"}] events))
               (is (nil? (action-schema-violation created))))))))))
  (testing "the action schema accepts every action type"
    (doseq [action-type ["implicit" "query" "http_action" "http_action_provider"]]
      (is (nil? (action-schema-violation {"event" "action_created" "type" action-type "action_id" 1}))))))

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

(deftest dependencies-no-throw-test
  (testing "an HTTP action depends on nothing the dependency graph tracks"
    (actions-rest.tu/do-with-http-action!
     (actions-rest.tu/request-discount) actions-rest.tu/approved
     (fn [action _requests]
       (let [{:keys [hydrate] :as spec} (dependencies/entity-spec :action)
             hydrated                   (first (hydrate [(actions/select-action :id (:id action))]))]
         (is (= {} ((:dependencies spec) hydrated))))))))

;;; ------------------------------------------------ action/resolve -------------------------------------------------

(defn- resolve-request [user status body & request-options]
  (apply mt/user-http-request user :post status "ee/http-action/resolve" (concat request-options [body])))

(deftest resolve-github-draft-test
  (let [{:keys [http_action env_defaults] :as resolved} (resolve-request :crowberto 200 (github-draft {}))]
    (is (=? {:request {:method "POST"
                       :url    "{{env.github_api_url}}/repos/metabase/support/issues"}
             :secrets ["github_token"]
             :env     ["github_api_url"]}
            http_action))
    (is (= {:github_api_url "https://api.github.com"} env_defaults))
    (testing "the resolved definition is one an `http_action` may have, so detach can save it as is"
      (is (nil? (http-actions.resolve/validate! {:name "detached" :type :http_action :http_action http_action} false))))
    (testing "nothing is saved"
      (is (some? resolved)))))

(deftest resolve-binding-test
  (let [{:keys [http_action env_defaults]}
        (resolve-request :crowberto 200 (github-draft {:env {:github_api_url "ghes_api_url"}}))]
    (is (= {:ghes_api_url "https://api.github.com"} env_defaults))
    (is (= ["ghes_api_url"] (:env http_action)))))

(deftest resolve-errors-test
  (testing "an unknown template"
    (is (=? {:errors {:http_action_provider.template string?}}
            (resolve-request :crowberto 400 (github-draft {:template "github/nope"})))))
  (testing "an override that widens the template"
    (is (=? {:errors {:http_action_provider.parameters.title string?}}
            (resolve-request :crowberto 400 (github-draft {:parameters {:title {:max_length 100000}}})))))
  (testing "a config value that isn't a literal or an env placeholder"
    (is (=? {:errors {:http_action_provider.config.repo string?}}
            (resolve-request :crowberto 400 (github-draft {:config {:owner "metabase" :repo "{{secrets.x}}"}}))))))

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
        (testing "an update of the action can't set the time"
          (let [cleared (cache-invalidated-at id)]
            (mt/user-http-request :crowberto :put 200 (str "action/" id)
                                  {:description "Asks for a discount" :cache_invalidated_at "2020-01-01T00:00:00Z"})
            (is (= cleared (cache-invalidated-at id)))))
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
