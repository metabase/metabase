(ns metabase.users.core
  (:require
   [metabase.users.db]
   [metabase.users.util]
   [potemkin :as p]))

(comment metabase.users.db/keep-me
         metabase.users.util/keep-me)

(p/import-vars
 [metabase.users.db
  user-group-ids-for-users
  users-matching
  users-with-email]
 [metabase.users.util
  check-self-or-superuser
  fetch-user
  filter-clauses-without-paging
  invite-user!
  maybe-set-user-group-memberships!
  recipient-tenant-filter
  visible-user-ids])
