(ns metabase.notification.status
  "A change of whether Notifications are active, and nothing else: [[NotificationStatusChanges]]."
  ;; no require of this module's namespaces, so that the model namespace can seal one
  (:require
   [metabase.util.malli.schema :as ms]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

(mrec/defproven NotificationStatusChanges [updates :- [:sequential [:map {:closed true}
                                                                    [:id     ms/PositiveInt]
                                                                    [:active :boolean]]]])

(defn status-changes
  "The sealed [[NotificationStatusChanges]] of `updates`, each the `:id` of a Notification with its new `:active` and
  nothing else. Throws when an update holds another column."
  [updates]
  (u.rec/seal! (assoc (rec/draft NotificationStatusChanges) ::updates (vec updates))
               (u.rec/shape-messages [NotificationStatusChanges])))
