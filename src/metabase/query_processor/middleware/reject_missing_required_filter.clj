(ns metabase.query-processor.middleware.reject-missing-required-filter
  (:require
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.middleware.normalize-query :as normalize]
   [metabase.query-processor.middleware.permissions :as qp.perms]))

(defn- skip-check?
  "Only an entry point that binds [[qp.i/*check-required-filter*]] runs a query that a person or an agent wrote. Saved
  cards and dashboard filter values come from saved content."
  []
  (or (not qp.i/*check-required-filter*)
      (nil? api/*current-user-id*)
      qp.perms/*card-id*
      qp.perms/*param-values-query*
      qp.i/*skip-required-filter-check*))

(defn- can-build-queries?
  "Whether the current user can build new queries on the Table."
  [database-id table-id]
  (perms/user-has-permission-for-tables? (api/current-user-info) :perms/create-queries :query-builder
                                         {table-id database-id}))

(defn- edited-pre-existing-question?
  "Whether [[qp.i/*edited-question-id*]] names a saved question in the Database of `query` that is pre-existing for the
  Table of `violation` and that the current user can read."
  [query violation]
  (when-let [card-id qp.i/*edited-question-id*]
    (when-let [card (lib.metadata/card query card-id)]
      (and (lib-be/pre-existing-question? (:table violation) (:created-at card) (:dataset-query card))
           (try
             (query-perms/check-cards-read-perms (:database query) [card-id])
             true
             (catch clojure.lang.ExceptionInfo _
               false))))))

(defn reject-missing-required-filter
  "Around middleware. Throw a 400 if a query that a person or an agent wrote, run with [[qp.i/*check-required-filter*]]
  bound, starts from a Table whose required filter is in effect and has no first-stage filter on the required field.
  Superusers are checked too. Runs before preprocessing expands segments, so
  only the filters the user wrote count. A user who can't build queries on the Table gets the error of the permissions
  check instead, because this error names the Table. It names the field only when the user's column sandbox keeps it.
  A query run as an edit of a pre-existing question the user can read, named by [[qp.i/*edited-question-id*]], is not
  rejected."
  [qp]
  (fn [query rff]
    (when-not (skip-check?)
      (let [query (normalize/normalize-preprocessing-middleware query)]
        (when-let [violation (lib/required-filter-violation query)]
          (when (and (can-build-queries? (:database query) (-> violation :table :id))
                     (not (edited-pre-existing-question? query violation)))
            ;; a curated message reaches the user, sandboxed users included
            (let [e (lib/required-filter-violation-error violation (perms/sandbox-keeps-field? (:field violation)))]
              (analytics/inc! :metabase-required-filter/rejections {:source "query-run"})
              (throw (ex-info (ex-message e) (assoc (ex-data e) :is-curated true))))))))
    (qp query rff)))
