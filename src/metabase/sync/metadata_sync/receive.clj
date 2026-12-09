(ns metabase.sync.metadata-sync.receive
  "The receiver's side of a copy: the request to send to the other Metabase, and how its answer is applied.

  A copy is a loop that something outside Metabase runs, since no Metabase calls another: build a request with
  [[request]], send it to the other Metabase's `POST /api/warehouse/metadata/changes`, and give the answer to
  [[apply-response!]], again while its result has `more`. The receiver's stored hashes of what it merged are the only
  state: each request is built from them, so a copy that was cut short goes on from what was applied, and an answer
  applied again writes nothing.

  A copy into a Database with no Tables fills it; a copy into one that has the sender's metadata from an earlier copy
  makes it equal to the sender's again. How an answer is merged is in [[metabase.sync.metadata-sync.merge]],
  [[metabase.sync.metadata-sync.merge-links]] and [[metabase.sync.metadata-sync.merge-stats]], and what the receiver
  takes of an answer in [[metabase.sync.metadata-sync.accept]]. No sync of the Database may run during a copy: the
  app that runs it sees to that, for example with `disable-auto-sync` on.

  Answers hold warehouse metadata, and field values are rows of the customer's tables, so nothing here logs them."
  (:require
   [clojure.string :as str]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.accept :as accept]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.metadata-sync.merge-links :as merge-links]
   [metabase.sync.metadata-sync.merge-stats :as merge-stats]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- receiving-database
  "The Database with `database-id`, when a copy may write it. Throws for no such Database, a stub Database, the audit
  Database, which describes this Metabase's own app DB, or a destination Database of database routing, which has no
  metadata of its own."
  [database-id]
  (let [database (sync.db/database database-id)]
    (cond
      (nil? database)
      (throw (ex-info (tru "There is no Database with id {0}." database-id)
                      {:status-code 404 :error-code "metadata-sync-no-database"}))

      (or (:is_stub database) (:is_audit database) (:router_database_id database))
      (throw (ex-info (tru "The Database {0} does not take metadata from another Metabase." (pr-str (:name database)))
                      {:status-code 400 :error-code "metadata-sync-database-not-loadable"}))

      :else
      database)))

;;; ------------------------------------------------ Request ------------------------------------------------

(defn- schema-filters
  "The schema filters of the Database with `database-id`, as a request sends them, or nil when it has none."
  [database-id]
  (let [[inclusion exclusion] (driver.s/db-details->schema-filter-patterns (driver.u/lib-database database-id))]
    (cond
      (not (str/blank? inclusion)) {:type "inclusion" :patterns inclusion}
      (not (str/blank? exclusion)) {:type "exclusion" :patterns exclusion})))

(defn- kind-blocks
  "The blocks of the merged `tables` that have a hash in `hash-column`, each weighing `weight` of the Table."
  [tables hash-column weight]
  (blocks/receiver-blocks
   (->> tables
        (keep (fn [table]
                (when-let [table-hash (get table hash-column)]
                  [(pages/table-key table) table-hash (weight table)])))
        (sort-by first blocks/key-compare)
        vec)))

(defn- moved?
  "Whether the stored token in `token-column` of the merged `table` is not the current one in `current`, by Table id."
  [current token-column {table-id :id :as table}]
  (let [stored-token (get table token-column)]
    (not (and stored-token (= stored-token (current table-id))))))

