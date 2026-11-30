(ns metabase.warehouse-schema.models.table-group-declaration
  "A Table group declaration: an admin's statement that some Tables of one schema are the partitions of one Table
  (`PARTITION`), or that some schemas are shards with the same Tables (`SHARD`). Only the Enterprise feature
  `:conformance-sync` reads a declaration and makes Conformance Groups from it; without it,
  [[metabase.sync.sync-metadata.conformance/dissolve-groups!]] deletes the groups and leaves the declarations, which
  apply again when the feature returns."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.models.database :as database]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/TableGroupDeclaration [_model] :metabase_table_group_declaration)

(doto :model/TableGroupDeclaration
  (derive :metabase/model)
  (derive :hook/timestamped?))

(t2/deftransforms :model/TableGroupDeclaration
  {:members mi/transform-json})

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(defn- claims
  "The `[db-id kind member]` claims of the declaration `row`: one for each of its Table ids or schema names."
  [{:keys [db_id kind members]}]
  (map (fn [member] [db_id kind member]) members))

(defn- check-table-group-declarations
  "Throw a 400 unless every declaration of `rows`, the declarations to write, satisfies these rules:

  - none of its Table ids or schema names is in another declaration of the same kind and Database, among `rows` and
    the stored declarations whose ids are not in `rows`"
  [rows]
  (let [ids     (into #{} (keep :id) rows)
        stored  (remove (comp ids :id)
                        (warehouse-schema.db/table-group-declarations-of-databases
                         (into [] (comp (map :db_id) (distinct)) rows)))
        claimed (frequencies (mapcat claims (concat stored rows)))
        taken   (some (fn [claim] (when (> (claimed claim 0) 1) claim)) (mapcat claims rows))]
    (when-let [[_ kind member] taken]
      (throw (ex-info (if (= "SHARD" kind)
                        (tru "The schema {0} is already in another grouping." (pr-str member))
                        (tru "A table is already in another grouping."))
                      {:status-code 400 :member member})))))

(mu/defn create-table-group-declarations! :- [:sequential ::warehouse-schema.schema/table-group-declaration]
  "Insert the TableGroupDeclaration `rows` and return the inserted declarations. Throws a 400 when a Table or schema of
  a row is in another declaration. Publishes no event: the caller runs the conformance step, which no consumer of
  events reads."
  [rows :- [:sequential ::warehouse-schema.schema/table-group-declaration.create]]
  (mdb/create-batched! :model/TableGroupDeclaration rows
                       {:before-create (fn [rows] (check-table-group-declarations rows) nil)}))

(mu/defn update-table-group-declarations! :- :nil
  "Apply `updates`, each the `:id` of a TableGroupDeclaration and the columns to change. Throws a 400 when a Table or
  schema of an updated declaration is in another declaration."
  [updates :- [:sequential ::warehouse-schema.schema/table-group-declaration.update]]
  (mdb/update-batched! :model/TableGroupDeclaration updates
                       {:before-update (fn [updates id->stored]
                                         (check-table-group-declarations
                                          (map (fn [update] (merge (id->stored (:id update)) update)) updates))
                                         nil)}))

(mu/defn delete-table-group-declarations! :- :nil
  "Delete the TableGroupDeclarations with `ids`. The groups made from them lose their `declaration_id` through the
  foreign key; the next run of the conformance step deletes them."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! :model/TableGroupDeclaration ids {}))

;; `db_id` has no foreign key: MySQL 9 limits the tables in the delete cascade of a Database, and the Database table
;; is at that limit.
(defmethod database/delete-for-databases! :model/TableGroupDeclaration
  [_model databases]
  (delete-table-group-declarations!
   (warehouse-schema.db/table-group-declaration-ids-of-databases (mapv :id databases))))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/TableGroupDeclaration [_model]
  {:skip? false})
