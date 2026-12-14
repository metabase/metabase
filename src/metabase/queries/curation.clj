(ns metabase.queries.curation
  "Reads the curation signals of Cards, and of the other items that live in Collections, from the source tables, for
  [[metabase.collections.curation/curated?]]. Metabot's `curated-ids` and the recent views of Models both read them
  here, so the two cannot drift."
  (:require
   [metabase.collections.curation :as curation]
   [metabase.collections.models.collection :as collection]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.db :as queries.db]))

(def curation-features
  "The premium feature of each curation signal of [[feature-gates]]."
  {:verified?      :content-verification
   :official?      :official-collections
   :remote-synced? :remote-sync
   :library?       :library})

(def ^:private official-signal-gates
  {:verified?      :verified
   :official?      :official_collection
   :remote-synced? :is_remote_synced})

(defn feature-gates
  "Which curation signals count now. Each requires its premium feature, and official signals also have to be in
  [[curation/official-signals]]."
  []
  (let [counted (curation/official-signals)]
    (into {}
          (for [[gate feature] curation-features
                :let [signal (official-signal-gates gate)]]
            [gate (and (or (nil? signal) (contains? counted signal))
                       (premium-features/has-feature? feature))]))))

(defn collection-housed-curation-signals
  "`[id signal-map]` pairs for `rows`, the `:id` and `:collection_id` of items of `item-type` (\"card\" or
  \"dashboard\") that live in Collections, as search ingests them as `search-model`. Verification, official and
  remote-synced Collections, and Library roots are read in a fixed number of statements for all rows."
  [search-model item-type rows]
  (let [{:keys [verified? official? remote-synced? library?]} (feature-gates)
        coll-id->info (when-let [coll-ids (not-empty (into #{} (keep :collection_id) rows))]
                        (queries.db/collection-curation-info-by-id coll-ids))
        root-types    (if library?
                        (collection/root-collection-types
                         (map (fn [{:keys [collection_id]}]
                                (let [{:keys [location type]} (get coll-id->info collection_id)]
                                  {:collection_id       collection_id
                                   :collection_location location
                                   :collection_type     type}))
                              rows))
                        (repeat nil))
        verified      (if (and verified? (seq rows))
                        (queries.db/verified-item-ids (mapv :id rows) item-type)
                        #{})]
    (map (fn [{:keys [id collection_id]} root-type]
           [id {:model                search-model
                :verified             (contains? verified id)
                ;; authority_level is keyword-transformed on read (collection :type is not: it stays a string,
                ;; which is what curated? expects)
                :official_collection  (and official? (= :official (:authority_level (get coll-id->info collection_id))))
                :is_remote_synced     (boolean (and remote-synced? (:is_remote_synced (get coll-id->info collection_id))))
                :root_collection_type root-type}])
         rows root-types)))

(defn card-curation-signals
  "`[id signal-map]` pairs for the Cards with `ids`, as search ingests them as `search-model` (\"card\", \"dataset\"
  or \"metric\"). An archived Card, or one owned by a Document, gets no pair: search never returns either, so
  neither is curated."
  [search-model ids]
  (when (seq ids)
    (->> (queries.db/card-curation-rows ids)
         (remove #(or (:archived %) (:document_id %)))
         (collection-housed-curation-signals search-model "card"))))
