(ns metabase-enterprise.table-remapping.models.table-remapping
  "A table remapping: queries in a worktree read a replacement table in place of the original one. The default worktree
  has none, so production content always reads the original tables."
  (:require
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; --------------------------------------------------- Definition ---------------------------------------------------

(methodical/defmethod t2/table-name :model/TableRemapping [_model] :table_remapping)

(doto :model/TableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

;; A table without a schema has an empty one in the app DB, so that the unique constraint covers it.

(t2/deftransforms :model/TableRemapping
  {:from_schema {:in identity, :out not-empty}
   :to_schema   {:in identity, :out not-empty}})

(t2/define-before-insert :model/TableRemapping
  [remapping]
  (app-db/check-non-default-worktree (tru "Tables can only be remapped in a worktree."))
  (-> remapping
      (update :from_schema str)
      (update :to_schema str)))

;;; --------------------------------------------------- Permissions --------------------------------------------------

(doto :model/TableRemapping
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser)
  (derive ::mi/create-policy.superuser))

;;; ----------------------------------------------------- Tables -----------------------------------------------------

(def ^:private from-table (juxt :database_id :from_schema :from_table_name))
(def ^:private to-table   (juxt :database_id :to_schema :to_table_name))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn- table-label :- :string
  "The name of a table of [[from-table]] or [[to-table]], with its schema when it has one."
  [[_database-id schema table-name] :- [:tuple
                                        ::lib.schema.id/database
                                        ::table-remapping.schema/schema-name
                                        ::table-remapping.schema/table-name]]
  (cond->> table-name
    schema (str schema ".")))

(mu/defn- check-databases
  "Throws a 400 unless the Database of each of `rows` satisfies these rules:

  - it exists
  - it is a SQL database
  - it has no database routing
  - it has schemas exactly when the row does"
  [rows :- [:sequential ::table-remapping.schema/table-remapping.create]]
  (let [id->database (table-remapping.db/databases (into [] (map :database_id) rows))]
    (doseq [[database-id rows]   (group-by :database_id rows)
            :let                 [{driver :engine :as database} (id->database database-id)]]
      (api/check-400 database (tru "Database {0} does not exist." database-id))
      (api/check-400 (isa? driver/hierarchy driver :sql) (tru "Tables can only be remapped in a SQL database."))
      (api/check-400 (not (database-routing/db-routing-enabled? (driver.u/ensure-lib-database database)))
                     (tru "Tables can''t be remapped in a database with database routing."))
      (let [schemas (mapcat (juxt :from_schema :to_schema) rows)]
        (if (driver.u/supports? driver :schemas database)
          (api/check-400 (every? some? schemas) (tru "Choose the schema of each table."))
          (api/check-400 (every? nil? schemas) (tru "This database has no schemas.")))))))

(mu/defn- check-tables
  "Throws a 400 unless each of `rows` satisfies these rules:

  - its tables differ
  - its original has no other remapping
  - its original replaces no table, and its replacement has no remapping"
  [rows :- [:sequential ::table-remapping.schema/table-remapping.create]]
  (let [stored    (table-remapping.db/table-remappings-of-databases (into [] (map :database_id) rows))
        originals (frequencies (map from-table (concat stored rows)))
        replaced  (into #{} (map to-table) (concat stored rows))]
    (doseq [row  rows
            :let [from (from-table row)
                  to   (to-table row)]]
      (api/check-400 (not= from to) (tru "A table can''t replace itself."))
      (api/check-400 (= 1 (originals from)) (tru "{0} already has a remapping." (table-label from)))
      (api/check-400 (not (replaced from)) (tru "{0} already replaces another table." (table-label from)))
      (api/check-400 (not (originals to)) (tru "{0} has a remapping, so it can''t replace another table." (table-label to))))))

(mu/defn- check-new-remappings
  "Throws a 400 when one of the new TableRemapping `rows` can't be created."
  [rows :- [:sequential ::table-remapping.schema/table-remapping.create]]
  (check-databases rows)
  (check-tables rows))

(mu/defn create-table-remappings! :- [:sequential (ms/InstanceOf :model/TableRemapping)]
  "Inserts the TableRemapping `rows` and returns the inserted instances, in one transaction."
  [rows :- [:sequential ::table-remapping.schema/table-remapping.create]]
  (app-db/create-batched! :model/TableRemapping rows {:before-create check-new-remappings}))

(mu/defn delete-table-remappings! :- :nil
  "Deletes the TableRemappings with `ids`, in one transaction."
  [ids :- [:sequential ::table-remapping.schema/id]]
  (app-db/delete-batched! :model/TableRemapping ids {}))

;;; ------------------------------------------------------ Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TableRemapping [_model]
  {:skip? false})
