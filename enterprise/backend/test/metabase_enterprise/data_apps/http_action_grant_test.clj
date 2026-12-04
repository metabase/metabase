(ns metabase-enterprise.data-apps.http-action-grant-test
  "The data-app grant, which confines an HTTP action to the data apps that list it, and the open check, which keeps an
  app whose list names a missing action from opening."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase.actions-rest.test-util :as actions-rest.tu]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [oidc-provider.util :as oidc.util]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- approved
  "The upstream's answer to a discount request."
  [_request]
  (actions-rest.tu/json-response 201 {:id "req-1" :status "approved"}))

(def ^:private params
  {"deal_id" 5 "discount_pct" 10})

(def ^:private approved-result
  {:request_id "req-1" :status "approved"})

(defn- app-headers
  "The headers with which the data app `app` marks its requests."
  [app]
  {"x-metabase-client" "data-app" "x-metabase-client-identifier" (:slug app)})

(defn- as-app
  "Request options that mark a request as from the data app `app`."
  [app]
  {:request-options {:headers (app-headers app)}})

(defn- execute
  "The response to `user`'s request with `options` to run the action with `id`, numeric or an entity id, expecting
  `status`."
  [user status id options]
  (mt/user-http-request user :post status (format "action/%s/execute" id) options {:parameters params}))

(defn- thrown
  "The ex-data of what `thunk` throws, with its `:message`, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (assoc (ex-data e) :message (ex-message e)))))

(defn- do-with-listed-action!
  "Call `f` with an HTTP action, the atom of the requests its upstream got, and the data apps `:crm`, which lists the
  action, and `:sales`, which doesn't, both of which Rasta can open and Lucky can't."
  [f]
  (actions-rest.tu/do-with-http-action!
   (actions-rest.tu/request-discount) approved
   (fn [action requests]
     (mt/with-temp [:model/Collection                 {crm-coll :id}   {:namespace :data-apps}
                    :model/Collection                 {sales-coll :id} {:namespace :data-apps}
                    :model/DataApp                    crm              {:resource_collection_id crm-coll}
                    :model/DataApp                    sales            {:resource_collection_id sales-coll}
                    :model/DataAppAllowedAction       _                {:data_app_id      (:id crm)
                                                                        :action_entity_id (:entity_id action)}
                    :model/PermissionsGroup           {group-id :id}   {}
                    :model/PermissionsGroupMembership _                {:group_id group-id
                                                                        :user_id  (mt/user->id :rasta)}]
       (group-access/add-groups! crm [group-id])
       (group-access/add-groups! sales [group-id])
       (f action requests {:crm crm :sales sales})))))

(defn- action-events!
  "The data of the `action_executed` events the fake collector got since the last call, which clears it."
  []
  (filterv #(= "action_executed" (get % "event")) (map :data (snowplow-test/pop-event-data-and-user-id!))))

(deftest granted-run-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (snowplow-test/with-fake-snowplow-collector
       (testing "a viewer who can open an app that lists the action runs it through the app, by id or entity id"
         (is (= approved-result (execute :rasta 200 (:id action) (as-app crm))))
         (is (= approved-result (execute :rasta 200 (:entity_id action) (as-app crm)))))
       (testing "each run sends its Snowplow event, with the data-app source"
         (is (= (repeat 2 {"event" "action_executed" "source" "data_app" "type" "http_action" "action_id" (:id action)})
                (action-events!)))))
     (is (= 2 (count @requests)))
     (testing "the grant names the app, read as the viewer opens it"
       (mt/with-test-user :rasta
         (is (=? {:http-grant :data-app
                  :data-app   {:id (:id crm) :slug (:slug crm) :entity_id (:entity_id crm)}}
                 (data-apps/http-action-grant {:data-app-scoped? true :headers (app-headers crm)} action))))))))

(deftest other-app-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [sales]}]
     (testing "an app that doesn't list the action can't run it, though its viewer opens both apps"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (=? {:error-code "not-allowed" :message #".*isn't among the app's allowed actions.*"}
                 (execute :rasta 403 id (as-app sales))))))
     (testing "nor can an admin through it"
       (is (=? {:error-code "not-allowed"} (execute :crowberto 403 (:id action) (as-app sales)))))
     (is (empty? @requests)))))

