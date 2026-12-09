(ns metabase-enterprise.data-apps.http-action-grant-test
  "The data-app grant, which confines an HTTP action to the data apps that list it in `allowed_actions`, and the
  bundle's list of the actions a viewer runs through the app."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu
    :refer [app-headers as-app do-with-admin-api-key! do-with-api-key! do-with-listed-action! preview-headers]]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu :refer [thrown]]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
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

(defn- execute-with-key
  "The response to a request authenticated by `api-key`, with `headers`, to run the action with `id`, numeric or an
  entity id, expecting `status`."
  [api-key headers status id]
  (client/client :post status (format "action/%s/execute" id)
                 {:request-options {:headers (assoc headers "x-api-key" api-key)}}
                 {:parameters params}))

(deftest granted-run-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "a viewer who can open an app that lists the action runs it through the app, by id or entity id"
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

(defn- do-with-folder-action!
  "Call `f` with an HTTP action whose upstream answers [[http-actions.tu/approved]] in a new Data actions folder that no
  group has a grant on, the atom of the requests the upstream got, a data app that lists it, which Rasta can open and
  Lucky can't, and the folder's id."
  [f]
  (mt/with-temp [:model/Collection {folder-id :id} {:namespace "data-actions"}]
    (http-actions.tu/do-with-http-action!
     (assoc (http-actions.tu/request-discount) :collection_id folder-id) http-actions.tu/approved
     (fn [action requests]
       (data-apps.tu/do-with-app-listing! [action] (fn [app] (f action requests app folder-id)))))))

(defn- app-group-id
  "The id of the group, other than Administrators, that can open `app`."
  [app]
  (first (disj (perms/collection-read-access-group-ids (:resource_collection_id app)) (:id (perms/admin-group)))))

(deftest granted-folder-run-test
  (do-with-folder-action!
   (fn [action requests app folder-id]
     (testing "an admin runs an action in a folder that no group can read"
       (is (= approved-result (execute :crowberto 200 (:id action) (as-app (:slug app))))))
     (testing "a viewer runs it once one of their groups reads the folder"
       (perms/grant-collection-read-permissions! (app-group-id app) folder-id)
       (is (= approved-result (execute :rasta 200 (:id action) (as-app (:slug app)))))
       (is (= approved-result (execute :rasta 200 (:entity_id action) (as-app (:slug app))))))
     (is (= 3 (count @requests)))))
  (do-with-folder-action!
   (fn [action _requests app folder-id]
     (testing "a viewer runs an action whose folder only All Users reads"
       (perms/grant-collection-read-permissions! (perms/all-users-group) folder-id)
       (try
         (is (= approved-result (execute :rasta 200 (:id action) (as-app (:slug app)))))
         (finally
           (perms/revoke-collection-permissions! (perms/all-users-group) folder-id)))))))

(deftest root-action-test
  (do-with-listed-action!
   (fn [action _requests {:keys [crm sales]}]
     (testing "a viewer whose group reads the Data actions root runs an action there"
       (is (= approved-result (execute :rasta 200 (:id action) (as-app (:slug crm))))))
     (testing "a viewer who reads only the default root can't"
       (doseq [app [crm sales]]
         (perms/revoke-collection-permissions! (app-group-id app)
                                               (assoc collection/root-collection :namespace "data-actions")))
       (is (contains? (perms/collection-read-access-group-ids nil) (:id (perms/all-users-group))))
       (is (=? {:error-code "no-access"} (execute :rasta 403 (:id action) (as-app (:slug crm)))))))))

(deftest tenant-viewer-run-test
  (mt/with-temporary-setting-values [use-tenants true]
    (do-with-folder-action!
     (fn [action _requests app folder-id]
       (mt/with-additional-premium-features #{:tenants}
         (mt/with-temp [:model/Tenant                     tenant         {:name (mt/random-name)}
                        :model/User                       {user-id :id}  {:tenant_id (:id tenant)}
                        :model/PermissionsGroup           {group-id :id} {:is_tenant_group true}
                        :model/PermissionsGroupMembership _              {:group_id group-id :user_id user-id}]
           (group-access/add-groups! app [group-id])
           (testing "a tenant viewer whose tenant group can't read the action's folder can't run it"
             (is (=? {:error-code "no-access"} (execute user-id 403 (:id action) (as-app (:slug app))))))
           (testing "and runs it once the group reads the folder"
             (perms/grant-collection-read-permissions! group-id folder-id)
             (is (= approved-result (execute user-id 200 (:id action) (as-app (:slug app))))))))))))

(deftest archived-with-folder-test
  (do-with-folder-action!
   (fn [action requests app folder-id]
     (collection/update-collections! [{:id folder-id :archived true}] {:writer :import})
     (is (=? {:archived true :archived_directly false} (t2/select-one :model/Action :id (:id action))))
     (testing "an action archived with its folder is missing, whether the viewer can read the folder or not"
       (is (=? {:error-code "action-missing"} (execute :rasta 404 (:id action) (as-app (:slug app)))))
       (perms/grant-collection-read-permissions! (app-group-id app) folder-id)
       (is (=? {:error-code "action-missing"} (execute :rasta 404 (:id action) (as-app (:slug app))))))
     (is (empty? @requests)))))

(deftest viewer-header-line-break-error-test
  (http-actions.tu/do-with-http-action!
   (assoc-in (http-actions.tu/request-discount) [:http_action :request :headers :X-Partner-Note] "{{params.reason}}")
   http-actions.tu/approved
   (fn [action requests]
     (data-apps.tu/do-with-app-listing!
      [action]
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
  (do-with-listed-action!
   (fn [action _requests {:keys [crm]}]
     (testing "a viewer's run of the action through an app that lists it is recorded as the app's, for usage analytics"
       (let [since (mt/latest-query-execution-id)]
         (execute :rasta 200 (:id action) (as-app (:slug crm)))
         (is (= {:execution [{:embedding_client "data-app" :embedding_client_identifier (:slug crm)}]
                 :log       [{:embedding_client            "data-app"
                              :embedding_client_identifier (:slug crm)
                              :is_preview                  false}]}
                (http-actions.tu/usage-rows (comp #{(:id action)} :action_id) since))))))))

(deftest scoped-token-refused-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (testing "an OAuth token that carries the data-app scope reaches the endpoint, but isn't a data app's request,
              whether its header names a live app or a missing one"
       (mt/with-temporary-setting-values [site-url "http://localhost:3000"]
         (oauth-server.tu/with-oauth-client [client-id]
           (mt/with-model-cleanup [:model/OAuthAccessToken]
             (let [token (str (random-uuid))]
               (t2/insert! :model/OAuthAccessToken {:token     (oidc.util/hash-token token)
                                                    :user_id   (mt/user->id :rasta)
                                                    :client_id client-id
                                                    :scope     ["data-apps:base"]
                                                    :expiry    (u/wallclock-ms-in 3600000)})
               (doseq [slug [(:slug crm) "missing-app"]]
                 (testing slug
                   (is (=? {:status 403 :body {:error-code "not-allowed"}}
                           (client/client-full-response
                            :post (format "action/%d/execute" (:id action))
                            {:request-options {:headers (assoc (app-headers slug)
                                                               "authorization" (str "Bearer " token))}}
                            {:parameters params}))))))))))
     (testing "nor is any request whose token scopes alone grant the data-app scope, as agent and MCP tokens' do"
       (mt/with-test-user :rasta
         (is (=? {:status-code 403 :error-code "not-allowed"}
                 (thrown #(data-apps/http-action-grant {:token-scopes #{"data-apps:base"}
                                                        :headers      (app-headers (:slug crm))}
                                                       action))))))
     (is (empty? @requests)))))

(def ^:private refusals
  "By the state the listed action or the app `crm` is in, the requests to run an action that are refused, each
  `[what auth headers id expected]`:

  - `auth`: a user's session, `:admin-key` or `:user-key` (an API key of an admin, or of a group `sales` lets open), or
    a session and a key
  - `headers`: `:crm` or `:sales` (the app's request), `:crm-without-header` (naming the app without the data-app
    header), `:none`, or `[:preview slug-of]` (a dev preview of the app not on the instance, `:sales` or `:crm`)
  - `id`: the action's `:id` or `:entity-id`; `:gone`, which names no action; or the `:implicit-id` or
    `:implicit-entity-id` of an implicit action that `crm` lists
  - `expected`: `:not-allowed`, or with the message it matches; `:no-access`; `:no-perms`; `:not-found`; `:missing` (the
    listed action is archived); or `:ad-hoc-only` (a preview runs no saved action of another type)"
  (let [not-listed [:not-allowed #".*isn't among the app's allowed actions.*"]
        not-here   [:not-allowed "This action can't be run here."]]
    {:live     [["an app that doesn't list the action can't run it, though its viewer opens both apps"
                 :rasta :sales :id not-listed]
                ["by entity id neither" :rasta :sales :entity-id not-listed]
                ["nor can an admin through it" :crowberto :sales :id :not-allowed]
                ["nor an admin's API key" :admin-key :sales :entity-id not-listed]
                ["without the data-app header, naming the app that lists the action grants nothing"
                 :rasta :crm-without-header :id :not-allowed]
                ["even to an admin" :crowberto :crm-without-header :id :not-allowed]
                ["a viewer who can't open the app that lists the action gets a 403" :lucky :crm :id :no-perms]
                ["by entity id too" :lucky :crm :entity-id :no-perms]
                ["an entity id that names no action is not found" :rasta :crm :gone :not-found]
                ["so is it for a request that isn't an app's" :crowberto :none :gone :not-found]
                ["a dev preview with a non-admin's API key is checked as its app's request, so the preview of an app
                  that isn't on the instance is a 404"
                 :user-key [:preview] :id :not-found]
                ["by entity id too" :user-key [:preview] :entity-id :not-found]
                ["and the preview of an app that doesn't list the action runs nothing"
                 :user-key [:preview :sales] :id :not-allowed]
                ["by entity id neither" :user-key [:preview :sales] :entity-id :not-allowed]
                ["an admin's dev preview with a session runs no HTTP action"
                 :crowberto [:preview] :entity-id not-here]
                ["nor of an app that lists it" :crowberto [:preview :crm] :entity-id not-here]
                ["nor with an admin's API key, refused as a request that isn't an app's is"
                 :admin-key [:preview] :entity-id not-here]
                ["by id neither" :admin-key [:preview] :id not-here]
                ["nor of an app that lists it" :admin-key [:preview :crm] :entity-id not-here]
                ["anyone else's is checked as its app's request" :rasta [:preview] :entity-id :not-found]
                ["and runs nothing an app doesn't list" :rasta [:preview :sales] :entity-id :not-allowed]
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
     :archived [["an app that lists an archived action finds it missing" :rasta :crm :id :missing]
                ["by entity id too" :rasta :crm :entity-id :missing]
                ["an app that doesn't list it is refused as before, learning nothing of its state"
                 :rasta :sales :id :not-allowed]
                ["so is a dev preview with an admin's API key" :admin-key [:preview] :entity-id not-here]
                ["by id too" :admin-key [:preview] :id not-here]]
     :disabled [["an app that lists the action but is disabled is not found" :rasta :crm :id :not-found]]
     :folder   [["a viewer of an app that lists the action, whose groups can't read its folder, can't run it"
                 :rasta :crm :id :no-access]
                ["by entity id neither" :rasta :crm :entity-id :no-access]
                ["an app that doesn't list it is refused as before, learning nothing of its folder"
                 :rasta :sales :id :not-allowed]
                ["a viewer who can't open the app gets a 403 as before" :lucky :crm :id :no-perms]]}))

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
        (do-with-listed-action!
         (fn [action requests {:keys [crm sales]}]
           (mt/with-temp [:model/Action           {implicit-id :id implicit :entity_id} {:type :implicit}
                          :model/ImplicitAction   _ {:action_id implicit-id
                                                     :kind      "row/update"
                                                     :table_id  (mt/id :categories)}
                          :model/DataAppAction    _ {:data_app_id (:id crm) :action_id implicit-id}
                          :model/PermissionsGroup {group-id :id} {}
                          :model/Collection       {folder-id :id} {:namespace "data-actions"}]
             (group-access/add-groups! sales [group-id])
             (case state
               :archived (actions.models/update-actions! [{:id (:id action) :archived true}] {:writer :import})
               :disabled (mt/user-http-request :crowberto :put 200 (data-apps.tu/app-url crm) {:enabled false})
               :folder   (actions.models/update-actions! [{:id (:id action) :collection_id folder-id}] {:writer :import})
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
                              :implicit-id        implicit-id
                              :implicit-entity-id implicit}]
                     (doseq [[what auth headers id-kind expected] rows
                             :let [id             (ids id-kind)
                                   entity-id      (if (#{:id :entity-id} id-kind) (:entity_id action) id)
                                   [kind message] (if (vector? expected) expected [expected])
                                   status         ({:not-allowed 403 :no-access 403 :no-perms 403 :ad-hoc-only 400} kind 404)]]
                       (testing what
                         (is (=? (case kind
                                   :not-allowed {:error-code "not-allowed" :message (or message some?)}
                                   :no-access   {:error-code "no-access" :message "You don't have access to this action."}
                                   :no-perms    "You don't have permissions to do that."
                                   :not-found   "Not found."
                                   :missing     {:error-code "action-missing"
                                                 :message    (format "The action %s no longer exists." entity-id)}
                                   :ad-hoc-only (format (str "A data app's dev preview can run only ad-hoc actions, "
                                                             "not the action %d.")
                                                        implicit-id))
                                 (refused-body ctx auth headers id status))))))))))
             (is (empty? @requests)))))))))

(def ^:private runnable-header
  "The bundle's header that names the HTTP actions the viewer runs through the app."
  "X-Metabase-Data-App-Runnable-Actions")

(defn- bundle-response
  "The full response, expecting `status`, to `user`'s request for `app`'s bundle, conditional on `etag` when given."
  ([user status app]
   (bundle-response user status app nil))
  ([user status app etag]
   (mt/user-http-request-full-response
    user :get status (data-apps.tu/app-url app "bundle")
    {:request-options {:headers (cond-> {"x-metabase-client" "data-app"}
                                  etag (assoc "if-none-match" etag))}})))

(defn- runnable
  "The entity ids the runnable header of `response` names."
  [response]
  (json/decode (get-in response [:headers runnable-header])))

(defn- do-with-bundle-app!
  "Call `f` with an app with a bundle that lists the HTTP actions `:a`, in a Data actions folder that Rasta's and
  Lucky's groups for the app read, `:b`, in a folder that no group reads, and `:archived`, in the first folder, by
  entity id, with the id of `:b`'s `:folder-b` and of Rasta's group, `:rasta-group`."
  [f]
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection                 {folder-a :id}    {:namespace "data-actions"}
                     :model/Collection                 {folder-b :id}    {:namespace "data-actions"}
                     :model/Collection                 {coll-id :id}     {:namespace :data-apps}
                     :model/DataApp                    app               {:bundle                 (.getBytes "BUNDLE" "UTF-8")
                                                                          :resource_collection_id coll-id}
                     :model/Action                     {a-id :id a :entity_id} {:type          :http_action
                                                                                :name          (str "a" (mt/random-name))
                                                                                :collection_id folder-a}
                     :model/Action                     {b-id :id b :entity_id} {:type          :http_action
                                                                                :name          (str "b" (mt/random-name))
                                                                                :collection_id folder-b}
                     :model/Action                     {archived-id :id archived :entity_id} {:type          :http_action
                                                                                              :name          (str "c" (mt/random-name))
                                                                                              :collection_id folder-a
                                                                                              :archived      true}
                     :model/PermissionsGroup           {rasta-group :id} {}
                     :model/PermissionsGroup           {lucky-group :id} {}
                     :model/PermissionsGroupMembership _                 {:group_id rasta-group
                                                                          :user_id  (mt/user->id :rasta)}
                     :model/PermissionsGroupMembership _                 {:group_id lucky-group
                                                                          :user_id  (mt/user->id :lucky)}]
        (t2/insert! :model/DataAppAction (for [action-id [a-id b-id archived-id]]
                                           {:data_app_id (:id app) :action_id action-id}))
        (group-access/add-groups! app [rasta-group lucky-group])
        (doseq [group-id [rasta-group lucky-group]]
          (perms/grant-collection-read-permissions! group-id folder-a))
        (f app {:a a :b b :archived archived :folder-b folder-b :rasta-group rasta-group})))))

