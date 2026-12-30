(ns ^:synchronized metabase-enterprise.remote-sync.table-remapping-queries-test
  "Tests of the queries of a worktree that has replacement tables."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.query-processor :as qp.core]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.field-values.distinct-batch :as distinct-batch]
   [metabase.warehouse-schema.metadata-from-qp :as metadata-from-qp]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(defn- remap-table!
  "Records, in the current worktree, that the test Table `replacement` replaces the test Table `original` in the
  Database with `database-id`."
  [database-id original replacement]
  (let [[from to] (for [table [original replacement]]
                    (t2/select-one [:model/Table :schema :name] :id (mt/id table)))]
    ;; inserted without the model, which refuses a replacement in the schema of the test data
    (t2/insert! :remote_sync_table_remapping {:database_id     database-id
                                              :from_schema     (:schema from)
                                              :from_table_name (:name from)
                                              :to_schema       (:schema to)
                                              :to_table_name   (:name to)
                                              :worktree_id     (mdb/worktree-id)})))

(defn- do-in-worktree!
  "Calls `f` with the id of the test Table `replacement`, in a new worktree where it replaces the test Table
  `original`."
  [original replacement f]
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (remap-table! (mt/id) original replacement)
      (f (mt/id replacement)))))

(defn- count-query [table-id]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp table-id)) (lib/count))))

(defn- native-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(defn- row-count [query]
  (ffirst (mt/formatted-rows [int] (qp/process-query query))))

(deftest ^:mb/driver-tests queries-read-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:schemas]})
    ;; compiled in the main app, so that it has the name of the original
    (let [venues-sql (:query (qp.compile/compile (count-query (mt/id :venues))))
          users-sql  (:query (qp.compile/compile (count-query (mt/id :users))))]
      (do-in-worktree!
       :venues :categories
       (fn [replacement-id]
         (testing "a query on the original compiles to the same SQL as in the main app"
           (is (= venues-sql (:query (qp.compile/compile (count-query (mt/id :venues)))))))
         (testing "SQL and MBQL queries on the original read the replacement"
           (is (= 75 (row-count (native-query venues-sql))))
           (is (= 75 (row-count (count-query (mt/id :venues))))))
         (testing "a query on the replacement itself reads it too"
           (is (= 75 (row-count (count-query replacement-id)))))
         (testing "other tables are read as they are"
           (is (= 15 (row-count (native-query users-sql)))))))
      (testing "the main app reads the original"
        (is (= 100 (row-count (native-query venues-sql))))))))

(deftest shown-sql-keeps-names-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (is (str/includes? (get-in (mt/with-test-user :crowberto (qp/process-query (count-query (mt/id :venues))))
                                [:data :native_form :query])
                        "\"VENUES\"")))))

(deftest unparseable-sql-is-refused-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [sql "SELECT FROM venues WHERE (("]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't find the remapped tables"
                             (qp/process-query (native-query sql))))
       (testing "with a 400 that has the SQL and not the error of the parser"
         (let [e (try
                   (remote-sync/remap-sql (mt/id) sql)
                   (catch clojure.lang.ExceptionInfo e
                     e))]
           (is (=? {:status-code 400} (ex-data e)))
           (is (str/ends-with? (ex-message e) (str "or simplify it: " sql)))
           (is (nil? (ex-cause e)))))
       (testing "a query that a user runs fails with that message, as an error of the query and not of the server"
         (is (=? {:status     :failed
                  :error_type :invalid-query
                  :error      #(str/ends-with? % (str "or simplify it: " sql))}
                 (qp.core/process-query (qp.core/userland-query (native-query sql))))))
       (testing "over HTTP the answer is a 400 with that message"
         (is (=? {:error #(str/ends-with? % (str "or simplify it: " sql))}
                 (mt/user-http-request :crowberto :post 400 "dataset"
                                       (worktree.tu/worktree-request-options (mdb/worktree-id))
                                       (native-query sql)))))))))

