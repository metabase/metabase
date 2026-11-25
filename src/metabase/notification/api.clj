(ns metabase.notification.api
  (:require
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :as routes.common]
   [metabase.api.util.handlers :as handlers]
   [metabase.notification.api.admin]
   [metabase.notification.api.notification]
   [metabase.notification.api.unsubscribe]
   [metabase.notification.recipients :as notification.recipients]
   [potemkin :as p]))

(p/import-vars
 [metabase.notification.api.notification
  create-draft
  create-notification!
  list-notifications
  get-notification
  publish-notification-updates!
  unsubscribe-user!
  update-draft
  update-notification!])

(defn- respond-unless-unfiltered
  "Pass `response` to `respond`, or [[notification.recipients/unfiltered-recipient-error]] to `raise` when the
  response's body holds a recipient of an alert or a subscription that was not filtered for the reader."
  [respond raise response]
  (if-let [error (notification.recipients/unfiltered-recipient-error (:body response))]
    (raise error)
    (respond response)))

(defn- recipients-filtered
  [handler]
  (fn [request respond raise]
    (handler request (partial respond-unless-unfiltered respond raise) raise)))

(def ^{:arglists '([handler])} +recipients-filtered
  "Wrap `handler` so that a response whose body holds a recipient of an alert or a subscription that was not filtered
  for the reader is a 500 with the guard's message. The check runs before the body is encoded, so the error replaces
  the response's status."
  (routes.common/wrap-middleware-for-open-api-spec-generation recipients-filtered))

(def ^{:arglists '([request respond raise])} notification-routes
  "`/api/notification` routes."
  (+recipients-filtered
   (handlers/routes
    (handlers/route-map-handler
     {"/unsubscribe" 'metabase.notification.api.unsubscribe
      "/admin"       (routes.common/+auth (api.macros/ns-handler 'metabase.notification.api.admin))})
    (routes.common/+auth (api.macros/ns-handler 'metabase.notification.api.notification)))))
