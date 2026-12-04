(ns metabase-enterprise.data-testing.models.measure-test-test
  "MeasureTest model behavior: JSON columns, what deleting a test or its measure does, and permissions."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.app-db.core :as mdb]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private inputs
  [{:table   {:schema "PUBLIC" :name "PEOPLE"}
    :format  "rows"
    :columns [{:name "ID" :cast_type "INTEGER"}]
    :rows    [{"ID" 1}]}])

(def ^:private expectations
  [{:type "empty" :name "never negative" :sql "SELECT * FROM {{output}} WHERE result < 0"}])

(deftest json-columns-round-trip-test
  (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                 :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                      :inputs       inputs
                                                      :expectations expectations}]
    (let [measure-test (t2/select-one :model/MeasureTest :id test-id)]
      (testing "the inputs and expectations read back normalized"
        (is (= [{:table   {:schema "PUBLIC" :name "PEOPLE"}
                 :format  :rows
                 :columns [{:name "ID" :cast_type "INTEGER"}]
                 :rows    [{"ID" 1}]}]
               (:inputs measure-test)))
        (is (= [{:type :empty :name "never negative" :sql "SELECT * FROM {{output}} WHERE result < 0"}]
               (:expectations measure-test))))
      (testing "an entity id and timestamps are set on insert"
        (is (=? {:entity_id string? :created_at some? :updated_at some?} measure-test))))))

(deftest invalid-expectation-is-rejected-on-write-test
  (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
    (is (thrown? Exception
                 (t2/insert! :model/MeasureTest {:measure_id   measure-id
                                                 :creator_id   (mt/user->id :rasta)
                                                 :name         "a test"
                                                 :inputs       []
                                                 :expectations [{:type "empty" :name "no sql"}]})))
    (is (zero? (t2/count (t2/table-name :model/MeasureTest) :measure_id measure-id)))))

(deftest deleting-a-measure-test-keeps-its-runs-test
  (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                 :model/MeasureTest {test-id :id}    {:measure_id measure-id}
                 :model/DataTestRun {other-run :id}  {:test_type :card, :test_id test-id}]
    (mt/with-model-cleanup [:model/DataTestRun]
      (let [{run-id :id} (data-testing.run-tracking/start-run! :measure test-id)]
        (data-testing.run-tracking/finish-run! run-id :passed)
        (data-testing.models.measure-test/delete-measure-tests! [test-id])
        (testing "the run stays, with no test id"
          (is (=? {:test_id nil :status :passed} (t2/select-one :model/DataTestRun :id run-id))))
        (testing "a run of a card test with the same id keeps its test id"
          (is (= test-id (t2/select-one-fn :test_id :model/DataTestRun :id other-run))))))))

(deftest deleting-a-measure-deletes-its-tests-test
  (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                 :model/MeasureTest {test-id :id}    {:measure_id measure-id}
                 :model/MeasureTest {other-id :id}   {:measure_id measure-id}]
    (mt/with-model-cleanup [:model/DataTestRun]
      (let [run-ids   (mapv #(:id (data-testing.run-tracking/start-run! :measure %)) [test-id other-id])
            published (atom [])]
        (doseq [run-id run-ids]
          (data-testing.run-tracking/finish-run! run-id :passed))
        (with-redefs [events/publish-event! (fn [topic event]
                                              (when (= :event/measure-test-delete topic)
                                                (swap! published into (map (comp :id :previous-object) (:changes event)))))]
          (measure/delete-measures! [measure-id]))
        (testing "runs of deleted tests stay with no test id"
          (is (=? [{:test_id nil :status :passed} {:test_id nil :status :passed}]
                  (mapv #(t2/select-one :model/DataTestRun :id %) run-ids))))
        (testing "each test published one delete event"
          (is (= (sort [test-id other-id]) (sort @published))))))))

;;; ------------------------------------------------ Permissions ------------------------------------------------

(defn- permissions-of-lucky!
  "What lucky may do with a test of a measure on the people table when all users have `view-data` and
  `create-queries` on the database, and lucky is a data analyst iff `analyst?`."
  [view-data create-queries analyst?]
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      view-data
                                                                    :perms/create-queries create-queries}
        (mt/with-temp [:model/Measure     {measure-id :id :as _measure} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id :as measure-test} {:measure_id measure-id}]
          (letfn [(permissions []
                    (mt/with-current-user (mt/user->id :lucky)
                      {:read     (boolean (mi/can-read? (t2/hydrate measure-test :can_read)))
                       :read-pk  (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/MeasureTest :id test-id) :can_read)))
                       :run      (boolean (mi/can-query? (t2/hydrate measure-test :can_query)))
                       :create   (boolean (mi/can-create? :model/MeasureTest {:measure_id measure-id}))
                       :update   (boolean (mi/can-update? (t2/hydrate measure-test :can_write) {:name "renamed"}))
                       :write    (boolean (mi/can-write? (t2/hydrate measure-test :can_write)))
                       :write-pk (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/MeasureTest :id test-id) :can_write)))}))]
            (if analyst?
              (mt/with-data-analyst-role! (mt/user->id :lucky) (permissions))
              (permissions))))))))

