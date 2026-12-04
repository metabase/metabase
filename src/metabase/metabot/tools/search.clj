(ns metabase.metabot.tools.search
  "Search tool wrappers for Metabot v3."
  (:require
   [clojure.string :as str]
   [malli.util :as mut]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.collections.models.collection :as collection]
   [metabase.global-system.system :as system]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.search-models :as metabot.search-models]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as metabot.tools.u]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Semaphore TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private metabot-search-models
  (sorted-set "card" "collection" "dashboard" "database" "dataset" "document"
              "measure" "metric" "segment" "table" "transform"))

(defn- postprocess-search-result
  "Transform a single search result to match the appropriate entity-specific schema."
  [{:keys [verified moderated_status collection collection_authority_level curated data_layer can_write]
    :as result}]
  (let [model (:model result)
        verified? (or (boolean verified) (= moderated_status "verified"))
        ;; `collection_authority_level` is the only authority signal every model carries: on a card /
        ;; dashboard / document row it's the *parent* collection's level, and on a collection row it's
        ;; the collection's own. Don't read `official_collection` (cards and dashboards define it, but
        ;; collections and documents don't) and don't read the nested `:collection` map either —
        ;; `search.impl/serialize` overwrites that with the *effective parent* for collection rows, so
        ;; it answers a different question and arrives keywordized. `name` because the index column is
        ;; a string but the hydrated parent is a keyword.
        authority-level (some-> collection_authority_level name)
        official? (= "official" authority-level)
        collection-info (select-keys collection [:id :name :authority_level])
        common-fields {:id                  (:id result)
                       :type                (metabot.search-models/search-model->entity-type model)
                       :name                (:name result)
                       :description         (:description result)
                       :updated_at          (:updated_at result)
                       :created_at          (:created_at result)
                       :official_collection official?
                       :verified            verified?}]
    (case model
      "database"
      common-fields

      "collection"
      ;; A collection has no database/base-table; surface its own curation level and parent location.
      ;; `:is_container true` marks it (like dashboards) as a thing the LLM drills *into* rather than
      ;; queries directly. For a collection row `authority-level` is the collection's own level, so
      ;; here `:official` means "this collection is official" rather than "it sits in one".
      ;;
      ;; The set of container types also lives in `llm-shape/container-type?`, which decides the
      ;; rendered `is_container` attribute — add a new container type to both or neither.
      (-> common-fields
          (merge {:official        official?
                  :is_container    true})
          (m/assoc-some :authority_level authority-level
                        :location        (:location result)))

      "table"
      ;; Curation signals beyond verified, so the LLM can see *why* content is curated:
      ;; `:curated` is the precomputed rollup (appdb/semantic engines only), `:data_layer` is
      ;; table-only. assoc-some (here and in the dashboard/metric branches) keeps them off results
      ;; that don't carry them (e.g. the in-place fallback).
      (-> common-fields
          (merge {:name            (:table_name result)
                  :display_name    (:name result)
                  :database_id     (:database_id result)
                  :database_schema (:table_schema result)
                  :official        official?})
          ;; A *published* table lives in a collection — often a library one (the table spec joins
          ;; Collection on `is_published`). Carry it like any other collection-bearing result so the
          ;; table picks up `collection_path` and `library_member`.
          ;;
          ;; Both halves of the test earn their keep. A table published at the *root* has no
          ;; collection row, and the spec coalesces a display name for it, which makes
          ;; `search.impl/serialize` stamp the id as the string "root" — feeding that to a numeric
          ;; `:id [:in ...]` lookup downstream fails the whole search. And an *unpublished* table can
          ;; still carry a stale numeric `collection_id`, but its collection join is gated on
          ;; `is_published`, so the name comes back nil and we must not claim it lives there.
          (m/assoc-some :curated curated
                        :data_layer data_layer
                        :collection (when (and (int? (:id collection)) (:name collection))
                                      collection-info)))

      "dashboard"
      (-> common-fields
          (merge {:verified     verified?
                  :official     official?
                  :collection   collection-info
                  :is_container true})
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
          (m/assoc-some :curated                 curated
                        :base_table_display_name (:table_display_name result)))

      "transform"
      (merge common-fields
             {:database_id (:database_id result)})

      ;; Questions, metrics, and datasets
      (-> common-fields
          (merge {:database_id (:database_id result)
                  :official    official?
                  :collection  collection-info})
          (m/assoc-some :curated curated
                        :display (:display result)
                        :moderated_status moderated_status)))))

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

(defn- collection-result?
  "Whether a postprocessed result represents a collection itself (vs. an item *in* a collection)."
  [r]
  (= "collection" (:type r)))

(defn- result-collection-id
  "The collection id this result lives in (or, for collection results, the collection's own id).

  Only real numeric ids: `search.impl/serialize` uses the string \"root\" to mean \"published at the
  root\", and every caller here feeds this straight into a numeric `:id [:in ...]` lookup."
  [r]
  (let [id (if (collection-result? r) (:id r) (get-in r [:collection :id]))]
    (when (int? id) id)))

(defn- ancestor-ids
  "The ids in a Collection :location string like \"/12/34/\", or nil when there is none."
  [location]
  (some-> location collection/location-path->ids))

(defn- readable-collection-ids
  "The ids of the Collection `rows` the current user can read."
  [rows]
  (into #{} (map :id) (mi/readable rows)))

(defn- without-unreadable-collection
  "`result` without its nested `:collection` when the current user can't read that collection.
  A table, and so a measure or segment bound to it, is reachable through data permissions, which say nothing about
  the collection it is published in.
  The nested map carries the collection's name, and [[enrich-with-collection-descriptions]] may have added its
  description."
  [readable-ids result]
  (let [cid (result-collection-id result)]
    (cond-> result
      (and cid (not (collection-result? result)) (not (readable-ids cid)))
      (dissoc :collection))))

(defn- remove-unreadable-collections
  "Drop the nested `:collection` from each result whose collection the current user can't read."
  [results]
  (let [ids          (->> results (remove collection-result?) (keep result-collection-id) distinct)
        readable-ids (if (seq ids)
                       (readable-collection-ids (metabot.db/collection-path-rows ids))
                       #{})]
    (mapv (partial without-unreadable-collection readable-ids) results)))

(defn- enrich-with-collection-paths
  "Stamp each collection-bearing result with :collection_path and :library_member (boolean, gated by the
   :library premium feature).

   :collection_path is the slash-joined chain of ancestor names ending in the name of the collection the result
   lives in (e.g. \"Marketing/Q4 Reports/Email\"). A collection result lives in its parent, so its path ends
   with the parent's name, and a top-level collection gets none.

   :library_member is true when the result's top-level (root) collection is a library-type
   collection. Published tables have a collection too, so they route through here like anything else.
   A table's `data_layer` plays no part: upgraded instances put nearly every visible table on `:final`."
  [results]
  (let [direct-ids   (->> results (keep result-collection-id) distinct)
        ;; Bulk-fetch direct collections (with their effective location, which elides ancestors
        ;; the current user can't read) so we can chase ancestors permission-safely.
        direct-rows  (when (seq direct-ids)
                       (metabot.db/collection-path-rows-with-effective-location direct-ids))
        id->eff-loc  (u/index-by :id :effective_location direct-rows)
        ;; Chase ancestors from the *raw* location so library-member detection (which reads the
        ;; root's :type, not its name) still works even when the root isn't readable. Only the
        ;; ancestor delta needs fetching — direct collections are already in hand.
        ancestor-delta   (->> direct-rows
                              (mapcat (comp ancestor-ids :location))
                              (remove (set direct-ids))
                              distinct)
        ancestor-rows    (when (seq ancestor-delta)
                           (metabot.db/collection-path-rows ancestor-delta))
        id->row      (u/index-by :id (concat direct-rows ancestor-rows))
        ;; A table (and so a measure/segment bound to it) is reachable through *data* permissions,
        ;; which say nothing about its collection. Everything name-shaped is gated on reading that
        ;; collection; only the root's `:type` survives below, per the disclosure note there.
        readable-ids (readable-collection-ids direct-rows)
        ;; The names from the top of the readable chain down to `coll-id`, or down to its parent when
        ;; `include-self?` is false. Only readable ancestors (from :effective_location) contribute names,
        ;; so we never leak the name of a collection the user can't see.
        path-of      (fn [coll-id include-self?]
                       (when-let [{:keys [name]} (and (readable-ids coll-id) (get id->row coll-id))]
                         (let [ancestor-names (->> (ancestor-ids (get id->eff-loc coll-id))
                                                   (keep #(get-in id->row [% :name])))]
                           (not-empty (str/join "/" (cond-> (vec ancestor-names)
                                                      include-self? (conj name)))))))
        library?     (premium-features/has-feature? :library)
        ;; A collection's root is its top-level ancestor, or itself when it's already top-level.
        ;; NOTE: the root is chased from the *raw* location, not `:effective_location`, so for a
        ;; readable item whose root ancestor is unreadable, `library_member` reflects that hidden
        ;; root's *type*. This is an accepted disclosure: it leaks one bit (library-type or not)
        ;; of type metadata about an already-visible item, never a name, and the flag is a
        ;; curation signal that must stay accurate even when the root isn't directly readable.
        root-type-of (fn [coll-id]
                       (let [root-id (or (first (ancestor-ids (get-in id->row [coll-id :location])))
                                         coll-id)]
                         (get-in id->row [root-id :type])))
        ;; A result is a library member when its root collection is a library type. Reuse the
        ;; canonical set the `:library` search scorer keys off of (see
        ;; `metabase.search.scoring/library-score-expr`) so the flag can't drift from the ranking.
        library-of   (fn [coll-id]
                       (boolean (and library?
                                     coll-id
                                     (collection/library-collection-types (root-type-of coll-id)))))]
    (mapv (fn [r]
            (let [cid  (result-collection-id r)
                  path (when cid (path-of cid (not (collection-result? r))))]
              (cond-> (without-unreadable-collection readable-ids r)
                path (assoc :collection_path path)
                ;; Only expose the premium `:library_member` signal when the feature is on, leaving the
                ;; key absent otherwise so external /v1/search consumers see a consistent shape.
                (and library? cid) (assoc :library_member (library-of cid)))))
          results)))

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
  Requires `:database_name` to already be set on each result, by [[enrich-with-database-engines]].

  Also attach the binding table's collection when the table is published, so [[enrich-with-collection-paths]] can
  mark a measure or segment of a Library table as `library_member`, as it does the table.
  This is wider than `search.scoring/library-score-expr`, which scores measures and segments 0 because their spec
  sets `:collection-id false`. The flag tells the agent whether it can trust the content, and the binding table
  settles that.
  The collection is attached only when the user can read the table."
  [results]
  (let [table-ids            (->> results
                                  (filter (comp #{"measure" "segment"} :type))
                                  (keep :base_table_id)
                                  distinct)
        table-id->collection (when (seq table-ids)
                               (into {}
                                     (keep (fn [{:keys [id collection_id is_published]}]
                                             (when (and is_published collection_id)
                                               [id {:id collection_id}])))
                                     (mi/readable (metabot.db/table-summaries-with-publication table-ids))))]
    (mapv (fn [{:keys [type database_name base_table_id base_table_schema base_table_name] :as r}]
            (if (#{"measure" "segment"} type)
              (cond-> r
                (and database_name base_table_name)
                (assoc :base_table_portable_fk [database_name base_table_schema base_table_name])

                (get table-id->collection base_table_id)
                (assoc :collection (get table-id->collection base_table_id)))
              r))
          results)))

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

(defn- search-result-id
  "Generate a unique identifier for a search result based on its id and model."
  [search-result]
  ((juxt :id :model) search-result))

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
  "Turns for running a search, as `{:permits semaphore, :wait-ms ms}`.
  Each search holds an app-DB connection, so one limit shared by every call keeps concurrent Metabot searches from
  taking the whole pool. A search waits at most `:wait-ms` for a turn, the app-DB pool's checkout timeout."
  (system/mutable-component-handle ::search-turns
                                   (constantly {:permits (Semaphore. max-concurrent-searches true)
                                                :wait-ms 30000})))

(defn- with-search-turn
  "Call `thunk` while holding a turn from [[search-turns]], or throw if none frees up in time."
  [thunk]
  (let [{:keys [^Semaphore permits wait-ms]} @search-turns]
    (if (.tryAcquire permits wait-ms TimeUnit/MILLISECONDS)
      (try
        (thunk)
        (finally
          (.release permits)))
      (throw (ex-info "Too many searches are running; try again shortly." {:status-code 503})))))

(defn- run-searches
  "Execute multiple search queries in parallel, at most [[max-concurrent-searches]] at a time across every call.
  Returns one `{:ranked results}` per query, in order, or `{:error e}` for a query whose search threw or never got a
  turn, so one failed query doesn't discard the others' results."
  [search-fn search-engine all-queries]
  (let [attempt (fn [query]
                  (try
                    {:ranked (with-search-turn #(search-fn query search-engine))}
                    (catch Exception e
                      {:error e})))
        queries (vec all-queries)]
    ;; Zero queries case is handled nicely by the >1 branch
    (if (= 1 (count queries))
      [(attempt (first queries))]
      ;; A few workers take the call's queries in turn, so a call with many queries waits for at most that many turns
      ;; at once. The turns are handed out in order of asking, so a later call's search gets the next free turn
      ;; instead of waiting for this call's whole backlog.
      (let [results (object-array (count queries))
            next-i  (atom -1)
            work    (fn []
                      (loop []
                        (let [i (swap! next-i inc)]
                          (when (< i (count queries))
                            (aset results i (attempt (nth queries i)))
                            (recur)))))]
        (run! deref (mapv (fn [_] (future (work)))
                          (range (min max-concurrent-searches (count queries)))))
        (vec results)))))

;; The search tools' NLQ variants pass `profile-id` "nlq", so their searches are confined whichever profile offers them.
;; Other tools see the profile's own id, so every profile that offers the NLQ variants is listed here.
(def ^:private confining-profile-ids
  #{"embedding_next" "nlq"})

(defn confined-collection-id
  "The collection that discovery for `metabot` must stay inside, or nil.
  A confined metabot (embedded, or on a profile offering the NLQ search tools) searches only its own collection.
  Takes `profile-id` as a string or a keyword."
  [metabot profile-id]
  (when (or (= (:entity_id metabot) metabot.config/embedded-metabot-id)
            (confining-profile-ids (some-> profile-id name)))
    (:collection_id metabot)))

(def max-queries-per-list
  "Cap on keyword queries, and on semantic queries, per search. Each runs as its own search of the full ranked pool,
  concurrently."
  10)

(defn- scoped-collection-id
  "The collection a search is limited to. A confined metabot (embedded, or the nlq profile) keeps every search
  inside its configured collection: a caller-supplied collection narrows the scope only when it is the configured
  one or lies beneath it, and is ignored otherwise. Unconfined, the caller's collection applies as given."
  [caller-id configured-id]
  (cond
    (nil? configured-id)        caller-id
    (nil? caller-id)            configured-id
    (= caller-id configured-id) caller-id

    (some-> (:location (metabot.db/collection caller-id))
            (str/includes? (str "/" configured-id "/")))
    caller-id

    :else
    (do (log/infof "[METABOT-SEARCH] Collection %s is outside the configured collection %s; searching %s"
                   caller-id configured-id configured-id)
        configured-id)))

(defn search
  "Search for data sources (tables, models, cards, dashboards, metrics, measures, segments, transforms) in Metabase.
  Abstracted from the API endpoint logic.

  Optional filter keys threaded straight into the search context: `created-by` (set of user ids),
  `archived`, `collection-id` (numeric, scopes to the collection subtree; see [[scoped-collection-id]]
  for how it combines with a confined metabot's own collection), `offset`. `filters-only?` makes a call with no queries run a single
  nil-query search — a pure listing over the active filters — instead of returning nothing.
  `partial-results?` keeps the other queries' results when a query's search fails, unless every
  search failed; without it, any failure fails the call.

  Each query fetches its full ranked pool (`ranked-results`), the pools are fused by rank, and the
  fused ranking is paginated (`offset`/`limit`) exactly once (`search-results`) — so paging a
  multi-query search is coherent. The result carries the size of the fused, deduped match set as
  `:total` metadata, and the queries whose search failed as `:failed-queries`.
  Throws a 400 when `term-queries` or `semantic-queries` holds more than [[max-queries-per-list]] distinct queries."
  [{:keys [term-queries semantic-queries database-id created-at last-edited-at
           entity-types limit metabot profile-id weights
           created-by archived collection-id offset filters-only? partial-results?]}]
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
        ;; The tool schema caps the lists too; this also covers callers that skip it, such as the Agent API.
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
        use-verified?   (:use_verified_content metabot)
        ;; The confined collection is a containment boundary, not a default. A caller-supplied collection-id
        ;; (the v2 search tool fills it from a request filter) can narrow the search within it but never widen it.
        ;; Unconfined, the caller's collection-id applies.
        ;; Measures and segments belong to a table, not a collection, so a search scoped to a collection
        ;; never returns them, even though the search tools list them as entity types.
        collection-id   (scoped-collection-id collection-id (confined-collection-id metabot profile-id))
        limit           (or limit 50)
        ;; the user's data lens, computed once for every context built below
        lens            {:is-impersonated-user? (perms/impersonated-user?)
                         :is-sandboxed-user?    (perms/sandboxed-user?)
                         :is-routed-user?       (perms/routed-user?)}
        ranked-fn       (fn [search-string search-engine]
                          (let [search-context (search/search-context
                                                (cond-> (merge
                                                         lens
                                                         {:search-string                       search-string
                                                          :models                              search-models
                                                          :table-db-id                         database-id
                                                          :created-at                          created-at
                                                          :last-edited-at                      last-edited-at
                                                          :current-user-id                     api/*current-user-id*
                                                          :is-superuser?                       api/*is-superuser?*
                                                          :filter-items-in-personal-collection "exclude-others"
                                                          :context                             :metabot
                                                          :archived                            (boolean archived)})
                                                  use-verified?
                                                  (assoc :curated true)
                                                  weights
                                                  (assoc :weights weights)
                                                  search-engine
                                                  (assoc :search-engine (name search-engine))
                                                  (seq created-by)
                                                  (assoc :created-by (set created-by))
                                                  collection-id
                                                  (assoc :collection collection-id)))
                                _              (log/infof "[METABOT-SEARCH] Search context models: %s"
                                                          (:models search-context))
                                ;; No :limit/:offset in the per-query context — ranked-results returns the
                                ;; full ranked pool; the fused ranking is paginated once, below. Applying
                                ;; offset per query before fusion would page the offset-N tail of each
                                ;; ranking, which is not the tail of the fused ranking.
                                ranked         (search/ranked-results search-context)]
                            (log/infof "[METABOT-SEARCH] Query returned entity types: %s"
                                       (frequencies (map :model ranked)))
                            ranked))
        ranked-fn*      (fn [search-engine queries]
                          (let [searches (search.engine/disjunction search-engine queries)
                                ;; An engine may fold the queries into one search; a failure is then charged to
                                ;; every query that search held.
                                covered  (if (= 1 (count searches)) [queries] (map vector queries))]
                            (mapv #(assoc %1 :queries %2) (run-searches ranked-fn search-engine searches) covered)))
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
                          [[{:ranked (with-search-turn #(ranked-fn nil nil))}]]

                          ;; Perform semantic and non-semantic search respectively, then fuse results.
                          semantic-engine
                          (into []
                                (keep (fn [[engine queries]] (when (seq queries) (ranked-fn* engine queries))))
                                {semantic-engine phrases
                                 fallback-engine terms})

                          ;; Search for all the terms on equal footing, using the default engine.
                          :else
                          [(ranked-fn* nil (distinct (concat terms phrases)))])
        outcomes        (apply concat engine-outcomes)
        failed          (filter :error outcomes)
        _               (when (seq failed)
                          (when (or (not partial-results?) (every? :error outcomes))
                            (throw (:error (first failed))))
                          (doseq [{:keys [error]} failed]
                            (log/error error "[METABOT-SEARCH] A search query failed; returning the other queries' results")))
        fused-ranked    (reciprocal-rank-fusion
                         (for [engine-outcome engine-outcomes]
                           ;; Within one engine, an entity keeps its best rank across the queries, so a long
                           ;; document that matches every query doesn't outrank the entity one query found first.
                           (reciprocal-rank-fusion (keep :ranked engine-outcome) 60 max)))
        ;; Paginate and hydrate the fused ranking exactly once. `search-results` slices to
        ;; [offset, offset+limit) and reports `:total` as the size of the full fused set — so the
        ;; total is knowable even under multi-query fusion, and only the returned page is hydrated.
        {:keys [data total]} (search/search-results
                              (search/search-context (merge lens
                                                            {:search-string      nil
                                                             :models             search-models
                                                             :current-user-id    api/*current-user-id*
                                                             :is-superuser?      api/*is-superuser?*
                                                             :offset             (or offset 0)
                                                             :limit              limit}))
                              search/model-set
                              (vec fused-ranked))]
    ;; validate-and-enrich-documents drops stale/unreadable document hits and attaches live write
    ;; permission. Transforms need no such post-filter: they are :visibility :superuser in search, so
    ;; a non-superuser never has one in results to begin with.
    (-> (->> data
             (map postprocess-search-result)
             enrich-with-collection-descriptions
             enrich-with-database-engines
             enrich-with-portable-entity-ids
             enrich-with-metric-sources
             enrich-with-measure-segment-base-tables
             ;; after base tables: that step resolves a measure/segment's binding collection
             remove-unreadable-collections
             (validate-and-enrich-documents (boolean archived)))
        (vary-meta assoc
                   :total total
                   :failed-queries (into [] (comp (mapcat :queries) (distinct)) failed)))))

;; TODO (Chris 2026-09-30) -- Two search entry points have diverged. [[search]] is the multi-query search (term and
;; semantic queries, fused by rank, paginated) behind MCP v2's `search` tool and `/v1/search`. [[search-by-query]] is
;; the single-query search the Metabot tools use, which pins one engine per call and enriches results further. We may
;; want to consolidate them once it's clear which shape both callers should share.
(defn search-by-query
  "The Metabot search tools' search: one query, run on one engine, with results shaped and enriched for the model.

  Runs on `engine`, by default the keyword engine.
  Takes either `query`, a plain string such as a natural-language description for the semantic engine, or
  `search-expr`, a structured keyword query (see `metabase.search.query-expr`).
  Engines that compile a structured query match on it, and the others match its leaves as a plain string.
  Set `vector-only?` to ask the semantic engine for meaning alone, and `max-semantic-distance` to override its cutoff.

  The result carries the size of the whole match set as `:total` metadata, so the caller can tell that `limit`
  cut it short. `:collection-id` metadata is the collection the search ran in, after [[scoped-collection-id]]."
  [{:keys [query search-expr engine vector-only? max-semantic-distance database-id collection-id created-at
           last-edited-at entity-types limit metabot profile-id weights]}]
  (log/infof "[METABOT-SEARCH] Starting search with params: %s"
             {:database-id  database-id
              :entity-types entity-types
              :limit        limit
              :metabot-id   (:entity_id metabot)
              :profile-id   profile-id
              :weights      weights})
  (let [search-models  (if (seq entity-types)
                         (set (distinct (keep metabot.search-models/entity-type->search-model entity-types)))
                         metabot-search-models)
        _              (log/infof "[METABOT-SEARCH] Converted entity-types %s to search-models %s" entity-types search-models)
        use-verified?  (:use_verified_content metabot)
        ;; A caller-supplied collection narrows a confined metabot's search but never widens it.
        collection-id  (scoped-collection-id collection-id (confined-collection-id metabot profile-id))
        limit          (or limit 50)
        picked-engine  (or engine (search.engine/keyword-engine))
        search-context (search/search-context
                        (cond-> {:search-string                       (if search-expr
                                                                        (search/query-expr-search-string search-expr)
                                                                        query)
                                 :models                              search-models
                                 :search-engine                       (name picked-engine)
                                 :table-db-id                         database-id
                                 :created-at                          created-at
                                 :last-edited-at                      last-edited-at
                                 :current-user-id                     api/*current-user-id*
                                 :is-impersonated-user?               (perms/impersonated-user?)
                                 :is-sandboxed-user?                  (perms/sandboxed-user?)
                                 :is-routed-user?                     (perms/routed-user?)
                                 :is-superuser?                       api/*is-superuser?*
                                 :filter-items-in-personal-collection "exclude-others"
                                 :context                             :metabot
                                 :archived                            false
                                 :limit                               limit
                                 :offset                              0}
                          weights               (assoc :weights weights)
                          use-verified?         (assoc :curated true)
                          collection-id         (assoc :collection collection-id)
                          search-expr           (assoc :search-expr search-expr)
                          vector-only?          (assoc :vector-only? true)
                          max-semantic-distance (assoc :max-semantic-distance max-semantic-distance)))
        found          (with-search-turn #(search/search search-context))
        {:keys [data total]} found]
    (log/info "[METABOT-SEARCH] Search finished" {:engine       picked-engine
                                                  :query-shape  (if search-expr :expression :string)
                                                  :result-count (count data)
                                                  :entity-types (frequencies (map :model data))})
    (-> (->> data
             (take limit)
             (map postprocess-search-result)
             enrich-with-collection-descriptions
             enrich-with-database-engines
             enrich-with-portable-entity-ids
             enrich-with-metric-sources
             enrich-with-measure-segment-base-tables
             ;; after base tables: that step resolves a measure/segment's binding collection
             enrich-with-collection-paths
             (validate-and-enrich-documents false)
             remove-unreadable-transforms)
        (with-meta (m/assoc-some {:total total}
                                 :collection-id collection-id)))))

(defn- table-refs->results
  [ids]
  (when (seq ids)
    ;; only surface tables the current user can read — a curated entry may point at one they can't access
    (for [t (mi/readable (metabot.db/table-summaries-with-publication ids))]
      (cond-> {:id              (:id t)
               :type            "table"
               :name            (:name t)
               :display_name    (:display_name t)
               :database_id     (:db_id t)
               :database_schema (:schema t)
               :description     (:description t)}
        ;; Carry the collection so `enrich-with-collection-paths` reaches these too — otherwise the
        ;; same library table reports `library_member` true through `search` and false through this
        ;; path. Gated on `is_published` for the same reason the search path is: an unpublished table
        ;; can still hold a stale `collection_id` it isn't really published into.
        (and (:is_published t) (:collection_id t))
        (assoc :collection {:id (:collection_id t)})))))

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
        verified  (when (seq ids)
                    (metabot.db/verified-item-ids ids "card"))]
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
  [[metabase.metabot.tools.shared.llm-shape/search-result->xml]] and the `search` tool consume.

  `refs` is a seq of `{:model <entity-type> :id <id>}` where `<entity-type>` is `\"table\"`, `\"model\"`,
  `\"metric\"`, `\"question\"`, `\"measure\"`, or `\"segment\"` (the names the agent uses with
  `read_resource`); `\"card\"` is accepted and normalized to `\"question\"`.
  Returns records carrying `:portable_entity_id`, `:database_name`, fully-qualified names, metric/measure/
  segment base tables, etc. — everything the LLM needs to build a query without an extra round-trip.
  Refs whose entity no longer exists are dropped."
  [refs]
  (let [by-model  (group-by (comp ref-model->entity-type :model) refs)
        table-ids (distinct (map :id (get by-model "table")))
        card-refs (for [m ["model" "metric" "question"], r (get by-model m)] {:id (:id r) :type m})
        ms-refs   (for [m ["measure" "segment"], r (get by-model m)] {:id (:id r) :type m})]
    ;; Same enrichment chain as [[search]] minus `remove-unreadable-transforms`, which can't fire —
    ;; there is no transform branch above, so a transform ref never reaches here. The collection-path
    ;; step does run: both paths render through
    ;; [[metabase.metabot.tools.shared.llm-shape/search-result->xml]], and omitting it would drop
    ;; `is_library_member` — which the result instructions call the strongest curation signal — from
    ;; exactly the entities most likely to have it.
    (->> (concat (table-refs->results table-ids)
                 (card-refs->results (distinct card-refs))
                 (measure-segment-refs->results (distinct ms-refs)))
         enrich-with-collection-descriptions
         enrich-with-database-engines
         enrich-with-portable-entity-ids
         enrich-with-metric-sources
         enrich-with-measure-segment-base-tables
         ;; after base tables: that step resolves a measure/segment's binding collection
         enrich-with-collection-paths)))

(def ^:private default-search-limit 25)
(def ^:private max-search-limit 50)

(def ^:private databaseless-types
  "Entity types that don't belong to a database, so a `database_id` filter leaves them out."
  #{"collection" "dashboard" "document"})

(defn- search-restrictions
  "What narrowed a search beyond its queries, as sentences for the model. `searched-collection-id` is the collection
  the search actually ran in, which differs from the caller's `collection_id` when a confined Metabot ignored it."
  [default-types {:keys [metabot profile-id]} {:keys [entity_types collection_id database_id]} searched-collection-id]
  ;; A tool whose defaults reach no databaseless type, the SQL tool, requires its database, so naming it would only
  ;; suggest leaving out an argument the tool cannot run without.
  (let [optional-db? (some databaseless-types default-types)
        left-out     (filter databaseless-types (sort (set (or (seq entity_types) default-types))))]
    (cond-> []
      (and (seq entity_types) (not-every? (set entity_types) default-types))
      (conj (str "Only these entity types were searched: " (str/join ", " (sort (set entity_types)))
                 ". If other types could match, add them to `entity_types`."))

      (and database_id optional-db?)
      (conj (str "Only database " database_id " was searched"
                 (when (seq left-out)
                   (str ", so "
                        (let [plurals (map #(str % "s") left-out)]
                          (if (next plurals)
                            (str (str/join ", " (butlast plurals)) " and " (last plurals))
                            (first plurals)))
                        " were left out"))
                 ". To search everywhere, leave out `database_id`."))

      (and collection_id (= collection_id searched-collection-id))
      (conj (str "Only collection " collection_id " and the collections inside it were searched. "
                 "To search everywhere, leave out `collection_id`."))

      (:use_verified_content metabot)
      (conj "This Metabot searches only curated content, such as verified items and items in official collections.")

      (confined-collection-id metabot profile-id)
      (conj "This Metabot searches only inside its own collection."))))

(defn- format-search-output
  "Format search results as an LLM-ready string, one XML element per result.
  `limit` is the page size the search asked for, and `restrictions` are the [[search-restrictions]] that explain an
  empty result."
  [query results limit restrictions]
  (let [results-xml (str/join "\n" (map llm-shape/search-result->xml results))
        {:keys [total]} (meta results)]
    (te/lines
     (str "<results query=\"" (llm-shape/escape-xml query)
          "\" total=\"" (count results) "\">")
     results-xml
     "</results>"
     ;; Search caps the ranked pool, so the total is a lower bound.
     (when (and total (< limit total))
       (str "Showing " (count results) " of at least " total " results. "
            "To see more, raise `limit` (max " max-search-limit ") or make the query more specific."))
     (when (empty? results)
       ["<no-results>"
        restrictions
        (str "Retry once with a shorter `query`: one or two distinctive words, or a synonym. "
             "If that also finds nothing, tell the user instead of searching again.")
        "</no-results>"])
     "<instructions>"
     instructions/search-result-instructions "</instructions>")))

;; Field-level descriptions surface to the model as JSON-Schema `description`s on the tool's input parameters, through
;; `metabase.metabot.self.schema/tool-function` for every provider. Each matcher's `query` describes itself, through
;; its own `:json-schema`; see [[matchers]].

(def ^:private entity-types-desc
  "Restrict results to these entity types. Omit to search across all types this tool supports.")

(def ^:private limit-desc
  (str "Maximum number of results (default " default-search-limit ", max " max-search-limit ")."))

(defn- entity-types-schema
  [& types]
  [:maybe [:sequential {:error/message "must be an array of supported entity type strings"}
           (into [:enum {:description entity-types-desc}] types)]])

(def ^:private limit-schema
  [:maybe [:int {:min 1 :max max-search-limit :description limit-desc}]])

(defn- search-result->item
  "Trim a search result to the fields the chain-of-thought results card renders.
  `:display` (a question's viz type) and `:moderated_status` let the client pick the
  exact entity icon, matching the app's search/command-palette icons.
  `:table_id` is the base table of a measure or segment, which the client needs to link to it."
  [r]
  (-> (select-keys r [:id :type :name :display_name :database_id :database_schema :database_name])
      (m/assoc-some :display (some-> (:display r) name)
                    :moderated_status (:moderated_status r)
                    :table_id (when (#{"measure" "segment"} (:type r)) (:base_table_id r))
                    :collection (some-> (:collection r) (select-keys [:id :name])))))

(defn- browse-instead-step
  [& uri-text]
  {:uses #{"read_resource"}
   :text (apply str "Find the data with `read_resource` instead: " uri-text)})

(mr/def ::search-scope
  "What a search reaches: the collection or database it is limited to, if any. `verified-only` is true when the
  search is limited to verified content but `read_resource` is not, as in the profiles exempt from curation."
  [:map {:closed true}
   [:collection-id [:maybe :int]]
   [:database-id   [:maybe :int]]
   [:verified-only :boolean]
   [:tables?       {:optional true} :boolean]])

(defn search-scope
  "The [[::search-scope]] of a search for the Metabot row `metabot`.
  `profile-id` names the profile the search runs under, and `database-id`, unless nil, is the database it is limited
  to.
  `collection-id`, unless nil, is the collection the caller asked for; it narrows the scope as [[scoped-collection-id]]
  allows.
  `entity-types`, unless nil, are the types the search looked for. `tables?` records whether a collection-scoped
  search could have found a table: only with the `:library` feature, and only in the Library or its data
  collection, where published tables live. A Metabot confined to a collection browses only its own, so it never
  gets `tables?`."
  ([metabot profile-id database-id]
   (search-scope metabot profile-id database-id nil))
  ([metabot profile-id database-id collection-id]
   (search-scope metabot profile-id database-id collection-id nil))
  ([metabot profile-id database-id collection-id entity-types]
   (let [confined-id (confined-collection-id metabot profile-id)
         scoped-id   (scoped-collection-id collection-id confined-id)]
     (cond-> {:collection-id scoped-id
              :database-id   database-id
              :verified-only (and (boolean (:use_verified_content metabot))
                                  (not (shared/curated-only?)))}
       (and (seq entity-types) (nil? confined-id))
       (assoc :tables? (and (contains? (set entity-types) "table")
                            (some? scoped-id)
                            (premium-features/has-feature? :library)
                            (contains? #{collection/library-collection-type collection/library-data-collection-type}
                                       (:type (first (metabot.db/collection-path-rows [scoped-id]))))))))))

(defn- table-browse-uri
  "Where `read_resource` lists the tables of database `database-id`, or all databases when it is nil."
  [database-id]
  (if database-id
    (str "`metabase://database/" database-id "/tables`")
    "`metabase://databases`, then `metabase://database/{id}/tables`"))

(defn browse-steps
  "The recovery steps that find with `read_resource` what a search over a [[::search-scope]] could have found.
  They browse only what the search was limited to, so a `verified-only` scope gets none."
  [{:keys [collection-id database-id verified-only tables?]}]
  (cond
    verified-only
    []

    ;; A collection's items never list tables, though a collection-scoped search can match a published one.
    (and collection-id tables?)
    [(browse-instead-step "read `metabase://collection/" collection-id "/items`, and "
                          (table-browse-uri database-id) " for tables.")]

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
  {:uses #{}
   :text (str "Do not call the search tools again in this turn. If you cannot find the data another way, "
              "tell the user that search is unavailable right now.")})

(tools/defrecoverable search-failed!
  "No search index can serve the query: the search threw an error that `search/index-not-found?` accepts.

  Every failure gets [[no-retry-step]], because each retry uses an iteration and logs a stack trace.
  The browse steps come from `scope`; an empty scope, when the failure left none to build, gets no browse steps."
  {:payload [:or ::search-scope [:map {:closed true}]]}
  [scope]
  {:message  "Search failed."
   :recovery (conj (if (seq scope) (browse-steps scope) []) no-retry-step)})

(defn- failed-search-scope
  "The [[search-scope]] to recover from a failed search with, or an empty map when building it fails too."
  [metabot profile-id database-id collection-id entity-types]
  ;; Building the scope can read the app DB, which may be why the search failed.
  (try
    (search-scope metabot profile-id database-id collection-id entity-types)
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (log/warn e "Could not work out where a failed Metabot search could browse instead")
      {})))

(tools/defrecoverable semantic-search-failed!
  "The semantic engine failed, for `semantic_search`. A vector-only search doesn't fall back to a keyword engine, so the
  model is pointed at the keyword search tool instead.

  This is recoverable for any failure inside the semantic engine, not only a missing index, on purpose. For every other
  caller the engine absorbs those failures by falling back to keyword search, and the profiles that must end each turn
  with a tool call would otherwise end on the first embedding or pgvector outage while a keyword tool still works."
  {:payload [:map {:closed true}]}
  [_]
  {:message  "Semantic search isn't working right now."
   :recovery [{:uses #{"fulltext_search"}
               :text "Use `fulltext_search` instead, with the likely words."}
              {:uses #{"substring_search"}
               :text "Use `substring_search` instead, with the likely words."}
              {:uses #{}
               :text "Do not call `semantic_search` again in this turn."}]})

(tools/defrecoverable query-too-large!
  "A structured query has more leaves than [[metabase.search.query-expr/max-leaves]] allows."
  {:payload [:map {:closed true} [:message :string]]}
  [{:keys [message]}]
  {:message  message
   :recovery []})

(tools/defrecoverable query-matches-nothing!
  "Full-text search drops some terms of a structured query entirely, because they normalize to nothing."
  {:payload [:map {:closed true} [:terms [:sequential :string]]]}
  [{:keys [terms]}]
  {:message  (str (str/join ", " (map #(str "`" % "`") terms))
                  " can't match anything: full-text search drops very common words such as `the` and `and`.")
   :recovery [{:uses #{"fulltext_search"}
               :text "Remove it, or use a more specific word, then call `fulltext_search` again."}]})

(tools/defrecoverable query-matches-everything!
  "A structured query can't restrict the full-text index, because a `not` inside an `or` excludes one thing from
  everything else."
  {:payload [:map {:closed true}]}
  [_]
  {:message  "This query would match almost everything: a `not` inside an `or` excludes one thing from everything else."
   :recovery [{:uses #{"fulltext_search"}
               :text (str "Put each `not` inside an `and` with a term that has to match, then call `fulltext_search` "
                          "again.")}]})

(defn- do-search
  [default-types search-opts {:keys [query entity_types limit collection_id] :as args}]
  (let [limit        (min max-search-limit (or limit default-search-limit))
        opts         (merge {:query        (when (string? query) query)
                             :entity-types (or (seq entity_types) (vec default-types))
                             :limit        limit}
                            search-opts
                            (when collection_id
                              {:collection-id collection_id}))
        results      (try
                       (search-by-query opts)
                       (catch InterruptedException e
                         (throw e))
                       (catch Exception e
                         ;; Two failures are recoverable. A failed `semantic_search` names the keyword tool to use
                         ;; instead (see [[semantic-search-failed!]]). A missing index leaves the agent
                         ;; `read_resource`, which does not use the index, or telling the user that search failed.
                         ;; Any other failure is not planned for, so it stays `:internal`.
                         (let [semantic? (and (:vector-only? search-opts)
                                              (= :semantic-search-error (:type (ex-data e))))]
                           (when-not (or semantic? (search/index-not-found? e))
                             (throw e))
                           ;; The runtime logs a recoverable error at debug level, without its cause, so log it here.
                           (log/error e "Metabot search failed")
                           (if semantic?
                             (semantic-search-failed! {})
                             (search-failed! (failed-search-scope (:metabot opts) (:profile-id opts)
                                                                  (:database-id opts) collection_id
                                                                  (:entity-types opts)))))))
        restrictions (search-restrictions default-types search-opts args (:collection-id (meta results)))]
    {:output (format-search-output (if (string? query) query (json/encode query)) results limit restrictions)
     :structured-output (cond-> {:result-type :search
                                 :data results
                                 :total_count (count results)}
                          (empty? results) (assoc :empty_reason (if (seq restrictions) "restricted" "no_match")))
     :data-parts [(streaming/search-results-part
                   {:total_count (count results)
                    :results (mapv search-result->item results)})]}))

;;; ------------------------------------------------ The search tools ------------------------------------------------
;;
;; One tool per matcher, named for how it matches, because a query is written for a matcher: `cust` is a good
;; substring query and a useless full-text one. `semantic_search` matches meaning. `fulltext_search` (app-db on
;; Postgres) and `substring_search` (in-place, or app-db on H2, MySQL or MariaDB) take a structured query whose schema lists only the
;; operators that engine runs, so nothing the model can send is silently reinterpreted. Each tool is offered only while
;; its engine serves this instance (`:metabot/available?`), and each profile gets variants that carry its own entity
;; types and scope arguments.

(defn- semantic-available? [_ctx] (= :ok (search.engine/engine-status :search.engine/semantic)))

(defn- keyword-flavour?
  "An availability check: whether the keyword engine matches the way `flavour` names."
  [flavour]
  (fn [_ctx] (= flavour (search.engine/keyword-flavour))))

(defn- semantic-unavailable-note
  "What the prompt says about `semantic_search` when it isn't offered, as text safe to show any user.
  It names the kind of thing that is missing, never configuration details."
  [_ctx]
  {:purpose    "finds data by what it means, even when its name and description use different words"
   :missing    "matching by meaning, so synonyms and paraphrases only match when they share words"
   :reason     (if (= :unsupported (search.engine/engine-status :search.engine/semantic))
                 "semantic search isn't available on this instance"
                 "semantic search isn't set up on this instance")
   :workaround "search for the likely words, and give synonyms as `or` alternatives where the search tool allows"})

(def ^:private semantic-query-description
  (str "What you're looking for, described in plain words. Write a short description of the data, not keywords or "
       "operators."))

;; One `:re` checks both that the query is a string and that it isn't blank, so a bad value gets one error message
;; rather than the two that `ms/NonBlankString` gives.
(def ^:private semantic-query-schema
  [:re {:description   semantic-query-description
        :error/message "should be a non-blank string"
        :json-schema   {:type "string", :minLength 1, :description semantic-query-description}}
   #"\S"])

(defn- keyword-query-schema
  [ops description]
  (mut/update-properties (search/query-expr-schema ops)
                         (fn [props]
                           (-> props
                               (assoc :description description)
                               ;; `:json-schema` replaces malli's rendering, `:description` included.
                               (update-in [:json-schema :description] #(str description " " %))))))

(def ^:private fulltext-query-schema
  (keyword-query-schema
   #{"and" "or" "not" "phrase" "prefix"}
   (str "The words to match: one term, or a tree of `and`, `or` and `not` nodes over terms, `phrase`s and "
        "`prefix`es. Every arg of an `and` must match the same item. Use `or` only for other words for the same "
        "idea, never to join different ideas. Terms match whole words after stemming, so `orders` finds `order` but "
        "`cust` finds nothing unless it is a `prefix`. Very common words such as `the` match nothing.")))

(def ^:private substring-query-schema
  (keyword-query-schema
   #{"or"}
   (str "Text to find in names and descriptions: one term, or an `or` of terms of which any may match. A term "
        "matches anywhere inside a word, so `cust` finds `customers`.")))

;; Metabot reads a short ranked list and pairs it with keyword search, so it casts a wider net than the semantic
;; engine's default cutoff and leaves precision to ranking.
(def ^:private metabot-max-semantic-distance 0.8)

(def ^:private matchers
  "How each matcher runs and how it is offered, keyed by matcher.
  Each entry holds the tool name, a function returning the engine to pin, the `query` schema and the availability
  check.
  Optional keys: `:expr?` when `query` is a structured query, `:validate-tsquery?` to check it on Postgres,
  `:vector-only?` and `:max-semantic-distance` for the semantic engine, and `:unavailable-note` for the prompt."
  {:semantic      {:tool-name             "semantic_search"
                   :engine                (constantly :search.engine/semantic)
                   :vector-only?          true
                   :max-semantic-distance metabot-max-semantic-distance
                   :query-schema          semantic-query-schema
                   :available?            semantic-available?
                   :unavailable-note      semantic-unavailable-note}
   :fulltext      {:tool-name         "fulltext_search"
                   :engine            search.engine/keyword-engine
                   :expr?             true
                   :validate-tsquery? true
                   :query-schema      fulltext-query-schema
                   :available?        (keyword-flavour? :fulltext)}
   :substring     {:tool-name    "substring_search"
                   :engine       search.engine/keyword-engine
                   :expr?        true
                   :query-schema substring-query-schema
                   :available?   (keyword-flavour? :substring)}})

(def ^:private general-entity-types
  "The entity types the general and NLQ search tools accept."
  (sorted-set "collection"
              "dashboard"
              "document"
              "measure"
              "metric"
              "model"
              "question"
              "segment"
              "table"))

(def ^:private profiles
  "Each profile's variant: the entity types it searches by default, and the extra search options it sets.
  The entity types each variant accepts are in its schema; see [[tool-schema]]."
  {:general {:default-types general-entity-types}
   :sql     {:default-types (sorted-set "model" "table")}
   :nlq     {:default-types (sorted-set "collection" "measure" "metric" "model" "question" "segment" "table")
             :opts          {:profile-id "nlq"}}})

(defn- tool-schema
  [profile query-schema]
  (case profile
    (:general :nlq) [:map {:closed true}
                     [:query                          query-schema]
                     [:entity_types  {:optional true} (apply entity-types-schema general-entity-types)]
                     [:database_id   {:optional true} [:maybe :int]]
                     [:collection_id {:optional true} [:maybe ms/PositiveInt]]
                     [:limit         {:optional true} limit-schema]]
    :sql            [:map {:closed true}
                     [:query                         query-schema]
                     [:database_id                   :int]
                     [:entity_types {:optional true} (entity-types-schema "table" "model")]
                     [:limit        {:optional true} limit-schema]]))

(defn- check-keyword-query!
  "Reject a structured query the engine would run in a way the model didn't mean: too many leaves, and on Postgres,
  leaves that normalize to nothing or a query that can't restrict the index.
  A query that can't be checked is let through."
  [{:keys [validate-tsquery?]} expr]
  (when-let [message (search/query-expr-limit-error expr)]
    (query-too-large! {:message message}))
  (when-let [{:keys [empty-leaves unrestricted?]}
             (when validate-tsquery?
               (try
                 (search/query-expr-problems expr)
                 (catch InterruptedException e
                   (throw e))
                 (catch Exception e
                   ;; The search runs the same tsquery on the same database, which reports its own failure.
                   (log/warn e "Could not check a full-text query; running it unchecked")
                   nil)))]
    (when (seq empty-leaves)
      (query-matches-nothing! {:terms (vec empty-leaves)}))
    (when unrestricted?
      (query-matches-everything! {}))))

(defn- search-display
  [{:keys [query]}]
  ;; just the object (the query) — the client wraps it in the verb + tense
  ;; ("Searching for …" while active, "Searched for …" once finished). The title runs before argument
  ;; validation, so a malformed query yields no title rather than an error.
  (cond
    (string? query) (not-empty query)
    (map? query)    (u/ignore-exceptions (not-empty (search/query-expr-search-string query)))))

(tools/defrecoverable unavailable-database!
  "The database for this SQL search does not exist or the user cannot read it."
  {:payload [:map {:closed true} [:database-id :int]]}
  [{:keys [database-id]}]
  {:message (str "Database " database-id
                 " was not found. It may not exist, or you may not have access to it.")
   :recovery [{:uses #{}
               :text "In the SQL editor, use the database currently selected there. Elsewhere, leave out `database_id`."}
              {:uses #{"read_resource"}
               :text "Call `read_resource` with `metabase://databases` to find an accessible database ID."}]})

(defn- check-search-database!
  [database-id]
  (when-not (and (pos-int? database-id)
                 (when-let [database (metabot.db/database-summary database-id)]
                   (mi/can-read? (t2/hydrate database :can_read))))
    (unavailable-database! {:database-id database-id})))

(defrecord SearchTool [profile matcher description]
  tools/Tool
  (declaration [_]
    (let [{:keys [tool-name query-schema available? unavailable-note]} (matchers matcher)]
      (cond-> {:name                tool-name
               :description         description
               :args                (tool-schema profile query-schema)
               :scope               scope/agent-search
               :metabot/title-fn    search-display
               :metabot/available?  available?
               :metabot/replaces    #{"search"}}
        unavailable-note (assoc :metabot/unavailable-note unavailable-note))))
  (handle [_ {:keys [database_id query] :as args} {:keys [metabot]}]
    (let [{:keys [default-types opts]} (profiles profile)
          {:keys [engine expr?] :as m}  (matchers matcher)]
      (when (some? database_id)
        (check-search-database! database_id))
      (when expr?
        (check-keyword-query! m query))
      (do-search default-types
                 (cond-> (merge opts
                                (select-keys m [:vector-only? :max-semantic-distance])
                                {:metabot metabot, :engine (engine)})
                   expr?               (assoc :search-expr query)
                   (some? database_id) (assoc :database-id database_id))
                 args))))

;;; general profiles (internal, Slackbot, Explorations)

(def ^:private general-entity-types-sentence
  "The general tools' sentence naming what they search."
  "Searches tables, models, metrics, measures, segments, dashboards, documents, saved questions, and collections.")

(def semantic-search-tool
  "The `semantic_search` tool for the general profiles."
  (->SearchTool
   :general :semantic
   (str "Find data and content by meaning: describe what you want in plain words, and it finds matches even when "
        "their names use different words. It can return only a few matches, so pair it with the keyword search tool, "
        "which also finds exact names and codes and can exclude things. " general-entity-types-sentence)))

(def fulltext-search-tool
  "The `fulltext_search` tool for the general profiles."
  (->SearchTool
   :general :fulltext
   (str "Find data and content by the words in its name and description, or in a document's body. Matches whole "
        "words (stemmed). Join the key words of one idea with `and` or a `phrase`, use `or` only for other words for "
        "the same idea, and exclude with `not`. " general-entity-types-sentence)))

(def substring-search-tool
  "The `substring_search` tool for the general profiles."
  (->SearchTool
   :general :substring
   (str "Find data and content whose name or description contains the given text. Give alternatives with `or`. "
        general-entity-types-sentence)))

;;; SQL profile: tables and models in the database the user has open

(def sql-semantic-search-tool
  "The `semantic_search` tool for the SQL profile."
  (->SearchTool
   :sql :semantic
   (str "Find SQL-queryable tables and models in a database by meaning: describe what you want in plain words. Use "
        "it for concepts; use the keyword search tool for exact table names.")))

(def sql-fulltext-search-tool
  "The `fulltext_search` tool for the SQL profile."
  (->SearchTool
   :sql :fulltext
   (str "Find SQL-queryable tables and models in a database by the words in their names and descriptions. Matches "
        "whole words (stemmed). Join the key words of one idea with `and` or a `phrase`, and use `or` only for other "
        "words for the same idea.")))

(def sql-substring-search-tool
  "The `substring_search` tool for the SQL profile."
  (->SearchTool
   :sql :substring
   (str "Find SQL-queryable tables and models in a database whose name or description contains the given text. "
        "Give alternatives with `or`.")))

;;; NLQ profiles (NLQ, embedded): queryable data by default, dashboards and documents as save destinations

(def nlq-semantic-search-tool
  "The `semantic_search` tool for the NLQ profiles."
  (->SearchTool
   :nlq :semantic
   (str "Find data to answer a question by meaning: describe what you want in plain words, and it finds tables, "
        "models, metrics, measures, segments, questions, and collections even when their names use different words. "
        "Can also find dashboards and documents as save destinations.")))

(def nlq-fulltext-search-tool
  "The `fulltext_search` tool for the NLQ profiles."
  (->SearchTool
   :nlq :fulltext
   (str "Find data to answer a question by the words in its name and description: tables, models, metrics, "
        "measures, segments, questions, and collections, or dashboards and documents as save destinations, whose "
        "body is searched too. Matches whole words (stemmed). Join the key words of one idea with `and` or a "
        "`phrase`, and use `or` only for other words for the same idea.")))

(def nlq-substring-search-tool
  "The `substring_search` tool for the NLQ profiles."
  (->SearchTool
   :nlq :substring
   (str "Find data to answer a question whose name or description contains the given text: tables, models, metrics, "
        "measures, segments, questions, and collections, or dashboards and documents as save destinations. Give "
        "alternatives with `or`.")))
