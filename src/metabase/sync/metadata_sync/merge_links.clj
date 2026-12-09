(ns metabase.sync.metadata-sync.merge-links
  "Merges a links batch from the sender into the Tables of one Database of the receiver that a merge of tables wrote.

  A link names the Table and the Field it points at, and the receiver finds its own rows for them. The FK targets of a
  Table are replaced as a set: a Field that no link of its Table names has no FK target. A Table that a merge of
  tables did not write is left alone."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.user-settings :as warehouse-schema.user-settings]
   [toucan2.core :as t2]))

(mr/def ::batch
  [:map
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential [:map
                          [:schema {:optional true} [:maybe :string]]
                          [:name   :string]
                          [:hash   :string]
                          [:links  [:sequential :map]]]]]])

(mr/def ::counts
  [:map {:closed true}
   [:link_tables_updated :int]
   [:link_tables_cleared :int]
   [:fks_changed         :int]])

(defn- target-key [{{table-schema :schema table-name :table} :target}]
  (merge/unique-key {:schema table-schema :name table-name}))

(defn- fk-links [entry]
  (filter #(= "fk" (:kind %)) (:links entry)))

(defn- retired-targets
  "The keys of the receiver's retired Tables that the FK links of the `applied` entries point at."
  [database-id merged applied]
  (let [missing (into #{} (comp (mapcat (comp fk-links first)) (map target-key) (remove merged)) applied)]
    (into #{} (keys (merge/tables-by-key database-id missing)))))

(defn- wanted-targets
  "The FK target that each Field of the Table with `table-id` gets from the FK `links` of its entry, `{field-id
  {:target id :user-set? bool}}`. A link whose Field or target the receiver does not have is left out and counted
  in the log."
  [table-id links index merged]
  (let [resolved (for [{:keys [field target] user-set :user_set :as link} links]
                   [(merge/resolve-field index table-id field)
                    (merge/resolve-field index (:id (merged (target-key link))) (:field target))
                    (true? user-set)])
        skipped  (count (remove (fn [[from to]] (and from to)) resolved))]
    (when (pos? skipped)
      (log/warnf "Skipped %d FK links of Table %d: the receiver does not have the Field or its target"
                 skipped table-id))
    (into {}
          (keep (fn [[from to user-set?]]
                  (when (and from to)
                    [(:id from) {:target (:id to) :user-set? user-set?}])))
          resolved)))

(defn- field-plan
  "What the merge does with the FK target of `field` for its `wanted` target, `{:target :user-set?}` or nil: the
  update of the Field, and, on a Table that is not published, the settings change, as
  `{:update row :settings [field-id followed stored]}`. `settings` is the Field's settings row, or nil.

  On a published Table the published rule of [[merge/published-rule]] applies to the FK target as a column. On
  another Table the sender wins, and the settings row marks the FK target as set when the sender's link does. A
  target that the sender's user cleared is marked, with no target, by the merge of tables: it stays so, also when a
  newer sender sends a link for it that no user set."
  [field wanted settings published?]
  (let [receiver-set (warehouse-schema.user-settings/user-set-field-columns settings)
        cleared?     (and (not published?)
                          (not (:user-set? wanted))
                          (contains? receiver-set :fk_target_field_id)
                          (nil? (:fk_target_field_id settings)))
        {entry :entry kept :keep} (merge/published-rule published?
                                                        {:fk_target_field_id (:target wanted)
                                                         :user_set           (when (:user-set? wanted)
                                                                               ["fk_target_field_id"])}
                                                        (cond-> receiver-set
                                                          cleared? (conj :fk_target_field_id)))
        kept         (cond-> kept cleared? (conj :fk_target_field_id))
        target       (when-not (kept :fk_target_field_id) (:fk_target_field_id entry))
        followed     (cond
                       published?          nil
                       (:user-set? wanted) {:fk_target_field_id (:target wanted) :fk_target_field_id_set true}
                       (and (receiver-set :fk_target_field_id) (some? (:fk_target_field_id settings)))
                       {:fk_target_field_id nil :fk_target_field_id_set false})]
    {:update   (when (and (not (kept :fk_target_field_id)) (not= target (:fk_target_field_id field)))
                 {:id (:id field) :fk_target_field_id target})
     :settings (when followed [(:id field) followed settings])}))

(defn- write-settings!
  "Write each of the settings `items`, `[field-id followed stored]`: a new row, or the changes to the stored one."
  [items]
  (let [creates (for [[field-id followed stored] items
                      :when (and (nil? stored) (:fk_target_field_id_set followed))]
                  (assoc followed :field_id field-id))
        updates (for [[_ followed stored] items
                      :when stored
                      :let  [changes (merge/changed-values followed stored)]
                      :when (seq changes)]
                  (assoc changes :id (:id stored)))]
    (when (seq creates) (field-user-settings/create-field-user-settings! (vec creates)))
    (when (seq updates) (field-user-settings/update-field-user-settings! (vec updates)))))

(mu/defn merge-links! :- ::counts
  "Merge the links `batch` into the Database with `database-id`, and return counts of what it did. Each of `:tables`
  is a Table's links with their `:hash`. A Table inside `:covers` that the batch has no entry for has no links: what
  an earlier merge gave it is cleared, and so is its links hash. A link whose Field or target the receiver does not
  have is skipped and logged. The hash is stored anyway, unless a skipped target is a retired Table of the
  receiver: then no links hash is stored, so the next request asks for the links again, and the link is set once the
  Table is active again. The writes are in one transaction."
  [database-id :- ::lib.schema.id/database
   batch       :- ::batch]
  (t2/with-transaction [_conn]
    (let [merged      (merge/merged-tables database-id)
          applied     (merge/tables-to-apply :links_hash merged batch {:links []})
          applied-ids (mapv (comp :id second) applied)
          target-ids  (into [] (comp (mapcat (comp :links first)) (keep (comp :id merged target-key))) applied)
          fields      (pages/in-batches sync.db/top-level-fields-of-tables (vec (distinct (concat applied-ids
                                                                                                  target-ids))))
          index       (merge/field-index fields)
          by-table    (group-by :table_id fields)
          settings    (u/index-by :field_id (pages/in-batches sync.db/field-user-settings-of-fields
                                                              (into [] (comp (mapcat by-table) (map :id))
                                                                    applied-ids)))
          published   (merge/published-table-ids applied-ids)
          plans       (for [[entry {table-id :id}] applied
                            :let  [wanted (wanted-targets table-id (fk-links entry) index merged)]
                            field (by-table table-id)]
                        (field-plan field (wanted (:id field)) (settings (:id field)) (published table-id)))
          updates     (into [] (keep :update) plans)]
      (when (seq updates)
        (field/update-fields! updates))
      (write-settings! (keep :settings plans))
      (let [retired (retired-targets database-id merged applied)
            stored  (for [[entry table] applied
                          :let [waits? (some (comp retired target-key) (fk-links entry))]]
                      [entry table (when-not waits? (:hash entry))])]
        (merge/store-hashes! :links_hash (for [[_entry {table-id :id} links-hash] stored] [table-id links-hash]))
        ;; an entry held back for a retired target and applied again stores what was stored, so it is no progress
        {:link_tables_updated (count (filter (fn [[entry table links-hash]]
                                               (and (:hash entry) (not= links-hash (:links_hash table))))
                                             stored))
         :link_tables_cleared (count (remove (comp :hash first) applied))
         :fks_changed         (count updates)}))))