(deftest bundle-runnable-actions-header-test
  (do-with-bundle-app!
   (fn [app {:keys [a b]}]
     (testing "the bundle names the live listed HTTP actions the viewer can run: those whose folder they read"
       (let [response (bundle-response :rasta 200 app)]
         (is (= [a] (runnable response)))
         (testing "and is kept by the browser alone, which revalidates it each time"
           (is (= "private, no-cache" (get-in response [:headers "Cache-Control"]))))))
     (testing "an admin runs every live one, in entity id order; the archived one is in neither list"
       (is (= (sort [a b]) (runnable (bundle-response :crowberto 200 app))))))))

(deftest bundle-runnable-actions-revalidation-test
  (do-with-bundle-app!
   (fn [app {:keys [a b folder-b rasta-group]}]
     (let [etag (get-in (bundle-response :rasta 200 app) [:headers "ETag"])]
       (is (some? etag))
       (perms/grant-collection-read-permissions! rasta-group folder-b)
       (testing "a revalidation after a grant changes gets a 304 with the viewer's list as it is now"
         (let [response (bundle-response :rasta 304 app etag)]
           (is (= (sort [a b]) (runnable response)))
           (is (= "private, no-cache" (get-in response [:headers "Cache-Control"])))))
       (testing "another viewer who revalidates with the same ETag gets their own list"
         (is (= [a] (runnable (bundle-response :lucky 304 app etag)))))))))

