(ns metabase-enterprise.permission-debug.core
  "The API of the permission-debug module for other modules: who a permission check is about, and the reasons behind
  what a person or a group gets on a Database, a Table or a Collection. The Metabot doctor reads permissions through
  it.

  Some results hold the values of a person's login attributes and the names of routing destination Databases, which
  can be such a value. A caller that shows a result to somebody else than an admin of this instance must leave them
  out."
  (:require
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase-enterprise.permission-debug.reasons :as reasons]
   [potemkin :as p]))

(comment permission-debug.db/keep-me
         reasons/keep-me)

(p/import-vars
 [permission-debug.db
  collection]
 [reasons
  collection-reasons
  database-reasons
  group-collection-reasons
  group-table-reasons
  subject-group
  subject-groups-named
  subject-user
  subject-users-named
  table-reasons
  user-routes])
