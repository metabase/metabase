(ns metabase.notification.core
  "Core functionality for notifications."
  (:require
   [metabase.notification.card]
   [metabase.notification.events.notification]
   [metabase.notification.models]
   [metabase.notification.payload.core]
   [metabase.notification.seed]
   [metabase.notification.send]
   [potemkin :as p]))

(comment
  metabase.notification.card/keep-me
  metabase.notification.events.notification/keep-me
  metabase.notification.models/keep-me
  metabase.notification.payload.core/keep-me
  metabase.notification.seed/keep-me
  metabase.notification.send/keep-me)

(p/import-vars
 [metabase.notification.card
  card-notifications
  notify-card-notifications-deleted!]
 [metabase.notification.models
  assoc-payload-dashboards
  readable-notifications]
 [metabase.notification.payload.core
  notification-payload]
 [metabase.notification.seed
  seed-notification!]
 [metabase.notification.send
  send-notification!
  shutdown!])

(defmacro with-skip-sending-notification
  "Execute `body` with [[metabase.notification.events.notification/*skip-sending-notification?*]] bound to `skip?`."
  [skip? & body]
  `(binding [metabase.notification.events.notification/*skip-sending-notification?* ~skip?]
     ~@body))

(defmacro with-default-options
  "Execute `body` with [[metabase.notification.send/*default-options*]] bound to `options`."
  [options & body]
  `(binding [metabase.notification.send/*default-options* ~options]
     ~@body))