(deftest measure-test-permissions-test
  (testing "no access to the measure's table: nothing"
    (is (= (data-testing.test-util/allowed) (permissions-of-lucky! :blocked :no false))))
  (testing "a user who may read the measure and write native queries: read, run and create"
    (is (= (data-testing.test-util/allowed :read :read-pk :run :create) (permissions-of-lucky! :unrestricted :query-builder-and-native false))))
  (testing "a reader of the measure without native queries: read only"
    (is (= (data-testing.test-util/allowed :read :read-pk) (permissions-of-lucky! :unrestricted :query-builder false))))
  (testing "a data analyst who may edit the measure and write native queries: everything"
    (is (= (data-testing.test-util/allowed :read :read-pk :run :create :update :write :write-pk) (permissions-of-lucky! :unrestricted :query-builder-and-native true))))
  (testing "a data analyst who may edit the measure, without native queries: everything but run and create"
    (is (= (data-testing.test-util/allowed :read :read-pk :update :write :write-pk) (permissions-of-lucky! :unrestricted :query-builder true)))))

(deftest moving-a-measure-test-to-a-missing-measure-is-refused-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder-and-native}
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest measure-test      {:measure_id measure-id}]
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-current-user (mt/user->id :lucky)
              (testing "control: an analyst may edit the test of a measure on a table they may see"
                (is (true? (boolean (mi/can-update? (t2/hydrate measure-test :can_write) {:name "renamed"})))))
              (testing "a measure that does not exist cannot be the test's new measure"
                (is (false? (boolean (mi/can-update? (t2/hydrate measure-test :can_write) {:measure_id Integer/MAX_VALUE}))))))))))))

