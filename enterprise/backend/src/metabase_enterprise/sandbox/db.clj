(ns metabase-enterprise.sandbox.db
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
    (group-by :card_id (mdb/select-batched #(t2/select [:model/Sandbox :id :table_id :card_id]
                                                       :card_id [:in %]
                                                       :conversion_state nil)
                                           card-ids))
    {}))

(mu/defn unconverted-card-sandboxes
  "The Sandboxes still read through a card."
  []
  (t2/select [:model/Sandbox :id :table_id :card_id]
             :conversion_state nil
             :card_id          [:not= nil]
             {:order-by [[:id :asc]]}))

(def ^:private failed-conversion-clause
  [:= :sandboxes.conversion_state "failed"])

(mu/defn failed-conversion-sandbox-count :- :int
  "How many Sandboxes failed conversion."
  []
  (t2/count :model/Sandbox {:where failed-conversion-clause}))

(mu/defn failed-conversion-sandboxes :- [:sequential ::sandbox.schema/failed-sandbox]
  "The Sandboxes that failed conversion with their group, Table and Database, in ID order, at most `limit` of them."
  [limit :- [:maybe ms/PositiveInt]]
  (mdb/query
   (cond-> {:select   [[:sandboxes.id :id]
                       [:sandboxes.group_id :group_id]
                       [:permissions_group.name :group_name]
                       [:sandboxes.table_id :table_id]
                       [:metabase_table.display_name :table_name]
                       [:metabase_table.db_id :database_id]
                       [:metabase_table.schema :schema]]
            :from     [[:sandboxes]]
            :join     [[(t2/table-name :model/Table) :metabase_table]
                       [:= :sandboxes.table_id :metabase_table.id]
                       [(t2/table-name :model/PermissionsGroup) :permissions_group]
                       [:= :sandboxes.group_id :permissions_group.id]]
            :where    failed-conversion-clause
            :order-by [[:sandboxes.id :asc]]}
     limit (assoc :limit limit))))

(mu/defn user-sandboxes-with-group-ids
  "The Sandboxes of the groups of the User with `user-id`, each with the `:group_id` of the membership."
  [user-id :- ::lib.schema.id/user]
  (t2/select :model/Sandbox
             {:select    [[:pgm.group_id :group_id]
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

(mu/defn database-of-table
  "The Database of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one :model/Database
                 :id ^:allow-subquery {:select [:t.db_id]
                                       :from      [[(t2/table-name :model/Table) :t]]
                                       :where  [:= :t.id table-id]}))

(mu/defn fields-of-table-named
  "The `:id` and `:name` of the Fields of the Table with `table-id` named one of `field-names`."
  [table-id    :- ::lib.schema.id/table
   field-names :- [:set :string]]
  (mdb/select-batched #(t2/select [:model/Field :id :name] :table_id table-id :name [:in %]) field-names))

(mu/defn cards-by-id
  "A map of Card ID to the query-related columns of the Cards with `card-ids`."
  [card-ids :- [:set ::lib.schema.id/card]]
  (u/index-by :id (queries/cards-queries-info card-ids :include [:database_id])))

(mu/defn cards-result-metadata :- [:map-of ::lib.schema.id/card [:maybe ::queries.schema/card.result-metadata]]
  "The result metadata of each Card with an id among `card-ids`, by Card id."
  [card-ids :- [:sequential {:min 1} ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-pk->fn :result_metadata :model/Card :id [:in %])
                          card-ids))

(mu/defn sandboxing-cards
  "The `:id`, `:dataset_query`, and `:database_id` of the Cards Sandboxes are built on."
  []
  (t2/select :model/Card
             {:select [:c.id :c.dataset_query :c.database_id :c.card_schema
                       ;; required alongside :card_schema for the Card schema upgrade
                       :c.type :c.entity_id :c.result_metadata :c.dimensions :c.dimension_mappings]
              :from   [[(t2/table-name :model/Card) :c]]
              :where  [:exists ^:allow-subquery {:select [[[:inline 1]]]
                                                 :from   [[(t2/table-name :model/Sandbox) :s]]
                                                 :where  [:and
                                                          [:= :s.card_id :c.id]
                                                          [:= :s.conversion_state nil]]}]}))

(mu/defn dependency-sandbox-items :- [:maybe :map]
  "The query of the Sandboxes the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`, both the
  id as text: all of them for a superuser, none for anyone else."
  [{:keys [is-superuser?]} :- :metabase.dependencies.items/items-opts]
  (when is-superuser?
    (let [id-text [:cast (u/qualified-key (t2/table-name :model/Sandbox) :id) (if (= :mysql (mdb/db-type)) :char :text)]]
      {:select [[(u/qualified-key (t2/table-name :model/Sandbox) :id) :entity_id] [id-text :name] [id-text :location]]
       :from   [(t2/table-name :model/Sandbox)]})))

(mu/defn default-worktree-cards-exist? :- :boolean
  "Whether every one of `card-ids` names a Card of the default worktree."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (let [card-ids (distinct card-ids)]
    (= (count card-ids)
       (t2/count :model/Card :id [:in card-ids] :worktree_id mdb/default-worktree-id))))
