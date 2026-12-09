(ns metabase.analytics.core
  (:require
   [metabase.analytics.event]
   [metabase.analytics.llm-token-usage]
   [metabase.analytics.prometheus]
   [metabase.analytics.quartz]
   [metabase.analytics.sdk]
   [metabase.analytics.settings]
   [metabase.analytics.stats]
   [metabase.analytics.util]
   [potemkin :as p]))

(comment
  metabase.analytics.event/keep-me
  metabase.analytics.llm-token-usage/keep-me
  metabase.analytics.prometheus/keep-me
  metabase.analytics.quartz/keep-me
  metabase.analytics.sdk/keep-me
  metabase.analytics.settings/keep-me
  metabase.analytics.stats/keep-me
  metabase.analytics.util/keep-me)

(p/import-vars
 [metabase.analytics.llm-token-usage
  track-snowplow!
  track-prometheus!
  track-token-usage!]
 [metabase.analytics.util
  hashed-metabase-token-or-uuid
  uuid->ai-service-hex-uuid]
 [metabase.analytics.prometheus
  background-refresh-collector
  known-labels
  initial-value
  connection-pool-info
  observe-initial-values
  pull-collector
  setup!
  shutdown!]
 [metabase.analytics.quartz
  add-listeners-to-scheduler!]
 [metabase.analytics.sdk
  data-app-client?
  embedding-context?
  embedding-mw
  extract-hostname
  extract-path
  include-sdk-info
  pii-fields-from
  pii-request-info
  with-auth-method!
  with-client! get-client
  with-version! get-version
  without-embedding-client]
 [metabase.analytics.settings
  anon-tracking-enabled
  anon-tracking-enabled!
  instance-creation
  metaplow-url]
 [metabase.analytics.event
  track-event!]
 [metabase.analytics.stats
  environment-type
  legacy-anonymous-usage-stats
  phone-home-stats!])
