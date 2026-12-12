(ns metabase-enterprise.data-apps.http-action-grant-test
  "The data-app grant, which confines an HTTP action to the data app whose collection holds it."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu
    :refer [app-headers as-app do-with-admin-api-key! do-with-api-key! do-with-app-action! preview-headers]]
   [metabase-enterprise.http-actions.test-util :as actions-rest.tu :refer [thrown]]
   [metabase.data-apps.core :as data-apps]
   [metabase.oauth-server.test-util :as oauth-server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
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

(defn- execute-with-key
  "The response to a request authenticated by `api-key`, with `headers`, to run the action with `id`, numeric or an
  entity id, expecting `status`."
  [api-key headers status id]
  (client/client :post status (format "action/%s/execute" id)
                 {:request-options {:headers (assoc headers "x-api-key" api-key)}}
                 {:parameters params}))

(deftest granted-run-test
  (do-with-app-action!
   (fn [action requests {:keys [crm]}]
     (testing "a viewer who can open the app whose collection holds the action runs it through the app, by id or entity
              id"
       (is (= approved-result (execute :rasta 200 (:id action) (as-app (:slug crm)))))
       (is (= approved-result (execute :rasta 200 (:entity_id action) (as-app (:slug crm))))))
     (testing "so does an admin's API key"
       (do-with-admin-api-key!
        (fn [api-key _key-user-id]
          (is (= approved-result (execute-with-key api-key (app-headers (:slug crm)) 200 (:entity_id action)))))))
     (is (= 3 (count @requests)))
     (testing "the grant names the app, read as the viewer opens it"
       (mt/with-test-user :rasta
         (is (=? {:http-grant :data-app
                  :data-app   {:id (:id crm) :slug (:slug crm) :entity_id (:entity_id crm)}}
                 (data-apps/http-action-grant {:data-app-scoped? true :headers (app-headers (:slug crm))}
                                              action))))))))

(deftest other-app-action-refused-test
  (do-with-app-action!
   (fn [action requests {:keys [sales]}]
     (testing "an app runs no HTTP action of another app's collection, though its viewer opens both apps"
       (is (=? {:error-code "not-allowed"
                :message    (format "The data app %s can't run the action %s: it isn't in the app's collection."
                                    (:slug sales) (:entity_id action))}
               (execute :rasta 403 (:entity_id action) (as-app (:slug sales))))))
     (is (empty? @requests)))))

(deftest tenant-viewer-run-test
  (mt/with-temporary-setting-values [use-tenants true]
    (do-with-app-action!
     (fn [action _requests {:keys [crm]}]
       (mt/with-additional-premium-features #{:tenants}
         (mt/with-temp [:model/Tenant                     tenant         {:name (mt/random-name)}
                        :model/User                       {user-id :id}  {:tenant_id (:id tenant)}
                        :model/PermissionsGroup           {group-id :id} {:is_tenant_group true}
                        :model/PermissionsGroupMembership _              {:group_id group-id :user_id user-id}]
           (testing "a tenant viewer whose tenant group can't open the app can't run its action"
             (is (= "You don't have permissions to do that." (execute user-id 403 (:id action) (as-app (:slug crm))))))
           (testing "and runs it once the group opens the app"
             (group-access/add-groups! crm [group-id])
             (is (= approved-result (execute user-id 200 (:id action) (as-app (:slug crm))))))))))))

(deftest viewer-header-line-break-error-test
  (actions-rest.tu/do-with-http-action!
   (assoc-in (actions-rest.tu/request-discount) [:http_action :request :headers :X-Partner-Note] "{{params.reason}}")
   actions-rest.tu/approved
   (fn [action requests]
     (data-apps.tu/do-with-viewers!
      actions-rest.tu/*app*
      (fn [crm]
        (testing "a viewer whose parameter puts a line break in a header gets a 400 that doesn't name the header"
          (is (=? {:error-code "invalid-parameters" :message #(not (str/includes? % "X-Partner-Note"))}
                  (mt/user-http-request :rasta :post 400 (format "action/%d/execute" (:id action))
                                        (as-app (:slug crm)) {:parameters (assoc params "reason" "a\nb")}))))
        (is (empty? @requests)))))))

(def ^:private preview-slug
  "The slug of the app a dev preview previews, which no app on the instance has."
  "app-not-on-instance")

(deftest usage-analytics-test
  (do-with-app-action!
   (fn [action _requests {:keys [crm]}]
     (testing "a viewer's run of the action through the app whose collection holds it is recorded as the app's, for usage
              analytics"
       (let [since (mt/latest-query-execution-id)]
         (execute :rasta 200 (:id action) (as-app (:slug crm)))
         (is (= {:execution [{:embedding_client "data-app" :embedding_client_identifier (:slug crm)}]
                 :log       [{:embedding_client            "data-app"
                              :embedding_client_identifier (:slug crm)
                              :is_preview                  false}]}
                (actions-rest.tu/usage-rows (comp #{(:id action)} :action_id) since))))))))

(deftest scoped-token-refused-test
  (do-with-app-action!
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
                                                       action))))))
     (is (empty? @requests)))))

(def ^:private refusals
  "By the state the app `crm`, whose collection holds the action, is in, the requests to run an action that are
  refused, each `[what auth headers id expected]`:

  - `auth`: a user's session, `:admin-key` or `:user-key` (an API key of an admin, or of a group `sales` lets open), or
    a session and a key
  - `headers`: `:crm` or `:sales` (the app's request), `:crm-without-header` (naming the app without the data-app
    header), `:none`, or `[:preview slug-of]` (a dev preview of the app not on the instance, `:sales` or `:crm`)
  - `id`: the action's `:id` or `:entity-id`; `:gone`, which names no action; or the `:implicit-id` or
    `:implicit-entity-id` of an implicit action of no app
  - `expected`: `:not-allowed`, or with the message it matches; `:no-perms`; `:not-found`; or `:ad-hoc-only` (a preview
    runs no saved action of another type)"
  (let [not-in-app [:not-allowed #".*isn't in the app's collection.*"]
        not-here   [:not-allowed "This action can't be run here."]]
    {:live     [["an app whose collection doesn't hold the action can't run it, though its viewer opens both apps"
                 :rasta :sales :id not-in-app]
                ["by entity id neither" :rasta :sales :entity-id not-in-app]
                ["nor can an admin through it" :crowberto :sales :id :not-allowed]
                ["nor an admin's API key" :admin-key :sales :entity-id not-in-app]
                ["without the data-app header, naming the app that holds the action grants nothing"
                 :rasta :crm-without-header :id :not-allowed]
                ["even to an admin" :crowberto :crm-without-header :id :not-allowed]
                ["a viewer who can't open the app that holds the action gets a 403" :lucky :crm :id :no-perms]
                ["by entity id too" :lucky :crm :entity-id :no-perms]
                ["an entity id that names no action is not found" :rasta :crm :gone :not-found]
                ["so is it for a request that isn't an app's" :crowberto :none :gone :not-found]
                ["a dev preview with a non-admin's API key is checked as its app's request, so the preview of an app
                  that isn't on the instance is a 404"
                 :user-key [:preview] :id :not-found]
                ["by entity id too" :user-key [:preview] :entity-id :not-found]
                ["and the preview of an app whose collection doesn't hold the action runs nothing"
                 :user-key [:preview :sales] :id :not-allowed]
                ["by entity id neither" :user-key [:preview :sales] :entity-id :not-allowed]
                ["an admin's dev preview with a session runs no HTTP action"
                 :crowberto [:preview] :entity-id not-here]
                ["nor of the app that holds it" :crowberto [:preview :crm] :entity-id not-here]
                ["nor with an admin's API key, refused as a request that isn't an app's is"
                 :admin-key [:preview] :entity-id not-here]
                ["by id neither" :admin-key [:preview] :id not-here]
                ["nor of the app that holds it" :admin-key [:preview :crm] :entity-id not-here]
                ["anyone else's is checked as its app's request" :rasta [:preview] :entity-id :not-found]
                ["and runs nothing outside the app's collection" :rasta [:preview :sales] :entity-id :not-allowed]
                ["nor with an admin's API key beside the session, which authenticates the request in its place"
                 [:crowberto :admin-key] [:preview] :entity-id :not-allowed]
                ["or a non-admin's session with it" [:rasta :admin-key] [:preview] :entity-id :not-found]
                ["a dev preview finds an entity id that names no action not found, as any request that isn't an app's
                  does"
                 :crowberto [:preview] :gone :not-found]
                ["as a non-admin" :rasta [:preview] :gone :not-found]
                ["or with an API key" :user-key [:preview] :gone :not-found]
                ["of an admin too" :admin-key [:preview] :gone :not-found]
                ["a dev preview runs no saved action of another type, even with an admin's API key"
                 :admin-key [:preview] :implicit-id :ad-hoc-only]
                ["by entity id neither" :admin-key [:preview] :implicit-entity-id :ad-hoc-only]]
     :disabled [["an app that holds the action but is disabled is not found" :rasta :crm :id :not-found]]}))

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
  (let [gone (u/generate-nano-id)]
    (doseq [[state rows] refusals]
      (testing state
        (do-with-app-action!
         (fn [action requests {:keys [crm sales]}]
           (mt/with-temp [:model/Action           {implicit-id :id implicit :entity_id} {:type :implicit}
                          :model/ImplicitAction   _ {:action_id implicit-id
                                                     :kind      "row/update"
                                                     :table_id  (mt/id :categories)}
                          :model/PermissionsGroup {group-id :id} {}]
             (group-access/add-groups! sales [group-id])
             (when (= :disabled state)
               (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url crm) {:enabled false}))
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
                              :implicit-id        implicit-id
                              :implicit-entity-id implicit}]
                     (doseq [[what auth headers id-kind expected] rows
                             :let [id             (ids id-kind)
                                   [kind message] (if (vector? expected) expected [expected])
                                   status         ({:not-allowed 403 :no-perms 403 :ad-hoc-only 400} kind 404)]]
                       (testing what
                         (is (=? (case kind
                                   :not-allowed {:error-code "not-allowed" :message (or message some?)}
                                   :no-perms    "You don't have permissions to do that."
                                   :not-found   "Not found."
                                   :ad-hoc-only (format (str "A data app's dev preview can run only ad-hoc actions, "
                                                             "not the action %d.")
                                                        implicit-id))
                                 (refused-body ctx auth headers id status))))))))))
             (is (empty? @requests)))))))))
