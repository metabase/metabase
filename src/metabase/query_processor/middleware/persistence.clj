(ns metabase.query-processor.middleware.persistence
  (:require
   [metabase.api.common :as api]
   [metabase.permissions.core :as perms]
   [metabase.transform-table-remapping.core :as transform-table-remapping]
   [metabase.util.match :as match]))

(defn substitute-persisted-query
  "Removes persisted information if user is sandboxed, uses connection impersonation, or is routed to a Destination
  Database, or if queries on its Database read replacement tables, since a persisted model is built from the original
  ones.
  `:persisted-info/native` is set in [[metabase.query-processor.middleware.fetch-source-query]].

  It may be be possible to use the persistence cache with sandboxing and/or impersonation at a later date with further
  work, but for now we skip the cache in these cases."
  [query]
  (if (or (and api/*current-user-id*
               (or (match/match-one query {:query-permissions/sandboxed-table &truthy} true)
                   (perms/impersonation-enforced-for-db? (:database query))
                   (:destination-database/id query)))
          (and (match/match-one query {:persisted-info/native &truthy} true)
               (transform-table-remapping/remapped-database? (:database query))))
    (match/replace query
      {:persisted-info/native &truthy}
      ;; Signal to the SQL QP's independent persisted-cache lookup that it should not use the cache for this
      ;; query. See [[metabase.driver.sql.query-processor/resolve-persisted-source-sql]].
      (-> &match (dissoc :persisted-info/native) (assoc :qp/skip-persisted-cache true)))
    query))
