(ns ^{:instrument/args true} metabase.model-persistence.db
  "Application database queries for the model persistence module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.model-persistence.schema :as model-persistence.schema]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn persisted-info-listing
  "Up to `limit` PersistedInfo listing rows (id, database, definition, active, state, error, refresh window, table
  name, creator, card name/archived/type, database name, and collection id/name/authority level) for unarchived model
  Cards, optionally narrowed to `persisted-info-id`, `db-ids`, and/or `card-id`, newest refresh first, paginated from
  `offset` by `limit`, where a nil `db-ids` does not narrow by Database and an empty one lists nothing."
  [persisted-info-id :- [:maybe ms/PositiveInt]
   db-ids            :- [:maybe [:sequential ::lib.schema.id/database]]
   card-id           :- [:maybe ::lib.schema.id/card]
   limit             :- [:maybe ms/PositiveInt]
   offset            :- [:maybe ms/IntGreaterThanOrEqualToZero]]
  (if (and (some? db-ids) (empty? db-ids))
    []
    (t2/select :model/PersistedInfo
               (cond-> {:select    [:p.id :p.database_id :p.definition
                                    :p.active :p.state :p.error
                                    :p.refresh_begin :p.refresh_end
                                    :p.table_name :p.creator_id
                                    :p.card_id [:c.name :card_name]
                                    [:c.archived :card_archived]
                                    [:c.type :card_type]
                                    [:db.name :database_name]
                                    [:col.id :collection_id] [:col.name :collection_name]
                                    [:col.authority_level :collection_authority_level]]
                        :from      [[(t2/table-name :model/PersistedInfo) :p]]
                        :left-join [[(t2/table-name :model/Database) :db] [:= :db.id :p.database_id]
                                    [(t2/table-name :model/Card) :c]        [:= :c.id :p.card_id]
                                    [(t2/table-name :model/Collection) :col]       [:= :c.collection_id :col.id]]
                        :where     [:and
                                    [:= :c.type "model"]
                                    [:= :c.archived false]]
                        :order-by  [[:p.refresh_begin :desc]]}
                 persisted-info-id (sql.helpers/where [:= :p.id persisted-info-id])
                 (some? db-ids)    (sql.helpers/where [:in :p.database_id db-ids])
                 card-id           (sql.helpers/where [:= :p.card_id card-id])
                 limit             (sql.helpers/limit limit)
                 offset            (sql.helpers/offset offset)))))

(mu/defn deletable-prunable-persisted-infos
  "The PersistedInfos in one of `states` for over an hour, or attached to an archived question, or whose
  Card has been deleted — the records [[metabase.model-persistence.task.persist-refresh]] may unpersist."
  [states :- [:set :string]]
  (let [hsql {:select    [:p.*]
              :from      [[(t2/table-name :model/PersistedInfo) :p]]
              :left-join [[(t2/table-name :model/Card) :c] [:= :c.id :p.card_id]]
              :where     [:or
                          [:and
                           [:in :state states]
                           ;; Buffer deletions for an hour if the prune job happens soon after setting
                           ;; state: 1. so people have a chance to change their mind, 2. so a query
                           ;; running against the cache doesn't get ripped out.
                           [:< :state_change_at [:date-add [:now] -1 :hour]]]
                          [:= :c.type "question"]
                          [:= :c.archived true]
                          ;; card_id is set to null when the corresponding card is deleted
                          [:= :p.card_id nil]]}]
    (tracing/with-span :tasks "task.persist.find-deletable" {:db/statement (tracing/best-effort-sanitize-sql hsql)}
      (t2/select :model/PersistedInfo (h2x/assert-map-or-nil! hsql)))))

