(ns metabase.events.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

;;; TODO -- move these into appropriate modules.

(defonce ^:private lifecycle-topics
  (atom #{}))

(mu/defn event-schema
  "Get the Malli schema we should use for events of `topic`. By default, this looks in our registry for a schema
  matching the event topic name; if it fails to find one, it falls back to `:map`."
  [topic :- keyword?]
  (or (mr/registered-schema topic)
      (when (contains? @lifecycle-topics topic)
        ::lifecycle)
      :map))

(defn with-hydrate
  "Given a malli entry schema of a map, return a new entry schema with an additional option
  to hydrate information when sending system event notifications.

    (events.notification/hydrate! [:map
                                    (-> [:user_id :int] (with-hydrate :user [:model/User :email]))]
                                  {:user_id 1})
    ;; => {:user_id 1
           :user    {:email \"ngoc@metabase.com\"}}"
  [entry-schema k model]
  (assert (#{2 3} (count entry-schema)) "entry-schema must have 2 or 3 elements")
  (let [[entry-key option schema] (if (= 2 (count entry-schema))
                                    [(first entry-schema) {} (second entry-schema)]
                                    entry-schema)]
    [entry-key (assoc option :hydrate {:key   k
                                       :model model})
     schema]))

;; collection events

(mr/def :event/collection-read
  [:map {:closed true}
   [:user-id  pos-int?]
   [:object   [:fn #(t2/instance-of? :model/Collection %)]]])

;; dashboard events

(mr/def :event/dashboard-read
  [:map {:closed true}
   [:user-id   [:maybe pos-int?]]
   [:object-id [:maybe pos-int?]]])

;; user events

(mr/def ::user
  [:map {:closed true}
   [:user-id pos-int?]])

(mr/def :event/user-login  ::user)
(mr/def :event/user-joined ::user)

(mr/def :event/password-reset-forced
  ;; the admin who forced the reset, and the user it locked out
  [:map {:closed true}
   [:user-id ::lib.schema.id/user]
   [:object  [:fn #(t2/instance-of? :model/User %)]]])

(mr/def :event/user-invited
  [:map {:closed true}
   [:object [:map
             [:email ms/Email]
             [:is_from_setup {:optional true} :boolean]
             [:first_name    {:optional true} [:maybe :string]]
             [:invite_method {:optional true} :string]
             [:invite_target {:optional true}
              [:map
               [:type [:enum "dashboard" "question"]]
               [:id   ms/PositiveInt]
               [:name ms/NonBlankString]]]
             [:sso_source    {:optional true} [:maybe [:or :keyword :string]]]]]
   [:details {:optional true}
    [:map {:closed true}
     [:invitor [:map {:closed true}
                [:email                       ms/Email]
                [:first_name {:optional true} [:maybe :string]]]]]]])

;; session events

(mr/def :event/session-revoked
  [:map {:closed true
         :doc    "The per-user rows of a revoke by criteria: each User whose sessions went, with how many went."}
   [:user-id pos-int?]
   [:details [:map {:closed true}
              [:criteria :map]]]
   [:objects [:sequential [:map {:closed true}
                           [:id    pos-int?]
                           [:count pos-int?]]]]])

(mr/def :event/sessions-revoked
  ;; the one summary row a revoke by criteria writes. No `:model`: the call is about a set of sessions picked out by
  ;; criteria, not about any one object.
  [:map {:closed true}
   [:user-id pos-int?]
   [:details [:map {:closed true}
              [:criteria  :map]
              [:count     ms/IntGreaterThanOrEqualToZero]
              [:remaining ms/IntGreaterThanOrEqualToZero]]]])

;; OAuth client events

(mr/def :event/oauth-client-revoked
  [:map {:closed true
         :doc    "One object per revoked OAuthClient, with its count of tokens revoked and the users who held them."}
   [:user-id ::lib.schema.id/user]
   [:objects [:sequential [:map {:closed true}
                           [:id      ::lib.schema.id/oauth-client]
                           [:details [:map {:closed true}
                                      [:client_id      :string]
                                      [:client_name    [:maybe :string]]
                                      [:tokens_revoked ms/IntGreaterThanOrEqualToZero]
                                      [:user_ids       [:sequential ::lib.schema.id/user]]]]]]]])

(mr/def :event/oauth-clients-revoked
  [:map {:closed true}
   [:user-id ::lib.schema.id/user]
   [:details [:map {:closed true}
              [:criteria       :map]
              [:count          ms/IntGreaterThanOrEqualToZero]
              [:tokens_revoked ms/IntGreaterThanOrEqualToZero]
              [:remaining      ms/IntGreaterThanOrEqualToZero]]]])

;; table events

(mr/def :event/table-read
  [:map {:closed true}
   [:user-id  pos-int?]
   [:object [:fn #(t2/instance-of? :model/Table %)]]])

(mr/def ::permission-failure
  [:map {:closed true}
   [:user-id [:maybe pos-int?]]
   [:object [:maybe [:fn #(boolean (t2/model %))]]]
   [:has-access {:optional true} [:maybe :boolean]]])

(mr/def :event/read-permission-failure   ::permission-failure)
(mr/def :event/write-permission-failure  ::permission-failure)
(mr/def :event/update-permission-failure ::permission-failure)

(mr/def :event/create-permission-failure
  [:map {:closed true}
   [:user-id [:maybe pos-int?]]
   [:model [:or :keyword :string]]])

;; Enterprise remote sync events

(mr/def :event/remote-sync
  [:map
   [:sync-type [:enum :initial :incremental :full "import" "export"]]
   [:collection-id [:maybe ms/NonBlankString]]
   [:user-id [:maybe pos-int?]]
   [:timestamp [:maybe :any]]
   [:branch {:optional true} [:maybe :string]]
   [:status {:optional true} [:maybe [:enum "success" "error"]]]
   [:version {:optional true} :string]
   [:message {:optional true} [:maybe :string]]])

;; A remote sync worktree was created, empty until someone working in it pulls.
(mr/def :event/remote-sync-worktree-create
  [:map {:closed true}
   [:worktree-id pos-int?]])

;; security advisory events

(mr/def :event/security-advisory-match
  [:map {:closed true}
   [:object [:fn #(t2/instance-of? :model/SecurityAdvisory %)]]])

(defn register-lifecycle-topic!
  "Have the events of `topic`, made by the writes of rows, checked against the lifecycle schema."
  [topic]
  (when-not (contains? @lifecycle-topics topic)
    (swap! lifecycle-topics conj topic))
  nil)

(mr/def ::lifecycle.change
  "The change of one row in a lifecycle event: the row after the write as `:object`, absent for a delete, the row
  before it as `:previous-object`, absent for a create."
  [:map {:closed true}
   [:object {:optional true} [:map]]
   [:previous-object {:optional true} [:map]]])

(mr/def ::context
  "What the writes of one action say of themselves: `:revision-message`, the message of the Revisions they make;
  `:archived-with`, the `[model id]` of the entity whose archive or restore carried their rows; and `:details`, a map
  the audit log records."
  [:map {:closed true}
   [:revision-message {:optional true} [:maybe :string]]
   [:archived-with {:optional true} [:tuple :keyword pos-int?]]
   [:details {:optional true} [:map]]])

(mr/def ::write-opts
  "The options the write functions of most models take: `:writer`, who writes when it is not a user, and `:context`."
  [:maybe [:map {:closed true}
           [:writer  {:optional true} [:enum :import :revert :replacement :sync :cascade]]
           [:context {:optional true} [:maybe ::context]]]])

(mr/def ::lifecycle
  "A lifecycle event, such as `:event/card-update`: the `:changes` of the rows of one model that one action created,
  updated or deleted, the `:user-id` of the user who made all of them, nil for a write without a user, the
  `:writer` when it is not a user's own write, such as `:import` or `:revert`, and the `:context` they share."
  [:map {:closed true}
   [:changes [:sequential ::lifecycle.change]]
   [:user-id [:maybe pos-int?]]
   [:writer {:optional true} :keyword]
   [:context {:optional true} ::context]])
