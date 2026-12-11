(ns metabase.warehouses-rest.catalog
  "Lossless, unfolded Database catalog presentation (`GET /api/database/:id/catalog`).

  Exports every synced Table, TableConstraint, and Field attribute stored in the Metabase application database
  (including nested Fields with `parent_id` and `nfc_path`, Stage 1A DDL/view/layout metadata, and Stage 1B
  fingerprints, low-cardinality cached FieldValues, precomputed optimizer column stats, native enums, 30-day catalog
  usage and lineage, and governance policies) without folding shard or schema families."
  (:require
   [medley.core :as m]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(def max-inline-field-values
  "Maximum number of cached `FieldValues` entries returned inline on a catalog Field."
  200)

(defn prune-orphaned-nested-fields
  "Remove any nested Field whose `parent_id` chain is not completely present in `fields` (for example after sensitive
  or column-sandbox filtering removed an ancestor Field)."
  [fields]
  (let [by-id (m/index-by :id fields)
        ancestors-visible? (fn [field]
                             (loop [pid      (:parent_id field)
                                    visited  #{(:id field)}]
                               (cond
                                 (nil? pid)             true
                                 (contains? visited pid) false
                                 :else                  (when-let [parent (get by-id pid)]
                                                          (recur (:parent_id parent) (conj visited pid))))))]
    (filterv ancestors-visible? fields)))

(defn- present-constraint
  [{:keys [name constraint_type columns target_schema target_table target_columns check_clause is_enforced is_rely]}]
  {:name            name
   :constraint_type constraint_type
   :columns         (vec (or columns []))
   :target_schema   target_schema
   :target_table    target_table
   :target_columns  (when (some? target_columns) (vec target_columns))
   :check_clause    check_clause
   :is_enforced     is_enforced
   :is_rely         is_rely})

(defn- present-nfc-path
  [nfc-path]
  (when (seq nfc-path)
    (mapv #(if (keyword? %) (u/qualified-name %) (str %)) nfc-path)))

(defn- present-capabilities
  [capabilities]
  (when (map? capabilities)
    (into {}
          (map (fn [[k {:keys [status source_view reason]}]]
                 [(u/qualified-name k)
                  {:status      (or status "unavailable")
                   :source_view source_view
                   :reason      reason}]))
          capabilities)))

(defn- present-field
  [id->target values-by-field-id field-internals-by-id field]
  (let [field-id      (:id field)
        cached-values (get values-by-field-id field-id)
        inline-values (when (and (sequential? cached-values)
                                 (<= (count cached-values) max-inline-field-values))
                        (vec cached-values))
        f-internals   (get field-internals-by-id field-id)]
    {:id                         field-id
     :parent_id                  (:parent_id field)
     :name                       (:name field)
     :display_name               (:display_name field)
     :nfc_path                   (present-nfc-path (:nfc_path field))
     :description                (:description field)
     :database_type              (:database_type field)
     :base_type                  (u/qualified-name (:base_type field))
     :effective_type             (some-> (:effective_type field) u/qualified-name)
     :coercion_strategy          (some-> (:coercion_strategy field) u/qualified-name)
     :semantic_type              (some-> (:semantic_type field) u/qualified-name)
     :position                   (:position field)
     :database_position          (:database_position field)
     :database_is_pk             (boolean (:database_is_pk field))
     :database_is_nullable       (:database_is_nullable field)
     :database_required          (:database_required field)
     :database_indexed           (:database_indexed field)
     :database_partitioned       (:database_partitioned field)
     :database_is_auto_increment (:database_is_auto_increment field)
     :database_is_generated      (:database_is_generated field)
     :database_default           (:database_default field)
     :visibility_type            (some-> (:visibility_type field) u/qualified-name)
     :preview_display            (:preview_display field)
     :fk_target_field_id         (:fk_target_field_id field)
     :fk_target                  (when-let [target-id (:fk_target_field_id field)]
                                   (get id->target target-id))
     :last_analyzed              (:last_analyzed field)
     :fingerprint                (:fingerprint field)
     :has_field_values           (some-> (:has_field_values field) u/qualified-name)
     :values                     inline-values
     :column_stats               (:column_stats f-internals)
     :governance                 (:governance_metadata f-internals)}))

(defn- present-table
  [id->target constraints-by-table-id values-by-field-id table-internals-by-id field-internals-by-id table]
  (let [table-id    (:id table)
        t-internals (get table-internals-by-id table-id)]
    {:id                      table-id
     :schema                  (:schema table)
     :name                    (:name table)
     :display_name            (:display_name table)
     :description             (:description table)
     :entity_type             (some-> (:entity_type table) u/qualified-name)
     :table_type              (:table_type table)
     :view_definition         (:view_definition table)
     :estimated_row_count     (:estimated_row_count table)
     :estimated_bytes         (:estimated_bytes table)
     :table_last_altered_at   (:table_last_altered_at table)
     :database_require_filter (:database_require_filter table)
     :partition_by            (:partition_by table)
     :clustering_columns      (when (some? (:clustering_columns table)) (vec (:clustering_columns table)))
     :view_count              (:view_count table)
     :data_layer              (some-> (:data_layer table) u/qualified-name)
     :data_authority          (some-> (:data_authority table) u/qualified-name)
     :data_source             (some-> (:data_source table) u/qualified-name)
     :transform_target        (:transform_target table)
     :is_writable             (:is_writable table)
     :table_stats             (:table_stats t-internals)
     :usage                   (:usage_metadata t-internals)
     :lineage                 (:lineage_metadata t-internals)
     :governance              (:governance_metadata t-internals)
     :constraints             (mapv present-constraint (get constraints-by-table-id table-id []))
     :fields                  (mapv #(present-field id->target values-by-field-id field-internals-by-id %)
                                    (:fields table))}))

(defn catalog
  "Build the lossless catalog response map for `db` from readable `tables` (each carrying visible `:fields`),
  `constraints` rows, `field-values-rows`, and optional Stage 1B `internals`."
  ([db tables constraints field-values-rows]
   (catalog db tables constraints field-values-rows nil))
  ([db tables constraints field-values-rows {:keys [database-internals table-internals-rows field-internals-rows]}]
   (let [sorted-tables           (sort-by (fn [{:keys [schema name id]}]
                                            [(u/lower-case-en (or schema ""))
                                             (u/lower-case-en (or name ""))
                                             id])
                                          (map #(update % :fields prune-orphaned-nested-fields) tables))
         id->target              (into {}
                                       (for [table sorted-tables
                                             field (:fields table)]
                                         [(:id field) {:table_id (:id table)
                                                       :schema   (:schema table)
                                                       :table    (:name table)
                                                       :column   (:name field)}]))
         constraints-by-table-id (group-by :table_id constraints)
         values-by-field-id      (into {}
                                       (keep (fn [{:keys [field_id values]}]
                                               (when (sequential? values)
                                                 [field_id values])))
                                       field-values-rows)
         table-internals-by-id   (m/index-by :table_id table-internals-rows)
         field-internals-by-id   (m/index-by :field_id field-internals-rows)
         presented-tables        (mapv #(present-table id->target
                                                       constraints-by-table-id
                                                       values-by-field-id
                                                       table-internals-by-id
                                                       field-internals-by-id
                                                       %)
                                       sorted-tables)
         has-fingerprints?       (boolean (some #(some? (:fingerprint %))
                                                (mapcat :fields presented-tables)))]
     {:id                     (:id db)
      :name                   (:name db)
      :engine                 (u/qualified-name (:engine db))
      :timezone               (:timezone db)
      :initial_sync_status    (some-> (:initial_sync_status db) u/qualified-name)
      :has_fingerprints       has-fingerprints?
      :internals_collected_at (:collected_at database-internals)
      :capabilities           (present-capabilities (:capabilities database-internals))
      :tables                 presented-tables})))
