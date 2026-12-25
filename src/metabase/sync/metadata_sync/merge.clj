(ns metabase.sync.metadata-sync.merge
  "Merges a tables batch from the sender into the Tables and Fields of one Database of the receiver.

  A merge makes the Tables of the Database equal to the sender's, by key. A Table with an entry's key is written in
  place, active or not, so it keeps its id, and so do its Fields, matched by name path. An entry whose key no Table of
  the receiver has is inserted as a new Table. An active Table inside a range that the batch covers and that the batch
  has no entry for is retired, as sync retires a table that is gone, and so is a Field that its Table's entry does not
  have. After a Table is written, the receiver stores the entry's hash for it: an entry whose hash is the stored one,
  for an active Table, is not written again, so a second merge of the same batch writes nothing, if nothing else wrote
  to the Database in between.

  Every write goes through the models' write functions, in one transaction."
  (:require
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.accept :as accept]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.humanization :as humanization]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [metabase.warehouse-schema.user-settings :as warehouse-schema.user-settings]
   [toucan2.core :as t2])
  (:import
   (java.time.temporal Temporal)))

(set! *warn-on-reflection* true)

(mr/def ::batch
  [:map
   [:covers  [:sequential ::blocks/range]]
   [:tables  [:sequential [:merge ::tables/table [:map
                                                  [:hash :string]
                                                  [:field_count {:optional true} nat-int?]]]]]
   [:skipped {:optional true} [:set [:tuple [:maybe :string] :string]]]])

(mr/def ::counts
  [:map {:closed true}
   [:tables_inserted  :int]
   [:tables_updated   :int]
   [:tables_unchanged :int]
   [:tables_retired   :int]
   [:fields_inserted  :int]
   [:fields_updated   :int]
   [:fields_retired   :int]])

;;; ------------------------------------------------ Values ------------------------------------------------

(defn- table-defaults
  "The values a Table named `table-name` gets for a column that its entry has no value for: nil for any column not
  here, as the model gives a new Table."
  [table-name]
  {:display_name            (humanization/name->human-readable-name table-name)
   :show_in_getting_started false
   :field_order             :database
   :data_layer              :internal
   :data_authority          :unconfigured})

(defn- field-defaults
  "The values a Field named `field-name` with `base-type` gets for a column that its entry has no value for: nil for
  any column not here. Without a coercion, `effective_type` is the base type, as sync writes it."
  [field-name base-type]
  {:display_name               (humanization/name->human-readable-name field-name)
   :effective_type             base-type
   :visibility_type            :normal
   :preview_display            true
   :json_unfolding             false
   :custom_position            0
   :position                   0
   :database_position          0
   :fingerprint_version        0
   :database_is_auto_increment false
   :database_required          false})

(defn- merged-values
  "The value of each of `columns` that a merge of `entry` writes: the entry's value, or the column's default in
  `defaults` when the entry has none."
  [columns entry defaults]
  (into {}
        (map (fn [column]
               (let [value (accept/row-value entry column)]
                 [column (if (some? value) value (get defaults column))])))
        columns))

(defn- comparable
  "`value` in a form that compares equal to the same value read back from the app DB."
  [value]
  (cond
    (map? value)               (into {} (map (fn [[k v]] [(u/qualified-name k) (comparable v)])) value)
    (sequential? value)        (mapv comparable value)
    (keyword? value)           (u/qualified-name value)
    (instance? Temporal value) (t/instant value)
    :else                      value))

(defn changed-values
  "The entries of `values` that differ from the row `current`."
  [values current]
  (into {}
        (remove (fn [[column value]] (= (comparable value) (comparable (get current column)))))
        values))

