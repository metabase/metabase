(ns metabase.mcp.v2.recipients
  "The recipient vocabulary shared by the v2 MCP tools that deliver email: `alert_write` and `subscription_write`. Both
   accept a Metabase user id or a bare email address, and [[classify-shape]] checks the shape of an entry. Whether a user
   may be a recipient of an alert is a check of the write that `alert_write` seals; [[classify-all]] looks up the users
   that `subscription_write` names."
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

(defn- classify
  "The [[classify-shape]] of `recipient`. Throws a teaching error for a user id that is not in `active-user-ids`, the ids
   of the active users among the list's ids."
  [active-user-ids recipient]
  (let [[kind value :as classified] (classify-shape recipient)]
    (when (and (= :user kind) (not (contains? active-user-ids value)))
      (common/throw-teaching-error
       (message/msg ["No active user with id %d — pass a user id from the people list, or an email address."] value)))
    classified))

(defn classify-all
  "Classify each entry of a tool's `recipients` list as `[:user user-id]` or `[:email address]`, reading the active
   users among its ids once, and throw the teaching error of the first entry in order that is neither."
  [recipients]
  (let [user-ids (filterv int? recipients)]
    (mapv (partial classify (if (seq user-ids) (mcp.db/active-user-ids user-ids) #{})) recipients)))

(defn inactive-user-message
  "The teaching message for a recipient id that no active user has."
  [user-id]
  (message/msg ["User %d is not active, so it can't be a recipient. Use only user ids from the people list."] user-id))
