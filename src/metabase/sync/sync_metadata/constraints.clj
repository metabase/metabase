(ns metabase.sync.sync-metadata.constraints
  "Sync table-level constraints (`primary_key`, `unique`, `foreign_key`, `check`) from warehouse system catalogs into
  `metabase_table_constraint` during Stage 1A metadata sync."
  (:require
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(def ^:private empty-stats
  {:total-constraints   0
   :updated-constraints 0})

(defn- canonical-constraint
  "Canonical representation of a constraint row (without `:id`, `:table_id`, or timestamps) for diffing and sorting."
  [{:keys [name constraint-type constraint_type columns target-schema target_schema target-table target_table
           target-columns target_columns check-clause check_clause is-enforced is_enforced is-rely is_rely]}]
  (let [ctype (or constraint-type constraint_type)
        tcols (or target-columns target_columns)]
    {:name            name
     :constraint_type ctype
     :columns         (vec (or columns []))
     :target_schema   (or target-schema target_schema)
     :target_table    (or target-table target_table)
     :target_columns  (when (seq tcols) (vec tcols))
     :check_clause    (or check-clause check_clause)
     :is_enforced     (if (some? is-enforced) is-enforced is_enforced)
     :is_rely         (if (some? is-rely) is-rely is_rely)}))

(defn- constraint-sort-key
  [{:keys [constraint_type name columns target_schema target_table check_clause]}]
  [constraint_type (or name "") (vec columns) (or target_schema "") (or target_table "") (or check_clause "")])

(defn- reconcile-constraints!
  "Reconcile incoming constraint `entries` against stored `:model/TableConstraint` rows for `key->table-id`."
  [key->table-id entries]
  (let [all-table-ids (vec (distinct (vals key->table-id)))
        by-table-id   (reduce (fn [acc {:keys [table-schema table-name] :as entry}]
                                (if-let [table-id (get key->table-id [(some-> table-schema u/lower-case-en)
                                                                      (u/lower-case-en table-name)])]
                                  (update acc table-id (fnil conj []) (canonical-constraint entry))
                                  acc))
                              {}
                              entries)
        desired       (into {}
                            (map (fn [table-id]
                                   [table-id (vec (distinct (sort-by constraint-sort-key (get by-table-id table-id []))))]))
                            all-table-ids)
        existing-rows (group-by :table_id (sync.db/table-constraints-for-tables all-table-ids))
        existing      (into {}
                            (map (fn [table-id]
                                   [table-id (vec (sort-by constraint-sort-key
                                                           (map canonical-constraint (get existing-rows table-id []))))]))
                            all-table-ids)
        changed-ids   (filterv #(not= (get existing %) (get desired %)) all-table-ids)
        rows-to-write (into []
                            (mapcat (fn [table-id]
                                      (map #(assoc % :table_id table-id) (get desired table-id []))))
                            changed-ids)]
    (when (seq changed-ids)
      (sync.db/replace-table-constraints! changed-ids rows-to-write))
    {:total-constraints   (reduce + 0 (map count (vals desired)))
     :updated-constraints (count rows-to-write)}))

(mu/defn sync-constraints-for-table!
  "Sync table constraints for an individual `table` when its driver implements `describe-table-constraints`."
  ([table :- ::warehouse-schema.schema/table]
   (sync-constraints-for-table! (driver.u/lib-database (:db_id table)) table))
  ([database :- ::lib.schema.metadata/database
    table    :- ::warehouse-schema.schema/table]
   (let [result (sync-util/with-error-handling (format "Error syncing constraints for %s"
                                                       (sync-util/name-for-logging table))
                  (let [driver       (driver.u/database->driver database)
                        schema-names (when (driver.u/supports? driver :schemas database)
                                       [(:schema table)])
                        entries      (fetch-metadata/table-constraints-metadata database
                                                                                :schema-names schema-names
                                                                                :table-names [(:name table)])]
                    (if (nil? entries)
                      empty-stats
                      (reconcile-constraints! {[(some-> (:schema table) u/lower-case-en)
                                                (u/lower-case-en (:name table))]
                                               (:id table)}
                                              (into [] entries)))))]
     (if (map? result) result empty-stats))))

(mu/defn sync-constraints!
  "Sync table constraints across all active tables of `database` when its driver implements
  `describe-table-constraints`."
  [database :- ::lib.schema.metadata/database]
  (let [result (sync-util/with-error-handling (format "Error syncing constraints for %s"
                                                      (sync-util/name-for-logging database))
                 (let [driver       (driver.u/database->driver database)
                       schema-names (when (driver.u/supports? driver :schemas database)
                                      (sync-util/sync-schemas database))
                       entries      (fetch-metadata/table-constraints-metadata database :schema-names schema-names)]
                   (if (nil? entries)
                     empty-stats
                     (reconcile-constraints! (sync.db/active-table-ids-by-lower-schema-and-name (:id database))
                                             (into [] entries)))))]
    (if (map? result) result empty-stats)))