(deftest no-data-app-header-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "without the data-app header, naming the app that lists the action grants nothing, even to an admin"
       (doseq [user [:rasta :crowberto]]
         (is (=? {:error-code "not-allowed"}
                 (execute user 403 (:id action)
                          {:request-options {:headers {"x-metabase-client-identifier" (:slug crm)}}})))))
     (is (empty? @requests)))))

(deftest scoped-token-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "an OAuth token that carries the data-app scope reaches the endpoint, but isn't a data app's request"
       (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
         (oauth-server.tu/with-oauth-client [client-id]
           (mt/with-model-cleanup [:model/OAuthAccessToken]
             (let [token (str (random-uuid))]
               (t2/insert! :model/OAuthAccessToken {:token     (oidc.util/hash-token token)
                                                    :user_id   (mt/user->id :rasta)
                                                    :client_id client-id
                                                    :scope     ["data-apps:base"]
                                                    :expiry    (+ (System/currentTimeMillis) 3600000)})
               (is (=? {:status 403 :body {:error-code "not-allowed"}}
                       (client/client-full-response
                        :post (format "action/%d/execute" (:id action))
                        {:request-options {:headers (assoc (app-headers crm) "authorization" (str "Bearer " token))}}
                        {:parameters params}))))))))
     (testing "nor is any request whose token scopes alone grant the data-app scope, as agent and MCP tokens' do"
       (mt/with-test-user :rasta
         (is (=? {:status-code 403 :error-code "not-allowed"}
                 (thrown #(data-apps/http-action-grant {:token-scopes #{"data-apps:base"} :headers (app-headers crm)}
                                                       action))))))
     (is (empty? @requests)))))

(deftest unreadable-app-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "a viewer who can't open the app that lists the action gets a 403"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (= "You don't have permissions to do that." (execute :lucky 403 id (as-app crm))))))
     (is (empty? @requests)))))

(deftest disabled-app-not-found-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url crm) {:enabled false})
     (testing "an app that lists the action but is disabled is not found"
       (is (= "Not found." (execute :rasta 404 (:id action) (as-app crm)))))
     (is (empty? @requests)))))

(deftest archived-listed-action-missing-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm sales]}]
     (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
     (testing "an app that lists an archived action finds it missing, by id or entity id"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (=? {:error-code "action-missing" :message (format "The action %s no longer exists." (:entity_id action))}
                 (execute :rasta 404 id (as-app crm))))))
     (testing "an app that doesn't list it is refused as before, learning nothing of its state"
       (is (=? {:error-code "not-allowed"} (execute :rasta 403 (:id action) (as-app sales)))))
     (is (empty? @requests)))))

(deftest deleted-listed-action-missing-test
  (do-with-listed-action!
   (fn [_action requests {:keys [crm sales]}]
     (let [gone (u/generate-nano-id)]
       (mt/with-temp [:model/DataAppAllowedAction _ {:data_app_id (:id crm) :action_entity_id gone}]
         (testing "an app that lists an entity id that names no action finds it missing"
           (is (=? {:error-code "action-missing" :message (format "The action %s no longer exists." gone)}
                   (execute :rasta 404 gone (as-app crm)))))
         (testing "an app that doesn't list it, or a request that isn't an app's, gets a plain 404"
           (is (= "Not found." (execute :rasta 404 gone (as-app sales))))
           (is (= "Not found." (execute :crowberto 404 gone {:request-options {}}))))))
     (mt/with-temp [:model/Action                {implicit :entity_id} {:type :implicit}
                    :model/DataAppAllowedAction _                     {:data_app_id (:id crm) :action_entity_id implicit}]
       (testing "an app that lists an action that isn't an HTTP action finds it missing too"
         (is (=? {:error-code "action-missing"} (execute :rasta 404 implicit (as-app crm))))))
     (is (empty? @requests)))))

(def ^:private viewer-message
  "This app uses an action that no longer exists. Ask an admin to fix it.")