(defn- forget-changed!
  "`tables`, rows of [[sync.db/active-merged-tables]], each without the hashes of what changed since the last merge
  into it by a write that was not a merge's: an admin's edit, or the receiver's own sync, for example. When the app DB
  rows of the Table, its Fields or their settings changed, it loses every hash; when only its row count or field
  values changed, its stats hash. Those stored hashes are deleted too, so the sender sends the Table again, and the
  merges make it equal to the sender's."
  [tables]
  (let [hashed        (filterv (some-fn :tables_hash :links_hash :stats_hash) tables)
        table-ids     (mapv :id hashed)
        tables-moved? (partial moved? (hashes/change-tokens table-ids) :tables_token)
        stats-moved?  (partial moved? (hashes/stats-tokens table-ids) :stats_token)
        changed       (into #{} (comp (filter tables-moved?) (map :id)) hashed)
        stats-changed (into []
                            (comp (remove (comp changed :id)) (filter :stats_hash) (filter stats-moved?))
                            hashed)
        stats-ids     (into #{} (map :id) stats-changed)
        forgotten     (into changed stats-ids)]
    (doseq [batch (partition-all pages/query-batch-size forgotten)]
      (sync.db/delete-merged-hash-rows! (vec batch)))
    (doseq [batch (partition-all pages/query-batch-size stats-changed)]
      (sync.db/insert-merged-hash-rows!
       (mapv (fn [table]
               (-> (select-keys table [:tables_hash :links_hash :tables_token :stats_token])
                   (assoc :table_id (:id table) :stats_hash nil)))
             batch)))
    (for [{table-id :id :as table} tables]
      (cond
        (changed table-id)   (assoc table :tables_hash nil :links_hash nil :stats_hash nil)
        (stats-ids table-id) (assoc table :stats_hash nil)
        :else                table))))

(defn- known!
  "What the receiver has of the Database `database`: the blocks of each kind of its active Tables, from their stored
  merged hashes, and the hash of its database values. A Table weighs its described Fields in a tables block, and one
  in a links or stats block, as the sender counts them."
  [{database-id :id :as database}]
  (let [tables       (forget-changed! (sync.db/active-merged-tables database-id))
        field-counts (u/index-by :table_id :field_count (sync.db/described-field-counts database-id))]
    {:tables   (kind-blocks tables :tables_hash #(field-counts (:id %) 0))
     :links    (kind-blocks tables :links_hash (constantly 1))
     :stats    (kind-blocks tables :stats_hash (constantly 1))
     :database (wire/database-hash (wire/database-values database))}))

(mu/defn request :- ::wire/request
  "The request to send to the other Metabase for the metadata of the Database with `database-id`. It names the Database
  by name and engine, and by its id here, which the answer repeats, with its schema filters, and what the receiver has
  of it. First it deletes the stored hashes of what a write that was not a merge's changed since the last merge (see
  [[forget-changed!]])."
  [database-id :- ::lib.schema.id/database]
  (let [database (receiving-database database-id)]
    (u/remove-nils
     {:database             (:name database)
      :engine               (u/qualified-name (:engine database))
      :receiver_database_id database-id
      :format_versions      [wire/format-version]
      :schema_filters       (schema-filters database-id)
      :known                (known! database)})))

;;; ------------------------------------------------ Batches ------------------------------------------------

(def ^:private count-keys
  [:values_dropped :tables_skipped :left_out :database_updated
   :tables_inserted :tables_updated :tables_unchanged :tables_retired
   :fields_inserted :fields_updated :fields_retired
   :link_tables_updated :link_tables_cleared :fks_changed
   :stats_tables_updated :stats_tables_cleared :field_values_inserted :field_values_updated])

(mr/def ::counts
  "What an apply did. The keys are snake_case: the counts are part of an API response."
  (into [:map {:closed true}] (map (fn [k] [k :int])) count-keys))

(def ^:private no-counts
  (zipmap count-keys (repeat 0)))

(defn- apply-database!
  "Replace the database values of the Database `database` with the ones of `batch`, when they differ."
  [database batch]
  (let [changes (merge/changed-values (merge (zipmap wire/database-columns (repeat nil))
                                             (select-keys batch wire/database-columns))
                                      database)]
    (when (seq changes)
      (database/update-databases! [(assoc changes :id (:id database))]))
    {:database_updated (if (seq changes) 1 0)}))

(defn- apply-batch!
  "Apply one `batch` to the Database `database`, and return the counts."
  [database batch]
  (merge no-counts
         (case (:type batch)
           "database" (apply-database! database batch)
           "tables"   (merge/merge-tables! (:id database) batch)
           "links"    (merge-links/merge-links! (:id database) batch)
           "stats"    (merge-stats/merge-stats! (:id database) batch))))

(def ^:private progress-counts
  "The counts of what changes the receiver's stored hashes or database values, which the next request is built
  from."
  [:database_updated :tables_inserted :tables_updated :tables_retired
   :link_tables_updated :link_tables_cleared :stats_tables_updated :stats_tables_cleared])

;;; ------------------------------------------------ Response ------------------------------------------------

(defn- refused [message error-code]
  (ex-info message {:status-code 422 :error-code error-code}))

(defn- check-format-version [response]
  (let [version (:format_version response)]
    (when (not= wire/format-version version)
      (throw (refused (if (int? version)
                        (tru "The other Metabase sends format version {0}, and this Metabase reads version {1}."
                             (str version) (str wire/format-version))
                        (tru "The other Metabase sends no format version. This Metabase reads version {0}."
                             (str wire/format-version)))
                      "metadata-sync-format-version-differs")))))

(defn- check-shape [response]
  (when-not (mr/validate ::wire/envelope response)
    (throw (refused (tru "The answer of the other Metabase does not have the shape this version applies.")
                    "metadata-sync-malformed-response"))))

(defn- check-database [database response]
  (when-not (and (= (:id database) (:receiver_database_id response))
                 (= (:name database) (:database response))
                 (= (u/qualified-name (:engine database)) (:engine response)))
    (throw (refused (tru "The answer of the other Metabase is for another Database than {0}."
                         (pr-str (:name database)))
                    "metadata-sync-answer-of-another-database"))))

(defn- check-response
  "Throw unless `response` is an answer this version can apply to `database`: of its format version, with the envelope
  of an answer, and for this Database by id, name and engine. An entry it cannot read, and what it does not know or
  take, is left out, not refused (see [[accept/accepted-response]]). No error repeats a value of the answer other than
  its format version: the values are warehouse metadata."
  [database response]
  (check-format-version response)
  (check-shape response)
  (check-database database response))

(def ^:private logged-frames
  "How many stack frames of the deepest cause a failed apply logs."
  12)

(defn- failure-description
  "What can be logged of the failure `e`: the class of each of its causes, with the SQLState of a SQL one, and the
  first frames of the deepest cause's stack. A cause's message is left out: it can hold the answer's values."
  [^Throwable e]
  (let [causes (u/full-exception-chain e)
        cause  (fn [^Throwable t]
                 (cond-> (.getName (class t))
                   (instance? java.sql.SQLException t)
                   (str " (SQLState " (.getSQLState ^java.sql.SQLException t) ")")))]
    (str (str/join " caused by " (map cause causes))
         (apply str (for [frame (take logged-frames (.getStackTrace ^Throwable (last causes)))]
                      (str "\n  at " frame))))))

(defn- apply-batches!
  "Apply the `batches` of an answer to the Database `database` in one transaction, and return the summed counts. A
  write that fails rolls back the whole answer, and is refused with a code of its own and a message with none of the
  answer's values; the cause stays on the exception. The failure is logged as [[failure-description]] gives it. With
  `last?`, the Database counts as synced in the same transaction."
  [database batches last?]
  (try
    (t2/with-transaction [_conn]
      (u/prog1 (reduce (fn [counts batch] (merge-with + counts (apply-batch! database batch))) no-counts batches)
        (when last?
          (sync-util/set-initial-database-sync-complete! database))))
    (catch Exception e
      (log/errorf "An answer for Database %d could not be applied: %s" (:id database) (failure-description e))
      (throw (ex-info (tru "The answer of the other Metabase could not be applied, and nothing of it was written.")
                      {:status-code 422 :error-code "metadata-sync-apply-failed"}
                      e)))))

(mr/def ::result
  [:map {:closed true}
   [:more     :boolean]
   [:progress :boolean]
   [:counts   ::counts]])

(mu/defn apply-response! :- ::result
  "Apply the other Metabase's `response` to a [[request]] for the Database with `database-id`, and return whether
  there is more to ask for (`:more`), whether the answer changed what the next request is built from (`:progress`),
  and counts of what it did. A caller asks again while `:more`; when `:more` is true and `:progress` false, the next
  answer would be the same, and the caller stops with an error. An answer applied again writes nothing, so it has no
  `:progress`: after a lost response, the caller sends a new request.

  Before any write it refuses, with an `:error-code` in the ex-data, an answer of a format version it does not read,
  one without the envelope of an answer, and one that is for another Database. It leaves out what only a newer sender
  sends, what it does not take, and what it cannot read, and counts it:

  - a key that it does not know: not counted. A null is a key left out.
  - a value that it does not take, such as one longer than its column: `values_dropped`.
  - a Table, with its Fields, that it takes no row for or cannot read: `tables_skipped`.
  - a Field that it takes no row for, with its nested Fields; a batch of a type that it does not know or cannot read;
    a link of a kind that it does not know or cannot read; and a stats entry that it cannot read: `left_out`.

  A base type it does not know is the unknown type, as sync gives one. An answer is applied in one transaction, so one
  that fails while it is written writes nothing (`metadata-sync-apply-failed`), and can be sent again. Each Table a
  copy inserts counts as synced at once; once an answer has no more, the Database counts as synced too."
  [database-id :- ::lib.schema.id/database
   response    :- [:map {:description "the other Metabase's answer, decoded from JSON, which this checks"}]]
  (let [database (receiving-database database-id)]
    (check-response database response)
    (let [{accepted :response left-out :counts} (accept/accepted-response database-id response)
          more?  (true? (:more response))
          counts (merge-with + (apply-batches! database (:batches accepted) (not more?)) left-out)]
      {:more     more?
       :progress (boolean (some pos? (map counts progress-counts)))
       :counts   counts})))
