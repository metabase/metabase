(ns metabase.metabot.tools.search
  "Search tool wrappers for Metabot v3."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.api.common :as api]
   [metabase.collections.core :as collections]
   [metabase.collections.curation :as collections.curation]
   [metabase.global-system.system :as system]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.search-models :as metabot.search-models]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries.core]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Semaphore TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private metabot-search-models
  (sorted-set "card"
              "dashboard"
              "database"
              "dataset"
              "document"
              "measure"
              "metric"
              "segment"
              "table"
              "transform"))

(defn- postprocess-search-result
  "Transform a single search result to match the appropriate entity-specific schema, keeping `:curated` (from the
  appdb and semantic engines) and `:data_layer` (tables only) where the result carries them."
  [{:keys [verified moderated_status collection curated data_layer can_write scores] :as result}]
  (let [model (:model result)
        counted (collections.curation/official-signals)
        verified? (and (contains? counted :verified)
                       (or (boolean verified) (= moderated_status "verified")))
        collection-info (cond-> (select-keys collection [:id :name :authority_level])
                          (not (contains? counted :official_collection))
                          (m/update-existing :authority_level (constantly nil)))
        official? (or (= "official" (:authority_level collection-info))
                      (and (contains? counted :is_remote_synced)
                           (true? (:is_remote_synced collection))))
        ;; Only the indexed engines score :official-collection, so only their results carry `:in_library`.
        indexed-engine? (u/seek #(= :official-collection (:name %)) scores)
        common-fields (m/assoc-some {:id          (:id result)
                                     :type        (metabot.search-models/search-model->entity-type model)
                                     :name        (:name result)
                                     :description (:description result)
                                     :updated_at  (:updated_at result)
                                     :created_at  (:created_at result)}
                                    :weak_match (when (:weak_match result) true)
                                    :in_library (when indexed-engine?
                                                  (contains? collections/library-collection-types (:type collection))))]
    (case model
      "database"
      common-fields

      "collection"
      ;; A collection has no database/base-table; surface its own curation level and parent location.
      (-> common-fields
          (merge {:official official?})
          (m/assoc-some :location (:location result)))

      "table"
      (-> common-fields
          (merge {:name            (:table_name result)
                  :display_name    (:name result)
                  :database_id     (:database_id result)
                  :database_schema (:table_schema result)
                  :official        official?})
          (m/assoc-some :curated curated :data_layer data_layer))

      "dashboard"
      (-> common-fields
          (merge {:verified   verified?
                  :official   official?
                  :collection collection-info})
          (m/assoc-some :curated curated
                        :can_write can_write))

      "document"
      (-> common-fields
          (merge {:official   official?
                  :collection collection-info})
          (m/assoc-some :curated curated
                        :can_write can_write))

      ("measure" "segment")
      ;; Measures and segments belong to a table, not a collection, so they carry the base table from the index row.
      ;; Their `:portable_entity_id` comes later, from [[enrich-with-portable-entity-ids]].
      (-> common-fields
          (merge {:database_id       (:database_id result)
                  :base_table_id     (:table_id result)
                  :base_table_name   (:table_name result)
                  :base_table_schema (:table_schema result)})
          (m/assoc-some :curated curated))

      "transform"
      (merge common-fields
             {:database_id (:database_id result)})

      ;; Questions, metrics, and datasets
      (-> common-fields
          (merge {:database_id (:database_id result)
                  :verified    verified?
                  :official    official?
                  :collection  collection-info})
          (m/assoc-some :curated curated
                        :display (:display result)
                        :moderated_status (when (contains? counted :verified) moderated_status))))))