(deftest other-sql-is-kept-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [remap-sql #(remote-sync/remap-sql (mt/id) %)]
       (testing "a native query that is not SQL"
         (is (= {:find "venues"} (remap-sql {:find "venues"}))))
       (testing "SQL that names no remapped table reads the same tables"
         (is (re-find #"(?i)users" (remap-sql "SELECT * FROM users")))
         (is (not (re-find #"(?i)categories" (remap-sql "SELECT * FROM users")))))
       (testing "it is parsed too, so it is refused when it can't be"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't find the remapped tables"
                               (remap-sql "SELECT FROM users WHERE (("))))))))

(deftest sql-that-names-a-remapped-table-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [remap-sql #(remote-sync/remap-sql (mt/id) %)
           rename!   (fn [table-name]
                       (t2/update! (t2/table-name :model/RemoteSyncTableRemapping) :database_id (mt/id)
                                   {:from_table_name table-name}))]
       (testing "the name counts in upper and lower case"
         (is (str/includes? (remap-sql "SELECT * FROM Venues") "CATEGORIES")))
       (testing "a name with Unicode escapes is refused"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't find the remapped tables"
                               (remap-sql "SELECT * FROM U&\"VENU\\0045S\""))))
       (testing "a name that SQL escapes counts too"
         (rename! "we\"ird")
         (is (str/includes? (remap-sql "SELECT * FROM \"we\"\"ird\"") "CATEGORIES")))
       (testing "a name with a letter whose lower case depends on the letters before it"
         (rename! "Σ9")
         (is (str/includes? (remap-sql "SELECT * FROM public.Σ9") "CATEGORIES")))))))

(deftest main-app-looks-nothing-up-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [database-id (mt/id)
           lookups     #(events.tu/statement-count!
                         (fn []
                           (remote-sync/remap-sql database-id "SELECT * FROM venues")))]
       (is (pos? (lookups)))
       (mdb/with-default-worktree-scope
         (is (zero? (lookups))))
       (mdb/with-all-worktrees-scope
         (is (zero? (lookups))))))))

(deftest table-metadata-comes-from-replacement-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     ;; the Table and Fields of the original: only the rewrite makes them give the replacement's 75 rows
     (let [table  (t2/select-one :model/Table :id (mt/id :venues))
           fields (t2/select-fn->fn (comp u/lower-case-en :name) identity :model/Field :table_id (mt/id :venues))
           id     (fields "id")]
       (testing "counts of field analysis"
         (is (= 75 (metadata-from-qp/field-distinct-count id))))
       (testing "sampled rows"
         (is (= 75 (count (driver/table-rows-sample :h2 table [id] (constantly conj) nil)))))
       (testing "scanned field values"
         (is (contains? (set (map first (:values (field-values/distinct-values (fields "name"))))) "African")))
       (testing "field values scanned in a batch"
         (is (= 75 (get-in (distinct-batch/run-distinct-batch :h2 table [id]) [(:id id) :raw-count]))))
       (testing "linked filter values"
         (is (= 75 (count (:values (chain-filter/chain-filter (:id id) nil))))))
       (testing "the range of a linked filter"
         (is (=? {:distinct-count 75} (chain-filter/chain-filter-range (:id id) nil))))))))

(deftest field-values-are-not-stored-in-a-worktree-test
  (mt/with-temp-vals-in-db :model/Field (mt/id :venues :name) {:has_field_values :list}
    (let [field   (t2/select-one :model/Field :id (mt/id :venues :name))
          stored? #(t2/exists? :model/FieldValues :field_id (:id field))]
      (t2/delete! :model/FieldValues :field_id (:id field))
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (testing "the values of a Field that has none stored come from the replacement"
           (is (contains? (set (:values (field-values/get-or-create-full-field-values! field))) "African"))
           (is (not (stored?))))
         (testing "a scan of the Field"
           (is (= ::field-values/fv-skipped (field-values/create-or-update-full-field-values! field)))
           (is (not (stored?))))
         (testing "the values of a linked filter"
           (is (= [["African"]]
                  (:values (chain-filter/chain-filter (:id field)
                                                      [{:field-id (mt/id :venues :id), :op :=, :value [1]}]))))
           (is (not (stored?))))))
      (testing "the main app stores them"
        (is (contains? (set (:values (field-values/get-or-create-full-field-values! field))) "Red Medicine"))
        (is (stored?)))
      (testing "and the worktree reads what the main app stored"
        (do-in-worktree!
         :venues :categories
         (fn [_replacement-id]
           (is (contains? (set (:values (field-values/get-or-create-full-field-values! field))) "Red Medicine"))))))))

(deftest feature-is-required-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (mt/with-premium-features #{}
       (is (= "SELECT * FROM venues" (remote-sync/remap-sql (mt/id) "SELECT * FROM venues")))))))

(deftest results-are-not-cached-in-a-worktree-test
  (let [run-query! #(qp/process-query (assoc (native-query "SELECT count(*) FROM venues")
                                             :cache-strategy {:type             :ttl
                                                              :multiplier       1000
                                                              :avg-execution-ms 1000
                                                              :min_duration_ms  0}))]
    (run-query!)
    (is (=? {:cache/details {:cached true}, :data {:rows [[100]]}} (run-query!)))
    (do-in-worktree!
     :venues :categories
     (fn [_replacement-id]
       (testing "a worktree doesn't read what the main app cached"
         (is (= [[75]] (mt/rows (run-query!)))))
       (testing "nor caches its own results"
         (is (not (:cached (:cache/details (run-query!))))))))
    (testing "the main app still reads its own cached results"
      (is (=? {:cache/details {:cached true}, :data {:rows [[100]]}} (run-query!))))))

