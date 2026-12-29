(ns metabase.search.ingestion
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.set :as set]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.collections.curation :as collections.curation]
   [metabase.lib-be.core :as lib-be]
   [metabase.queue-listener.core :as queue-listener]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion.query :as search.ingestion.query]
   [metabase.search.spec :as search.spec]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf]
   [metabase.util.queue :as queue]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize])
  (:import
   (java.util.concurrent DelayQueue)))

(set! *warn-on-reflection* true)

;; A rebuild's failure policy, which holds for its whole dynamic extent like `*force-sync*` below: it is read inside
;; the lazy reducible [[searchable-documents]] returns, in attribute evaluation, and in the index's batch writes.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *fail-on-error*
  "How population treats failures.
  False is for ordinary updates, which log and skip what fails.
  True is for a rebuild, which must not activate an index that is missing documents or attribute values.
  A required attribute that fails drops its document instead of leaving the column nil. A failed batch write aborts,
  except that documents the app DB rejects are left out. The rebuild aborts at the end if more documents failed to build
  or were rejected than [[rebuild-failures-allowed]].
  The value `:except-writes` is for filling a table that is already active, where an abort would only leave it partly
  filled. It skips a failed batch write, as an ordinary update does, and keeps what it built when more documents failed
  than [[rebuild-failures-allowed]], logging an error. The other rules are those of true."
  false)

;; Currently we use a single queue, even if multiple engines are enabled, but may want to revisit this.
(defonce ^:private ^DelayQueue queue (queue/delay-queue))

(defonce ^:private pending-updates (atom 0))

;; Perhaps this config move up somewhere more visible? Conversely, we may want to specialize it per engine.

(def ^:private message-delay-ms
  "The time a message waits before coming off the queue.
  Updates made in a transaction are queued when it commits, see [[ingest-maybe-async!]].
  The delay is a head start for a write in a transaction `mdb/do-after-commit` cannot see, such as a raw JDBC one.
  Such a write is still missed if its transaction stays open longer than the delay."
  100)

(def ^:private listener-name
  "The name of the listener that consumes the queue"
  "search-index-update")

(defn- searchable-text [m]
  ;; For now, we never index the native query content
  (let [search-terms (:search-terms (search.spec/search-model-spec (:model m)))
        getter       (if (map? search-terms)
                       (fn [[k tx]]
                         (let [tx (if (true? tx) identity tx)]
                           (some-> (get m k) tx)))
                       m)
        xf           (comp (keep getter)
                           (map str/trim)
                           (remove str/blank?))]
    (->> (into [] xf search-terms)
         (str/join " "))))

