(ns metabase.actions.db
  "Application database queries for the actions module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [malli.util :as mut]
   [metabase.actions.schema :as actions.schema]
   [metabase.app-db.core :as app-db]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.queries.card-schema :as queries.card-schema]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- action-database-joins
  "The joins from `action` to the Database `db` of its query, or for an implicit action of its model Card or its table."
  []
  [[(t2/table-name :model/QueryAction) :qa]    [:= :qa.action_id :action.id]
   [(t2/table-name :model/Card) :card]         [:and [:= :card.id :action.model_id] [:= :action.type "implicit"]]
   [(t2/table-name :model/ImplicitAction) :ia] [:= :ia.action_id :action.id]
   [(t2/table-name :model/Table) :tbl]         [:= :tbl.id :ia.table_id]
   [(t2/table-name :model/Database) :db]       [:= :db.id [:coalesce :qa.database_id :card.database_id :tbl.db_id]]])

(mu/defn synced-action-details-clause :- [:fn vector?]
  "The clause over an action details table aliased `alias` selecting the details of the synced actions."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :action_id :model/Action opts))

(mu/defn synced-actions-clause :- [:fn vector?]
  "The clause over the Action table aliased `alias` selecting the actions remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  [:and
   (when-not (:include-archived? opts)
     [:= (u/qualified-key alias :archived) false])
   [:or
    (remote-sync/synced-fk-clause alias :collection_id :model/Collection opts)
    [:and
     [:= (u/qualified-key alias :collection_id) nil]
     [:= (u/qualified-key alias :model_id) nil]]]])

(mu/defn database-for-action
  "The Database the Action with `action-id` runs against: its query's, or its model's or table's for an implicit action,
  or nil."
  [action-id :- ::lib.schema.id/action]
  (t2/select-one :model/Database {:select    [:db.*]
                                  :from      [[(t2/table-name :model/Action) :action]]
                                  :left-join (action-database-joins)
                                  :where     [:and [:= :action.id action-id] [:not= :db.id nil]]}))

