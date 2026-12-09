(ns metabase.sync.metadata-sync.hashes-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest change-tokens-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}
                 :model/Table    {people :id} {:db_id db-id :name "people"}]
    (let [tokens (hashes/change-tokens [orders people])]
      (testing "each Table gets a token"
        (is (= #{orders people} (set (keys tokens))))
        (is (every? string? (vals tokens))))
      (testing "the tokens are the same when nothing changed"
        (is (= tokens (hashes/change-tokens [orders people])))))))

(defn- set-updated-at!
  "Set `updated_at` of the row of `model` with `id` straight in the app DB, with no model hooks."
  [model id-column id timestamp]
  (t2/update! (t2/table-name model) {id-column id} {:updated_at timestamp}))

(defn- token-of [table-id]
  (get (hashes/change-tokens [table-id]) table-id))

(deftest change-token-moves-with-the-table-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}]
    (set-updated-at! :model/Table :id orders #t "2026-01-01T00:00:00Z")
    (let [before (token-of orders)]
      (set-updated-at! :model/Table :id orders #t "2025-01-01T00:00:00Z")
      (testing "a Table's updated_at moves its token, also backward"
        (is (not= before (token-of orders)))))))

(deftest change-token-moves-with-the-fields-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    {old-id :id} {:table_id orders :name "old" :base_type :type/Integer}
                 :model/Field    {mid-id :id} {:table_id orders :name "mid" :base_type :type/Integer}]
    (set-updated-at! :model/Field :id old-id #t "2026-01-01T00:00:00Z")
    (set-updated-at! :model/Field :id mid-id #t "2026-01-02T00:00:00Z")
    (testing "an added Field moves the token"
      (let [before (token-of orders)]
        (t2/insert! :model/Field {:table_id orders :name "new" :base_type :type/Integer :database_type "INT"})
        (is (not= before (token-of orders)))))
    (testing "a deleted Field that is not the newest moves the token"
      (let [before (token-of orders)]
        (t2/delete! :model/Field :id old-id)
        (is (not= before (token-of orders)))))))

