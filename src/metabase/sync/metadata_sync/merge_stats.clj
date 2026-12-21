(ns metabase.sync.metadata-sync.merge-stats
  "Merges a stats batch from the sender into the Tables of one Database of the receiver that a merge of tables wrote:
  their row counts and the `:full` FieldValues of their Fields. A Table that a merge of tables did not write is left
  alone.

  Field values are rows of the customer's tables, so nothing here logs them."
  (:require
   [medley.core :as m]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.warehouse-schema.models.table :as table]
   [toucan2.core :as t2]))

(mr/def ::batch
  [:map
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential [:map
                          [:schema {:optional true} [:maybe :string]]
                          [:name   :string]
                          [:hash   :string]]]]])

(mr/def ::counts
  [:map {:closed true}
   [:stats_tables_updated  :int]
   [:stats_tables_cleared  :int]
   [:field_values_inserted :int]
   [:field_values_updated  :int]])

(defn- field-values-write
  "The write of the sent `values` for `field`, whose `:full` FieldValues row is `current` or nil: `{:create row}`,
  `{:update row}`, or nil when the row already holds them or the Field cannot have field values."
  [field current {:keys [values] more? :has_more_values}]
  (let [values          (vec values)
        has-more-values (true? more?)]
    (cond
      (not (field-values/field-should-have-field-values? field))
      nil

      (nil? current)
      {:create {:field_id (:id field) :type :full :values values :has_more_values has-more-values}}

      (and (= values (:values current)) (= has-more-values (true? (:has_more_values current))))
      nil

      :else
      {:update (cond-> {:id (:id current) :values values :has_more_values has-more-values}
                 (seq (:human_readable_values current))
                 (assoc :human_readable_values (field-values/fixup-human-readable-values current values)))})))

(defn- table-writes
  "The writes of the stats `entry` for `table`: its row count, and the FieldValues writes of its sent Fields, the first
  values of each Field only."
  [entry {table-id :id :as table} index current]
  (let [writes (->> (:field_values entry)
                    (keep (fn [sent]
                            (if-let [field (merge/resolve-field index table-id (:field sent))]
                              [field sent]
                              (log/warnf (str "Skipped the field values of a Field of Table %d: "
                                              "the receiver does not have it")
                                         table-id))))
                    (m/distinct-by (comp :id first))
                    (map (fn [[field sent]] (field-values-write field (current (:id field)) sent))))]
    {:row-counts   (when (not= (:estimated_row_count entry) (:estimated_row_count table))
                     [{:id table-id :estimated_row_count (:estimated_row_count entry)}])
     :creates      (keep :create writes)
     :updates      (keep :update writes)}))

(mu/defn merge-stats! :- ::counts
  "Merge the stats `batch` into the Database with `database-id`, and return counts of what it did. Each of `:tables` is
  a Table's stats entry with its `:hash`. A Table gets the entry's row count, and each Field of the entry that can have
  field values a `:full` FieldValues row with the entry's values, created or changed through the model. The FieldValues
  of other Fields are left alone: the receiver reads them from the warehouse when it needs them. A Table inside
  `:covers` that the batch has no entry for has no stats on the sender now: its row count and its stats hash are
  cleared, and its field values kept. The writes are in one transaction."
  [database-id :- ::lib.schema.id/database
   batch       :- ::batch]
  (t2/with-transaction [_conn]
    (let [merged      (merge/merged-tables database-id)
          applied     (merge/tables-to-apply :stats_hash merged batch {})
          applied-ids (mapv (comp :id second) applied)
          before      (merge/tokens-before applied-ids)
          ;; most Tables of a first copy can have no field values, and need no Field read
          with-values (into [] (keep (fn [[entry table]] (when (seq (:field_values entry)) (:id table)))) applied)
          fields      (sync.db/top-level-fields-of-tables with-values)
          index       (merge/field-index fields)
          current     (field-values/batched-get-latest-full-field-values (mapv :id fields))
          {:keys [row-counts creates updates]}
          (transduce (map (fn [[entry table]] (table-writes entry table index current)))
                     (completing (partial merge-with into))
                     {:row-counts [] :creates [] :updates []}
                     applied)]
      (when (seq row-counts)
        (table/update-tables! row-counts))
      (when (seq creates)
        (field-values/create-field-values! creates))
      (when (seq updates)
        (field-values/update-unscanned-field-values! updates))
      (merge/store-hashes! :stats_hash (for [[entry {table-id :id}] applied] [table-id (:hash entry)]) before)
      {:stats_tables_updated  (count (filter (comp :hash first) applied))
       :stats_tables_cleared  (count (remove (comp :hash first) applied))
       :field_values_inserted (count creates)
       :field_values_updated  (count updates)})))
