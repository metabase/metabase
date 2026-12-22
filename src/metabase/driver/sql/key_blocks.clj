(ns metabase.driver.sql.key-blocks
  "Key blocks: a sample of a table read as many short runs of rows at points spread over an ordered key, for a SQL
  driver whose database has no good built-in sample.

  The key range is cut into equal parts, one run for each part. The first run reads up from the lowest key, the runs of
  the middle parts read up from a random point of their part, and the last run reads down from the highest key, so the
  sample has the true first and last rows. Each run reads only the rows of its own part, so runs never overlap: a
  middle run is `WHERE key >= start AND key < end ORDER BY key LIMIT n`, which an index on the key reads in order and
  stops.

  The runs are read in two statements. The first takes only the keys of each run, which give its density (see
  [[run-density]]). The second takes the rows, with a limit for each run from its share of the densities (see
  [[arm-limits]]), and gives them straight to the reducing function."
  (:refer-clojure :exclude [get-in mapv some])
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [get-in mapv some]])
  (:import
   (java.time Instant LocalDate LocalDateTime OffsetDateTime ZoneOffset)
   (java.util Random)))

(set! *warn-on-reflection* true)

(def ^:private default-run-count
  "How many runs a sample reads."
  200)

(def ^:private max-run-length-factor
  "How much longer than the first read a run of the second read can be, for the densest runs of an uneven key."
  4)

(def ^:private max-clipped
  "The part of the sample size that the cap of [[max-run-length-factor]] may cut from the second read; above it, the
  key is too uneven for key blocks, and the driver declines."
  0.2)

(def ^:private min-row-count-factor
  "How many times the sample size a table must have for key blocks."
  ;; a run reads only its own part, so on a table not much larger than the sample the runs cut at the ends of their
  ;; parts read much less than the sample size, and the first rows read most of the table anyway
  3)

(mu/defn large-enough? :- :boolean
  "Whether a table with the row count estimate `row-count` is large enough for key blocks with a sample of `rows`
  rows: at least [[min-row-count-factor]] times the sample size. A driver checks this before it looks for the key."
  [{:keys [rows row-count]} :- [:map [:rows pos-int?] [:row-count {:optional true} [:maybe :int]]]]
  (boolean (and row-count (>= row-count (* min-row-count-factor rows)))))

(def ^:private max-read-sql-length
  "The longest SQL, in characters, of the read of the rows, estimated as the compiled sample query times the number of
  runs; above it the driver declines. The read repeats the sample query in each run, so it grows with the columns:
  1 MB is about 200 to 300 columns at 200 runs."
  1000000)

(def ^:private key-alias "mb_sample_key")
(def ^:private run-alias "mb_sample_run")

;;; ------------------------------------------------ Keys as numbers -------------------------------------------------

(defn- ->number
  "`k`, a value of the key, as a number on a scale where the distance between two keys means something: the number
  itself, days for a date, milliseconds for a date and time. nil for a value of another type."
  [k]
  (condp instance? k
    Number         (double k)
    LocalDate      (double (.toEpochDay ^LocalDate k))
    LocalDateTime  (double (.toEpochMilli (.toInstant ^LocalDateTime k ZoneOffset/UTC)))
    OffsetDateTime (double (.toEpochMilli (.toInstant ^OffsetDateTime k)))
    nil))

(defn- integral?
  "Whether the keys like `k` are whole numbers on the scale of [[->number]], so that the smallest step is 1."
  [k]
  (or (integer? k) (not (number? k))))

(defn- number->
  "The key value at `x` on the scale of [[->number]], of the same type as `like`: rounded up to a whole step for a key
  of whole steps, so that a run starts inside its part."
  [like x]
  (let [step (Math/ceil (double x))]
    (condp instance? like
      Long           (long step)
      Integer        (int step)
      BigInteger     (biginteger step)
      BigDecimal     (bigdec x)
      LocalDate      (LocalDate/ofEpochDay (long step))
      LocalDateTime  (LocalDateTime/ofInstant (Instant/ofEpochMilli (long step)) ZoneOffset/UTC)
      OffsetDateTime (OffsetDateTime/ofInstant (Instant/ofEpochMilli (long step)) (.getOffset ^OffsetDateTime like))
      (double x))))

