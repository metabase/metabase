(ns metabase.api-keys.core
  (:require
   [metabase.api-keys.db]
   [metabase.api-keys.models.api-key]
   [potemkin :as p]))

(comment
  metabase.api-keys.models.api-key/keep-me
  metabase.api-keys.db/keep-me)

(p/import-vars
 [metabase.api-keys.models.api-key
  generate-key
  key-hash-salt
  prefix])

(p/import-vars
 [metabase.api-keys.db
  api-key-ids-with-scope
  api-key-usage-log-ids-occurred-before
  scopes-of-api-key-users
  update-api-keys-last-used-at!])
