(ns metabase.warehouses-rest.inventory
  "Compress the tables and fields of a Database into a short text inventory for an LLM context window.

  [[inventory]] is a pure function of table maps. It runs four stages:

  1. Column signatures. Tables with the same field names and base types share one signature. Tables with different
     signatures are never put in one template.
  2. Table templates. Inside one schema and one signature, names that differ only in numbers, dates, UUIDs or hex
     strings become one template with the range of values, for example `events_{YYYY}_{MM}_{DD}` or `shard_{00..15}`.
  3. Schema deduplication. Schemas with exactly the same entries are written once.
  4. Bases and diffs. Similar schemas are written as `+`/`-` lines against a majority-vote base or against a
     neighbour schema, at most two steps away from the base.

  The output is deterministic: the same tables always give the same text."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.util :as u])
  (:import
   (java.time LocalDate)
   (java.util.regex Matcher)))

(set! *warn-on-reflection* true)

(def ^:private max-listed-runs
  "A table-name slot with more runs of consecutive values than this is written as `{min..max}` and the entry is marked
  `with gaps`."
  8)

(def ^:private similarity-threshold-percent
  "Two schemas are put in one cluster when the Jaccard similarity of their entries is at least this."
  70)

(def ^:private max-tree-depth
  "The longest chain of diffs from a base to a schema."
  2)

(def ^:private max-clustered-schemas
  "With more distinct schemas than this, stage 4 is skipped and each distinct schema is written in full. The pairwise
  comparison needs an n x n matrix."
  2000)

(def default-max-tokens
  "The default token budget of [[inventory]]."
  16000)

;;; ------------------------------------------------ Stage 2: templates ------------------------------------------------

(def ^:private mask-pattern
  "UUIDs, dates and hex strings. They are found before a name is split into words and numbers."
  (re-pattern
   (str "(?<![0-9A-Za-z])(?<uuid>[0-9a-fA-F]{8}(?<usep>[-_])[0-9a-fA-F]{4}\\k<usep>[0-9a-fA-F]{4}\\k<usep>[0-9a-fA-F]{4}\\k<usep>[0-9a-fA-F]{12})(?![0-9A-Za-z])"
        "|(?<!\\d)(?<y>(?:19|20)\\d\\d)(?<dsep>[-_.]?)(?<m>0[1-9]|1[0-2])(?:\\k<dsep>(?<d>0[1-9]|[12]\\d|3[01]))?(?!\\d)"
        "|(?<![0-9A-Za-z])(?<hex>(?=[0-9a-f]*\\d)(?=[0-9a-f]*[a-f])[0-9a-f]{8,}|(?=[0-9A-F]*\\d)(?=[0-9A-F]*[A-F])[0-9A-F]{8,})(?![0-9A-Za-z])")))