(defn- mark-synced-collections
  "While synced content is official, set `:is_remote_synced` to true on the `:collection` of each of `results` that is
  in a synced Collection."
  [results]
  (let [coll-ids   (when (contains? (collections.curation/official-signals) :is_remote_synced)
                     (into #{} (comp (keep #(get-in % [:collection :id])) (filter pos-int?)) results))
        synced-ids (when (seq coll-ids)
                     (into #{}
                           (keep (fn [[id coll]] (when (:is_remote_synced coll) id)))
                           (queries.core/collection-curation-info-by-id coll-ids)))]
    (cond->> results
      (seq synced-ids) (map #(cond-> %
                               (synced-ids (get-in % [:collection :id]))
                               (assoc-in [:collection :is_remote_synced] true))))))

(defn- enrich-with-collection-descriptions
  "Fetch and merge collection descriptions for all search results that have collection IDs."
  [results]
  (let [coll-ids     (->> results (keep #(get-in % [:collection :id])) distinct)
        descriptions (when (seq coll-ids)
                       (metabot.db/collection-descriptions coll-ids))]
    (cond->> results
      (seq descriptions) (mapv (fn [r]
                                 (let [cid (-> r :collection :id)]
                                   (update r :collection m/assoc-some :description (get descriptions cid))))))))

(defn- enrich-with-database-engines
  "Fetch and merge database engine + name info for search results that have database IDs.
  `:database_name` is the human-readable name the LLM needs as the first slot of every
  portable FK in `construct_notebook_query`; surfacing it on every table/model search
  result means the LLM doesn't need a separate `read_resource` round-trip just to learn
  the DB name."
  [results]
  (let [db-ids (->> results (keep :database_id) distinct)
        id->db (when (seq db-ids)
                 (metabot.db/database-engines-and-names db-ids))]
    (cond->> results
      (seq id->db) (mapv (fn [r]
                           (let [{engine :engine, db-name :name} (get id->db (:database_id r))]
                             (-> r
                                 (m/assoc-some :database_engine engine)
                                 (m/assoc-some :database_name db-name))))))))

(def ^:private entity-id-lookups
  "Each pair holds the entity types that share an ID space and the function that looks up their entity IDs.
  The function takes a seq of IDs and returns a map of ID to entity ID."
  [[#{"metric" "model" "question"} metabot.db/card-entity-ids]
   [#{"measure"}                   metabot.db/measure-entity-ids]
   [#{"segment"}                   metabot.db/segment-entity-ids]])

(defn- enrich-with-portable-entity-ids
  "Attach `:portable_entity_id` (the entity's `entity_id` NanoID) to saved-question, model, metric, measure and
  segment search results that do not have one yet.
  The LLM can then use it verbatim as `source-card:` (questions and models) or inside a
  `[metric|measure|segment, {}, <entity_id>]` clause without a follow-up `read_resource` round-trip."
  [results]
  ;; The search index doesn't carry `entity_id`, so each lookup is one query for all the types that share it.
  (let [type->id->eid (u/for-map [[types ids->eids] entity-id-lookups
                                  :let [ids (->> results
                                                 (filter (comp types :type))
                                                 (remove :portable_entity_id)
                                                 (keep :id)
                                                 distinct)]
                                  :when (seq ids)
                                  :let [id->eid (ids->eids ids)]
                                  type types]
                        [type id->eid])]
    (cond->> results
      (seq type->id->eid) (mapv (fn [{:keys [id type] :as r}]
                                  (if-let [eid (get-in type->id->eid [type id])]
                                    (assoc r :portable_entity_id eid)
                                    r))))))

(defn- enrich-with-metric-sources
  "Add the source required to use each metric in the search results.

  Return base-table fields, source-card fields, or `:source_unavailable`, as selected by
  [[metabase.metabot.tools.util/metric-required-source]]. Check table query access or card read access separately
  from access to the metric itself.

  Requires `:database_name` on each result (see [[enrich-with-database-engines]]) to build portable FKs.
  Query count is fixed per search call, except that a multi-stage metric defined on a card also reads the cards it is
  built on."
  [results]
  (let [metric-ids (->> results (filter #(= "metric" (:type %))) (keep :id) distinct)
        card-id->source (when (seq metric-ids)
                          (metabot.db/card-source-info metric-ids))
        metric-id->required (into {}
                                  (keep (fn [[metric-id row]]
                                          (when-let [r (metabot.tools.u/metric-required-source row)]
                                            [metric-id r])))
                                  card-id->source)
        metric-id->source-card-id
        (into {}
              (keep (fn [[metric-id r]]
                      (when (= :card (:kind r)) [metric-id (:card-id r)])))
              metric-id->required)
        source-card-id->row
        (metabot.tools.u/readable-source-cards (distinct (vals metric-id->source-card-id)))
        metric-id->table-id (into {}
                                  (keep (fn [[metric-id r]]
                                          (when (and (= :table (:kind r)) (:table-id r))
                                            [metric-id (:table-id r)])))
                                  metric-id->required)
        table-ids (->> metric-id->table-id vals distinct)
        ;; Use the same query permission check as `metric-details` so both tools offer the same sources.
        table-id->row (when (seq table-ids)
                        (into {}
                              (comp (filter mi/can-query?)
                                    (map (juxt :id #(select-keys % [:id :schema :name]))))
                              (t2/hydrate (metabot.db/table-schema-rows table-ids) :can_query)))]
    (cond->> results
      (seq metric-ids)
      (mapv (fn [{:keys [id type database_name] :as result}]
              (if (= "metric" type)
                (merge result (metabot.tools.u/metric-source-fields
                               {:source-card   (get source-card-id->row (get metric-id->source-card-id id))
                                :source-table  (get table-id->row (get metric-id->table-id id))
                                :database-name database_name}))
                result))))))

(defn- enrich-with-measure-segment-base-tables
  "Attach `:base_table_portable_fk` (`[database_name schema table]`) to measure and segment results.
  The agent queries a measure or segment against that table, as it does for a metric.
  Requires `:database_name` to already be set on each result, by [[enrich-with-database-engines]]."
  [results]
  (mapv (fn [{:keys [type database_name base_table_schema base_table_name] :as r}]
          (if (and (#{"measure" "segment"} type) database_name base_table_name)
            (assoc r :base_table_portable_fk [database_name base_table_schema base_table_name])
            r))
        results))

(def ^:private max-metric-column-names
  "The most column names a metric hit lists."
  30)

(defn- metric-column-fields
  "The LLM fields that list `column-names` on a metric hit: at most [[max-metric-column-names]] of them, and the count of
  the rest when there are more. Nil when there are none."
  [column-names]
  (when (seq column-names)
    (let [more (- (count column-names) max-metric-column-names)]
      (cond-> {:column_names (vec (take max-metric-column-names column-names))}
        (pos? more) (assoc :column_names_more more)))))

(defn- metric-column-names
  "A map from the `:base_table_id` of each metric in `results` to the names of the columns of that table. As for the
  base-table dimensions of `metabase://metric/{id}/dimensions`, the table needs unrestricted view-data access, and a
  sandbox limits the columns to its fields. A table that the user may not view has no entry."
  [results]
  ;; [[enrich-with-metric-sources]] sets `:base_table_id` only for a table the user may query.
  (let [table-ids  (into #{} (keep #(when (= "metric" (:type %)) (:base_table_id %))) results)
        visible    (when (seq table-ids) (metabot.perms/data-accessible-table-ids table-ids))
        sandboxed  (when (seq visible) (metabot.perms/sandbox-restricted-fields visible))
        table-cols (when (seq visible) (metabot.db/visible-columns-by-table visible))]
    (u/for-map [table-id visible
                :let [allowed (get sandboxed table-id)]]
      [table-id (into []
                      (comp (filter #(or (nil? allowed) (contains? allowed (:id %))))
                            (map :name))
                      (get table-cols table-id))])))

(defn- enrich-with-metric-columns
  "Attach the [[metric-column-names]] of its base table to each metric result with a `:base_table_id`.
  A metric whose source is a single-stage card has no `:base_table_id`, so it gets no columns. A multi-stage metric
  that starts from a card gets the columns of the table that the card, or the cards it is built on, reads from, and
  none when they end in a native query."
  [results]
  (let [table-id->names (metric-column-names results)]
    (mapv (fn [{:keys [type base_table_id] :as result}]
            (if (= "metric" type)
              (merge result (metric-column-fields (get table-id->names base_table_id)))
              result))
          results)))

(defn- search-result-id
  "Generate a unique identifier for a search result based on its id and model."
  [search-result]
  ((juxt :id :model) search-result))

(def ^:private column-match-candidate-k
  "How many of the nearest vector hits a search looks at for metrics whose base tables have a column named as a term.
  The hits past the usual count are only candidates for that match, and no other part of the ranking uses them."
  50)

(def ^:private max-column-match-candidates
  "The most metrics whose definitions and columns the column match of one search reads."
  100)

(def ^:private max-column-matches
  "The most metrics that the column match of one search lifts, so that it cannot push the other hits off the page."
  3)

(defn- snake-case-words
  "The words of `s` in lower case, joined with `_`, so that \"Event category\" equals the column `event_category`."
  [s]
  (str/join "_" (re-seq #"[\p{L}\p{N}]+" (u/lower-case-en s))))

(defn- metrics-with-named-column
  "The first [[max-column-matches]] metric hits of `ranked` whose base table has a visible column named as one of
  `terms`, in their order. A term of one word, such as \"status\", names a column of too many tables, so it does not
  count. A term that is the name of a hit, such as the metric \"Click count\", asks for that hit and not for a column
  `click_count`, so it does not count either.
  The number of queries does not grow with the number of hits."
  [terms ranked]
  (let [hit-names    (into #{} (comp (keep :name) (map snake-case-words)) ranked)
        column-names (into #{}
                           (comp (map snake-case-words)
                                 (filter #(str/includes? % "_"))
                                 (remove hit-names))
                           terms)
        metrics      (when (seq column-names)
                       (into []
                             (comp (filter #(= "metric" (:model %)))
                                   (m/distinct-by :id)
                                   (take max-column-match-candidates))
                             ranked))]
    (when (seq metrics)
      (let [sourced         (enrich-with-metric-sources (mapv #(hash-map :type "metric" :id (:id %)) metrics))
            table-id->names (metric-column-names sourced)
            matching-ids    (into #{}
                                  (comp (filter #(some (comp column-names snake-case-words)
                                                       (get table-id->names (:base_table_id %))))
                                        (map :id))
                                  sourced)]
        (into [] (comp (filter (comp matching-ids :id)) (take max-column-matches)) metrics)))))

(def ^:private card-search-models
  "The search models that are cards."
  #{"card" "dataset" "metric"})

(def ^:private card-types
  "The search result types that are cards."
  #{"metric" "model" "question"})

(defn- remove-destination-database-cards
  "`result-lists` with the cards on a routed destination database removed. `read_resource` refuses these cards, and so
  does the query processor, so a result on one is a dead end. `card?` says whether a result is a card.
  One batched app-DB query covers all the lists."
  [card? result-lists]
  (let [db-ids       (into #{} (comp cat (filter card?) (keep :database_id)) result-lists)
        destinations (when (seq db-ids)
                       (metabot.db/destination-database-ids db-ids))
        dead?        #(and (card? %) (contains? destinations (:database_id %)))]
    (if (seq destinations)
      (mapv #(remove dead? %) result-lists)
      result-lists)))

(defn- remove-unreadable-transforms
  "Remove transforms from search results that the user cannot read.
  This filters out transforms where the user doesn't have access to the source tables/database."
  [results]
  (let [transform-ids (->> results (filter #(= "transform" (:type %))) (map :id) set)
        readable-ids (when (seq transform-ids)
                       (->> (metabot.db/transforms transform-ids)
                            transforms/add-source-readable
                            (filter :source_readable)
                            (map :id)
                            set))]
    (cond->> results
      (seq transform-ids) (filterv (fn [result]
                                     (or (not= "transform" (:type result))
                                         (contains? readable-ids (:id result))))))))

(defn- validate-and-enrich-documents
  "Remove stale or unreadable document hits and attach live write permission. `archived?` is the
  archived state the search asked for: a hit is stale unless the live Document is in that set.

  Search indexes are updated asynchronously, so a deleted document can briefly remain
  searchable. Destination discovery must validate hits against the live model before the
  agent attempts to save into them."
  [archived? results]
  (let [document-ids (->> results (filter #(= "document" (:type %))) (map :id) set)
        id->document (when (seq document-ids)
                       (->> (mi/readable (metabot.db/documents-in-archived-state document-ids archived?))
                            (#(t2/hydrate % :can_write))
                            (u/index-by :id)))]
    (if (seq document-ids)
      (into []
            (keep (fn [result]
                    (if (= "document" (:type result))
                      (when-let [document (get id->document (:id result))]
                        (assoc result :can_write (boolean (mi/can-write? document))))
                      result)))
            results)
      results)))

(defn- reciprocal-rank-fusion
  "Combine multiple ranked search result lists using Reciprocal Rank Fusion (RRF).

  Takes a list of search result lists and combines them by:
  1. Calculating RRF scores for each item based on its rank in each list
  2. Combining the scores of an item that appears in several lists with `combine`: `+` by default, or `max` to
     keep only its best rank
  3. Returning items sorted by combined RRF score (descending), breaking ties by where an item first appeared, so
     the earlier list's item comes first

  The RRF score is calculated as: 1 / (k + r) where k defaults to 60 (typical RRF constant)"
  ([result-lists]
   (reciprocal-rank-fusion result-lists 60 +))
  ([result-lists k combine]
   ;; Remove empty result lists, as they're common, and can save a lot of work.
   (let [result-lists (keep seq result-lists)]
     (if (<= (count result-lists) 1)
       (first result-lists)
       (let [rrf-results (reduce
                          (fn [acc-map result-list]
                            (reduce-kv
                             (fn [acc rank search-result]
                               (let [id        (search-result-id search-result)
                                     rrf-score (/ 1.0 (+ k (inc rank)))]
                                 (if (contains? acc id)
                                   (update-in acc [id :rrf] combine rrf-score)
                                   (assoc acc id {:search-result search-result
                                                  :rrf           rrf-score
                                                  :seen          (count acc)}))))
                             acc-map
                             (vec result-list)))
                          {}
                          result-lists)]
         (->> rrf-results
              vals
              (sort-by (juxt (comp - :rrf) :seen))
              (map :search-result)))))))

(def ^:private max-concurrent-searches
  "Most Metabot searches that run at once, across every call."
  5)

(def ^:private search-turns
  "Turns for running a search, as `{:permits semaphore, :limit n, :wait-ms ms}`.
  Each search holds an app-DB connection, so one limit shared by every call keeps concurrent Metabot searches from
  taking the whole pool. A search waits at most `:wait-ms` for a turn, the app-DB pool's checkout timeout."
  (system/mutable-component-handle ::search-turns
                                   (constantly {:permits (Semaphore. max-concurrent-searches true)
                                                :limit   max-concurrent-searches
                                                :wait-ms 30000})))

(defmethod analytics.core/pull-collector ::search-turns [_]
  ;; Reading the semaphore is cheap, so every scrape refreshes the gauges.
  {:min-interval-s 0
   :f (fn []
        (let [{:keys [^Semaphore permits limit]} @search-turns]
          (analytics/set-gauge! :metabase-search/permits-in-use (- limit (.availablePermits permits)))
          (analytics/set-gauge! :metabase-search/permits-waiting (.getQueueLength permits))))})

(defn- with-search-turn
  "Call `thunk` while holding a turn from [[search-turns]], or throw if none frees up in time.
  The wait is the `:queue` stage of `telemetry-caller`."
  [telemetry-caller query models thunk]
  (let [{:keys [^Semaphore permits wait-ms]} @search-turns
        acquired? (volatile! false)]
    (try
      (search/with-stage {:telemetry-engine :shared
                          :telemetry-caller telemetry-caller
                          :search-string    query
                          :models           models}
        :queue
        #(when-not (search/with-permit-attempt
                     (fn [] (vreset! acquired? (.tryAcquire permits wait-ms TimeUnit/MILLISECONDS))))
           (throw (ex-info "Too many searches are running; try again shortly." {:status-code 503}))))
      (thunk)
      (catch InterruptedException e
        ;; Waiting on the semaphore clears the flag, so restore it for the caller.
        (.interrupt (Thread/currentThread))
        (throw e))
      (finally
        (when @acquired?
          (.release permits))))))

(defn- run-searches
  "Execute multiple searches in parallel, at most [[max-concurrent-searches]] at a time across every call.
  Each of `searches` is a `[search-engine query]` pair, and `(search-fn query search-engine)` returns
  `{:ranked results, :engine engine}`.
  Return a vector with one outcome per search, in order.
  The outcome of a search that fails or cannot get a turn is `{:error e}`.
  An interrupt stops the search: it throws `InterruptedException` with the interrupt flag set, and cancels the
  workers."
  [telemetry-caller search-fn searches models]
  (let [attempt  (fn [[search-engine query]]
                   (try
                     (with-search-turn telemetry-caller query models #(search-fn query search-engine))
                     (catch InterruptedException e
                       (throw e))
                     (catch Exception e
                       {:error e})))
        searches (vec searches)]
    ;; Zero searches case is handled nicely by the >1 branch
    (if (= 1 (count searches))
      [(attempt (first searches))]
      ;; A few workers take the call's searches in turn, so a call with many searches waits for at most that many
      ;; turns at once. The turns are handed out in order of asking, so a later call's search gets the next free turn
      ;; instead of waiting for this call's whole backlog.
      (let [results (object-array (count searches))
            next-i  (atom -1)
            work    (fn []
                      (loop []
                        (let [i (swap! next-i inc)]
                          (when (< i (count searches))
                            (aset results i (attempt (nth searches i)))
                            (recur)))))]
        (let [workers (mapv (fn [_] (future (work)))
                            (range (min max-concurrent-searches (count searches))))]
          (try
            (run! deref workers)
            (catch InterruptedException e
              (run! future-cancel workers)
              (.interrupt (Thread/currentThread))
              (throw e))))
        (vec results)))))

(def ^:private confined-profile-ids
  "The profiles whose searches stay inside the Metabot's collection."
  #{"nlq" "document-generate-content"})

(defn- confined-collection-id
  "The collection that a search for `metabot` must stay inside, or nil. A confined metabot (embedded, or one of
  [[confined-profile-ids]]) may only search inside its own collection. `profile-id` is a keyword or a string."
  [metabot profile-id]
  (when (or (= (:entity_id metabot) metabot.config/embedded-metabot-id)
            (contains? confined-profile-ids (some-> profile-id name)))
    (:collection_id metabot)))

(def max-queries-per-list
  "Cap on keyword queries, and on semantic queries, per search. Each runs as its own search of the full ranked pool,
  concurrently."
  10)

(defn- remove-native-models-without-metadata
  "`ranked-lists` with the native model hits that have no stored result metadata removed: their columns are unknown.
  One batched app-DB query covers all the lists."
  [ranked-lists]
  (let [model-ids (into #{} (comp cat (filter #(= "dataset" (:model %))) (map :id)) ranked-lists)
        dead-ids  (when (seq model-ids)
                    (metabot.db/native-model-ids-without-result-metadata model-ids))
        dead?     #(and (= "dataset" (:model %)) (contains? dead-ids (:id %)))]
    (if (seq dead-ids)
      (mapv #(remove dead? %) ranked-lists)
      ranked-lists)))

(defn- remove-unviewable-models
  "`ranked-lists` without the model hits whose data the current user may not view: a chart on one cannot run.
  One batched app-DB query and one batched permission lookup cover all the lists."
  [ranked-lists]
  (let [model?   #(= "dataset" (:model %))
        ids      (into #{} (comp cat (filter model?) (map :id)) ranked-lists)
        cards    (when (seq ids)
                   (metabot.db/card-table-rows ids))
        viewable (when (seq cards)
                   (metabot.perms/data-accessible-card-ids cards))
        dead-ids (into #{} (comp (map :id) (remove #(contains? viewable %))) cards)
        dead?    #(and (model? %) (contains? dead-ids (:id %)))]
    (if (seq dead-ids)
      (mapv #(remove dead? %) ranked-lists)
      ranked-lists)))

(defn- in-databases-first
  "`ranked`, with the results on one of `database-ids` moved before the others. The order within each group stays."
  [database-ids ranked]
  (let [in-databases? #(contains? database-ids (:database_id %))]
    (concat (filter in-databases? ranked) (remove in-databases? ranked))))

(defn search
  "Search for data sources (tables, models, cards, dashboards, metrics, measures, segments, transforms) in Metabase.
  Abstracted from the API endpoint logic.

  Optional filter keys threaded straight into the search context: `created-by` (set of user ids),
  `archived`, `collection-id` (numeric, scopes to the collection subtree; overrides the metabot's
  own confined collection), `offset`. `filters-only?` makes a call with no queries run a single
  nil-query search — a pure listing over the active filters — instead of returning nothing.
  `partial-results?` keeps the other queries' results when a query's search fails, unless every
  search failed; without it, any failure fails the call.
  `vector-selection` overrides the configured vector selection rule for this caller.
  `skip-native-models-without-metadata?` drops native models with no stored result metadata before the fused
  ranking is paged and counted. `skip-unviewable-models?` does the same for models whose data the user may not view.
  Cards on a routed destination database are always dropped at that point.
  `first-database-ids`, a set, ranks the results on those databases before all others.
  `include-metric-columns?` lists the column names of its base table on each metric hit of the returned page.
  `match-metric-columns?` also ranks a metric by its columns: one whose base table has a column named as a term query
  counts as a close match, also when it is too far by meaning to be a hit without that.

  Each query fetches its full ranked pool (`ranked-results`), the pools are fused by rank, and the
  fused ranking is paginated (`offset`/`limit`) exactly once (`search-results`) — so paging a
  multi-query search is coherent. The result carries the size of the fused, deduped match set as
  `:total` metadata, the number of strong matches as `:strong-total`, and the queries whose
  search failed as `:failed-queries`.
  Throws a 400 when `term-queries` or `semantic-queries` holds more than [[max-queries-per-list]] distinct queries."
  [{:keys [term-queries semantic-queries database-id created-at last-edited-at
           entity-types limit metabot profile-id weights
           created-by archived collection-id offset filters-only? partial-results? vector-selection debug?
           telemetry-caller skip-native-models-without-metadata? skip-unviewable-models?
           first-database-ids include-metric-columns? match-metric-columns?]}]
  (log/infof "[METABOT-SEARCH] Starting search with params: %s"
             {:term-query-count     (count term-queries)
              :semantic-query-count (count semantic-queries)
              :database-id          database-id
              :entity-types         entity-types
              :limit                limit
              :metabot-id           (:entity_id metabot)
              :profile-id           profile-id
              :weights              weights
              :created-by           created-by
              :archived             archived
              :collection-id        collection-id
              :offset               offset
              :filters-only?        filters-only?})
  ;; A repeated query would only repeat a search, so each list is searched without repeats.
  (let [terms           (vec (distinct term-queries))
        phrases         (vec (distinct semantic-queries))
        ;; The tool schema caps the lists too; this also covers callers that skip it.
        _               (when (some #(> (count %) max-queries-per-list) [terms phrases])
                          (throw (ex-info (format (str "Pass at most %d keyword queries and %d semantic queries. "
                                                       "Combine related queries or drop some.")
                                                  max-queries-per-list max-queries-per-list)
                                          {:status-code      400
                                           :keyword-queries  (count terms)
                                           :semantic-queries (count phrases)})))
        search-models   (if (seq entity-types)
                          (set (distinct (keep metabot.search-models/entity-type->search-model entity-types)))
                          metabot-search-models)
        _               (log/infof "[METABOT-SEARCH] Converted entity-types %s to search-models %s" entity-types search-models)
        use-curated?   (curation/curated-search? metabot profile-id)
        ;; The confined collection is a containment boundary, not a default, so a caller-supplied
        ;; collection-id — which the v2 search tool fills from a request filter — can never
        ;; replace it. Unconfined, the caller's collection-id applies.
        confined-id     (confined-collection-id metabot profile-id)
        ;; Measures and segments belong to a table, not a collection, so a search scoped to a collection
        ;; never returns them, even though the search tools list them as entity types.
        collection-id   (or confined-id collection-id)
        limit           (or limit 50)
        vector-rule     (or vector-selection (metabot.settings/metabot-search-vector-selection))
        engines         (when debug? (atom (sorted-set)))
        vector-k        (when (= :floor vector-rule) (metabot.settings/metabot-search-vector-k))
        ;; Reuse the same user restrictions across the per-query and fused-result contexts.
        restrictions    {:is-impersonated-user? (perms/impersonated-user?)
                         :is-sandboxed-user?    (perms/sandboxed-user?)
                         :is-routed-user?       (perms/routed-user?)}
        ranked-fn       (fn [search-string search-engine]
                          (let [search-context (search/search-context
                                                (cond-> (merge
                                                         restrictions
                                                         {:search-string                       search-string
                                                          :models                              search-models
                                                          :filters
                                                          {:database-id    database-id
                                                           :created-at     created-at
                                                           :last-edited-at last-edited-at}
                                                          :current-user-id                     api/*current-user-id*
                                                          :is-superuser?                       api/*is-superuser?*
                                                          :filter-items-in-personal-collection "exclude-others"
                                                          :context                             :metabot
                                                          :archived?                           (boolean archived)})
                                                  (not= :cutoff vector-rule)
                                                  (assoc :vector-selection vector-rule
                                                         :vector-k         vector-k)
                                                  (and vector-k match-metric-columns?)
                                                  (assoc :candidate-k column-match-candidate-k)
                                                  use-curated?
                                                  (assoc-in [:filters :curated] true)
                                                  weights
                                                  (assoc :weights weights)
                                                  search-engine
                                                  (assoc :search-engine (name search-engine))
                                                  (seq created-by)
                                                  (assoc-in [:filters :creator-id] (set created-by))
                                                  collection-id
                                                  (assoc-in [:filters :collection-id] collection-id)))
                                search-context (cond-> search-context
                                                 telemetry-caller (assoc :telemetry-caller telemetry-caller))
                                _              (log/infof "[METABOT-SEARCH] Search context models: %s"
                                                          (:models search-context))
                                ;; No :limit/:offset in the per-query context — ranked-results returns the
                                ;; full ranked pool; the fused ranking is paginated once, below. Applying
                                ;; offset per query before fusion would page the offset-N tail of each
                                ;; ranking, which is not the tail of the fused ranking.
                                ranked         (search/ranked-results
                                                (cond-> search-context
                                                  engines (assoc :on-engine #(swap! engines conj (name %)))))]
                            (log/infof "[METABOT-SEARCH] Query returned entity types: %s"
                                       (frequencies (map :model ranked)))
                            {:ranked ranked, :engine (:search-engine search-context)}))
        ;; Takes `[search-engine queries]` groups and returns, per group with queries, its outcomes. The searches of
        ;; every group share one fan-out, so the groups run at the same time within the same turns, and a call costs
        ;; about its slowest search rather than the sum of each group's.
        ranked-groups   (fn [groups]
                          (let [searches (for [[group [search-engine queries]] (map-indexed vector groups)
                                               :when (seq queries)
                                               :let  [folded  (search.engine/disjunction search-engine queries)
                                                      ;; An engine may fold the queries into one search; a failure
                                                      ;; is then charged to every query that search held.
                                                      covered (if (= 1 (count folded)) [queries] (map vector queries))]
                                               [search-string held] (map vector folded covered)]
                                           {:group group, :search [search-engine search-string], :queries held})
                                outcomes (run-searches telemetry-caller ranked-fn (map :search searches) search-models)]
                            (->> (map vector searches outcomes)
                                 (partition-by (comp :group first))
                                 (mapv (partial mapv (fn [[{:keys [queries]} outcome]]
                                                       (assoc outcome :queries queries)))))))
        ;; NOTE: if we add more semantic engines, e.g. 3rd party vector dbs, we'll need to make this more maintainable
        semantic?       #{:search.engine/semantic}
        semantic-engine (u/seek semantic? (search.engine/active-engines))
        fallback-engine (when semantic-engine
                          (search.engine/fallback-engine semantic-engine))
        engine-outcomes (cond
                          ;; A pure listing over the filters: one search with no search string.
                          (and filters-only?
                               (empty? terms)
                               (empty? phrases))
                          [[(with-search-turn telemetry-caller nil search-models #(ranked-fn nil nil))]]

                          ;; Perform semantic and non-semantic search respectively, then fuse results.
                          semantic-engine
                          ;; The semantic group comes first: fusion breaks ties by the order of the groups.
                          (ranked-groups [[semantic-engine phrases]
                                          [fallback-engine terms]])

                          ;; Search for all the terms on equal footing, using the default engine.
                          :else
                          (ranked-groups [[nil (distinct (concat terms phrases))]]))
        outcomes        (apply concat engine-outcomes)
        page-engines    (into #{} (keep :engine) outcomes)
        failed          (filter :error outcomes)
        _               (when (seq failed)
                          (when (or (not partial-results?) (every? :error outcomes))
                            (throw (:error (first failed))))
                          (doseq [{:keys [error]} failed]
                            (log/error error "[METABOT-SEARCH] A search query failed; returning the other queries' results")))
        ;; Strong and weak hits are fused apart, so a weak hit a boost lifts above strong ones in its own list cannot
        ;; change their order: the page is the strong ranking, then the weak one. A hit is weak only when every search
        ;; that found it marked it weak, since a keyword search that also found one makes it a real match.
        fuse            (fn [keep-row? & more-lists]
                          (reciprocal-rank-fusion
                           (concat (for [engine-outcome engine-outcomes]
                                     (reciprocal-rank-fusion
                                      (keep #(some->> (:ranked %) (filter keep-row?) seq) engine-outcome) 60 max))
                                   more-lists)))
        ;; Only this match looks at the extra candidates.
        column-matches  (when match-metric-columns?
                          (->> (fuse (constantly true))
                               (metrics-with-named-column terms)
                               (map #(dissoc % :weak_match :extra_candidate))))
        strong          (fuse (complement :weak_match) column-matches)
        strong-ids      (into #{} (map search-result-id) strong)
        ;; A hit strong for another query is left out before fusing, so it takes no place in the weak ranking.
        weak            (fuse #(and (:weak_match %)
                                    (not (:extra_candidate %))
                                    (not (strong-ids (search-result-id %)))))
        ;; Filter before paging and counting, so a page still fills and `:total` counts only hits that are kept.
        [strong weak]   (cond->> [strong weak]
                          true                                 (remove-destination-database-cards
                                                                (comp card-search-models :model))
                          skip-native-models-without-metadata? remove-native-models-without-metadata
                          skip-unviewable-models?              remove-unviewable-models)
        fused-ranked    (cond->> (concat strong weak)
                          (seq first-database-ids) (in-databases-first first-database-ids))
        ;; Paginate and hydrate the fused ranking exactly once. `search-results` slices to
        ;; [offset, offset+limit), so only the returned page is hydrated.
        page-ctx        (assoc (search/search-context (merge restrictions {:search-string   nil
                                                                           :models          search-models
                                                                           :current-user-id api/*current-user-id*
                                                                           :is-superuser?   api/*is-superuser?*
                                                                           :offset-int      (or offset 0)
                                                                           :limit-int       limit}))
                               :telemetry-caller telemetry-caller
                               :telemetry-query-length (reduce max 0 (map count (concat terms phrases)))
                               :telemetry-engine (case (count page-engines)
                                                   0 :unknown
                                                   1 (first page-engines)
                                                   :mixed))
        {:keys [data total]}
        (search/search-results page-ctx search/model-set (vec fused-ranked))
        ;; Live document validation can remove stale and unreadable hits from the ranked page.
        visible         (search/with-stage page-ctx :enrich
                          #(->> data
                                mark-synced-collections
                                (map postprocess-search-result)
                                enrich-with-collection-descriptions
                                enrich-with-database-engines
                                enrich-with-portable-entity-ids
                                enrich-with-metric-sources
                                ((if include-metric-columns? enrich-with-metric-columns identity))
                                enrich-with-measure-segment-base-tables
                                (validate-and-enrich-documents (boolean archived))
                                vec))
        strong-total    (count strong)]
    (vary-meta visible merge
               (cond-> {:total          total
                        :strong-total   strong-total
                        :failed-queries (into [] (comp (mapcat :queries) (distinct)) failed)}
                 debug? (assoc :search-debug {:engines          (vec @engines)
                                              :vector_selection vector-rule
                                              :vector_k         vector-k
                                              :candidates       total
                                              :close_candidates strong-total
                                              :page_candidates  (count data)
                                              :visible          (count visible)
                                              :beyond_page      (max 0 (- total (or offset 0) (count data)))})))))

(defn- table-refs->results
  [ids]
  (when (seq ids)
    ;; only surface tables the current user can read — a curated entry may point at one they can't access
    (for [t (mi/readable (metabot.db/table-summaries ids))]
      {:id              (:id t)
       :type            "table"
       :name            (:name t)
       :display_name    (:display_name t)
       :database_id     (:db_id t)
       :database_schema (:schema t)
       :description     (:description t)})))

(defn- card-refs->results
  "Build post-processed search-result records for card-backed refs (`{:id .. :type \"model\"|\"metric\"|\"question\"}`).
  Emits one record per distinct card id, carrying the card's *current* type — so the same card registered
  under two (possibly stale) type strings collapses to a single record rather than duplicating."
  [refs]
  (let [ids       (distinct (map :id refs))
        ;; only surface cards the current user can read (collection perms) — see table-refs->results
        id->card  (when (seq ids)
                    (u/index-by :id (mi/readable (metabot.db/card-search-rows ids))))
        coll-ids  (->> (vals id->card) (keep :collection_id) distinct)
        id->coll  (when (seq coll-ids)
                    (u/index-by :id (metabot.db/collection-summaries coll-ids)))
        ;; verified is already a set (t2/select-fn-set), possibly nil when there were no ids
        verified  (when (and (seq ids) (contains? (collections.curation/official-signals) :verified))
                    (queries.core/verified-item-ids ids "card"))]
    (for [id ids
          :let [c (id->card id)]
          :when c]
      (let [coll (get id->coll (:collection_id c))]
        {:id          id
         ;; the Card's *current* type, not the caller's ref type — a stale index hit kept across a
         ;; metric<->model relabel must not describe the entity with its old shape. Card's :type is a
         ;; keyword; emit the agent-facing string so downstream string checks and entity-class still match.
         :type        (some-> (:type c) name)
         :name        (:name c)
         :description (:description c)
         :database_id (:database_id c)
         :verified    (contains? verified id)
         :collection  (when coll (select-keys coll [:id :name :authority_level]))}))))

(defn- measure-segment-refs->results
  "Build search-result records for measure/segment refs (`{:id .. :type \"measure\"|\"segment\"}`),
  carrying parent-table context (database + base table). Only surfaces those whose parent Table the
  current user can read (perms delegate to the table)."
  [refs]
  (when (seq refs)
    (let [by-type (group-by :type refs)
          fetch   (fn [db-fn ids]
                    (when-let [ids (not-empty (distinct ids))]
                      (mi/readable (db-fn ids))))
          rows    (concat (map #(assoc % :type "measure") (fetch metabot.db/measures (map :id (get by-type "measure"))))
                          (map #(assoc % :type "segment") (fetch metabot.db/segments (map :id (get by-type "segment")))))
          tbl-ids (not-empty (distinct (keep :table_id rows)))
          id->tbl (when tbl-ids
                    (u/index-by :id (metabot.db/table-schema-rows tbl-ids)))]
      (for [{:keys [id type name description table_id entity_id]} rows
            :let [t (get id->tbl table_id)]]
        (cond-> {:id id :type type :name name :description description}
          ;; the measure/segment's NanoID — used in a [measure|segment, {}, <id>] clause the way a metric
          ;; uses its portable_entity_id (carded types get theirs in enrich-with-portable-entity-ids).
          entity_id (assoc :portable_entity_id entity_id)
          t         (assoc :database_id       (:db_id t)
                           :base_table_id      (:id t)
                           :base_table_name    (:name t)
                           :base_table_schema  (:schema t)))))))

(defn ref-model->entity-type
  "Normalize an entity ref's `:model` string to the agent-facing entity type: plain cards are
  `\"question\"` everywhere the agent sees them (`read_resource` URIs, search results)."
  [model]
  (if (= model "card") "question" model))

(defn entity-refs->search-results
  "Hydrate semantic-layer entity refs into the enriched search-result shape that
  [[metabase.metabot.tools.shared.llm-shape/search-results->xml]] and the `search` tool consume.

  `refs` is a seq of `{:model <entity-type> :id <id>}` where `<entity-type>` is `\"table\"`, `\"model\"`,
  `\"metric\"`, `\"question\"`, `\"measure\"`, or `\"segment\"` (the names the agent uses with
  `read_resource`); `\"card\"` is accepted and normalized to `\"question\"`.
  Returns records carrying `:portable_entity_id`, `:database_name`, fully-qualified names, metric/measure/
  segment base tables, etc. — everything the LLM needs to build a query without an extra round-trip.
  Refs whose entity no longer exists are dropped, and so are cards on a routed destination database."
  [refs]
  (let [by-model  (group-by (comp ref-model->entity-type :model) refs)
        table-ids (distinct (map :id (get by-model "table")))
        card-refs (for [m ["model" "metric" "question"], r (get by-model m)] {:id (:id r) :type m})
        ms-refs   (for [m ["measure" "segment"], r (get by-model m)] {:id (:id r) :type m})
        [cards]   (remove-destination-database-cards (comp card-types :type)
                                                     [(card-refs->results (distinct card-refs))])]
    (->> (concat (table-refs->results table-ids)
                 cards
                 (measure-segment-refs->results (distinct ms-refs)))
         enrich-with-collection-descriptions
         enrich-with-database-engines
         enrich-with-portable-entity-ids
         enrich-with-metric-sources
         enrich-with-measure-segment-base-tables
         remove-unreadable-transforms)))

(def ^:private default-search-limit 10)
(def ^:private max-search-limit 50)

(defn- search-restrictions
  "What narrowed a search beyond its queries, as sentences for the model."
  [default-types {:keys [metabot profile-id]} {:keys [entity_types]}]
  (cond-> []
    (and (seq entity_types) (not-every? (set entity_types) default-types))
    (conj (str "Only these entity types were searched: " (str/join ", " (sort (set entity_types)))
               ". If other types could match, add them to `entity_types`."))

    (curation/curated-search? metabot profile-id)
    (conj "This Metabot searches only curated content.")

    (confined-collection-id metabot profile-id)
    (conj "This Metabot searches only inside its own collection.")))

(defn- mentioned-databases-note
  "A sentence for the model on how `results` relate to the databases the user mentioned, `database-ids`."
  [database-ids results]
  (str "The user mentioned " (u/format-plural (count database-ids) "database") " "
       (str/join ", " (sort database-ids))
       (if (some #(contains? database-ids (:database_id %)) results)
         ", so its results come first. Use a result of another database only if none of them fits."
         ", but no result is in it. Use a result of another database only if it fits the request.")))

(def ^:private tell-user-step
  "What the model does when the retry of a search finds nothing either."
  "tell the user instead of searching again.")

(defn- format-search-output
  "Format search results as an LLM-ready string. `limit` is the page size the search asked for, `restrictions` are the
  [[search-restrictions]] that explain an empty result, `first-database-ids` are the databases ranked first because
  the user mentioned them, and `nothing-fits-step` is what to do when the retry finds nothing either."
  [results limit restrictions first-database-ids nothing-fits-step]
  (let [{:keys [total strong-total failed-queries]} (meta results)
        results-xml    (llm-shape/search-results->xml results)
        shown          (count results)
        weak-count     (count (filter :weak_match results))
        ;; Live validation can drop rows after pagination. The ranked counts still include them.
        shortened?     (and total (< shown (min limit total)))
        more?          (and total (< limit total))
        candidate-hint (cond
                         (and strong-total (< limit strong-total))
                         (if (< limit max-search-limit)
                           (str "Raise `limit` (max " max-search-limit ") to check more close candidates.")
                           "More close candidates were retrieved. Use a more specific query to narrow the search.")

                         (and shortened? more?)
                         (if (< limit max-search-limit)
                           (str "Raise `limit` (max " max-search-limit ") to check the remaining candidates.")
                           "More candidates were retrieved. Use a more specific query to narrow the search."))]
    (te/lines
     "<result>"
     results-xml
     ""
     (cond
       (and more? shortened?)
       (str "Showing " shown " of " total " retrieved candidates.")

       candidate-hint
       (str "Results on this page: " shown)

       (and more? strong-total)
       (str "Showing " shown " of " total " retrieved results ("
            strong-total " " (u/format-plural strong-total "close match" "close matches") ").")

       :else
       (str "Total results: " shown))
     (when (pos? shown) candidate-hint)
     (when (seq first-database-ids)
       (mentioned-databases-note first-database-ids results))
     (when (seq failed-queries)
       (str "The search failed for " (str/join ", " (map #(str "\"" (llm-shape/escape-xml %) "\"") failed-queries))
            ", so these results may be incomplete. "
            "If what you need isn't listed, tell the user the search was incomplete."))
     (when (< 0 weak-count shown)
       (str "Results marked weak_match=\"true\" are only loosely related by meaning to the semantic queries. "
            "Check their names and descriptions before using one."))
     (when (and (pos? shown) (= weak-count shown))
       ["<no-close-matches>"
        restrictions
        (str "None of these results is close in meaning to the semantic queries. They are the nearest ones found. "
             "Use one only if its name or description fits the request. Otherwise retry once with shorter "
             "`keyword_queries`: one or two words each, with synonyms as separate entries. If that also finds "
             "nothing suitable, " nothing-fits-step)
        "</no-close-matches>"])
     (when (empty? results)
       ["<no-results>"
        restrictions
        (or candidate-hint
            (str "Retry once with shorter `keyword_queries`: one or two words each, with synonyms as separate entries. "
                 "If that also finds nothing, " nothing-fits-step))
        "</no-results>"])
     "</result>")))

;; Field-level descriptions surface to the model as JSON-Schema `description`s on the
;; tool's input parameters (via `malli.json-schema` in `metabase.metabot.self.claude`).
;; This is where per-parameter guidance lives; cross-tool search *strategy* (navigate
;; first, drill instead of re-searching, one search per concept) lives in the system
;; prompt's discovery section, not here.
(def ^:private semantic-query-desc
  (str "A natural-language description of what you're looking for, matched by vector similarity. "
       "Prefer one focused query that captures the user's intent; add another only to cover a "
       "genuinely different facet of the request, not a reworded synonym."))

(def ^:private keyword-query-desc
  (str "A distinctive keyword matched against names and descriptions via full-text search. "
       "Pass a few distinct terms or synonyms from the request, each a whole name or phrase, "
       "not the words of one name split apart."))

(def ^:private entity-types-desc
  "Restrict results to these entity types. Omit to search across all types this tool supports.")

(def ^:private limit-desc
  (str "Maximum number of results (default " default-search-limit ", max " max-search-limit "). "
       "Use a larger value (20–50) for broad or generic queries; keep the default for narrow, specific ones."))

(defn- search-result->item
  "Trim a search result to the fields the chain-of-thought results card renders.
  `:display` (a question's viz type) and `:moderated_status` let the client pick the
  exact entity icon, matching the app's search/command-palette icons.
  `:table_id` is the base table of a measure or segment, which the client needs to link to it."
  [r]
  (-> (select-keys r [:id :type :name :display_name :database_id :database_schema :database_name :weak_match])
      (m/assoc-some :display (some-> (:display r) name)
                    :moderated_status (:moderated_status r)
                    :table_id (when (#{"measure" "segment"} (:type r)) (:base_table_id r))
                    :collection (some-> (:collection r) (select-keys [:id :name])))))

(defn- browse-instead-step
  [& uri-text]
  {:uses #{"read_resource"}
   :text (apply str "Find the data with `read_resource` instead: " uri-text)})

(mr/def ::search-scope
  "What a search reaches: the collection or database it is limited to, if any. `curated-only` is true when the
  search is limited to curated content but `read_resource` is not, as in the profiles exempt from curation."
  [:map {:closed true}
   [:collection-id [:maybe :int]]
   [:database-id   [:maybe :int]]
   [:curated-only :boolean]])

(defn search-scope
  "The [[::search-scope]] of a search for the Metabot row `metabot`.
  `profile-id` names the profile the search runs under, and `database-id`, unless nil, is the database it is limited
  to."
  [metabot profile-id database-id]
  {:collection-id (confined-collection-id metabot profile-id)
   :database-id   database-id
   :curated-only  (and (curation/curated-search? metabot profile-id)
                       (not (shared/curated-only?)))})

(defn browse-steps
  "The recovery steps that find with `read_resource` what a search over a [[::search-scope]] could have found.
  They browse only what the search was limited to, so a `curated-only` scope gets none."
  [{:keys [collection-id database-id curated-only]}]
  (cond
    curated-only
    []

    collection-id
    [(browse-instead-step "read `metabase://collection/" collection-id "/items`.")]

    database-id
    [(browse-instead-step "read `metabase://database/" database-id "/tables` and `metabase://database/"
                          database-id "/models`.")]

    :else
    [(browse-instead-step "read `metabase://collections` for metrics, models, questions and "
                          "dashboards, or `metabase://databases`, then `metabase://database/{id}/tables`, "
                          "for tables.")]))

(def ^:private no-retry-step
  {:uses #{"search"}
   :text (str "Do not call `search` again in this turn. If you cannot find the data another way, "
              "tell the user that search is unavailable right now.")})

(tools/defrecoverable search-failed!
  "No search index can serve the query: the search threw an error that `search/index-not-found?` accepts.

  Every failure gets [[no-retry-step]], because each retry uses an iteration and logs a stack trace."
  {:payload     ::search-scope
   :status-code 503}
  [scope]
  {:message  "Search failed."
   :recovery (conj (browse-steps scope) no-retry-step)})

(defn- do-search
  [default-types search-opts {:keys [semantic_queries keyword_queries entity_types limit] :as args}]
  (let [limit        (min max-search-limit (or limit default-search-limit))
        opts         (merge {:semantic-queries semantic_queries
                             :term-queries     keyword_queries
                             :entity-types     (or (seq entity_types) (vec default-types))
                             :limit            limit
                             :partial-results? true
                             :telemetry-caller :metabot}
                            search-opts)
        results      (try
                       (search opts)
                       (catch Exception e
                         ;; A missing index is recoverable: the agent can find the data without search, or tell
                         ;; the user that search failed. `read_resource` does not use the search index. Any other
                         ;; failure is not planned for, so it stays `:internal`.
                         (when-not (search/index-not-found? e)
                           (throw e))
                         ;; The runtime logs a recoverable error at debug level, without its cause.
                         (log/error e "Metabot search failed")
                         (search-failed! (search-scope (:metabot opts) (:profile-id opts) (:database-id opts)))))
        restrictions (search-restrictions default-types search-opts args)
        failed-queries (:failed-queries (meta results))]
    (with-meta {:output            (format-search-output results limit restrictions (:first-database-ids opts)
                                                         (:nothing-fits-step opts tell-user-step))
                :structured-output (cond-> {:result-type :search
                                            :data        results
                                            :total_count (count results)}
                                     (empty? results) (assoc :empty_reason (cond
                                                                             (seq failed-queries) "incomplete"
                                                                             (seq restrictions)  "restricted"
                                                                             :else               "no_match")))
                :data-parts        [(streaming/search-results-part
                                     {:total_count (count results)
                                      :results     (mapv search-result->item results)})]}
               {:failed-queries failed-queries})))

(def ^:private semantic-queries-schema
  [:sequential {:max           max-queries-per-list
                :error/message (str "must be an array of at most " max-queries-per-list " strings")}
   [:string {:description semantic-query-desc}]])

(def ^:private keyword-queries-schema
  [:sequential {:max           max-queries-per-list
                :error/message (str "must be an array of at most " max-queries-per-list " strings")}
   [:string {:description keyword-query-desc}]])

(defn- entity-types-schema
  [& types]
  [:maybe [:sequential {:error/message "must be an array of supported entity type strings"}
           (into [:enum {:description entity-types-desc}] types)]])

(def ^:private limit-schema
  [:maybe [:int {:min 1 :max max-search-limit :description limit-desc}]])

(def ^:private general-entity-types
  "The entity types the general and NLQ search tools accept."
  (sorted-set "dashboard"
              "document"
              "measure"
              "metric"
              "model"
              "question"
              "segment"
              "table"))

(def ^:private search-schema
  [:map {:closed true}
   [:semantic_queries {:optional true :feature :semantic-search} semantic-queries-schema]
   [:keyword_queries {:optional true} keyword-queries-schema]
   [:entity_types {:optional true} (apply entity-types-schema general-entity-types)]
   [:limit {:optional true} limit-schema]])

(defn- search-display
  [{:keys [keyword_queries semantic_queries]}]
  (let [query-lists  [keyword_queries semantic_queries]
        well-formed? (every? #(or (nil? %) (sequential? %)) query-lists)
        queries      (when well-formed?
                       (->> (apply concat query-lists)
                            (filter string?)
                            distinct))]
    (when (seq queries)
      ;; just the object (the queries) — the client wraps it in the verb + tense
      ;; ("Searching for …" while active, "Searched for …" once finished)
      (str/join ", " queries))))

(tools/defrecoverable missing-query!
  "A search needs at least one query and no blank entries."
  {:payload [:map {:closed true}]}
  [_]
  {:message "Provide at least one query. Every query must be non-blank."
   :recovery [{:uses #{"search"}
               :text (str "Remove blank entries from every query list, then call `search` again "
                          "with non-blank queries in `keyword_queries`.")}]})

(tools/defrecoverable unavailable-database!
  "The database for this SQL search does not exist or the user cannot read it."
  {:payload [:map {:closed true} [:database-id :int]]}
  [{:keys [database-id]}]
  {:message (str "Database " database-id
                 " was not found. It may not exist, or you may not have access to it.")
   :recovery [{:uses #{}
               :text "Use the database currently selected in the SQL editor."}
              {:uses #{"read_resource"}
               :text "Call `read_resource` with `metabase://databases` to find an accessible database ID."}]})

(defn- check-search-database!
  [database-id]
  (when-not (and (pos-int? database-id)
                 (when-let [database (metabot.db/database-summary database-id)]
                   (mi/can-read? (t2/hydrate database :can_read))))
    (unavailable-database! {:database-id database-id})))

(defn- readable-mentioned-database-ids
  "The set of ids of the databases that the user `@`-mentioned and can read, from the agent memory in `memory-atom`."
  [memory-atom]
  (when-let [database-ids (not-empty (shared/mentioned-database-ids memory-atom))]
    (into #{} (map :id) (mi/readable (metabot.db/database-read-rows database-ids)))))

(defrecord SearchTool [description args default-types search-opts]
  tools/Tool
  (declaration [_]
    {:name "search"
     :description description
     :args args
     :scope scope/agent-search
     :metabot/title-fn search-display})
  (handle [_ {:keys [database_id semantic_queries keyword_queries] :as args} {:keys [metabot memory-atom]}]
    (search/with-operation :metabot
      (fn []
        (let [queries (concat semantic_queries keyword_queries)]
          (when (or (empty? queries) (some str/blank? queries))
            (missing-query! {})))
        (when (contains? args :database_id)
          (check-search-database! database_id))
        (do-search default-types
                   (cond-> (assoc search-opts :metabot metabot)
                     (contains? args :database_id)
                     (assoc :database-id database_id)

                     (:mentioned-databases-first? search-opts)
                     (assoc :first-database-ids (readable-mentioned-database-ids memory-atom)))
                   args)))))

(def ^:private result-rules
  "How to use search results."
  (str "Results are ranked, best first. Check that a result fits the request (description, fields) before you use "
       "it. Prefer verified or curated dashboards, questions and metrics; treat models as a fallback. Only a result "
       "with `can_write=true` can be a place to save to."))

(def search-tool
  "The general `search` tool."
  (->SearchTool
   (str "Find tables, models, metrics, measures, segments, dashboards, documents, and saved questions by topic "
        "across the instance. Use it when you don't know where something lives; once you have a hit, pass its `uri` "
        "to read_resource rather than searching the same concept again.\n\n"
        result-rules)
   search-schema general-entity-types {}))

(def ^:private sql-search-schema
  [:map {:closed true}
   [:semantic_queries {:optional true :feature :semantic-search} semantic-queries-schema]
   [:keyword_queries {:optional true} keyword-queries-schema]
   [:database_id [:int {:description "ID of the database to search — use the database currently selected in the SQL editor."}]]
   [:entity_types {:optional true} (entity-types-schema "table" "model")]
   [:limit {:optional true} limit-schema]])

(def sql-search-tool
  "The SQL `search` tool."
  (->SearchTool
   (str "Find SQL-queryable data sources (tables and models) within a specific database by topic.\n\n"
        "Results are ranked, best first. Check the fields of a result before you use it.")
   sql-search-schema (sorted-set "model" "table") {}))

(def ^:private nlq-search-schema
  [:map {:closed true}
   [:semantic_queries {:optional true :feature :semantic-search} semantic-queries-schema]
   [:keyword_queries {:optional true} keyword-queries-schema]
   [:entity_types {:optional true} (apply entity-types-schema general-entity-types)]
   [:limit {:optional true} limit-schema]])

(def nlq-search-tool
  "The NLQ `search` tool."
  (->SearchTool
   (str "Find NLQ-queryable data sources by topic, or find dashboards and documents as save destinations.\n\n"
        result-rules)
   nlq-search-schema ["metric" "measure" "segment" "model" "question" "table"] {:profile-id "nlq"}))

(def ^:private document-entity-types
  "The entity types the document search tool accepts."
  (sorted-set "metric" "model"))

(def ^:private document-search-schema
  [:map {:closed true}
   [:semantic_queries {:optional true :feature :semantic-search} semantic-queries-schema]
   [:keyword_queries {:optional true} keyword-queries-schema]
   [:entity_types {:optional true} (apply entity-types-schema document-entity-types)]
   [:limit {:optional true} limit-schema]])

(def ^:private document-nothing-fits-step
  "The document profile must return a chart, and nobody reads a reply, so the model goes on with a table."
  (str "find a table instead of searching again: read `metabase://databases`, then `metabase://database/{id}/tables`, "
       "with `read_resource`, and chart the table that fits."))

(def document-search-tool
  "The `search` tool of the document profile. It finds metrics and models in the Metabot's collection, or
  in the whole instance when the Metabot has no collection. It leaves out native models with no stored result
  metadata, because their columns are unknown, and models whose data the user may not view. A metric hit lists the
  columns of its base table when the user may query that table, so that the model can tell metrics on similar tables
  apart, and a metric on a table with a column named as a keyword query ranks as a close match. The results on a
  database that the user `@`-mentioned come first."
  (->SearchTool
   (str "Find the metrics and models to chart, by topic. Results are ranked by relevance. Read the columns of a hit "
        "with `read_resource` on its `uri`, then chart it.")
   document-search-schema document-entity-types {:profile-id                           "document-generate-content"
                                                 :skip-native-models-without-metadata? true
                                                 :skip-unviewable-models?              true
                                                 :mentioned-databases-first?           true
                                                 :include-metric-columns?              true
                                                 :match-metric-columns?                true
                                                 :nothing-fits-step                    document-nothing-fits-step}))
