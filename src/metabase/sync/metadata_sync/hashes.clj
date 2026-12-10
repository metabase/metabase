(ns metabase.sync.metadata-sync.hashes
  "The hashes of the Tables that this instance sends as a sender, stored with the change tokens they were computed
  from, so that a request does not read every Field and every FieldValues row. A receiver uses the same change tokens
  to tell that a Table changed since a merge wrote it."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(def ^:private stored-hash-max-age
  "How long a stored hash is reused while its token does not move. Some raw SQL writes do not move `updated_at`, so a
  hash is computed again after this time anyway, plus the spread of [[max-age-of]]."
  (t/hours 24))

(defn max-age-of
  "How long the stored hash of the Table with `table-id` is reused: [[stored-hash-max-age]], plus up to a day more,
  fixed by the id. The hashes of one request are stored together, so without the spread they would all expire
  together, and one request would compute every Table again."
  [table-id]
  (t/plus stored-hash-max-age (t/minutes (mod table-id (* 24 60)))))

(defn- token-rows
  "One row per Table with `table-ids` of the values that `queries` return for it, merged by Table id, read
  [[pages/query-batch-size]] Tables at a time."
  [table-ids queries]
  ;; each query is a plain one: a join of grouped subqueries, which would read all in one query, makes H2 run the
  ;; subquery once per Table, seconds for 1,000 Tables
  (for [batch (partition-all pages/query-batch-size table-ids)
        :let  [by-table (apply merge-with merge (for [query queries]
                                                  (u/index-by :table_id (query (vec batch)))))]
        row   (vals by-table)]
    row))

