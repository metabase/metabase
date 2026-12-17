(ns metabase.pulse.core
  "API namespace for the `metabase.pulse` module.

  This namespace is deprecated, soon everything will be migrated to notifications."
  (:require
   [metabase.pulse.models.pulse]
   [metabase.pulse.schema]
   [potemkin :as p]))

(comment
  metabase.pulse.models.pulse/keep-me
  metabase.pulse.schema/keep-me)

(p/import-vars
 [metabase.pulse.models.pulse
  card->ref
  maybe-filter-pulse-recipients
  maybe-strip-sensitive-metadata
  retrieve-pulse
  retrieve-pulses
  update-pulse!
  update-pulses!]
 [metabase.pulse.schema
  pulse-channel-cron-string])
