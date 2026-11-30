(ns metabase.sync.sync-metadata.conformance
  "The sync entry points of conformance-aware sync, an Enterprise feature (`:conformance-sync`) that groups the
  structurally identical Tables of a Database into Conformance Groups so that analysis samples one Table for each
  group. Each entry point is a `defenterprise` stub; its OSS behavior is what sync does with no groups.

  Without the feature, sync dissolves the groups of a Database and opens its closed Tables ([[dissolve-groups!]]), so
  that the former Member Fields are fingerprinted again and sync reads every Table."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.sync.db :as sync.db]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-conformance-group :as table-conformance-group]))

(set! *warn-on-reflection* true)

(def presentation-columns
  "The user-settable columns that all the Fields of a Shared Field hold the same value of. The target of a foreign key
  and the remapping of a Field are not among them: they name Fields of one schema."
  [:settings :display_name :description :semantic_type :has_field_values :coercion_strategy :effective_type])

(defn- open-closed-tables!
  "Clear the `closed_at` of the Tables of the Database with `database-id`, so that sync reads them again, and return
  their number."
  [database-id]
  (let [table-ids (sync.db/closed-table-ids database-id)]
    (table/set-conformance-columns! (mapv (fn [id] {:id id :closed_at nil}) table-ids))
    (count table-ids)))

(defn dissolve-groups!
  "Delete the Conformance Groups of the Database with `database-id`, clear the pointers of its Tables and Fields to
  them, so that analysis fingerprints the former Member Fields, and clear the `closed_at` of its Tables, so that sync
  reads them again. Leaves `is_shared` and `is_customized` as they are, and the close rules and the declarations
  too, which apply again when the feature returns. Runs two queries when the Database has no group and no closed
  Table. Returns the sync step summary."
  [database-id]
  (let [group-ids (sync.db/conformance-group-ids database-id)
        opened    (open-closed-tables! database-id)]
    (if (empty? group-ids)
      {:total-groups 0 :deleted-groups 0 :updated-tables opened :updated-fields 0}
      (let [field-ids (sync.db/field-ids-with-conformance-pointers database-id)
            table-ids (sync.db/table-ids-in-conformance-groups database-id)]
        (field/set-conformance-pointers!
         (mapv (fn [id] {:id id :canonical_field_id nil :values_source_field_id nil}) field-ids))
        (table/set-conformance-columns! (mapv (fn [id] {:id id :conformance_group_id nil}) table-ids))
        (table-conformance-group/delete-table-conformance-groups! (vec group-ids))
        (log/infof "Dissolved %d conformance groups of Database %d: %d Tables and %d Fields changed, %d Tables opened"
                   (count group-ids) database-id (count table-ids) (count field-ids) opened)
        {:total-groups   0
         :deleted-groups (count group-ids)
         :updated-tables (+ (count table-ids) opened)
         :updated-fields (count field-ids)}))))

(defenterprise sync-conformance-groups!
  "Group the active Tables of `database` into Conformance Groups and set the pointers of their Tables and Fields,
  returning the sync step summary. OSS has no groups: it dissolves the groups of `database`."
  metabase-enterprise.conformance-sync.core
  [database]
  (dissolve-groups! (u/the-id database)))

(defenterprise attach-table!
  "Attach the new `table`, whose Fields are synced, to the Conformance Group it fits. Returns true if the Table is
  attached, in which case it needs no analysis. OSS has no groups: false."
  metabase-enterprise.conformance-sync.core
  [_table]
  false)

(defenterprise propagate-classification!
  "Copy the semantic type and `has_field_values` of the Canonical Fields onto the Member Fields of the Tables with
  `table-ids`, or of all the Tables of the Database with `database-id` when `table-ids` is nil. OSS has no groups: it
  does nothing."
  metabase-enterprise.conformance-sync.core
  [_database-id _table-ids]
  nil)

(defenterprise propagate-entity-types!
  "Copy the entity type of the Canonical Table of each Conformance Group of the Database with `database-id` onto its
  Member Tables. OSS has no groups: it does nothing."
  metabase-enterprise.conformance-sync.core
  [_database-id]
  nil)

(defenterprise member-table-ids
  "The ids, among `table-ids`, of the Member Tables, which classification skips. OSS has no groups: none."
  metabase-enterprise.conformance-sync.core
  [_table-ids]
  #{})

(defenterprise scan-sources
  "The Tables to scan for the FieldValues of the Canonical Tables among `tables`, by Canonical Table id, each a map of
  the `:table` and the `:fields` that show the FieldValues of the Fields in `table-id->fields`. A Table with no entry
  is scanned alone. OSS has no groups: every Table is scanned alone."
  metabase-enterprise.conformance-sync.core
  [_tables _table-id->fields]
  {})

(defenterprise shared-field-scope
  "What a mark of `field` as a Shared Field reaches: `:group`, `:tables`, `:field-ids` and `:canonical-field-id`, or
  nil when its Table is in no `SHARD` Conformance Group. OSS has no groups: nil."
  metabase-enterprise.conformance-sync.core
  [_field]
  nil)

(defenterprise set-field-shared!
  "Mark the Fields of `scope`, from [[shared-field-scope]], as one Shared Field, or as Per-Table Fields when `shared?`
  is false. OSS has no Shared Fields: it does nothing."
  metabase-enterprise.conformance-sync.core
  [_scope _shared?]
  nil)

(defenterprise share-presentation!
  "Give each target Field of `pairs`, `[target-field-id source-field-id]`, the values of `columns`, some of
  [[presentation-columns]], of its source Field. OSS has no Shared Fields: it does nothing."
  metabase-enterprise.conformance-sync.core
  [_pairs _columns]
  nil)
