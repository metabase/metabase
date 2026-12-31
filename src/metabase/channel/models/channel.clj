(ns ^{:added "0.51.0"} metabase.channel.models.channel
  (:require
   [malli.core :as mc]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.channel.db :as channel.db]
   [metabase.channel.schema :as channel.schema]
   [metabase.events.core :as events]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------------- Setup --------------------------------------------------------

(methodical/defmethod t2/table-name :model/Channel         [_model] :channel)
(methodical/defmethod t2/table-name :model/ChannelTemplate [_model] :channel_template)

(doto :model/Channel
  (derive :metabase/model)
  (derive :hook/timestamped?))

(doto :model/ChannelTemplate
  (derive :metabase/model)
  (derive :hook/timestamped?))

;;; ------------------------------------------------------- Setup --------------------------------------------------------

(def ^:private RowTimestamp
  "A `created_at`/`updated_at` column: a `java.time` value on the way out, and -- because a notification update echoes
  back the channel and template it was handed -- the ISO string it was encoded as on the way back in."
  [:maybe [:or ms/TemporalInstant ms/TemporalString]])

(defn- stringify-auth-info-keys
  "An HTTP channel's `:auth-info` is keyed by the header or parameter names the user chose, so it is string-keyed, as
  `::channel.schema/http-details` says, rather than keywordized like the rest of the details."
  [details]
  (cond-> details
    (map? (:auth-info details)) (update :auth-info update-keys u/qualified-name)))

(def ^:private details-transform
  (update (mi/transform-encrypted-json "channel.details") :out #(comp stringify-auth-info-keys %)))

(t2/deftransforms :model/Channel
  {:type    (mi/transform-validator mi/transform-keyword (partial mi/assert-namespaced "channel"))
   :details details-transform})

(t2/deftransforms :model/ChannelTemplate
  {:channel_type  (mi/transform-validator mi/transform-keyword (partial mi/assert-namespaced "channel"))
   :details       mi/transform-json})

(mr/def ::Channel
  "Channel schema."
  [:map {:closed true}
   [:name                         string?]
   [:type                         :keyword]
   [:details     {:optional true} [:maybe ::channel.schema/channel.details]]
   [:active      {:optional true} :boolean]
   [:description {:optional true} [:maybe string?]]
   [:id          {:optional true} ms/PositiveInt]
   [:created_at  {:optional true} RowTimestamp]
   [:updated_at  {:optional true} RowTimestamp]])

(def ^:private channel-template-entries
  "Entries every channel template has, whatever its `:channel_type`."
  [[:id           {:optional true} ms/PositiveInt]
   [:name         {:optional true} ms/NonBlankString]
   [:channel_type                  [:fn {:json-schema {:type "string"}} #(= "channel" (-> % keyword namespace))]]])

(def ^:private channel-template-row-entries
  "[[channel-template-entries]] plus the timestamps a stored template carries. Kept out of the user-provided schema
  below, which describes a request body rather than a row."
  (into channel-template-entries
        [[:created_at {:optional true} RowTimestamp]
         [:updated_at {:optional true} RowTimestamp]]))

(mr/def ::ChannelTemplate
  "Channel Template schema."
  [:merge
   (into [:map {:closed true}] channel-template-row-entries)
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp keyword :channel_type)}
    [:channel/email [:map {:closed true} [:details ::channel.schema/channel-template.email-details]]]
    [::mc/default   [:map {:closed true} [:details {:optional true} :nil]]]]])

(mr/def ::ChannelTemplateUserProvided
  "Channel Template schema for API-provided templates. Does not allow handlebars-resource."
  [:merge
   (into [:map {:closed true}] channel-template-entries)
   [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
            :dispatch         (comp keyword :channel_type)}
    [:channel/email [:map {:closed true} [:details ::channel.schema/channel-template.email-details.user-provided]]]
    [::mc/default   [:map {:closed true}]]]])

;;; ------------------------------------------------------- Hooks --------------------------------------------------------

(defn check-type-and-details
  "Throws a 400 unless the `:details` of `channel` match the schema of its `:type`."
  [{:keys [type details]}]
  (let [channel-type (some-> type keyword)
        schema       (channel.schema/channel-type->details-schema channel-type)
        details      (some-> details json/encode json/decode+kw stringify-auth-info-keys)]
    (when-not (and schema (mr/validate (if (= channel-type :channel/email) [:maybe schema] schema) details))
      (throw (ex-info (tru "The details of a channel must fit its type.") {:status-code 400})))))

(t2/define-before-update :model/Channel
  [channel]
  (let [changes (t2/changes channel)]
    (when (or (contains? changes :type) (contains? changes :details))
      (check-type-and-details channel))
    (cond-> channel
      (false? (:active changes)) (assoc :name (channel.db/deactivated-name-clause (when (contains? changes :name) (:name channel)))))))

(defn- check-valid-channel-template
  "Throws unless `channel-template` matches [[::ChannelTemplate]]."
  [channel-template]
  (mu/validate-throw ::ChannelTemplate channel-template))

(defn- log-template-change!
  "Log template creation or update with relevant details for observability."
  [action {:keys [channel_type details] :as _instance}]
  (let [template-type (keyword (:type details))]
    (log/infof "ChannelTemplate %s: channel_type=%s template_type=%s"
               (name action) channel_type template-type)
    (analytics/inc! (case action
                      :create :metabase-notification/template-create
                      :update :metabase-notification/template-update)
                    {:channel-type channel_type})))

(t2/define-before-insert :model/ChannelTemplate
  [instance]
  (check-valid-channel-template instance)
  instance)

(t2/define-before-update :model/ChannelTemplate
  [instance]
  (when (some-> (:channel_type (t2/changes instance)) keyword (not= (keyword (:channel_type (t2/original instance)))))
    (throw (ex-info (tru "You cannot change the channel type of a channel template.") {:status-code 400})))
  (check-valid-channel-template instance)
  instance)

(t2/define-after-insert :model/ChannelTemplate
  [instance]
  (log-template-change! :create instance)
  instance)

(t2/define-after-update :model/ChannelTemplate
  [instance]
  (log-template-change! :update instance)
  instance)

;; Currently only email channel has templates, but this is extensible
(def ^:private template-channel-labels [{:channel-type :channel/email}])

(defmethod analytics.core/known-labels :metabase-notification/template-create [_] template-channel-labels)
(defmethod analytics.core/known-labels :metabase-notification/template-update [_] template-channel-labels)

;;; ----------------------------------------------------- Permissions ----------------------------------------------------

(defn- can-manage-channels?
  "Whether the current user can read, create and write Channels and ChannelTemplates: a superuser, or anyone with the
  `:setting` application permission."
  []
  (boolean
   (or (mi/superuser?)
       (perms/current-user-has-application-permissions? :setting))))

(methodical/defmethod t2/batched-hydrate [:model/Channel :can_read]
  "Whether the current user can read each of `channels`, answered once for all of them."
  [_model k channels]
  (mi/vary-meta-each channels k (can-manage-channels?)))

(methodical/defmethod t2/batched-hydrate [:model/Channel :can_write]
  "Whether the current user can write each of `channels`, answered once for all of them."
  [_model k channels]
  (mi/assoc-each channels k (can-manage-channels?)))

(methodical/defmethod t2/batched-hydrate [:model/ChannelTemplate :can_write]
  "Whether the current user can write each of `templates`, answered once for all of them."
  [_model k templates]
  (mi/assoc-each templates k (can-manage-channels?)))

(defmethod mi/can-create? :model/Channel
  [_model _channel]
  (can-manage-channels?))

(defmethod mi/can-create? :model/ChannelTemplate
  [_model _template]
  (can-manage-channels?))

(methodical/defmethod mi/to-json :model/Channel
  "Only include `:details` for callers who can write the channel, matching `remove-details-if-needed` in the channel
  API. Encoding at the model boundary keeps every response that returns a Channel consistent."
  [channel json-generator]
  (next-method (if (mi/can-write? (t2/hydrate channel :can_write))
                 channel
                 (dissoc channel :details))
               json-generator))

;;; ------------------------------------------------------- Writes -------------------------------------------------------

(defn- publish-channel-creates
  "Publish the create event of the Channels `created`."
  [created]
  (events/publish-event! :event/channel-create (events/create-event created)))

(defn check-default-worktree
  "Throws a 400 when this thread works in a remote sync worktree other than the default one, where Channels cannot be
  created, changed or deleted."
  []
  ;; the alerts and subscriptions that send to a Channel live only in the default worktree, and a deactivation in
  ;; another worktree finds none of them to clean up
  (mdb/check-default-worktree (tru "Webhooks can only be changed in the default worktree.")))

(mu/defn create-channels! :- [:sequential ::channel.schema/channel]
  "Insert the Channel `rows` in one transaction, publish their create event, and return them in order."
  [rows :- [:sequential ::channel.schema/channel.create]]
  (check-default-worktree)
  (run! check-type-and-details rows)
  (mdb/create-batched! :model/Channel rows {:after-create publish-channel-creates}))

(defmulti delete-for-channels!
  "Deletes the rows of `model` that belong to the Channels with `channel-ids`, which a model that follows its Channels
  implements with its own write function, publishing its events with the `:context` of `opts`."
  {:arglists '([model channel-ids opts])}
  (fn [model _channel-ids _opts] model))

(defn- delete-destinations-of!
  "Delete the PulseChannels and the NotificationHandlers of the Channels with `channel-ids`."
  [channel-ids]
  (when (seq channel-ids)
    (doseq [model [:model/PulseChannel :model/NotificationHandler]]
      ;; loads the namespace that implements the method, which this one cannot require
      (t2/resolve-model model)
      (delete-for-channels! model channel-ids nil))))

(defn- prepare-channel-updates
  "The `updates` of the Channels of `id->stored` that change a column, without the columns that already hold the value, so
  that deactivating an inactive Channel does not rename it, after deleting the PulseChannels and NotificationHandlers of
  the active Channels that they deactivate."
  [updates id->stored]
  (let [changed (into []
                      (keep (fn [{:keys [id] :as update}]
                              (when-let [channel (id->stored id)]
                                (when-let [changes (not-empty (into {} (remove (fn [[k v]] (= v (get channel k)))) (dissoc update :id)))]
                                  (assoc changes :id id)))))
                      updates)]
    (delete-destinations-of! (into [] (comp (filter #(false? (:active %))) (map :id) (filter (comp :active id->stored)))
                                   changed))
    changed))

(defn- publish-channel-updates
  "Publish the update event of the Channels that `updates` changes, as stored before in `id->stored` and after in
  `id->updated`."
  [updates id->stored id->updated]
  (events/publish-event! :event/channel-update
                         (events/update-event id->stored updates {:objects id->updated})))

(mu/defn update-channels! :- :nil
  "Apply `updates`, each the id of a Channel and the columns to set, in one transaction, publishing their update
  event. Deactivating an active Channel first deletes its PulseChannels and NotificationHandlers, which archives each
  Pulse and deactivates each Notification left with nothing to send to, and its before-update hook renames it. Throws a
  400 outside the default remote sync worktree."
  [updates :- [:sequential ::channel.schema/channel.update]]
  (check-default-worktree)
  (mdb/update-batched! :model/Channel updates {:before-update prepare-channel-updates
                                               :after-update  publish-channel-updates
                                               :reread?       true}))

(defn- publish-channel-deletes
  "Publish the delete event of the Channels `channels`."
  [channels]
  (events/publish-event! :event/channel-delete (events/delete-event channels)))

(mu/defn delete-channels! :- :nil
  "Delete the Channels with `ids` in one transaction, publishing their delete event. Throws a 400 outside the default
  remote sync worktree."
  [ids :- [:sequential ms/PositiveInt]]
  (check-default-worktree)
  (mdb/delete-batched! :model/Channel ids {:before-delete publish-channel-deletes}))

(mu/defn check-channel-templates :- :nil
  "Throws what inserting the ChannelTemplate `rows` would throw for the first of them that is invalid."
  [rows :- [:sequential ::channel.schema/channel-template.create]]
  (run! check-valid-channel-template rows)
  nil)

(defn- publish-channel-template-creates
  "Publish the create event of the ChannelTemplates `created`."
  [created]
  (events/publish-event! :event/channel-template-create (events/create-event created)))

(mu/defn create-channel-templates! :- [:sequential ::channel.schema/channel-template]
  "Insert the ChannelTemplate `rows` in one transaction, publishing their create event, and return the inserted
  instances."
  [rows :- [:sequential ::channel.schema/channel-template.create]]
  (mdb/create-batched! :model/ChannelTemplate rows {:after-create publish-channel-template-creates}))

(defn- publish-channel-template-deletes
  "Publish the delete event of the ChannelTemplates `templates`."
  [templates]
  (events/publish-event! :event/channel-template-delete (events/delete-event templates)))

(mu/defn delete-channel-templates! :- :nil
  "Delete the ChannelTemplates with `template-ids` in one transaction, publishing their delete event."
  [template-ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/ChannelTemplate template-ids {:before-delete publish-channel-template-deletes}))

;;; ------------------------------------------------- Serialization --------------------------------------------------

(defn- storage-paths
  "The storage path of each of the Channel `entities`, under `channels/` by name."
  [entities _ctx]
  (mapv (fn [channel]
          [{:label "channels"} {:label (:name channel) :key (:name channel)}])
        entities))

;;; ------------------------------------------------------- Specs --------------------------------------------------------

(defmethod app-db-copy/spec :model/Channel [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/Channel [_]
  {:schema        ::channel.schema/external-channel
   :identity      [:name]
   :copy          [:name :description :type :details :active]
   :defaults      {:active true}
   :storage-paths storage-paths
   :insert!       create-channels!
   :update!       #(do (update-channels! %) %)
   :delete!       delete-channels!
   :rows-by-refs  serialization/channel-rows-by-refs})

(defmethod audit/spec :model/Channel [_model]
  {:track          [:id :name :description :type :active]
   :track-redacted [:details]
   :skip           []
   :topics         {:create :channel-create
                    :update :channel-update}})

(defmethod app-db-copy/spec :model/ChannelTemplate [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/ChannelTemplate [_model]
  nil)

(mu/defn webhook-details :- [:sequential :map]
  "The decrypted `details` of each HTTP Channel, also of the inactive ones. A row whose details do not decrypt to a map
  is left out, so one bad row does not stop the read of the others. It does not check the current user."
  []
  (into []
        (keep (fn [{:keys [id details]}]
                (try
                  (let [details ((:out details-transform) details)]
                    (when (map? details)
                      details))
                  (catch Throwable e
                    ;; debug: the doctor reads each row on each tool call, and a warning would show again in each
                    ;; `read_logs` output
                    (log/debugf e "Cannot read the details of Channel %d" id)
                    nil))))
        (channel.db/http-channel-rows)))
