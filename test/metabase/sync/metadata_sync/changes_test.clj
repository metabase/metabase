(ns metabase.sync.metadata-sync.changes-test
  (:require
   [clojure.test :refer :all]
   [metabase.sync.metadata-sync.blocks :as blocks]
   [metabase.sync.metadata-sync.changes :as changes]
   [metabase.sync.metadata-sync.hashes :as hashes]
   [metabase.sync.metadata-sync.links :as links]
   [metabase.sync.metadata-sync.pages :as pages]
   [metabase.sync.metadata-sync.stats :as stats]
   [metabase.sync.metadata-sync.tables :as tables]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- with-hash [entry]
  (assoc entry :hash (tables/entry-hash entry)))

(defn- add-tables!
  "Add Tables, each `[schema name field-names]`, to the Database with `db-id`."
  [db-id tables]
  (doseq [[table-schema table-name field-names] tables]
    (let [table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :schema table-schema :name table-name
                                                          :active true})]
      (doseq [[i field-name] (map-indexed vector field-names)]
        (t2/insert! :model/Field {:table_id table-id :name field-name :base_type :type/Text
                                  :database_type "TEXT" :position i :database_position i})))))

(def ^:private some-tables
  [[nil "loose" ["a"]]
   ["public" "orders" ["id" "total" "created"]]
   ["sales" "leads" ["id" "email"]]
   ["sales" "notes" ["id" "body"]]])