(deftest change-token-moves-with-the-settings-rows-test
  (mt/with-temp [:model/Database          {db-id :id}  {}
                 :model/Table             {orders :id} {:db_id db-id :name "orders"}
                 :model/Field             {total :id}  {:table_id orders :name "total" :base_type :type/Decimal}
                 :model/Field             {id-id :id}  {:table_id orders :name "id" :base_type :type/Integer}
                 :model/TableUserSettings _            {:table_id orders :description "Typed by a person"}
                 :model/FieldUserSettings _            {:field_id total :description "Typed"}
                 :model/FieldUserSettings _            {:field_id id-id :description "Typed too"}]
    (let [fixed! (fn []
                   (set-updated-at! :model/Table :id orders #t "2026-01-01T00:00:00Z")
                   (doseq [field-id [total id-id]]
                     (set-updated-at! :model/Field :id field-id #t "2026-01-01T00:00:00Z"))
                   (set-updated-at! :model/TableUserSettings :table_id orders #t "2026-01-01T00:00:00Z")
                   (set-updated-at! :model/FieldUserSettings :field_id total #t "2026-01-01T00:00:00Z")
                   (set-updated-at! :model/FieldUserSettings :field_id id-id #t "2026-01-02T00:00:00Z"))]
      (fixed!)
      (testing "a write to the Table's settings row moves the token"
        (let [before (token-of orders)]
          (set-updated-at! :model/TableUserSettings :table_id orders #t "2026-01-03T00:00:00Z")
          (is (not= before (token-of orders)))))
      (fixed!)
      (testing "a write to a Field's settings row moves the token"
        (let [before (token-of orders)]
          (set-updated-at! :model/FieldUserSettings :field_id total #t "2026-01-03T00:00:00Z")
          (is (not= before (token-of orders)))))
      (fixed!)
      (testing "a deleted Field settings row that is not the newest moves the token"
        (let [before (token-of orders)]
          (t2/delete! (t2/table-name :model/FieldUserSettings) :field_id total)
          (is (not= before (token-of orders)))))
      (testing "a deleted Table settings row moves the token"
        (let [before (token-of orders)]
          (t2/delete! (t2/table-name :model/TableUserSettings) :table_id orders)
          (is (not= before (token-of orders))))))))

(deftest change-token-moves-with-the-hash-version-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}]
    (let [before (token-of orders)]
      (with-redefs [blocks/hash-version (inc blocks/hash-version)]
        (is (not= before (token-of orders)))))))

(defn- counting-statements
  "Call `thunk` and return `[result statements]`, where each statement is `{:model model :query query}`."
  [thunk]
  (let [statements (atom [])
        execute    t2.pipeline/*transduce-execute*]
    (binding [t2.pipeline/*transduce-execute* (fn [rf query-type model query]
                                                (swap! statements conj {:model model :query query})
                                                (execute rf query-type model query))]
      [(thunk) @statements])))

(deftest change-tokens-in-batches-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    {a :id}     {:db_id db-id :name "a"}
                 :model/Table    {b :id}     {:db_id db-id :name "b"}
                 :model/Table    {c :id}     {:db_id db-id :name "c"}]
    (with-redefs [pages/query-batch-size 2]
      (let [[tokens statements] (counting-statements #(hashes/change-tokens [a b c]))]
        (is (= #{a b c} (set (keys tokens))))
        (testing "a long list of Tables is read in batches, to keep the params of a statement under the limit: three
                  plain queries per batch"
          (is (= 6 (count statements))))))))

(deftest token-reads-join-no-grouped-subquery-test
  (testing "the token reads join no grouped subquery: H2 plans one as a scan per Table, seconds for 1,000 Tables"
    (mt/with-temp [:model/Database {db-id :id}  {}
                   :model/Table    {orders :id} {:db_id db-id :name "orders"}
                   :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}]
      (let [[tokens statements] (counting-statements #(merge-with vector
                                                                  (hashes/change-tokens [orders])
                                                                  (hashes/stats-tokens [orders])))]
        (is (= #{orders} (set (keys tokens))))
        (is (= [] (filter #(re-find #"(?i)join\s*\(\s*select" (str (first (:query %)))) statements)))))))

(defn- sender-table [db-id table-name]
  (some #(when (= table-name (:name %)) %) (tables/selection db-id nil)))

(defn- expected-hash [db-id table-name]
  (let [entry (first (tables/entries [(sender-table db-id table-name)]))]
    {:hash (tables/entry-hash entry) :field-count (count (:fields entry))}))

(deftest table-hashes-are-computed-and-stored-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}
                 :model/Field    _            {:table_id orders :name "total" :base_type :type/Decimal}
                 :model/Table    {people :id} {:db_id db-id :name "people"}]
    (let [result (hashes/table-hashes! (tables/selection db-id nil))]
      (testing "each Table gets the hash of its entry and its number of Fields"
        (is (= {orders (expected-hash db-id "orders")
                people (expected-hash db-id "people")}
               result)))
      (testing "each hash is stored with its token"
        (is (=? {:tables_hash  (get-in result [orders :hash])
                 :field_count  2
                 :tables_token (token-of orders)}
                (t2/select-one :model/MetadataSyncHashCache :table_id orders)))))))

(deftest a-table-deleted-while-hashing-takes-no-other-tables-hash-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}
                 :model/Table    {people :id} {:db_id db-id :name "people"}
                 :model/Field    _            {:table_id people :name "name" :base_type :type/Text}]
    (let [selected (tables/selection db-id nil)
          expected (expected-hash db-id "people")]
      (t2/delete! :model/Table :id orders)
      (testing "a Table deleted after it was selected gets no hash, and the next Table gets its own"
        (is (= {people expected} (hashes/table-hashes! selected)))))))

(def ^:private stale-hash (apply str (repeat 64 "0")))

(defn- make-stored-hash-stale! [table-id]
  (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id table-id} {:tables_hash stale-hash}))

(def ^:private field-models
  #{:model/Field :model/FieldUserSettings})

(deftest unchanged-tables-reuse-the-stored-hash-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}]
    (let [tables (tables/selection db-id nil)]
      (hashes/table-hashes! tables)
      (testing "a stored hash whose token is unchanged is reused as it is"
        (make-stored-hash-stale! orders)
        (let [[result statements] (counting-statements #(hashes/table-hashes! tables))]
          (is (= {orders {:hash stale-hash :field-count 1}} result))
          (testing "and no Field row is read"
            (is (= [] (filter (comp field-models :model) statements))))
          (testing "and nothing is written"
            (is (= [] (filter #(re-find #"(?i)^\s*(insert|update|delete)" (str (first (:query %)))) statements)))))))))

(deftest a-moved-token-computes-the-hash-again-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    {total :id}  {:table_id orders :name "total" :base_type :type/Decimal}]
    (let [tables (tables/selection db-id nil)]
      (hashes/table-hashes! tables)
      (make-stored-hash-stale! orders)
      (t2/update! :model/Field :id total {:description "The total"})
      (let [expected (expected-hash db-id "orders")]
        (is (= {orders expected} (hashes/table-hashes! tables)))
        (testing "the new hash and token are stored"
          (is (=? {:tables_hash (:hash expected) :tables_token (token-of orders)}
                  (t2/select-one :model/MetadataSyncHashCache :table_id orders))))))))

(deftest a-field-write-stamped-older-than-the-newest-moves-the-hash-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    {total :id}  {:table_id orders :name "total" :base_type :type/Decimal}
                 :model/Field    {id-id :id}  {:table_id orders :name "id" :base_type :type/Integer}]
    (set-updated-at! :model/Field :id total #t "2026-01-01T00:00:00Z")
    (set-updated-at! :model/Field :id id-id #t "2026-01-02T00:00:00Z")
    (let [tables #(tables/selection db-id nil)
          write! (fn [field-id description updated-at]
                   (t2/update! (t2/table-name :model/Field) {:id field-id}
                               {:description description :updated_at updated-at}))]
      (hashes/table-hashes! (tables))
      (testing "a Field write stamped newer than every Field moves the hash"
        (write! id-id "The id" #t "2026-01-03T00:00:00Z")
        (is (= {orders (expected-hash db-id "orders")} (hashes/table-hashes! (tables)))))
      (testing "a Field write stamped older than another Field, as a transaction that commits late writes it, moves the
                hash"
        (write! total "The total" #t "2026-01-02T12:00:00Z")
        (is (= {orders (expected-hash db-id "orders")} (hashes/table-hashes! (tables))))))))

(deftest an-old-stored-hash-is-computed-again-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}
                 :model/Field    _            {:table_id orders :name "total" :base_type :type/Decimal}]
    (let [tables (tables/selection db-id nil)]
      (hashes/table-hashes! tables)
      (make-stored-hash-stale! orders)
      (testing "a stored hash younger than the expiry is reused"
        (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id orders}
                    {:computed_at (t/minus (t/offset-date-time) (t/hours 23))})
        (is (= stale-hash (get-in (hashes/table-hashes! tables) [orders :hash]))))
      (testing "a stored hash older than the expiry is computed again, with the same token"
        (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id orders}
                    {:computed_at (t/minus (t/offset-date-time) (hashes/max-age-of orders) (t/minutes 1))})
        (is (= {orders (expected-hash db-id "orders")} (hashes/table-hashes! tables)))
        (is (t/after? (t/offset-date-time (t2/select-one-fn :computed_at :model/MetadataSyncHashCache :table_id orders))
                      (t/minus (t/offset-date-time) (t/minutes 1))))))))

(deftest stored-hashes-expire-at-different-times-test
  (testing "each Table's stored hash lives the max age plus up to a day more, by its id, so rows stored together do
            not all expire together"
    (let [minutes (map #(.toMinutes ^java.time.Duration (hashes/max-age-of %)) (range 1 50))]
      (is (every? #(<= (* 24 60) % (dec (* 48 60))) minutes))
      (is (< 40 (count (distinct minutes)))))))

(deftest a-first-store-deletes-nothing-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}]
    (testing "a Table with no stored row gets one with no delete: a delete of a row that is not there locks a gap"
      (let [[_ statements] (counting-statements #(hashes/table-hashes! (tables/selection db-id nil)))]
        (is (= [] (filter #(re-find #"(?i)^delete" (str (first (:query %)))) statements)))
        (is (t2/exists? :model/MetadataSyncHashCache :table_id orders))))))

(deftest a-failed-store-still-returns-the-hashes-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders"}]
    (testing "the stored hashes are a cache: a failed write, such as a race with another request, is only logged"
      (mt/with-dynamic-fn-redefs [sync.db/insert-hash-cache-rows! (fn [_] (throw (ex-info "duplicate key" {})))]
        (is (= {orders (expected-hash db-id "orders")}
               (hashes/table-hashes! (tables/selection db-id nil))))))))

;;; ------------------------------------------------ Stats ------------------------------------------------

(defn- stats-token-of [table-id]
  (get (hashes/stats-tokens [table-id]) table-id))

(deftest stats-token-moves-with-the-row-count-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders" :estimated_row_count 10}]
    (let [before (stats-token-of orders)]
      (is (string? before))
      (testing "the same row count, the same token"
        (is (= before (stats-token-of orders))))
      (testing "a change of row count moves a Table's stats token"
        (t2/update! :model/Table :id orders {:estimated_row_count 11})
        (is (not= before (stats-token-of orders)))))))

(deftest stats-token-stays-when-field-values-are-only-read-test
  (mt/with-temp [:model/Database    {db-id :id}  {}
                 :model/Table       {orders :id} {:db_id db-id :name "orders"}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues {values :id} {:field_id status :type :full :values ["open" "closed"]}]
    ;; stamped earlier: a test runs in one transaction, where the app DB's now does not move
    (t2/update! (t2/table-name :model/FieldValues) :id values {:updated_at #t "2020-01-01T00:00:00Z"})
    (let [before (stats-token-of orders)]
      (testing "a read of field values, which stamps when they were last used, does not move the stats token"
        (field-values/touch-field-values! {:id values})
        (is (some? (t2/select-one-fn :last_used_at :model/FieldValues :id values)))
        (is (= before (stats-token-of orders)))))))

(deftest stats-token-moves-with-the-field-values-test
  (mt/with-temp [:model/Database    {db-id :id}  {}
                 :model/Table       {orders :id} {:db_id db-id :name "orders"}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/Field       {kind :id}   {:table_id orders :name "kind" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/Field       {old :id}    {:table_id orders :name "old" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues {fv-id :id}  {:field_id status :type :full :values ["a"]}
                 :model/FieldValues {old-fv :id} {:field_id old :type :full :values ["x"]}]
    (set-updated-at! :model/FieldValues :id fv-id #t "2026-01-02T00:00:00Z")
    (set-updated-at! :model/FieldValues :id old-fv #t "2026-01-01T00:00:00Z")
    (testing "a change of a Field's values moves the token"
      (let [before (stats-token-of orders)]
        (set-updated-at! :model/FieldValues :id fv-id #t "2026-01-03T00:00:00Z")
        (is (not= before (stats-token-of orders)))))
    (testing "a deleted values row that is not the newest moves the token"
      (let [before (stats-token-of orders)]
        (t2/delete! :model/FieldValues :id old-fv)
        (is (not= before (stats-token-of orders)))))
    (testing "a per-user values row does not move it"
      (let [before (stats-token-of orders)]
        (t2/insert! :model/FieldValues {:field_id kind :type :sandbox :hash_key "abc" :values ["mine"]
                                        :updated_at #t "2030-01-01T00:00:00Z"})
        (is (= before (stats-token-of orders)))))
    (testing "a Field that is no longer described moves it: its values leave the entry"
      (let [before (stats-token-of orders)]
        (t2/update! :model/Field :id status {:visibility_type :retired})
        (is (not= before (stats-token-of orders)))))))

(defn- expected-stats [db-id table-name]
  (let [entry (get (stats/table-stats [(sender-table db-id table-name)]) (:id (sender-table db-id table-name)))]
    {:hash (stats/stats-hash entry) :size (count (.getBytes ^String (json/encode entry) "UTF-8"))}))

(deftest table-stats-hashes-are-computed-and-stored-test
  (mt/with-temp [:model/Database    {db-id :id}  {}
                 :model/Table       {orders :id} {:db_id db-id :name "orders" :estimated_row_count 10}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues _            {:field_id status :type :full :values ["a" "b"]}
                 :model/Table       {people :id} {:db_id db-id :name "people"}]
    (let [tables (tables/selection db-id nil)
          _      (hashes/table-hashes! tables)
          result (hashes/table-stats-hashes! tables)]
      (testing "each Table gets the hash of its entry and its size, an empty entry for a Table with no stats"
        (is (= {orders (expected-stats db-id "orders")
                people (expected-stats db-id "people")} result)))
      (testing "each stats hash is stored with its token, on the Table's hash row"
        (is (=? {:stats_hash  (get-in result [orders :hash])
                 :stats_token (stats-token-of orders)
                 :stats_size  pos-int?}
                (t2/select-one :model/MetadataSyncHashCache :table_id orders)))
        (is (=? {:stats_hash  (get-in result [people :hash]) :stats_token (stats-token-of people) :stats_size pos-int?}
                (t2/select-one :model/MetadataSyncHashCache :table_id people)))))))

(deftest stats-are-built-in-batches-of-bounded-field-values-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (doseq [table-name ["a" "b" "c" "d"]]
      (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :name table-name :active true})]
        (doseq [field-name ["x" "y"]]
          (let [field-id (t2/insert-returning-pk! :model/Field {:table_id table-id :name field-name
                                                                :base_type :type/Text :database_type "TEXT"
                                                                :has_field_values :list})]
            (t2/insert! :model/FieldValues {:field_id field-id :type :full :values ["1" "2"]})))))
    (t2/insert! :model/Table {:db_id db-id :name "e" :active true})
    (let [tables  (tables/selection db-id nil)
          batches (atom [])
          build   (mt/original-fn #'stats/table-stats)]
      (hashes/table-hashes! tables)
      (with-redefs [hashes/max-batch-field-values 5]
        (mt/with-dynamic-fn-redefs [stats/table-stats (fn [batch]
                                                        (swap! batches conj (mapv :name batch))
                                                        (build batch))]
          (testing "the stats of a batch hold no more :full FieldValues rows than the limit"
            (is (= 5 (count (hashes/table-stats-hashes! tables))))
            (is (= [["a" "b"] ["c" "d" "e"]] @batches))))))))

(defn- reads-field-values-rows?
  "Whether the statement `{:model :query}` reads FieldValues rows, and not only a count or a time of them."
  [{:keys [model query]}]
  (or (= :model/FieldValues model)
      (let [sql (u/lower-case-en (pr-str query))]
        (and (str/includes? sql "metabase_fieldvalues")
             (re-find #"\b(values|human_readable_values)\b" sql)))))

(deftest unchanged-stats-reuse-the-stored-hash-test
  (mt/with-temp [:model/Database    {db-id :id}  {}
                 :model/Table       {orders :id} {:db_id db-id :name "orders" :estimated_row_count 10}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues _            {:field_id status :type :full :values ["a" "b"]}]
    (let [tables (tables/selection db-id nil)]
      (hashes/table-hashes! tables)
      (hashes/table-stats-hashes! tables)
      (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id orders} {:stats_hash stale-hash})
      (let [[result statements] (counting-statements #(hashes/table-stats-hashes! tables))]
        (testing "a stored stats hash whose token is unchanged is reused as it is"
          (is (= stale-hash (get-in result [orders :hash]))))
        (testing "and no FieldValues row is read"
          (is (seq statements))
          (is (= [] (filter reads-field-values-rows? statements))))
        (testing "and nothing is written"
          (is (= [] (filter #(re-find #"(?i)^\s*(insert|update|delete)" (str (first (:query %)))) statements))))))))

(deftest moved-stats-token-computes-the-stats-hash-again-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :name "orders" :estimated_row_count 10}
                 :model/Field    {total :id}  {:table_id orders :name "total" :base_type :type/Decimal}]
    (let [tables #(tables/selection db-id nil)]
      (hashes/table-hashes! (tables))
      (hashes/table-stats-hashes! (tables))
      (testing "a change of row count computes the stats hash again"
        (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id orders} {:stats_hash stale-hash})
        (t2/update! :model/Table :id orders {:estimated_row_count 11})
        (is (= {orders (expected-stats db-id "orders")} (hashes/table-stats-hashes! (tables))))
        (is (= (stats-token-of orders) (t2/select-one-fn :stats_token :model/MetadataSyncHashCache :table_id orders))))
      (testing "a tables hash computed again drops the stored stats, so a stats hash lives no longer than its row"
        (t2/update! (t2/table-name :model/MetadataSyncHashCache) {:table_id orders} {:stats_hash stale-hash})
        (make-stored-hash-stale! orders)
        (t2/update! :model/Field :id total {:description "The total" :updated_at #t "2037-01-01T00:00:00Z"})
        (hashes/table-hashes! (tables))
        (is (=? {:stats_hash nil :stats_token nil} (t2/select-one :model/MetadataSyncHashCache :table_id orders)))
        (is (= {orders (expected-stats db-id "orders")} (hashes/table-stats-hashes! (tables))))))))

(deftest a-field-values-write-stamped-older-than-the-newest-moves-the-stats-hash-test
  (mt/with-temp [:model/Database    {db-id :id}  {}
                 :model/Table       {orders :id} {:db_id db-id :name "orders" :estimated_row_count 10}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/Field       {kind :id}   {:table_id orders :name "kind" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues {status-fv :id} {:field_id status :type :full :values ["a"]}
                 :model/FieldValues {kind-fv :id}   {:field_id kind :type :full :values ["x"]}]
    (set-updated-at! :model/FieldValues :id status-fv #t "2026-01-01T00:00:00Z")
    (set-updated-at! :model/FieldValues :id kind-fv #t "2026-01-02T00:00:00Z")
    (let [tables #(tables/selection db-id nil)
          write! (fn [fv-id values updated-at]
                   (t2/update! (t2/table-name :model/FieldValues) {:id fv-id}
                               {:values (json/encode values) :updated_at updated-at}))]
      (hashes/table-hashes! (tables))
      (hashes/table-stats-hashes! (tables))
      (testing "a FieldValues write stamped newer than every FieldValues row moves the stats hash"
        (write! kind-fv ["x" "y"] #t "2026-01-03T00:00:00Z")
        (is (= {orders (expected-stats db-id "orders")} (hashes/table-stats-hashes! (tables)))))
      (testing "a FieldValues write stamped older than another FieldValues row moves the stats hash"
        (write! status-fv ["a" "b"] #t "2026-01-02T12:00:00Z")
        (is (= {orders (expected-stats db-id "orders")} (hashes/table-stats-hashes! (tables))))))))
