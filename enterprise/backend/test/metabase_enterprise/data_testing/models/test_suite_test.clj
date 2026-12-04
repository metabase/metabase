(ns metabase-enterprise.data-testing.models.test-suite-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.models.segment-test :as data-testing.models.segment-test]
   [metabase-enterprise.data-testing.models.test-suite :as test-suite]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime ZoneOffset)))

(set! *warn-on-reflection* true)

(defn- minutes-ago ^OffsetDateTime [^long n]
  (.minusMinutes (OffsetDateTime/now ZoneOffset/UTC) n))

(defn- recent?
  [timestamp]
  (.isAfter ^OffsetDateTime timestamp (minutes-ago 1)))

(defn- members
  "The members of the suite `suite-id`, as a set of `[test-type test-entity-id]`."
  [suite-id]
  (set (data-testing.test-util/member-refs suite-id)))

(deftest deleting-a-test-removes-it-from-every-suite-test
  (mt/with-temp [:model/Card          {card-id :id}        {}
                 :model/CardTest      {card-test-id :id
                                       card-eid :entity_id} {:card_id card-id}
                 :model/CardTest      {kept-eid :entity_id} {:card_id card-id}
                 :model/Transform     {transform-id :id}   {}
                 :model/TransformTest {transform-test-id :id
                                       transform-eid :entity_id} {:transform_id transform-id}
                 :model/Segment       {segment-id :id}     (data-testing.test-util/from-google-segment)
                 :model/SegmentTest   {segment-test-id :id
                                       segment-eid :entity_id} {:segment_id segment-id}
                 :model/SegmentTest   {cascaded-eid :entity_id} {:segment_id segment-id}
                 :model/Measure       {measure-id :id}     (data-testing.test-util/from-google-measure)
                 :model/MeasureTest   {measure-test-id :id
                                       measure-eid :entity_id} {:measure_id measure-id}
                 :model/MeasureTest   {measure-cascaded-eid :entity_id} {:measure_id measure-id}
                 :model/TestSuite     {suite-1 :id}        {}
                 :model/TestSuite     {suite-2 :id}        {}]
    (t2/insert! :model/TestSuiteMember
                [{:suite_id suite-1 :test_type :card :test_entity_id card-eid :position 0}
                 {:suite_id suite-1 :test_type :card :test_entity_id kept-eid :position 1}
                 {:suite_id suite-1 :test_type :transform :test_entity_id transform-eid :position 2}
                 {:suite_id suite-2 :test_type :card :test_entity_id card-eid :position 0}
                 {:suite_id suite-2 :test_type :segment :test_entity_id segment-eid :position 1}
                 {:suite_id suite-2 :test_type :segment :test_entity_id cascaded-eid :position 2}
                 {:suite_id suite-2 :test_type :measure :test_entity_id measure-eid :position 3}
                 {:suite_id suite-2 :test_type :measure :test_entity_id measure-cascaded-eid :position 4}])
    (testing "deleting a card test removes it from both suites, and nothing else"
      (data-testing.models.card-test/delete-card-tests! [card-test-id])
      (is (= #{[:card kept-eid] [:transform transform-eid]} (members suite-1)))
      (is (= #{[:segment segment-eid] [:segment cascaded-eid] [:measure measure-eid] [:measure measure-cascaded-eid]}
             (members suite-2))))
    (testing "deleting a transform test removes it"
      (data-testing.models/delete-transform-tests! [transform-test-id])
      (is (= #{[:card kept-eid]} (members suite-1))))
    (testing "deleting a segment test removes it"
      (data-testing.models.segment-test/delete-segment-tests! [segment-test-id])
      (is (= #{[:segment cascaded-eid] [:measure measure-eid] [:measure measure-cascaded-eid]} (members suite-2))))
    (testing "deleting a segment removes the members of its tests"
      (segment/delete-segments! [segment-id])
      (is (= #{[:measure measure-eid] [:measure measure-cascaded-eid]} (members suite-2))))
    (testing "deleting a measure test removes it"
      (data-testing.models.measure-test/delete-measure-tests! [measure-test-id])
      (is (= #{[:measure measure-cascaded-eid]} (members suite-2))))
    (testing "deleting a measure removes the members of its tests"
      (measure/delete-measures! [measure-id])
      (is (= #{} (members suite-2))))))

(deftest deleting-a-table-removes-the-members-of-its-measure-and-segment-tests-test
  (mt/with-temp [:model/Table       {deleted-table :id}          {:db_id (mt/id) :name "DELETED" :active true}
                 :model/Table       {kept-table :id}             {:db_id (mt/id) :name "KEPT" :active true}
                 :model/Measure     {deleted-measure :id}        (data-testing.test-util/measure-on deleted-table "On the deleted table")
                 :model/Measure     {control-measure :id}        (data-testing.test-util/measure-on kept-table "Deleted itself")
                 :model/Measure     {kept-measure :id}           (data-testing.test-util/measure-on kept-table "Kept")
                 :model/Segment     {deleted-segment :id}        (data-testing.test-util/segment-on deleted-table "On the deleted table")
                 :model/Segment     {kept-segment :id}           (data-testing.test-util/segment-on kept-table "Kept")
                 :model/MeasureTest {deleted-eid :entity_id}     {:measure_id deleted-measure}
                 :model/MeasureTest {control-eid :entity_id}     {:measure_id control-measure}
                 :model/MeasureTest {kept-eid :entity_id}        {:measure_id kept-measure}
                 :model/SegmentTest {deleted-seg-eid :entity_id} {:segment_id deleted-segment}
                 :model/SegmentTest {kept-seg-eid :entity_id}    {:segment_id kept-segment}
                 :model/TestSuite   {suite-id :id}               {}]
    (data-testing.test-util/add-members! suite-id [[:measure deleted-eid] [:measure control-eid] [:measure kept-eid]
                                                   [:segment deleted-seg-eid] [:segment kept-seg-eid]])
    (testing "control: deleting a measure removes the members of its tests"
      (measure/delete-measures! [control-measure])
      (is (= #{[:measure deleted-eid] [:measure kept-eid] [:segment deleted-seg-eid] [:segment kept-seg-eid]}
             (members suite-id))))
    (testing "deleting a table removes the members of the tests of its measures and segments, and nothing else"
      (table/delete-tables! [deleted-table])
      (testing "premise: the tests of the table's measure and segment are gone"
        (is (not (t2/exists? :model/MeasureTest :entity_id deleted-eid)))
        (is (not (t2/exists? :model/SegmentTest :entity_id deleted-seg-eid))))
      (is (= #{[:measure kept-eid] [:segment kept-seg-eid]} (members suite-id))))))

(deftest deleting-a-database-removes-the-members-of-its-measure-and-segment-tests-test
  (mt/with-temp [:model/Database    {db-id :id}                  {:engine :h2 :details {:db "mem:suite-member-delete-db"}}
                 :model/Table       {table-id :id}               {:db_id db-id :name "DELETED" :schema "PUBLIC" :active true}
                 :model/Table       {kept-table :id}             {:db_id (mt/id) :name "KEPT" :active true}
                 :model/Measure     {deleted-measure :id}        {:name       "On the deleted database"
                                                                  :table_id   table-id
                                                                  :definition (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                                                (lib/aggregate (lib/query mp (lib.metadata/table mp table-id))
                                                                                               (lib/count)))}
                 :model/Segment     {deleted-segment :id}        {:name       "On the deleted database"
                                                                  :table_id   table-id
                                                                  :definition (let [mp (lib-be/application-database-metadata-provider db-id)]
                                                                                (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                                                                                            (lib/= 1 1)))}
                 :model/Measure     {kept-measure :id}           (data-testing.test-util/measure-on kept-table "Kept")
                 :model/MeasureTest {deleted-eid :entity_id}     {:measure_id deleted-measure}
                 :model/MeasureTest {kept-eid :entity_id}        {:measure_id kept-measure}
                 :model/SegmentTest {deleted-seg-eid :entity_id} {:segment_id deleted-segment}
                 :model/TestSuite   {suite-id :id}               {}]
    (data-testing.test-util/add-members! suite-id [[:measure deleted-eid] [:measure kept-eid] [:segment deleted-seg-eid]])
    (testing "deleting a database removes the members of the tests of its measures and segments, and nothing else"
      (database/delete-databases! [db-id])
      (testing "premise: the tests of the database's measure and segment are gone"
        (is (not (t2/exists? :model/MeasureTest :entity_id deleted-eid)))
        (is (not (t2/exists? :model/SegmentTest :entity_id deleted-seg-eid))))
      (is (= #{[:measure kept-eid]} (members suite-id))))))

(deftest test-suite-audit-events-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-temp [:model/Card     {card-id :id}              {}
                     :model/CardTest {card-test-eid :entity_id} {:card_id card-id}]
        (mt/with-model-cleanup [:model/TestSuite]
          (let [{suite-id :id} (first (test-suite/create-test-suites! [{:creator_id  (mt/user->id :crowberto)
                                                                        :name        "Nightly"
                                                                        :description "abc"}]))]
            (testing "create names the acting user"
              (is (= {:model_id suite-id
                      :user_id  (mt/user->id :rasta)
                      :details  {:name "Nightly" :description "abc"}
                      :topic    :test-suite-create
                      :model    "TestSuite"}
                     (mt/latest-audit-log-entry :test-suite-create suite-id))))
            (testing "update names the acting user, and the changed columns"
              (test-suite/update-test-suites! [{:id suite-id :name "Renamed"}])
              (is (= {:model_id suite-id
                      :user_id  (mt/user->id :rasta)
                      :details  {:name "Renamed" :description "abc" :previous {:name "Nightly"} :new {:name "Renamed"}}
                      :topic    :test-suite-update
                      :model    "TestSuite"}
                     (mt/latest-audit-log-entry :test-suite-update suite-id))))
            (testing "a change of the members alone is audited as one update of the suite"
              (let [updates #(mt/all-entries-for :test-suite-update :model/TestSuite suite-id)
                    before  (count (updates))]
                (test-suite/update-test-suite! suite-id {:members [{:test_type :card :test_entity_id card-test-eid}]})
                (is (= (inc before) (count (updates))))
                (is (= {:model_id suite-id
                        :user_id  (mt/user->id :rasta)
                        :details  {:name "Renamed" :description "abc"}
                        :topic    :test-suite-update
                        :model    "TestSuite"}
                       (first (updates))))))
            (testing "delete names the acting user"
              (test-suite/delete-test-suites! [suite-id])
              (is (= {:model_id suite-id
                      :user_id  (mt/user->id :rasta)
                      :details  {:name "Renamed" :description "abc"}
                      :topic    :test-suite-delete
                      :model    "TestSuite"}
                     (mt/latest-audit-log-entry :test-suite-delete suite-id))))))))))

(deftest test-suite-writes-record-one-audit-row-each-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-temp [:model/Card     {card-id :id}     {}
                     :model/CardTest {eid-1 :entity_id} {:card_id card-id}
                     :model/CardTest {eid-2 :entity_id} {:card_id card-id}]
        (let [suite-id (:id (first (test-suite/create-test-suites! [{:name       "Nightly"
                                                                     :creator_id (mt/user->id :rasta)
                                                                     :members    [{:test_type :card :test_entity_id eid-1}
                                                                                  {:test_type :card :test_entity_id eid-2}]}])))
              topics   #(t2/select-fn-vec :topic :model/AuditLog :model "TestSuite" :model_id suite-id
                                          {:order-by [[:id :asc]]})]
          (try
            (testing "a create with members records one create"
              (is (= [:test-suite-create] (topics))))
            (testing "a replacement of the members records one update"
              (test-suite/update-test-suite! suite-id {:members [{:test_type :card :test_entity_id eid-2}]})
              (is (= [:test-suite-create :test-suite-update] (topics))))
            (testing "a change of the name and the members records one update"
              (test-suite/update-test-suite! suite-id {:name "Renamed" :members [{:test_type :card :test_entity_id eid-1}]})
              (is (= [:test-suite-create :test-suite-update :test-suite-update] (topics))))
            (finally
              (t2/delete! :model/TestSuite :id suite-id))))))))

(deftest suite-run-lifecycle-test
  (mt/with-temp [:model/TestSuite {suite-id :id} {}]
    (let [initiated-by             (mt/user->id :crowberto)
          {run-id :id :as started} (data-testing.run-tracking/start-suite-run! suite-id initiated-by)
          members                  [{:test_type :card :test_entity_id "abc" :position 0 :status :missing}]]
      (testing "a new run is started, with no members yet"
        (is (=? {:suite_id suite-id :initiated_by initiated-by :status :started :end_time nil :members nil}
                started)))
      (testing "the owning process heartbeats its run"
        (t2/update! :model/TestSuiteRun :id run-id {:last_heartbeat (minutes-ago 10)})
        (data-testing.run-tracking/heartbeat-and-reconcile-runs!)
        (is (recent? (t2/select-one-fn :last_heartbeat :model/TestSuiteRun :id run-id))))
      (testing "finishing sets the status, the end time, and the member outcomes"
        (is (= 1 (data-testing.run-tracking/finish-suite-run! run-id :failed members)))
        (is (=? {:status :failed :end_time some? :members members}
                (t2/select-one :model/TestSuiteRun :id run-id)))))))

(deftest reap-orphaned-suite-runs-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/TestSuite    {suite-id :id} {}
                   :model/TestSuiteRun {stale-id :id} {:suite_id       suite-id
                                                       :initiated_by   (mt/user->id :rasta)
                                                       :last_heartbeat (minutes-ago 10)}
                   :model/TestSuiteRun {fresh-id :id} {:suite_id suite-id :last_heartbeat (minutes-ago 1)}]
      (testing "only a stale started run is timed out"
        (is (= [stale-id] (mapv :id (data-testing.run-tracking/reap-orphaned-suite-runs! 5))))
        (is (= :timeout (t2/select-one-fn :status :model/TestSuiteRun :id stale-id)))
        (is (= :started (t2/select-one-fn :status :model/TestSuiteRun :id fresh-id))))
      (testing "the timeout is audited, naming the user who started the run"
        (is (= {:model_id stale-id
                :user_id  (mt/user->id :rasta)
                :details  {:suite_id suite-id :status "timeout"}
                :topic    :test-suite-run-timeout
                :model    "TestSuiteRun"}
               (mt/latest-audit-log-entry :test-suite-run-timeout stale-id))))
      (testing "a late completion cannot overwrite the timeout"
        (is (zero? (data-testing.run-tracking/finish-suite-run! stale-id :passed [])))
        (is (= :timeout (t2/select-one-fn :status :model/TestSuiteRun :id stale-id)))))))

(deftest suite-run-start-is-audited-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/TestSuite {suite-id :id} {}]
      (let [{run-id :id} (data-testing.run-tracking/start-suite-run! suite-id (mt/user->id :rasta))]
        (try
          (is (= {:model_id run-id
                  :user_id  (mt/user->id :rasta)
                  :details  {:suite_id suite-id :status "started"}
                  :topic    :test-suite-run-start
                  :model    "TestSuiteRun"}
                 (mt/latest-audit-log-entry :test-suite-run-start run-id)))
          (finally
            (data-testing.run-tracking/finish-suite-run! run-id :error nil)))))))

(deftest deleting-a-suite-keeps-its-runs-test
  (mt/with-temp [:model/TestSuite    {suite-id :id} {}
                 :model/TestSuiteRun {run-id :id}   {:suite_id suite-id :status :passed}]
    (t2/delete! :model/TestSuite :id suite-id)
    (is (=? {:suite_id nil :status :passed} (t2/select-one :model/TestSuiteRun :id run-id)))))

(deftest a-throw-for-test-runs-does-not-stop-the-suite-run-heartbeat-test
  (mt/with-temp [:model/TestSuite     {suite-id :id}  {}
                 :model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}   {:transform_id transform-id}]
    ;; The test-run heartbeat runs only while this process owns a test run, so one is started.
    (let [{run-id :id}      (data-testing.run-tracking/start-suite-run! suite-id nil)
          {test-run-id :id} (data-testing.run-tracking/start-run! :transform test-id)]
      (try
        (doseq [[thrown-name throwable] [["an Exception" (ex-info "boom" {})]
                                         ["an Error (AssertionError)" (AssertionError. "boom")]]]
          (testing (str thrown-name " in the test-run heartbeat still lets the suite runs heartbeat")
            (t2/update! :model/TestSuiteRun :id run-id {:last_heartbeat (minutes-ago 10)})
            (mt/with-dynamic-fn-redefs [data-testing.run-tracking/heartbeat-runs! (fn [_] (throw throwable))]
              (data-testing.run-tracking/heartbeat-and-reconcile-runs!))
            (is (recent? (t2/select-one-fn :last_heartbeat :model/TestSuiteRun :id run-id)))))
        (testing "an InterruptedException is rethrown, so the heartbeat thread can be stopped"
          (mt/with-dynamic-fn-redefs [data-testing.run-tracking/heartbeat-runs! (fn [_] (throw (InterruptedException.)))]
            (is (thrown? InterruptedException (data-testing.run-tracking/heartbeat-and-reconcile-runs!)))))
        (finally
          (data-testing.run-tracking/finish-suite-run! run-id :error nil)
          (data-testing.run-tracking/finish-run! test-run-id :error))))))

(deftest a-throw-reaping-test-runs-does-not-stop-reaping-suite-runs-test
  (doseq [[thrown-name throwable] [["an Exception" (ex-info "boom" {})]
                                   ["an Error (AssertionError)" (AssertionError. "boom")]]]
    (testing (str thrown-name " while reaping test runs still lets the stale suite runs be timed out")
      (mt/with-temp [:model/TestSuite    {suite-id :id} {}
                     :model/TestSuiteRun {run-id :id}   {:suite_id suite-id :last_heartbeat (minutes-ago 10)}]
        (mt/with-dynamic-fn-redefs [data-testing.run-tracking/reap-orphaned-runs! (fn [_] (throw throwable))]
          (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-test-and-suite-runs! 5)))))
        (is (= :timeout (t2/select-one-fn :status :model/TestSuiteRun :id run-id))))))
  (testing "an InterruptedException is rethrown"
    (mt/with-dynamic-fn-redefs [data-testing.run-tracking/reap-orphaned-runs! (fn [_] (throw (InterruptedException.)))]
      (is (thrown? InterruptedException (doall (data-testing.run-tracking/reap-orphaned-test-and-suite-runs! 5)))))))

(defn- member-rows
  "`n` suite members, as the `:members` of a suite takes them, naming tests that do not exist."
  [n]
  (vec (repeatedly n (fn [] {:test_type :card :test_entity_id (u/generate-nano-id)}))))

(deftest suite-update-with-members-statement-count-does-not-grow-with-members-test
  (mt/with-temp [:model/TestSuite {small :id} {}
                 :model/TestSuite {large :id} {}]
    (test-suite/update-test-suite! small {:members (member-rows 2)})
    (test-suite/update-test-suite! large {:members (member-rows 6)})
    (testing "replacing the members of a suite that has members"
      (is (= (events.tu/statement-count! #(test-suite/update-test-suite! small {:name "A" :members (member-rows 2)}))
             (events.tu/statement-count! #(test-suite/update-test-suite! large {:name "B" :members (member-rows 6)})))))))

(deftest deleting-tests-that-are-members-statement-count-does-not-grow-with-tests-test
  (mt/with-temp [:model/Card      {card-id :id} {}
                 :model/TestSuite {suite-id :id} {}]
    (let [make-tests! (fn [n]
                        (data-testing.models.card-test/create-card-tests!
                         (vec (repeatedly n (fn [] {:card_id      card-id
                                                    :creator_id   (mt/user->id :rasta)
                                                    :name         (str (random-uuid))
                                                    :inputs       []
                                                    :expectations []})))))
          warm-up     (make-tests! 1)
          small       (make-tests! 2)
          large       (make-tests! 6)
          delete!     (fn [tests]
                        (events.tu/statement-count! #(data-testing.models/delete-saved-tests! :card :model/CardTest (mapv :id tests))))]
      (test-suite/update-test-suite! suite-id {:members (mapv (fn [{:keys [entity_id]}] {:test_type :card :test_entity_id entity_id})
                                                              (concat warm-up small large))})
      (delete! warm-up)
      (is (= (delete! small) (delete! large))))))

(deftest suite-writes-publish-one-suite-event-test
  (mt/with-temp [:model/TestSuite {suite-id :id} {}]
    (let [published (atom [])]
      (with-redefs [events/publish-event! (fn [topic _event] (swap! published conj topic))]
        (testing "a change of the members alone is one update of the suite"
          (test-suite/update-test-suite! suite-id {:members (member-rows 2)})
          (is (= [:event/test-suite-update] @published)))
        (testing "a change of the columns and the members is one update of the suite"
          (test-suite/update-test-suite! suite-id {:name "Renamed" :members (member-rows 1)})
          (is (= [:event/test-suite-update :event/test-suite-update] @published)))
        (testing "an import that wrote the members on their own touches the suite"
          (test-suite/update-test-suite! suite-id {} {:writer :import})
          (is (= [:event/test-suite-update :event/test-suite-update :event/test-suite-update] @published)))
        (testing "a change of nothing publishes nothing"
          (test-suite/update-test-suite! suite-id {})
          (is (= 3 (count @published))))))))

(deftest create-test-suites-with-different-key-sets-test
  (mt/with-model-cleanup [:model/TestSuite]
    (let [creator-id         (mt/user->id :crowberto)
          [plain described]  (test-suite/create-test-suites! [{:name "Plain" :creator_id creator-id}
                                                              {:name "Described" :creator_id creator-id :description "About"}])]
      (is (nil? (t2/select-one-fn :description :model/TestSuite :id (:id plain))))
      (is (= "About" (t2/select-one-fn :description :model/TestSuite :id (:id described)))))))

(deftest suite-write-statement-counts-do-not-grow-with-suites-test
  (mt/with-model-cleanup [:model/TestSuite]
    (let [creator-id (mt/user->id :crowberto)
          rows       (fn [n]
                       (mapv (fn [i] {:name (str (random-uuid)) :creator_id creator-id :members (member-rows (inc (mod i 3)))}) (range n)))
          counted    (fn [n]
                       (let [create (events.tu/statement-count! #(test-suite/create-test-suites! (rows n)))
                             suites (test-suite/create-test-suites! (rows n))
                             update (events.tu/statement-count!
                                     #(test-suite/update-test-suites! (mapv (fn [row-id] (assoc {:description "d"} :id row-id)) (mapv :id suites))))
                             delete (events.tu/statement-count! #(test-suite/delete-test-suites! (mapv :id suites)))]
                         [create update delete]))]
      (counted 1)
      (let [[create-2 update-2 delete-2] (counted 2)
            [create-6 update-6 delete-6] (counted 6)]
        (is (= [create-2 delete-2] [create-6 delete-6]))
        (is (= update-2 update-6))))))

(defn- do-with-suite-fixture!
  "Call `f` with two card tests, one on a card all users read and one on a card they do not, as a map with `:runnable`
  and `:hidden` entity ids, all users having native queries on the test Database, and lucky a data analyst."
  [f]
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                      :perms/create-queries :query-builder-and-native}
          (mt/with-temp [:model/Collection {readable :id}     {}
                         :model/Collection {unreadable :id}   {}
                         :model/Card       {card-id :id}      {:collection_id readable
                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                         :model/Card       {hidden-card :id}  {:collection_id unreadable
                                                               :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                         :model/CardTest   {runnable :entity_id} {:card_id card-id}
                         :model/CardTest   {hidden :entity_id}   {:card_id hidden-card}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) readable)
            (f {:runnable runnable :hidden hidden :card-id card-id})))))))

(deftest can-query-needs-every-member-runnable-test
  (do-with-suite-fixture!
   (fn [{:keys [runnable hidden]}]
     (mt/with-temp [:model/TestSuite {all-runnable :id} {}
                    :model/TestSuite {one-hidden :id}   {}
                    :model/TestSuite {empty-suite :id}  {}
                    :model/TestSuite {missing :id}      {}]
       (data-testing.test-util/add-members! all-runnable [[:card runnable]])
       (data-testing.test-util/add-members! one-hidden [[:card runnable] [:card hidden]])
       (data-testing.test-util/add-members! missing [[:card runnable] [:card "missingtestentityid00"]])
       (let [suites    (t2/select :model/TestSuite :id [:in [all-runnable one-hidden empty-suite missing]] {:order-by [[:id :asc]]})
             can-query (fn [] (mapv mi/can-query? (t2/hydrate suites :can_query)))]
         (testing "data analyst: every member runnable, one member on unreadable card, no member, missing member"
           (mt/with-data-analyst-role! (mt/user->id :lucky)
             (mt/with-current-user (mt/user->id :lucky)
               (is (= [true false true false] (can-query))))))
         (testing "user who cannot read suites"
           (mt/with-current-user (mt/user->id :lucky)
             (is (= [false false false false] (can-query)))))
         (testing "superuser"
           (mt/with-current-user (mt/user->id :crowberto)
             (is (= [true true true false] (can-query))))))))))

(deftest can-query-statements-do-not-grow-with-suites-or-members-test
  (do-with-suite-fixture!
   (fn [{:keys [card-id]}]
     (mt/with-temp [:model/CardTest  {e1 :entity_id} {:card_id card-id}
                    :model/CardTest  {e2 :entity_id} {:card_id card-id}
                    :model/CardTest  {e3 :entity_id} {:card_id card-id}
                    :model/CardTest  {e4 :entity_id} {:card_id card-id}
                    :model/CardTest  {e5 :entity_id} {:card_id card-id}
                    :model/CardTest  {e6 :entity_id} {:card_id card-id}
                    :model/TestSuite {s1 :id} {}
                    :model/TestSuite {s2 :id} {}
                    :model/TestSuite {s3 :id} {}
                    :model/TestSuite {s4 :id} {}
                    :model/TestSuite {s5 :id} {}
                    :model/TestSuite {s6 :id} {}
                    :model/TestSuite {big :id} {}]
       (doseq [[suite-id eid] (map vector [s1 s2 s3 s4 s5 s6] [e1 e2 e3 e4 e5 e6])]
         (data-testing.test-util/add-members! suite-id [[:card eid]]))
       (mt/with-data-analyst-role! (mt/user->id :lucky)
         (mt/with-current-user (mt/user->id :lucky)
           (let [suites  (t2/select :model/TestSuite :id [:in [s1 s2 s3 s4 s5 s6]] {:order-by [[:id :asc]]})
                 counted (fn [rows]
                           (t2/with-call-count [call-count]
                             {:values     (mapv mi/can-query? (t2/hydrate rows :can_query))
                              :statements (call-count)}))]
             (testing "suites"
               (counted (take 1 suites))
               (is (= (:statements (counted (take 2 suites))) (:statements (counted suites))))
               (is (= (repeat 6 true) (:values (counted suites)))))
             (testing "members of one suite"
               (let [suite (t2/select-one :model/TestSuite :id big)
                     with  (fn [n]
                             (t2/delete! :model/TestSuiteMember :suite_id big)
                             (data-testing.test-util/add-members! big (mapv #(vector :card %) (take n [e1 e2 e3 e4 e5 e6])))
                             (counted [suite]))]
                 (with 1)
                 (is (= (:statements (with 2)) (:statements (with 6))))
                 (is (= [true] (:values (with 6)))))))))))))

(deftest import-of-changed-suite-restores-its-members-test
  (mt/with-temp [:model/Card     {card-id :id}         {}
                 :model/CardTest {test-a :entity_id}   {:card_id card-id}
                 :model/CardTest {test-b :entity_id}   {:card_id card-id}]
    (mt/with-model-cleanup [:model/TestSuite]
      (let [{suite-id :id} (first (test-suite/create-test-suites!
                                   [{:creator_id (mt/user->id :crowberto)
                                     :name       "Imported suite"
                                     :members    [{:test_type :card :test_entity_id test-a}
                                                  {:test_type :card :test_entity_id test-b}]}]))
            entity         (first (serialization/export-batch :model/TestSuite
                                                              [(t2/select-one :model/TestSuite :id suite-id)]))]
        (test-suite/update-test-suite! suite-id {:name    "Changed suite"
                                                 :members [{:test_type :card :test_entity_id test-a}]})
        (serialization/load :model/TestSuite [entity])
        (testing "the import restores the name of the suite"
          (is (= "Imported suite" (t2/select-one-fn :name :model/TestSuite :id suite-id))))
        (testing "the import restores the members of the suite whose name it changed"
          (is (= #{[:card test-a] [:card test-b]} (members suite-id))))))))