(def ^:private table-value-columns
  (remove #{:schema :name} tables/table-columns))

(defn- table-values
  "The Table columns that a merge of `entry` writes, besides its key."
  [entry]
  (merged-values table-value-columns entry (table-defaults (:name entry))))

(defn- field-values
  "The Field columns that a merge of `field-entry` writes, besides its Table, parent and name."
  [field-entry]
  (merged-values tables/field-columns
                 field-entry
                 (field-defaults (peek (:path field-entry)) (accept/row-value field-entry :base_type))))

(defn- refused-columns
  "The columns of `values`, a Table entry or changes to the Table `existing`, that the Table model refuses outside of
  serialization, which would fail the whole answer: `data_authority` back to `unconfigured`, and `data_source` to or
  from `metabase-transform`. The sender never sends `metabase-transform`. An entry names a data source that a user
  cleared only in its `user_set`."
  [values existing]
  (cond-> #{}
    (and (= :unconfigured (some-> (:data_authority values) keyword))
         (not= :unconfigured (some-> (:data_authority existing) keyword)))
    (conj :data_authority)

    (and (or (contains? values :data_source)
             (some #{"data_source"} (:user_set values)))
         (= :metabase-transform (some-> (:data_source existing) keyword)))
    (conj :data_source)))

(defn- without-refused
  "The Table `entry` without the [[refused-columns]] for the Table `existing`, in its values and in its `user_set`, so
  that neither the Table's row nor its settings row is written with them."
  [entry existing]
  (let [refused (refused-columns entry existing)]
    (doseq [column refused]
      (log/warnf "Not merging %s of Table %d: the Table model refuses the change" (name column) (:id existing)))
    (cond-> (apply dissoc entry refused)
      (and (seq refused) (contains? entry :user_set))
      (update :user_set (fn [user-set] (vec (remove (into #{} (map name) refused) user-set)))))))

;;; ------------------------------------------------ Lookups ------------------------------------------------

(defn unique-key
  "The key of a Table as the unique index on Tables compares it: a nil schema is the empty schema."
  [{table-schema :schema table-name :name}]
  [(or table-schema "") table-name])

(defn- untouched-keys
  "The [[unique-key]]s of the Tables that a merge of `batch` neither retires nor clears: the ones it has an entry for,
  and the ones the receiver left out of it, in `:skipped`."
  [{:keys [tables skipped]}]
  (into #{}
        (map unique-key)
        (concat tables (for [[table-schema table-name] skipped] {:schema table-schema :name table-name}))))

(defn tables-by-key
  "The Table of the Database with `database-id` that each of `table-keys` merges into, by [[unique-key]]. Defective
  duplicates are left out, so the unique index on Tables allows one Table per key. The name is compared again here: the app DB's collation can ignore case."
  [database-id table-keys]
  (let [wanted (into #{} (map (fn [[table-schema table-name]] (unique-key {:schema table-schema :name table-name})))
                     table-keys)]
    (->> (sync.db/tables-named database-id (distinct (map second table-keys)))
         (filter (comp wanted unique-key))
         (u/index-by unique-key))))

;;; ------------------------------------------------ Inserts ------------------------------------------------

(defn- insert-field-levels!
  "Insert the Field rows of `new-fields`, each `[table-id path field-entry]`, through the model, one level of nesting
  at a time, so that a parent has its id before its children are inserted. `ids` holds the ids of the Fields that
  already exist, by `[table-id path]`. Returns `ids` with the ids of the inserted Fields added."
  [ids new-fields]
  (let [levels (->> new-fields
                    (group-by (comp count second))
                    (sort-by key)
                    (map val))]
    (reduce (fn [ids level]
              (let [inserted (field/create-fields!
                              (for [[table-id path field-entry] level]
                                (accept/field-row table-id (ids [table-id (pop path)]) field-entry)))]
                ;; `create-fields!` returns the Fields in the order of the rows
                (into ids (map (fn [[table-id path] {field-id :id}] [[table-id path] field-id]) level inserted))))
            ids
            levels)))

(def ^:private table-settings-spec
  {:columns    (map keyword tables/table-user-set-columns)
   :flags      warehouse-schema.user-settings/table-set-flags
   :user-set   warehouse-schema.user-settings/user-set-table-columns
   :owner      :table_id})

(def ^:private field-settings-spec
  {:columns    (map keyword tables/field-user-set-columns)
   :flags      warehouse-schema.user-settings/field-set-flags
   :user-set   warehouse-schema.user-settings/user-set-field-columns
   :owner      :field_id})

(defn- followed-settings
  "The values of the settings row of a Table or a Field, by the settings `spec`, that mark as set what the sender's
  `entry` marks in `user_set`: for each column that an entry can name, the entry's value when it names the column, or
  else none, and its flag. `stored` is the receiver's settings row, or nil.

  An entry names an FK target only when a user cleared it: a target that a user set is on its link, and the merge of
  links marks it. So the target here is always none, and a stored target that the entry does not name is left as it
  is."
  [{:keys [columns flags]} entry stored]
  (let [named   (into #{} (map keyword) (:user_set entry))
        managed (cond->> columns
                  (and (not (named :fk_target_field_id)) (some? (:fk_target_field_id stored)))
                  (remove #{:fk_target_field_id}))]
    (into {}
          (mapcat (fn [column]
                    (let [set? (contains? named column)]
                      (cond-> [[column (when (and set? (not= :fk_target_field_id column))
                                         (accept/row-value entry column))]]
                        (flags column) (conj [(flags column) set?])))))
          managed)))

(defn- settings-writes
  "The settings rows to create and the changes to make to stored ones, `{:create rows :update rows}`, so that the
  settings of each of `items` follow the sender, by the settings `spec`. Each item is `[owner-id entry stored]`: the id
  of a Table or a Field, its entry, and its stored settings row or nil."
  [{:keys [owner] :as spec} items]
  (reduce (fn [writes [owner-id entry stored]]
            (let [followed (followed-settings spec entry stored)]
              (cond
                stored
                (if-let [changes (not-empty (changed-values followed stored))]
                  (update writes :update conj (assoc changes :id (:id stored)))
                  writes)

                (seq (:user_set entry))
                (update writes :create conj (assoc (u/remove-nils followed) owner owner-id))

                :else
                writes)))
          {:create [] :update []}
          items))

(defn- write-settings!
  "Write the settings rows of `table-items` and `field-items`, by [[settings-writes]], through the settings models.
  A stored row that is left with no column a user set is deleted by the model."
  [table-items field-items]
  (let [tables (settings-writes table-settings-spec table-items)
        fields (settings-writes field-settings-spec field-items)]
    (when (seq (:create tables)) (table-user-settings/create-table-user-settings! (:create tables)))
    (when (seq (:update tables)) (table-user-settings/update-table-user-settings! (:update tables)))
    (when (seq (:create fields)) (field-user-settings/create-field-user-settings! (:create fields)))
    (when (seq (:update fields)) (field-user-settings/update-field-user-settings! (:update fields)))))

(defn- new-field-items
  "The settings items, `[field-id field-entry nil]`, of the new Fields `new-fields`, each `[table-id path
  field-entry]`, with their ids `field-ids` by `[table-id path]`."
  [new-fields field-ids]
  (for [[table-id path field-entry] new-fields]
    [(field-ids [table-id path]) field-entry nil]))

(defn- insert-tables!
  "Insert the Tables of `entries` into the Database with `database-id`, with their Fields and settings rows, and return
  the new Tables' ids by key and the number of Fields inserted."
  [database-id entries]
  (if (empty? entries)
    {:ids {} :fields 0}
    (let [inserted   (table/create-tables! (mapv #(accept/table-row database-id %) entries))
          ;; `create-tables!` returns the Tables in the order of the rows
          by-id      (mapv (fn [{table-id :id} entry] [table-id entry]) inserted entries)
          new-fields (for [[table-id entry] by-id
                           field-entry      (:fields entry)]
                       [table-id (vec (:path field-entry)) field-entry])
          field-ids  (insert-field-levels! {} new-fields)]
      (write-settings! (for [[table-id entry] by-id] [table-id entry nil])
                       (new-field-items new-fields field-ids))
      {:ids    (into {} (map (fn [[table-id entry]] [(pages/table-key entry) table-id])) by-id)
       :fields (count field-ids)})))

;;; ------------------------------------------------ Updates ------------------------------------------------

(defn- preferred-field
  "The Field among `fields`, which have one path, that an entry merges into: the active one, or else the newest."
  [fields]
  (or (m/find-first :active fields)
      (last (sort-by :id fields))))

(defn- lower-path [path]
  (some->> path (mapv u/lower-case-en)))

(defn- match-fields
  "The Field of `existing` that each of `field-entries` merges into, or nil, in the same order. A Field matches by its
  exact name path first, then by its lower-cased path, as sync matches names. A nested Field matches only under the
  Field that its parent's entry merges into: the Table can also have a retired parent whose name differs by case. Each
  Field matches at most once."
  [field-entries existing]
  (let [paths      (tables/field-paths existing)
        index-of   (into {} (map-indexed (fn [i {:keys [path]}] [(vec path) i])) field-entries)
        ;; the parent of an entry is matched before it
        order      (sort-by #(count (:path (nth field-entries %))) (range (count field-entries)))
        parent-id  (fn [matches i]
                     (some-> (not-empty (pop (vec (:path (nth field-entries i))))) index-of matches :id))
        match-pass (fn [[matches used] index-fn key-fn]
                     (let [index (group-by (comp index-fn paths :id) existing)]
                       (reduce (fn [[matches used] i]
                                 (if-let [match (and (nil? (matches i))
                                                     (->> (index (key-fn (nth field-entries i)))
                                                          (remove (comp used :id))
                                                          (filter #(= (:parent_id %) (parent-id matches i)))
                                                          preferred-field))]
                                   [(assoc matches i match) (conj used (:id match))]
                                   [matches used]))
                               [matches used]
                               order)))
        [matches _] (-> [(vec (repeat (count field-entries) nil)) #{}]
                        (match-pass identity (comp vec :path))
                        (match-pass lower-path (comp lower-path :path)))]
    matches))

(defn published-rule
  "What a merge writes of the `entry` of a Table, or of one of its Fields, when the Table is published on the receiver:
  the receiver's own settings decide the columns that a user can set. `receiver-set` are the columns that the receiver's
  settings row marks as set. Returns `:entry`, the entry to write, in which a column that only the sender marks as set
  has no value, so that it gets its default, and `:keep`, the columns not to write. The merge writes no settings row for
  such a Table. A sensitive `:visibility_type` is written whatever the receiver's settings say: a column that either
  side hid as sensitive is not shown.

  On a Table that is not published, the sender wins: the entry is written as it is, and its settings rows follow the
  sender's. A Field that the receiver hid as sensitive is the one exception, which the Table merge applies before it
  calls this function (see [[keeping-sensitive]])."
  [published? entry receiver-set]
  (if published?
    (let [sender-set (into #{} (map keyword) (:user_set entry))
          always     (if (= "sensitive" (:visibility_type entry)) #{:visibility_type} #{})]
      {:entry (-> (apply dissoc entry (remove (into always receiver-set) sender-set))
                  (dissoc :user_set))
       :keep  (into #{} (remove always) receiver-set)})
    {:entry entry :keep #{}}))

(defn- keeping-sensitive
  "`field-entry` as the merge writes it over the Field `field`, whose settings row is `settings`, when the receiver hid
  it as sensitive, in the settings row or, for a Field hidden before settings rows, in the Field: sensitive, marked as
  set, and without the sender's analysis of its column. A copy never shows the values of a column that an admin of the
  receiver hid as sensitive, on any Table."
  [field-entry field settings]
  (if (some #(= :sensitive (some-> (:visibility_type %) keyword)) [settings field])
    (-> field-entry
        (assoc :visibility_type "sensitive")
        (update :user_set #(vec (distinct (conj (vec %) "visibility_type"))))
        tables/without-analysis-of-sensitive)
    field-entry))

(defn- written-changes
  "The changes of `values` to the row `current`, without the columns `keep`."
  [values keep current]
  (changed-values (apply dissoc values keep) current))

(defn- table-plan
  "What a merge does with the Table `current`, which `entry` merges into, and its Fields `existing`: the Table's
  changes, the changes of its matched Fields, its new Fields as `[table-id path field-entry]`, the ids of the matched
  Fields by `[table-id path]`, the Fields to retire, and the settings items of the Table and of its matched Fields.
  `settings` is the Table's settings row and `field-settings` the Fields', by Field id."
  [entry current existing settings field-settings]
  (let [entry      (without-refused entry current)
        table-id   (:id current)
        published? (true? (:is_published settings))
        rule       (fn [e stored user-set] (published-rule published? e (user-set stored)))
        {table-entry :entry
         table-keep  :keep} (rule entry settings warehouse-schema.user-settings/user-set-table-columns)
        table-changes (-> (table-values table-entry)
                          ;; the unique index takes a nil schema as the empty one, so either can match the other
                          (assoc :active true :schema (:schema entry) :initial_sync_status "complete")
                          (written-changes table-keep current)
                          (as-> changes (apply dissoc changes (refused-columns changes current))))
        matches    (match-fields (:fields entry) existing)
        matched    (into #{} (keep :id) matches)
        pairs      (map (fn [field-entry field]
                          [(cond-> field-entry field (keeping-sensitive field (field-settings (:id field)))) field])
                        (:fields entry) matches)
        field-rule (fn [field-entry field]
                     (rule field-entry
                           (field-settings (:id field))
                           warehouse-schema.user-settings/user-set-field-columns))
        ;; a new field order makes the Table model set the position of every Field of the Table, so each matched
        ;; Field is written with the sender's position, also one whose stored position is the sender's already
        reordered?  (contains? table-changes :field_order)
        updates    (vec (for [[field-entry current] pairs
                              :when current
                              :let  [{e :entry k :keep} (field-rule field-entry current)
                                     values  (assoc (field-values e)
                                                    :name   (peek (vec (:path field-entry)))
                                                    :active true)
                                     changes (cond-> (written-changes values k current)
                                               (and reordered? (not (k :position)))
                                               (assoc :position (:position values)))]
                              :when (seq changes)]
                          (assoc changes :id (:id current))))
        ;; a JSON Field that starts to unfold makes the Field model set every Field nested in it active, so a nested
        ;; Field that the entry does not have is retired again
        names-by-id (into {} (map (juxt :id :name)) existing)
        unfolded   (into #{}
                         (keep (fn [{:keys [id json_unfolding]}] (when (true? json_unfolding) (names-by-id id))))
                         updates)]
    {:published?     published?
     :table-update   (when (seq table-changes) (assoc table-changes :id table-id))
     :table-item     [table-id entry settings]
     :updates        updates
     :inserts        (vec (for [[field-entry current] pairs
                                :when (nil? current)]
                            [table-id (vec (:path field-entry)) (:entry (field-rule field-entry nil))]))
     :ids            (into {} (for [[field-entry current] pairs
                                    :when current]
                                [[table-id (vec (:path field-entry))] (:id current)]))
     :field-items    (vec (for [[field-entry current] pairs
                                :when current]
                            [(:id current) field-entry (field-settings (:id current))]))
     :retired        (vec (for [field existing
                                :when (and (not (matched (:id field)))
                                           (or (:active field)
                                               (unfolded (first (:nfc_path field)))))]
                            {:id (:id field) :active false}))}))

(defn- update-tables!
  "Write each of `pairs`, `[entry table]`, an entry and the Table it merges into, its Fields, and, on a Table that is
  not published, its settings rows. Returns the counts of the Fields written."
  [pairs]
  (if (empty? pairs)
    {:fields_inserted 0 :fields_updated 0 :fields_retired 0}
    (let [table-ids      (mapv (comp :id second) pairs)
          existing       (group-by :table_id (field/with-fingerprint-origins (sync.db/fields-of-tables table-ids)))
          all-fields     (into [] cat (vals existing))
          settings       (u/index-by :table_id (sync.db/table-user-settings-for-tables table-ids))
          field-settings (u/index-by :field_id (sync.db/field-user-settings-for-fields
                                                (mapv :id all-fields)))
          plans          (for [[entry {table-id :id :as current}] pairs]
                           (table-plan entry current (existing table-id []) (settings table-id) field-settings))
          followed       (remove :published? plans)
          table-rows     (into [] (keep :table-update) plans)
          updates        (into [] (mapcat :updates) plans)
          retired        (into [] (mapcat :retired) plans)
          matched-ids    (into {} (mapcat :ids) plans)]
      (when (seq table-rows)
        (table/update-tables! table-rows))
      (when (seq (concat updates retired))
        (field/update-fields! (into updates retired) {:fields all-fields}))
      (let [field-ids (insert-field-levels! matched-ids (into [] (mapcat :inserts) plans))]
        (write-settings! (map :table-item followed)
                         (concat (mapcat :field-items followed)
                                 (new-field-items (mapcat :inserts followed) field-ids)))
        {:fields_inserted (- (count field-ids) (count matched-ids))
         :fields_updated  (count updates)
         :fields_retired  (count retired)}))))

;;; ------------------------------------------------ Retire ------------------------------------------------

(defn- retire-tables!
  "Retire the active Tables of the Database with `database-id` inside the ranges `covers` whose keys are not
  `in-batch`, and return how many. A Table that is not [[tables/sendable?]] is never retired: no sender sends it.
  The stored hashes of a retired Table are deleted: they would be out of date if the sender has the Table again."
  [database-id covers in-batch]
  (let [retired (into []
                      (comp (filter #(blocks/covered? covers (pages/table-key %)))
                            (remove #(in-batch (unique-key %)))
                            (filter tables/sendable?)
                            (map (fn [{table-id :id}] {:id table-id :active false})))
                      (sync.db/described-tables database-id))]
    (when (seq retired)
      (table/update-tables! retired)
      (sync.db/delete-merged-hash-rows! (mapv :id retired)))
    (count retired)))

;;; ------------------------------------------------ Hashes ------------------------------------------------

(defn tokens-before
  "The change token and stats token of each Table with `table-ids`, by Table id: what [[store-hashes!]] needs, read
  before a merge writes."
  [table-ids]
  (into {}
        (mapcat (fn [batch]
                  (let [batch        (vec batch)
                        tokens       (hashes/change-tokens batch)
                        stats-tokens (hashes/stats-tokens batch)]
                    (for [table-id batch]
                      [table-id {:tables_token (tokens table-id) :stats_token (stats-tokens table-id)}]))))
        (partition-all pages/query-batch-size table-ids)))

(defn store-hashes!
  "Store `hash-column` of each Table in `hashes`, `[table-id hash]` pairs, or `[table-id hash columns]` with other
  columns to store, such as `:field_count`, keeping the other hashes stored for it, with the Table's change token and
  stats token after the merge's writes. `before` are the tokens from [[tokens-before]],
  read before those writes. A stored token that is not the one in `before` is kept: a write that was not a merge's
  moved it after the request was made, and the next request must still see that write (see
  [[metabase.sync.metadata-sync.receive]])."
  [hash-column hashes before]
  (doseq [batch (partition-all pages/query-batch-size hashes)]
    (let [table-ids (mapv first batch)
          stored    (u/index-by :table_id (sync.db/merged-hash-rows table-ids))
          after     (tokens-before table-ids)
          token     (fn [table-id column]
                      (let [kept (get-in stored [table-id column])]
                        (if (and kept (not= kept (get-in before [table-id column])))
                          kept
                          (get-in after [table-id column]))))]
      (when (seq stored)
        (sync.db/delete-merged-hash-rows! (vec (keys stored))))
      (sync.db/insert-merged-hash-rows!
       (mapv (fn [[table-id table-hash columns]]
               (assoc (merge {:table_id table-id :tables_hash nil :links_hash nil :stats_hash nil :field_count nil}
                             (stored table-id)
                             columns)
                      hash-column   table-hash
                      :tables_token (token table-id :tables_token)
                      :stats_token  (token table-id :stats_token)))
             batch)))))

(mu/defn update-tables-keeping-tokens!
  "Write `changes`, rows of Tables with an `:id`, as part of a copy. A Table whose stored token was current before the
  write gets the token after it, so that the next request does not take the write for an edit (see
  [[metabase.sync.metadata-sync.receive]])."
  [changes :- [:sequential [:map [:id ::lib.schema.id/table]]]]
  (t2/with-transaction [_conn]
    (let [table-ids (mapv :id changes)
          before    (hashes/change-tokens table-ids)
          current   (filterv #(= (:tables_token %) (before (:table_id %)))
                             (sync.db/merged-hash-rows table-ids))]
      (table/update-tables! changes)
      (let [after (hashes/change-tokens (mapv :table_id current))]
        (doseq [batch (partition-all pages/query-batch-size current)]
          (sync.db/delete-merged-hash-rows! (mapv :table_id batch))
          (sync.db/insert-merged-hash-rows! (mapv #(assoc % :tables_token (after (:table_id %))) batch)))))))

(defn merged-tables
  "The active Tables of the Database with `database-id`, with their stored hashes, by [[unique-key]]."
  [database-id]
  (u/index-by unique-key (sync.db/active-merged-tables database-id)))

(defn tables-to-apply
  "The entries of a links or stats `batch` to apply, as `[entry table]`. `merged` are the receiver's Tables, from
  [[merged-tables]], and `hash-column` is `:links_hash` or `:stats_hash`. A merged Table is one with a stored tables
  hash: the others are not the sender's, and are left alone. The pairs are:

  - each entry whose Table was merged, and whose hash differs from the one stored in `hash-column`, or no hash is
    stored;
  - `none`, an entry with no content, with each merged Table inside the batch's `:covers` that the batch has no entry
    for, that the receiver did not leave out of it (see [[untouched-keys]]), and that has a stored hash in
    `hash-column`."
  [hash-column merged {:keys [covers tables] :as batch} none]
  (let [merged?  (fn [table] (some? (:tables_hash table)))
        in-batch (untouched-keys batch)]
    (into (vec (for [entry (m/distinct-by unique-key tables)
                     :let  [table (merged (unique-key entry))]
                     :when (and (merged? table) (not= (:hash entry) (get table hash-column)))]
                 [entry table]))
          (for [[k table] merged
                :when     (and (merged? table)
                               (some? (get table hash-column))
                               (not (in-batch k))
                               (blocks/covered? covers (pages/table-key table)))]
            [(assoc none :hash nil) table]))))

(defn field-index
  "The Fields of `fields` by Table id, each as a function of a name to its Field. A name that has no exact match
  matches case-insensitively, as sync does."
  [fields]
  (update-vals (group-by :table_id fields)
               (fn [table-fields]
                 (let [exact (u/index-by :name table-fields)
                       lower (u/index-by (comp u/lower-case-en :name) table-fields)]
                   (fn [field-name]
                     (or (exact field-name) (lower (u/lower-case-en field-name))))))))

(defn resolve-field
  "The receiver's Field for the one-name `path` in the Table with `table-id`, in the [[field-index]] `index`, or nil."
  [index table-id [field-name & more]]
  (when (and table-id (nil? more))
    (when-let [lookup (index table-id)]
      (lookup field-name))))

(defn published-table-ids
  "The ids of the Tables with `table-ids` that are published on the receiver."
  [table-ids]
  (into #{}
        (comp (filter (comp true? :is_published)) (map :table_id))
        (sync.db/table-user-settings-for-tables (vec table-ids))))

;;; ------------------------------------------------ Merge ------------------------------------------------

(mu/defn merge-tables! :- ::counts
  "Merge the tables `batch` into the Database with `database-id`, and return counts of what it did. Each of `:tables`
  is a Table's entry with its `:hash`; an entry that is not [[tables/sendable?]] is left out, since no sender sends
  one. `:covers` are the ranges of Table keys that the batch describes in full: an active Table inside them that the
  batch does not have, and that the receiver did not leave out of it, is retired. The writes are in one transaction."
  [database-id :- ::lib.schema.id/database
   batch       :- ::batch]
  (let [entries (into [] (comp (filter tables/sendable?) (m/distinct-by unique-key)) (:tables batch))]
    (t2/with-transaction [_conn]
      (let [existing       (tables-by-key database-id (map pages/table-key entries))
            before         (tokens-before (mapv :id (vals existing)))
            stored         (into {}
                                 (map (juxt :table_id :tables_hash))
                                 (sync.db/merged-hash-rows (mapv :id (vals existing))))
            current        (comp existing unique-key)
            unchanged?     (fn [entry]
                             (let [table (current entry)]
                               (and (:active table)
                                    (= (:schema entry) (:schema table))
                                    (= (:hash entry) (stored (:id table))))))
            [added matched]      ((juxt remove filter) current entries)
            to-update      (into [] (comp (remove unchanged?) (map (juxt identity current))) matched)
            {:keys [ids fields]} (insert-tables! database-id added)
            field-counts   (update-tables! to-update)
            ;; the receiver weighs a merged Table by the sender's count of its Fields, as the sender does, also when it
            ;; left some of them out
            field-count    (fn [entry] {:field_count (or (:field_count entry) (count (:fields entry)))})
            written        (concat (for [entry added]
                                     [(ids (pages/table-key entry)) (:hash entry) (field-count entry)])
                                   (for [[entry {table-id :id}] to-update]
                                     [table-id (:hash entry) (field-count entry)]))]
        (store-hashes! :tables_hash written before)
        (merge field-counts
               {:tables_inserted  (count added)
                :tables_updated   (count to-update)
                :tables_unchanged (- (count matched) (count to-update))
                :tables_retired   (retire-tables! database-id
                                                  (:covers batch)
                                                  (untouched-keys (assoc batch :tables entries)))}
               (update field-counts :fields_inserted + fields))))))