(defn- token
  "The token of the token `row`: the values of its `parts`, in order, after [[blocks/hash-version]]."
  [row parts]
  (str/join "|" (cons blocks/hash-version (map #(str (get row %)) parts))))

(def ^:private tables-token-parts
  "The columns of the token rows that make a tables token, in order."
  [:table_updated_at :fields_updated_sum :field_count
   :table_settings_updated_at :field_settings_updated_sum :field_settings_count])

(mu/defn change-tokens :- [:map-of ::lib.schema.id/table :string]
  "A change token for each Table with `table-ids`. It moves with the hash version, and with each write that moves an
  `updated_at` of the Table, its Fields or their settings rows, or the count of the Fields or the settings rows.
  [[stored-hash-max-age]] limits how long another change goes unseen. Compare tokens for equality only: a token that
  moves backward is a change too."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (into {}
        (map (fn [row] [(:table_id row) (token row tables-token-parts)]))
        (token-rows table-ids [sync.db/table-token-times
                               sync.db/field-token-groups
                               sync.db/field-settings-token-groups])))

(def ^:private stats-token-parts
  "The columns of the stats token rows that make a stats token, in order."
  [:row_count :field_values_updated_sum :field_values_count])

(defn- stats-token-rows
  "The stats token row of each Table with `table-ids`, by Table id."
  [table-ids]
  (u/index-by :table_id (token-rows table-ids [sync.db/table-row-counts sync.db/full-field-values-token-groups])))

(mu/defn stats-tokens :- [:map-of ::lib.schema.id/table :string]
  "A stats token for each Table with `table-ids`. It moves with the hash version, the Table's row count, and each
  write that moves an `updated_at` or the count of the sent `:full` FieldValues rows. [[stored-hash-max-age]] limits
  how long another change goes unseen. Compare tokens for equality only."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (update-vals (stats-token-rows table-ids) #(token % stats-token-parts)))

(def max-batch-field-values
  "The most `:full` FieldValues rows that the stats of one batch of Tables are built from. A row holds up to about
  100,000 characters, so a batch holds up to about 20 MB of values. A Table with more rows is a batch by itself."
  200)

(defn- stats-batches
  "`tables` cut into batches of at most [[pages/query-batch-size]] Tables and [[max-batch-field-values]] `:full`
  FieldValues rows, as `values-count` gives them for a Table id."
  [tables values-count]
  (let [close (fn [{:keys [batches current]}] (cond-> batches (seq current) (conj current)))]
    (close
     (reduce (fn [{:keys [batches current rows] :as acc} {table-id :id :as table}]
               (let [table-rows (values-count table-id)]
                 (if (and (seq current)
                          (or (>= (count current) pages/query-batch-size)
                              (> (+ rows table-rows) max-batch-field-values)))
                   {:batches (close acc) :current [table] :rows table-rows}
                   {:batches batches :current (conj current table) :rows (+ rows table-rows)})))
             {:batches [] :current [] :rows 0}
             tables))))

(mr/def ::table-hash
  [:map {:closed true}
   [:hash        :string]
   [:field-count :int]])

(defn- table-hash [entry]
  {:hash (tables/entry-hash entry) :field-count (count (:fields entry))})

(defn- replace-stored-rows!
  "Store the hash `rows` in place of the stored rows of their Tables, in one transaction. `with-row` are the ids of the
  Tables that have a stored row: only those are deleted."
  [rows with-row]
  ;; a delete of a row that is not there locks a gap in the index on MySQL, and two requests that store the same new
  ;; Tables then block each other
  (t2/with-transaction [_conn]
    (when-let [table-ids (seq (filter with-row (map :table_id rows)))]
      (sync.db/delete-hash-cache-rows! (vec table-ids)))
    (sync.db/insert-hash-cache-rows! rows)))

(defn- store-hashes!
  "Store `hashes`, by Table id, with the `tokens` they were computed from, in place of the stored `rows` of their
  Tables, by Table id. The new row has no stats: a stats hash lives no longer than the row it is stored on, and has no
  other age limit. The stored hashes are a cache, so a write that fails, for example in a race with another request
  for the same Tables, is only logged."
  [hashes tokens rows]
  (let [now      (t/offset-date-time)
        with-row (set (keys rows))]
    (try
      (doseq [batch (partition-all pages/query-batch-size hashes)]
        (replace-stored-rows! (mapv (fn [[table-id {entry-hash :hash :keys [field-count]}]]
                                      {:table_id     table-id
                                       :tables_hash  entry-hash
                                       :field_count  field-count
                                       :tables_token (tokens table-id)
                                       :computed_at  now})
                                    batch)
                              with-row))
      (catch Exception e
        (log/warn e "Could not store the metadata sync hashes of some Tables; they will be computed again")))))

(defn- stored-rows
  "The stored hash rows of the Tables with `table-ids`, by Table id."
  [table-ids]
  (u/index-by :table_id (sync.db/hash-cache-rows table-ids)))

(defn- good-hashes
  "The hashes of the stored `rows` that are still good: computed from the token in `tokens`, by Table id, and younger
  than their [[max-age-of]]. By Table id."
  [rows tokens]
  (let [now (t/offset-date-time)]
    (into {}
          (keep (fn [{table-id :table_id stored-token :tables_token computed-at :computed_at
                      entry-hash :tables_hash field-count :field_count}]
                  (when (and (= stored-token (tokens table-id))
                             (t/after? (t/offset-date-time computed-at) (t/minus now (max-age-of table-id))))
                    [table-id {:hash entry-hash :field-count field-count}])))
          (vals rows))))

(mu/defn table-hashes! :- [:map-of ::lib.schema.id/table ::table-hash]
  "The hash and the number of Fields of the entry of each of `tables`, which are rows from [[tables/selection]], by
  Table id. A stored hash is reused when its token is unchanged and it is younger than its [[max-age-of]], with no
  Field read. The others are computed from their entries and stored. The entries are built [[pages/query-batch-size]]
  Tables at a time and not kept, so a cold cache of a large Database does not hold every entry at once: a caller
  builds the ones it sends again."
  [tables :- [:sequential ::sync.db/described-table]]
  (let [table-ids (mapv :id tables)
        tokens    (change-tokens table-ids)
        rows      (stored-rows table-ids)
        stored    (good-hashes rows tokens)
        stale     (filterv (comp not stored :id) tables)
        computed  (into {}
                        (mapcat (fn [batch]
                                  ;; by key: a Table deleted since it was selected has no entry
                                  (let [entry-of (u/index-by pages/table-key (tables/entries (vec batch)))]
                                    (for [table batch
                                          :let  [entry (entry-of (pages/table-key table))]
                                          :when entry]
                                      [(:id table) (table-hash entry)]))))
                        (partition-all pages/query-batch-size stale))]
    (when (seq computed)
      (store-hashes! computed tokens rows))
    (merge stored computed)))

;;; ------------------------------------------------ Stats ------------------------------------------------

(mr/def ::stats-hash
  [:map {:closed true}
   [:hash :string]
   [:size :int]])

(defn- store-stats!
  "Store the `computed` stats hashes, by Table id, with the `tokens` they were computed from, on the stored hash
  `rows` of their Tables. A Table with no stored row gets none: its tables hash could not be stored, and its stats are
  computed again next time. Failures are only logged, as for the tables hashes."
  [computed tokens rows]
  (try
    (doseq [batch (partition-all pages/query-batch-size (filter (comp rows key) computed))]
      (replace-stored-rows! (mapv (fn [[table-id {stats-hash :hash :keys [size]}]]
                                    (assoc (rows table-id)
                                           :stats_hash  stats-hash
                                           :stats_token (tokens table-id)
                                           :stats_size  size))
                                  batch)
                            (set (keys rows))))
    (catch Exception e
      (log/warn e "Could not store the metadata sync stats hashes of some Tables; they will be computed again"))))

(mu/defn table-stats-hashes! :- [:map-of ::lib.schema.id/table ::stats-hash]
  "The stats hash and the size of the stats entry of each of `tables`, which are rows from [[tables/selection]], by
  Table id. A Table with no stats has the hash of an entry with none. Each Table's stats hash is stored on its row of
  the hash cache, so call [[table-hashes!]] first. The entries are built a batch at a time (see [[stats-batches]]) and
  not kept: a caller builds the ones it sends again."
  [tables :- [:sequential ::sync.db/described-table]]
  (let [table-ids  (mapv :id tables)
        token-rows (stats-token-rows table-ids)
        tokens     (update-vals token-rows #(token % stats-token-parts))
        rows       (stored-rows table-ids)
        good?     (fn [{table-id :id}]
                    (let [{stored-token :stats_token} (rows table-id)]
                      (and stored-token (= stored-token (tokens table-id)))))
        stored    (into {}
                        (keep (fn [{table-id :id :as table}]
                                (let [{stats-hash :stats_hash stats-size :stats_size} (rows table-id)]
                                  (when (and (good? table) stats-hash)
                                    [table-id {:hash stats-hash :size (or stats-size 0)}]))))
                        tables)
        computed  (into {}
                        (mapcat (fn [batch]
                                  (let [entries (stats/table-stats (vec batch))]
                                    (map (fn [{table-id :id}]
                                           [table-id (when-let [entry (entries table-id)]
                                                       {:hash (stats/stats-hash entry)
                                                        :size (stats/stats-size entry)})])
                                         batch))))
                        (stats-batches (filterv (complement good?) tables)
                                       #(get-in token-rows [% :field_values_count] 0)))]
    (when (seq computed)
      (store-stats! computed tokens rows))
    (merge stored (into {} (filter val) computed))))
