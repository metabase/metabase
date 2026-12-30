(ns metabase.sync.metadata-sync.changes
  "The sender's side of a copy: given what a receiver has, the next part of what differs.

  A request names the receiver's blocks of each kind. The answer holds the entries of the ranges that differ, up to a
  soft limit, and says whether there is more. Each request is a new comparison: the sender keeps no state about its
  receivers. It stores only the hashes of its own Tables (see [[metabase.sync.metadata-sync.hashes]])."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.links :as links]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(mr/def ::known
  "What a receiver has: its blocks of each kind."
  [:map
   [:tables {:optional true} [:maybe [:sequential ::blocks/block]]]
   [:links  {:optional true} [:maybe [:sequential ::blocks/block]]]
   [:stats  {:optional true} [:maybe [:sequential ::blocks/block]]]])

(mr/def ::request
  [:map {:closed true}
   [:schema-filter {:optional true} [:maybe ::tables/schema-filter]]
   [:known         {:optional true} [:maybe ::known]]])

(mr/def ::answer
  [:map {:closed true}
   [:batches [:sequential [:map [:type [:enum "tables" "links" "stats"]]
                           [:covers [:sequential ::blocks/range]]
                           [:tables [:sequential :map]]]]]
   [:more    :boolean]])

(defn- batch
  "A batch of `batch-type` that covers `covers` with the entries `entries`, or none when it covers nothing."
  [batch-type covers entries]
  (if (empty? covers)
    []
    [{:type batch-type :covers covers :tables entries}]))

(defn- tables-changes
  "The tables batch for the `[key hash field-count]` `entries` of `selected`, or none, and `:more`. The sent entries
  are built now, and each is sent with its hash."
  [selected entries known]
  (let [hash-of                              (into {} (map (juxt first second)) entries)
        {sent :tables :keys [covered more]}  (blocks/changes entries {:blocks (:tables known)})
        sent-tables                          (into [] (keep (u/index-by pages/table-key selected)) sent)
        built                                (u/index-by pages/table-key (tables/entries sent-tables))]
    {:batches (batch "tables" covered (into []
                                            (keep (fn [k] (some-> (built k) (assoc :hash (hash-of k)))))
                                            sent))
     :more    more}))

(defn- links-changes
  "The links batch for `selected`, or none, and `:more`. The number of a Table's links counts as its Field count for
  the soft limit.

  A receiver counts each Table as one in its links blocks, so, as for stats, the first differing range of an answer
  sends at least one Table more than [[blocks/max-block-tables]], or all of its Tables when it has fewer, before it
  stops at the limit, and each answer makes progress."
  [selected known]
  (let [table-links                         (links/table-links selected selected)
        ;; a Table with no links is sent with none, so the receiver clears links that only it has
        links-by-key                        (into {}
                                                  (map (fn [{table-id :id :as table}]
                                                         [(pages/table-key table) (table-links table-id [])]))
                                                  selected)
        hashes                              (update-vals links-by-key links/links-hash)
        entries                             (vec (sort-by first blocks/key-compare
                                                          (map (fn [[k table-links]]
                                                                 [k (hashes k) (count table-links)])
                                                               links-by-key)))
        {sent :tables :keys [covered more]} (blocks/changes entries {:blocks     (:links known)
                                                                     :min-tables (inc blocks/max-block-tables)})]
    {:batches (batch "links" covered (mapv (fn [[table-schema table-name :as k]]
                                             {:schema table-schema
                                              :name   table-name
                                              :hash   (hashes k)
                                              :links  (links-by-key k)})
                                           sent))
     :more    more}))

(def ^:private stats-bytes-per-field
  "The size of a stats entry, in bytes as JSON, that weighs as much as one Field of an entry for the soft limit of an
  answer. A Field's entry is about this size, so an answer of stats is about as large as an answer of tables:
  [[blocks/response-field-limit]] times this, about 10 MB."
  500)

(defn- stats-weight [size]
  (max 1 (long (Math/ceil (/ (double size) stats-bytes-per-field)))))

(defn- stats-changes!
  "The stats batch for `selected`, or none, and `:more`. It reads the stored hashes to compare, and builds the entries
  of the sent Tables only. A Table's weight for the soft limit is the size of its stats entry over
  [[stats-bytes-per-field]].

  A receiver counts each Table as one in its stats blocks, so a block holds up to [[blocks/max-block-tables]] Tables
  whatever their size. The first differing range of an answer therefore sends at least one Table more than that, or
  all of its Tables when it has fewer, before it stops at the limit: it then always gets past the receiver's block,
  and each answer makes progress."
  [selected known]
  (let [stats-hashes                        (hashes/table-stats-hashes! selected)
        with-stats                          (filterv (comp stats-hashes :id) selected)
        entries                             (mapv (fn [{table-id :id :as table}]
                                                    (let [{stats-hash :hash :keys [size]} (stats-hashes table-id)]
                                                      [(pages/table-key table) stats-hash (stats-weight size)]))
                                                  with-stats)
        {sent :tables :keys [covered more]} (blocks/changes entries {:blocks     (:stats known)
                                                                     :min-tables (inc blocks/max-block-tables)})
        sent-tables                         (into [] (keep (u/index-by pages/table-key with-stats)) sent)
        built                               (stats/table-stats sent-tables)]
    {:batches (batch "stats" covered (mapv (fn [{table-id :id table-schema :schema table-name :name}]
                                             (merge {:schema table-schema
                                                     :name   table-name
                                                     :hash   (get-in stats-hashes [table-id :hash])}
                                                    (built table-id)))
                                           sent-tables))
     :more    more}))

(mu/defn changes! :- ::answer
  "The next part of what differs between the Database with `database-id` and a receiver that has the blocks in
  `[:known :tables]`, `[:known :links]` and `[:known :stats]`. `:schema-filter` selects the Tables, as in
  [[tables/selection]].

  Returns a tables batch while a tables block differs. Only when none does, it returns a links batch instead, so that
  the Tables a link points at are on the receiver before the link. Only when no links block differs either, it
  returns a stats batch. No batch when nothing differs. A later kind is not computed while an earlier one has a batch,
  so an answer with tables or links always has `:more`: the receiver asks again, and the next answer finds whether the
  later kinds differ."
  [database-id :- ::lib.schema.id/database
   request     :- ::request]
  (let [{:keys [schema-filter known]} request
        selected                      (tables/selection database-id schema-filter)
        table-hashes                  (hashes/table-hashes! selected)
        ;; a Table deleted since it was selected has no hash, and is left out
        selected                      (filterv (comp table-hashes :id) selected)
        entries                       (mapv (fn [{table-id :id :as table}]
                                              (let [{entry-hash :hash :keys [field-count]} (table-hashes table-id)]
                                                [(pages/table-key table) entry-hash field-count]))
                                            selected)
        tables-answer                 (tables-changes selected entries known)]
    ;; each kind is sent once no block of the kinds before it differs
    (if (seq (:batches tables-answer))
      (assoc tables-answer :more true)
      (let [links-answer (links-changes selected known)]
        (if (seq (:batches links-answer))
          (assoc links-answer :more true)
          (stats-changes! selected known))))))
