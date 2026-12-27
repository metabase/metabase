(ns metabase-enterprise.transform-table-remapping.models.transform-table-remapping
  "A table remapping names an original table and its replacement: queries that name the original read the replacement,
  and transforms that target the original write to the replacement. Each remote sync worktree has its own remappings."
  (:require
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase-enterprise.transform-table-remapping.schema :as transform-table-remapping.schema]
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

(methodical/defmethod t2/table-name :model/TransformTableRemapping [_model] :transform_table_remapping)

(doto :model/TransformTableRemapping
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/timestamped?))

;;; --------------------------------------------------- Permissions --------------------------------------------------

(doto :model/TransformTableRemapping
  (derive ::mi/read-policy.superuser)
  (derive ::mi/write-policy.superuser))

;;; ----------------------------------------------------- Tables -----------------------------------------------------

(def ^:private from-table (juxt :database_id :from_schema :from_table_name))
(def ^:private to-table   (juxt :database_id :to_schema :to_table_name))

;;; ----------------------------------------------------- Writes -----------------------------------------------------

(mu/defn- table-label :- :string
  "`<schema>.<table>`, for a tuple that [[from-table]] or [[to-table]] returns."
  [[_database-id schema table-name] :- [:tuple
                                        ::lib.schema.id/database
                                        ::transform-table-remapping.schema/schema-name
                                        ::transform-table-remapping.schema/table-name]]
  (str schema "." table-name))

(mu/defn- check-databases
  "Throws a 400 unless each of `rows` satisfies these rules:

  - its Database is a SQL database
  - its Database has no database routing
  - its Database has schemas
  - it has a `:from_schema`"
  [rows :- [:sequential ::transform-table-remapping.schema/transform-table-remapping.create]]
  (let [id->database (transform-table-remapping.db/databases (into [] (map :database_id) rows))]
    (doseq [[database-id rows]   (group-by :database_id rows)
            :let                 [{driver :engine :as database} (id->database database-id)]
            ;; the foreign key refuses the rows of a missing one
            :when                database]
      (api/check-400 (isa? driver/hierarchy driver :sql) (tru "Tables can only be remapped in a SQL database."))
      (api/check-400 (not (database-routing/db-routing-enabled? (driver.u/ensure-lib-database database)))
                     (tru "Table remapping doesn''t work with database routing. Turn off one of the two."))
      (api/check-400 (driver.u/supports? driver :schemas database)
                     (tru "Tables can only be remapped in a database with schemas."))
      (doseq [{:keys [from_schema from_table_name]} rows]
        (api/check-400 from_schema
                       (tru "{0} has no schema, and table remapping needs one. Choose a schema for it."
                            from_table_name))))))

(mu/defn- check-tables
  "Throws a 400 unless each of `rows` satisfies these rules, among `rows` and the stored remappings of the worktree:

  - its original and its replacement are different tables
  - its original has no other remapping
  - its original is the replacement of no table
  - its replacement is the original of no remapping
  - its replacement is the replacement of no other table"
  [rows :- [:sequential ::transform-table-remapping.schema/transform-table-remapping.create]]
  (let [stored    (transform-table-remapping.db/transform-table-remappings-of-databases
                   (into [] (map :database_id) rows))
        originals (frequencies (map from-table (concat stored rows)))
        replaced  (frequencies (map to-table (concat stored rows)))]
    (doseq [row  rows
            :let [from (from-table row)
                  to   (to-table row)]]
      (api/check-400 (not= from to) (tru "A table can''t replace itself."))
      (api/check-400 (= 1 (originals from)) (tru "{0} can have only one remapping." (table-label from)))
      (api/check-400 (not (replaced from))
                     (tru (str "{0} is the replacement of another table, so it can''t have a replacement too. "
                               "Choose another table.")
                          (table-label from)))
      (api/check-400 (not (originals to))
                     (tru "{0} has a remapping, so it can''t replace another table." (table-label to)))
      (api/check-400 (= 1 (replaced to))
                     (tru "{0} is the replacement of another table already." (table-label to))))))

(mu/defn- check-new-remappings
  "Throws a 400 when one of the new TransformTableRemapping `rows` breaks a rule of [[check-databases]] or
  [[check-tables]]."
  [rows :- [:sequential ::transform-table-remapping.schema/transform-table-remapping.create]]
  (check-databases rows)
  (check-tables rows))

(mu/defn create-transform-table-remappings! :- [:sequential (ms/InstanceOf :model/TransformTableRemapping)]
  "Inserts the TransformTableRemapping `rows` and returns the inserted instances, in one transaction. Throws a 400 when
  a Database doesn't support remapping, an original already has a remapping, or remappings would form a chain or share a
  replacement.

  Two calls at once don't see each other's rows, so together they can form a chain or share a replacement. A caller that
  can run at the same time as another one has to hold a lock."
  [rows :- [:sequential ::transform-table-remapping.schema/transform-table-remapping.create]]
  (app-db/create-batched! :model/TransformTableRemapping rows {:before-create check-new-remappings}))

(mu/defn delete-transform-table-remappings! :- :nil
  "Deletes the TransformTableRemappings with `ids`, in one transaction."
  [ids :- [:sequential ::transform-table-remapping.schema/id]]
  (app-db/delete-batched! :model/TransformTableRemapping ids {}))

;;; ------------------------------------------------------ Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TransformTableRemapping [_model]
  {:skip? false})