(deftest deleted-listed-action-test
  (do-with-listed-action!
   (fn [action requests {:keys [crm]}]
     (actions.models/delete-actions! [(:id action)])
     (testing "a listed action that was deleted is not found"
       (is (= "Not found." (execute :rasta 404 (:entity_id action) (as-app (:slug crm))))))
     (testing "and is off the app's list"
       (is (not (t2/exists? :model/DataAppAction :data_app_id (:id crm) :action_id (:id action)))))
     (is (empty? @requests)))))

(deftest folder-warning-test
  (mt/with-premium-features #{:data-apps :advanced-permissions}
    (do-with-folder-action!
     (fn [action _requests app folder-id]
       (testing "the group of a viewer who can't read the folder of a listed HTTP action is warned of it"
         (is (=? [{:group_id        (app-group-id app)
                   :missing_actions [{:id (:id action)}]}]
                 (filter (comp seq :missing_actions)
                         (mt/user-http-request :crowberto :get 200
                                               (data-apps.tu/app-url app "group-permission-warnings"))))))
       (testing "and no longer once it reads it"
         (perms/grant-collection-read-permissions! (app-group-id app) folder-id)
         (is (empty? (filter (comp seq :missing_actions)
                             (mt/user-http-request :crowberto :get 200
                                                   (data-apps.tu/app-url app "group-permission-warnings"))))))))))

