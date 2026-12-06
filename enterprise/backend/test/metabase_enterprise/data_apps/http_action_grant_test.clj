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

(deftest viewer-header-line-break-error-test
  (actions-rest.tu/do-with-http-action!
   (assoc-in (actions-rest.tu/request-discount) [:http_action :request :headers :X-Partner-Note] "{{params.reason}}")
   actions-rest.tu/approved
   (fn [action requests]
     (data-apps.tu/do-with-app-listing!
      [action]
      (fn [crm]
        (testing "a viewer whose parameter puts a line break in a header gets a 400 that doesn't name the header"
          (is (=? {:error-code "invalid-parameters" :message #(not (str/includes? % "X-Partner-Note"))}
                  (mt/user-http-request :rasta :post 400 (format "action/%d/execute" (:id action))
                                        (as-app (:slug crm)) {:parameters (assoc params "reason" "a\nb")}))))
        (is (empty? @requests)))))))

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

(deftest usage-analytics-test
  (do-with-listed-action!
   (fn [action _requests {:keys [crm]}]
     (do-with-admin-api-key!
      (fn [api-key _key-user-id]
        (doseq [[what run client identifier preview?]
                [["a viewer's run of the action through an app that lists it is recorded as the app's, for usage
                   analytics"
                  #(execute :rasta 200 (:id action) (as-app (:slug crm))) "data-app" (:slug crm) false]
                 ["a dev preview's run, with the headers its dev server's relay adds, is recorded as a preview of its
                   app, which usage analytics leaves out"
                  #(execute-with-key api-key (assoc (preview-headers preview-slug) "x-metabase-embedded-preview" "true")
                                     200 (:entity_id action))
                  "data-app-preview" preview-slug true]]]
          (testing what
            (let [since (mt/latest-query-execution-id)]
              (run)
              (is (= {:execution [{:embedding_client client :embedding_client_identifier identifier}]
                      :log       [{:embedding_client            client
                                   :embedding_client_identifier identifier
                                   :is_preview                  preview?}]}
                     (usage-rows (:id action) since)))))))))))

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

(def ^:private refusals
  "By the state the listed action or the app `crm` is in, the requests to run an action that are refused, each
  `[what auth headers id expected]`:

  - `auth`: a user's session, `:admin-key` or `:user-key` (an API key of an admin, or of a group `sales` lets open), or
    a session and a key
  - `headers`: `:crm` or `:sales` (the app's request), `:crm-without-header` (naming the app without the data-app
    header), `:none`, or `[:preview slug-of]` (a dev preview of the app not on the instance, `:sales` or `:crm`)
  - `id`: the action's `:id` or `:entity-id`; `:gone`, which names no action; `:listed-gone`, which `crm` lists and
    names no action; or the `:implicit-id` or `:implicit-entity-id` of an implicit action that `crm` lists
  - `expected`: `:not-allowed`, or with the message it matches; `:no-perms`; `:not-found`; `:missing` (the action of
    the entity id is listed or previewed but not live); `:unknown` (a preview's entity id names no action); or
    `:ad-hoc-only` (a preview runs no saved action of another type)"
  (let [not-listed [:not-allowed #".*isn't among the app's allowed actions.*"]]
    {:live     [["an app that doesn't list the action can't run it, though its viewer opens both apps"
                 :rasta :sales :id not-listed]
                ["by entity id neither" :rasta :sales :entity-id not-listed]
                ["nor can an admin through it" :crowberto :sales :id :not-allowed]
                ["without the data-app header, naming the app that lists the action grants nothing"
                 :rasta :crm-without-header :id :not-allowed]
                ["even to an admin" :crowberto :crm-without-header :id :not-allowed]
                ["a viewer who can't open the app that lists the action gets a 403" :lucky :crm :id :no-perms]
                ["by entity id too" :lucky :crm :entity-id :no-perms]
                ["an app that lists an entity id that names no action finds it missing"
                 :rasta :crm :listed-gone :missing]
                ["an app that doesn't list it gets a plain 404" :rasta :sales :listed-gone :not-found]
                ["so does a request that isn't an app's" :crowberto :none :listed-gone :not-found]
                ["an app that lists an action that isn't an HTTP action finds it missing too"
                 :rasta :crm :implicit-entity-id :missing]
                ["a dev preview with a non-admin's API key is checked as its app's request, so the preview of an app
                  that isn't on the instance is a 404"
                 :user-key [:preview] :id :not-found]
                ["by entity id too" :user-key [:preview] :entity-id :not-found]
                ["and the preview of an app that doesn't list the action runs nothing"
                 :user-key [:preview :sales] :id :not-allowed]
                ["by entity id neither" :user-key [:preview :sales] :entity-id :not-allowed]
                ["an admin's dev preview with a session runs no HTTP action"
                 :crowberto [:preview] :entity-id :not-allowed]
                ["nor of an app that lists it" :crowberto [:preview :crm] :entity-id :not-allowed]
                ["anyone else's is checked as its app's request" :rasta [:preview] :entity-id :not-found]
                ["and runs nothing an app doesn't list" :rasta [:preview :sales] :entity-id :not-allowed]
                ["nor with an admin's API key beside the session, which authenticates the request in its place"
                 [:crowberto :admin-key] [:preview] :entity-id :not-allowed]
                ["or a non-admin's session with it" [:rasta :admin-key] [:preview] :entity-id :not-found]
                ["a dev preview without an admin's API key finds an entity id that names no action not found, as any
                  request that isn't an app's does"
                 :crowberto [:preview] :gone :not-found]
                ["as a non-admin" :rasta [:preview] :gone :not-found]
                ["or with a non-admin's API key" :user-key [:preview] :gone :not-found]
                ["a dev preview with an admin's API key still runs no saved action of another type"
                 :admin-key [:preview] :implicit-id :ad-hoc-only]
                ["by entity id neither" :admin-key [:preview] :implicit-entity-id :ad-hoc-only]]
     :archived [["an app that lists an archived action finds it missing" :rasta :crm :id :missing]
                ["by entity id too" :rasta :crm :entity-id :missing]
                ["an app that doesn't list it is refused as before, learning nothing of its state"
                 :rasta :sales :id :not-allowed]
                ["a dev preview finds an archived HTTP action missing by its entity id"
                 :admin-key [:preview] :entity-id :missing]
                ["but by id it is refused, as a live one would be" :admin-key [:preview] :id :not-allowed]
                ["and finds an entity id that names no action missing too" :admin-key [:preview] :gone :unknown]]
     :disabled [["an app that lists the action but is disabled is not found" :rasta :crm :id :not-found]]}))

(defn- refused-body
  "The body of the response, expecting `status`, to the request of a row of [[refusals]] with `auth`, `headers` and the
  action `id`, resolved by `ctx`, which holds the apps' `:slugs` and the `:api-keys`."
  [{:keys [slugs api-keys]} auth headers id status]
  (let [[user key-kind] (cond (vector? auth)            auth
                              (contains? api-keys auth) [nil auth]
                              :else                     [auth nil])
        headers         (cond-> (case headers
                                  :crm-without-header {"x-metabase-client-identifier" (:crm slugs)}
                                  :none               {}
                                  (if (vector? headers)
                                    (preview-headers (get slugs (second headers)))
                                    (app-headers (get slugs headers))))
                          key-kind (assoc "x-api-key" (get api-keys key-kind)))
        options         {:request-options {:headers headers}}]
    (if user
      (execute user status id options)
      (client/client :post status (format "action/%s/execute" id) options {:parameters params}))))

(deftest refused-test
  (let [gone        (u/generate-nano-id)
        listed-gone (u/generate-nano-id)]
    (doseq [[state rows] refusals]
      (testing state
        (do-with-listed-action!
         (fn [action requests {:keys [crm sales]}]
           (mt/with-temp [:model/Action               {implicit-id :id implicit :entity_id} {:type :implicit}
                          :model/ImplicitAction       _ {:action_id implicit-id
                                                         :kind      "row/update"
                                                         :table_id  (mt/id :categories)}
                          :model/DataAppAllowedAction _ {:data_app_id (:id crm) :action_entity_id implicit}
                          :model/DataAppAllowedAction _ {:data_app_id (:id crm) :action_entity_id listed-gone}
                          :model/PermissionsGroup     {group-id :id} {}]
             (group-access/add-groups! sales [group-id])
             (case state
               :archived (mt/user-http-request :crowberto :put 200 (str "action/" (:id action)) {:archived true})
               :disabled (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url crm) {:enabled false})
               nil)
             (do-with-admin-api-key!
              (fn [admin-key _]
                (do-with-api-key!
                 group-id
                 (fn [user-key _]
                   (let [ctx {:slugs    {:crm (:slug crm) :sales (:slug sales) nil preview-slug}
                              :api-keys {:admin-key admin-key :user-key user-key}}
                         ids {:id                 (:id action)
                              :entity-id          (:entity_id action)
                              :gone               gone
                              :listed-gone        listed-gone
                              :implicit-id        implicit-id
                              :implicit-entity-id implicit}]
                     (doseq [[what auth headers id-kind expected] rows
                             :let [id             (ids id-kind)
                                   entity-id      (if (#{:id :entity-id} id-kind) (:entity_id action) id)
                                   [kind message] (if (vector? expected) expected [expected])
                                   status         ({:not-allowed 403 :no-perms 403 :ad-hoc-only 400} kind 404)]]
                       (testing what
                         (is (=? (case kind
                                   :not-allowed {:error-code "not-allowed" :message (or message some?)}
                                   :no-perms    "You don't have permissions to do that."
                                   :not-found   "Not found."
                                   :missing     {:error-code "action-missing"
                                                 :message    (format "The action %s no longer exists." entity-id)}
                                   :unknown     {:error-code "action-missing"
                                                 :message    (format "No HTTP action has the entity id %s." entity-id)}
                                   :ad-hoc-only (format (str "A data app's dev preview can run only ad-hoc actions, "
                                                             "not the action %d.")
                                                        implicit-id))
                                 (refused-body ctx auth headers id status))))))))))
             (is (empty? @requests)))))))))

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
