(ns metabase-enterprise.database-routing.models
  (:require
   [metabase-enterprise.database-routing.audit :as database-routing.audit]
   [metabase-enterprise.database-routing.common :refer [router-db->destination-db-id]]
   [metabase-enterprise.database-routing.db :as database-routing.db]
   [metabase-enterprise.database-routing.schema :as database-routing.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.audit-app.core :as audit]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features :refer [defenterprise defenterprise-schema]]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.models.database :as database]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.before-update :as t2.before-update]))

(methodical/defmethod t2/table-name :model/DatabaseRouter [_model] :db_router)

(derive :model/DatabaseRouter :metabase/model)

;;; ---------------------------------------------------- Hooks -----------------------------------------------------

(t2/define-before-update :model/DatabaseRouter
  [router]
  (let [changes (t2/changes router)]
    (when (contains? changes :database_id)
      (throw (ex-info (tru "You cannot change the database of a router.") {:status-code 400})))
    router))

(defenterprise hydrate-router-user-attribute
  "Enterprise implementation. Hydrates the router user attribute on the databases"
  :feature :database-routing
  [k databases]
  (mi/instances-with-hydrated-data
   databases k
   (fn [] (database-routing.db/router-user-attributes-by-database (map :id databases)))
   :id
   {:default nil}))

(defenterprise hydrate-router-anonymous-access-granted
  "Enterprise implementation. Hydrates the router's anonymous-access grant on the databases."
  :feature :database-routing
  [k databases]
  (mi/instances-with-hydrated-data
   databases k
   (fn [] (database-routing.db/router-anonymous-access-grants-by-database (map :id databases)))
   :id
   {:default nil}))

(defenterprise hash-input-for-database-routing
  "Enterprise version: the hash input for the FieldValues of the Database with `db-id` when it is subject to database
  routing, with a nil destination while the `:database-routing` feature is unavailable."
  :feature :none
  [db-id]
  (when-let [destination-db-id (some-> db-id driver.u/lib-database router-db->destination-db-id)]
    {:destination-db-id (when (premium-features/has-feature? :database-routing) destination-db-id)}))

(defenterprise anonymous-access-refusing-database-ids
  "The ids among `database-ids` of the router databases not granted anonymous access."
  :feature :none
  [database-ids]
  (into #{}
        (keep (fn [[database-id granted?]] (when-not granted? database-id)))
        (database-routing.db/router-anonymous-access-grants-by-database database-ids)))

(defenterprise-schema db-routing-enabled? :- :boolean
  "Returns whether or not the Lib metadata `db` of a Database is either a router or destination database, even while
  the `:database-routing` feature is unavailable."
  :feature :none
  [db :- ::lib.schema.metadata/database]
  (boolean (or (database-routing.db/router-exists? (:id db))
               (some->> (:router-database-id db)
                        database-routing.db/router-exists?))))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(defn- check-not-destinations
  "Throws a 400 unless every Database with `database-ids` satisfies these rules:

  - it is not a routing destination, since a destination cannot be a router"
  [database-ids]
  (when (and (seq database-ids) (database-routing.db/destination-database-exists? database-ids))
    (throw (ex-info (tru "Cannot make a destination database a router database") {:status-code 400}))))

(defn- check-new-routers
  "Throws a 400 unless the DatabaseRouter `rows` satisfy these rules:

  - no router Database is a routing destination, since a destination cannot be a router"
  [rows]
  (check-not-destinations (mapv :database_id rows)))

(mu/defn create-database-routers! :- [:sequential ::database-routing.schema/database-router]
  "Insert the DatabaseRouter `rows` in one transaction and return them in order, publishing their create event; a
  destination Database is a 400."
  [rows :- [:sequential ::database-routing.schema/database-router.create]]
  (app-db/create-batched! :model/DatabaseRouter rows
                          {:before-create check-new-routers
                           :after-create  #(events/publish-event! :event/database-router-create (events/create-event %))}))

(defn- check-router-updates
  "Throws unless every row of `updates` whose DatabaseRouter `id->stored` holds satisfies these rules:

  - the hooks of the DatabaseRouter accept the row merged into its stored row"
  [updates id->stored]
  (doseq [{id :id :as row} updates
          :let [stored (id->stored id)]
          :when stored]
    (t2.before-update/before-update :model/DatabaseRouter (merge stored (dissoc row :id)))))

(mu/defn update-database-routers! :- :nil
  "Apply `rows`, each an `:id` and its changes, to their DatabaseRouters in one transaction, publishing their update
  event."
  [rows :- [:sequential ::database-routing.schema/database-router.update]]
  (app-db/update-batched! :model/DatabaseRouter rows
                          {:before-update check-router-updates
                           :after-update  (fn [updates id->stored _]
                                            (events/publish-event! :event/database-router-update
                                                                   (events/update-event id->stored updates)))}))

(mu/defn delete-database-routers! :- :nil
  "Delete the DatabaseRouters with `ids` in one transaction, publishing their delete event."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/DatabaseRouter ids
                          {:before-delete #(events/publish-event! :event/database-router-delete (events/delete-event %))}))

(defenterprise delete-database-routers-for-databases!
  "Deletes the Database Routers of the router Databases with `database-ids`, which are being deleted."
  :feature :database-routing
  [database-ids]
  (when (seq database-ids)
    (when-let [router-ids (database-routing.db/router-ids-for-databases (vec database-ids))]
      (delete-database-routers! router-ids))))

(defmethod database/check-stub-for-databases :model/DatabaseRouter
  [_model databases]
  (when (some->> (not-empty (mapv :id databases)) database-routing.db/router-ids-for-databases)
    (throw (ex-info (tru "A database with database routing enabled cannot be turned into a stub.")
                    {:status-code 400}))))

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/DatabaseRouter [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/DatabaseRouter [_model]
  nil)

(defmethod audit/spec :model/DatabaseRouter [_model]
  {:track          [:anonymous_access_granted]
   :track-redacted [:database_id :user_attribute]
   :skip           []
   :details        database-routing.audit/details
   :state          database-routing.audit/state
   :subject        database-routing.audit/subject
   :topics         {:create :database-update
                    :update :database-update
                    :delete :database-update}})
