(ns metabase.sync.metadata-sync.blocks
  "Blocks: how a receiver describes the Tables whose metadata it has from the sender in a few hashes, and how the
  sender decides from them which Tables to send.

  A Table's key is `[schema name]`. Both sides order keys with [[key-compare]] in Clojure, never with the app DB's
  collation, so that two app DBs agree on the order. These are pure functions: they read nothing."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::key
  "A Table's place in the order of a Database's Tables: its schema, nil first, then its name."
  [:tuple [:maybe :string] :string])

(mr/def ::hash
  "A hash, as lowercase hex."
  [:re #"^[0-9a-f]{64}$"])

(mr/def ::range
  "A range of Table keys: `:from` inclusive, `:to` exclusive, and nil for an open end. Open, as the maps of the wire
  are: a key that only a newer version sends is ignored."
  [:map
   [:from [:maybe ::key]]
   [:to   [:maybe ::key]]])

(mr/def ::block
  "One of a receiver's blocks: the key it starts at and the hash of its entries. Open, as the maps of the wire are."
  [:map
   [:start ::key]
   [:hash  :string]])

(mr/def ::entry
  "A Table in the order of its Database's Tables: its key, the hash of its entry, and its number of Fields. On a
  receiver the hash can be empty: it has none for the Table."
  [:tuple ::key :string nat-int?])

(def max-block-tables
  "The most Tables in one block."
  100)

(def max-block-fields
  "The most Fields in one block, unless one Table alone has more. It stops a very wide Table from making a block
  expensive to send again."
  2000)

(def response-field-limit
  "The soft limit of Fields in one answer. An answer can pass it: a Table is never split, and the first differing
  range of an answer always sends at least `:min-tables` of its Tables, two by default, or all of them when it has
  fewer (see [[send-range]])."
  20000)

(def hash-version
  "The version of the form that a hash is made from. It is part of every hash, so a change of the form, such as a
  new column in an entry, changes every hash and the receiver fetches every Table again."
  1)

(defn- canonical
  "`x` in the one form its hash is made from: maps sorted by key, and keywords as their names."
  [x]
  (cond
    (map? x)        (into (sorted-map) (map (fn [[k v]] [(u/qualified-name k) (canonical v)])) x)
    (sequential? x) (mapv canonical x)
    (keyword? x)    (u/qualified-name x)
    :else           x))

(defn content-hash
  "The SHA-256 of `x` with [[hash-version]], as lowercase hex: of the JSON of `[hash-version canonical-x]`, with maps
  sorted by key and keywords as their names. Two values with the same content have the same hash, on any instance and
  after a round trip through JSON."
  [x]
  (-> [hash-version (canonical x)]
      json/encode
      buddy-hash/sha256
      codecs/bytes->hex))

(defn key-compare
  "Compare two Table keys: by schema, nil first, then by name."
  [a b]
  (compare a b))

(mu/defn block-hash :- ::hash
  "The hash of the `[key hash]` `entries` of a block, in their order, as lowercase hex. The entries are encoded as JSON
  arrays, so the boundaries between names are part of the input and a nil schema differs from an empty one."
  [entries :- [:sequential [:tuple ::key :string]]]
  (-> (mapv (fn [[[table-schema table-name] table-hash]] [table-schema table-name table-hash]) entries)
      json/encode
      buddy-hash/sha256
      codecs/bytes->hex))

(defn- entry-blocks
  "`entries`, which are sorted `[key hash field-count]`, cut into blocks of at most `max-tables` Tables and
  `max-fields` Fields. A Table is never split."
  [entries max-tables max-fields]
  (let [close (fn [{:keys [blocks current]}] (cond-> blocks (seq current) (conj current)))]
    (close
     (reduce (fn [{:keys [blocks current fields] :as acc} [_ _ field-count :as entry]]
               (if (and (seq current)
                        (or (>= (count current) max-tables)
                            (> (+ fields field-count) max-fields)))
                 {:blocks (close acc) :current [entry] :fields field-count}
                 {:blocks blocks :current (conj current entry) :fields (+ fields field-count)}))
             {:blocks [] :current [] :fields 0}
             entries))))

(mu/defn receiver-blocks :- [:sequential ::block]
  "The blocks a receiver sends for the Tables whose metadata it has from the sender, from their
  `[key hash field-count]` `entries` sorted with [[key-compare]]: each block is `{:start key :hash block-hash}`. A
  block holds at most `:max-tables` Tables and `:max-fields` Fields, [[max-block-tables]] and [[max-block-fields]] by
  default. A Table is never split, so a Table wider than the Field limit is a block by itself."
  ([entries :- [:sequential ::entry]]
   (receiver-blocks entries {}))
  ([entries :- [:sequential ::entry]
    {:keys [max-tables max-fields] :or {max-tables max-block-tables max-fields max-block-fields}}
    :- [:map
        [:max-tables {:optional true} pos-int?]
        [:max-fields {:optional true} pos-int?]]]
   (mapv (fn [block]
           {:start (ffirst block)
            :hash  (block-hash (map (juxt first second) block))})
         (entry-blocks entries max-tables max-fields))))

(defn- ranges
  "The ranges that `blocks` cover, in order, each `{:from key|nil :to key|nil :hash block-hash}`. Block i runs from its
  start up to the next block's start; the first one runs from the start of the database and the last one to its end,
  so no key falls between blocks. With no blocks, one range covers everything, with the hash of no entries."
  [blocks]
  (if (empty? blocks)
    [{:from nil :to nil :hash (block-hash [])}]
    (let [blocks (vec (sort-by :start key-compare blocks))
          starts (mapv :start blocks)]
      (vec (map-indexed (fn [i {start-hash :hash}]
                          {:from (when (pos? i) (starts i))
                           :to   (get starts (inc i))
                           :hash start-hash})
                        blocks)))))

(mu/defn covered? :- :boolean
  "Whether the Table key `k` is inside one of the ranges `covered`."
  [covered :- [:sequential ::range]
   k       :- ::key]
  (boolean
   (some (fn [{:keys [from to]}]
           (and (or (nil? from) (not (neg? (key-compare k from))))
                (or (nil? to) (neg? (key-compare k to)))))
         covered)))

(defn- split-by-ranges
  "The sorted `entries` cut at the ends of the sorted, adjacent `ranges`: one vector of entries per range."
  [entries ranges]
  (first (reduce (fn [[parts remaining] {:keys [to]}]
                   (let [[in-range after] (if (nil? to)
                                            [remaining []]
                                            (split-with #(neg? (key-compare (first %) to)) remaining))]
                     [(conj parts (vec in-range)) after]))
                 [[] entries]
                 ranges)))

(defn- send-range
  "Add the `entries` of the differing range from `from` to `to` to the answer `acc`, Table by Table, until its Field
  count reaches `field-limit`. A Table with no Fields counts as one, so an answer holds a bounded number of Tables.
  When it stops partway, the covered range ends at the first Table it did not send. When the answer already reached
  the limit, it sends no Table of the range and sets `:more`.

  Otherwise it stops only after it sent at least `min-tables` Tables of the range, or all of them when the range has
  fewer, so each answer makes progress. A first Table that alone passes the limit has more Fields than
  [[max-block-fields]], so on the receiver it is a block by itself. If the answer sent only that Table and the
  receiver already had it, the receiver would send the same blocks again and get the same answer. The second Table is
  past that block. This holds while the answer limit is above the block limit. When a receiver weighs Tables in its
  blocks differently from the sender, as for links and stats, the caller passes a `min-tables` above the receiver's
  block size."
  [acc {:keys [from to]} entries field-limit min-tables]
  (if (>= (:fields acc) field-limit)
    (assoc acc :more true)
    (loop [acc acc sent 0 [[k _ field-count :as entry] & more] entries]
      (cond
        (nil? entry)                         (update acc :covered conj {:from from :to to})
        (and (>= sent min-tables)
             (>= (:fields acc) field-limit)) (-> acc
                                                 (update :covered conj {:from from :to k})
                                                 (assoc :more true))
        :else                                (recur (-> acc
                                                        (update :tables conj k)
                                                        (update :fields + (max 1 field-count)))
                                                    (inc sent)
                                                    more)))))

(mu/defn changes :- [:map
                     [:tables  [:sequential ::key]]
                     [:covered [:sequential ::range]]
                     [:more    :boolean]]
  "Which of the sender's Tables to send, given the sender's `[key hash field-count]` `entries` sorted with
  [[key-compare]] and the receiver's `:blocks`. `:field-limit` defaults to [[response-field-limit]]. `:min-tables`, 2
  by default, is the fewest Tables of the first differing range of an answer that it sends before it stops at the
  limit, or all of them when the range has fewer (see [[send-range]]).

  The sender hashes its own Tables over each block's range and compares. For each range that differs, it sends every
  Table of the range, whole, until the answer passes the soft limit. Returns `{:tables keys :covered ranges :more
  boolean}`: `:covered` are the ranges the receiver has in full after the answer, and `:more` says that something
  that differs was not sent."
  [entries :- [:sequential ::entry]
   {:keys [blocks field-limit min-tables] :or {field-limit response-field-limit min-tables 2}}
   :- [:map
       [:blocks      {:optional true} [:maybe [:sequential ::block]]]
       [:field-limit {:optional true} pos-int?]
       [:min-tables  {:optional true} pos-int?]]]
  (let [block-ranges (ranges blocks)]
    (-> (reduce (fn [acc [block-range in-range]]
                  (cond
                    ;; a full answer has `:more`, and no later range can change it
                    (:more acc)
                    (reduced acc)

                    (= (:hash block-range) (block-hash (map (juxt first second) in-range)))
                    acc

                    :else
                    (send-range acc block-range in-range field-limit min-tables)))
                {:tables [] :covered [] :more false :fields 0}
                (map vector block-ranges (split-by-ranges entries block-ranges)))
        (dissoc :fields))))
