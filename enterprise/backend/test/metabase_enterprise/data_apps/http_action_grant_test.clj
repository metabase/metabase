(ns metabase-enterprise.data-apps.http-action-grant-test
  "The data-app grant, which confines an HTTP action to the data apps that list it, the dev-preview grant, which lets a
  dev preview run any HTTP action with an admin's API key, and the open check, which keeps an app whose list names a
  missing action from opening."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu
    :refer [app-headers as-app do-with-listed-action! preview-headers]]
   [metabase-enterprise.http-actions.core :as http-actions]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu :refer [thrown]]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [oidc-provider.util :as oidc.util]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private params
  {"deal_id" 5 "discount_pct" 10})

(def ^:private approved-result
  {:request_id "req-1" :status "approved"})

(defn- execute
  "The response to `user`'s request with `options` to run the action with `id`, numeric or an entity id, expecting
  `status`."
  [user status id options]
  (mt/user-http-request user :post status (format "action/%s/execute" id) options {:parameters params}))

(defn- action-events!
  "The data of the `action_executed` events the fake collector got since the last call, which clears it."
  []
  (filterv #(= "action_executed" (get % "event")) (map :data (snowplow-test/pop-event-data-and-user-id!))))

(deftest granted-run-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "a viewer who can open an app that lists the action runs it through the app, by id or entity id"
       (is (= approved-result (execute :rasta 200 (:id action) (as-app (:slug crm)))))
       (is (= approved-result (execute :rasta 200 (:entity_id action) (as-app (:slug crm))))))
     (is (= 2 (count @requests)))
     (testing "the grant names the app, read as the viewer opens it, whether it names the action by id or entity id"
       (mt/with-test-user :rasta
         (doseq [id [(:id action) (:entity_id action)]]
           (is (=? {:http-grant :data-app
                    :data-app   {:id (:id crm) :slug (:slug crm) :entity_id (:entity_id crm)}}
                   (data-apps/http-action-grant {:data-app-scoped? true :headers (app-headers (:slug crm))}
                                                action id)))))))))

(defn- usage-rows
  "The audit rows of the runs of the action with `action-id` after the `query_execution` row with id `since`, as
  `query_execution` holds them and as usage analytics reads them through `v_query_log`, whose `is_preview` MySQL
  returns as a number."
  [action-id since]
  {:execution (into []
                    (comp (filter (comp #{action-id} :action_id))
                          (map #(select-keys % [:embedding_client :embedding_client_identifier])))
                    (mt/action-executions since))
   :log       (mapv #(update % :is_preview (fn [v] (if (number? v) (pos? (long v)) (boolean v))))
                    (t2/query {:select   [:embedding_client :embedding_client_identifier :is_preview]
                               :from     [:v_query_log]
                               :where    [:and [:= :action_id action-id] [:> :entity_id since]]
                               :order-by [[:entity_id :asc]]}))})

(deftest app-run-usage-analytics-test
  (do-with-listed-action!
   (fn [action _requests {:keys [crm]}]
     (testing "a viewer's run of the action through an app that lists it is recorded as the app's, for usage analytics"
       (let [since (mt/latest-query-execution-id)]
         (execute :rasta 200 (:id action) (as-app (:slug crm)))
         (is (= {:execution [{:embedding_client "data-app" :embedding_client_identifier (:slug crm)}]
                 :log       [{:embedding_client            "data-app"
                              :embedding_client_identifier (:slug crm)
                              :is_preview                  false}]}
                (usage-rows (:id action) since))))))))

(deftest other-app-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [sales]}]
     (testing "an app that doesn't list the action can't run it, though its viewer opens both apps"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (=? {:error-code "not-allowed" :message #".*isn't among the app's allowed actions.*"}
                 (execute :rasta 403 id (as-app (:slug sales)))))))
     (testing "nor can an admin through it"
       (is (=? {:error-code "not-allowed"} (execute :crowberto 403 (:id action) (as-app (:slug sales))))))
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
                                                    :expiry    (u/wallclock-ms-in 3600000)})
               (is (=? {:status 403 :body {:error-code "not-allowed"}}
                       (client/client-full-response
                        :post (format "action/%d/execute" (:id action))
                        {:request-options {:headers (assoc (app-headers (:slug crm))
                                                           "authorization" (str "Bearer " token))}}
                        {:parameters params}))))))))
     (testing "nor is any request whose token scopes alone grant the data-app scope, as agent and MCP tokens' do"
       (mt/with-test-user :rasta
         (is (=? {:status-code 403 :error-code "not-allowed"}
                 (thrown #(data-apps/http-action-grant {:token-scopes #{"data-apps:base"}
                                                        :headers      (app-headers (:slug crm))}
                                                       action (:entity_id action)))))))
     (is (empty? @requests)))))