(mu/defn table-database-id
  "The Database id of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one-fn :db_id [:model/Table :db_id] :id table-id))

(mu/defn table-database-ids :- [:map-of ::lib.schema.id/table ::lib.schema.id/database]
  "The Database id of each of the Tables with `table-ids`, by Table id."
  [table-ids :- [:set ::lib.schema.id/table]]
  (app-db/select-batched-map #(t2/select-pk->fn :db_id :model/Table :id [:in %]) table-ids))

(mu/defn card-query
  "The query of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one-fn :dataset_query :model/Card :id card-id))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn cards
  "The Cards with `card-ids`."
  [card-ids :- [:set ::lib.schema.id/card]]
  (app-db/select-batched #(t2/select :model/Card :id [:in %]) card-ids))

(mu/defn cards-by-id
  "A map of Card id to Card for the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched-map #(t2/select-pk->fn identity :model/Card :id [:in %]) card-ids))

(mu/defn card-collection-ids :- [:map-of ::lib.schema.id/card [:maybe ::lib.schema.id/collection]]
  "The Collection id of each of the Cards with `card-ids` that exists, nil for the root, by Card id."
  [card-ids :- [:sequential {:min 1} ::lib.schema.id/card]]
  (app-db/select-batched-map #(t2/select-pk->fn :collection_id [:model/Card :id :collection_id] :id [:in %])
                             card-ids))

(mu/defn collections-by-id :- [:map-of ::lib.schema.id/collection (ms/InstanceOf :model/Collection)]
  "The Collections with `collection-ids` that exist, by id."
  [collection-ids :- [:sequential {:min 1} ::lib.schema.id/collection]]
  (app-db/select-batched-map #(t2/select-pk->fn identity :model/Collection :id [:in %]) collection-ids))

(mu/defn action
  "The Action with `action-id`, or nil."
  [action-id :- ::lib.schema.id/action]
  (t2/select-one :model/Action :id action-id))

(mu/defn action-collection-id
  "The Collection id of the Action with `action-id`, or nil."
  [action-id :- ::lib.schema.id/action]
  (t2/select-one-fn :collection_id [:model/Action :collection_id] :id action-id))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- [:maybe ::lib.schema.id/table]]
  (t2/select-one :model/Table :id table-id))

(mu/defn tables
  "The Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select :model/Table :id [:in %]) table-ids))

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn dashcard-in-dashboard
  "The DashboardCard with `dashcard-id` on the Dashboard with `dashboard-id`, or nil."
  [dashcard-id  :- ::lib.schema.id/dashcard
   dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one :model/DashboardCard :id dashcard-id :dashboard_id dashboard-id))

(mu/defn dashcard-dashboard-id
  "The `:dashboard_id` of the DashboardCard with `dashcard-id`, or nil."
  [dashcard-id :- ::lib.schema.id/dashcard]
  (t2/select-one-fn :dashboard_id [:model/DashboardCard :dashboard_id] :id dashcard-id))

(mu/defn dashcard-action-id
  "The Action id of the DashboardCard with `dashcard-id`, or nil."
  [dashcard-id :- ::lib.schema.id/dashcard]
  (t2/select-one-fn :action_id :model/DashboardCard :id dashcard-id))

(def action-columns
  "The columns of the Action table: those every type of Action has, and the definitions of the HTTP types."
  [:archived :archived_directly :collection_id :created_at :creator_id :description :entity_id :made_public_by_id :model_id :name
   :parameter_mappings :parameters :public_uuid :public_uuid_prefix :type :updated_at :visualization_settings
   :http_action])

(mu/defn http-actions
  "The id, entity id, name, type and definition of each HTTP action of the worktree this thread works in, only those
  `archived?` says when it is given."
  [{:keys [archived?]} :- [:map [:archived? {:optional true} :boolean]]]
  (t2/select [:model/Action :id :entity_id :name :type :http_action]
             {:where (cond-> [:and [:in :type actions.schema/http-type-names]]
                       (some? archived?) (conj [:= :archived archived?]))}))

(defn unarchived-http-action-clause
  "The condition of the unarchived HTTP actions on the columns of the Action table, or of `table`, a name or an alias of
  it, when not nil."
  [table]
  (let [column #(cond->> % table (u/qualified-key table))]
    [:and [:in (column :type) actions.schema/http-type-names] [:= (column :archived) false]]))

(mu/defn unarchived-http-actions :- [:sequential [:map
                                                  [:id            ::lib.schema.id/action]
                                                  [:entity_id     ms/NanoIdString]
                                                  [:name          :string]
                                                  [:type          :keyword]
                                                  [:collection_id [:maybe ms/PositiveInt]]]]
  "The id, entity id, name, type, Collection id and definition of each unarchived HTTP action that `entity-ids` name."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (app-db/select-batched #(t2/select [:model/Action :id :entity_id :name :type :collection_id :http_action]
                                     {:where [:and [:in :entity_id %] (unarchived-http-action-clause nil)]})
                         entity-ids))

(mu/defn action-counts-by-collection :- [:map-of [:maybe ms/PositiveInt] :int]
  "The number of unarchived Actions without a model in each of the Collections with `collection-ids`, a nil id naming
  the data actions root."
  [collection-ids :- [:sequential [:maybe ms/PositiveInt]]]
  (let [ids    (vec (distinct (remove nil? collection-ids)))
        counts (fn [where]
                 (t2/query {:select   [:collection_id [[:count :*] :n]]
                            :from     [(t2/table-name :model/Action)]
                            :where    [:and [:= :archived false] [:= :model_id nil] where]
                            :group-by [:collection_id]}))]
    (into (zipmap collection-ids (repeat 0))
          (map (juxt :collection_id (comp long :n)))
          (concat (when (seq ids)
                    (app-db/select-batched #(counts [:in :collection_id %]) ids))
                  (when (some nil? collection-ids)
                    (counts [:= :collection_id nil]))))))

(mu/defn insert-actions!
  "Insert the Action `rows` and return the inserted instances."
  [rows :- [:sequential (mut/select-keys ::actions.schema/action.create action-columns)]]
  (app-db/insert-returning-instances! :model/Action rows))

(mu/defn update-actions! :- :nil
  "Apply each of `updates`, the `:id` of an Action and the columns to change, with one statement for each set of columns
  that rows have in common."
  [updates :- [:sequential :map]]
  (app-db/update-grouped! :model/Action updates)
  nil)

(mu/defn set-cache-invalidated-at! :- :int
  "Set `cache_invalidated_at` of the HTTP action with `action-id` to `invalidated-at` with a statement against its table,
  which leaves `updated_at` as it is, returning the number updated: 0 when no HTTP action has that id."
  [action-id      :- ::lib.schema.id/action
   invalidated-at :- ms/TemporalInstant]
  (t2/update! (t2/table-name :model/Action) :id action-id :type [:in actions.schema/http-type-names]
              {:cache_invalidated_at invalidated-at}))

(mu/defn insert-query-actions!
  "Insert the QueryAction `rows` and return the inserted instances."
  [rows :- [:sequential ::actions.schema/query-action.create]]
  (t2/insert! :model/QueryAction rows)
  (app-db/select-batched #(t2/select :model/QueryAction :action_id [:in %]) (mapv :action_id rows)))

(mu/defn insert-implicit-actions!
  "Insert the ImplicitAction `rows` and return the inserted instances."
  [rows :- [:sequential ::actions.schema/implicit-action.create]]
  (t2/insert! :model/ImplicitAction rows)
  (app-db/select-batched #(t2/select :model/ImplicitAction :action_id [:in %]) (mapv :action_id rows)))

(mu/defn update-query-actions!
  "Apply `changes` to the QueryActions of the Actions with `action-ids`, returning the number updated."
  [action-ids :- [:sequential ::lib.schema.id/action]
   changes    :- (mut/dissoc ::actions.schema/query-action.update :action_id)]
  (app-db/sum-batched app-db/update-partition-size #(t2/update! :model/QueryAction :action_id [:in %] changes) action-ids))

(mu/defn update-implicit-actions!
  "Apply `changes` to the ImplicitActions of the Actions with `action-ids`, returning the number updated."
  [action-ids :- [:sequential ::lib.schema.id/action]
   changes    :- (mut/dissoc ::actions.schema/implicit-action.update :action_id)]
  (app-db/sum-batched app-db/update-partition-size #(t2/update! :model/ImplicitAction :action_id [:in %] changes) action-ids))

(mu/defn delete-query-actions!
  "Delete the QueryActions of the Actions with `action-ids`, returning the number deleted."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/QueryAction :action_id [:in %]) action-ids))

(mu/defn delete-implicit-actions!
  "Delete the ImplicitActions of the Actions with `action-ids`, returning the number deleted."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/ImplicitAction :action_id [:in %]) action-ids))

(mu/defn actions-by-ids
  "A map of id to Action for the Actions with `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched-map #(t2/select-pk->fn identity :model/Action :id [:in %]) action-ids))

(mu/defn action-types-and-models
  "A map of id to the id, type and model Card id of the Actions with `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched-map #(t2/select-pk->fn identity [:model/Action :id :type :model_id] :id [:in %]) action-ids))

(mu/defn card-placements
  "A map of id to the id, type and Collection id of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched-map #(t2/select-pk->fn identity [:model/Card :id :type :collection_id] :id [:in %]) card-ids))

(mu/defn card-queries
  "A map of id to the query of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched-map #(t2/select-pk->fn :dataset_query :model/Card :id [:in %]) card-ids))

(mu/defn action-ids-of-models
  "The ids of the Actions of the Cards with `model-ids`."
  [model-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched #(t2/select-pks-vec :model/Action :model_id [:in %]) model-ids))

(mu/defn action-model-ids
  "The `:id` and `:model_id` of the Actions of the Cards with `model-ids`."
  [model-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched #(t2/select [:model/Action :id :model_id] :model_id [:in %]) model-ids))

(mu/defn action-ids-of-databases :- [:vector ::lib.schema.id/action]
  "The ids of the query Actions whose query runs against one of the Databases with `database-ids` and of the implicit
  Actions that write to one of their Tables."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (vec (into (set (app-db/select-batched #(t2/select-fn-set :action_id :model/QueryAction :database_id [:in %]) database-ids))
             (app-db/select-batched #(t2/select-fn-set :action_id :model/ImplicitAction
                                                       {:join  [[(t2/table-name :model/Table) :table]
                                                                [:= :table.id (u/qualified-key (t2/table-name :model/ImplicitAction) :table_id)]]
                                                        :where [:in :table.db_id %]})
                                    database-ids))))

(mu/defn implicit-action-ids-of-tables
  "The ids of the Actions whose ImplicitAction writes to one of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select-fn-vec :action_id [:model/ImplicitAction :action_id] :table_id [:in %]) table-ids))

(mu/defn unarchived-actions-in-collections
  "The unarchived Actions in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (app-db/select-batched #(t2/select :model/Action :collection_id [:in %] :archived false) collection-ids))

(mu/defn actions-in-collections
  "The Actions in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (app-db/select-batched #(t2/select :model/Action :collection_id [:in %]) collection-ids))

(mu/defn restorable-action-ids-in-collections
  "The ids of the Actions in the Collections with `collection-ids` that were archived along with them and whose model,
  if any, is not archived."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (into [] (map :id)
        (app-db/select-batched #(t2/query {:select    [:action.id]
                                           :from      [[(t2/table-name :model/Action) :action]]
                                           :left-join [[(t2/table-name :model/Card) :model]
                                                       [:= :model.id :action.model_id]]
                                           :where     [:and
                                                       [:in :action.collection_id %]
                                                       [:= :action.archived true]
                                                       [:= :action.archived_directly false]
                                                       [:or [:= :action.model_id nil] [:= :model.archived false]]]})
                               collection-ids)))

(mu/defn query-actions
  "The QueryActions of the Actions with `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched #(t2/select :model/QueryAction :action_id [:in %]) action-ids))

(mu/defn query-action
  "The QueryAction of the Action with `action-id`, or nil."
  [action-id :- ::lib.schema.id/action]
  (t2/select-one :model/QueryAction :action_id action-id))

(mu/defn implicit-action-table-id
  "The Table id of the ImplicitAction of the Action with `action-id`, or nil."
  [action-id :- ::lib.schema.id/action]
  (t2/select-one-fn :table_id [:model/ImplicitAction :table_id] :action_id action-id))

(mu/defn tables-with-fields
  "The Tables with `table-ids`, with their Fields hydrated."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (t2/hydrate (tables table-ids) :fields))

(mu/defn implicit-actions
  "The ImplicitActions of the Actions with `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched #(t2/select :model/ImplicitAction :action_id [:in %]) action-ids))

(mu/defn actions-with-id
  "The Actions with `action-id` (usually a single Action, since ids are unique)."
  [action-id :- [:maybe ::lib.schema.id/action]]
  (t2/select :model/Action :id action-id))

(mu/defn actions-with-ids
  "The Actions whose `:id` is in `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched #(t2/select :model/Action :id [:in %]) action-ids))

(mu/defn unarchived-action-with-id
  "The unarchived Actions with `action-id` (usually a single Action, since ids are unique)."
  [action-id :- [:maybe ::lib.schema.id/action]]
  (t2/select :model/Action :id action-id :archived false))

(mu/defn action-with-entity-id
  "The Actions with `entity-id` (usually a single Action, since entity ids are unique)."
  [entity-id :- :string]
  (t2/select :model/Action :entity_id entity-id))

(mu/defn fields-for-parameters
  "The id, base type, display name, and description of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select [:model/Field :id :base_type :display_name :description] :id [:in %]) field-ids))

(mu/defn action-database-settings
  "The id and Database settings of the Actions with `action-ids`."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched #(t2/query {:select    [:action.id :db.settings]
                                     :from      [[(t2/table-name :model/Action) :action]]
                                     :left-join (action-database-joins)
                                     :where     [:and [:in :action.id %] [:not= :db.id nil]]})
                         action-ids))

(mu/defn card-scope-columns
  "The query-relevant columns of the Card with `card-id`, plus its Collection id and display, or nil."
  [card-id :- ::lib.schema.id/card]
  ;; Spelled out rather than calling `metabase.queries.core/card-query-info`: `queries` loads `actions` (via
  ;; `driver-api`), so requiring its API namespace back from here is a cyclic load. `queries.card-schema` is the
  ;; dependency-free namespace that exists for exactly this.
  (t2/select-one (queries.card-schema/selection [:collection_id :database_id :display]) :id card-id))

(mu/defn dashboard-collection-id
  "The Collection id of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one-fn :collection_id [:model/Dashboard :collection_id] :id dashboard-id))

(mu/defn writable-table-exists?
  "Whether the Database with `database-id` has a writable Table."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Table :db_id database-id :is_writable true))

(mu/defn table-with-unknown-writability-exists?
  "Whether the Database with `database-id` has a Table whose writability is unknown."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Table :db_id database-id :is_writable nil))

(mu/defn synced-action-items :- [:sequential ::actions.schema/action]
  "The Actions with `ids`, with their model and its Collection, and their own Collection, with ancestors, as remote
  sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root         (collection.root/hydrated-root-collection)
        actions-root (collection.root/hydrated-root-collection :data-actions)]
    (-> (app-db/select-batched #(t2/select [:model/Action :id :name :type :model_id :collection_id] :id [:in %]) ids)
        (t2/hydrate [:model [:collection :effective_ancestors]] [:collection :effective_ancestors])
        (->> (mapv (fn [action]
                     (if (:model_id action)
                       (-> (collection.root/hydrate-root-collection action root)
                           (update :model #(some-> % (collection.root/hydrate-root-collection root))))
                       ;; The nested hydration leaves a map without a model, which the change list would take for
                       ;; one in the default root.
                       (-> (collection.root/hydrate-root-collection action actions-root)
                           (assoc :model nil)))))))))

(mu/defn query-action-queries :- [:map-of ::lib.schema.id/action :map]
  "The `:dataset_query` of the QueryActions of the Actions with `action-ids`, keyed by Action id."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched-map #(t2/select-fn->fn :action_id :dataset_query :model/QueryAction :action_id [:in %])
                             action-ids))

(mu/defn implicit-action-table-ids :- [:map-of ::lib.schema.id/action [:maybe ::lib.schema.id/table]]
  "The `:table_id` of the ImplicitActions of the Actions with `action-ids`, keyed by Action id."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (app-db/select-batched-map #(t2/select-fn->fn :action_id :table_id :model/ImplicitAction :action_id [:in %])
                             action-ids))

(mu/defn dependency-action-items :- :map
  "The query of the Actions the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`: those of a
  model in the collections the user reads, and those without one in the data actions collections the user reads, HTTP
  actions only for a superuser, without those in personal collections unless `:include-personal-collections?`,
  located by their collection or the root they sit in."
  [{:keys [include-archived include-personal-collections? is-superuser?] :as opts}
   :- :metabase.dependencies.items/items-opts]
  (let [location [:coalesce
                  :collection.name
                  [:case
                   [:= :action.model_id nil]
                   (:name (collection.root/root-collection-with-ui-details :data-actions))
                   :else
                   (:name (collection.root/root-collection-with-ui-details nil))]]]
    {:select    [[:action.id :entity_id] [:action.name :name] [location :location]]
     :from      [[(t2/table-name :model/Action) :action]]
     :left-join [[(t2/table-name :model/Collection) :collection] [:= :action.collection_id :collection.id]]
     :where     (into [:and]
                      (remove nil?)
                      [[:or
                        [:and
                         [:not= :action.model_id nil]
                         (collections.listing/visible-in-collections-clause :action opts include-archived nil)]
                        [:and
                         [:= :action.model_id nil]
                         (when-not is-superuser?
                           [:not-in :action.type actions.schema/http-type-names])
                         (collections.listing/visible-in-collections-clause :action opts include-archived :data-actions)]]
                       (collections.listing/archived-clause :action include-archived)
                       (when-not include-personal-collections?
                         (collections.listing/outside-personal-collections-clause :action :collection))])}))

(mu/defn collection-action-items :- [:maybe :map]
  "The query of the actions without a model in `collection` that the collection items listing of `opts` holds, HTTP
  actions only with `:http-types?`, nil when `collection` is not in the namespace of data actions or data apps or
  `opts` restrict the items to those created by a user, which actions do not record, and none of them when `opts`
  restrict the items to the pinned ones, which no action is."
  [collection                                                   :- :map
   {:keys [archived? pinned-state created-by-id http-types?]} :- :map]
  (when (and (contains? #{collection/data-actions-ns collection/data-apps-ns} (some-> (:namespace collection) keyword))
             (nil? created-by-id))
    {:select [:action.id :action.collection_id :action.name :action.description :action.entity_id
              :action.archived :action.archived_directly [[:literal "action"] :model]]
     :from   [[(t2/table-name :model/Action) :action]]
     :where  [:and
              (collections.listing/poison-when-pinned-clause pinned-state)
              [:= :action.collection_id (:id collection)]
              [:= :action.model_id nil]
              (when-not http-types?
                [:not-in :action.type actions.schema/http-type-names])
              [:= :action.archived (boolean archived?)]]}))