(deftest moving-measure-test-needs-native-queries-on-new-measure-database-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder-and-native}
        (mt/with-temp [:model/Database {other-db :id}    {:engine :h2 :details {:db "mem:measure-test-other-db"}}
                       :model/Table    {other-table :id} {:db_id other-db :name "OTHER" :schema "PUBLIC" :active true}]
          ;; A new Database gets default permissions for All Users; set them.
          (mt/with-db-perms-for-group! (perms-group/all-users) other-db {:perms/view-data      :unrestricted
                                                                         :perms/create-queries :query-builder}
            (let [mp (lib-be/application-database-metadata-provider other-db)]
              (mt/with-temp [:model/Measure     {writable-id :id}  (data-testing.test-util/from-google-measure)
                             :model/Measure     {other-id :id}     {:table_id   other-table
                                                                    :definition (-> (lib/query mp (lib.metadata/table mp other-table))
                                                                                    (lib/aggregate (lib/count)))}
                             :model/MeasureTest test-on-writable   {:measure_id writable-id}
                             :model/MeasureTest test-on-other      {:measure_id other-id}]
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (mt/with-current-user (mt/user->id :lucky)
                    (testing "premise: the analyst may save tests of the first measure, and may read and edit the other measure but not save its tests, having no native queries on its database"
                      (is (true? (boolean (mi/can-create? :model/MeasureTest {:measure_id writable-id}))))
                      (is (true? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Measure :id other-id) :can_read)))))
                      (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/Measure :id other-id) :can_write)))))
                      (is (false? (boolean (data-testing.models/can-run-native-query? other-db))))
                      (is (false? (boolean (mi/can-create? :model/MeasureTest {:measure_id other-id})))))
                    (testing "control: the analyst may rename the test of the first measure"
                      (is (true? (boolean (mi/can-update? (t2/hydrate test-on-writable :can_write) {:name "renamed"})))))
                    (testing "an analyst without native queries on the other measure's database cannot move the test there"
                      (is (false? (boolean (mi/can-update? (t2/hydrate test-on-writable :can_write) {:measure_id other-id})))))
                    (testing "a test can move away from a measure whose database the analyst has no native queries on"
                      (is (true? (boolean (mi/can-update? (t2/hydrate test-on-other :can_write) {:measure_id writable-id})))))
                    (testing "an input change of a test on that measure needs native queries on its database"
                      (is (false? (boolean (mi/can-update? (t2/hydrate test-on-other :can_write) {:inputs data-testing.test-util/google-measure-inputs})))))))))))))))

(deftest storage-path-of-a-test-of-a-measure-whose-definition-cannot-be-exported-test
  (testing "a test is stored under its measure's table even when the measure's definition cannot be exported"
    (mt/with-temp [:model/Measure     {measure-eid :entity_id measure-id :id}
                   (assoc (data-testing.test-util/from-google-measure) :name "Empty")

                   :model/MeasureTest {test-eid :entity_id}
                   {:measure_id measure-id :name "A test"}]
      (data-testing.test-util/empty-definition! :model/Measure measure-id)
      (is (=? [[{:label "databases"} {:label string?} {:label "schemas"} {:label string?}
                {:label "tables"} {:label #"(?i)people"} {:label "measures"} {:label "Empty" :key measure-eid}
                {:label "A test" :key test-eid}]]
              (serialization/storage-paths :model/MeasureTest
                                           [{:measure_id measure-eid :name "A test" :entity_id test-eid}]
                                           nil))))))

(deftest a-test-is-stored-in-the-directory-of-its-measure-test
  (mt/with-temp [:model/Measure     {measure-eid :entity_id measure-id :id} (data-testing.test-util/from-google-measure)
                 :model/MeasureTest {test-eid :entity_id}                   {:measure_id measure-id :name "A test"}]
    (let [test-path    #(first (serialization/storage-paths
                                :model/MeasureTest
                                [{:measure_id measure-eid :name "A test" :entity_id test-eid}]
                                nil))
          measure-path #(first (serialization/storage-paths
                                :model/Measure
                                (serialization/export-batch :model/Measure
                                                            [(t2/select-one :model/Measure :id measure-id)])
                                nil))]
      (testing "the test's path is its measure's path, as a directory, then the test"
        (is (= (conj (measure-path) {:label "A test" :key test-eid}) (test-path))))
      (testing "the definition's table places the test, as it places the measure, when `table_id` names another table"
        ;; A raw write: the Measure model sets `table_id` from the definition.
        (t2/query-one {:update (t2/table-name :model/Measure) :set {:table_id (mt/id :orders)} :where [:= :id measure-id]})
        (is (=? [{:label "databases"} {:label string?} {:label "schemas"} {:label string?}
                 {:label "tables"} {:label #"(?i)people"} {:label "measures"} {:key measure-eid}
                 {:label "A test" :key test-eid}]
                (test-path)))
        (is (= (conj (measure-path) {:label "A test" :key test-eid}) (test-path)))))))