(deftest unreadable-app-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "a viewer who can't open the app that lists the action gets a 403"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (= "You don't have permissions to do that." (execute :lucky 403 id (as-app (:slug crm)))))))
     (is (empty? @requests)))))

(deftest disabled-app-not-found-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url crm) {:enabled false})
     (testing "an app that lists the action but is disabled is not found"
       (is (= "Not found." (execute :rasta 404 (:id action) (as-app (:slug crm))))))
     (is (empty? @requests)))))

(deftest archived-listed-action-missing-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm sales]}]
     (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
     (testing "an app that lists an archived action finds it missing, by id or entity id"
       (doseq [id [(:id action) (:entity_id action)]]
         (is (=? {:error-code "action-missing" :message (format "The action %s no longer exists." (:entity_id action))}
                 (execute :rasta 404 id (as-app (:slug crm)))))))
     (testing "an app that doesn't list it is refused as before, learning nothing of its state"
       (is (=? {:error-code "not-allowed"} (execute :rasta 403 (:id action) (as-app (:slug sales))))))
     (is (empty? @requests)))))

(deftest deleted-listed-action-missing-test
  (do-with-listed-action!
   (fn [_action requests {:keys [crm sales]}]
     (let [gone (u/generate-nano-id)]
       (mt/with-temp [:model/DataAppAllowedAction _ {:data_app_id (:id crm) :action_entity_id gone}]
         (testing "an app that lists an entity id that names no action finds it missing"
           (is (=? {:error-code "action-missing" :message (format "The action %s no longer exists." gone)}
                   (execute :rasta 404 gone (as-app (:slug crm))))))
         (testing "an app that doesn't list it, or a request that isn't an app's, gets a plain 404"
           (is (= "Not found." (execute :rasta 404 gone (as-app (:slug sales)))))
           (is (= "Not found." (execute :crowberto 404 gone {:request-options {}}))))))
     (mt/with-temp [:model/Action                {implicit :entity_id} {:type :implicit}
                    :model/DataAppAllowedAction _                     {:data_app_id (:id crm) :action_entity_id implicit}]
       (testing "an app that lists an action that isn't an HTTP action finds it missing too"
         (is (=? {:error-code "action-missing"} (execute :rasta 404 implicit (as-app (:slug crm)))))))
     (is (empty? @requests)))))

(def ^:private preview-slug
  "The slug of the app a dev preview previews, which no app on the instance has."
  "app-not-on-instance")

(defn- do-with-api-key!
  "Call `f` with the raw key of a new API key in the group with `group-id`, and the id of the key's user."
  [group-id f]
  (mt/with-model-cleanup [:model/ApiKey :model/User]
    (let [{raw :unmasked_key key-id :id} (mt/user-http-request :crowberto :post 200 "api-key"
                                                               {:group_id group-id :name (mt/random-name)})]
      (f raw (t2/select-one-fn :user_id :model/ApiKey :id key-id)))))

(defn- do-with-admin-api-key!
  "[[do-with-api-key!]] with a key in the admin group."
  [f]
  (do-with-api-key! (:id (perms/admin-group)) f))

(defn- execute-with-key
  "The response to a request authenticated by `api-key`, with `headers`, to run the action with `id`, numeric or an
  entity id, expecting `status`."
  [api-key headers status id]
  (client/client :post status (format "action/%s/execute" id)
                 {:request-options {:headers (assoc headers "x-api-key" api-key)}}
                 {:parameters params}))

