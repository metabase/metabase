(ns ^{:instrument/args true} metabase.transforms-base.db
  "Application database queries for the transforms base module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn transform-source
  "The source of the Transform with `transform-id`, or nil."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one-fn :source [:model/Transform :id :source] :id transform-id))

(mu/defn transform-sources
  "The map from each of `transform-ids` that exists to its source."
  [transform-ids :- [:sequential ::lib.schema.id/transform]]
  (mdb/select-batched-map #(t2/select-pk->fn :source [:model/Transform :id :source] :id [:in %])
                          transform-ids))

(mu/defn transforms-for-ordering
  "The id, name, target, target Database id, source Database id, and table dependencies of every Transform."
  []
  (t2/select [:model/Transform :id :name :target :target_db_id :source_database_id :table_dependencies]))

(mu/defn transform
  "The Transform with `transform-id`, or nil."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one :model/Transform :id transform-id))

(mu/defn database-exists?
  "Whether a Database with `database-id` exists."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :id database-id))

(mu/defn field-table-id
  "The Table id of the Field with `field-id`, or nil."
  [field-id :- ::lib.schema.id/field]
  (t2/select-one-fn :table_id :model/Field :id field-id))

(mu/defn target-table
  "The Table named `table-name` in `schema` of the Database with `database-id` also matching the key-value
  `conditions`, or nil."
  [database-id :- ::lib.schema.id/database
   schema      :- [:maybe :string]
   table-name  :- :string
   & conditions :- [:* [:or :keyword :string :int :boolean]]]
  (apply t2/select-one :model/Table :db_id database-id :schema schema :name table-name conditions))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- [:maybe ::lib.schema.id/table]]
  (t2/select-one :model/Table :id table-id))

(mu/defn table-for-transform
  "The target Table of the Transform with `transform-id`, or nil. `transform-id` is nil for a transform
  that hasn't been saved yet, in which case there is no target Table either."
  [transform-id :- [:maybe ::lib.schema.id/transform]]
  (when transform-id
    (when-let [table-id (t2/select-one-fn :target_table_id [:model/Transform :target_table_id]
                                          :id transform-id)]
      (t2/select-one :model/Table :id table-id))))

(mu/defn active-field-names-for-table
  "The names of the active Fields of the Table with `table-id`, in position order."
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn-vec :name [:model/Field :name :position]
                    :table_id table-id :active true
                    {:order-by [[:position :asc]]}))

(mu/defn- table-refs-matching
  "The id, Database id, schema, and name of the Tables, active or not, matching any of `refs` (each a
  `[db-id schema table-name]` tuple; `schema` may be nil)."
  [refs :- [:sequential ::transforms-base.schema/table-ref]]
  (mdb/select-batched (fn [refs]
                        (t2/select [:model/Table :id :db_id :schema :name]
                                   {:where (into [:or]
                                                 (map (fn [[db-id schema table-name]]
                                                        [:and
                                                         [:= :db_id db-id]
                                                         (if (some? schema)
                                                           [:= :schema schema]
                                                           [:is :schema nil])
                                                         [:= :name table-name]]))
                                                 refs)}))
                      refs))

(def ^:private refs-per-statement
  "The number of refs one statement of [[table-ids-by-ref]] matches."
  ;; Far below `select-partition-size`: with thousands of refs in one OR, MySQL stops using the index and scans
  ;; `metabase_table`, and Postgres spends seconds compiling the condition.
  100)

(mu/defn table-ids-by-ref :- [:map-of ::transforms-base.schema/table-ref ::lib.schema.id/table]
  "The id of the Table that each of `refs`, `[db-id schema table-name]` tuples whose `schema` may be nil, names, by
  ref. A ref that names no Table has no entry. The Table can be inactive."
  [refs :- [:sequential ::transforms-base.schema/table-ref]]
  (u/index-by (juxt :db_id :schema :name) :id
              (into [] (comp (distinct) (partition-all refs-per-statement) (mapcat table-refs-matching)) refs)))

(mu/defn table-refs
  "The id, Database id, schema, and name of the Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Table :id :db_id :schema :name] :id [:in %]) table-ids))
