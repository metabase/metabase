(ns metabase.mcp.v2.recipients
  "The recipient vocabulary shared by the v2 MCP tools that deliver email — `alert_write` and
   `subscription_write`. Both accept the same two shapes from an agent, a Metabase user id or a
   bare email address, and must reject the same inputs; they differ only in how the accepted
   recipient is stored (a notification recipient vs. a pulse channel recipient), which is why the
   validation lives here and the shaping stays in each tool."
  (:require
   [metabase.mcp.db :as mcp.db]
   [metabase.mcp.v2.common :as common]
   [metabase.mcp.v2.message :as message]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn classify-shape
  "Classify one entry of a tool's `recipients` list by its shape as `[:user user-id]` or `[:email address]`. Throws a
   teaching error for anything else."
  [recipient]
  (cond
    (int? recipient)         [:user recipient]
    (u/email? recipient)     [:email recipient]
    :else
    (common/throw-teaching-error
     (message/msg ["Recipient %s is neither a user id nor an email address."] recipient))))

(defn inactive-user-message
  "The teaching message for a recipient id that no active user has."
  [user-id]
  (message/msg ["No active user with id %d — pass a user id from the people list, or an email address."] user-id))

(defn classify
  "[[classify-shape]], and a teaching error for an id no active user has — that one would otherwise surface as a
   foreign key violation at insert time."
  [recipient]
  (let [[kind value :as classified] (classify-shape recipient)]
    (when (and (= :user kind) (not (mcp.db/active-user-exists? value)))
      (common/throw-teaching-error (inactive-user-message value)))
    classified))
