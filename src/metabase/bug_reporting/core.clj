(ns metabase.bug-reporting.core
  "The facts about this instance that a bug report holds, for other modules."
  (:require
   [metabase.bug-reporting.db]
   [potemkin :as p]))

(comment
  metabase.bug-reporting.db/keep-me)

(p/import-vars
 [metabase.bug-reporting.db
  application-database-details])