;;; ---------------------------------------------- Runs and their weights ----------------------------------------------

(defn- part-bounds
  "The bounds of `runs` equal parts of the key range from `lo` to `hi`, as `runs + 1` numbers from `lo` to `hi`."
  [lo hi runs]
  (let [width (/ (- hi lo) runs)]
    (conj (mapv #(+ lo (* width %)) (range runs)) hi)))

(defn- run-starts
  "The start of the ascending run of each part but the last: a random point of the part, as a number. The first run
  starts at the lowest key. The last part is read down from its upper bound."
  [bounds ^Random random]
  (into [(first bounds)]
        (map (fn [i]
               (let [lower (nth bounds i)]
                 (+ lower (* (.nextDouble random) (- (nth bounds (inc i)) lower))))))
        (range 1 (- (count bounds) 2))))

(defn- run-density
  "The rows of a run over the part of the key range that they cover, from its `start`: for a middle run, the start
  point as sent to the database.

  A run that read its full `length` covers the range up to its farthest key: its largest, or its smallest for the
  descending run, since a `UNION ALL` does not promise the order of its rows. A run that stopped at the end of its part
  covers the rest of the part. `step` is the smallest distance between two keys: 1 for whole numbers."
  [{:keys [start end run-keys descending?]} length step]
  (let [n (count run-keys)]
    (if (zero? n)
      0.0
      (let [reach (if (= n length)
                    (if descending? (- start (apply min run-keys)) (- (apply max run-keys) start))
                    (if descending? (- start end) (- end start)))]
        (/ n (max (+ reach step) step))))))

(defn- arm-limits
  "The limit of each run of the second read: its share of the total density times `rows`, at most
  [[max-run-length-factor]] times `length`, at least one for a run with rows, and at most the rows of its part for a
  run that stopped at the end of its part. Returns the limits and how many rows the length cap cut."
  [runs length step rows]
  (let [densities (mapv #(run-density % length step) runs)
        total     (reduce + densities)
        cap       (* max-run-length-factor length)]
    (reduce (fn [{:keys [limits clipped]} [{:keys [run-keys]} density]]
              (let [n     (count run-keys)
                    ideal (if (zero? total) 0.0 (/ (* rows density) total))
                    limit (cond-> (if (zero? n) 0 (max 1 (min cap (Math/round (double ideal)))))
                            (< 0 n length) (min n))]
                {:limits  (conj limits limit)
                 :clipped (+ clipped (max 0.0 (- ideal cap)))}))
            {:limits [] :clipped 0.0}
            (map vector runs densities))))

;;; --------------------------------------------------- The query ----------------------------------------------------

(defn- base-query
  "The sample query of sync for `cols` of `table`, with no limit, not even the default one, no remapped columns, and
  the key `key-col` as its last column."
  [mp table cols key-col truncation-size]
  ;; with a limit, the database would not merge the query into the run around it, and each run would read the whole
  ;; table; with explicit fields, `lib/expression` adds the new expression as the last field
  (-> (table-rows-sample/table-rows-sample-query mp table cols (cond-> {:limit nil}
                                                                 truncation-size
                                                                 (assoc :truncation-size truncation-size)))
      (lib/expression key-alias key-col)
      (assoc-in [:middleware :disable-remaps?] true)
      qp/disable-max-results))

(defn- compile-base-query
  "`query` of [[base-query]] compiled, `{:query sql, :params params}`, with `:key-name`, the name of its key column.
  That name is not [[key-alias]] when the table has a column of that name."
  [query]
  (assoc (qp.compile/compile query)
         :key-name (:lib/desired-column-alias (peek (vec (lib/returned-columns query))))))

(defn- runs-sql
  "One statement that reads `runs` around the compiled sample query `{:query sql, :params params, :key-name k}`: an arm
  of `UNION ALL` for each run with a limit above 0. Each arm tags its rows with its run number. The statement has a
  limit of its own, so that a session limit such as `sql_select_limit` does not cut it."
  [driver {sql :query params :params key-name :key-name} runs limits]
  (let [k    (str "b." (sql.u/quote-name driver :field key-name))
        run  (sql.u/quote-name driver :field run-alias)
        arms (for [[i {:keys [conditions descending?]} limit] (map vector (range) runs limits)
                   :when (pos? limit)]
               {:sql    (format "(SELECT %d AS %s, b.* FROM (%s) b WHERE %s ORDER BY %s %s LIMIT %d)"
                                i run sql
                                (str/join " AND " (map #(str k " " (first %) " ?") conditions))
                                k (if descending? "DESC" "ASC") limit)
                :params (mapv second conditions)})]
    {:query  (str (str/join " UNION ALL " (map :sql arms)) " LIMIT " (reduce + limits))
     :params (into [] (mapcat #(into (vec params) (:params %))) arms)}))

(defn- native-query
  "The native query `{:query sql, :params params}` on the Database `database-id`, for sync."
  [database-id {:keys [query params]}]
  {:lib/type   :mbql/query
   :database   database-id
   :stages     [{:lib/type :mbql.stage/native :native query :params params}]
   :middleware {:format-rows? false :skip-results-metadata? true}
   :info       {:context :table-rows-sample}})

(defn- query-rows
  "The rows of `query`."
  [query]
  ;; a query of its own channel, so that it does not close the cancel channel that the queries after it need
  (get-in (qp.pipeline/do-with-own-canceled-chan #(qp/process-query query)) [:data :rows]))

(defn- key-range
  "The lowest and highest value of `key-col` of `table`. An index on the key gives them with no scan."
  [mp table key-col]
  (first (query-rows (-> (lib/query mp table)
                         (lib/aggregate (lib/min key-col))
                         (lib/aggregate (lib/max key-col))
                         (assoc :middleware {:format-rows? false :skip-results-metadata? true})))))

(defn- read-keys
  "The first read: the runs of `plan`, each read to `length` rows, with `:run-keys`, the numbers of its keys."
  [driver database-id {:keys [keys-compiled runs]} length]
  (let [sql    (runs-sql driver keys-compiled runs (repeat (count runs) length))
        by-run (group-by first (query-rows (native-query database-id sql)))]
    (mapv (fn [i run]
            (assoc run :run-keys (mapv #(->number (peek %)) (get by-run i))))
          (range) runs)))

(defn- stream-rows
  "The second read: the rows of the runs of `plan` with `limits`, reduced with `rff` with only the sample columns.
  Returns the result of the reduction and the number of rows."
  [driver database-id {:keys [compiled runs]} limits rff]
  (let [kept    (volatile! 0)
        ;; a row is the run number, the sample columns, then the key
        columns #(subvec (vec %) 1 (dec (count %)))
        result  (qp.pipeline/do-with-own-canceled-chan
                 #(qp/process-query
                   (native-query database-id (runs-sql driver compiled runs limits))
                   (fn [metadata]
                     (let [rf (rff (update metadata :cols columns))]
                       (fn
                         ([] (rf))
                         ([acc] (rf acc))
                         ([acc row]
                          (vswap! kept inc)
                          (rf acc (columns row))))))))]
    {:result result :kept @kept}))

(defn- key-column
  "The column of `table` named `key-name`, when it is a number, a date, or a date and time, and has no coercion."
  [mp table-id key-name]
  ;; a coerced key compiles to an expression that no index reads
  (m/find-first (fn [col]
                  (and (= key-name (:name col))
                       (nil? (:coercion-strategy col))
                       (some #(isa? ((some-fn :effective-type :base-type) col) %)
                             [:type/Number :type/Date :type/DateTime])))
                (lib.metadata/fields mp table-id)))

(defn- run-plan
  "The `runs` runs of a sample of the key from `lo` to `hi`, or nil when the key cannot have them: when it is of a type
  with no distance, or a key of whole numbers with fewer than 2 values for each run, such as the first column of a key
  of several columns with few values.

  Each run is a map of `:start` and `:end`, the numbers that bound its part for [[run-density]]; `:descending?`; and
  `:conditions`, the `[operator key-value]` pairs that bound it in SQL. The first run has no lower bound and the last
  no upper bound, since no row lies below `lo` or above `hi`: a key value read and sent back can change on the way."
  [lo hi runs seed]
  (let [lo-n (->number lo)
        hi-n (->number hi)]
    (when (and lo-n hi-n (< lo-n hi-n) (>= runs 2)
               (not (and (integral? lo) (< (- hi-n lo-n) (* 2 runs)))))
      (let [bounds (part-bounds lo-n hi-n runs)
            starts (run-starts bounds (if seed (Random. (long seed)) (Random.)))
            ;; the bounds between the parts, as keys of the key's type
            cuts   (mapv #(number-> lo (nth bounds %)) (range 1 runs))
            last-i (dec runs)]
        {:runs (mapv (fn [i]
                       (cond
                         (zero? i)    {:start lo-n :end (nth bounds 1) :conditions [["<" (first cuts)]]}
                         (= i last-i) {:start       hi-n
                                       :end         (nth bounds last-i)
                                       :descending? true
                                       :conditions  [[">=" (peek cuts)]]}
                         :else        (let [start (number-> lo (nth starts i))]
                                        {:start      (->number start)
                                         :end        (nth bounds (inc i))
                                         :conditions [[">=" start] ["<" (nth cuts i)]]})))
                     (range runs))
         :step (if (integral? lo) 1.0 (* 1e-9 (- hi-n lo-n)))}))))

(defn- block-sample
  "Read the key blocks of `plan` for `fields` of `table`, or decline when the read of the rows would be longer than
  [[max-read-sql-length]] or the key is too uneven."
  [driver mp table-md fields key-col rff plan {:keys [rows row-count truncation-size]}]
  (let [database-id (:db-id table-md)
        runs        (count (:runs plan))
        cols        (mapv #(lib.metadata/field mp (:id %)) fields)
        compiled    (compile-base-query (base-query mp table-md cols key-col truncation-size))]
    (if (> (* runs (count (:query compiled))) max-read-sql-length)
      {:method :first-rows}
      (let [length (long (Math/ceil (/ rows (double runs))))
            plan   (assoc plan
                          :keys-compiled (compile-base-query (base-query mp table-md [key-col] key-col nil))
                          :compiled      compiled)
            {:keys [limits clipped]} (arm-limits (read-keys driver database-id plan length) length (:step plan) rows)]
        (if (or (> clipped (* max-clipped rows)) (zero? (reduce + limits)))
          {:method :first-rows}
          (let [{:keys [result kept]} (stream-rows driver database-id plan limits rff)]
            {:method   :block
             :runs     (count (filter pos? limits))
             :fraction (/ kept (double row-count))
             :result   result}))))))

(mu/defn sample :- [:or ::driver/table-random-sample.result [:map {:closed true} [:method [:= :first-rows]]]]
  "The [[metabase.driver/table-random-sample]] of key blocks for `fields` of `table`, read on its column `key-name`,
  which must have an index that reads it in order and no repeated values: about `(:rows opts)` rows in
  `(:runs opts 200)` runs. The sample sends three statements: the lowest and highest key, then the two reads.

  Declines, so that sync reads the first rows, when the table has no row count estimate or fewer than
  [[min-row-count-factor]] times the sample size; when the read of the rows would be longer than
  [[max-read-sql-length]]; when the key is not a number, a date, or a date and time, or has a
  coercion; when the key has no range to place the runs in; or when the key is so uneven that the cap on the length
  of a run would cut more than [[max-clipped]] of the sample size. `:seed` in `opts` makes the start points
  repeatable."
  [driver   :- :keyword
   table    :- :map
   fields   :- [:sequential :map]
   key-name :- :string
   rff      :- fn?
   {:keys [runs seed] :or {runs default-run-count} :as opts}
   :- [:map
       [:rows            pos-int?]
       [:row-count       {:optional true} [:maybe :int]]
       [:truncation-size {:optional true} [:maybe pos-int?]]
       [:runs            {:optional true} pos-int?]
       [:seed            {:optional true} :int]]]
  (let [mp       (lib-be/application-database-metadata-provider (:db_id table))
        table-md (lib.metadata/table mp (:id table))
        key-col  (when (large-enough? opts)
                   (key-column mp (:id table) key-name))
        plan     (when key-col
                   (let [[lo hi] (key-range mp table-md key-col)]
                     (run-plan lo hi runs seed)))]
    (if plan
      (block-sample driver mp table-md fields key-col rff plan opts)
      {:method :first-rows})))