(deftest open-check-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (let [gone (u/generate-nano-id)]
        (mt/with-temp [:model/Collection                 {coll-id :id}     {:namespace :data-apps}
                       :model/DataApp                    app               {:bundle                 (.getBytes "BUNDLE" "UTF-8")
                                                                            :resource_collection_id coll-id}
                       :model/Action                     {live :entity_id} {:type :http_action :name "requestDiscount"}
                       :model/Action                     archived          {:type :http_action :name "oldDiscount"
                                                                            :archived true}
                       :model/Action                     {implicit :entity_id} {:type :implicit}
                       :model/PermissionsGroup           {group-id :id}    {}
                       :model/PermissionsGroupMembership _                 {:group_id group-id
                                                                            :user_id  (mt/user->id :rasta)}]
          (mt/with-temp [:model/DataAppAllowedAction _ {:data_app_id (:id app) :action_entity_id live}
                         :model/DataAppAllowedAction _ {:data_app_id (:id app) :action_entity_id (:entity_id archived)}
                         :model/DataAppAllowedAction _ {:data_app_id (:id app) :action_entity_id implicit}
                         :model/DataAppAllowedAction _ {:data_app_id (:id app) :action_entity_id gone}]
            (group-access/add-groups! app [group-id])
            (let [missing  (vec (sort [(:entity_id archived) implicit gone]))
                  metadata (data-apps.tu/app-url app)
                  bundle   (data-apps.tu/app-url app "bundle")
                  matching {:request-options {:headers {"if-none-match" (format "\"%s\"" (:bundle_hash app))}}}]
              (testing "a viewer can't open an app that lists a missing, archived or non-HTTP action"
                (doseq [url [metadata bundle], options [{:request-options {}} matching]]
                  (let [body (mt/user-http-request :rasta :get 409 url options)]
                    (is (= {:error-code "data-app-action-missing" :message viewer-message} body) url))))
              (testing "an admin reads the app's metadata, with the missing actions, to fix it"
                (is (=? {:slug (:slug app) :missing_actions missing}
                        (mt/user-http-request :crowberto :get 200 metadata)))
                (is (=? [{:slug (:slug app) :missing_actions missing}]
                        (filter (comp #{(:slug app)} :slug) (mt/user-http-request :crowberto :get 200 "ee/apps")))))
              (testing "but no admin gets the bundle, even with an ETag that matches: the error names the ids"
                (doseq [options [{:request-options {}} matching]]
                  (let [{:keys [message] :as body} (mt/user-http-request :crowberto :get 409 bundle options)]
                    (is (=? {:error-code "data-app-action-missing" :missing-action-ids missing} body))
                    (is (every? #(str/includes? message %) missing)))))
              (testing "restoring the archived action takes it off the missing list"
                (t2/update! :model/Action :id (:id archived) {:archived false})
                (is (=? {:missing_actions (vec (sort [implicit gone]))}
                        (mt/user-http-request :crowberto :get 200 metadata))))
              (testing "once the list names only live HTTP actions, the app opens"
                (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url app "allowed-actions")
                                      {:entity_ids [live]})
                (is (=? {:slug (:slug app)} (mt/user-http-request :rasta :get 200 metadata)))
                (is (=? {:missing_actions []} (mt/user-http-request :crowberto :get 200 metadata)))
                (is (str/includes? (str (mt/user-http-request :rasta :get 200 bundle)) "BUNDLE"))
                (mt/user-http-request :rasta :get 304 bundle matching)))))))))

(deftest missing-actions-hydration-statement-counts-do-not-grow-test
  (mt/with-temp [:model/DataApp a1 {} :model/DataApp a2 {} :model/DataApp a3 {}
                 :model/DataApp a4 {} :model/DataApp a5 {} :model/DataApp a6 {}]
    (let [apps [a1 a2 a3 a4 a5 a6]
          gone (u/generate-nano-id)]
      (mt/with-temp [:model/DataAppAllowedAction _ {:data_app_id (:id a1) :action_entity_id gone}
                     :model/DataAppAllowedAction _ {:data_app_id (:id a6) :action_entity_id gone}]
        (is (= [[gone] [] [] [] [] [gone]] (map :missing_actions (t2/hydrate apps :missing_actions))))
        (let [counted (fn [n] (events.tu/statement-count! #(t2/hydrate (vec (take n apps)) :missing_actions)))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))
