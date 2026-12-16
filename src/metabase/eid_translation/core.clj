(ns metabase.eid-translation.core
  (:require
   [metabase.eid-translation.impl]
   [metabase.eid-translation.settings]
   [metabase.eid-translation.util]
   [potemkin :as p]))

(comment metabase.eid-translation.impl/keep-me
         metabase.eid-translation.settings/keep-me
         metabase.eid-translation.util/keep-me)

(p/import-vars
 [metabase.eid-translation.impl
  Status
  default-counter
  statuses]
 [metabase.eid-translation.settings
  entity-id-translation-counter
  entity-id-translation-counter!]
 [metabase.eid-translation.util
  ->id
  ->id-or-404
  model->entity-ids->ids])
