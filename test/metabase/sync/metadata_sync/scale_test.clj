(ns metabase.sync.metadata-sync.scale-test
  "A metadata copy at real size, and on the hard shapes, from one Database of this instance to another, through the
  real request, JSON and merge code.

  The large cases take minutes, so they run only with the env var `MB_METADATA_SYNC_SCALE_TEST=true` (in the REPL,
  bind [[*scale?*]]). A small version of each shape runs always. The fixture is written to the app DB in bulk, by table
  name: no model hooks run, so the sender's Tables have no permissions and no search entries, which a copy does not
  need."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.search.core :as search]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.links :as links]
   [metabase.sync.metadata-sync.receive :as receive]
   [metabase.sync.metadata-sync.send :as send]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   ;; for the settings that a Table insert reads, such as `humanization-strategy`, when this namespace runs alone
   [metabase.test]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (clojure.lang ExceptionInfo)
   (java.lang.management ManagementFactory MemoryPoolMXBean MemoryType)
   (java.text Normalizer Normalizer$Form)
   (java.util Random)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:dynamic *scale?*
  "Whether the large cases run. They take minutes, so CI does not run them."
  (= "true" (System/getenv "MB_METADATA_SYNC_SCALE_TEST")))

(def last-results
  "The numbers of the last run of each case, by case name, to read in the REPL."
  (atom {}))

;;; ------------------------------------------------ Fixture ------------------------------------------------

(def ^:private fixture-time
  (t/offset-date-time 2026 1 1 0 0 0 0 (t/zone-offset 0)))

(def ^:private later
  "A time after every fixture write, so that a change moves the change tokens, and before 2038, the last year a MySQL
  TIMESTAMP holds."
  (t/offset-date-time 2037 1 1 0 0 0 0 (t/zone-offset 0)))

(def ^:private field-types
  [["type/Integer" "int4"
    (str "{\"global\":{\"distinct-count\":%d,\"nil%%\":0.0},\"type\":{\"type/Number\":"
         "{\"min\":1.0,\"q1\":250.5,\"q3\":750.5,\"max\":1000.0,\"sd\":288.8,\"avg\":500.5}}}")]
   ["type/Text" "varchar"
    (str "{\"global\":{\"distinct-count\":%d,\"nil%%\":0.01},\"type\":{\"type/Text\":"
         "{\"percent-json\":0.0,\"percent-url\":0.0,\"percent-email\":0.0,\"percent-state\":0.0,"
         "\"average-length\":12.4}}}")]
   ["type/DateTime" "timestamp"
    (str "{\"global\":{\"distinct-count\":%d,\"nil%%\":0.0},\"type\":{\"type/DateTime\":"
         "{\"earliest\":\"2020-01-01T00:00:00Z\",\"latest\":\"2025-12-31T23:59:59Z\"}}}")]
   ["type/Float" "float8"
    (str "{\"global\":{\"distinct-count\":%d,\"nil%%\":0.2},\"type\":{\"type/Number\":"
         "{\"min\":0.0,\"q1\":1.5,\"q3\":9.5,\"max\":99.9,\"sd\":4.2,\"avg\":5.5}}}")]
   ["type/Boolean" "bool" "{\"global\":{\"distinct-count\":%d,\"nil%%\":0.0}}"]])

(defn- insert-in-batches!
  "Insert `rows`, which all have the same keys, into the app DB table `table` in batches."
  [table rows]
  (doseq [batch (partition-all 500 rows)]
    (t2/insert! table (vec batch))))

(defn- table-row [db-id {:keys [schema name row-count description]}]
  {:db_id               db-id
   :schema              schema
   :name                name
   :display_name        (u/truncate (str/capitalize (str/replace name "_" " ")) 256)
   :description         description
   :entity_type         "entity/GenericTable"
   :active              true
   :initial_sync_status "complete"
   :estimated_row_count row-count
   :created_at          fixture-time
   :updated_at          fixture-time})