(deftest can-write-statements-do-not-grow-with-tests-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder-and-native}
        (mt/with-temp [:model/Measure {m1 :id} (data-testing.test-util/from-google-measure)
                       :model/Measure {m2 :id} (data-testing.test-util/from-google-measure)
                       :model/Measure {m3 :id} (data-testing.test-util/from-google-measure)
                       :model/Measure {m4 :id} (data-testing.test-util/from-google-measure)
                       :model/Measure {m5 :id} (data-testing.test-util/from-google-measure)
                       :model/Measure {m6 :id} (data-testing.test-util/from-google-measure)]
          (measure/delete-measures! [m2 m4 m6])
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-current-user (mt/user->id :lucky)
              (let [measure-ids [m1 m2 m3 m4 m5 m6]
                    tests       (mapv #(t2/instance :model/MeasureTest {:id %1 :measure_id %2}) (range 6) measure-ids)
                    hydrate     (fn [n]
                                  (t2/with-call-count [call-count]
                                    (let [hydrated (doall (t2/hydrate (vec (take n tests)) :can_write))]
                                      {:statements (call-count)
                                       :values     (mapv :can_write hydrated)})))
                    own         (fn [n]
                                  (t2/with-call-count [call-count]
                                    (doall (t2/hydrate (data-testing.db/measures-by-ids (vec (take n measure-ids)))
                                                       :can_write))
                                    (call-count)))
                    beyond-own  (fn [n]
                                  (own n)
                                  (- (:statements (hydrate n)) (own n)))]
                (testing "the statements of the hydration on distinct measures, beyond loading the measures and their own checks"
                  (beyond-own 1)
                  (is (= (beyond-own 2) (beyond-own 6))))
                (is (= [true false true false true false] (:values (hydrate 6))))
                (testing "each test gets the answer the per-test check gave"
                  (is (= (mapv #(boolean (some-> (data-testing.db/measure (:measure_id %)) (t2/hydrate :can_write) mi/can-write?)) tests)
                         (:values (hydrate 6)))))))))))))

(defn- do-with-measures-on
  "Call `f` with the ids of temporary measures, one on a temporary Table of each Database of `db-ids`."
  ([db-ids f]
   (do-with-measures-on db-ids [] f))
  ([db-ids measure-ids f]
   (if-let [db-id (first db-ids)]
     (mt/with-temp [:model/Table {table-id :id} {:db_id db-id :name "OTHER" :schema "PUBLIC" :active true}]
       (let [mp (lib-be/application-database-metadata-provider db-id)]
         (mt/with-temp [:model/Measure {measure-id :id} {:table_id   table-id
                                                         :definition (-> (lib/query mp (lib.metadata/table mp table-id))
                                                                         (lib/aggregate (lib/count)))}]
           (do-with-measures-on (rest db-ids) (conj measure-ids measure-id) f))))
     (f measure-ids))))

