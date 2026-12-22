(ns metabase.sync.metadata-sync.merge-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.query :as mdb.query]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.merge :as merge]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.field :as field]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private everything
  "A covered range that holds every Table."
  [{:from nil :to nil}])

(defn- with-hash [entry]
  (assoc entry :hash (tables/entry-hash entry)))

(defn- entries
  "The entries of the Database with `db-id`, each with its hash, in `[schema name]` order."
  [db-id]
  (mapv with-hash (tables/entries (tables/selection db-id nil))))

(defn- merge!
  ([db-id table-entries]
   (merge! db-id everything table-entries))
  ([db-id covers table-entries]
   (merge/merge-tables! db-id {:covers covers :tables (mapv with-hash table-entries)})))

(defn- merged-hashes
  "The tables hashes stored for the Tables of the Database with `db-id`, by name."
  [db-id]
  (into {}
        (map (fn [{table-id :id table-name :name}]
               [table-name (t2/select-one-fn :tables_hash :model/MetadataSyncMergedHash :table_id table-id)]))
        (t2/select :model/Table :db_id db-id)))

(deftest round-trip-test
  (testing "entries from one Database merged into another with other ids give the same entries back"
    (mt/with-temp [:model/Database {sender :id}   {}
                   :model/Database {receiver :id} {}
                   :model/Table    {orders :id}   {:db_id sender :schema "public" :name "orders"
                                                   :description "All orders" :entity_type :entity/TransactionTable
                                                   :data_layer :hidden}
                   :model/Table    {people :id}   {:db_id sender :schema nil :name "people"}
                   :model/Field    _              {:table_id orders :name "id" :base_type :type/Integer
                                                   :database_type "INT4" :database_is_pk true :position 0
                                                   :database_position 0 :semantic_type :type/PK}
                   :model/Field    _              {:table_id orders :name "total" :base_type :type/Decimal
                                                   :database_type "NUMERIC" :position 1 :database_position 1
                                                   :semantic_type :type/Currency :has_field_values :list
                                                   :fingerprint {:global {:distinct-count 10 :nil% 0.0}
                                                                 :type   {:type/Number {:min 1.0 :max 9.5}}}
                                                   :fingerprint_version 5
                                                   :fingerprint_origin {:source :sample :method :unspecified
                                                                        :row-count 7
                                                                        :collected-at "2026-01-02T03:04:05Z"}
                                                   :last_analyzed #t "2026-01-02T03:04:05Z"
                                                   :dimension_interestingness 0.25
                                                   :data_sensitivity :PUBLIC}
                   :model/Field    _              {:table_id orders :name "created" :base_type :type/Text
                                                   :effective_type :type/DateTime
                                                   :coercion_strategy :Coercion/ISO8601->DateTime
                                                   :database_type "TEXT" :position 2 :database_position 2
                                                   :settings {:time_style "HH:mm"}}
                   :model/Field    {payload :id}  {:table_id orders :name "payload" :base_type :type/Dictionary
                                                   :database_type "JSON" :position 3 :database_position 3}
                   :model/Field    _              {:table_id orders :name "kind" :base_type :type/Text
                                                   :database_type "TEXT" :parent_id payload :position 4
                                                   :database_position 4}
                   :model/Field    _              {:table_id people :name "name" :base_type :type/Text
                                                   :database_type "VARCHAR" :description "A name"}]
      (let [sent (entries sender)]
        (is (=? {:tables_inserted 2 :fields_inserted 6}
                (merge/merge-tables! receiver {:covers everything :tables sent})))
        (is (= sent (entries receiver)))
        (testing "each Table stores the hash it was merged with"
          (is (= {"orders" (:hash (first (filter (comp #{"orders"} :name) sent)))
                  "people" (:hash (first (filter (comp #{"people"} :name) sent)))}
                 (merged-hashes receiver))))
        ;; the merge's own nested Field must go before its parent, which MySQL checks row by row
        (t2/delete! :model/Field
                    :table_id  [:in (t2/select-pks-vec :model/Table :db_id receiver)]
                    :parent_id [:not= nil])))))

(defn- counting-statements
  "Call `thunk` and return `[result statements]`, where `statements` are the queries it ran."
  [thunk]
  (let [statements (atom [])
        execute    t2.pipeline/*transduce-execute*]
    (binding [t2.pipeline/*transduce-execute* (fn [rf query-type model query]
                                                (swap! statements conj query)
                                                (execute rf query-type model query))]
      [(thunk) @statements])))

(defn- statement-params
  "The number of params `statement` binds."
  [statement]
  (if (vector? statement) (dec (count statement)) 0))

(defn- writes [statements]
  (filter (fn [statement]
            (let [sql (str (if (vector? statement) (first statement) statement))]
              (and (re-find #"(?i)^\s*(insert|update|delete)" sql)
                   ;; a long-lived REPL has an active search index, which a write keeps up to date
                   (not (re-find #"(?i)search_index" sql)))))
          statements))

(def ^:private orders-entry
  {:schema "public" :name "orders" :description "All orders"
   :fields [{:path ["id"] :base_type "type/Integer" :database_type "INT4" :position 0 :database_position 0}
            {:path ["total"] :base_type "type/Decimal" :database_type "NUMERIC" :position 1 :database_position 1
             :description "The total"}]})

(defn- table-row [db-id table-name]
  (t2/select-one :model/Table :db_id db-id :name table-name))

(defn- field-row [table-id field-name]
  (t2/select-one :model/Field :table_id table-id :name field-name))

(deftest second-merge-of-the-same-entries-does-no-writes-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (let [[counts statements] (counting-statements #(merge! db-id [orders-entry]))]
      (is (=? {:tables_inserted 0 :tables_updated 0 :tables_unchanged 1 :fields_inserted 0 :fields_updated 0}
              counts))
      (is (= [] (writes statements))))))

(deftest a-fingerprint-origin-merges-without-the-keys-this-version-does-not-know-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (let [entry (update-in orders-entry [:fields 1] assoc
                           :fingerprint {:global {:distinct-count 10}}
                           :fingerprint_version 5
                           :fingerprint_origin {:source "sample" :row-count 7 :later-key {:raw "1=1"}})]
      (merge! db-id [entry])
      (let [total-id (:id (field-row (:id (table-row db-id "orders")) "total"))]
        (is (= {total-id {:source :sample :row-count 7}} (field/fingerprint-origins [total-id])))
        (testing "a merge that changes only the Table does not write the Field again"
          (is (=? {:tables_updated 1 :fields_updated 0} (merge! db-id [(assoc entry :description "Changed")]))))
        (testing "a merge of an entry without an origin clears it"
          (merge! db-id [(update-in entry [:fields 1] dissoc :fingerprint_origin)])
          (is (= {} (field/fingerprint-origins [total-id]))))))))

(deftest a-changed-entry-updates-its-table-in-place-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (let [{table-id :id} (table-row db-id "orders")
          total-id       (:id (field-row table-id "total"))
          changed        (-> orders-entry
                             (assoc :description "Changed" :caveats "New")
                             (assoc-in [:fields 1 :database_type] "DECIMAL")
                             (update :fields conj {:path ["created"] :base_type "type/Text" :database_type "TEXT"}))]
      (is (=? {:tables_updated 1 :fields_updated 1 :fields_inserted 1} (merge! db-id [changed])))
      (testing "the Table and its Fields keep their ids"
        (is (=? {:id table-id :description "Changed" :caveats "New"} (table-row db-id "orders")))
        (is (=? {:id total-id :database_type "DECIMAL"} (field-row table-id "total"))))
      (testing "the stored hash is the new one"
        (is (= {"orders" (tables/entry-hash changed)} (merged-hashes db-id))))
      (testing "a value that the sender no longer has gets its default"
        (merge! db-id [(dissoc changed :caveats)])
        (is (=? {:caveats nil} (table-row db-id "orders")))))))

(deftest placeholder-is-taken-in-place-test
  (testing "an inactive Table, and its inactive Field, that a content import made take the entry with the same ids"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :active false}
                   :model/Field    {field-id :id} {:table_id table-id :name "total" :base_type :type/*
                                                   :active false}]
      (is (=? {:tables_updated 1 :fields_updated 1 :fields_inserted 1} (merge! db-id [orders-entry])))
      (is (=? {:id table-id :active true :description "All orders"} (table-row db-id "orders")))
      (is (=? {:id field-id :active true :base_type :type/Decimal :description "The total"}
              (field-row table-id "total"))))))

(deftest tables-with-no-hash-are-made-equal-to-the-sender-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    {same :id}  {:db_id db-id :schema "public" :name "orders" :description "Mine"}
                 :model/Field    {mine :id}  {:table_id same :name "mine" :base_type :type/Text}
                 :model/Field    {total :id} {:table_id same :name "total" :base_type :type/Text}
                 :model/Table    {other :id} {:db_id db-id :schema "public" :name "scratch"}]
    (is (=? {:tables_updated 1 :tables_retired 1} (merge! db-id [orders-entry])))
    (testing "an active Table with no hash that matches an entry is written in place, keeping its id"
      (is (=? {:id same :active true :description "All orders"} (t2/select-one :model/Table :id same)))
      (is (=? {:id total :active true :base_type :type/Decimal} (field-row same "total")))
      (testing "and its Fields that the entry does not have are retired"
        (is (=? {:id mine :active false} (t2/select-one :model/Field :id mine)))))
    (testing "an active Table that no entry matches, inside a covered range, is retired"
      (is (=? {:active false} (t2/select-one :model/Table :id other))))))

(deftest retire-tables-inside-covered-ranges-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [(assoc orders-entry :schema "a" :name "inside")
                   (assoc orders-entry :schema "z" :name "outside")
                   (-> orders-entry (dissoc :schema) (assoc :name "no_schema"))])
    (let [covers [{:from nil :to ["m" ""]}]]
      (is (=? {:tables_retired 2} (merge! db-id covers [])))
      (is (= {"inside" false "outside" true "no_schema" false}
             (t2/select-fn->fn :name :active :model/Table :db_id db-id))))
    (testing "a range's end is exclusive"
      (is (=? {:tables_retired 0} (merge! db-id [{:from nil :to ["z" "outside"]}] []))))
    (testing "a range's start is inclusive"
      (is (=? {:tables_retired 1} (merge! db-id [{:from ["z" "outside"] :to nil}] []))))
    (testing "a retired Table has no stored hashes, which would be out of date when the sender has it again"
      (is (= {"inside" nil "outside" nil "no_schema" nil} (merged-hashes db-id))))
    (testing "a retired Table that the sender has again is made active again"
      (is (=? {:tables_updated 1} (merge! db-id [(assoc orders-entry :schema "a" :name "inside")])))
      (is (true? (:active (table-row db-id "inside")))))))

;; The next two tests see the Tables of workspace schemas, as sync does, so that they check the merge's own skip of
;; those schemas and not the hide.

(deftest workspace-schema-tables-are-not-retired-test
  (mdb/with-warehouse-tables
    (mt/with-temp [:model/Database {db-id :id}   {}
                   :model/Table    {scratch :id} {:db_id db-id :schema "mb__isolation_abc_1" :name "public__orders"}]
      (testing "the sender never sends a workspace's own schema, so a merge never retires a Table in it"
        (is (=? {:tables_retired 0} (merge! db-id [])))
        (is (=? {:active true} (t2/select-one :model/Table :id scratch)))))))

(deftest workspace-schema-entries-are-not-written-test
  (mdb/with-warehouse-tables
    (mt/with-temp [:model/Database {db-id :id}  {}
                   :model/Table    {ws-out :id} {:db_id db-id :schema "mb__isolation_abc_1" :name "ws_out"
                                                 :description "Workspace output"}]
      (testing "an entry in a workspace's own schema, which the sender never sends, is not written"
        (merge! db-id [(assoc orders-entry :schema "mb__isolation_abc_1" :name "ws_out" :description "Overwritten")
                       (assoc orders-entry :schema "mb__isolation_abc_1" :name "ws_new")])
        (is (=? {:description "Workspace output" :active true} (t2/select-one :model/Table :id ws-out)))
        (is (nil? (t2/select-one :model/Table :db_id db-id :name "ws_new"))))
      (testing "the same entry in an ordinary schema is inserted"
        (merge! db-id [(assoc orders-entry :schema "public" :name "ws_new")])
        (is (=? {:active true} (t2/select-one :model/Table :db_id db-id :schema "public" :name "ws_new")))))))

(deftest a-table-whose-name-is-too-long-to-send-is-not-retired-test
  ;; a MySQL app DB holds no longer name
  (when-not (= :mysql (mdb/db-type))
    (let [of-length (fn [prefix n] (apply str prefix (repeat (- n (count prefix)) "x")))]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {too-long :id} {:db_id db-id :schema "public" :name (of-length "long_" 255)}
                     :model/Table    {fits :id}     {:db_id db-id :schema "public" :name (of-length "fits_" 254)}]
        (merge! db-id [orders-entry])
        (testing "a Table that the sender has but never sends, since its name is too long, stays active"
          (is (=? {:active true} (t2/select-one :model/Table :id too-long))))
        (testing "a Table with a name that is sent, and that the batch does not have, is retired"
          (is (=? {:active false} (t2/select-one :model/Table :id fits))))))))

(deftest field-matching-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :active false}
                 :model/Field    {upper :id}    {:table_id table-id :name "ID" :base_type :type/Integer}
                 :model/Field    {gone :id}     {:table_id table-id :name "total" :base_type :type/Decimal
                                                 :active false}
                 :model/Field    {extra :id}    {:table_id table-id :name "extra" :base_type :type/Text}
                 :model/Field    {address :id}  {:table_id table-id :name "address" :base_type :type/Dictionary}
                 :model/Field    {city :id}     {:table_id table-id :name "city" :base_type :type/Text
                                                 :parent_id address}
                 :model/Field    {zip :id}      {:table_id table-id :name "zip" :base_type :type/Text
                                                 :parent_id address}]
    (merge! db-id [(update orders-entry :fields into [{:path ["address"] :base_type "type/Dictionary"
                                                       :database_type "JSON"}
                                                      {:path ["address" "city"] :base_type "type/Text"
                                                       :database_type "TEXT"}
                                                      {:path ["address" "street"] :base_type "type/Text"
                                                       :database_type "TEXT"}])])
    (testing "a Field renamed only by case matches the existing row, and takes the sender's name"
      (is (=? {:name "id" :active true} (t2/select-one :model/Field :id upper))))
    (testing "an inactive Field with the same name is made active again"
      (is (=? {:active true :base_type :type/Decimal} (t2/select-one :model/Field :id gone))))
    (testing "a Field the entry does not have is retired"
      (is (=? {:active false} (t2/select-one :model/Field :id extra))))
    (testing "a nested Field matches by its path"
      (is (=? {:active true :parent_id address} (t2/select-one :model/Field :id city)))
      (is (=? {:active false} (t2/select-one :model/Field :id zip))))
    (testing "a new nested Field is inserted under its parent"
      (is (=? {:active true :parent_id address} (field-row table-id "street"))))
    ;; `with-temp` deletes its own rows only, and a nested Field must go before its parent
    (t2/delete! :model/Field :table_id table-id :name "street")))

(deftest the-active-field-or-else-the-newest-takes-an-entry-test
  (testing "of two Fields with one lower-cased path, the active one takes the entry, even when it is older"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders"}
                   :model/Field    {active :id}   {:table_id table-id :name "TOTAL" :base_type :type/Decimal}
                   :model/Field    {retired :id}  {:table_id table-id :name "Total" :base_type :type/Decimal
                                                   :active false}]
      (merge! db-id [orders-entry])
      (is (=? {:name "total" :active true} (t2/select-one :model/Field :id active)))
      (is (=? {:name "Total" :active false} (t2/select-one :model/Field :id retired)))))
  (testing "of two inactive Fields with one lower-cased path, the newest takes the entry"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders"}
                   :model/Field    {older :id}    {:table_id table-id :name "TOTAL" :base_type :type/Decimal
                                                   :active false}
                   :model/Field    {newer :id}    {:table_id table-id :name "Total" :base_type :type/Decimal
                                                   :active false}]
      (merge! db-id [orders-entry])
      (is (=? {:name "total" :active true} (t2/select-one :model/Field :id newer)))
      (is (=? {:name "TOTAL" :active false} (t2/select-one :model/Field :id older))))))

(defn- wide-entry
  "A one-Table entry with `n-fields` Fields, each with the columns a real one has."
  [n-fields]
  {:schema "s" :name "wide" :display_name "Wide"
   :fields (vec (for [i (range n-fields)]
                  {:path [(str "c" i)] :display_name (str "C " i) :base_type "type/Integer"
                   :database_type "int4" :position i :database_position i :visibility_type "normal"
                   :description "A description" :semantic_type "type/Category"
                   :has_field_values "auto-list" :preview_display true
                   :fingerprint {:global {:distinct-count 1 :nil% 0.0}}
                   :fingerprint_version 5
                   :last_analyzed "2026-01-01T00:00:00Z"}))})

(deftest merge-scales-with-field-count-test
  (testing "a Table above the 65,535 params a Postgres statement allows merges, with few statements per Field"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [[counts statements] (counting-statements #(merge! db-id [(wide-entry 3000)]))]
        (is (=? {:tables_inserted 1 :fields_inserted 3000} counts))
        (is (<= (apply max (map statement-params statements)) 32767))
        (is (< (count statements) 200) "the statement count doesn't grow by the Field"))
      (testing "and an update of every Field of it too"
        (let [changed             (update (wide-entry 3000) :fields (partial mapv #(assoc % :description "New")))
              [counts statements] (counting-statements #(merge! db-id [changed]))]
          (is (=? {:tables_updated 1 :fields_updated 3000} counts))
          (is (<= (apply max (map statement-params statements)) 32767))
          (is (< (count statements) 200)))))))

(deftest many-tables-are-looked-up-in-batches-test
  (testing "a batch of many Tables looks their names up in batches, so one name per Table stays under the params limit"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [table-entries       (for [i (range 25)]
                                  {:schema "s" :name (format "t%02d" i)
                                   :fields [{:path ["id"] :base_type "type/Integer" :database_type "INT4"}]})
            [counts statements] (with-redefs [mdb.query/select-partition-size 10]
                                  (counting-statements #(merge! db-id table-entries)))]
        (is (=? {:tables_inserted 25} counts))
        (let [lookups (filter #(re-find #"(?i)[\"`]name[\"`] in \(" (str (first %))) statements)]
          (is (= 3 (count lookups)))
          (is (every? #(<= (statement-params %) 11) lookups)))))))

(deftest a-failure-rolls-back-the-whole-batch-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (let [calls (atom 0)
          real  (mt/original-fn #'field/create-fields!)]
      (mt/with-dynamic-fn-redefs [field/create-fields! (fn [rows]
                                                         (when (= 2 (swap! calls inc))
                                                           (throw (ex-info "boom" {})))
                                                         (real rows))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                              (merge! db-id [(update orders-entry :fields conj
                                                     {:path ["id" "nested"] :base_type "type/Text"
                                                      :database_type "TEXT"})])))))
    (is (= 0 (t2/count :model/Table :db_id db-id)))))

(deftest an-update-keeps-the-row-count-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (t2/update! :model/Table :id (:id (table-row db-id "orders")) {:estimated_row_count 7})
    (merge! db-id [(assoc orders-entry :description "Changed")])
    (testing "the row count is in the stats: a merge of tables that updates a Table does not clear it"
      (is (=? {:description "Changed" :estimated_row_count 7} (table-row db-id "orders"))))))

(deftest only-active-tables-are-listed-with-their-hashes-test
  (testing "the receiver's blocks are built from the hashes of active Tables only"
    (mt/with-temp [:model/Database {db-id :id} {}]
      (merge! db-id [orders-entry (assoc orders-entry :name "gone")])
      (merge! db-id [orders-entry])
      (is (=? [{:name "orders" :tables_hash (tables/entry-hash orders-entry) :links_hash nil :stats_hash nil}]
              (sync.db/active-merged-tables db-id))))))

;;; ------------------------------------------ Which side wins ------------------------------------------

(deftest settings-rows-of-a-table-that-is-not-published-follow-the-sender-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (let [{table-id :id} (table-row db-id "orders")
          total-id       (:id (field-row table-id "total"))]
      (testing "a receiver's own value of a column is replaced by the sender's, and its settings row goes"
        (t2/insert! :model/TableUserSettings {:table_id table-id :description "Mine"})
        (t2/insert! :model/FieldUserSettings {:field_id total-id :description "Mine too" :description_set true})
        (merge! db-id [(-> orders-entry
                           (assoc :description "Changed")
                           (assoc-in [:fields 1 :description] "Changed too"))])
        (is (=? {:description "Changed"} (table-row db-id "orders")))
        (is (=? {:description "Changed too"} (field-row table-id "total")))
        (is (= 0 (t2/count :model/TableUserSettings :table_id table-id)))
        (is (= 0 (t2/count :model/FieldUserSettings :field_id total-id))))
      (testing "a column that a user set on the sender is marked as set on the receiver"
        (merge! db-id [(-> orders-entry
                           (assoc :description "Typed" :user_set ["description"])
                           (update-in [:fields 1] assoc :semantic_type "type/Currency" :user_set ["semantic_type"]))])
        (is (=? {:description "Typed" :description_set true}
                (t2/select-one :model/TableUserSettings :table_id table-id)))
        (is (=? {:semantic_type :type/Currency :semantic_type_set true}
                (t2/select-one :model/FieldUserSettings :field_id total-id))))
      (testing "and a new Field of an existing Table gets a settings row too"
        (merge! db-id [(update orders-entry :fields conj {:path ["created"] :base_type "type/Text"
                                                          :database_type "TEXT" :description "When"
                                                          :user_set ["description"]})])
        (is (=? {:description "When" :description_set true}
                (t2/select-one :model/FieldUserSettings :field_id (:id (field-row table-id "created"))))))
      (testing "a column that the sender no longer marks is no longer marked"
        (merge! db-id [orders-entry])
        (is (= 0 (t2/count :model/TableUserSettings :table_id table-id)))
        (is (= 0 (t2/count :model/FieldUserSettings :field_id total-id)))))))

(deftest a-field-the-receiver-hides-as-sensitive-stays-sensitive-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (let [{table-id :id} (table-row db-id "orders")
          total-id       (:id (field-row table-id "total"))]
      (t2/insert! :model/FieldUserSettings {:field_id total-id :visibility_type :sensitive})
      (t2/update! :model/Field :id total-id {:visibility_type :sensitive})
      (merge! db-id [(-> orders-entry
                         (assoc-in [:fields 1 :visibility_type] "normal")
                         (assoc-in [:fields 1 :description] "Changed"))])
      (testing "on a Table that is not published, the sender's other values arrive"
        (is (=? {:description "Changed"} (field-row table-id "total"))))
      (testing "and the Field stays sensitive, with its settings row"
        (is (=? {:visibility_type :sensitive} (field-row table-id "total")))
        (is (=? {:visibility_type :sensitive} (t2/select-one :model/FieldUserSettings :field_id total-id)))))))

(defn- publish!
  "Publish the Table with `table-id` in a synced Collection, as a git import does."
  [table-id collection-id]
  (t2/insert! :model/TableUserSettings {:table_id table-id :is_published true :collection_id collection-id}))

(deftest who-owns-a-column-of-a-published-table-test
  (mt/with-temp [:model/Database   {db-id :id}  {}
                 :model/Collection {synced :id} {:name "Synced" :is_remote_synced true :location "/"}]
    (merge! db-id [(-> orders-entry
                       (assoc :caveats "Old caveats")
                       (assoc-in [:fields 0 :semantic_type] "type/PK"))])
    (let [{table-id :id} (table-row db-id "orders")
          total-id       (:id (field-row table-id "total"))]
      (publish! table-id synced)
      (t2/update! :model/TableUserSettings {:table_id table-id}
                  {:description "Set on the receiver" :description_set true})
      (t2/update! :model/Table :id table-id {:description "Set on the receiver"})
      (t2/insert! :model/FieldUserSettings {:field_id total-id :description "Also set here" :description_set true})
      (t2/update! :model/Field :id total-id {:description "Also set here"})
      (let [settings-before (t2/select-one :model/TableUserSettings :table_id table-id)]
        (merge! db-id [(-> orders-entry
                           (assoc :description "Changed on the sender" :points_of_interest "New")
                           (assoc-in [:fields 1 :description] "Changed too")
                           (assoc-in [:fields 1 :database_type] "DECIMAL"))])
        (testing "a column that the receiver marks as set is not written"
          (is (=? {:description "Set on the receiver"} (table-row db-id "orders")))
          (is (=? {:description "Also set here"} (field-row table-id "total"))))
        (testing "a sender's change to a column that the receiver does not mark arrives"
          (is (=? {:points_of_interest "New"} (table-row db-id "orders")))
          (is (=? {:database_type "DECIMAL"} (field-row table-id "total"))))
        (testing "a sender's value that became absent clears the receiver's"
          (is (=? {:caveats nil} (table-row db-id "orders")))
          (is (=? {:semantic_type nil} (field-row table-id "id"))))
        (testing "a merge writes no settings row"
          (is (= settings-before (t2/select-one :model/TableUserSettings :table_id table-id)))
          (is (= 1 (t2/count :model/FieldUserSettings :field_id total-id))))))))

(deftest a-column-only-the-sender-marks-gets-its-default-on-a-published-table-test
  (mt/with-temp [:model/Database   {db-id :id}  {}
                 :model/Collection {synced :id} {:name "Synced" :is_remote_synced true :location "/"}]
    (merge! db-id [(assoc-in orders-entry [:fields 1 :description] "From an earlier load")])
    (let [{table-id :id} (table-row db-id "orders")]
      (publish! table-id synced)
      (merge! db-id [(-> orders-entry
                         (assoc :description "Typed on the sender" :user_set ["description"])
                         (update-in [:fields 1] assoc :description "Typed on the sender" :user_set ["description"]
                                    :semantic_type "type/Currency")
                         (update :fields conj {:path ["created"] :base_type "type/Text" :database_type "TEXT"
                                               :description "Typed" :user_set ["description"]}))])
      (testing "a value a user set on the sender is not copied, and an earlier value is replaced by the default"
        (is (=? {:description nil} (table-row db-id "orders")))
        (is (=? {:description nil} (field-row table-id "total")))
        (is (=? {:description nil} (field-row table-id "created"))))
      (testing "a column that no user set is copied"
        (is (=? {:semantic_type :type/Currency} (field-row table-id "total"))))
      (testing "no settings row is written for the Fields"
        (is (= 0 (t2/count :model/FieldUserSettings
                           :field_id [:in (t2/select-pks-vec :model/Field :table_id table-id)]))))
      (testing "a display name a user set on the sender gets the humanized name"
        (merge! db-id [(-> orders-entry
                           (assoc :display_name "Typed" :user_set ["display_name"])
                           (assoc :description "Another"))])
        (is (=? {:display_name "Orders" :description "Another"} (table-row db-id "orders")))))))

(defn- mark-defective-duplicate!
  "Mark the row with `id` of the app DB table of `model` as a legacy defective duplicate. The models leave the flag out
  of what they read and write."
  [model id]
  (t2/query-one {:update (t2/table-name model) :set {:is_defective_duplicate true} :where [:= :id id]}))

(deftest defective-duplicates-take-no-entry-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders" :active false}
                 :model/Field    {total :id}    {:table_id table-id :name "total" :base_type :type/Decimal
                                                 :active false}]
    ;; a legacy duplicate has the key of another row, which H2's unique indexes refuse, so only the flag is set here
    (mark-defective-duplicate! :model/Table table-id)
    (mark-defective-duplicate! :model/Field total)
    (testing "a Table that is a defective duplicate is not one that an entry merges into"
      (is (= {} (merge/tables-by-key db-id [["public" "orders"]]))))
    (testing "nor is a Field that is a defective duplicate"
      (is (= [] (sync.db/fields-of-tables [table-id]))))))

(deftest a-sensitive-field-takes-no-fingerprint-test
  (doseq [[what hide!] [["hidden through its settings row"
                         (fn [field-id]
                           (t2/insert! :model/FieldUserSettings {:field_id field-id :visibility_type :sensitive})
                           (t2/update! :model/Field :id field-id {:visibility_type :sensitive}))]
                        ["hidden before settings rows, with none"
                         (fn [field-id]
                           (t2/update! (t2/table-name :model/Field) :id field-id {:visibility_type "sensitive"}))]]]
    (testing what
      (mt/with-temp [:model/Database {db-id :id} {}]
        (merge! db-id [orders-entry])
        (let [{table-id :id} (table-row db-id "orders")
              total-id       (:id (field-row table-id "total"))]
          (hide! total-id)
          (merge! db-id [(update-in orders-entry [:fields 1] assoc
                                    :visibility_type "normal"
                                    :description "Changed"
                                    :fingerprint {:global {:distinct-count 10}
                                                  :type   {:type/Number {:min 1.0 :max 9.5}}}
                                    :fingerprint_version 5
                                    :fingerprint_origin {:source "sample"}
                                    :last_analyzed "2026-01-02T03:04:05Z")])
          (testing "the sender's other values arrive"
            (is (=? {:description "Changed"} (field-row table-id "total"))))
          (testing "the Field stays sensitive, and takes none of the sender's analysis of its column"
            (is (=? {:visibility_type :sensitive :fingerprint nil :fingerprint_version 0 :last_analyzed nil}
                    (field-row table-id "total")))
            (is (= {} (field/fingerprint-origins [total-id]))))
          (testing "and its settings row marks it as sensitive"
            (is (=? {:visibility_type :sensitive}
                    (t2/select-one :model/FieldUserSettings :field_id total-id)))))))))

(deftest a-change-the-table-model-refuses-is-not-written-to-the-settings-row-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [orders-entry])
    (let [{table-id :id} (table-row db-id "orders")]
      (t2/update! (t2/table-name :model/Table) :id table-id {:data_source "metabase-transform"})
      (testing "a data source that a user set on the sender does not replace a transform's"
        (is (=? {:tables_updated 1}
                (merge! db-id [(assoc orders-entry :data_source "ingested" :description "Changed"
                                      :user_set ["data_source" "description"])])))
        (is (=? {:data_source :metabase-transform :description "Changed"} (table-row db-id "orders")))
        (is (=? {:description "Changed"} (t2/select-one :model/TableUserSettings :table_id table-id))))
      (testing "nor does one that a user cleared on the sender, which the entry only names in `user_set`"
        (is (=? {:tables_updated 1}
                (merge! db-id [(assoc orders-entry :description "Cleared" :user_set ["data_source" "description"])])))
        (is (=? {:data_source :metabase-transform :description "Cleared"} (table-row db-id "orders"))))
      (testing "a data authority that a user set back to unconfigured on the sender does not replace a configured one"
        (t2/update! (t2/table-name :model/Table) :id table-id {:data_authority "ingested"})
        (is (=? {:tables_updated 1}
                (merge! db-id [(assoc orders-entry :data_authority "unconfigured" :description "Third"
                                      :user_set ["data_authority" "description"])])))
        (is (=? {:data_authority :ingested :description "Third"} (table-row db-id "orders")))))))

(deftest a-table-with-no-schema-takes-the-senders-empty-schema-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (merge! db-id [(dissoc orders-entry :schema)])
    (testing "the unique index takes a nil schema as the empty one, so the Table keeps its row"
      (is (=? {:tables_updated 1 :tables_inserted 0} (merge! db-id [(assoc orders-entry :schema "")]))))
    (testing "and takes the sender's schema, so its stored hash is for its own key"
      (is (= "" (:schema (table-row db-id "orders"))))
      (is (=? {:tables_unchanged 1} (merge! db-id [(assoc orders-entry :schema "")]))))))

(deftest a-new-field-order-keeps-the-senders-positions-test
  (let [field (fn [field-name position database-position]
                {:path [field-name] :base_type "type/Text" :database_type "TEXT"
                 :position position :database_position database-position})]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (merge! db-id [{:schema "public" :name "orders" :field_order "database"
                      :fields [(field "c" 0 0) (field "a" 1 1) (field "b" 2 2)]}])
      (let [{table-id :id} (table-row db-id "orders")]
        (testing (str "a field order the sender changed, in the copy that adds a Field, gives each Field the sender's "
                      "position, also one whose position did not change")
          (merge! db-id [{:schema "public" :name "orders" :field_order "alphabetical"
                          :fields [(field "a" 0 1) (field "aa" 1 3) (field "b" 2 2) (field "c" 3 0)]}])
          (is (= {"a" 0 "aa" 1 "b" 2 "c" 3}
                 (t2/select-fn->fn :name :position :model/Field :table_id table-id))))))))

(deftest a-json-field-that-unfolds-wakes-no-nested-field-the-sender-does-not-have-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "events"}
                 :model/Field    {payload :id}  {:table_id table-id :name "payload" :base_type :type/JSON
                                                 :database_type "JSON" :json_unfolding false}
                 :model/Field    _              {:table_id table-id :name "kind" :base_type :type/Text
                                                 :database_type "TEXT" :parent_id payload
                                                 :nfc_path ["payload" "kind"] :active false}
                 :model/Field    _              {:table_id table-id :name "gone" :base_type :type/Text
                                                 :database_type "TEXT" :parent_id payload
                                                 :nfc_path ["payload" "gone"] :active false}]
    (testing "a JSON Field that unfolds on the sender makes its nested Fields as the sender has them"
      (merge! db-id [{:schema "public" :name "events"
                      :fields [{:path ["payload"] :base_type "type/JSON" :database_type "JSON" :json_unfolding true}
                               {:path ["payload" "kind"] :base_type "type/Text" :database_type "TEXT"
                                :nfc_path ["payload" "kind"]}]}])
      (is (= {"payload" true "kind" true "gone" false}
             (t2/select-fn->fn :name :active :model/Field :table_id table-id))))))

(deftest a-coercion-a-user-cleared-keeps-the-effective-type-test
  (mt/with-temp [:model/Database          {sender :id}   {}
                 :model/Database          {receiver :id} {}
                 :model/Table             {orders :id}   {:db_id sender :schema "public" :name "orders"}
                 :model/Field             {created :id}  {:table_id orders :name "created" :base_type :type/Text
                                                          :effective_type :type/Text :database_type "TEXT"}
                 :model/FieldUserSettings _              {:field_id              created
                                                          :coercion_strategy     nil
                                                          :effective_type        :type/Text}]
    (let [sent (entries sender)]
      (merge/merge-tables! receiver {:covers everything :tables sent})
      (let [field-id (t2/select-one-pk :model/Field :name "created"
                                       :table_id (t2/select-one-pk :model/Table :db_id receiver :name "orders"))]
        (testing "a coercion that a user cleared on the sender leaves the receiver's Field its effective type"
          (is (= :type/Text (t2/select-one-fn :effective_type :model/Field :id field-id))))
        (testing "and the receiver's settings row too"
          (is (=? {:effective_type :type/Text}
                  (t2/select-one :model/FieldUserSettings :field_id field-id))))
        (testing "and the receiver gives the same entries back"
          (is (= (map #(dissoc % :hash) sent) (map #(dissoc % :hash) (entries receiver)))))))))

(deftest a-field-the-sender-hid-as-sensitive-is-sensitive-on-a-published-table-test
  (mt/with-temp [:model/Database   {db-id :id}         {}
                 :model/Collection {collection-id :id} {}]
    (let [analysed  (update orders-entry :fields
                            (partial mapv #(assoc % :fingerprint {:global {:distinct-count 3}} :fingerprint_version 5)))
          sensitive (update orders-entry :fields
                            (partial mapv #(assoc % :visibility_type "sensitive" :user_set ["visibility_type"])))]
      (merge! db-id [analysed])
      (let [{table-id :id} (table-row db-id "orders")
            total-id       (:id (field-row table-id "total"))]
        (publish! table-id collection-id)
        (t2/insert! :model/FieldUserSettings {:field_id total-id :visibility_type :details-only})
        (is (some? (:fingerprint (field-row table-id "id"))))
        (merge! db-id [sensitive])
        (testing "a Field that only the sender set"
          (is (=? {:visibility_type :sensitive :fingerprint nil} (field-row table-id "id"))))
        (testing "a Field that the receiver set to another visibility"
          (is (=? {:visibility_type :sensitive :fingerprint nil} (field-row table-id "total"))))
        (testing "the receiver's settings row is not written"
          (is (=? {:visibility_type :details-only} (t2/select-one :model/FieldUserSettings :field_id total-id))))
        (testing "another visibility that only the sender set still gets its default on a published Table"
          (merge! db-id [(assoc-in analysed [:fields 0] (assoc (get-in analysed [:fields 0])
                                                               :path ["created"]
                                                               :visibility_type "details-only"
                                                               :user_set ["visibility_type"]))])
          (is (=? {:visibility_type :normal} (field-row table-id "created"))))))))

(deftest a-field-hidden-before-settings-rows-stays-sensitive-on-a-published-table-test
  (mt/with-temp [:model/Database   {db-id :id}         {}
                 :model/Collection {collection-id :id} {}]
    (merge! db-id [orders-entry])
    (let [{table-id :id} (table-row db-id "orders")
          total-id       (:id (field-row table-id "total"))]
      (publish! table-id collection-id)
      (t2/update! (t2/table-name :model/Field) {:id total-id} {:visibility_type "sensitive"})
      (merge! db-id [(assoc orders-entry :description "Changed")])
      (testing "a Field that the receiver hid with no settings row stays sensitive"
        (is (= 0 (t2/count :model/FieldUserSettings :field_id total-id)))
        (is (=? {:visibility_type :sensitive} (field-row table-id "total")))))))

(deftest a-nested-field-merges-under-the-parent-its-entry-merges-into-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :schema "public" :name "events" :active true})
          field!   (fn [field]
                     (t2/insert-returning-pk! :model/Field (merge {:table_id      table-id
                                                                   :base_type     :type/Text
                                                                   :database_type "TEXT"}
                                                                  field)))
          retired  (field! {:name "Payload" :active false})
          old-kind (field! {:name "kind" :parent_id retired :active false})
          payload  (field! {:name "payload"})]
      (try
        (merge! db-id [{:schema "public" :name "events"
                        :fields [{:path ["payload"] :base_type "type/Text" :database_type "TEXT"}
                                 {:path ["payload" "kind"] :base_type "type/Text" :database_type "TEXT"}]}])
        (testing "a nested Field does not merge into one under a retired parent whose name differs by case"
          (is (= [payload] (t2/select-fn-vec :parent_id :model/Field :table_id table-id :name "kind" :active true)))
          (is (false? (t2/select-one-fn :active :model/Field :id old-kind))))
        (finally
          ;; MySQL does not delete a Database while one of its Fields is the parent of another
          (t2/delete! :model/Field :table_id table-id :parent_id [:not= nil]))))))

(deftest a-merged-table-counts-as-synced-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id :schema "public" :name "orders"
                                                 :initial_sync_status "incomplete"}]
    (merge! db-id [orders-entry])
    (testing "a Table that the receiver had before its first sync ended counts as synced once it is merged"
      (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Table :id table-id))))))