(deftest remappings-of-another-worktree-are-not-read-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (mt/with-temp [:model/RemoteSyncWorktree {other-worktree-id :id} {}]
       (mdb/with-worktree-scope other-worktree-id
         (remote-sync/ensure-built-ins!)
         (remap-table! (mt/id) :venues :users)
         (testing "the later worktree reads its own replacement of the table"
           (is (= 15 (row-count (count-query (mt/id :venues)))))))
       (testing "the earlier worktree still reads its own replacement"
         (is (= 75 (row-count (count-query (mt/id :venues))))))))))

(deftest remappings-of-another-database-are-not-read-test
  (mt/with-temp [:model/Database {other-database-id :id} {:engine :h2}]
    (do-in-worktree!
     :venues :categories
     (fn [_replacement-id]
       (remap-table! other-database-id :venues :users)
       (testing "a query reads the replacement that its own Database has"
         (is (= 75 (row-count (count-query (mt/id :venues))))))))))

(deftest unused-field-values-are-read-in-a-worktree-test
  (let [field  (t2/select-one :model/Field :id (mt/id :venues :price))
        values! #(select-keys (field-values/get-or-create-full-field-values! field) [:values :human_readable_values])]
    ;; stores the values when none are stored
    (values!)
    (mt/with-temp-vals-in-db :model/FieldValues (:id (field-values/get-latest-full-field-values (:id field)))
                             {:values                [1 2]
                              :human_readable_values ["one" "two"]
                              :last_used_at          (t/minus (t/offset-date-time) (t/days 30))}
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (testing "a worktree reads the stored values and their display values, however long ago they were used"
            (is (= {:values [1 2], :human_readable_values ["one" "two"]}
                   (values!)))))
        (testing "the next read in the main app still refreshes them from the warehouse"
          (is (= {:values [1 2 3 4], :human_readable_values ["one" "two" "3" "4"]}
                 (values!))))))))

(deftest name-that-may-be-a-remapped-table-is-refused-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (t2/update! (t2/table-name :model/RemoteSyncTableRemapping) :database_id (mt/id)
                 {:from_schema "OTHER", :from_table_name "FOO"})
     (let [query    (native-query "SELECT * FROM foo")
           message? #(str/includes? % "names the table FOO without its schema")]
       (testing "a query that a user runs fails with a message that asks for the schema"
         (is (=? {:status :failed, :error_type :invalid-query, :error message?}
                 (qp.core/process-query (qp.core/userland-query query)))))
       (testing "over HTTP the answer is a 400 with that message"
         (is (=? {:error_type "invalid-query", :error message?}
                 (mt/user-http-request :crowberto :post 400 "dataset"
                                       (worktree.tu/worktree-request-options (mdb/worktree-id))
                                       query))))
       (testing "the name with its schema is replaced"
         (is (str/includes? (remote-sync/remap-sql (mt/id) "SELECT * FROM other.foo") "CATEGORIES")))))))

(deftest stored-linked-filter-values-are-read-in-a-worktree-test
  (mt/with-temp-vals-in-db :model/Field (mt/id :venues :name) {:has_field_values :list}
    (let [field-id    (mt/id :venues :name)
          constraints [{:field-id (mt/id :venues :id), :op :=, :value [1]}]
          values!     #(:values (chain-filter/chain-filter field-id constraints))]
      (t2/delete! :model/FieldValues :field_id field-id :type :advanced)
      (testing "the main app stores the values of a linked filter"
        (is (= [["Red Medicine"]] (values!)))
        (is (t2/exists? :model/FieldValues :field_id field-id :type :advanced)))
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (testing "a worktree reads the stored ones and not those of the replacement"
           (is (= [["Red Medicine"]] (values!))))
         (testing "without stored ones it reads the replacement"
           (t2/delete! :model/FieldValues :field_id field-id :type :advanced)
           (is (= [["African"]] (values!)))))))))

(deftest sql-is-kept-without-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (doseq [[description sql] {"SQL"                     "select  *  from Venues"
                                 "SQL that can't be parsed" "SELECT FROM venues WHERE (("}]
        (testing (str description " runs as written in a worktree without replacements")
          (is (= sql (remote-sync/remap-sql (mt/id) sql)))))
      (testing "a query reads the original"
        (is (= 100 (row-count (native-query "SELECT count(*) FROM venues"))))))))