(defn- plain-tokens
  "Split `s` into words, numbers and delimiters."
  [s]
  (for [text (re-seq #"\d+|[A-Za-z]+|[^0-9A-Za-z]+" s)]
    ;; a number too long for a long is kept as literal text
    (if (and (Character/isDigit (.charAt ^String text 0)) (<= (count text) 18))
      {:kind :num, :text text, :value [(parse-long text) text]}
      {:kind :lit, :text text})))

(defn- date-token [^Matcher m]
  (let [y   (.group m "y")
        mo  (.group m "m")
        d   (.group m "d")
        sep (.group m "dsep")]
    {:kind  :date
     :text  (.group m)
     :fmt   (str "{YYYY}" sep "{MM}" (when d (str sep "{DD}")))
     ;; [ordinal label]; ordinals of consecutive days or months differ by 1
     :value (if d
              (let [label (str y "-" mo "-" d)]
                [(try
                   (.toEpochDay (LocalDate/parse label))
                   (catch Exception _
                     ;; not a calendar date, for example 2026-02-31
                     (+ (* 1000000 (parse-long y)) (* 1000 (parse-long mo)) (parse-long d))))
                 label])
              [(+ (* 12 (parse-long y)) (parse-long mo)) (str y "-" mo)])}))

(defn- tokenize
  "Split a table or schema name into tokens: literal text, numbers, dates, UUIDs and hex strings."
  [^String s]
  (let [m (re-matcher mask-pattern s)]
    (loop [pos 0, acc []]
      (if (.find m)
        (let [acc (into acc (plain-tokens (subs s pos (.start m))))
              tok (cond
                    (.group m "uuid") {:kind :id, :text (.group m), :fmt "{UUID}"}
                    (.group m "hex")  {:kind :id, :text (.group m), :fmt (str "{HEX" (count (.group m)) "}")}
                    :else             (date-token m))]
          (recur (.end m) (conj acc tok)))
        (into acc (plain-tokens (subs s pos)))))))

(defn- token-key
  "The part of a token that every name of one template has in common."
  [{:keys [kind text fmt]}]
  (case kind
    :lit  text
    :num  :num
    :date [:date fmt]
    :id   [:id fmt]))

(defn- split-by-number-width
  "Names with zero-padded numbers of different widths (`s_01`, `s_100`) cannot share one `{min..max}` range, so they
  are split by width."
  [token-vectors]
  (let [num-positions (keep-indexed (fn [i tok] (when (= :num (:kind tok)) i)) (first token-vectors))
        widths        (fn [tokens] (mapv #(count (:text (nth tokens %))) num-positions))
        padded?       (fn [tokens] (some #(str/starts-with? (:text (nth tokens %)) "0") num-positions))]
    (if (and (some padded? token-vectors)
             (not (apply = (map widths token-vectors))))
      (vals (group-by widths token-vectors))
      [token-vectors])))

(defn- runs
  "Group sorted `[ordinal label]` values into runs of consecutive ordinals: `[[first-label last-label] ...]`."
  [values]
  (reduce (fn [acc [ordinal label]]
            (let [[_ _ last-ordinal] (peek acc)]
              (if (and last-ordinal (= ordinal (inc last-ordinal)))
                (conj (pop acc) [(first (peek acc)) label ordinal])
                (conj acc [label label ordinal]))))
          []
          values))

(defn- render-runs [values separator]
  (str/join separator (for [[lo hi] (runs values)]
                        (if (= lo hi) lo (str lo ".." hi)))))

(defn- slot
  "Describe one position of a template where the names have different values.

  `:inline` is the text written in the template. `:bracket` is the text written after it. `:lossy?` means the reader
  cannot tell which values exist."
  [kind fmt values max-runs]
  (let [values    (vec (sort (distinct values)))
        too-many? (> (count (if (= kind :id) values (runs values))) max-runs)]
    (case kind
      :num  {:cardinality (count values)
             :lossy?      too-many?
             :inline      (str "{" (if too-many?
                                     (str (second (first values)) ".." (second (peek values)))
                                     (render-runs values ","))
                               "}")}
      :date {:cardinality (count values)
             :lossy?      too-many?
             :inline      fmt
             :bracket     (if too-many?
                            (str (second (first values)) ".." (second (peek values)))
                            (render-runs values ", "))}
      :id   {:cardinality (count values)
             :lossy?      too-many?
             :inline      (if too-many? fmt (str "{" (str/join "|" values) "}"))})))

(defn- group->template
  "Make one template from the token vectors of names that have the same [[token-key]]s."
  [token-vectors max-runs]
  (let [n     (count token-vectors)
        names (mapv #(str/join (map :text %)) token-vectors)]
    (if (= n 1)
      {:parts (mapv :text (first token-vectors)), :n 1, :names names}
      (let [parts (vec (for [i (range (count (first token-vectors)))
                             :let [column (map #(nth % i) token-vectors)
                                   {:keys [kind fmt text]} (first column)]]
                         (if (or (= kind :lit) (apply = (map :text column)))
                           text
                           (slot kind fmt (map #(or (:value %) (:text %)) column) max-runs))))]
        {:parts parts, :n n, :names names}))))

(defn- word? [part]
  (and (string? part) (re-matches #"[A-Za-z]+" part)))

(defn- merge-on-one-word
  "Merge templates of shards that are the same except for one word, for example `events_eu_{DATE}` and
  `events_us_{DATE}` with the same dates become `events_{eu|us}_{DATE}`. The other parts must be equal, so no name is
  added or lost. A template without a slot is one table and is never merged: `orders_eu` and `orders_us` stay two
  entries."
  [templates]
  (let [max-length (apply max 0 (map (comp count :parts) templates))]
    (reduce
     (fn [templates i]
       (let [mergeable? (fn [{:keys [parts]}]
                          (and (word? (get parts i))
                               ;; another position is a slot: the template is a series of shards
                               (some map? (assoc parts i ""))))
             {candidates true, others false} (group-by (comp boolean mergeable?) templates)]
         (into (vec others)
               (mapcat (fn [[_ group]]
                         (if (= 1 (count group))
                           group
                           (let [words (sort (map #(get-in % [:parts i]) group))]
                             [{:parts (assoc (:parts (first group)) i
                                             {:cardinality (count words)
                                              :inline      (str "{" (str/join "|" words) "}")})
                               :n     (reduce + (map :n group))
                               :names (into [] (mapcat :names) group)}]))))
               (group-by (fn [{:keys [parts n]}] [(assoc parts i ::any) n]) candidates))))
     templates
     (range max-length))))

(defn- render-template
  "Write a template as text. Returns `{:text ... :n ... :names ...}`."
  [{:keys [parts n names]}]
  (let [slots    (filter map? parts)
        product  (reduce * 1 (map :cardinality slots))
        gaps?    (or (some :lossy? slots) (< n product))
        brackets (concat (keep :bracket slots)
                         (when (seq slots)
                           [(str "n=" n (when gaps? ", with gaps"))]))]
    {:text (str (str/join (map #(if (map? %) (:inline %) %) parts))
                (when (seq brackets)
                  (str " [" (str/join ", " brackets) "]")))
     :n     n
     :names (vec (sort names))}))

(defn- templates-with-names
  "Collapse `names` into templates. Each template has the sorted `:names` it stands for."
  [names max-runs]
  (let [max-runs (or max-runs Long/MAX_VALUE)]
    (->> (map tokenize names)
         (group-by #(mapv token-key %))
         vals
         (mapcat split-by-number-width)
         (map #(group->template % max-runs))
         merge-on-one-word
         (map render-template)
         (sort-by :text))))

(defn mine-templates
  "Collapse `names` into templates. Returns a sorted sequence of `{:text ... :n ...}`, where `:n` is how many names
  the template stands for.

  `max-runs` is the largest number of value runs that a slot lists. Above it, the slot is written as a range and the
  template is marked `with gaps`. Pass `nil` to list every run, which keeps every name recoverable."
  [names max-runs]
  (map #(dissoc % :names) (templates-with-names names max-runs)))

;;; ------------------------------------------ Stages 1 and 3: signatures, dedup ------------------------------------------

(defn- type-name [base-type]
  (if (keyword? base-type) (name base-type) (str/replace (str base-type) #"^:?type/" "")))

(defn- column-signature
  "The canonical signature of a table: its sorted `[field-name base-type]` pairs."
  [fields]
  (vec (sort (map (juxt :name (comp type-name :base_type)) fields))))

(defn- schema-entries
  "The entries of one schema: a set of `[template-text signature n]`."
  [tables signature-of]
  (into #{}
        (mapcat (fn [[signature tables]]
                  (for [{:keys [text n]} (mine-templates (map :name tables) max-listed-runs)]
                    [text signature n])))
        (group-by signature-of tables)))

(defn- distinct-schemas
  "Group schemas that have exactly the same entries. Returns `[{:entries #{...} :schemas [sorted names]}]`, sorted by
  first schema name."
  [tables signature-of]
  (->> (group-by #(or (:schema %) "") tables)
       (pmap (fn [[schema tables]] [(schema-entries tables signature-of) schema]))
       (group-by first)
       (map (fn [[entries pairs]] {:entries entries, :schemas (vec (sort (map second pairs)))}))
       (sort-by (comp first :schemas))
       vec))

;;; ------------------------------------------------ Stage 4: bases and diffs ------------------------------------------------

(defn- intersection-sizes
  "`result[i][j]` for i < j is the number of entries that the distinct schemas i and j share. Counted from an inverted
  index, entry -> schemas, which is the sparse form of X * X^T."
  ^"[[I" [entry-sets]
  (let [n        (count entry-sets)
        sizes    ^"[[I" (make-array Integer/TYPE n n)
        postings (reduce-kv (fn [m i entries]
                              (reduce (fn [m entry] (update m entry (fnil conj []) i)) m entries))
                            {}
                            (vec entry-sets))]
    (doseq [ids (vals postings)
            :let [^ints ids (int-array ids)
                  k         (alength ids)]]
      (dotimes [a k]
        (let [^ints row (aget sizes (aget ids a))]
          (loop [b (inc a)]
            (when (< b k)
              (let [j (aget ids b)]
                (aset row j (inc (aget row j))))
              (recur (inc b)))))))
    sizes))

(defn- clusters
  "Connected components of the graph where two distinct schemas are joined when their Jaccard similarity reaches the
  threshold. Returns sorted vectors of indexes, sorted by first index."
  [entry-sets ^"[[I" sizes]
  (let [n      (count entry-sets)
        counts (mapv count entry-sets)
        parent (int-array (range n))
        root   (fn [i]
                 (loop [i (int i)]
                   (let [p (aget parent i)]
                     (if (= p i) i (recur p)))))]
    (dotimes [i n]
      (let [^ints row (aget sizes i)]
        (loop [j (inc i)]
          (when (< j n)
            (let [shared (aget row j)
                  union  (- (+ (long (counts i)) (long (counts j))) shared)]
              (when (>= (* 100 shared) (* (long similarity-threshold-percent) union))
                (let [a (int (root i)), b (int (root j))]
                  (when-not (= a b)
                    (aset parent (max a b) (min a b))))))
            (recur (inc j))))))
    (->> (range n) (group-by root) vals (map vec) (sort-by first))))

(defn- majority-base
  "The entries that more than half of the schemas of a cluster have. `weighted-entry-sets` is a sequence of
  `[entries number-of-schemas]`. Against this base, the largest group of equal schemas has the shortest diff."
  [weighted-entry-sets]
  (let [total (reduce + (map second weighted-entry-sets))]
    (into #{}
          (keep (fn [[entry weight]] (when (> (* 2 weight) total) entry)))
          (reduce (fn [weights [entries weight]]
                    (reduce (fn [weights entry] (update weights entry (fnil + 0) weight)) weights entries))
                  {}
                  weighted-entry-sets))))

(defn- difference-size [a b]
  (+ (count (set/difference a b)) (count (set/difference b a))))

(defn- cluster-tree
  "Choose a parent for each member of a cluster: the base (`:base`), another member (its index), or `nil` when the
  member is written in full.

  This is Prim's minimum spanning tree from the base, with the size of the symmetric difference as the edge weight
  and one limit: a member is not attached below depth [[max-tree-depth]]. Ties go to the base, then to the lower
  index."
  [members entry-sets base ^"[[I" sizes]
  (let [size-of    (fn [i] (count (entry-sets i)))
        distance   (fn [i j]
                     (let [lo (min i j), hi (max i j)]
                       (- (+ (size-of i) (size-of j)) (* 2 (aget ^ints (aget sizes lo) hi)))))]
    (loop [pending (into (sorted-map)
                         (map (fn [i] [i {:parent :base, :cost (difference-size base (entry-sets i)), :depth 1}]))
                         members)
           done    {}]
      (if (empty? pending)
        done
        (let [[i {:keys [cost depth] :as choice}] (apply min-key (fn [[i {:keys [cost]}]] (+ (* cost (inc (count entry-sets))) i))
                                                         (seq pending))
              ;; a diff that is not shorter than the schema itself is not worth writing
              choice  (if (>= cost (size-of i)) (assoc choice :parent nil) choice)
              pending (dissoc pending i)]
          (recur (if (< depth max-tree-depth)
                   (reduce-kv (fn [pending j other]
                                (let [d (distance i j)]
                                  (cond-> pending
                                    (< d (:cost other)) (assoc j {:parent i, :cost d, :depth (inc depth)}))))
                              pending
                              pending)
                   pending)
                 (assoc done i choice)))))))

;;; ------------------------------------------------------ Output ------------------------------------------------------

(defn- unique-name
  "Return `[name used']`: `candidate`, or `candidate_2`, `candidate_3`... when it is already in `used`."
  [used candidate]
  (let [chosen (first (remove used (cons candidate (map #(str candidate "_" %) (iterate inc 2)))))]
    [chosen (conj used chosen)]))

(defn- slug [s]
  (let [s (-> (u/lower-case-en s) (str/replace #"[^a-z0-9]+" "_") (str/replace #"^_+|[_0-9]+$" ""))]
    (subs s 0 (min 30 (count s)))))

(defn- common-prefix [strings]
  (reduce (fn [prefix s]
            (subs prefix 0 (count (take-while true? (map = prefix s)))))
          (first strings)
          (rest strings)))

(defn- schema-names-text
  "The schema names of one block, with numbered names collapsed. Every name stays recoverable."
  [schemas]
  (str/join ", " (map (fn [{:keys [text]}] (if (= text "") "(no schema)" text))
                      (mine-templates schemas nil))))

(defn- sorted-entries [entries]
  (sort entries))

(defn- body-items
  "Build the output as data, before the names of the column signatures are known.

  An item is a string, or `[:entry prefix entry]` for a line that needs the columns of the entry."
  [distinct-schemas]
  (let [entry-sets (mapv :entries distinct-schemas)
        n          (count entry-sets)
        cluster?   (<= 2 n max-clustered-schemas)
        sizes      (when cluster? (intersection-sizes entry-sets))
        groups     (if cluster? (clusters entry-sets sizes) (map vector (range n)))
        entry-lines (fn [prefix entries]
                      (for [entry (sorted-entries entries)]
                        [:entry prefix entry]))
        first-name (fn [i] (let [s (first (:schemas (distinct-schemas i)))] (if (= s "") "(no schema)" s)))]
    (loop [groups groups, used #{}, bases [], schemas []]
      (if-let [members (first groups)]
        (let [base      (if (next members) (majority-base (map (juxt entry-sets #(count (:schemas (distinct-schemas %)))) members)) #{})
              tree      (if (next members)
                          (cluster-tree members entry-sets base sizes)
                          {(first members) {:parent nil}})
              base-used? (some #(= :base (:parent %)) (vals tree))
              [base-name used] (if base-used?
                                 (let [prefix (slug (common-prefix (mapcat #(:schemas (distinct-schemas %)) members)))]
                                   (unique-name used (str "@base" (when (seq prefix) (str "_" prefix)))))
                                 [nil used])
              blocks    (for [i    (sort-by (fn [i] [(or (:depth (tree i)) 0) i]) members)
                              :let [{:keys [parent]} (tree i)
                                    entries          (entry-sets i)
                                    names            (schema-names-text (:schemas (distinct-schemas i)))
                                    parent-entries   (case parent nil nil, :base base, (entry-sets parent))]]
                          (cond
                            (nil? parent)
                            (cons (str names ":") (entry-lines "  " entries))

                            (= entries parent-entries)
                            [(str names ": == " base-name)]

                            :else
                            (concat [(str names ": " (if (= parent :base) base-name (first-name parent)))]
                                    (entry-lines "  + " (set/difference entries parent-entries))
                                    (for [[text] (sorted-entries (set/difference parent-entries entries))]
                                      (str "  - " text)))))]
          (recur (next groups)
                 used
                 (cond-> bases
                   base-used? (conj (cons (str base-name ":") (entry-lines "  " base))))
                 (into schemas blocks)))
        {:bases bases, :schemas schemas}))))

(defn- signature-labels
  "Give a `@cols_...` name to each signature that more than one line uses. Other signatures are written inline.
  Returns `{signature name}` in order of first use."
  [items]
  (let [entries (keep #(when (vector? %) (nth % 2)) items)
        uses    (frequencies (map second entries))]
    (first
     (reduce (fn [[labels used] [text signature]]
               (if (or (contains? labels signature) (= 1 (uses signature)))
                 [labels used]
                 (let [prefix        (slug (first (str/split text #"[{ ]")))
                       [label used'] (unique-name used (str "@cols" (when (seq prefix) (str "_" prefix))))]
                   [(assoc labels signature label) used'])))
             [(array-map) #{}]
             entries))))

(defn- columns-text [signature display-order fold?]
  (let [columns (display-order signature)]
    (if fold?
      (str (count columns) " cols: " (str/join ", " (map first (take 3 columns))) (when (> (count columns) 3) ", ..."))
      (str/join ", " (map (fn [[column-name type]] (str column-name ":" type)) columns)))))

(defn- item-text
  "The line of one item. `labels` is the result of [[signature-labels]]."
  [item labels display-order fold?]
  (if (string? item)
    item
    (let [[_ prefix [text signature]] item]
      (str prefix text " ("
           (or (labels signature) (columns-text signature display-order fold?))
           ")"))))

(def ^:private min-lines-to-fold-schema
  "A schema block with fewer table lines than this is not folded: the folded line would not be shorter."
  5)

(def ^:private folded-names-length
  "About how many characters of table names the line of a folded schema holds."
  150)

(defn- foldable-block?
  "True for a schema block that is written in full (not as a copy or as a diff) and is long enough to fold."
  [[block-header & items]]
  (and (str/ends-with? block-header ":")
       (>= (count items) min-lines-to-fold-schema)
       (every? vector? items)))

(defn- folded-block
  "Replace the table lines of a schema block with one line: how many there are and the first names."
  [[block-header & items]]
  (let [names (map (fn [[_ _ [text]]] (first (str/split text #" \["))) items)
        shown (->> (map vector names (reductions + (map #(+ 2 (count %)) names)))
                   (take-while (fn [[_ length]] (<= length folded-names-length)))
                   (map first))
        shown (if (seq shown) shown (take 1 names))
        more  (- (count names) (count shown))]
    [block-header
     (str "  " (count names) " table lines: " (str/join ", " shown)
          (when (pos? more) (str ", ... (+" more " more)")))]))

(defn- fold-schemas
  "Fold the longest schema blocks, one at a time, until the text fits in `max-tokens` or no block is left to fold.
  Every schema stays in the text. Returns `[items number-of-folded-schemas]`."
  [{:keys [bases schemas] :as items} display-order max-tokens total-chars]
  (let [labels     (signature-labels (concat (apply concat bases) (apply concat schemas)))
        block-size (fn [block]
                     (reduce + (map #(inc (count (item-text % labels display-order true))) block)))
        budget     (* 4 max-tokens)
        candidates (->> (map-indexed vector schemas)
                        (filter (comp foldable-block? second))
                        (sort-by (fn [[i block]] [(- (block-size block)) i])))]
    (loop [schemas (vec schemas), total total-chars, candidates candidates, folded 0]
      (if (or (<= total budget) (empty? candidates))
        [(assoc items :schemas schemas) folded]
        (let [[i block] (first candidates)
              shorter   (folded-block block)]
          (recur (assoc schemas i shorter)
                 (- total (- (block-size block) (block-size shorter)))
                 (rest candidates)
                 (inc folded)))))))

(defn- render
  "Write the items as lines of text."
  [header {:keys [bases schemas]} display-order fold?]
  (let [items     (concat (apply concat bases) (apply concat schemas))
        labels    (signature-labels items)
        item-line #(item-text % labels display-order fold?)]
    (concat
     [header]
     (when (seq labels)
       (cons "\n# === COLUMN SIGNATURES ==="
             (for [[signature label] labels]
               (if fold?
                 (str label " [" (columns-text signature display-order true) "]")
                 (str label ": " (columns-text signature display-order false))))))
     (when (seq bases)
       (cons "\n# === BASE SCHEMAS ===" (map item-line (apply concat bases))))
     (when (seq schemas)
       (cons "\n# === SCHEMAS ===" (map item-line (apply concat schemas)))))))

(defn- estimate-tokens
  "A rough token count: four characters for each token."
  [lines]
  (quot (+ 3 (reduce + (map #(inc (count %)) lines))) 4))

(defn- truncate
  "Keep the lines that fit in `max-tokens` and add a line that says how many were cut."
  [lines max-tokens]
  (let [budget (* 4 (max 0 (- max-tokens 20)))
        kept   (->> (reductions + (map #(inc (count %)) lines))
                    (take-while #(<= % budget))
                    count
                    (max 1))]
    (concat (take kept lines)
            [(str "# TRUNCATED: " (- (count lines) kept) " more lines do not fit in max_tokens")])))

;;; ----------------------------------------------------- Structure -----------------------------------------------------

(defn- first-middle-last
  "At most three items of `xs`: the first, the middle and the last."
  [xs]
  (let [xs (vec xs)
        n  (count xs)]
    (vec (distinct (map xs (cond
                             (zero? n) []
                             (= n 1)   [0]
                             (= n 2)   [0 1]
                             :else     [0 (quot n 2) (dec n)]))))))

(defn- text-of [x]
  (cond
    (nil? x)     nil
    (keyword? x) (u/qualified-name x)
    :else        (str x)))

(defn- structure-column
  "One column of a family. `:pk` is true for a primary key declared in the database or marked `type/PK` in
  Metabase. `:database_is_pk` is true only for a primary key declared in the database. `:pk_enforced` is included
  when the primary key's enforcement state in the warehouse is known."
  [{:keys [base_type semantic_type database_is_pk pk_enforced fk_target], column-name :name}]
  (m/assoc-some {:name column-name, :base_type (type-name base_type)}
                :semantic_type  (some-> semantic_type type-name)
                :pk             (when (or database_is_pk (= "PK" (some-> semantic_type type-name))) true)
                :database_is_pk (when database_is_pk true)
                :pk_enforced    (when (and database_is_pk (boolean? pk_enforced)) pk_enforced)
                :fk_target      fk_target))

(defn- structure-family
  "One table family of a schema group, as data. `table-of` finds a table by schema and name."
  [{:keys [text n names]} first-schema sample-schemas table-of]
  (let [members        (keep #(table-of first-schema %) (first-middle-last names))
        representative (first members)
        estimates      (keep #(:estimated_row_count (table-of first-schema %)) names)
        byte-estimates (keep #(:estimated_bytes (table-of first-schema %)) names)]
    (m/assoc-some {:template text
                   :tables   n
                   :members  (mapv #(select-keys % [:id :schema :name]) members)
                   ;; the representative table in the other sampled schemas of the group
                   :copies   (vec (for [schema (rest sample-schemas)
                                        :let   [table (table-of schema (:name representative))]
                                        :when  table]
                                    (select-keys table [:id :schema :name])))
                   :columns  (mapv structure-column (:fields representative))}
                  :estimated_rows          (when (seq estimates) (reduce + estimates))
                  :estimated_bytes         (when (seq byte-estimates) (reduce + byte-estimates))
                  :table_type              (:table_type representative)
                  :database_require_filter (when (:database_require_filter representative) true)
                  :entity_type             (text-of (:entity_type representative))
                  :data_layer              (text-of (:data_layer representative))
                  :data_authority          (text-of (:data_authority representative))
                  :data_source             (text-of (:data_source representative))
                  :transform_target        (when (:transform_target representative) true))))

(defn- structure
  "The schema groups and table families behind the text, as data. One schema group holds the schemas that have exactly
  the same entries. Its families are read from its first schema.

  The structure can have more families than the text has table lines (`:entries`). A schema that the text writes as
  differences from a shared base has only its added lines in the text, but every one of its families here.

  A family has the `:template` text, the number of `:tables` it stands for in one schema, up to three `:members` (the
  first, middle and last table by name; the first is the representative), the `:columns` of the representative, and
  the representative's table in up to two other schemas of the group (`:copies`). `table-signature` gives the column
  signature of a table: only tables with the same signature can be one family, as in the text."
  [tables distinct-schemas table-signature]
  (let [table-of (let [index (into {} (map (juxt (juxt #(or (:schema %) "") :name) identity)) tables)]
                   (fn [schema table-name] (index [schema table-name])))
        tables-of (group-by #(or (:schema %) "") tables)]
    {:schema_groups
     (vec (for [{:keys [schemas]} distinct-schemas
                :let [first-schema (first schemas)
                      samples      (first-middle-last schemas)]]
            {:schemas  schemas
             :families (vec (sort-by :template
                                     (for [[_ same-columns] (group-by table-signature (tables-of first-schema))
                                           template         (templates-with-names (map :name same-columns) max-listed-runs)]
                                       (structure-family template first-schema samples table-of))))}))}))

(defn inventory
  "Compress `tables` into a text inventory of the Database `database-name`.

  `tables` is a sequence of `{:schema ... :name ... :fields [{:name ... :base_type ...} ...]}`. The caller decides
  which tables and fields to pass (hidden tables, sensitive fields, permissions). The order of `:fields` is the order
  in which columns are written.

  Options:

  - `:max-tokens` (default [[default-max-tokens]]): when the text is longer, the column signatures are folded to
    counts and the first column names. When it is still longer, the longest schemas are folded to one line of table
    names each, so that every schema stays in the text. When it is still longer, lines are cut from the end.
  - `:structure?` (default false): also return `:structure`, the schema groups and table families as data. It is
    never folded or cut. For it, tables can also have `:id`, `:estimated_row_count`, `:entity_type`, `:data_layer`,
    `:data_authority`, `:data_source` and `:transform_target`, and fields `:semantic_type`, `:database_is_pk` and
    `:fk_target`.

  Returns:

  - `:inventory`          the text
  - `:schemas`            number of schemas
  - `:tables`             number of tables
  - `:entries`            number of table lines in the text; one line can stand for many tables
  - `:estimated_tokens`   length of the text divided by four
  - `:signatures_folded`  true when the column types were left out to fit `:max-tokens`
  - `:schemas_folded`     number of schemas whose table lines were folded to one line to fit `:max-tokens`
  - `:truncated`          true when lines were cut to fit `:max-tokens`
  - `:structure`          only with `:structure?`"
  [database-name tables & {:keys [max-tokens structure?] :or {max-tokens default-max-tokens}}]
  (let [;; tables with the same fields in the same order share one vector, so the sort runs once for each shape
        pairs-of      (memoize (fn [fields] (mapv (juxt :name (comp type-name :base_type)) fields)))
        signature-of  (memoize (fn [fields] (column-signature fields)))
        tables        (sort-by (juxt #(or (:schema %) "") :name) tables)
        ;; the column order shown for a signature comes from its first table
        display-order (reduce (fn [m {:keys [fields]}]
                                (let [signature (signature-of fields)]
                                  (cond-> m
                                    (not (contains? m signature)) (assoc signature (pairs-of fields)))))
                              {}
                              tables)
        schemas       (distinct-schemas tables (comp signature-of :fields))
        items         (body-items schemas)
        entry-count   (count (filter vector? (concat (apply concat (:bases items)) (apply concat (:schemas items)))))
        schema-count  (reduce + (map (comp count :schemas) schemas))
        header        (format "# DATABASE: %s (%,d schemas, %,d physical tables -> %,d logical entries)"
                              database-name schema-count (count tables) entry-count)
        full          (render header items display-order false)
        fold?         (> (estimate-tokens full) max-tokens)
        lines         (if fold? (render header items display-order true) full)
        [items folded] (if (> (estimate-tokens lines) max-tokens)
                         (fold-schemas items display-order max-tokens (* 4 (estimate-tokens lines)))
                         [items 0])
        lines         (if (pos? folded) (render header items display-order true) lines)
        truncate?     (> (estimate-tokens lines) max-tokens)
        lines         (if truncate? (truncate lines max-tokens) lines)]
    (cond-> {:inventory         (str/join "\n" lines)
             :schemas           schema-count
             :tables            (count tables)
             :entries           entry-count
             :estimated_tokens  (estimate-tokens lines)
             :signatures_folded fold?
             :schemas_folded    folded
             :truncated         truncate?}
      structure? (assoc :structure (structure tables schemas (comp signature-of :fields))))))