(defn- field-row [table-id position {:keys [name type-index distinct-count description fk-target-id semantic-type]}]
  (let [[base-type database-type fingerprint] (field-types type-index)]
    {:table_id            table-id
     :name                name
     :display_name        (u/truncate (str/capitalize (str/replace name "_" " ")) 254)
     :description         description
     :base_type           base-type
     :effective_type      base-type
     :database_type       database-type
     :semantic_type       (or semantic-type (when fk-target-id "type/FK"))
     :fk_target_field_id  fk-target-id
     :position            position
     :database_position   position
     :custom_position     0
     :visibility_type     "normal"
     :has_field_values    (when (= 1 type-index) "auto-list")
     :preview_display     true
     :database_is_nullable true
     :fingerprint         (format fingerprint distinct-count)
     :fingerprint_version 5
     :last_analyzed       fixture-time
     :active              true
     :created_at          fixture-time
     :updated_at          fixture-time}))

(defn- field-ids
  "The ids of the Fields of the Tables with `table-ids`, by `[table-id field-name]`."
  [table-ids]
  (into {}
        (comp (mapcat #(t2/query {:select [:id :table_id :name] :from [:metabase_field] :where [:in :table_id %]}))
              (map (fn [{:keys [id table_id name]}] [[table_id name] id])))
        (partition-all 1000 table-ids)))

(defn add-sender-tables!
  "Write the Tables of `specs` to the Database with `db-id`, in bulk, and return their ids by key. A spec is
  `{:schema :name :row-count :fields [field-spec ...]}`. A field spec is `{:name :type-index :distinct-count}`, with
  optional `:fk [schema table]` (an FK to that Table's Field `id`), `:values` (a `:full` FieldValues row), or
  `:person-set? true` (a settings row that marks its description as set). An FK target must be in `specs` or already in
  `existing`, ids by key."
  ([db-id specs]
   (add-sender-tables! db-id specs {}))
  ([db-id specs existing]
   (let [specs      (vec specs)
         table-ids  (merge existing
                           (zipmap (map (juxt :schema :name) specs)
                                   (mapcat #(t2/insert-returning-pks! :metabase_table
                                                                      (mapv (partial table-row db-id) %))
                                           (partition-all 500 specs))))
         field-rows (fn [fk?]
                      (for [{:keys [fields] :as spec} specs
                            :let                      [table-id (table-ids ((juxt :schema :name) spec))]
                            [position field]          (map-indexed vector fields)
                            :when                     (= fk? (some? (:fk field)))]
                        [table-id position field]))]
     (insert-in-batches! :metabase_field (for [[table-id position field] (field-rows false)]
                                           (field-row table-id position field)))
     (let [id-of (field-ids (vals table-ids))]
       (insert-in-batches! :metabase_field (for [[table-id position {:keys [fk] :as field}] (field-rows true)]
                                             (field-row table-id position
                                                        (assoc field :fk-target-id (id-of [(table-ids fk) "id"])))))
       (let [id-of     (field-ids (vals (select-keys table-ids (map (juxt :schema :name) specs))))
             with-key  (for [spec specs field (:fields spec)]
                         [(id-of [(table-ids ((juxt :schema :name) spec)) (:name field)]) field])]
         (insert-in-batches! :metabase_fieldvalues
                             (for [[field-id {:keys [values]}] with-key
                                   :when values]
                               {:field_id              field-id
                                :type                  "full"
                                :values                (json/encode values)
                                :has_more_values       false
                                :created_at            fixture-time
                                :updated_at            fixture-time
                                :last_used_at          fixture-time}))
         (insert-in-batches! :metabase_field_user_settings
                             (for [[field-id field] with-key
                                   :when (:person-set? field)]
                               {:field_id        field-id
                                :description     (:description field)
                                :description_set true
                                :created_at      fixture-time
                                :updated_at      fixture-time}))))
     table-ids)))

;;; ------------------------------------------------ Shapes ------------------------------------------------

(defn- category-values [^Random rnd n width]
  (vec (for [i (range n)] (str "value " i " " (apply str (repeat (inc (.nextInt rnd (int width))) "x"))))))

(defn realistic-specs
  "About `tables-per-schema` x `schemas` Tables with 3 to 38 Fields each (20 on average): an `id` and a `name`, FKs on
  about 3% of the other Fields (to a Table of the same schema), `:full` FieldValues on about 5% of them, and
  internal remaps), about 1% person-set Fields."
  [{:keys [schemas tables-per-schema seed] :or {seed 42}}]
  (let [rnd (Random. seed)]
    (vec (for [s (range schemas)
               i (range tables-per-schema)
               :let [schema   (format "schema_%02d" s)
                     n-fields (+ 3 (.nextInt rnd 36))]]
           {:schema    schema
            :name      (format "table_%04d" i)
            :row-count (.nextInt rnd 10000000)
            :fields    (vec (concat
                             [{:name "id" :type-index 0 :distinct-count 1000 :semantic-type "type/PK"}
                              {:name "name" :type-index 1 :distinct-count 900 :semantic-type "type/Name"}]
                             (for [f (range 2 n-fields)
                                   :let [type-index (.nextInt rnd (count field-types))
                                         roll       (.nextInt rnd 100)]]
                               (cond-> {:name           (str "column_" f)
                                        :type-index     type-index
                                        :distinct-count (.nextInt rnd 5000)}
                                 (< roll 3)
                                 (assoc :fk [schema (format "table_%04d" (.nextInt rnd (int tables-per-schema)))])

                                 (<= 3 roll 7)
                                 (assoc :values (category-values rnd (+ 5 (.nextInt rnd 45)) 12))

                                 (= roll 8)
                                 (assoc :person-set? true :description "Set by a person")))))}))))

