(ns metabase.query-processor.middleware.reject-missing-required-filter
  (:require
   [metabase.api.common :as api]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.middleware.normalize-query :as normalize]
   [metabase.query-processor.middleware.permissions :as qp.perms]))

(defn- skip-check?
  "Queries with no user are run by Metabase itself, as are queries that read the values of a Table. Saved cards and
  dashboard filter values come from saved content."
  []
  (or (nil? api/*current-user-id*)
      qp.perms/*card-id*
      qp.perms/*param-values-query*
      qp.i/*skip-required-filter-check*))

(defn- can-build-queries?
  "Whether the current user can build queries on the Table with `table-id` in the Database with `database-id`."
  [database-id table-id]
  (perms/user-has-permission-for-tables? (api/current-user-info) :perms/create-queries :query-builder
                                         {table-id database-id}))

(defn reject-missing-required-filter
  "Around middleware. Throw a 400 if an ad-hoc query starts from a Table whose required filter is in effect and has no
  first-stage filter on the required field. Superusers are checked too. Runs before preprocessing expands segments, so
  only the filters the user wrote count. A user who can't build queries on the Table gets the error of the permissions
  check instead, because this error names the Table and the field."
  [qp]
  (fn [query rff]
    (when-not (skip-check?)
      (let [query (normalize/normalize-preprocessing-middleware query)]
        (when-let [violation (lib/required-filter-violation query)]
          (when (can-build-queries? (:database query) (-> violation :table :id))
            ;; a curated message reaches the user, sandboxed users included, so they can add the filter
            (let [e (lib/required-filter-violation-error violation)]
              (throw (ex-info (ex-message e) (assoc (ex-data e) :is-curated true))))))))
    (qp query rff)))
