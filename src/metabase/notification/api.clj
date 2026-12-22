(ns metabase.notification.api
  (:require
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :as routes.common]
   [metabase.api.util.handlers :as handlers]
   [metabase.notification.api.admin]
   [metabase.notification.api.notification]
   [metabase.notification.api.recipients]
   [metabase.notification.api.unsubscribe]
   [potemkin :as p]))

(p/import-vars
 [metabase.notification.api.notification
  create-notification!
  dashboard-subscription-dashcards
  fetch-notification
  get-notification
  publish-notification-updates!
  update-notification!]
 [metabase.notification.api.recipients
  for-caller])

(def ^{:arglists '([request respond raise])} notification-routes
  "`/api/notification` routes."
  (handlers/routes
   (handlers/route-map-handler
    {"/unsubscribe" 'metabase.notification.api.unsubscribe
     "/admin"       (routes.common/+auth (api.macros/ns-handler 'metabase.notification.api.admin))})
   (routes.common/+auth (api.macros/ns-handler 'metabase.notification.api.notification))))