(def ^:private sort-names
  "Names that a database collation and Clojure's `compare` order differently: case, accents, spaces and underscores,
  and a character outside the Basic Multilingual Plane."
  ["a" "B" "_x" "é" "Z" "a b" "a_b" "aB" "\uD835\uDD18" "ä" "ab"])

(defn- mysql-name
  "`s` as a MySQL app DB compares it in a unique index: without case or accents."
  [s]
  (some-> s (Normalizer/normalize Normalizer$Form/NFD) (str/replace #"\p{M}" "") u/lower-case-en))

(defn- app-db-holds
  "`specs` without the Tables and Fields that the app DB takes as one with an earlier one: on MySQL, the names that
  differ only by case or accents."
  [specs]
  (if (= :mysql (mdb/db-type))
    (->> specs
         (m/distinct-by (juxt (comp mysql-name :schema) (comp mysql-name :name)))
         (mapv #(update % :fields (fn [fields] (vec (m/distinct-by (comp mysql-name :name) fields))))))
    specs))

(defn horror-specs
  "The hard shapes, scaled by `n`: one schema with `(* 30 n)` Tables of one to three Fields and `n` of none; three
  Tables of `wide` Fields and one of `widest`; Tables and Fields with the longest names the app DB allows; Tables that
  differ only by case; a nil and an empty schema (the app DB's unique index takes them as one, so not with one
  name); a FieldValues row near the size limit; and names that a
  database collation and Clojure sort differently."
  [{:keys [n wide widest values-chars sort-tables] :or {values-chars 99000 sort-tables 11}}]
  (let [small    (fn [schema table-name n-fields]
                   {:schema schema :name table-name
                    :fields (vec (for [f (range n-fields)] {:name (if (zero? f) "id" (str "c" f)) :type-index (mod f 5)
                                                            :distinct-count 10}))})
        wide-one (fn [table-name n-fields]
                   {:schema "wide" :name table-name :row-count 1
                    :fields (vec (for [f (range n-fields)]
                                   {:name (format "column_%05d" f) :type-index (mod f 5) :distinct-count f}))})
        long-of  (fn [prefix n-chars] (u/truncate (apply str prefix (repeat n-chars "x")) n-chars))
        n-values (quot values-chars 100)]
    (vec (concat
          (for [i (range (* 30 n))] (small "many" (format "t%06d" i) (inc (mod i 3))))
          (for [i (range n)] (small "many" (format "empty_%06d" i) 0))
          [(wide-one "wide_a" wide) (wide-one "wide_b" wide) (wide-one "wide_c" wide) (wide-one "widest" widest)]
          (for [i (range 5)]
            {:schema (long-of (str "long_schema_" i "_") 254)
             :name   (long-of (str "long_table_" i "_") (if (= :mysql (mdb/db-type)) 254 256))
             :fields (vec (for [f (range 3)] {:name (long-of (str "long_field_" f "_") 254) :type-index 1
                                              :distinct-count 1}))})
          [(small "case" "Orders" 2) (small "case" "orders" 3) (small "case" "ORDERS" 4)
           {:schema "case" :name "fields"
            :fields [{:name "id" :type-index 0 :distinct-count 1} {:name "ID" :type-index 1 :distinct-count 1}
                     {:name "Id" :type-index 2 :distinct-count 1}]}
           (small nil "no_schema" 2) (small "" "empty_schema" 3)
           {:schema "values" :name "big_list" :row-count 100
            :fields [{:name "id" :type-index 0 :distinct-count 1}
                     {:name "category" :type-index 1 :distinct-count n-values
                      :values (vec (for [i (range n-values)] (format "%-96d end" i)))}]}]
          (for [s sort-names
                t (take sort-tables sort-names)]
            (small (str "sort " s) (str "table " t) 2))))))

;;; ------------------------------------------------ Measuring ------------------------------------------------

(defn- heap-pools []
  (filter #(= MemoryType/HEAP (.getType ^MemoryPoolMXBean %)) (ManagementFactory/getMemoryPoolMXBeans)))

(defn- used-heap-mb []
  (System/gc)
  (quot (.getUsed (.getHeapMemoryUsage (ManagementFactory/getMemoryMXBean))) 1048576))

(defn- measure
  "Call `thunk` and return `[result {:ms :heap-before-mb :heap-after-mb :peak-mb}]`. The peak is the sum of the heap
  pools' peaks, so it is an upper bound."
  [thunk]
  (let [before (used-heap-mb)
        _      (doseq [^MemoryPoolMXBean pool (heap-pools)] (.resetPeakUsage pool))
        start  (System/nanoTime)
        result (thunk)
        ms     (quot (- (System/nanoTime) start) 1000000)
        peak   (quot (reduce + (map #(.getUsed (.getPeakUsage ^MemoryPoolMXBean %)) (heap-pools))) 1048576)]
    [result {:ms ms :heap-before-mb before :heap-after-mb (used-heap-mb) :peak-mb peak}]))

(defn- utf8-bytes [^String s]
  (alength (.getBytes s "UTF-8")))

(defn- write-statement?
  "Whether the lower-cased `sql` writes, other than to the search index."
  [sql]
  (and (re-find #"^\s*(insert|update|delete|merge)\b" sql)
       (not (re-find #"search_index" sql))))

(defn- tally-statement [tally query]
  (let [sql    (u/lower-case-en (if (vector? query) (str (first query)) (str query)))
        params (if (vector? query) (dec (count query)) 0)
        write? (write-statement? sql)]
    (cond-> (-> tally
                (update :statements inc)
                (update :max-params max params)
                (update :max-sql-chars max (count sql)))
      (> params (:max-params tally))       (assoc :max-params-sql (u/truncate sql 160))
      write?                               (update :writes inc)
      (and write? (< (count (:write-samples tally)) 10)) (update :write-samples conj (u/truncate sql 160)))))

(def ^:private empty-tally
  {:statements 0 :writes 0 :max-params 0 :max-params-sql nil :max-sql-chars 0 :write-samples []})

(defn- sender-answer
  "What the sender's Database named `sender-name` answers to the JSON `body`, as an HTTP answer. Both Databases are in
  one app DB here, where two cannot have one name, so the request is answered for the sender's name and the answer
  gets the name of the request back."
  [sender-name body]
  (try
    (let [request (json/decode+kw body)]
      {:status 200
       :body   (json/encode (assoc (send/changes-response (assoc request :database sender-name))
                                   :database (:database request)))})
    (catch ExceptionInfo e
      (let [{:keys [status-code error-code]} (ex-data e)]
        (if status-code
          {:status status-code :body (json/encode (cond-> {:message (ex-message e)}
                                                    error-code (assoc :error-code error-code)))}
          (throw e))))))

(defn- exchange-numbers [request-body {response-body :body}]
  (let [request  (json/decode+kw request-body)
        response (json/decode+kw response-body)
        batches  (group-by :type (:batches response))
        tables   (fn [kind] (mapcat :tables (batches kind)))]
    {:request-bytes  (utf8-bytes request-body)
     :known-bytes    (utf8-bytes (json/encode (:known request)))
     :response-bytes (utf8-bytes response-body)
     :tables         (count (tables "tables"))
     :fields         (reduce + (map (comp count :fields) (tables "tables")))
     :fields-but-two (reduce + (map (comp count :fields) (drop-last 2 (tables "tables"))))
     :links-tables   (count (tables "links"))
     :links          (reduce + (map (comp count :links) (tables "links")))
     :stats-tables   (count (tables "stats"))
     :covers         (reduce + (map (comp count :covers) (:batches response)))
     :more           (:more response)}))

(defn- copy-loop!
  "Copy into the receiver's Database with `receiver-id` as the app does: build the request, send its JSON to
  `exchange!`, which returns the HTTP answer, and apply the decoded answer, while there is more. Returns the number of
  requests and the summed counts."
  [receiver-id exchange!]
  (loop [requests 1 counts {}]
    (let [{:keys [status body]}          (exchange! (json/encode (receive/request receiver-id)))
          _                              (when (not= 200 status)
                                           (throw (ex-info "the sender refused the request" {:status status})))
          {:keys [more progress] :as result} (receive/apply-response! receiver-id (json/decode+kw body))
          counts                         (merge-with + counts (:counts result))]
      (cond
        (not more)         {:requests requests :counts counts}
        (not progress)     (throw (ex-info "more without progress" {:requests requests}))
        (> requests 10000) (throw (ex-info "the copy does not end" {:requests requests}))
        :else              (recur (inc requests) counts)))))

(defn copy-measured!
  "Copy the sender's Database named `sender-name` into the Database `receiver` (`{:id :name}`) through JSON, and
  return the copy's result with the numbers of each exchange and the statements of each side."
  [sender-name receiver]
  (let [exchanges (atom [])
        side      (atom :receiver)
        tallies   (atom {:sender empty-tally :receiver empty-tally})
        execute   t2.pipeline/*transduce-execute*
        exchange! (fn [body]
                    (reset! side :sender)
                    (let [start  (System/nanoTime)
                          answer (try (sender-answer sender-name body)
                                      (finally (reset! side :receiver)))]
                      (swap! exchanges conj (assoc (exchange-numbers body answer)
                                                   :sender-ms (quot (- (System/nanoTime) start) 1000000)))
                      answer))]
    (binding [t2.pipeline/*transduce-execute* (fn [rf query-type model query]
                                                (swap! tallies update @side tally-statement query)
                                                (execute rf query-type model query))]
      (let [[result timing] (measure #(copy-loop! (:id receiver) exchange!))]
        (merge timing
               {:result    result
                :exchanges @exchanges
                :tallies   @tallies})))))

(defn summary
  "The numbers of a measured copy, in one map."
  [{:keys [result exchanges tallies ms heap-before-mb heap-after-mb peak-mb]}]
  (let [most (fn [k] (reduce max 0 (map k exchanges)))
        sum  (fn [k] (reduce + (map k exchanges)))]
    {:requests           (:requests result)
     :tables-sent        (sum :tables)
     :links-tables-sent  (sum :links-tables)
     :stats-tables-sent  (sum :stats-tables)
     :max-fields         (most :fields)
     :max-fields-but-two (most :fields-but-two)
     :max-response-bytes (most :response-bytes)
     :max-request-bytes  (most :request-bytes)
     :max-known-bytes    (most :known-bytes)
     :receiver-writes     (get-in tallies [:receiver :writes])
     :sender-writes       (get-in tallies [:sender :writes])
     :receiver-statements (get-in tallies [:receiver :statements])
     :sender-statements   (get-in tallies [:sender :statements])
     :max-params          (max (get-in tallies [:receiver :max-params]) (get-in tallies [:sender :max-params]))
     :max-params-sql      (:max-params-sql (max-key :max-params (:receiver tallies) (:sender tallies)))
     :max-sql-chars       (max (get-in tallies [:receiver :max-sql-chars]) (get-in tallies [:sender :max-sql-chars]))
     :sender-ms           (sum :sender-ms)
     :ms                 ms
     :heap-before-mb     heap-before-mb
     :heap-after-mb      heap-after-mb
     :peak-mb            peak-mb
     :counts             (:counts result)
     :write-samples      (get-in tallies [:receiver :write-samples])}))

;;; ------------------------------------------------ Comparing ------------------------------------------------

(defn database-content
  "What a copy copies of the Database with `db-id`, by Table key: its entries, its links and its stats."
  [db-id]
  (let [selected (tables/selection db-id nil)
        key-of   (into {} (map (juxt :id (juxt :schema :name))) selected)
        by-key   (fn [m] (update-keys m key-of))]
    {:entries (into {}
                    (map (fn [entry] [[(:schema entry) (:name entry)] entry]))
                    (tables/entries selected))
     :links   (by-key (links/table-links selected selected))
     :stats   (by-key (stats/table-stats selected))}))

(defn- first-difference
  "The first key of the maps `a` and `b` whose values differ, with both values truncated, or nil."
  [a b]
  (some (fn [k]
          (when (not= (get a k) (get b k))
            {:key k :sender (u/truncate (pr-str (get a k)) 400) :receiver (u/truncate (pr-str (get b k)) 400)}))
        (sort-by pr-str (distinct (concat (keys a) (keys b))))))

;;; ------------------------------------------------ Running a case ------------------------------------------------

(defn- insert-database! [db-name]
  (t2/insert-returning-pk! :model/Database {:name db-name :engine :h2 :details {} :initial_sync_status "complete"}))

(defn- delete-databases!
  "Delete the Databases with `db-ids`, with the search entries of their Tables, which a Database's delete leaves."
  [db-ids]
  (let [table-ids (t2/select-pks-vec :model/Table :db_id [:in db-ids])]
    (doseq [batch (partition-all 1000 table-ids)]
      (search/delete! :model/Table (mapv str batch)))
    (database/delete-databases! db-ids)))

(defn do-with-sender-and-receiver!
  "Call `(f sender-id sender-name receiver)` with a new sender Database and a new empty receiver Database, and delete
  both after."
  [f]
  (let [sender-name   (str "metadata-scale-sender-" (u/generate-nano-id))
        receiver-name (str "metadata-scale-receiver-" (u/generate-nano-id))
        sender-id     (insert-database! sender-name)
        receiver-id   (insert-database! receiver-name)]
    (try
      (f sender-id sender-name {:id receiver-id :name receiver-name})
      (finally
        (delete-databases! [sender-id receiver-id])))))

(defn- assert-round-trip! [sender-id receiver-id]
  (let [sender   (database-content sender-id)
        receiver (database-content receiver-id)]
    (doseq [kind [:entries :links :stats]]
      (testing (str "the receiver's " (name kind) " are the sender's")
        (is (= (count (kind sender)) (count (kind receiver))))
        (is (nil? (first-difference (kind sender) (kind receiver))))))))

(def ^:private postgres-max-params
  "The most bind params a Postgres statement can have."
  65535)

(def ^:private max-params-ceiling
  "The most bind params a statement of a copy may have: half of what Postgres allows, for margin."
  (quot postgres-max-params 2))

(defn- assert-limits! [{:keys [max-params max-params-sql max-fields-but-two]}]
  (testing "no statement comes near the bind params limit"
    (is (<= max-params max-params-ceiling) max-params-sql))
  (testing "a tables answer passes the soft limit by two Tables at most"
    (is (< max-fields-but-two blocks/response-field-limit))))

(defn- second-copy! [sender-name receiver]
  (let [numbers (summary (copy-measured! sender-name receiver))]
    (testing "a second copy with no change sends one request and writes nothing"
      (is (= 1 (:requests numbers)))
      (is (= 0 (:receiver-writes numbers)) (pr-str (:write-samples numbers)))
      (is (= 0 (:sender-writes numbers))))
    numbers))

(defn- record! [case-name phase numbers]
  (swap! last-results assoc-in [case-name phase] numbers)
  ;; a fresh test JVM writes these to logs/test-log.json
  (log/infof "Metadata copy %s %s: %s" (name case-name) (name phase) (pr-str (dissoc numbers :write-samples))))

;;; ------------------------------------------------ Realistic ------------------------------------------------

(defn- small-change!
  "On the sender: change one Table, add one, drop one, add one FK and change one FieldValues row. Returns what
  changed."
  [sender-id table-ids]
  (let [[changed dropped fk-table fv-table] (map table-ids [["schema_00" "table_0030"] ["schema_01" "table_0007"]
                                                            ["schema_02" "table_0003"] ["schema_02" "table_0009"]])
        fk-target (t2/select-one-pk :metabase_field :table_id changed :name "id")
        fv-id     (or (:id (t2/query-one {:select [:v.id]
                                          :from   [[:metabase_fieldvalues :v]]
                                          :join   [[:metabase_field :f] [:= :f.id :v.field_id]]
                                          :where  [:= :f.table_id fv-table]}))
                      (let [field-id (t2/select-one-pk :metabase_field :table_id fv-table :name "name")]
                        (t2/insert-returning-pk! :metabase_fieldvalues {:field_id field-id :type "full"
                                                                        :values "[\"x\"]" :has_more_values false
                                                                        :created_at fixture-time
                                                                        :updated_at fixture-time
                                                                        :last_used_at fixture-time})))]
    (t2/update! :metabase_field {:table_id changed :name "name"}
                {:description "Changed on the sender" :updated_at later})
    (t2/update! :metabase_table {:id dropped} {:active false :updated_at later})
    (t2/update! :metabase_field {:table_id fk-table :name "name"} {:fk_target_field_id fk-target :updated_at later})
    (t2/update! :metabase_fieldvalues {:id fv-id} {:values "[\"one\",\"two\",\"three\"]" :updated_at later})
    (add-sender-tables! sender-id [{:schema "schema_03" :name "table_0001_new" :row-count 5
                                    :fields [{:name "id" :type-index 0 :distinct-count 1}
                                             {:name "name" :type-index 1 :distinct-count 1}]}])))

(defn run-realistic!
  "Build the realistic case with `opts` (see [[realistic-specs]]), copy it three times, check each copy, and return the
  numbers by phase."
  [case-name opts]
  (do-with-sender-and-receiver!
   (fn [sender-id sender-name receiver]
     (let [specs                (realistic-specs opts)
           [table-ids building] (measure #(add-sender-tables! sender-id specs))]
       (record! case-name :fixture (assoc building
                                          :tables (count specs)
                                          :fields (reduce + (map (comp count :fields) specs))))
       (let [first-copy (summary (copy-measured! sender-name receiver))]
         (record! case-name :first-copy first-copy)
         (assert-limits! first-copy)
         (let [[_ comparing] (measure #(assert-round-trip! sender-id (:id receiver)))]
           (record! case-name :compare comparing))
         (record! case-name :second-copy (second-copy! sender-name receiver))
         (small-change! sender-id table-ids)
         (let [changed (summary (copy-measured! sender-name receiver))]
           (record! case-name :small-change changed)
           (assert-limits! changed)
           (testing "a small change sends about one block of each kind per change, not the whole Database"
             (is (<= (:requests changed) 4))
             (is (<= (:tables-sent changed) (* 3 blocks/max-block-tables)))
             (is (<= (:links-tables-sent changed) (* 3 (inc blocks/max-block-tables))))
             (is (<= (:stats-tables-sent changed) (* 3 (inc blocks/max-block-tables))))
             (is (=? {:tables_inserted 1 :tables_updated 1 :tables_retired 1 :link_tables_updated pos-int?
                      :stats_tables_updated pos-int?}
                     (:counts changed))))
           (testing "and writes only what changed"
             (is (< (:receiver-writes changed) 100) (pr-str (:write-samples changed)))))
         (assert-round-trip! sender-id (:id receiver))
         (@last-results case-name))))))

(deftest realistic-small-test
  (testing "a realistic Database of a few hundred Tables copies, round-trips, and a small change sends a few blocks"
    (run-realistic! :realistic-small {:schemas 3 :tables-per-schema 40})))

(deftest realistic-scale-test
  (when *scale?*
    (testing "about 83,000 Fields over 4,000 Tables in 40 schemas"
      (run-realistic! :realistic {:schemas 40 :tables-per-schema 100}))))

;;; ------------------------------------------------ Horror Show ------------------------------------------------

(def ^:private max-requests
  "The most requests a copy of a Horror Show case may take."
  200)

(defn run-horror-show!
  "Build the Horror Show with `opts` (see [[horror-specs]]), copy it, add Tables after each wide one and copy again, and
  return the numbers by phase."
  [case-name opts]
  (do-with-sender-and-receiver!
   (fn [sender-id sender-name receiver]
     (let [specs                (app-db-holds (horror-specs opts))
           [table-ids building] (measure #(add-sender-tables! sender-id specs))]
       (record! case-name :fixture (assoc building
                                          :tables (count specs)
                                          :fields (reduce + (map (comp count :fields) specs))))
       (let [first-copy (summary (copy-measured! sender-name receiver))]
         (record! case-name :first-copy first-copy)
         (assert-limits! first-copy)
         (testing "the copy ends in a bounded number of requests"
           (is (<= (:requests first-copy) max-requests)))
         (assert-round-trip! sender-id (:id receiver))
         (record! case-name :second-copy (second-copy! sender-name receiver))
         (add-sender-tables! sender-id
                             (for [wide ["wide_a" "wide_b" "wide_c" "widest"]
                                   i    (range 3)]
                               {:schema "wide" :name (str wide "_after_" i)
                                :fields [{:name "id" :type-index 0 :distinct-count 1}]})
                             table-ids)
         (let [grown (summary (copy-measured! sender-name receiver))]
           (record! case-name :growth grown)
           (testing "Tables added after the wide ones arrive, in a bounded number of requests"
             (is (<= (:requests grown) 10))
             (is (=? {:tables_inserted 12} (:counts grown)))))
         (assert-round-trip! sender-id (:id receiver))
         (@last-results case-name))))))

(deftest horror-show-small-test
  (testing "each hard shape, scaled down with the block and response limits, copies and ends"
    (with-redefs [blocks/max-block-tables    10
                  blocks/max-block-fields    200
                  blocks/response-field-limit 2000]
      (run-horror-show! :horror-show-small {:n 5 :wide 500 :widest 2500 :values-chars 20000 :sort-tables 2}))))

(deftest horror-show-scale-test
  (when *scale?*
    (testing "one schema of 30,000 small Tables, Tables of 6,000 and 25,000 Fields, and the other hard shapes"
      (run-horror-show! :horror-show {:n 1000 :wide 6000 :widest 25000}))))
