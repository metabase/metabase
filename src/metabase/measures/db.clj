(ns metabase.measures.db
  "Application database queries for the measures module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.measures.schema :as measures.schema]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn synced-measures-filter-clause :- [:maybe [:fn vector?]]
  "The clause over the Measure table aliased `alias` that the measures remote sync syncs meet, the unarchived ones, and
  nil with `:built-in?`, since no measure is built in."
  [alias               :- :keyword
   {:keys [built-in?]} :- ::remote-sync.schema/synced-filter-opts]
  (when-not built-in?
    [:= (u/qualified-key alias :archived) false]))

(mu/defn synced-measure-ids-query :- [:fn map?]
  "The HoneySQL query of the ids of the measures remote sync syncs, the unarchived ones of the tables it syncs."
  []
  ^:allow-subquery
  {:select    [[:measure.id :id]]
   :from      [[(t2/table-name :model/Measure) :measure]]
   :left-join [[(t2/table-name :model/TableUserSettings) :settings] [:= :settings.table_id :measure.table_id]
               [(t2/table-name :model/Collection) :collection]      [:= :collection.id :settings.collection_id]]
   :where     [:and
               (synced-measures-filter-clause :measure nil)
               (remote-sync/synced-filter-clause :model/TableUserSettings :settings nil)
               (remote-sync/synced-filter-clause :model/Collection :collection {:namespaces [nil]})]})

(mu/defn measure
  "The Measure with `id`, or nil."
  [id :- ::lib.schema.id/measure]
  (t2/select-one :model/Measure :id id))

(mu/defn unarchived-measures
  "The unarchived Measures, in case-insensitive name order."
  []
  (t2/select :model/Measure, :archived false, {:order-by [[[:lower :name] :asc]]}))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- [:maybe ::lib.schema.id/table]]
  (t2/select-one :model/Table :id table-id))

(mu/defn table-perms-columns
  "The Database id, schema, and id of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one [:model/Table :db_id :schema :id] :id table-id))

(mu/defn set-measure-dimensions!
  "Set the dimensions and dimension mappings of the Measure with `id`."
  [id                 :- ::lib.schema.id/measure
   dimensions         :- [:maybe [:sequential ::measures.schema/measure.dimension]]
   dimension-mappings :- [:maybe [:sequential ::measures.schema/measure.dimension-mapping]]]
  (t2/update! :model/Measure :id id {:dimensions dimensions, :dimension_mappings dimension-mappings}))

(mu/defn synced-measure-items :- [:sequential ::measures.schema/measure]
  "The Measures with `ids`, with their Table and its Collection and ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection)]
    (-> (mdb/select-batched #(t2/select [:model/Measure :id :name :table_id] :id [:in %]) ids)
        (t2/hydrate [:table [:collection :effective_ancestors]])
        (->> (mapv (fn [row] (update row :table #(some-> % (update :collection (fn [collection] (or collection root)))))))))))

(mu/defn dependency-measure-items :- :map
  "The query of the Measures the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`: those of the
  tables the user queries, located by their table."
  [{:keys [include-archived] :as opts} :- :metabase.dependencies.items/items-opts]
  {:select    [[:measure.id :entity_id] [:measure.name :name] [:table.display_name :location]]
   :from      [[(t2/table-name :model/Measure) :measure]]
   :left-join [[(t2/table-name :model/Table) :table] [:= :measure.table_id :table.id]]
   :where     (into [:and]
                    (remove nil?)
                    [[:in :measure.table_id ^:allow-subquery {:select [(u/qualified-key (t2/table-name :model/Table) :id)]
                                                              :from   [(t2/table-name :model/Table)]
                                                              :where  (collections.listing/visible-tables-clause (u/qualified-key (t2/table-name :model/Table) :id) opts)}]
                     (collections.listing/archived-clause :measure include-archived)])})
