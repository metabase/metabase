(ns metabase.mcp.v2.recipients
  "The recipient vocabulary shared by the v2 MCP tools that deliver email: `alert_write` and `subscription_write`. Both
   accept a Metabase user id or a bare email address. The check of an entry's shape is here. Whether a user may be a
   recipient is a check of the write that each tool seals."
  (:require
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
  (message/msg ["User %d is not active, so it can't be a recipient. Use only user ids from the people list."] user-id))
