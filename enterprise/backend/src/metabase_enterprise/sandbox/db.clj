(ns ^{:instrument/args true} metabase-enterprise.sandbox.db
  "Application database queries for the sandbox module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions."
  (:require
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.queries.core :as queries]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn sandbox
  "The Sandbox with `sandbox-id`, or nil."
  [sandbox-id :- ::lib.schema.id/sandbox]
  (t2/select-one :model/Sandbox :id sandbox-id))

(mu/defn sandboxes
  "Every Sandbox, in ID order."
  []
  (t2/select :model/Sandbox {:order-by [[:id :asc]]}))

(mu/defn sandbox-for-group-and-table
  "The Sandbox of the group with `group-id` on the Table with `table-id`, or nil."
  [group-id :- ms/PositiveInt
   table-id :- ::lib.schema.id/table]
  (t2/select-one :model/Sandbox :group_id group-id :table_id table-id))

(mu/defn sandboxes-for-groups-and-table
  "The Sandboxes of the groups with `group-ids` on the Table with `table-id`."
  [group-ids :- [:set ms/PositiveInt]
   table-id  :- ::lib.schema.id/table]
  (mdb/select-batched #(t2/select :model/Sandbox :group_id [:in %] :table_id table-id) group-ids))

(mu/defn sandboxes-using-cards
  "A map of Card id to the `:id` and `:table_id` of the Sandboxes built on it, for the Cards with `card-ids` that have
  some."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (if (seq card-ids)
    (group-by :card_id (mdb/select-batched #(t2/select [:model/Sandbox :id :table_id :card_id] :card_id [:in %])
                                           card-ids))
    {}))

(mu/defn sandbox-question-ids :- [:sequential ::lib.schema.id/card]
  "The ids of the sandbox questions of the Sandboxes with `sandbox-ids`."
  [sandbox-ids :- [:sequential ::lib.schema.id/sandbox]]
  (mdb/select-batched #(t2/select-pks-vec :model/Card :sandbox_id [:in %]) sandbox-ids))

(mu/defn owned-sandbox-question-ids :- [:set ::lib.schema.id/card]
  "The ids, among `card-ids`, of the Cards in the Collection with `collection-id` that the Sandbox with `sandbox-id`
  owns."
  [sandbox-id    :- ::lib.schema.id/sandbox
   collection-id :- ::lib.schema.id/collection
   card-ids      :- [:sequential ::lib.schema.id/card]]
  (or (mdb/select-batched-set #(t2/select-pks-set :model/Card
                                                  :id            [:in %]
                                                  :sandbox_id    sandbox-id
                                                  :collection_id collection-id)
                              card-ids)
      #{}))

(mu/defn sandbox-questions-of-sandboxes :- [:sequential ::queries.schema/card]
  "The sandbox questions of the Sandboxes with `sandbox-ids`, in id order."
  [sandbox-ids :- [:sequential ::lib.schema.id/sandbox]]
  (vec (sort-by :id (mdb/select-batched #(t2/select :model/Card :sandbox_id [:in %]) sandbox-ids))))

(mu/defn card-rows-by-ids :- [:map-of ::lib.schema.id/card ::queries.schema/card]
  "Every column of the Cards with `card-ids`, by id."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Card :id [:in %]) card-ids))

(mu/defn lock-cards! :- :nil
  "Lock the rows of the Cards with `card-ids` for update until the transaction ends, in id order, so that two
  transactions that lock some of the same Cards do not wait for each other."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (when (seq card-ids)
    (mdb/select-batched #(t2/select-pks-vec :model/Card {:where [:in :id %], :order-by [[:id :asc]], :for :update})
                        (sort card-ids)))
  nil)

(mu/defn lock-sandboxes! :- :nil
  "Lock the rows of the Sandboxes with `sandbox-ids` for update until the transaction ends, in id order."
  [sandbox-ids :- [:sequential ::lib.schema.id/sandbox]]
  (when (seq sandbox-ids)
    (mdb/select-batched #(t2/select-pks-vec :model/Sandbox {:where [:in :id %], :order-by [[:id :asc]], :for :update})
                        (sort sandbox-ids)))
  nil)

(mu/defn sandbox-ids-of-groups :- [:sequential ::lib.schema.id/sandbox]
  "The ids of the Sandboxes of the groups with `group-ids`."
  [group-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select-pks-vec :model/Sandbox :group_id [:in %]) group-ids))

(mu/defn sandbox-ids-of-databases :- [:sequential ::lib.schema.id/sandbox]
  "The ids of the Sandboxes on the Tables of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched
   (fn [ids]
     (mapv :id (mdb/query {:select [[(u/qualified-key (t2/table-name :model/Sandbox) :id) :id]]
                           :from   [[(t2/table-name :model/Sandbox)]]
                           :join   [[(t2/table-name :model/Table) :table]
                                    [:= (u/qualified-key (t2/table-name :model/Sandbox) :table_id) :table.id]]
                           :where  [:in :table.db_id ids]})))
   database-ids))

(mu/defn user-sandboxes-with-group-ids
  "The memberships of the User with `user-id`, with the `:membership_group_id` and any Sandbox for that group.
  Groups without a Sandbox still appear, with nil Sandbox fields."
  [user-id :- ::lib.schema.id/user]
  (t2/select :model/Sandbox
             {:select    [[:pgm.group_id :membership_group_id]
                          [:s.*]]
              :from      [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
              :left-join [[(t2/table-name :model/Sandbox) :s] [:= :s.group_id :pgm.group_id]]
              :where     [:and
                          [:= :pgm.user_id user-id]]}))

(mu/defn sandboxes-with-table-info
  "The group, Table, Database, and schema of the Sandboxes of the optional `group-id` or `group-ids` in the optional
  Database `db-id`, excluding the Database `excluded-db-id` when given."
  [group-id       :- [:maybe ms/PositiveInt]
   group-ids      :- [:maybe [:sequential ms/PositiveInt]]
   db-id          :- [:maybe ::lib.schema.id/database]
   excluded-db-id :- [:maybe ::lib.schema.id/database]]
  (letfn [(select-sandboxes [group-ids]
            (t2/select :model/Sandbox
                       {:select [:s.group_id :s.table_id :t.db_id :t.schema]
                        :from   [[(t2/table-name :model/Sandbox) :s]]
                        :join   [[(t2/table-name :model/Table) :t]
                                 [:= :s.table_id :t.id]]
                        :where  [:and
                                 (when group-id [:= :s.group_id group-id])
                                 (when group-ids [:in :s.group_id group-ids])
                                 (when db-id [:= :t.db_id db-id])
                                 (when excluded-db-id [:not [:= :t.db_id excluded-db-id]])]}))]
    (if (seq group-ids)
      (mdb/select-batched select-sandboxes group-ids)
      (select-sandboxes group-ids))))

(mu/defn candidate-sandboxes-for-groups-and-databases
  "The `:id`, `:group_id`, `:table_id`, `:db_id`, and `:schema` of the Sandboxes of the groups with `group-ids` on
  Tables of the Databases with `db-ids`."
  [group-ids :- [:set ms/PositiveInt]
   db-ids    :- [:set ::lib.schema.id/database]]
  (mdb/select-batched
   (fn [ids]
     (mdb/query
      {:select    [[(u/qualified-key (t2/table-name :model/Sandbox) :id) :id]
                   [(u/qualified-key (t2/table-name :model/Sandbox) :group_id) :group_id]
                   [(u/qualified-key (t2/table-name :model/Sandbox) :table_id) :table_id]
                   [:table.db_id :db_id]
                   [:table.schema :schema]]
       :from      [[(t2/table-name :model/Sandbox)]]
       :left-join [[(t2/table-name :model/Table) :table]
                   [:= (u/qualified-key (t2/table-name :model/Sandbox) :table_id) :table.id]]
       :where     [:and
                   [:in (u/qualified-key (t2/table-name :model/Sandbox) :group_id) group-ids]
                   [:in :table.db_id ids]]}))
   db-ids))

(mu/defn sandboxes-by-ids :- [:map-of ::lib.schema.id/sandbox ::sandbox.schema/sandbox]
  "The map from id to Sandbox of the Sandboxes with `sandbox-ids`."
  [sandbox-ids :- [:sequential {:min 1} ::lib.schema.id/sandbox]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Sandbox :id [:in %])
                          sandbox-ids))

(mu/defn impersonations-for-groups
  "The ConnectionImpersonations of the groups with `group-ids`."
  [group-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/ConnectionImpersonation :group_id [:in %]) group-ids))

(mu/defn user-group-ids
  "The IDs of the groups of the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id))

(mu/defn personal-user
  "The personal User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one :model/User :id user-id :type :personal))

(mu/defn user-attributes-reducible
  "Reducible merged JWT and login attribute maps of the Users that have any."
  []
  (t2/select-fn-reducible (comp (partial apply merge)
                                (juxt :jwt_attributes :login_attributes))
                          [:model/User :login_attributes :jwt_attributes]
                          {:where [:or
                                   [:and
                                    [:not= :jwt_attributes nil]
                                    [:not= :jwt_attributes "{}"]]
                                   [:and
                                    [:not= :login_attributes nil]
                                    [:not= :login_attributes "{}"]]]}))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- [:maybe ::lib.schema.id/table]]
  (t2/select-one :model/Table :id table-id))

(mu/defn tables-of-database
  "The `:id`, `:db_id`, and `:schema` of the Tables of the Database with `db-id`, restricted to `schema` when
  `schema-only?`."
  [db-id        :- ::lib.schema.id/database
   schema-only? :- :boolean
   schema       :- [:maybe :string]]
  (t2/select [:model/Table :id :db_id :schema]
             {:where [:and
                      [:= :db_id db-id]
                      (when schema-only?
                        [:= :schema schema])]}))

(mu/defn table-database-ids :- [:map-of ::lib.schema.id/table ::lib.schema.id/database]
  "The Database id of each Table with an id among `table-ids`, by Table id."
  [table-ids :- [:sequential {:min 1} ::lib.schema.id/table]]
  (mdb/select-batched-map #(t2/select-pk->fn :db_id :model/Table :id [:in %]) table-ids))

(mu/defn fields-of-table-named
  "The `:id` and `:name` of the Fields of the Table with `table-id` named one of `field-names`."
  [table-id    :- ::lib.schema.id/table
   field-names :- [:set :string]]
  (mdb/select-batched #(t2/select [:model/Field :id :name] :table_id table-id :name [:in %]) field-names))

(mu/defn cards-by-id
  "A map of Card ID to the query-related columns of the Cards with `card-ids`."
  [card-ids :- [:set ::lib.schema.id/card]]
  (u/index-by :id (queries/cards-queries-info card-ids)))

(mu/defn cards-result-metadata :- [:map-of ::lib.schema.id/card [:maybe ::queries.schema/card.result-metadata]]
  "The result metadata of each Card with an id among `card-ids`, by Card id."
  [card-ids :- [:sequential {:min 1} ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :result_metadata :model/Card :id [:in %])
                          card-ids))

(mu/defn dependency-sandbox-items :- [:maybe :map]
  "The query of the Sandboxes the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`, both the
  id as text: all of them for a superuser, none for anyone else."
  [{:keys [is-superuser?]} :- :metabase.dependencies.items/items-opts]
  (when is-superuser?
    (let [id-text [:cast (u/qualified-key (t2/table-name :model/Sandbox) :id) (if (= :mysql (mdb/db-type)) :char :text)]]
      {:select [[(u/qualified-key (t2/table-name :model/Sandbox) :id) :entity_id] [id-text :name] [id-text :location]]
       :from   [(t2/table-name :model/Sandbox)]})))

(mu/defn default-worktree-card-database-ids :- [:map-of ::lib.schema.id/card ::lib.schema.id/database]
  "The Database id of each Card of the default worktree with an id among `card-ids`, by Card id."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :database_id :model/Card
                                             :id [:in %]
                                             :worktree_id mdb/default-worktree-id)
                          (distinct card-ids)))

(mu/defn unconverted-card-sandboxes :- [:sequential ::sandbox.schema/sandbox]
  "The Sandboxes, in id order, that read a Card outside the Collection with `sandbox-questions-collection-id`, the
  Collection of sandbox questions, and have no upgrade failure."
  [sandbox-questions-collection-id :- ::lib.schema.id/collection]
  (let [sandboxes (t2/table-name :model/Sandbox)]
    (t2/select :model/Sandbox
               {:where    [:and
                           [:not= (u/qualified-key sandboxes :card_id) nil]
                           [:= (u/qualified-key sandboxes :upgrade_failure) nil]
                           [:not [:exists ^:allow-subquery
                                  {:select [[[:inline 1]]]
                                   :from   [[(t2/table-name :model/Card) :c]]
                                   :where  [:and
                                            [:= :c.id (u/qualified-key sandboxes :card_id)]
                                            [:= :c.collection_id sandbox-questions-collection-id]]}]]]
                :order-by [[:id :asc]]})))

(mu/defn card-origins :- [:map-of ::lib.schema.id/card [:map
                                                        [:collection_id [:maybe ::lib.schema.id/collection]]
                                                        [:source_question_id [:maybe ::lib.schema.id/card]]]]
  "The `:collection_id` and `:source_question_id` of each Card with an id among `card-ids`, by Card id."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (if (seq card-ids)
    (mdb/select-batched-map #(t2/select-pk->fn (fn [card] (select-keys card [:collection_id :source_question_id]))
                                               [:model/Card :id :collection_id :source_question_id]
                                               :id [:in %])
                            card-ids)
    {}))

(mu/defn collection-card-ids :- [:sequential ::lib.schema.id/card]
  "The ids of the Cards in the Collection with `collection-id`."
  [collection-id :- ::lib.schema.id/collection]
  (vec (t2/select-pks-vec :model/Card :collection_id collection-id)))

(mu/defn unowned-sandbox-question-ids-created-before :- [:maybe [:sequential ::lib.schema.id/card]]
  "The ids of the Cards in the Collection with `sandbox-questions-collection-id`, the Collection of sandbox questions,
  that no Sandbox owns and that were created before `cutoff`."
  [sandbox-questions-collection-id :- ::lib.schema.id/collection
   cutoff                          :- ms/TemporalInstant]
  (t2/select-pks-vec :model/Card {:where [:and
                                          [:= :collection_id sandbox-questions-collection-id]
                                          [:= :sandbox_id nil]
                                          [:< :created_at cutoff]]}))

(mu/defn lock-unowned-card-ids :- [:sequential ::lib.schema.id/card]
  "The ids, among `card-ids`, of the Cards that no Sandbox owns, each row locked for update until the transaction
  ends."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select-pks-vec :model/Card {:where    [:and [:in :id %] [:= :sandbox_id nil]]
                                                       :order-by [[:id :asc]]
                                                       :for      :update})
                      (sort card-ids)))

(mu/defn other-sandbox-question-ids :- [:maybe [:sequential ::lib.schema.id/card]]
  "The ids of the Cards in the Collection with `sandbox-questions-collection-id`, the Collection of sandbox questions,
  that a Sandbox owns or that were created at or after `cutoff`."
  [sandbox-questions-collection-id :- ::lib.schema.id/collection
   cutoff                          :- ms/TemporalInstant]
  (t2/select-pks-vec :model/Card {:where [:and
                                          [:= :collection_id sandbox-questions-collection-id]
                                          [:or [:not= :sandbox_id nil] [:>= :created_at cutoff]]]}))

(mu/defn sandbox-card-ids :- [:maybe [:sequential ::lib.schema.id/card]]
  "The `card_id` of every Sandbox that has one."
  []
  (t2/select-fn-vec :card_id [:model/Sandbox :card_id] {:where [:not= :card_id nil]}))

(mu/defn card-name :- [:maybe [:map [:id ::lib.schema.id/card] [:name :string]]]
  "The `:id` and `:name` of the Card with `card-id`, or nil when there is none."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :id :name] :id card-id))