(mu/defn refreshable-persisted-infos
  "The PersistedInfos of the Database with `database-id` in one of `states` whose Card is an unarchived
  model, plus the Card's `:type`, `:archived`, and `:name`."
  [database-id :- ::lib.schema.id/database
   states      :- [:set :string]]
  (let [hsql {:select    [:p.* :c.type :c.archived :c.name]
              :from      [[(t2/table-name :model/PersistedInfo) :p]]
              :left-join [[(t2/table-name :model/Card) :c] [:= :c.id :p.card_id]]
              :where     [:and
                          [:= :p.database_id database-id]
                          [:in :p.state states]
                          [:= :c.archived false]
                          [:= :c.type "model"]]}]
    (tracing/with-span :tasks "task.persist.find-refreshable" {:db/id database-id
                                                               :db/statement (tracing/best-effort-sanitize-sql hsql)}
      (t2/select :model/PersistedInfo (h2x/assert-map-or-nil! hsql)))))

(mu/defn persisted-infos-by-ids
  "The PersistedInfos with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/PersistedInfo :id [:in %]) ids))

(mu/defn persisted-info
  "The PersistedInfo with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/PersistedInfo :id id))

(mu/defn persisted-info-for-card
  "The PersistedInfo of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/PersistedInfo :card_id card-id))

(mu/defn cards-for-persistence
  "The Cards with `card-ids`."
  [card-ids :- [:sequential {:min 1} ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select :model/Card :id [:in %]) card-ids))

(mu/defn card-ids-with-persisted-info
  "The ids of the Cards among `card-ids` that have a PersistedInfo."
  [card-ids :- [:sequential {:min 1} ::lib.schema.id/card]]
  (mdb/select-batched-set #(t2/select-fn-set :card_id :model/PersistedInfo :card_id [:in %]) card-ids))

(mu/defn persisted-info-state
  "The state of the PersistedInfo with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one-fn :state :model/PersistedInfo :id id))

(mu/defn persisted-database-ids
  "The set of Database ids with PersistedInfos."
  []
  (t2/select-fn-set :database_id :model/PersistedInfo))

(mu/defn persisted-card-ids-in-states
  "The Card ids among `card-ids` whose PersistedInfo is in one of `states`."
  [card-ids :- [:sequential ::lib.schema.id/card]
   states   :- [:set :string]]
  (mdb/select-batched-set #(t2/select-fn-set :card_id :model/PersistedInfo :card_id [:in %] :state [:in states]) card-ids))

(mu/defn persisted-model-count-for-databases
  "The number of PersistedInfos of unarchived model Cards of the Databases with `database-ids`."
  [database-ids :- [:or [:set ::lib.schema.id/database] [:sequential ::lib.schema.id/database]]]
  (if (empty? database-ids)
    0
    (transduce (map #(t2/count :model/PersistedInfo {:from [[(t2/table-name :model/PersistedInfo) :p]]
                                                     :join [[(t2/table-name :model/Card) :c] [:= :c.id :p.card_id]]
                                                     :where [:and
                                                             [:in :p.database_id %]
                                                             [:= :c.type "model"]
                                                             [:not :c.archived]]}))
               + 0
               (mdb/select-partitions (distinct database-ids)))))

(mu/defn insert-persisted-info!
  "Insert the PersistedInfo `row` and return the inserted instance."
  [row :- ::model-persistence.schema/persisted-info.create]
  (t2/insert-returning-instance! :model/PersistedInfo row))

(mu/defn insert-persisted-infos!
  "Insert the PersistedInfo `rows`, returning the number inserted."
  [rows :- [:sequential ::model-persistence.schema/persisted-info.create]]
  (t2/insert! :model/PersistedInfo rows))

(mu/defn begin-persisted-info-refresh!
  "Mark the PersistedInfo with `id` as refreshing `definition` (with `query-hash`), starting now, returning the number
  updated."
  [id         :- ms/PositiveInt
   definition :- [:maybe ::model-persistence.schema/persisted-info.definition]
   query-hash :- [:maybe :string]]
  (t2/update! :model/PersistedInfo :id id {:definition      definition
                                           :query_hash      query-hash
                                           :active          false
                                           :refresh_end     nil
                                           :state           "refreshing"}))

(mu/defn end-persisted-info-refresh!
  "Record the outcome of the refresh of the PersistedInfo with `id`: `state` (\"persisted\" or \"error\"), whether
  it is now `active?`, and the `error` message, ended now. Returns the number updated."
  [id      :- ms/PositiveInt
   active? :- :boolean
   state   :- [:enum "persisted" "error"]
   error   :- [:maybe :string]]
  (t2/update! :model/PersistedInfo :id id {:active active?
                                           :state  state
                                           :error  error}))

(def ^:private persisted-info-changes
  [:map {:closed true}
   [:active          {:optional true} :boolean]
   [:state           {:optional true} :string]
   [:state_change_at {:optional true} [:= [:now]]]])

(defn- update-persisted-info-rows!
  "Apply `changes` to the PersistedInfos `rows`, each with its `:id`, with one plain update through the model."
  [rows changes]
  (mdb/update-grouped! :model/PersistedInfo (mapv #(assoc changes :id (:id %)) rows)))

(mu/defn update-persisted-infos!
  "Apply `changes` to the PersistedInfos with `ids`."
  [ids     :- [:sequential ms/PositiveInt]
   changes :- persisted-info-changes]
  (update-persisted-info-rows! (mdb/select-batched #(t2/select [:model/PersistedInfo :id :state :active] :id [:in %]) ids)
                               changes))

(mu/defn update-persisted-infos-for-databases!
  "Apply `changes` to the PersistedInfos of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]
   changes      :- persisted-info-changes]
  (update-persisted-info-rows! (mdb/select-batched #(t2/select [:model/PersistedInfo :id :state :active] :database_id [:in %])
                                                   database-ids)
                               changes))

(mu/defn update-all-persisted-infos!
  "Apply `changes` to every PersistedInfo."
  [changes :- persisted-info-changes]
  (update-persisted-info-rows! (t2/select [:model/PersistedInfo :id :state :active]) changes))

(mu/defn update-persisted-infos-for-cards-in-states!
  "Apply `changes` to the PersistedInfos of the Cards with `card-ids` that are in one of `states`."
  [card-ids :- [:sequential ::lib.schema.id/card]
   states   :- [:set :string]
   changes  :- persisted-info-changes]
  (update-persisted-info-rows! (mdb/select-batched #(t2/select [:model/PersistedInfo :id :state :active]
                                                               :card_id [:in %]
                                                               :state [:in states])
                                                   card-ids)
                               changes))

(mu/defn update-active-persisted-infos-for-cards!
  "Apply `changes` to the active PersistedInfos of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]
   changes  :- persisted-info-changes]
  (update-persisted-info-rows! (mdb/select-batched #(t2/select [:model/PersistedInfo :id :state :active] :active true :card_id [:in %])
                                                   card-ids)
                               changes))

(mu/defn reset-persisted-info-to-creating!
  "Deactivate the PersistedInfo with `id` and move it back to creating, returning the number updated."
  [id :- ms/PositiveInt]
  (t2/update! :model/PersistedInfo :id id {:active false, :state "creating", :state_change_at [:now]}))

(mu/defn ready-deletable-persisted-infos!
  "Move the deletable PersistedInfos of the Database with `database-id` to `state`, returning the number updated."
  [database-id :- ::lib.schema.id/database
   state       :- :string]
  (t2/query-one
   {:update [(t2/table-name :model/PersistedInfo)]
    :where [:and
            [:= :database_id database-id]
            [:= :state "deletable"]]
    :set {:active false,
          :state state,
          :state_change_at [:now]}}))

(mu/defn unpersisted-models-for-database
  "The model Cards of the Database with `database-id` that have no PersistedInfo and are not sandbox questions."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/Card
             {:where [:and
                      [:= :database_id database-id]
                      [:= :type "model"]
                      (collections/not-sandbox-question-clause :collection_id)
                      [:not [:exists ^:allow-subquery
                             {:select [1]
                              :from [(t2/table-name :model/PersistedInfo)]
                              :where [:= (u/qualified-key (t2/table-name :model/PersistedInfo) :card_id) (u/qualified-key (t2/table-name :model/Card) :id)]}]]]}))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn card-archived-and-type
  "The archived flag and type of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :archived :type] :id card-id))

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- [:maybe ::lib.schema.id/database]]
  (t2/select-one :model/Database :id database-id))

(mu/defn databases
  "The Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select :model/Database :id [:in %]) database-ids))

(mu/defn all-databases
  "Every Database."
  []
  (t2/select :model/Database))
