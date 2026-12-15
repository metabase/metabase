(ns metabase-enterprise.database-routing.common
  (:require
   [metabase-enterprise.database-routing.db :as database-routing.db]
   [metabase.api.common :as api]
   [metabase.driver.util :as driver.u]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^:private *anonymous-router-access*
  "Determines how anonymous traffic (no `api/*current-user-id*` bound) is treated when it tries to access the router database:
  - `:if-granted` => reject it unless anonymous access has been granted to the database
  - `:always` => accept it (enables things like sync)
  - `nil` (or anything else) => reject it with an error"
  nil)

(defenterprise do-with-anonymous-router-access
  "Enterprise version. Calls `thunk` with no current user, always hitting the router database."
  :feature :none
  [thunk]
  (binding [api/*current-user-id*     nil
            *anonymous-router-access* :always]
    (thunk)))

(defenterprise do-with-database-routing-off-if-granted
  "Enterprise version. Calls the function, allowing access to the router database only if an admin has granted anonymous access."
  :feature :none
  [thunk]
  (binding [*anonymous-router-access* :if-granted]
    (thunk)))

(defn- user-attribute
  "The user attribute the router `db`, the Lib metadata of a Database, routes on; read from the app DB only when `db` was
  converted in memory and so lacks it."
  [db]
  (if (contains? db :router-user-attribute)
    (:router-user-attribute db)
    (database-routing.db/router-user-attribute (:id db))))

(defn- refuse-anonymous-access!
  "The thrown message must not name the database: anonymous viewers see it."
  [db]
  (log/warnf (str "Refusing an anonymous query: database %d (%s) has database routing enabled and"
                  " anonymous_access_granted is false.")
             (:id db) (:name db))
  (throw (ex-info (tru "This database does not allow anonymous access.")
                  {:status-code                  400
                   :anonymous-access-not-granted true
                   :router-database-id           (:id db)})))

(defn- router-db->destination-db-id*
  [is-anonymous-user? user-attributes is-superuser? db]
  (when-let [attr-name (user-attribute db)]
    (let [database-name (get user-attributes attr-name)]
      (cond
        (= :if-granted *anonymous-router-access*)
        (when-not (database-routing.db/router-anonymous-access-granted? (:id db))
          (refuse-anonymous-access! db))

        is-anonymous-user?
        (when-not (= :always *anonymous-router-access*)
          (throw (ex-info (tru "Anonymous users cannot access a database with routing enabled.")
                          {:status-code              400
                           :database-routing-enabled true
                           :database-id              (:id db)
                           :database-name            (:name db)})))

        (= database-name "__METABASE_ROUTER__")
        nil

        ;; superusers default to the Router Database
        (and (nil? database-name)
             is-superuser?)
        nil

        ;; non-superusers get an error
        (nil? database-name)
        (throw (ex-info (tru "Required user attribute is missing. Cannot route to a Destination Database.")
                        {:database-name database-name
                         :router-database-id (:id db)
                         :status-code 400}))

        :else
        (or (database-routing.db/destination-database-id (:id db) database-name)
            (throw (ex-info (tru "Database Routing error: No Destination Database with slug `{0}` found."
                                 database-name)
                            {:database-name database-name
                             :router-database-id (:id db)
                             :status-code 400})))))))

(defn router-db->destination-db-id
  "The ID of the destination database that the current user's queries against `db`, the Lib metadata of a Database,
  are routed to, or nil when `db` is not a Router Database or no user is bound in [[do-with-anonymous-router-access]];
  throws when no user is bound outside it."
  [db]
  (router-db->destination-db-id*
   (nil? api/*current-user-id*)
   (when api/*current-user-id* (api/current-user-attributes))
   api/*is-superuser?*
   db))

(defenterprise unroutable-database-ids
  "Enterprise version. The ids among `database-ids` of the Router Databases that give the current user no connection,
  as [[router-db->destination-db-id]] would refuse them: a non-admin lacks the routing attribute, or the attribute
  names neither the router itself nor one of its Destination Databases. An admin with no user attributes costs no
  statement; anyone else costs one for all of `database-ids`, and one more for each router whose attribute they have."
  :feature :none
  [database-ids]
  (let [attributes (when api/*current-user-id* (api/current-user-attributes))]
    (if (and api/*is-superuser?* (empty? attributes))
      #{}
      (into #{}
            (keep (fn [[router-id attribute-name]]
                    (let [database-name (get attributes attribute-name)]
                      (when (cond
                              (= database-name "__METABASE_ROUTER__") false
                              (nil? database-name)                    (not api/*is-superuser?*)
                              (not (string? database-name))           true
                              :else                                   (nil? (database-routing.db/destination-database-id
                                                                             router-id database-name)))
                        router-id))))
            (database-routing.db/router-user-attributes-by-database (vec database-ids))))))

(defenterprise routed-database
  "Enterprise version. The Lib metadata of the destination Database that the current user's connections to `database`
  go to, or nil when
  they go to `database` itself; with no user bound, a router is refused outside [[do-with-anonymous-router-access]]."
  :feature :none
  [database]
  (when-not (and (nil? api/*current-user-id*) (= :always *anonymous-router-access*))
    (when-let [destination-id (router-db->destination-db-id database)]
      (premium-features/assert-has-feature :database-routing (tru "Database Routing"))
      (driver.u/lib-database destination-id))))

(defenterprise routed-user?
  "Whether the current user's queries against ANY router database they can view data from resolve to a destination
  database rather than the router itself, mirroring [[router-db->destination-db-id*]]. Routers whose
  `:perms/view-data` is `:blocked` for the user are ignored: they cannot run anything against them, so routing there
  doesn't change what they see. A user whose attribute is the `__METABASE_ROUTER__` sentinel is not routed. A superuser
  missing the attribute defaults to the router, so is not routed, but a superuser whose attribute names a destination
  database is routed like anyone else. A non-admin missing the attribute would be refused at query time, so counts as
  routed here (fail closed). Uses `:feature :none` so a routed user is recognized even when the `:database-routing`
  feature is momentarily unavailable. Throws if no current user is bound."
  :feature :none
  []
  (boolean
   (if api/*current-user-id*
     (let [attributes        (api/current-user-attributes)
           routes-on-value?  (fn [value]
                               (if (nil? value)
                                 (not api/*is-superuser?*)
                                 (not= "__METABASE_ROUTER__" value)))]
       ;; An admin needs an explicit routing value. If none of their attributes can route them,
       ;; no configured router can change the answer.
       (when (or (not api/*is-superuser?*) (some routes-on-value? (vals attributes)))
         (let [routing-db-ids (into []
                                    (keep (fn [[db-id attribute-name]]
                                            (when (routes-on-value? (get attributes attribute-name))
                                              db-id)))
                                    (database-routing.db/all-router-user-attributes))]
           (some #(not= :blocked %)
                 (vals (perms/some-table-in-database-permissions-for-user (perms/user-info api/*current-user-id*)
                                                                          :perms/view-data
                                                                          routing-db-ids))))))
     ;; If no *current-user-id* is bound we can't check for routing, so we should throw in this case to avoid
     ;; returning `false` for users who should actually be routed.
     (throw (ex-info (str (tru "No current user found"))
                     {:status-code 403})))))

(defenterprise routing-token-for-db
  "Database-routing fingerprint for the current user on router `db-id` (the resolved destination
  database id), or nil when the user resolves to the router db itself (admins, or non-admins
  routed via the __METABASE_ROUTER__ sentinel) or when `db-id` is not a router database. May
  throw when a routed non-admin is missing the required routing attribute."
  :feature :none
  [db-id]
  (when-let [dest (router-db->destination-db-id (driver.u/lib-database db-id))]
    {:destination-db-id dest}))

(defn assert-not-direct-destination-access!
  "Throws a 403 when `db`, the Lib metadata of a Database, is a destination database: a destination is reachable only
  through its router, and a direct query bypasses the router's attribute check, and with it tenant isolation."
  [db]
  (when (:router-database-id db)
    (throw (ex-info (tru "You cannot query a destination database directly.")
                    {:status-code 403}))))

(defenterprise check-allowed-access!
  "Throws a 403 if `db`, the Lib metadata of a Database, is a destination database: connections to a destination are only
  made through its router, by [[metabase.driver.connection/connection-database]], even while the `:database-routing`
  feature is unavailable."
  :feature :none
  [db]
  (assert-not-direct-destination-access! db))
