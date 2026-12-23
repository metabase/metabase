(ns metabase.pulse.core
  "API namespace for the `metabase.pulse` module.

  This namespace is deprecated, soon everything will be migrated to notifications."
  (:require
   [metabase.pulse.db]
   [metabase.pulse.models.pulse]
   [metabase.pulse.schema]
   [metabase.pulse.update-alerts]
   [potemkin :as p]))

(comment
  metabase.pulse.db/keep-me
  metabase.pulse.models.pulse/keep-me
  metabase.pulse.schema/keep-me
  metabase.pulse.update-alerts/keep-me)

(p/import-vars
 [metabase.pulse.db
  dashboard-subscription-count-for-channel]
 [metabase.pulse.models.pulse
  card->ref
  maybe-filter-pulse-recipients
  maybe-strip-sensitive-metadata
  retrieve-alert
  retrieve-alerts-for-cards
  retrieve-pulse
  retrieve-pulses
  update-pulse!
  update-pulses!]
 [metabase.pulse.schema
  pulse-channel-cron-string]
 [metabase.pulse.update-alerts
  card-change-invalidates-alerts?
  notify-alerts-deleted!])