(deftest scan-in-a-worktree-reads-no-warehouse-test
  (let [field-id (mt/id :venues :price)
        original (mt/original-fn #'field-values/distinct-values)
        reads    (atom 0)
        rescan!  #(mt/user-http-request :crowberto :post 200 (format "field/%d/rescan_values" field-id) %)]
    (mt/with-dynamic-fn-redefs [field-values/distinct-values (fn [& args]
                                                               (swap! reads inc)
                                                               (apply original args))]
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (testing "a scan of a Field that is requested in a worktree doesn't read the warehouse"
           (is (= {:status "success"} (rescan! (worktree.tu/worktree-request-options (mdb/worktree-id)))))
           (is (= 0 @reads)))))
      (testing "one that is requested in the main app does"
        (is (= {:status "success"} (rescan! {})))
        (is (= 1 @reads))))))

(defn- query-with-text-variables
  "The query `sql` whose variables have the texts of `variable->text`."
  [sql variable->text]
  (-> (native-query sql)
      (lib/with-template-tags (into {}
                                    (for [variable (keys variable->text)]
                                      [variable {:id variable, :name variable, :display-name variable, :type :text}])))
      (assoc :parameters (for [[variable text] variable->text]
                           {:type :category, :target [:variable [:template-tag variable]], :value text}))))

(deftest ^:mb/driver-tests variables-keep-their-places-test
  (mt/test-drivers #{:h2 :postgres}
    (do-in-worktree!
     :venues :categories
     (fn [_replacement-id]
       (is (= [["A" "B" "African"]]
              (mt/rows (qp/process-query
                        (query-with-text-variables "SELECT {{a}} a, {{b}} b, name FROM venues WHERE name = {{c}}"
                                                   {"a" "A", "b" "B", "c" "African"})))))))))

(deftest unstored-field-values-are-complete-test
  (mt/with-temp-vals-in-db :model/Field (mt/id :venues :name) {:has_field_values :list}
    (let [field    (t2/select-one :model/Field :id (mt/id :venues :name))
          original (mt/original-fn #'field-values/distinct-values)
          user-ids (atom [])]
      (t2/delete! :model/FieldValues :field_id (:id field))
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (testing "values that are not stored say that the Field has more of them"
           (binding [field-values/*distinct-limit* 5]
             (is (=? {:values #(= 5 (count %)), :has_more_values true}
                     (field-values/get-or-create-full-field-values! field)))))
         (testing "they are read from the router database, so without the current user"
           (mt/with-dynamic-fn-redefs [field-values/distinct-values (fn [& args]
                                                                      (swap! user-ids conj api/*current-user-id*)
                                                                      (apply original args))]
             (mt/with-test-user :crowberto
               (field-values/get-or-create-full-field-values! field)))
           (is (= [nil] @user-ids))))))))

(deftest ^:mb/driver-tests variables-keep-their-places-in-rewritten-functions-test
  (mt/test-drivers #{:postgres}
    (doseq [[sql variable->text] {"SELECT strpos({{a}}, {{b}}) FROM venues LIMIT 1" {"a" "abcab", "b" "b"}
                                  "SELECT ltrim({{a}}, {{b}}) FROM venues LIMIT 1"  {"a" "paidp", "b" "p"}}]
      (testing sql
        (let [query (query-with-text-variables sql variable->text)
              rows  (mt/rows (qp/process-query query))]
          (do-in-worktree!
           :venues :categories
           (fn [_replacement-id]
             (is (= rows (mt/rows (qp/process-query query)))))))))))

(deftest ^:mb/driver-tests rewritten-sql-means-the-same-test
  (mt/test-drivers #{:postgres}
    ;; no value depends on the rows of the table, so the original and the replacement give the same one
    (doseq [value ["E'\\\\d'"
                   "cast(timestamp '2024-01-01' + interval '1 day 12:00' as text)"
                   "cast(timestamp '2024-01-10' + interval '5 days ago' as text)"
                   "regexp_replace('PAID', 'pa', 'x', 'i')"
                   "cast(round(date_part('month', timestamp '2024-02-01') / 4) as integer)"]]
      (testing value
        (let [query (native-query (format "SELECT %s AS v FROM venues LIMIT 1" value))
              rows  (mt/rows (qp/process-query query))]
          (do-in-worktree!
           :venues :categories
           (fn [_replacement-id]
             (is (= rows (mt/rows (qp/process-query query)))))))))))

(deftest ^:mb/driver-tests columns-without-alias-keep-their-names-test
  (mt/test-drivers #{:postgres}
    (let [query        (native-query "SELECT char_length(name), pow(2, 2) FROM venues LIMIT 1")
          column-names #(map :name (mt/cols (qp/process-query query)))
          main-names   (column-names)]
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (is (= main-names (column-names))))))))
