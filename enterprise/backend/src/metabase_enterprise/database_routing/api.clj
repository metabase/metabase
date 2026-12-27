(ns metabase-enterprise.database-routing.api
  (:require
   [metabase-enterprise.database-routing.db :as database-routing.db]
   [metabase-enterprise.database-routing.models :as database-routing.models]
   [metabase-enterprise.database-routing.schema :as database-routing.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.transform-table-remapping.core :as transform-table-remapping]
   [metabase.util :as u]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.core :as warehouses]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.workspaces.core :as workspaces]))

(defn- invalid-destination
  "A pair of the name of `destination` and its error, when its details are not valid for `engine` or when, with
  `check-connection?`, the connection test fails. Else nil."
  [engine check-connection? {:keys [details], n :name}]
  (try
    (driver/validate-db-details! engine details)
    (when check-connection?
      (let [details-or-error (driver.u/with-database-log-context {:name n}
                               (warehouses/test-connection-details engine details))]
        (when (false? (:valid details-or-error))
          [n (dissoc details-or-error :valid)])))
    (catch Throwable e
      [n {:message (ex-message e)}])))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/destination-database"
  "Create new Destination Databases.

  Note that unlike the normal `POST /api/database` endpoint, this endpoint does not test that the database is actually
  reachable before adding it — destination details are not required to be valid at creation time, and an
  unreachable destination is fine."
  [_route-params
   {:keys [check_connection_details]} :- [:map {:closed true}
                                          [:check_connection_details {:optional true} ms/MaybeBooleanValue]]
   {:keys [router_database_id destinations]} :- [:map {:closed true}
                                                 [:router_database_id ms/PositiveInt]
                                                 [:destinations
                                                  [:sequential
                                                   [:map {:closed true}
                                                    [:name               ms/NonBlankString]
                                                    [:details            ::warehouses.schema/database.connection-details]]]]]]
  (workspaces/check-not-in-workspace-mode! "Database routing")
  (api/check-400 (database-routing.db/router-exists? router_database_id))
  (api/check-400 (not (database-routing.db/destination-name-exists? router_database_id (map :name destinations)))
                 "A destination database with that name already exists.")
  (let [{:keys [engine auto_run_queries is_on_demand] :as router-db} (database-routing.db/database router_database_id)]
    (if-let [invalid-destinations (seq (keep #(invalid-destination engine check_connection_details %)
                                             destinations))]
      {:status 400
       :body (into {} invalid-destinations)}
      (u/prog1 (database/create-databases!
                (mapv (fn [{:keys [name details]}]
                        {:name               name
                         :engine             engine
                         :details            details
                         :auto_run_queries   auto_run_queries
                         :is_full_sync       false
                         :is_on_demand       is_on_demand
                         :cache_ttl          nil
                         :router_database_id router_database_id
                         :creator_id         api/*current-user-id*})
                      destinations)
                {:context {:details {:primary_db_name (:name router-db)
                                     :primary_db_id   (:id router-db)}}})
        (run! #(sync/start-initial-sync! % nil) <>)))))

(defn- delete-router!
  [db-id]
  (if-let [router (database-routing.db/router-for-database db-id)]
    (do (database-routing.models/delete-database-routers! [(:id router)])
        1)
    0))

(defn- create-or-update-router!
  [db-id router]
  (let [db (database-routing.db/database db-id)]
    (when-not (driver.u/supports? (:engine db) :database-routing db)
      (throw (ex-info "This database does not support DB routing" {:status-code 400})))
    (if-let [stored (database-routing.db/router-for-database db-id)]
      (do (database-routing.models/update-database-routers! [(assoc router :id (:id stored))])
          1)
      (count (database-routing.models/create-database-routers! [(assoc router :database_id db-id)])))))

(defn- update-anonymous-access-grant!
  [db-id granted?]
  (let [router (database-routing.db/router-for-database db-id)]
    (api/check-400 router "Cannot grant anonymous access to a database that is not a router database")
    (database-routing.models/update-database-routers! [{:id (:id router) :anonymous_access_granted granted?}])
    1))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/router-database/:id"
  "Updates an existing Database with the `user_attribute` to route on. Will either:
  - turn an existing Database into a Router database
  - change the `user_attribute` used to route for an existing Router database, or
  - turn a Router database into a regular Database
  depending on the value of `user_attribute`. A `null` `user_attribute` turns routing off; leaving it out leaves
  routing as it is.

  `anonymous_access_granted` states that anonymous traffic may query this router database. Sent without
  `user_attribute`, it changes only the grant of an existing Router database."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [user_attribute anonymous_access_granted] :as body}
   :- [:map {:closed true}
       [:user_attribute           {:optional true} [:maybe ::database-routing.schema/database-router.user-attribute]]
       [:anonymous_access_granted {:optional true} :boolean]]]
  (workspaces/check-not-in-workspace-mode! "Database routing")
  (let [db (database-routing.db/database id)]
    (api/check-404 db)
    (api/check-400 (not (:router_database_id db)) "Cannot make a destination database a router database")
    (api/check-400 (not (:uploads_enabled db)) "Cannot enable database routing for a database with uploads enabled")
    (api/check-400 (not (:write_data_details db)) "Cannot enable database routing for a database with a write connection configured")
    (api/check-400 (not (:admin_details db)) "Cannot enable database routing for a database with an admin connection configured")
    (api/check-400 (not (database-routing.db/transform-exists-for-source-database? id)) "Cannot enable database routing for a database with transforms")
    (api/check-400 (not (workspaces/workspace-database-exists? id)) "Cannot enable database routing for a database used by a workspace")
    ;; a request without a user attribute only turns routing off, or changes the anonymous access
    (api/check-400 (not (and user_attribute (transform-table-remapping/remapped-in-any-worktree? id)))
                   (str "Cannot enable database routing for a database with table remappings. "
                        "Delete them in every worktree first."))
    (setting/with-database db
      (api/check-400 (not (setting/get :persist-models-enabled)) "Cannot enable database routing for a database with model persistence enabled")
      (api/check-400 (not (setting/get :database-enable-actions)) "Cannot enable database routing for a database with actions enabled")
      (api/check-400 (not (setting/get :database-enable-workspaces)) "Cannot enable database routing for a database with workspaces enabled")))
  (cond
    ;; they didn't specify a user attribute at all => set the anonymous access, if specified
    (not (contains? body :user_attribute))
    (when (some? anonymous_access_granted)
      (update-anonymous-access-grant! id anonymous_access_granted))

    ;; they specified a `nil` user attribute => turn routing off
    (nil? (:user_attribute body))
    (delete-router! id)

    ;; they specified a non-nil user attribute => change the attribute
    :else
    (create-or-update-router! id (cond-> {:user_attribute user_attribute}
                                   (some? anonymous_access_granted)
                                   (assoc :anonymous_access_granted anonymous_access_granted)))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/database-routing` routes"
  (api.macros/ns-handler *ns* api/+check-superuser +auth))
