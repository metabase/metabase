(ns metabase-enterprise.data-complexity-score.db
  "Application database queries for the data-complexity-score module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions and hydration methods."
  (:require
   [malli.util :as mut]
   [metabase-enterprise.data-complexity-score.schema :as data-complexity-score.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn active-fields-by-table
  "Rows of `:table_id`, `:name`, `:semantic_type` and `:description` of the active Fields on `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/query {:select [:table_id :name :semantic_type :description]
                                  :from   [(t2/table-name :model/Field)]
                                  :where  [:and
                                           [:= :active true]
                                           [:in :table_id %]]})
                      table-ids))

(mu/defn shared-collection-count :- :int
  "The number of unarchived, non-personal Collections."
  []
  (t2/count :model/Collection :archived false :personal_owner_id nil))

(mu/defn unarchived-measure-names
  "The Table ID and name of the unarchived Measures on the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Measure :table_id :name] :archived false :table_id [:in %]) table-ids))

(mu/defn collection
  "The Collection with `collection-id`, or nil."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn verified-card-ids
  "The IDs of the Cards whose most recent moderation review is verified."
  []
  (t2/select-fn-set :moderated_item_id :model/ModerationReview
                    :moderated_item_type "card"
                    :most_recent         true
                    :status              "verified"))

(mu/defn official-collection-ids
  "The IDs of the official Collections."
  []
  (t2/select-fn-set :id :model/Collection :authority_level "official"))

(mu/defn remote-synced-collection-ids
  "The IDs of the remote-synced Collections."
  []
  (t2/select-fn-set :id :model/Collection :is_remote_synced true))

(mu/defn routed-child-database-ids
  "The IDs of the Databases that are routing destinations."
  []
  (t2/select-fn-set :id :model/Database :router_database_id [:not= nil]))

(mu/defn universe-cards
  "The ID, name, type, description, and Collection of the unarchived metric and model Cards outside the Database with
  `audit-database-id`."
  [audit-database-id :- ::lib.schema.id/database]
  (t2/select [:model/Card :id :name :type :description :collection_id]
             :type        [:in ["metric" "model"]]
             :archived    false
             :database_id [:not= audit-database-id]))

(mu/defn universe-tables
  "The scoring columns of the active Tables outside the Database with `audit-database-id`."
  [audit-database-id :- ::lib.schema.id/database]
  (t2/select [:model/Table :t.id :t.name :t.description :t.db_id :t.data_layer
              [:s.collection_id :collection_id]
              [:s.is_published :is_published]]
             {:from      [[(t2/table-name :model/Table) :t]]
              :left-join [[(t2/table-name :model/TableUserSettings) :s] [:= :s.table_id :t.id]]
              :where     [:and
                          [:= :t.active true]
                          [:not= :t.db_id audit-database-id]]}))

(mu/defn metabot-by-entity-id
  "The Metabot with `entity-id`, or nil."
  [entity-id :- :string]
  (t2/select-one :model/Metabot :entity_id entity-id))

(mu/defn latest-score-entry
  "The most recent DataComplexityScore of `source` for `fingerprint`, or nil."
  [fingerprint :- :string
   source      :- :string]
  (t2/select-one :model/DataComplexityScore :fingerprint fingerprint :source source {:order-by [[:id :desc]]}))

(mu/defn score-entry
  "The DataComplexityScore with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/DataComplexityScore :id id))

(mu/defn scored-within-hours?
  "Whether a DataComplexityScore of `source` for `fingerprint` was created within the last `hours` hours of
  database time."
  [fingerprint :- :string
   source      :- :string
   hours       :- number?]
  (t2/exists? :model/DataComplexityScore
              {:where [:and
                       [:= :fingerprint fingerprint]
                       [:= :source source]
                       [:>= :created_at [:date-add [:now] (- hours) :hour]]]}))

(mu/defn insert-score!
  "Insert `score-entry` and return its ID."
  [score-entry :- (mut/select-keys ::data-complexity-score.schema/data-complexity-score.update [:fingerprint :source :score_data])]
  (t2/insert-returning-pk! :model/DataComplexityScore score-entry))

(mu/defn score-ids-created-before :- [:sequential ms/PositiveInt]
  "The ids of the DataComplexityScores created before `cutoff`."
  [cutoff :- ms/TemporalInstant]
  (vec (t2/select-pks-vec :model/DataComplexityScore {:where [:< :created_at cutoff]})))