(deftest preview-superuser-key-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm sales]}]
     (do-with-admin-api-key!
      (fn [api-key key-user-id]
        (snowplow-test/with-fake-snowplow-collector
          (testing "a dev preview with an admin's API key runs an HTTP action by entity id, whether the app it names is
                    on the instance or not, and lists it or not"
            (doseq [slug [preview-slug (:slug sales)]]
              (is (= approved-result (execute-with-key api-key (preview-headers slug) 200 (:entity_id action))))))
          (testing "each run sends its Snowplow event, with the dev-preview source"
            (is (= (repeat 2 {"event" "action_executed" "source" "dev_preview" "type" "http_action" "action_id" (:id action)})
                   (action-events!)))))
        (testing "the user placeholders name the key's user"
          (is (= key-user-id (get-in (json/decode (:body (last @requests))) ["requested_by" "id"]))))
        (testing "but not by id, as a preview names an action by its entity id"
          (let [sent (count @requests)]
            (doseq [slug [preview-slug (:slug sales)]]
              (is (=? {:error-code "not-allowed" :message #".*only by entity id.*"}
                      (execute-with-key api-key (preview-headers slug) 403 (:id action)))))
            (is (= sent (count @requests)))))
        (testing "each run gets a fresh request id, whatever the request id header"
          (let [client  (str (random-uuid))
                headers (assoc (preview-headers preview-slug) "x-metabase-request-id" client)]
            (reset! requests [])
            (execute-with-key api-key headers 200 (:entity_id action))
            (execute-with-key api-key headers 200 (:entity_id action))
            (let [sent (map #(get-in % [:headers "x-idempotency-key"]) @requests)]
              (is (= 2 (count (distinct sent))))
              (is (not-any? #{(http-actions/request-id key-user-id client)} sent)))))
        (testing "without the dev-preview header, the key runs only what the app it names lists"
          (is (= approved-result (execute-with-key api-key (app-headers (:slug crm)) 200 (:entity_id action))))
          (is (=? {:error-code "not-allowed" :message #".*isn't among the app's allowed actions.*"}
                  (execute-with-key api-key (app-headers (:slug sales)) 403 (:entity_id action)))))
        (testing "without the data-app header, the dev-preview header grants nothing"
          (is (=? {:error-code "not-allowed"}
                  (execute-with-key api-key (dissoc (preview-headers preview-slug) "x-metabase-client") 403
                                    (:entity_id action))))))))))

(deftest preview-run-usage-analytics-test
  (do-with-listed-action!
   (fn [action _requests _apps]
     (do-with-admin-api-key!
      (fn [api-key _key-user-id]
        (testing "a dev preview's run, with the headers its dev server's relay adds, is recorded as a preview of its app,
                  which usage analytics leaves out"
          (let [since   (mt/latest-query-execution-id)
                headers (assoc (preview-headers preview-slug) "x-metabase-embedded-preview" "true")]
            (execute-with-key api-key headers 200 (:entity_id action))
            (is (= {:execution [{:embedding_client "data-app-preview" :embedding_client_identifier preview-slug}]
                    :log       [{:embedding_client            "data-app-preview"
                                 :embedding_client_identifier preview-slug
                                 :is_preview                  true}]}
                   (usage-rows (:id action) since))))))))))

(deftest preview-non-admin-key-test
  (do-with-listed-action!
   (fn [action requests {:keys [sales]}]
     (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
       (group-access/add-groups! sales [group-id])
       (do-with-api-key!
        group-id
        (fn [api-key _key-user-id]
          (testing "a dev preview with the API key of a user who isn't an admin is checked as its app's request"
            (doseq [id [(:id action) (:entity_id action)]]
              (testing "so the preview of an app that isn't on the instance is a 404"
                (is (= "Not found." (execute-with-key api-key (preview-headers preview-slug) 404 id))))
              (testing "and the preview of an app that doesn't list the action runs nothing"
                (is (=? {:error-code "not-allowed"}
                        (execute-with-key api-key (preview-headers (:slug sales)) 403 id)))))))))
     (is (empty? @requests)))))

(deftest preview-session-not-key-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm sales]}]
     (let [preview (fn [slug] {:request-options {:headers (preview-headers slug)}})]
       (testing "an admin's dev preview with a session runs no HTTP action"
         (doseq [slug [preview-slug (:slug crm)]]
           (is (=? {:error-code "not-allowed"} (execute :crowberto 403 (:entity_id action) (preview slug))))))
       (testing "anyone else's is checked as its app's request"
         (is (= "Not found." (execute :rasta 404 (:entity_id action) (preview preview-slug))))
         (is (=? {:error-code "not-allowed"} (execute :rasta 403 (:entity_id action) (preview (:slug sales)))))))
     (testing "nor with an admin's API key beside the session, which authenticates the request in its place"
       (do-with-admin-api-key!
        (fn [api-key _key-user-id]
          (let [preview {:request-options {:headers (assoc (preview-headers preview-slug) "x-api-key" api-key)}}]
            (is (=? {:error-code "not-allowed"} (execute :crowberto 403 (:entity_id action) preview)))
            (is (= "Not found." (execute :rasta 404 (:entity_id action) preview)))))))
     (is (empty? @requests)))))

(deftest preview-grant-test
  (do-with-listed-action!
   (fn [action _requests _apps]
     (let [request  {:data-app-scoped? true :api-key-id 1 :is-superuser? true :headers (preview-headers preview-slug)}
           refused  [(dissoc request :api-key-id)
                     (assoc request :is-superuser? false)
                     (dissoc request :data-app-scoped?)
                     (assoc request :token-scopes #{"data-apps:base"} :data-app-scoped? false)]
           preview  {:slug preview-slug}
           gone     (u/generate-nano-id)]
       (mt/with-test-user :crowberto
         (testing "the grant names the preview's slug alone, as the app needn't exist"
           (is (= {:http-grant :dev-preview :data-app preview}
                  (data-apps/http-action-grant request action (:entity_id action)))))
         (testing "it needs the action named by entity id"
           (is (=? {:status-code 403 :error-code "not-allowed"}
                   (thrown #(data-apps/http-action-grant request action (:id action))))))
         (testing "it needs an API key, of an admin, on a request the data-app scope middleware marked"
           (doseq [request refused]
             (is (=? {:status-code 403 :error-code "not-allowed"}
                     (thrown #(data-apps/http-action-grant request action (:entity_id action)))))))
         (testing "an entity id that names no action is missing for such a request alone"
           (is (=? {:status-code 404 :error-code "action-missing"
                    :message     (format "No HTTP action has the entity id %s." gone)}
                   (thrown #(data-apps/check-listed-action-live request preview gone))))
           (doseq [request refused]
             (is (nil? (data-apps/check-listed-action-live request preview gone))))))))))

(deftest preview-app-placeholders-test
  (actions-rest.tu/do-with-http-action!
   (assoc-in (actions-rest.tu/request-discount) [:http_action :request :body :content :app]
             {:slug "{{app.slug}}" :entity_id "{{app.entity_id}}"})
   actions-rest.tu/approved
   (fn [action requests]
     (do-with-admin-api-key!
      (fn [api-key _key-user-id]
        (execute-with-key api-key (preview-headers preview-slug) 200 (:entity_id action))
        (testing "{{app.slug}} is the preview's slug, and {{app.entity_id}} has no value, as the app needn't exist"
          (is (= {"slug" preview-slug}
                 (get (json/decode (:body (last @requests))) "app")))))))))

(deftest preview-archived-action-missing-test
  (do-with-listed-action!
   (fn [action requests _apps]
     (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
     (do-with-admin-api-key!
      (fn [api-key _key-user-id]
        (testing "a dev preview finds an archived HTTP action missing by its entity id"
          (is (=? {:error-code "action-missing" :message (format "The action %s no longer exists." (:entity_id action))}
                  (execute-with-key api-key (preview-headers preview-slug) 404 (:entity_id action)))))
        (testing "but by id it is refused, as a live one would be"
          (is (=? {:error-code "not-allowed"}
                  (execute-with-key api-key (preview-headers preview-slug) 403 (:id action)))))
        (testing "and finds an entity id that names no action missing too"
          (let [gone (u/generate-nano-id)]
            (is (=? {:error-code "action-missing" :message (format "No HTTP action has the entity id %s." gone)}
                    (execute-with-key api-key (preview-headers preview-slug) 404 gone)))))))
     (is (empty? @requests)))))

(deftest preview-unknown-id-without-admin-key-test
  (do-with-listed-action!
   (fn [_action requests _apps]
     (let [gone (u/generate-nano-id)]
       (testing "a dev preview without an admin's API key finds an entity id that names no action not found, as any
                 request that isn't an app's does"
         (doseq [user [:crowberto :rasta]]
           (is (= "Not found." (execute user 404 gone {:request-options {:headers (preview-headers preview-slug)}}))))
         (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
           (do-with-api-key!
            group-id
            (fn [api-key _key-user-id]
              (is (= "Not found." (execute-with-key api-key (preview-headers preview-slug) 404 gone))))))))
     (is (empty? @requests)))))

(deftest preview-non-http-action-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temp [:model/Action         {action-id :id entity-id :entity_id} {:name "Update category" :type :implicit}
                   :model/ImplicitAction _                                    {:action_id action-id
                                                                               :kind      "row/update"
                                                                               :table_id  (mt/id :categories)}]
      (do-with-admin-api-key!
       (fn [api-key _key-user-id]
         (testing "a dev preview with an admin's API key still runs no saved action of another type"
           (doseq [id [action-id entity-id]]
             (is (= (format "A data app's dev preview can run only ad-hoc actions, not the action %d." action-id)
                    (execute-with-key api-key (preview-headers preview-slug) 400 id))))))))))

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