(defn- sent-keys
  "The keys of the Tables in the batches of `answer` of the given `batch-type`."
  [answer batch-type]
  (->> (:batches answer)
       (filter (comp #{batch-type} :type))
       (mapcat :tables)
       (map (juxt :schema :name))))

(deftest first-request-sends-every-table-test
  (mt/with-temp [:model/Database {db-id :id}  {}
                 :model/Table    {orders :id} {:db_id db-id :schema "public" :name "orders"}
                 :model/Field    _            {:table_id orders :name "id" :base_type :type/Integer}
                 :model/Table    _            {:db_id db-id :schema nil :name "people"}]
    (testing "a request with no blocks gets every Table, with its hash, in one tables batch over the whole Database"
      (is (= {:batches [{:type   "tables"
                         :covers [{:from nil :to nil}]
                         :tables (mapv with-hash (tables/entries (tables/selection db-id nil)))}]
              :more    true}
             (changes/changes! db-id {}))))))

(deftest a-table-deleted-while-answering-is-left-out-test
  (mt/with-temp [:model/Database {db-id :id} {}]
    (add-tables! db-id some-tables)
    (let [selected (tables/selection db-id nil)
          expected (mapv with-hash (tables/entries (rest selected)))]
      (t2/delete! :model/Table :id (:id (first selected)))
      (testing "a Table deleted after it was selected is left out, and each other Table is sent with its own entry"
        (mt/with-dynamic-fn-redefs [tables/selection (constantly selected)]
          (is (= expected (:tables (first (:batches (changes/changes! db-id {})))))))))))

(deftest schema-filter-test
  (mt/with-temp [:model/Database {sender :id} {}]
    (add-tables! sender some-tables)
    (is (= #{["sales" "leads"] ["sales" "notes"]}
           (set (sent-keys (changes/changes! sender {:schema-filter {:type "inclusion" :patterns "sales"}})
                           "tables"))))))

(defn- equal-receiver-blocks!
  "The tables and links blocks of a receiver that has every Table of the Database `db-id` as the sender has it."
  [db-id]
  (let [selected     (tables/selection db-id nil)
        table-hashes (hashes/table-hashes! selected)
        table-links  (links/table-links selected selected)
        entries      (fn [f] (->> selected
                                  (keep (fn [table] (when-let [entry (f table)]
                                                      (into [(pages/table-key table)] entry))))
                                  (sort-by first blocks/key-compare)
                                  vec))]
    {:tables (blocks/receiver-blocks (entries (fn [{id :id}] (let [{:keys [hash field-count]} (table-hashes id)]
                                                               [hash field-count]))))
     :links  (blocks/receiver-blocks (entries (fn [{id :id}] [(links/links-hash (table-links id [])) 1])))}))

(deftest kinds-are-sent-in-order-test
  (mt/with-temp [:model/Database    {sender :id} {}
                 :model/Table       {orders :id} {:db_id sender :schema "public" :name "orders" :estimated_row_count 3}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/Table       {people :id} {:db_id sender :schema "public" :name "people" :estimated_row_count 2}
                 :model/Field       {person :id} {:table_id people :name "id" :base_type :type/Integer}
                 :model/FieldValues _            {:field_id status :type :full :values ["a"]}]
    (t2/update! :model/Field :id status {:fk_target_field_id person})
    (let [known (equal-receiver-blocks! sender)]
      (testing "while a tables block differs, only tables are sent"
        (is (=? {:batches [{:type "tables"}] :more true} (changes/changes! sender {}))))
      (testing "when no tables block differs, the links are sent"
        (is (=? {:batches [{:type   "links"
                            :covers [{:from nil :to nil}]
                            :tables [{:schema "public" :name "orders"
                                      :hash   string?
                                      :links  [{:kind "fk" :field ["status"]
                                                :target {:schema "public" :table "people" :field ["id"]}}]}
                                     {:schema "public" :name "people" :hash string? :links []}]}]
                 :more    true}
                (changes/changes! sender {:known (select-keys known [:tables])}))))
      (testing "when no links block differs either, the stats are sent, and that is the end"
        (is (=? {:batches [{:type   "stats"
                            :covers [{:from nil :to nil}]
                            :tables [{:schema "public" :name "orders" :hash string? :estimated_row_count 3
                                      :field_values [{:field ["status"] :values ["a"]}]}
                                     {:schema "public" :name "people" :hash string? :estimated_row_count 2}]}]
                 :more    false}
                (changes/changes! sender {:known known}))))
      (let [stats-blocks #(blocks/receiver-blocks
                           (->> (hashes/table-stats-hashes! (tables/selection sender nil))
                                (map (fn [[table-id {:keys [hash]}]]
                                       [(pages/table-key (t2/select-one :model/Table :id table-id)) hash 1]))
                                (sort-by first blocks/key-compare)))]
        (testing "when nothing differs, nothing is sent"
          (is (= {:batches [] :more false}
                 (changes/changes! sender {:known (assoc known :stats (stats-blocks))}))))
        (testing "nor when each Table is a block of its own"
          (with-redefs [blocks/max-block-tables 1]
            (let [known (assoc (equal-receiver-blocks! sender) :stats (stats-blocks))]
              (is (= [2 2 2] (map (comp count known) [:tables :links :stats])))
              (is (= {:batches [] :more false}
                     (changes/changes! sender {:known known})))
              (testing "and only the block that differs is sent"
                (is (=? {:batches [{:type "tables" :tables [{:name "people"}]}]}
                        (changes/changes! sender {:known (assoc-in known [:tables 1 :hash] "other")})))))))))))

(deftest a-changed-table-sends-its-block-only-test
  (mt/with-temp [:model/Database {sender :id} {}]
    (add-tables! sender some-tables)
    (let [known (equal-receiver-blocks! sender)]
      ;; a test runs in one transaction, where the app DB's time does not move
      (t2/update! :model/Table {:db_id sender :name "leads"}
                  {:description "Leads" :updated_at #t "2037-01-01T00:00:00Z"})
      (testing "the one block of the receiver differs, and its whole range is sent again"
        (is (=? {:batches [{:type "tables" :covers [{:from nil :to nil}]}] :more true}
                (changes/changes! sender {:known known})))
        (is (= "Leads"
               (:description (first (filter (comp #{"leads"} :name)
                                            (:tables (first (:batches (changes/changes! sender {:known known}))))))))))
      (testing "a Table that is gone is not sent, and its range is covered, so the receiver retires it"
        (t2/update! :model/Table {:db_id sender :name "notes"} {:active false})
        (is (= #{[nil "loose"] ["public" "orders"] ["sales" "leads"]}
               (set (sent-keys (changes/changes! sender {:known known}) "tables"))))))))

(deftest a-wide-table-does-not-stall-test
  (mt/with-temp [:model/Database {sender :id} {}]
    (add-tables! sender [["s" "a" ["x"]] ["s" "wide" (mapv #(str "c" %) (range 30))] ["s" "z" ["x"]]])
    (testing "an answer stops past the soft limit, after two Tables of a range, and says there is more"
      (with-redefs [blocks/response-field-limit 10]
        (is (=? {:batches [{:type "tables" :covers [{:from nil :to ["s" "z"]}]}] :more true}
                (changes/changes! sender {})))
        (is (= [["s" "a"] ["s" "wide"]] (sent-keys (changes/changes! sender {}) "tables")))))))

(deftest an-answer-with-tables-builds-no-links-or-stats-test
  (mt/with-temp [:model/Database    {sender :id} {}
                 :model/Table       {orders :id} {:db_id sender :schema "PUBLIC" :name "orders" :estimated_row_count 3}
                 :model/Field       {status :id} {:table_id orders :name "status" :base_type :type/Text
                                                  :has_field_values :list}
                 :model/FieldValues _            {:field_id status :type :full :values ["a"]}]
    ;; the first request computes and stores the hashes
    (changes/changes! sender {})
    (let [calls       (atom [])
          table-stats (mt/original-fn #'stats/table-stats)
          table-links (mt/original-fn #'links/table-links)]
      (mt/with-dynamic-fn-redefs [stats/table-stats   (fn [& args]
                                                        (swap! calls conj :stats)
                                                        (apply table-stats args))
                                  links/table-links   (fn [& args]
                                                        (swap! calls conj :links)
                                                        (apply table-links args))
                                  hashes/stats-tokens (fn [& _] (swap! calls conj :stats-tokens) {})]
        (testing "an answer that sends tables says there is more, and builds no links or stats to say so"
          (is (=? {:batches [{:type "tables"}] :more true}
                  (changes/changes! sender {})))
          (is (= [] @calls)))))))
