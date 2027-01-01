(ns metabase-enterprise.data-testing.db-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.actions.models :as actions.models]
   [metabase.test :as mt]
   [metabase.util :as u]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline]))

(deftest latest-suite-runs-breaks-start-time-tie-by-id-test
  (let [start (t/instant)]
    (mt/with-temp [:model/TestSuite    {suite-id :id} {}
                   :model/TestSuiteRun {run-1 :id}    {:suite_id suite-id :start_time start}
                   :model/TestSuiteRun {run-2 :id}    {:suite_id suite-id :start_time start}]
      (testing "premise: the run inserted first has the smaller id"
        (is (< run-1 run-2)))
      (testing "of two runs that started at the same time, the newest is the one with the larger id"
        (is (= [run-2] (mapv :id (data-testing.db/latest-suite-runs [suite-id]))))))))

(deftest latest-suite-runs-keeps-one-run-of-each-suite-test
  (let [start   (t/instant)
        earlier (t/minus start (t/minutes 1))]
    (mt/with-temp [:model/TestSuite    {suite-1 :id} {}
                   :model/TestSuite    {suite-2 :id} {}
                   :model/TestSuite    {suite-3 :id} {}
                   :model/TestSuiteRun _             {:suite_id suite-1 :start_time start}
                   :model/TestSuiteRun {tied :id}    {:suite_id suite-1 :start_time start}
                   :model/TestSuiteRun _             {:suite_id suite-1 :start_time earlier}
                   ;; shares the newest start of the first suite, so a query that mixes the suites' starts would keep it
                   :model/TestSuiteRun _             {:suite_id suite-2 :start_time start}
                   :model/TestSuiteRun {newest :id}  {:suite_id suite-2 :start_time (t/plus start (t/minutes 1))}]
      (is (= {suite-1 [tied], suite-2 [newest]}
             (update-vals (group-by :suite_id (data-testing.db/latest-suite-runs [suite-1 suite-2 suite-3]))
                          #(mapv :id %)))))))

(deftest latest-test-runs-keeps-one-run-of-each-test-test
  (let [start   (t/instant)
        earlier (t/minus start (t/minutes 1))
        created #t "2025-01-01T00:00:00Z"]
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-1 :id}       {:transform_id transform-id :created_at created}
                   :model/TransformTest {test-2 :id}       {:transform_id transform-id :created_at created}
                   :model/TransformTest {test-3 :id}       {:transform_id transform-id :created_at created}
                   :model/DataTestRun   _                  {:test_id test-1 :start_time start}
                   :model/DataTestRun   {tied :id}         {:test_id test-1 :start_time start}
                   :model/DataTestRun   _                  {:test_id test-1 :start_time earlier}
                   :model/DataTestRun   _                  {:test_id test-2 :start_time start}
                   :model/DataTestRun   {newest :id}       {:test_id test-2 :start_time (t/plus start (t/minutes 1))}
                   ;; a run from before the test was created belongs to a deleted test that had the same id
                   :model/DataTestRun   _                  {:test_id test-3 :start_time #t "2024-01-01T00:00:00Z"}]
      (is (= {test-1 [tied], test-2 [newest]}
             (update-vals (group-by :test_id (data-testing.db/latest-test-runs :transform #{test-1 test-2 test-3}))
                          #(mapv :id %)))))))

(deftest ^:synchronized reads-over-partitions-test
  (let [later #(t/plus (t/instant) (t/minutes %))]
    (mt/with-temp [:model/Transform     {tf :id}     {}
                   :model/TransformTest {test1 :id}  {:transform_id tf}
                   :model/TransformTest {test2 :id}  {:transform_id tf}
                   :model/TransformTest {test3 :id}  {:transform_id tf}
                   :model/DataTestRun   _            {:test_id test1 :start_time (later 1)}
                   :model/DataTestRun   _            {:test_id test2 :start_time (later 2)}
                   :model/DataTestRun   _            {:test_id test3 :start_time (later 3)}
                   :model/DataTestRun   _            {:test_id test1 :start_time (later 4)}
                   :model/DataTestRun   _            {:test_id test3 :start_time (later 5)}
                   :model/TestSuite     {suite1 :id} {}
                   :model/TestSuite     {suite2 :id} {}
                   :model/TestSuite     {suite3 :id} {}
                   :model/TestSuiteRun  _            {:suite_id suite1 :start_time (later 1)}
                   :model/TestSuiteRun  _            {:suite_id suite1 :start_time (later 2)}
                   :model/TestSuiteRun  _            {:suite_id suite3 :start_time (later 3)}]
      (let [filters {:test-type :transform :test-ids #{test1 test2 test3}}]
        (testing "a page sorted and limited over partitions"
          (is (= (mapv :id (data-testing.db/test-runs filters 2 1))
                 (mapv :id (mt/with-partition-size 2 (data-testing.db/test-runs filters 2 1)))))
          (is (= 2 (count (mt/with-partition-size 2 (data-testing.db/test-runs filters 2 1))))))
        (testing "a count summed over partitions"
          (is (= 5
                 (data-testing.db/test-run-count filters)
                 (mt/with-partition-size 2 (data-testing.db/test-run-count filters)))))
        (testing "the newest run of each test over partitions"
          (is (= (set (map :id (data-testing.db/latest-test-runs :transform #{test1 test2 test3})))
                 (set (map :id (mt/with-partition-size 2 (data-testing.db/latest-test-runs :transform #{test1 test2 test3})))))))
        (testing "the newest run of each suite over partitions"
          (is (= 2 (count (data-testing.db/latest-suite-runs [suite1 suite2 suite3]))))
          (is (= (set (data-testing.db/latest-suite-runs [suite1 suite2 suite3]))
                 (set (mt/with-partition-size 2 (data-testing.db/latest-suite-runs [suite1 suite2 suite3]))))))
        (testing "rows locked in id order over partitions"
          (is (= (sort [suite1 suite2 suite3])
                 (mapv :id (data-testing.db/test-suites-for-update [suite3 suite1 suite2]))
                 (mapv :id (mt/with-partition-size 2 (data-testing.db/test-suites-for-update [suite3 suite1 suite2])))))))))
  (mt/with-temp [:model/Collection        {coll :id} {}
                 :model/Measure           {m1 :id}   (data-testing.test-util/from-google-measure)
                 :model/Measure           {m2 :id}   (data-testing.test-util/from-google-measure)
                 :model/Measure           {m3 :id}   (data-testing.test-util/from-google-measure)
                 :model/MeasureTest       {mt1 :id}  {:measure_id m1}
                 :model/MeasureTest       {mt2 :id}  {:measure_id m2}
                 :model/MeasureTest       {mt3 :id}  {:measure_id m3}
                 :model/MeasureTest       {mt4 :id}  {:measure_id m3}
                 ;; Remote sync lists the tests of measures on a table published in a collection.
                 :model/TableUserSettings _          {:table_id (mt/id :people) :is_published true :collection_id coll}]
    (let [same-over-partitions (fn [f]
                                 (let [whole       (sort-by :id (f))
                                       partitioned (sort-by :id (mt/with-partition-size 2 (f)))]
                                   (testing "premise: the read finds every row"
                                     (is (= 3 (count (distinct (map :id whole))))))
                                   (is (= whole partitioned))))]
      (testing "measures by ids over partitions"
        (same-over-partitions #(data-testing.db/measures-by-ids [m3 m1 m2])))
      (testing "the measure tests remote sync lists, with their measures, over partitions"
        (same-over-partitions #(data-testing.db/synced-measure-test-items [mt4 mt1 mt2])))
      (testing "the ids of the tests of measures over partitions"
        (is (= #{mt1 mt2 mt3 mt4}
               (set (data-testing.db/saved-test-ids-of-subjects :model/MeasureTest :measure_id [m3 m1 m2]))
               (set (mt/with-partition-size 2
                      (data-testing.db/saved-test-ids-of-subjects :model/MeasureTest :measure_id [m3 m1 m2]))))))
      (testing "the ids and names of the tests of measures over partitions"
        (let [names-of-tests #(set (data-testing.db/saved-test-names-of-subjects
                                    :model/MeasureTest :measure_id [m3 m1 m2]))]
          (is (= #{mt1 mt2 mt3 mt4} (set (map :id (names-of-tests)))))
          (is (= (names-of-tests) (mt/with-partition-size 2 (names-of-tests))))))))
  (mt/with-temp [:model/Database {db-2 :id}      {:engine :h2 :details {}}
                 :model/Database {db-3 :id}      {:engine :h2 :details {}}
                 :model/Table    {orders-2 :id}  {:db_id db-2 :schema "PUBLIC" :name "ORDERS" :active true}
                 :model/Table    _               {:db_id db-3 :schema "PUBLIC" :name "Orders" :active false}
                 :model/Table    {people-3 :id}  {:db_id db-3 :schema "PUBLIC" :name "people" :active true}]
    (testing "the active tables of several databases, by name, over partitions"
      (let [read #(data-testing.db/active-tables-named [(mt/id) db-2 db-3]
                                                       ["orders" "people" "venues" "no_such_table"])]
        (is (= #{(mt/id :orders) (mt/id :people) (mt/id :venues) orders-2 people-3}
               (set (map :id (read)))
               (set (map :id (mt/with-partition-size 2 (read)))))))))
  (data-testing.test-util/with-subject-cleanup
    (let [database! #(t2/insert-returning-pk! :model/Database {:name % :engine :h2 :details {}})
          db-ids    (mapv #(database! (str "partitioned " %)) (range 3))
          subjects  (mapv data-testing.test-util/subjects-on! db-ids)
          unread    (data-testing.test-util/subjects-on! (database! "not read"))
          card-test! (fn [fixture-id]
                       (t2/insert-returning-pk! :model/CardTest
                                                {:card_id      (:card unread)
                                                 :creator_id   (mt/user->id :crowberto)
                                                 :name         fixture-id
                                                 :inputs       [{:table      {:schema "PUBLIC" :name "ORDERS"}
                                                                 :format     :fixture
                                                                 :fixture_id fixture-id}]
                                                 :expectations []}))
          texts     ["fixture-a" "fixture-b" "fixture-c"]
          named     (mapv card-test! texts)]
      (card-test! "fixture-z")
      (testing "the implicit actions of the models of several databases, over partitions"
        (let [read #(actions.models/model-implicit-action-ids-of-databases db-ids)]
          (is (= (set (map :model-action subjects))
                 (set (read))
                 (set (mt/with-partition-size 2 (read)))))))
      (testing "the saved tests whose inputs contain one of several texts, over partitions"
        (let [read #(data-testing.db/saved-test-ids-with-inputs-containing-any :model/CardTest texts)]
          (is (= (set named)
                 (set (read))
                 (set (mt/with-partition-size 2 (read))))))))))

(defn- run-selects
  "The SQL of each SELECT on DataTestRun that `thunk` runs."
  [thunk]
  (let [selects (atom [])]
    (methodical/add-aux-method-with-unique-key!
     #'t2.pipeline/transduce-execute-with-connection
     :around :default
     (fn [next-method rf conn query-type model query]
       (when (and (= :model/DataTestRun model)
                  (sequential? query)
                  (str/starts-with? (u/upper-case-en (first query)) "SELECT"))
         (swap! selects conj (first query)))
       (next-method rf conn query-type model query))
     ::run-selects)
    (try
      (thunk)
      (finally
        (methodical/remove-aux-method-with-unique-key!
         #'t2.pipeline/transduce-execute-with-connection
         :around :default
         ::run-selects)))
    @selects))

(deftest synced-card-and-transform-test-items-without-a-collection-test
  (mt/with-temp [:model/Card          {card-id :id}           {:collection_id nil}
                 :model/CardTest      {card-test-id :id}      {:card_id card-id}
                 :model/Transform     {transform-id :id}      {:collection_id nil}
                 :model/TransformTest {transform-test-id :id} {:transform_id transform-id}]
    (testing "a card test on a card in no Collection is listed"
      (is (=? [{:id card-test-id :card {:id card-id}}]
              (data-testing.db/synced-card-test-items [card-test-id]))))
    (testing "a transform test on a transform in no Collection is listed"
      (is (=? [{:id transform-test-id :transform {:id transform-id}}]
              (data-testing.db/synced-transform-test-items [transform-test-id]))))))

(deftest synced-segment-and-measure-test-items-without-a-collection-test
  (mt/with-temp [:model/Segment     {segment-id :id}      (data-testing.test-util/segment-on (mt/id :people) "Segment")
                 :model/SegmentTest {segment-test-id :id} {:segment_id segment-id}
                 :model/Measure     {measure-id :id}      (data-testing.test-util/measure-on (mt/id :people) "Measure")
                 :model/MeasureTest {measure-test-id :id} {:measure_id measure-id}]
    (let [segment-tests #(data-testing.db/synced-segment-test-items [segment-test-id])
          measure-tests #(data-testing.db/synced-measure-test-items [measure-test-id])
          segment-item  {:id segment-test-id :segment {:id segment-id :table {:id (mt/id :people)}}}
          measure-item  {:id measure-test-id :measure {:id measure-id :table {:id (mt/id :people)}}}]
      (mt/with-temp [:model/Collection        {collection-id :id} {}
                     :model/TableUserSettings _                   {:table_id      (mt/id :people)
                                                                   :is_published  true
                                                                   :collection_id collection-id}]
        (testing "control: the tests on a Table in a Collection are listed"
          (is (=? [segment-item] (segment-tests)))
          (is (=? [measure-item] (measure-tests)))))
      (testing "premise: the Table is in no Collection"
        (is (nil? (t2/select-one-fn :collection_id :model/Table :id (mt/id :people)))))
      (testing "a segment test on a Table in no Collection is listed"
        (is (=? [segment-item] (segment-tests))))
      (testing "a measure test on a Table in no Collection is listed"
        (is (=? [measure-item] (measure-tests)))))))

(deftest ^:synchronized run-reads-do-not-select-the-result-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                          :created_at   #t "2025-01-01T00:00:00Z"}
                 :model/DataTestRun   {run-id :id}       {:test_id test-id
                                                          :status  :error
                                                          :result  {:message    "The query under test failed to run."
                                                                    :error-code "transform-test.query-failed"}}]
    (let [filters {:test-type :transform :test-ids #{test-id}}]
      (doseq [[description read] {"a page of runs"             #(data-testing.db/test-runs filters 10 0)
                                  "a page over partitions"     #(mt/with-partition-size 1
                                                                  (data-testing.db/test-runs
                                                                   (update filters :test-ids conj Integer/MAX_VALUE)
                                                                   10 0))
                                  "the newest run of each test" #(data-testing.db/latest-test-runs :transform #{test-id})
                                  "one run"                    #(data-testing.db/test-run run-id)
                                  "detail without the result"  #(data-testing.db/test-run-detail
                                                                 :transform test-id run-id false)}]
        (testing description
          (let [selects (run-selects read)]
            (is (seq selects))
            (is (every? #(not (re-find #"(?i)\bresult\b|\*" %)) selects))))))
    (testing "the read of a run with its result does select it"
      (is (some #(re-find #"(?i)\bresult\b" %)
                (run-selects #(data-testing.db/test-run-detail :transform test-id run-id true)))))))

(defn- selected-columns
  "The select list of the outermost SELECT of `sql`."
  [sql]
  (second (re-find #"(?is)^\s*select\s+(.*?)\s+from\b" sql)))

(deftest ^:synchronized prune-reads-do-not-select-the-result-test
  (mt/with-temp [:model/DataTestRun _ {:test_id    nil
                                       :status     :error
                                       :start_time #t "2025-01-01T00:00:00Z"
                                       :result     {:message    "The query under test failed to run."
                                                    :error-code "transform-test.query-failed"}}]
    (let [cutoff (t/offset-date-time)]
      (doseq [[description thunk] {"the runs with a result to clear" #(data-testing.db/test-run-ids-with-result-before
                                                                       cutoff 10)
                                   "the runs to delete"              #(data-testing.db/expired-test-run-ids cutoff 10)}]
        (testing description
          (is (seq (thunk)))
          (let [selects (run-selects thunk)]
            (is (seq selects))
            (is (= [] (filterv #(re-find #"(?i)\bresult\b|\*" (selected-columns %)) selects)))))))))

(deftest ^:synchronized active-table-ids-and-card-test-types-over-partitions-test
  (mt/with-temp [:model/Table    {active1 :id}   {:active true}
                 :model/Table    {active2 :id}   {:active true}
                 :model/Table    {inactive :id}  {:active false}
                 :model/Card     {question :id}  {:type :question}
                 :model/Card     {model :id}     {:type :model}
                 :model/CardTest {test1 :id}     {:card_id question}
                 :model/CardTest {test2 :id}     {:card_id model}
                 :model/CardTest {test3 :id}     {:card_id model}]
    (testing "the active tables among the ids, over partitions"
      (let [table-ids [active1 inactive active2 Integer/MAX_VALUE]]
        (is (= #{active1 active2}
               (data-testing.db/active-table-ids table-ids)
               (mt/with-partition-size 2 (data-testing.db/active-table-ids table-ids))))))
    (testing "the card type of each card test, over partitions"
      (is (= {test1 :question test2 :model test3 :model}
             (data-testing.db/card-types-of-card-tests [test1 test2 test3])
             (mt/with-partition-size 2 (data-testing.db/card-types-of-card-tests [test1 test2 test3])))))))

(deftest ^:synchronized saved-tests-where-by-subject-partitioned-test
  (mt/with-temp [:model/Transform     {tf1 :id}   {}
                 :model/Transform     {tf2 :id}   {}
                 :model/Transform     {tf3 :id}   {}
                 :model/Transform     {tf4 :id}   {}
                 :model/Transform     {tf5 :id}   {}
                 :model/TransformTest {t1a :id}   {:transform_id tf1}
                 :model/TransformTest {t1b :id}   {:transform_id tf1}
                 :model/TransformTest {t2 :id}    {:transform_id tf2}
                 :model/TransformTest {t3 :id}    {:transform_id tf3}
                 :model/TransformTest {t5 :id}    {:transform_id tf5}]
    (let [read #(set (map :id (data-testing.db/saved-tests-where :model/TransformTest
                                                                 :transform_id
                                                                 [tf5 tf3 tf1 tf2 tf4])))]
      (testing "the tests of every subject, over the default partition size"
        (is (= #{t1a t1b t2 t3 t5} (read))))
      (testing "the tests of subjects that span several partitions"
        (is (= #{t1a t1b t2 t3 t5} (mt/with-partition-size 2 (read))))))))