(deftest tenant-folder-warning-test
  (mt/with-temporary-setting-values [use-tenants true]
    (do-with-folder-action!
     (fn [_action _requests app folder-id]
       (mt/with-additional-premium-features #{:tenants :advanced-permissions}
         (mt/with-temp [:model/Action           {table-action-id :id} {:type :implicit :name "Refund" :collection_id folder-id}
                        :model/DataAppAction    _                      {:data_app_id (:id app) :action_id table-action-id}
                        :model/PermissionsGroup {group-id :id}         {:is_tenant_group true}]
           (group-access/add-groups! app [group-id])
           (perms/grant-collection-read-permissions! group-id folder-id)
           (testing "a tenant group that reads the folder runs the actions the app lists there, its table action as its HTTP
                    action, so neither is warned of"
             (is (empty? (->> (group-access/permission-warnings app)
                              (filter (comp #{group-id} :group_id))
                              (mapcat :missing_actions)))))))))))

(deftest bundle-runnable-implicit-action-test
  (mt/test-helpers-set-global-values!
    (mt/with-premium-features #{:data-apps}
      (mt/with-temp [:model/Collection                 {folder-id :id}  {:namespace "data-actions"}
                     :model/Collection                 {coll-id :id}    {:namespace :data-apps}
                     :model/DataApp                    app              {:bundle                 (.getBytes "BUNDLE" "UTF-8")
                                                                         :resource_collection_id coll-id}
                     :model/Action                     {action-id :id
                                                        entity-id :entity_id} {:type          :implicit
                                                                               :collection_id folder-id}
                     :model/ImplicitAction             _                {:action_id action-id
                                                                         :kind      "row/update"
                                                                         :table_id  (mt/id :categories)}
                     :model/DataAppAction              _                {:data_app_id (:id app) :action_id action-id}
                     :model/PermissionsGroup           {group-id :id}   {}
                     :model/PermissionsGroupMembership _                {:group_id group-id :user_id (mt/user->id :rasta)}]
        (group-access/add-groups! app [group-id])
        (testing "a listed implicit action is runnable for a viewer who reads it, as the execute endpoint checks it"
          (is (= [] (runnable (bundle-response :rasta 200 app))))
          (perms/grant-collection-read-permissions! group-id folder-id)
          (is (= [entity-id] (runnable (bundle-response :rasta 200 app)))))))))

(deftest read-through-grant-test
  (http-actions.tu/do-with-http-action!
   {:name        (str "a" (mt/random-name))
    :type        "http_action"
    :http_action {:service    http-actions.tu/crm-service-eid
                  :parameters [{:slug "deal_id" :type "integer" :required true}]
                  :request    {:method "GET" :path "/api/v2/deals/{{params.deal_id}}"}
                  :response   {:result {:name "string"}}}}
   (constantly (http-actions.tu/json-response 200 {:name "Acme"}))
   {:service-cache {:ttl_seconds 60}}
   (fn [action requests]
     (data-apps.tu/do-with-app-listing!
      [action]
      (fn [crm]
        (data-apps.tu/do-with-app-listing!
         []
         (fn [sales]
           (let [read! (fn [status app]
                         (mt/user-http-request :rasta :post status (format "action/%d/execute" (:id action))
                                               (as-app (:slug app)) {:parameters {"deal_id" 5} :read true}))]
             (testing "a read hook's call runs an action the app lists, as a call does"
               (is (= {:name "Acme"} (read! 200 crm))))
             (testing "and is refused for an action the app doesn't list"
               (is (=? {:error-code "not-allowed"} (read! 403 sales))))
             (is (= 1 (count @requests)))))))))))
