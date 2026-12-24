(ns metabase.mcp.v2.recipients
  "The recipient vocabulary shared by the v2 MCP tools that deliver email, `alert_write` and `subscription_write`, and
   the errors of a write that they share. Both accept the same two shapes from an agent, a Metabase user id or a bare
   email address. Whether a user may be a recipient is a check of the write."
  (:require
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.notification.write :as notification.write]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn email-recipients
  "The email-handler recipients of a tool's `recipients` list: an integer is a Metabase user, a string is a bare email
   address. Throws a teaching error for anything else."
  [recipients]
  (mapv (fn [recipient]
          (cond
            (int? recipient)     {:type :notification-recipient/user :user_id recipient}
            (u/email? recipient) {:type :notification-recipient/raw-value :details {:value recipient}}
            :else                (common/throw-teaching-error
                                  (message/msg ["Recipient %s is neither a user id nor an email address."] recipient))))
        recipients))

(defn- unknown-user-message
  "The message for a recipient id that the write refuses. It does not say whether the user exists, which the caller may
   not know."
  [[user-id]]
  (message/msg ["No active user with id %d — pass a user id from the people list, or an email address."] user-id))

(defn write-error
  "The teaching error for `report`, the failure report of a notification write, or nil when no failed check has one.
   `check->message` maps the checks that the tool explains to a fn of the check's failure data."
  [check->message report]
  (some (fn [[check ->message]]
          (when-let [failure (get-in report [:failed check])]
            (common/teaching-error (->message (:data failure)))))
        (merge check->message
               {::notification.write/recipients-visible (comp unknown-user-message :hidden)
                ::notification.write/recipients-active  (comp unknown-user-message :inactive)})))
