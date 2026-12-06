(ns metabase.timeline.db
  "Application database queries for the timeline module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.timeline.schema :as timeline.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn synced-timelines-filter-clause :- [:maybe [:fn vector?]]
  "The clause over the Timeline table aliased `alias` that the timelines remote sync syncs meet, the unarchived ones,
  and nil with `:built-in?`, since no timeline is built in."
  [alias               :- :keyword
   {:keys [built-in?]} :- ::remote-sync.schema/synced-filter-opts]
  (when-not built-in?
    [:= (u/qualified-key alias :archived) false]))

(mu/defn synced-timeline-ids-query :- [:fn map?]
  "The HoneySQL query of the ids of the timelines remote sync syncs, the unarchived ones in a Collection it syncs."
  []
  ^:allow-subquery
  {:select    [[:timeline.id :id]]
   :from      [[(t2/table-name :model/Timeline) :timeline]]
   :left-join [[(t2/table-name :model/Collection) :collection]
               [:= :collection.id :timeline.collection_id]]
   :where     [:and
               (synced-timelines-filter-clause :timeline nil)
               (remote-sync/synced-filter-clause :model/Collection :collection {:namespaces [nil]})]})

(mu/defn synced-timeline-event-ids-query :- [:fn map?]
  "The HoneySQL query of the ids of the events of the timelines remote sync syncs."
  []
  ^:allow-subquery
  {:select    [[:event.id :id]]
   :from      [[(t2/table-name :model/TimelineEvent) :event]]
   :left-join [[(t2/table-name :model/Timeline) :timeline]     [:= :timeline.id :event.timeline_id]
               [(t2/table-name :model/Collection) :collection] [:= :collection.id :timeline.collection_id]]
   :where     [:and
               (synced-timelines-filter-clause :timeline nil)
               (remote-sync/synced-filter-clause :model/Collection :collection {:namespaces [nil]})]})

(mu/defn timelines-in-visible-collections
  "The Timelines whose archived flag is `archived` in the Collections visible to the current user, in
  case-insensitive name order."
  [archived :- :boolean]
  (t2/select :model/Timeline
             {:where    [:and
                         [:= :archived archived]
                         (perms/visible-collections-filter-clause (u/qualified-key (t2/table-name :model/Timeline) :collection_id) (api/current-user-info) {:root-namespace nil})]
              :order-by [[[:lower :name] :asc]]}))

(mu/defn timeline
  "The Timeline with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/Timeline :id id))

(mu/defn timelines-by-ids
  "A map of id to Timeline for the Timelines with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Timeline :id [:in %]) ids))

(mu/defn timelines-for-collection
  "The Timelines of the Collection with `collection-id` whose archived flag is `archived`."
  [collection-id :- [:maybe ::lib.schema.id/collection]
   archived      :- :boolean]
  (t2/select :model/Timeline :collection_id collection-id :archived archived))

(mu/defn unarchived-timelines-in-collections
  "The unarchived Timelines in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Timeline :collection_id [:in %] :archived false) collection-ids))

(mu/defn restorable-timelines-in-collections
  "The Timelines in the Collections with `collection-ids` that were archived along with them."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Timeline :collection_id [:in %] :archived true :archived_directly false) collection-ids))

(mu/defn timelines-in-collections
  "The Timelines in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Timeline :collection_id [:in %]) collection-ids))

(mu/defn events-of-timelines-by-archived
  "The TimelineEvents of the Timelines with `timeline-ids` whose archived flag is `archived`."
  [timeline-ids :- [:sequential ms/PositiveInt]
   archived     :- :boolean]
  (mdb/select-batched #(t2/select :model/TimelineEvent :timeline_id [:in %] :archived archived) timeline-ids))

(mu/defn delete-timelines-in-collections!
  "Delete the Timelines in the Collections with `collection-ids`, returning the number deleted."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/Timeline :collection_id [:in %]) collection-ids))

(mu/defn collection
  "The Collection with `collection-id`, or nil."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn timeline-event
  "The TimelineEvent with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/TimelineEvent :id id))

(mu/defn timeline-events-for-timelines
  "The TimelineEvents of the Timelines with `timeline-ids`, unarchived only unless `all?`, and (when `start` and/or
  `end` are given) within that time range (respecting each event's `:time_matters` flag)."
  [timeline-ids :- [:sequential ms/PositiveInt]
   all?         :- [:maybe :boolean]
   start        :- [:maybe ms/TemporalInstant]
   end          :- [:maybe ms/TemporalInstant]]
  (mdb/select-batched #(t2/select :model/TimelineEvent
                                  {:where [:and
                                           [:in :timeline_id %]
                                           (when-not all?
                                             [:= :archived false])
                                           (when (or start end)
                                             [:or
                                              [:and
                                               [:= :time_matters true]
                                               (when start
                                                 [:<= start :timestamp])
                                               (when end
                                                 [:<= :timestamp end])]
                                              [:and
                                               [:= :time_matters false]
                                               (when start
                                                 [:<= [:cast start :date] [:cast :timestamp :date]])
                                               (when end
                                                 [:<= [:cast :timestamp :date] [:cast end :date]])]])]})
                      timeline-ids))

(mu/defn icon-clause
  "The SQL expression for the icon of a new event of the Timeline with `timeline-id`: the icon of the Timeline, or
  `default-icon` when it has none."
  [timeline-id  :- ms/PositiveInt
   default-icon :- :string]
  [:coalesce ^:allow-subquery {:select [(u/qualified-key (t2/table-name :model/Timeline) :icon)]
                               :from   [(t2/table-name :model/Timeline)]
                               :where  [:= (u/qualified-key (t2/table-name :model/Timeline) :id) timeline-id]}
   default-icon])

(mu/defn synced-timeline-items :- [:sequential ::timeline.schema/timeline]
  "The Timelines with `ids`, with their Collection and its ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection)]
    (-> (mdb/select-batched #(t2/select [:model/Timeline :id :name :collection_id] :id [:in %]) ids)
        (t2/hydrate [:collection :effective_ancestors])
        (->> (mapv #(collection.root/hydrate-root-collection % root))))))

(mu/defn collection-timeline-items :- [:maybe :map]
  "The query of the Timelines in `collection` that the collection items listing of `opts` holds, nil when
  `opts` restrict the items to those created by a user, which Timelines do not record,
  and none of them when `opts` restrict the items to the pinned ones, which no Timeline is."
  [collection                                       :- :map
   {:keys [archived? pinned-state created-by-id]} :- :map]
  (when (nil? created-by-id)
    {:select [:id :collection_id :name [[:literal "timeline"] :model] :description :entity_id :icon]
     :from   [[(t2/table-name :model/Timeline) :timeline]]
     :where  [:and
              (collections.listing/poison-when-pinned-clause pinned-state)
              [:= :collection_id (:id collection)]
              [:= :archived (boolean archived?)]]}))
