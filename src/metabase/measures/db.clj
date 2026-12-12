(ns ^{:instrument/args true} metabase.measures.db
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

(mu/defn synced-measures-clause :- [:fn vector?]
  "The clause over the Measure table aliased `alias` selecting the measures of the tables remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  [:and
   (when-not (:include-archived? opts)
     [:= (u/qualified-key alias :archived) false])
   [:in (u/qualified-key alias :table_id)
    ^:allow-subquery {:select [:settings.table_id]
                      :from   [[(t2/table-name :model/TableUserSettings) :settings]]
                      :where  (remote-sync/synced-filter-clause :model/TableUserSettings :settings opts)}]])

(mu/defn measure-ids-of-tables :- [:sequential ::lib.schema.id/measure]
  "The ids of the Measures of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select-pks-vec :model/Measure :table_id [:in %]) table-ids))

(mu/defn measure-ids-of-databases :- [:sequential ::lib.schema.id/measure]
  "The ids of the Measures of the Tables of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select-pks-vec :model/Measure
                                          :table_id [:in ^:allow-subquery {:select [:id]
                                                                           :from   [(t2/table-name :model/Table)]
                                                                           :where  [:in :db_id %]}])
                      database-ids))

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

(mu/defn tables-by-ids :- [:map-of ::lib.schema.id/table :map]
  "Each of the Tables with `table-ids`, by Table id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Table :id [:in %]) table-ids))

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