(defn- embeddable-text
  "Generate labeled text for semantic search embeddings.
  Format:
    [model]
    field1: value1
    field2: value2

  Note: Unlike searchable-text, transformation functions in search-terms
  (e.g., explode-camel-case) are NOT applied. Transformations like camel-case
  explosion are specific to full-text search optimization.

  Fields listed in the spec's `:embedding-exclude` set are kept out of the
  embedding text entirely (but remain in `searchable-text`)."
  [m]
  (let [spec         (search.spec/search-model-spec (:model m))
        search-terms (:search-terms spec)
        excluded     (:embedding-exclude spec #{})
        field-keys   (->> (cond-> search-terms (map? search-terms) keys)
                          (remove excluded))
        header       (str "[" (:model m) "]")
        fields        (keep (fn [k]
                              (let [v (get m k)]
                                (when (not (str/blank? (str v)))
                                  (str (name k) ": " (str/trim (str v))))))
                            field-keys)]
    (str header "\n" (str/join "\n" fields))))

(defn- display-data [m]
  (perf/select-keys m [:name :display_name :description :collection_name]))

(defn rethrow-interruption!
  "Throw the InterruptedException in `error`'s cause chain, if there is one, with the thread's interrupt flag restored."
  [error]
  (when-let [interruption (some #(when (instance? InterruptedException %) %) (u/full-exception-chain error))]
    (.interrupt (Thread/currentThread))
    (throw interruption)))

(defn- check-attribute-error! [error omit-on-error?]
  (rethrow-interruption! error)
  (when (and *fail-on-error* (not omit-on-error?))
    (throw error)))

(defn- execute-function-attr
  "Compute an attribute. During rebuilds, errors propagate unless the spec allows omission."
  [attr-key {f :fn, :keys [fields omit-on-error?]} record]
  (try
    (f (if fields (select-keys record fields) record))
    (catch Exception e
      (check-attribute-error! e omit-on-error?)
      (log/warn "Function execution failed for attribute" attr-key ":" (ex-message e))
      nil)))

(defn- execute-all-function-attrs
  "Execute all single-record function attributes for a given spec and return computed values.
  Each function's result is written under the attr key (snake_case) — the attr's index column."
  [spec record]
  (reduce-kv
   (fn [acc attr-key attr-def]
     (if (and (search.spec/function-attr? attr-def) (not (search.spec/batch-function-attr? attr-def)))
       (assoc acc
              (keyword (u/->snake_case_en (name attr-key)))
              (execute-function-attr attr-key attr-def record))
       acc))
   {}
   (:attrs spec)))

(defn- execute-batch-function-attr
  "Compute a batch attribute in record order. During rebuilds, errors propagate unless the spec allows omission."
  [attr-key {f :batch-fn, :keys [fields omit-on-error?]} records]
  (try
    (vec (f (if fields
              (mapv #(select-keys % fields) records)
              (vec records))))
    (catch Exception e
      (check-attribute-error! e omit-on-error?)
      (log/warn "Batch function execution failed for attribute" attr-key ":" (ex-message e))
      (vec (repeat (count records) nil)))))

(defn- execute-batch-function-attrs
  "One map per record of `records`, in order, of the values of the batch function attributes of its model's spec, each
  function called once for the records of its model."
  [records]
  (let [records (vec records)]
    (reduce-kv
     (fn [acc model indexes]
       (reduce-kv
        (fn [acc attr-key attr-def]
          (if (search.spec/batch-function-attr? attr-def)
            (let [column (keyword (u/->snake_case_en (name attr-key)))
                  values (execute-batch-function-attr attr-key attr-def (mapv records indexes))]
              (reduce (fn [acc [index value]] (assoc-in acc [index column] value))
                      acc
                      (map vector indexes values)))
            acc))
        acc
        (:attrs (search.spec/search-model-spec model))))
     (vec (repeat (count records) {}))
     (group-by #(:model (records %)) (range (count records))))))

(defn- ->document
  ([m]
   (->document m (first (execute-batch-function-attrs [m]))))
  ([m batch-results]
   (let [spec (search.spec/search-model-spec (:model m))
         fn-results (merge (execute-all-function-attrs spec m) batch-results)
         sql-results (-> m
                         (perf/select-keys
                          (into [:model] search.spec/attr-columns))
                         (update :archived boolean)
                         (assoc
                          :display_data (display-data m)
                          :searchable_text (searchable-text m)
                          :embeddable_text (embeddable-text m)))
         document (merge fn-results sql-results)
         curated  (collections.curation/curated? document collections.curation/all-official-signals)]
     ;; Both production engines reconstruct results from legacy_input (appdb rehydrate, semantic
     ;; legacy-input-with-score), so curated must live there to reach the search response, not just in the
     ;; search_index column used for filtering. data_layer rides along once it leaves the excluded set.
     (assoc document
            :curated curated
            :legacy_input (json/encode (assoc (apply dissoc m search.spec/legacy-input-excluded-keys)
                                              :curated curated))))))

(defn- spec-index-reducible [search-model & [where-clause]]
  ;; Joins in the spec (e.g. card → moderation_review on most_recent = true) can produce duplicate rows when the
  ;; joined side has its own integrity violations. Downstream upserts hit a unique constraint on
  ;; (model, model_id), so dedup here at the streaming boundary — bounded by per-model row count.
  (->> (search.db/spec-index-reducible-rows search-model where-clause)
       (eduction (comp (map #(assoc % :model search-model))
                       (m/distinct-by (juxt :id :model))))))

(defn- search-items-reducible []
  (reduce u/rconcat [] (map spec-index-reducible search.spec/search-models)))

(def ^:private shared-search-models
  "The search models whose rows every remote sync worktree shares, and whose documents the default worktree's
  index holds for all of them."
  #{"database" "table"})

(defn shared-model?
  "Whether `model` is that of the rows every remote sync worktree shares, Databases and Tables."
  [model]
  (boolean (some #(= model (:model (search.spec/search-model-spec %))) shared-search-models)))

(defn- own-tables-clauses
  "Where clauses that together select the Tables of [[search.db/own-table-ids]] in the remote sync worktree this
  thread works in, one for each partition of their ids, so no statement exceeds the app DB's parameter limit."
  []
  (map (fn [ids] [:in :this.id ids])
       (mdb/select-partitions (sort (search.db/own-table-ids (mdb/worktree-id))))))

(defn- worktree-items-reducible
  "The rows of the documents that the index of the remote sync worktree this thread works in holds.
  Those are the rows of its own content, and of the Tables whose documents differ from the default worktree's,
  see [[search.db/own-table-ids]]."
  []
  (reduce u/rconcat []
          (concat (map spec-index-reducible (remove shared-search-models search.spec/search-models))
                  (map (partial spec-index-reducible "table") (own-tables-clauses)))))

(defn indexable-row?
  "Whether the row identified by `search-model` + `id` would be indexed, i.e. it satisfies the spec's `:where`.
  `id` is the toucan PK of the underlying model (not the compound `indexed-entity` id). Returns:

  - `:no-spec`   the model is not searchable
  - `:not-found` no such row exists in the underlying table
  - `:excluded`  the row exists but the spec's `:where` filters it out
  - `:indexable` ingestion would index it"
  [search-model id]
  (if-not (contains? (set search.spec/search-models) search-model)
    :no-spec
    (let [spec      (search.spec/search-model-spec search-model)
          indexed?  (some? (search.db/spec-index-row search-model id))]
      (cond
        indexed?                              :indexable
        (search.db/entity-exists? (:model spec) id)     :excluded
        :else                                 :not-found))))

(def ^:private max-document-error-logs 10)

(defn rebuild-failures-allowed
  "How many of `documents` a rebuild may leave out before it aborts: 1%, and at least 10, so that a few bad rows don't
  keep a small instance on its old index."
  [documents]
  (max 10 (quot documents 100)))

(defn- isolated
  "Call `f` in a savepoint while a rebuild streams its records inside a transaction.
  Attribute functions query on that transaction's connection, and on PostgreSQL a failed statement would abort the
  transaction, failing every later query and the next cursor fetch too."
  [f]
  (if (and *fail-on-error* (mdb/in-transaction?))
    (t2/with-transaction [_conn]
      (f))
    (f)))

(defn- batch-function-attrs-or-retry
  "Pair each record with its batch attribute values.
  During a rebuild, a failed batch pairs each record with nil, so the record's own values are computed alone and one
  bad record fails only its own document."
  [records]
  (map vector records (try
                        (isolated #(execute-batch-function-attrs records))
                        (catch Exception e
                          (rethrow-interruption! e)
                          (when-not *fail-on-error*
                            (throw e))
                          (repeat nil)))))

(defn- build-document [m batch-results]
  (if batch-results
    (->document m batch-results)
    ;; Only after its batch failed, so the savepoint costs nothing on the common path.
    (isolated #(->document m))))

(def ^:private document-batch-size
  "Records whose batch function attributes are computed together, see [[execute-batch-function-attrs]]."
  150)

(defn- query->documents
  "The documents built from the records of `query-reducible`.
  Adds the number of records that fail to build to the volatile `failures`, if given.
  Calls `on-inputs`, if given, with each record and its batch attribute values, before building its document."
  [query-reducible & [failures on-inputs]]
  (let [failures  (or failures (volatile! 0))
        documents (volatile! 0)]
    (->> query-reducible
         (eduction
          (comp
           (map t2.realize/realize)
           (partition-all document-batch-size)
           (mapcat batch-function-attrs-or-retry)
           (map (fn [[record batch-results :as inputs]]
                  (when on-inputs
                    (on-inputs record batch-results))
                  inputs))
           (fn [rf]
             (fn
               ([] (rf))
               ([result]
                (when (pos? @failures)
                  (log/warnf "Failed to build %d of %d search documents; they were skipped" @failures @documents)
                  (when (and *fail-on-error* (> @failures (rebuild-failures-allowed @documents)))
                    (if (true? *fail-on-error*)
                      (throw (ex-info (format "Search rebuild failed to build %d of %d documents"
                                              @failures @documents)
                                      {:failures @failures, :documents @documents}))
                      ;; The table is already active, and the documents built so far are in it.
                      (log/errorf "Search index fill failed to build %d of %d documents; keeping the rest"
                                  @failures @documents))))
                (rf result))
               ([result [m batch-results]]
                (vswap! documents inc)
                (if-let [doc (try
                               (build-document m batch-results)
                               (catch InterruptedException ie
                                 (.interrupt (Thread/currentThread))
                                 (throw ie))
                               (catch Exception t
                                 (rethrow-interruption! t)
                                 (analytics/inc! :metabase-search/index-documents-skipped {:model (:model m)})
                                 (let [n (vswap! failures inc)]
                                   (cond
                                     (<= n max-document-error-logs)
                                     (log/warnf "Error building search document for %s %s; skipping: %s" (:model m) (:id m) (ex-message t))
                                     (= n (inc max-document-error-logs))
                                     (log/warnf "Suppressing further per-document error logs after %d failures" max-document-error-logs)))
                                 nil))]
                  (rf result doc)
                  result)))))))))

(defn searchable-documents
  "Return all existing searchable documents from the database.
  In a remote sync worktree other than the default one, return those its index holds.
  Adds the number of documents that fail to build to the volatile `failures`, if given."
  [& [failures]]
  (query->documents (if (mdb/non-default-worktree?)
                      (worktree-items-reducible)
                      (search-items-reducible))
                    failures))

(defn search-items-count
  "Returns a count of all searchable items in the database."
  []
  (->> (for [model search.spec/search-models]
         (search.db/spec-index-count model))
       (filter some?)
       (reduce + 0)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *force-sync*
  "Force ingestion to happen immediately, on the same thread."
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *disable-updates*
  "Used by tests to disable updates, for example when testing migrations, where the schema is wrong."
  false)

(defn update!
  "Update the existing indexes of the engines that take writes in this thread's worktree, see
  [[search.engine/writing-engines]], with the given documents.
  Passed remove-documents will be deleted from the index."
  [documents-reducible removed-models-reducible]
  (doseq [e (search.engine/writing-engines)]
    ;; We are partitioning the documents into batches at this level and sending each batch to all the engines
    ;; to avoid having to retain the head of the sequences as we work through all the documents.
    ;; Individual engines may also partition the documents further if they prefer
    (tracing/with-span :search "search.ingestion.update" {:search/engine (name e)}
      (let [timer (u/start-timer)
            update-report (transduce (comp (partition-all 150)
                                           (map #(search.engine/update! e %)))
                                     (partial merge-with +)
                                     {}
                                     documents-reducible)
            delete-report (reduce (fn [acc batch]
                                    (->> batch
                                         (remove nil?)
                                         (u/group-by first second)
                                         (map (fn [[group ids]] (search.engine/delete! e group ids)))
                                         (apply merge-with + acc))) {}
                                  (eduction (partition-all 1000) removed-models-reducible))
            duration (u/since-ms timer)]
        (log/debugf "Updated search entries in %.0fms Updated: %s Deleted: %s" duration (sort-by (comp - val) update-report) (sort-by (comp - val) delete-report))
        (analytics/inc! :metabase-search/index-update-ms duration)
        (analytics/observe! :metabase-search/index-update-duration-ms duration)
        (doseq [[model cnt] (merge-with + update-report delete-report)]
          (analytics/inc! :metabase-search/index-updates {:model model} cnt))))))

(comment
  (u/group-by first second [["metric" 124] ["dataset" 124] ["metric" 124] ["other" 5]]))

(defn- extract-model-and-id
  ([update]
   (when-let [[model update-def] update]
     (extract-model-and-id model update-def)))

  ([model update-def]
   (let [operation (first update-def)
         values (rest update-def)]
     (case operation
       := (let [column-def (first (filter keyword? values))
                id (str (first (filter integer? values)))]
            (if (= :this.id column-def)
              [model id]
              nil))

       :and (first (keep (partial extract-model-and-id model) values))

       ;; Any other operator yields no single document id, so ingestion purges nothing for it, not even the `:in` of
       ;; [[doc-id-selector]], which names documents by their ids. Returning nil rather than throwing lets callers
       ;; enqueue re-derivations under such selectors.
       nil))))

;; Only `:this.id` yields a document id, so a search-model reached through a join on another column, or one whose
;; `:id` attr is compound, has to have its documents enumerated before they are deleted.
(defn purgeable-selector?
  "Whether a hook's where-clause names a document [[bulk-ingest!]] could purge if it stopped resolving."
  [where-clause]
  (some? (extract-model-and-id ::probe where-clause)))

;; A single delete, or a batched one such as a Database's cards, can fan out to arbitrarily many dependent documents,
;; and this enumeration happens on the caller's thread inside its transaction, so past the ceiling the documents are
;; left to the convergence backstop rather than held in heap.
(def max-enumerated-documents
  "Ceiling on how many documents one statement may enumerate for each search-model before it runs.
  A batched delete also stops enumerating further batches once it holds this many across all search-models."
  10000)

(defn doc-ids
  "The ids of the documents `search-model` currently produces under `where-clause`, or nil past
  [[max-enumerated-documents]]."
  [search-model where-clause]
  ;; Narrows the spec's indexing query to its `:id` attr, so enumerating documents costs an id scan rather than a
  ;; full document build.
  ;; The LIMIT stops the database sending ids past the ceiling; buffering JDBC drivers otherwise read them all first.
  (let [fetch-limit (inc max-enumerated-documents)
        ids         (into [] (map :id) (search.db/spec-index-doc-ids-reducible search-model where-clause fetch-limit))]
    (if (< max-enumerated-documents (count ids))
      (do (log/warnf "Skipping cascade enumeration for %s: statement reaches more than %d documents"
                     search-model max-enumerated-documents)
          nil)
      (set ids))))

(defn- compound-id-selector
  "A where-clause matching each of `ids` on the columns a `[:concat_ws separator & columns]` id joins, or nil when
  an id is not one integer per column, written as the database writes them."
  [[_ separator & columns] ids]
  (let [parts (for [id ids
                    :let [id     (str id)
                          values (str/split id (re-pattern (java.util.regex.Pattern/quote separator)) -1)
                          longs  (when (= (count columns) (count values)) (mapv parse-long values))]]
                ;; Rejoining rules out ids the expression never produces, such as `12:01`.
                (when (and (every? some? longs) (= id (str/join separator longs)))
                  longs))]
    (when (every? some? parts)
      (into [:or] (for [values (distinct parts)]
                    (into [:and] (map (fn [column value] [:= column value]) columns values)))))))

(defn doc-id-selector
  "A where-clause matching `search-model`'s documents by their own ids, whatever their relationships now are."
  [search-model ids]
  (let [expression (search.ingestion.query/doc-id-expression search-model)]
    ;; Comparing a `concat_ws` expression cannot use an index, so match its columns when the ids allow it.
    (or (when (and (vector? expression) (= :concat_ws (first expression)) (seq ids))
          (compound-id-selector expression ids))
        [:in expression (vec ids)])))

;; Asks about the documents themselves rather than the relationship that found them: a row whose foreign key was
;; nulled rather than deleted still has a document, and must not be purged.
(defn existing-doc-ids
  "Which of `ids` `search-model` still produces a document for, or nil past [[max-enumerated-documents]]."
  [search-model ids]
  (if (seq ids)
    (doc-ids search-model (doc-id-selector search-model ids))
    #{}))

;; Unlike [[existing-doc-ids]], this neither streams nor opens a transaction, which suits a check repeated per batch.
(defn present-doc-ids
  "Which of the bounded batch `ids` `search-model` still produces a document for, by one plain query on the current
  connection."
  [search-model ids]
  (search.db/spec-index-doc-ids search-model (doc-id-selector search-model ids)))

;; Tombstones share ingestion's single worker with re-index messages, so an update that read a row before its delete
;; committed is applied before, never after, the removal.
(defn tombstone
  "A queue message that removes `search-model`'s documents with these `ids`, in queue order with re-index messages."
  [search-model ids]
  {:op :delete, :search-model search-model, :ids (set (map str ids))})

;; The survivor check queries the app DB, so it runs on the worker, one message at a time, instead of on the thread
;; that committed the delete.
;; Running it when the message comes off the queue also decides survival after every earlier message has applied.
(defn reconcile
  "A queue message that settles `search-model`'s documents with these `ids`, enumerated before a delete.
  When it comes off the queue, documents that still resolve are re-derived and the rest are removed."
  [search-model ids]
  {:op :reconcile, :search-model search-model, :ids (set ids)})

(defn- message-kind
  "The kind of a queued `message`: `:reindex` for a selector, `:delete` for a [[tombstone]], or `:reconcile`."
  [message]
  (if (map? message)
    (:op message)
    :reindex))

(defn- first-failure
  "Call `f` on each of `xs` in order, and return the first failure, or nil.
  A call that throws an exception, or fails an `assert` or `:pre` check, is passed with its `x` to
  `on-failure`, and the calls after it still run.
  An interrupt, or any other Error, which is fatal, stops them at once; an interrupt's status stays set for
  the caller to see."
  [f on-failure xs]
  (reduce (fn [first-error x]
            (try
              (f x)
              first-error
              (catch InterruptedException e
                (.interrupt (Thread/currentThread))
                (throw e))
              (catch Throwable e
                (if (or (instance? Exception e) (instance? AssertionError e))
                  (do (on-failure x e)
                      (or first-error e))
                  (throw e)))))
          nil
          xs))

(defn- isolated-on-postgres
  "Call `f`, in a savepoint when this thread is in a PostgreSQL transaction, which a failed statement would otherwise
  abort, so that a caller that catches the failure can still use the transaction."
  [f]
  (if (and (= :postgres (mdb/db-type)) (mdb/in-transaction?))
    (t2/with-transaction [_conn]
      (f))
    (f)))

(defn- indexed-worktree-ids
  "The ids of the remote sync worktrees, other than the default one, that have an index of the appdb engine."
  []
  (isolated-on-postgres
   #(search.db/indexed-worktree-ids :appdb (search.spec/effective-index-version) (i18n/site-locale-string))))

(defn in-indexed-worktrees!
  "Apply changes, described by `what`, to the indexes of the remote sync worktrees other than the default one that
  have one, by calling `f` in the scope of each.
  An exception in one worktree is logged and counted, and the others still apply, as [[first-failure]] decides. An
  exception finding the worktrees is logged and counted too, and applies to none of them.
  Either way the write stands.
  The worktrees are listed when this is called, so one whose first index is still being built can miss the change until
  its next rebuild."
  [what f]
  ;; Each read and each worktree's writes are [[isolated-on-postgres]], since a synchronous write can run in the
  ;; caller's transaction.
  ;; Whether an engine takes the writes is left to [[bulk-ingest!]]: the check can wait for the lock that a reindex
  ;; holds on the tracked indexes, and the caller's transaction would keep its row locks meanwhile.
  (try
    (first-failure
     (fn [worktree-id]
       (mdb/with-worktree-scope worktree-id
         (isolated-on-postgres f)))
     (fn [worktree-id e]
       (analytics/inc! :metabase-search/index-error)
       (log/errorf e "Failed to apply %s to the search index of worktree %d" what worktree-id))
     (indexed-worktree-ids))
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (throw e))
    (catch Exception e
      (analytics/inc! :metabase-search/index-error)
      (log/errorf e "Failed to find the worktree indexes for %s" what))))

(defn- apply-tombstones!
  "Remove the documents a run of [[tombstone]] messages names from every writing engine."
  [tombstones]
  (update! [] (mapcat (fn [{:keys [search-model ids]}]
                        (map (fn [id] [search-model id]) ids))
                      tombstones)))

(defn- shared-update?
  "Whether the re-index `message` is for documents only the default worktree's index holds: those of Databases, which
  every remote sync worktree shares."
  [[search-model]]
  (and (shared-search-models search-model) (not= "table" search-model)))

(defn- own-updates
  "The re-index messages `updates`, kept, in a remote sync worktree other than the default one, to the
  documents its index holds: none of Databases, and of Tables only those of [[search.db/own-table-ids]].
  Returns the messages and a predicate on rows that keeps only those of the documents the worktree's index holds."
  [updates]
  (if-not (mdb/non-default-worktree?)
    [updates (constantly true)]
    ;; The worktree's own Tables can be too many for one `IN` list, so they filter the documents, not the statement.
    (let [own (delay (into #{} (map str) (search.db/own-table-ids (mdb/worktree-id))))]
      [(remove shared-update? updates)
       (fn [{:keys [model id]}]
         (or (not= "table" model) (contains? @own (str id))))])))

(def ^:private max-rechecks
  "How many times one write of documents is repeated because their rows changed meanwhile.
  Past it the last write stands, until the change that caused it is indexed or the next rebuild."
  3)

(def ^:private recheck-batch-size
  "Ids read per statement when checking documents after a write."
  500)

(defn- note-version
  "Add to `versions` that the document `[model id]` was read from a row with `version`.
  A document read with two versions gets `::mixed`, which no row has, since it is unknown which one was written."
  [versions model id version]
  (let [k [model (str id)]]
    (assoc versions k (if (= version (get versions k version)) version ::mixed))))

(defn- record-version
  "A digest of what a document is built from: the values of its `record`, and `batch-results`, its batch attributes,
  which can come from other rows, such as the type of a parent Collection.
  A Clojure hash is too short to rule out that two different records share one."
  [record batch-results]
  (codecs/bytes->hex (buddy-hash/sha1 (json/encode [(into (sorted-map) record) (into (sorted-map) batch-results)]))))

(defn- version-noter
  "A function of a record and its batch attributes that notes their version in the volatile `versions`."
  [versions]
  (fn [record batch-results]
    (vswap! versions note-version (:model record) (:id record) (record-version record batch-results))))

(defn- current-versions
  "The versions of what `search-model`'s documents with `ids` are built from now, by `[model id]`, without the
  documents that the index of the worktree this thread works in leaves out."
  [search-model ids]
  (let [versions  (volatile! {})
        note!     (version-noter versions)
        [_ keep?] (own-updates [])
        ;; A selector on a compound id takes strings, and one on an integer column integers.
        ids       (map #(or (parse-long (str %)) %) ids)]
    (doseq [batch (partition-all recheck-batch-size ids)]
      (run! (fn [[record batch-results]]
              (note! record batch-results))
            (eduction (comp (filter keep?)
                            (map t2.realize/realize)
                            (partition-all document-batch-size)
                            (mapcat batch-function-attrs-or-retry))
                      (spec-index-reducible search-model (doc-id-selector search-model batch)))))
    @versions))

(defn- write-documents!
  "Index the documents the re-index messages `updates` select, and purge the ones that no longer resolve, once.
  Returns the version of what each document was built from, by `[model id]`, or nil for one purged."
  [updates keep?]
  (let [versions         (volatile! {})
        records          (->> (for [[search-model where-clauses] (u/group-by first second updates)]
                                (spec-index-reducible search-model (into [:or] (distinct where-clauses))))
                              ;; [[own-updates]] can leave no messages, so start from an empty collection
                              (reduce u/rconcat [])
                              ;; before the documents are built, which is the costly part
                              (eduction (filter keep?)))
        documents        (query->documents records nil (version-noter versions))
        passed-documents (remove nil? (map extract-model-and-id updates))
        ;; Keep only [model id] pairs, not whole documents; the eduction replays the streaming query when update!
        ;; consumes it.
        indexed-pairs    (into #{} (map (juxt :model (comp str :id))) documents)
        ;; Only `:this.id` selectors name a document here, so this diff never purges documents reached through a
        ;; relationship or keyed by a compound id, nor one that `keep?` rejects under an `:in` selector.
        ;; Deletes enumerate those up front instead, see [[metabase.search.core/cascading-documents]] and [[tombstone]].
        to-delete        (into [] (comp (remove indexed-pairs) (distinct)) passed-documents)]
    (update! documents to-delete)
    (into @versions (map (fn [k] [k nil])) to-delete)))

(defn- recheck!
  "Repeat the write of the documents whose sources are no longer at the version `written` holds, by `[model id]`, with nil
  for a document that was removed."
  ;; Another node, or a write on another thread, can index a newer row between this thread's read and its write, which
  ;; then puts the older document back. This read follows the write, so it sees whatever row that write was made from.
  ;; Whichever thread writes a document last checks it last.
  [written]
  (loop [written   written
         remaining max-rechecks]
    (let [stale (into {}
                      (for [[search-model ks] (group-by first (keys written))
                            :let [ids     (map second ks)
                                  current (current-versions search-model ids)
                                  changed (remove #(= (get written %) (get current %)) ks)]
                            :when (seq changed)]
                        [search-model {:gone  (map second (remove current changed))
                                       :alive (map second (filter current changed))}]))]
      (when (seq stale)
        (if (zero? remaining)
          (log/warnf "Search documents still changing after %d repeated writes: %s" max-rechecks (update-vals stale vals))
          (let [[_ keep?] (own-updates [])]
            (recur (reduce-kv (fn [acc search-model {:keys [gone alive]}]
                                (when (seq gone)
                                  (apply-tombstones! [(tombstone search-model gone)]))
                                (into acc
                                      (concat (map (fn [id] [[search-model id] nil]) gone)
                                              (mapcat (fn [ids]
                                                        (write-documents!
                                                         [[search-model (doc-id-selector search-model ids)]]
                                                         keep?))
                                                      (partition-all recheck-batch-size
                                                                     (map #(or (parse-long %) %) alive))))))
                              {}
                              stale)
                   (dec remaining))))))))

(defn- reindex!
  "Re-index the documents the re-index messages `updates` select, and purge the ones that no longer resolve.
  Indexes only the documents whose rows `keep?` accepts, by `:model` and `:id`; the others, when a message names them,
  are purged.
  Otherwise takes `updates` as they are, without narrowing them to the documents this thread's worktree index holds.
  Then repeats the write of any whose rows changed meanwhile, see [[recheck!]]."
  ([updates]
   (reindex! updates (constantly true)))
  ([updates keep?]
   (recheck! (write-documents! updates keep?))))

(defn- ingest-updates!
  "Re-index the documents a run of re-index messages selects, and purge the ones that no longer resolve."
  [updates]
  (apply reindex! (own-updates updates)))

;; Each chunk's survivor check and re-index are statements of their own, so their `IN` lists stay this size however
;; many documents the delete reached.
(def ^:private reconcile-batch-size
  "Ids checked and re-derived per statement when settling a [[reconcile]] message."
  100)

;; Survival is decided per document, not by the relationship that found it: a row whose foreign key was nulled
;; rather than deleted still produces a document, and the relationship that changed is usually indexed on it.
(defn- apply-reconcile!
  "Settle one [[reconcile]] message: re-derive its documents that still resolve, and remove the rest."
  [{:keys [search-model ids]}]
  ;; Each chunk's tombstone applies as soon as the chunk is checked, and the re-index waits until every check is done.
  ;; A failing check or re-index then costs no tombstone already known, so it leaves survivors stale rather than
  ;; deleted documents searchable.
  ;; The gone and alive ids never overlap, so the order matters for nothing else.
  (let [checked (into []
                      (keep (fn [chunk]
                              ;; Nil is unreachable while a chunk stays under [[max-enumerated-documents]], but
                              ;; reading it as "none survived" would purge live documents.
                              (when-some [alive (existing-doc-ids search-model chunk)]
                                (let [gone (set/difference (set chunk) alive)]
                                  (when (seq gone)
                                    (apply-tombstones! [(tombstone search-model gone)]))
                                  {:alive alive, :gone gone}))))
                      (partition-all reconcile-batch-size ids))]
    (recheck! (into {} (for [{:keys [gone]} checked, id gone]
                         [[search-model (str id)] nil])))
    (doseq [{:keys [alive]} checked
            :when (seq alive)]
      (ingest-updates! [[search-model (doc-id-selector search-model alive)]]))))

(defn- apply-run!
  "Apply a run of queued messages of one kind."
  [messages]
  (case (message-kind (first messages))
    :reindex   (ingest-updates! messages)
    :delete    (apply-tombstones! messages)
    :reconcile (run! apply-reconcile! messages)))

(defn- message-runs
  "Split queued `messages` into runs to apply in order.
  Contiguous re-index messages share a run, as do contiguous tombstones.
  Each [[reconcile]] is a run of its own, so one search-model's failure does not cost another's."
  [messages]
  (into []
        (mapcat (fn [run]
                  (if (= :reconcile (message-kind (first run)))
                    (map vector run)
                    [run])))
        (partition-by message-kind messages)))

(defn bulk-ingest!
  "Process the given search model updates, tombstones and reconciles, in queue order.
  A run of messages that fails is logged and the later runs still apply; the first failure is then rethrown."
  [messages]
  (tracing/with-span :search "search.ingestion.bulk-ingest" {:search/update-count (count messages)}
    (lib-be/with-metadata-provider-cache
      (when (seq (search.engine/writing-engines))
        ;; Preserve the queue's relative ordering: an update after a tombstone is authoritative, while a prior update
        ;; must finish before the delete. Only contiguous re-index messages are coalesced.
        ;; Nothing retries a failed batch, so a failing run must not cost the runs after it, a tombstone above all.
        ;; The first failure is rethrown once every run has had its turn, so the caller still sees it.
        (when-some [e (first-failure apply-run!
                                     (fn [run e] (log/errorf e "Failed to ingest %d search index messages" (count run)))
                                     (message-runs messages))]
          (throw e))))))

(defn- track-queue-size! []
  (analytics/set-gauge! :metabase-search/queue-size (.size queue)))

(defn- index-worker-exists? []
  (queue-listener/listener-exists? listener-name))

(mu/defn await-pending-updates! :- :boolean
  "Wait up to `timeout-ms` for queued and running index updates to finish. Return whether none remain."
  [timeout-ms :- nat-int?]
  (boolean (u/poll {:thunk       #(deref pending-updates)
                    :done?       zero?
                    :timeout-ms  timeout-ms
                    :interval-ms 100})))

(mu/defn clear-queue! :- :nil
  "Discard queued updates without interrupting updates already being indexed."
  []
  (doseq [message (.toArray queue)]
    (when (.remove queue message)
      (swap! pending-updates dec))))

(defn- worktree-tagger
  "A fn that tags a queue message with the remote sync worktree, other than the default one, that this thread
  works in, or leaves it as it is in the default worktree."
  []
  (if (mdb/non-default-worktree?)
    (let [worktree-id (mdb/worktree-id)]
      (fn [message] {::worktree-id worktree-id ::message message}))
    identity))

(defn- message-worktree-id
  "The id of the remote sync worktree the queued `message` was made in."
  [message]
  (get message ::worktree-id mdb/default-worktree-id))

(defn- untagged
  "The queued `message` without the tag of [[worktree-tagger]]."
  [message]
  (get message ::message message))

(defn ingest-maybe-async!
  "Update or create any search index entries related to the given updates.
  Will be async if the worker exists, otherwise it will be done synchronously on the calling thread.
  Can also be forced to run synchronously for testing.
  Async updates are queued when the outermost transaction commits, and dropped if it rolls back.
  The worker applies them in the remote sync worktree they were made in."
  ([updates]
   (ingest-maybe-async! updates (or *force-sync* (not (index-worker-exists?)))))
  ([updates sync?]
   (when-not *disable-updates*
     (if sync?
       (if (mdb/non-default-worktree?)
         (bulk-ingest! updates)
         ;; As the worker does, a write made in every worktree at once updates the default worktree's indexes.
         (mdb/with-default-worktree-scope
           (bulk-ingest! updates)))
       (let [tag (worktree-tagger)]
         ;; The worker reads rows back on its own connection, so it cannot see them before the commit.
         (mdb/do-after-commit
          (fn []
            (doseq [update updates]
              (log/trace "Queuing update" update)
              (swap! pending-updates inc)
              (queue/put-with-delay! queue message-delay-ms (tag update)))
            (track-queue-size!)))
         true)))))

(defn wait-for-idle!
  "Block until no index updates are queued or being processed for `settle-ms` (default 500ms).
   Log a warning and return after `timeout-ms` (default 30s)."
  [& {:keys [settle-ms timeout-ms poll-ms]
      :or   {settle-ms 500, timeout-ms 30000, poll-ms 50}}]
  (let [deadline-ns (+ (System/nanoTime) (* (long timeout-ms) 1000000))
        settle-ns   (* (long settle-ms) 1000000)
        poll-ms     (long poll-ms)
        empty-since (atom nil)]
    (loop []
      (let [now-ns        (System/nanoTime)
            pending-count @pending-updates
            remaining-ns  (- settle-ns (- now-ns (or @empty-since now-ns)))]
        (cond
          (>= now-ns deadline-ns)
          (log/warnf "wait-for-idle! timed out with %d pending index updates" pending-count)

          (pos? pending-count)
          (do (reset! empty-since nil)
              (Thread/sleep poll-ms)
              (recur))

          (pos? remaining-ns)
          (do (when-not @empty-since (reset! empty-since now-ns))
              (Thread/sleep (long (max poll-ms (quot remaining-ns 1000000))))
              (recur)))))))

(defn- ingest-batch!
  "Apply the queued `updates` of each remote sync worktree in that worktree, in order, the default worktree first.
  Every worktree's updates apply even when another's throw an exception, as [[first-failure]] decides; the first
  failure is then rethrown."
  [updates]
  (try
    (when-some [e (first-failure (fn [[worktree-id messages]]
                                   (mdb/with-worktree-scope worktree-id
                                     (bulk-ingest! messages)))
                                 ;; [[bulk-ingest!]] logs the runs that fail, but not a failure before them, and only
                                 ;; the first failure of the batch is rethrown
                                 (fn [[worktree-id] e]
                                   (log/errorf e "Failed to apply queued search updates in worktree %d" worktree-id))
                                 (sort-by key (u/group-by message-worktree-id untagged updates)))]
      (throw e))
    (finally
      (swap! pending-updates - (count updates)))))

(defn start-listener!
  "Starts the ingestion listener on the queue"
  []
  (when (seq (search.engine/active-engines))
    (queue-listener/listen! listener-name queue ingest-batch!
                            {:success-handler    (fn [_result _duration _]
                                                   (track-queue-size!))
                             :err-handler        (fn [err _]
                                                   (log/errorf "Error indexing search entries: %s" (ex-message err))
                                                   (analytics/inc! :metabase-search/index-error)
                                                   (track-queue-size!))
                             ;; Note that each message can correspond to multiple documents,
                             ;; for example there would be 1 message for updating all
                             ;; the tables within a given database when it is renamed.
                             ;; Messages can also correspond to zero documents,
                             ;; such as when updating a table that is marked as not visible.
                             :max-batch-messages 50
                             :max-next-ms        100})))