(deftest can-write-and-can-query-statements-do-not-grow-with-databases-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Database {d1 :id} {:engine :h2 :details {:db "mem:measure-db-1"}}
                     :model/Database {d2 :id} {:engine :h2 :details {:db "mem:measure-db-2"}}
                     :model/Database {d3 :id} {:engine :h2 :details {:db "mem:measure-db-3"}}
                     :model/Database {d4 :id} {:engine :h2 :details {:db "mem:measure-db-4"}}
                     :model/Database {d5 :id} {:engine :h2 :details {:db "mem:measure-db-5"}}
                     :model/Database {d6 :id} {:engine :h2 :details {:db "mem:measure-db-6"}}]
        (let [db-ids [d1 d2 d3 d4 d5 d6]]
          (doseq [db-id db-ids]
            (perms/set-database-permission! (perms-group/all-users) db-id :perms/view-data :unrestricted)
            (perms/set-database-permission! (perms-group/all-users) db-id :perms/create-queries :query-builder-and-native))
          (perms/set-database-permission! (perms-group/all-users) d6 :perms/create-queries :query-builder)
          (do-with-measures-on
           db-ids
           (fn [measures]
             (mt/with-data-analyst-role! (mt/user->id :lucky)
               (mt/with-current-user (mt/user->id :lucky)
                 (let [tests   (mapv #(t2/instance :model/MeasureTest {:id %1 :measure_id %2}) (range 6) measures)
                       hydrate (fn [k n]
                                 (t2/with-call-count [call-count]
                                   (let [hydrated (doall (t2/hydrate (vec (take n tests)) k))]
                                     {:statements (call-count)
                                      :values     (mapv k hydrated)})))]
                   (testing "the statements of the hydration on measures of distinct Databases, beyond loading the measures and their own checks"
                     (let [own        (fn [subject-ks n]
                                        (t2/with-call-count [call-count]
                                          (doall (apply t2/hydrate (data-testing.db/measures-by-ids (vec (take n measures))) subject-ks))
                                          (call-count)))
                           beyond-own (fn [k subject-ks n]
                                        (own subject-ks n)
                                        (- (:statements (hydrate k n)) (own subject-ks n)))]
                       (doseq [[k subject-ks] [[:can_write [:can_write]] [:can_query [:can_query]]]]
                         (beyond-own k subject-ks 1)
                         (is (= (beyond-own k subject-ks 2) (beyond-own k subject-ks 6))))))
                   (is (= [true true true true true true] (:values (hydrate :can_write 6))))
                   (is (= [true true true true true false] (:values (hydrate :can_query 6))))
                   (testing "each test gets the answer the per-test check gave"
                     (is (= (mapv #(boolean (some-> (data-testing.db/measure (:measure_id %)) (t2/hydrate :can_write) mi/can-write?)) tests)
                            (:values (hydrate :can_write 6)))))))))))))))

(deftest measure-tests-belong-to-the-worktree-they-are-created-in-test
  (mt/with-premium-features #{:transforms-testing :remote-sync}
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "measure-test-branch"}
                   :model/Measure            {main-measure :id} (data-testing.test-util/from-google-measure)]
      (let [entity-id (u/generate-nano-id)
            new-test  (fn [measure-id]
                        {:measure_id   measure-id
                         :entity_id    entity-id
                         :creator_id   (mt/user->id :crowberto)
                         :name         "Counts Google people"
                         :inputs       []
                         :expectations []})]
        (mt/with-temp [:model/MeasureTest {main-test :id} {:measure_id main-measure :entity_id entity-id}]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Measure {worktree-measure :id} (data-testing.test-util/from-google-measure)]
              (mt/with-current-user (mt/user->id :crowberto)
                (let [[{worktree-test :id}] (data-testing.models.measure-test/create-measure-tests!
                                             [(new-test worktree-measure)])]
                  (try
                    (testing "a test created in a worktree is stored in it, beside the main app's test with the same entity id"
                      (is (= #{[main-test mdb/default-worktree-id] [worktree-test worktree-id]}
                             (mdb/with-all-worktrees-scope
                               (t2/select-fn-set (juxt :id :worktree_id) :measure_test :entity_id entity-id)))))
                    (testing "the worktree reads its own test and not the main app's"
                      (is (= #{worktree-test} (t2/select-pks-set :model/MeasureTest :entity_id entity-id))))
                    (testing "the main app reads its own test and not the worktree's"
                      (is (= #{main-test} (mdb/with-default-worktree-scope
                                            (t2/select-pks-set :model/MeasureTest :entity_id entity-id)))))
                    (testing "in a worktree, a test may be created of the worktree's measures and not of the main app's"
                      (is (true? (mi/can-create? :model/MeasureTest {:measure_id worktree-measure})))
                      (is (false? (mi/can-create? :model/MeasureTest {:measure_id main-measure}))))
                    (testing "control: with every worktree in scope, the main app's measure is one a test may be created of"
                      (is (true? (mdb/with-all-worktrees-scope
                                   (mi/can-create? :model/MeasureTest {:measure_id main-measure})))))
                    (finally
                      (t2/delete! :model/MeasureTest :id worktree-test))))))))))))
