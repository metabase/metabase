(ns metabase.sync.metadata-sync.merge
  "Merges a tables batch from the sender into the Tables and Fields of one Database of the receiver.

  A merge makes the Tables of the Database equal to the sender's, by key. A Table with an entry's key is written in
  place, active or not, so it keeps its id, and so do its Fields, matched by name path. A Table with no row is
  inserted. An active Table inside a range that the batch covers and that the batch has no entry for is retired, as
  sync retires a table that is gone, and so is a Field that its Table's entry does not have. After a Table is written,
  the receiver stores the entry's hash for it: an entry whose hash is the stored one, for an active Table, is not
  written again, so a second merge of the same batch writes nothing.

  Every write goes through the models' write functions. The caller runs the merge in a transaction."
  (:require
   [clojure.set :as set]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.accept :as accept]
   [metabase.sync.metadata-sync.blocks :as blocks]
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
   [:covers [:sequential ::blocks/range]]
   [:tables [:sequential [:merge ::tables/table [:map [:hash :string]]]]]])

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

(defn- changed-values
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

(defn- without-refused-changes
  "`changes` to the Table `existing` without the ones the Table model refuses outside of serialization, which would fail
  the whole answer: `data_authority` back to `unconfigured`, and `data_source` to or from `metabase-transform`. The
  sender never sends `metabase-transform`."
  [changes existing]
  (let [refused (cond-> #{}
                  (and (= :unconfigured (:data_authority changes))
                       (not= :unconfigured (some-> (:data_authority existing) keyword)))
                  (conj :data_authority)

                  (and (contains? changes :data_source)
                       (= :metabase-transform (some-> (:data_source existing) keyword)))
                  (conj :data_source))]
    (doseq [column refused]
      (log/warnf "Not merging %s of Table %d: the Table model refuses the change" (name column) (:id existing)))
    (apply dissoc changes refused)))

;;; ------------------------------------------------ Lookups ------------------------------------------------

(defn unique-key
  "The key of a Table as the unique index on Tables compares it: a nil schema is the empty schema."
  [{table-schema :schema table-name :name}]
  [(or table-schema "") table-name])

(defn- matching-table
  "The Table among `rows`, which have the same key, that an entry merges into: the active one, or else the newest."
  [rows]
  (or (m/find-first :active rows)
      (last (sort-by :id rows))))

(defn tables-by-key
  "The Table of the Database with `database-id` that each of `table-keys` merges into, by [[unique-key]], looked up
  [[pages/query-batch-size]] names at a time. Defective duplicates are left out. The name is compared again here: the
  app DB's collation can ignore case."
  [database-id table-keys]
  (let [wanted (into #{} (map (fn [[table-schema table-name]] (unique-key {:schema table-schema :name table-name})))
                     table-keys)]
    (->> (pages/in-batches #(sync.db/tables-named database-id %) (distinct (map second table-keys)))
         (remove :is_defective_duplicate)
         (filter (comp wanted unique-key))
         (group-by unique-key)
         (into {} (map (fn [[k rows]] [k (matching-table rows)]))))))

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

(defn- settings-values
  "The values of a settings row for `entry`, as the settings model says which columns a user set: for each column it
  names in `user_set`, the entry's value, which the settings row holds as a user's, and a true flag when the column
  has one in `column->flag`; for the other columns of `column->flag`, a false flag. An entry names an FK target only
  when a user cleared it (a target a user set is on its link), and an id in an entry would be one of the sender's, so
  the target is always none."
  [column->flag {:keys [user_set] :as entry}]
  (let [named (map keyword user_set)]
    (into (update-vals (set/map-invert column->flag) (constantly false))
          (mapcat (fn [column]
                    (cond-> [[column (when-not (= :fk_target_field_id column) (accept/row-value entry column))]]
                      (column->flag column) (conj [(column->flag column) true]))))
          named)))

(defn- insert-user-settings!
  "Insert a settings row, through the models, for each of the new `tables`, each `[table-id entry]`, and each of their
  Fields whose entry names a column that a user set on the sender, with the Fields' ids `field-ids` by `[table-id
  path]`. This Metabase's sync then leaves that column as it is, as the sender's does."
  [tables field-ids]
  (let [table-rows (for [[table-id entry] tables
                         :when            (seq (:user_set entry))]
                     (assoc (settings-values warehouse-schema.user-settings/table-set-flags entry) :table_id table-id))
        field-rows (for [[table-id entry] tables
                         field-entry      (:fields entry)
                         :when            (seq (:user_set field-entry))]
                     (assoc (settings-values warehouse-schema.user-settings/field-set-flags field-entry)
                            :field_id (field-ids [table-id (vec (:path field-entry))])))]
    (when (seq table-rows)
      (table-user-settings/create-table-user-settings! (vec table-rows)))
    (when (seq field-rows)
      (field-user-settings/create-field-user-settings! (vec field-rows)))))

(defn- insert-tables!
  "Insert the Tables of `entries` into the Database with `database-id`, with their Fields and settings rows, and return
  the new Tables' ids by key and the number of Fields inserted."
  [database-id entries]
  (if (empty? entries)
    {:ids {} :fields 0}
    (let [inserted  (table/create-tables! (mapv #(accept/table-row database-id %) entries))
          ;; `create-tables!` returns the Tables in the order of the rows
          by-id     (mapv (fn [{table-id :id} entry] [table-id entry]) inserted entries)
          field-ids (insert-field-levels! {} (for [[table-id entry] by-id
                                                   field-entry      (:fields entry)]
                                               [table-id (vec (:path field-entry)) field-entry]))]
      (insert-user-settings! by-id field-ids)
      {:ids    (into {} (map (fn [[table-id entry]] [(pages/table-key entry) table-id])) by-id)
       :fields (count field-ids)})))

;;; ------------------------------------------------ Updates ------------------------------------------------

(defn- field-paths
  "The name path of each of `fields`, the Fields of one Table, by Field id: the names of its parents, top-level first,
  then its own. A Field whose parent is not in `fields` has none."
  [fields]
  (let [by-id (m/index-by :id fields)]
    (letfn [(path [{:keys [parent_id] field-name :name} depth]
              (cond
                (nil? parent_id)                    [field-name]
                (>= depth tables/max-path-length) nil
                :else                               (some-> (by-id parent_id) (path (inc depth)) (conj field-name))))]
      (into {} (keep (fn [field] (some->> (path field 1) (vector (:id field))))) fields))))

(defn- pick-field
  "The Field among `candidates` whose id is not in `used`: an active one, or else the newest."
  [candidates used]
  (let [free (remove (comp used :id) candidates)]
    (or (m/find-first :active free)
        (last (sort-by :id free)))))

(defn- lower-path [path]
  (some->> path (mapv u/lower-case-en)))

(defn- match-fields
  "The Field of `existing` that each of `field-entries` merges into, or nil, in the same order. A Field matches by its
  exact name path first, then by its lower-cased path, as sync matches names. Each Field matches at most once."
  [field-entries existing]
  (let [paths      (field-paths existing)
        match-pass (fn [[matches used] index-fn key-fn]
                     (let [index (group-by (comp index-fn paths :id) existing)]
                       (reduce (fn [[matches used] i]
                                 (if-let [match (and (nil? (matches i))
                                                     (pick-field (index (key-fn (nth field-entries i))) used))]
                                   [(assoc matches i match) (conj used (:id match))]
                                   [matches used]))
                               [matches used]
                               (range (count field-entries)))))
        [matches _] (-> [(vec (repeat (count field-entries) nil)) #{}]
                        (match-pass identity (comp vec :path))
                        (match-pass lower-path (comp lower-path :path)))]
    matches))

(defn- field-plan
  "What a merge does with the Fields of the Table with `table-id` for its `field-entries`: the changes of the matched
  Fields, the new Fields as `[table-id path field-entry]`, the ids of the Fields that match by `[table-id path]`, and
  the ids of the active Fields to retire. `existing` are all of the Table's Fields."
  [table-id field-entries existing]
  (let [matches (match-fields field-entries existing)
        matched (into #{} (keep :id) matches)
        pairs   (map vector field-entries matches)]
    {:updates (vec (for [[field-entry current] pairs
                         :when current
                         :let  [changes (changed-values (assoc (field-values field-entry)
                                                               :name   (peek (vec (:path field-entry)))
                                                               :active true)
                                                        current)]
                         :when (seq changes)]
                     (assoc changes :id (:id current))))
     :inserts (vec (for [[field-entry current] pairs
                         :when (nil? current)]
                     [table-id (vec (:path field-entry)) field-entry]))
     :ids     (into {} (for [[field-entry current] pairs
                             :when current]
                         [[table-id (vec (:path field-entry))] (:id current)]))
     :retired (vec (for [field existing
                         :when (and (:active field) (not (matched (:id field))))]
                     {:id (:id field) :active false}))}))

(defn- update-tables!
  "Write each of `pairs`, `[entry table]`, an entry and the Table it merges into, and its Fields. Returns the counts of
  the Fields written."
  [pairs]
  (if (empty? pairs)
    {:fields_inserted 0 :fields_updated 0 :fields_retired 0}
    (let [table-ids (mapv (comp :id second) pairs)
          existing  (group-by :table_id (pages/in-batches sync.db/fields-of-tables table-ids))
          table-rows (for [[entry current] pairs
                           :let [changes (-> (table-values entry)
                                             (assoc :active true)
                                             (changed-values current)
                                             (without-refused-changes current))]
                           :when (seq changes)]
                       (assoc changes :id (:id current)))
          plans     (for [[entry {table-id :id}] pairs]
                      (field-plan table-id (:fields entry) (existing table-id [])))
          updates   (into [] (mapcat :updates) plans)
          retired   (into [] (mapcat :retired) plans)]
      (when (seq table-rows)
        (table/update-tables! (vec table-rows)))
      (when (seq (concat updates retired))
        (field/update-fields! (into updates retired) {:fields (into [] cat (vals existing))}))
      (let [inserted (insert-field-levels! (into {} (mapcat :ids) plans) (into [] (mapcat :inserts) plans))]
        {:fields_inserted (- (count inserted) (count (into {} (mapcat :ids) plans)))
         :fields_updated  (count updates)
         :fields_retired  (count retired)}))))

;;; ------------------------------------------------ Retire ------------------------------------------------

(defn- retire-tables!
  "Retire the active Tables of the Database with `database-id` inside the ranges `covers` whose keys are not
  `in-batch`, and return how many. A Table in a workspace's own schema is never retired: the sender never sends those
  schemas."
  [database-id covers in-batch]
  (let [retired (into []
                      (comp (filter #(blocks/covered? covers (pages/table-key %)))
                            (remove #(in-batch (unique-key %)))
                            (remove #(driver.u/workspace-isolated-schema? (:schema %)))
                            (map (fn [{table-id :id}] {:id table-id :active false})))
                      (sync.db/described-tables database-id))]
    (when (seq retired)
      (table/update-tables! retired))
    (count retired)))

;;; ------------------------------------------------ Hashes ------------------------------------------------

(defn store-hashes!
  "Store `hash-column` of each Table in `hashes`, `[table-id hash]` pairs, keeping the other hashes stored for it."
  [hash-column hashes]
  (doseq [batch (partition-all pages/query-batch-size hashes)]
    (let [table-ids (mapv first batch)
          stored    (m/index-by :table_id (sync.db/merged-hash-rows table-ids))]
      (when (seq stored)
        (sync.db/delete-merged-hash-rows! (vec (keys stored))))
      (sync.db/insert-merged-hash-rows!
       (mapv (fn [[table-id table-hash]]
               (assoc (merge {:table_id table-id :tables_hash nil :links_hash nil :stats_hash nil}
                             (stored table-id))
                      hash-column table-hash))
             batch)))))

;;; ------------------------------------------------ Merge ------------------------------------------------

(mu/defn merge-tables! :- ::counts
  "Merge the tables `batch` into the Database with `database-id`, and return counts of what it did. Each of `:tables`
  is a Table's entry with its `:hash`. `:covers` are the ranges of Table keys that the batch describes in full: an
  active Table inside them that the batch does not have is retired. The writes are in one transaction."
  [database-id :- ::lib.schema.id/database
   batch       :- ::batch]
  (let [entries (m/distinct-by unique-key (:tables batch))]
    (t2/with-transaction [_conn]
      (let [existing       (tables-by-key database-id (map pages/table-key entries))
            stored         (into {}
                                 (map (juxt :table_id :tables_hash))
                                 (pages/in-batches sync.db/merged-hash-rows (mapv :id (vals existing))))
            current        (comp existing unique-key)
            unchanged?     (fn [entry]
                             (let [table (current entry)]
                               (and (:active table) (= (:hash entry) (stored (:id table))))))
            [new old]      ((juxt remove filter) current entries)
            to-update      (into [] (comp (remove unchanged?) (map (juxt identity current))) old)
            {:keys [ids fields]} (insert-tables! database-id new)
            field-counts   (update-tables! to-update)
            written        (concat (for [entry new] [(ids (pages/table-key entry)) (:hash entry)])
                                   (for [[entry {table-id :id}] to-update] [table-id (:hash entry)]))]
        (store-hashes! :tables_hash written)
        (merge field-counts
               {:tables_inserted  (count new)
                :tables_updated   (count to-update)
                :tables_unchanged (- (count old) (count to-update))
                :tables_retired   (retire-tables! database-id (:covers batch) (into #{} (map unique-key) entries))}
               (update field-counts :fields_inserted + fields))))))
