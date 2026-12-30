(ns metabase-enterprise.data-testing.segment-api-test
  "`/api/ee/segment-test`."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.data-testing.models.segment-test :as data-testing.models.segment-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.audit-app.core :as audit]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- body
  [segment-id]
  {:segment_id   segment-id
   :name         "My test"
   :inputs       data-testing.test-util/google-segment-inputs
   :expectations data-testing.test-util/google-segment-expectations})

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    {:segment_id segment-id}]
        (let [path (str "ee/segment-test/" test-id)]
          (doseq [request [[:get 402 "ee/segment-test"]
                           [:post 402 "ee/segment-test" (body segment-id)]
                           [:get 402 path]
                           [:put 402 path {:name "t"}]
                           [:delete 402 path]
                           [:post 402 (str path "/run")]]]
            (mt/assert-has-premium-feature-error
             "Transforms Testing"
             (apply mt/user-http-request :crowberto request))))))))

(deftest crud-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/Segment {other-id :id}   (data-testing.test-util/from-google-segment)]
        (let [segment-table (into {} (t2/select-one [:model/Table :id :db_id :schema]
                                                    :id (t2/select-one-fn :table_id :model/Segment :id segment-id)))
              created (mt/user-http-request :crowberto :post 200 "ee/segment-test"
                                            (assoc (body segment-id) :description "abc"))
              path    (str "ee/segment-test/" (:id created))]
          (try
            (testing "POST creates the test as the current user"
              (is (=? {:id           pos-int?
                       :entity_id    string?
                       :segment_id   segment-id
                       :creator_id   (mt/user->id :crowberto)
                       :name         "My test"
                       :description  "abc"
                       :inputs       [{:format "rows" :rows [{:id 1 :source "Google"} {:id 2 :source "Twitter"}]}]
                       :expectations data-testing.test-util/google-segment-expectations}
                      created)))
            (testing "POST of another test of the segment with the name is refused with a 400 naming the test"
              (is (= {:message    (format "This segment already has a test named \"My test\", with id %d." (:id created))
                      :error-code "segment-test.duplicate-name"}
                     (mt/user-http-request :crowberto :post 400 "ee/segment-test" (body segment-id)))))
            (testing "GET returns the test with its segment's Table, newest run and whether the user may run it"
              (is (= (assoc created :table segment-table :last_run nil :database_refusal nil :can_run true)
                     (mt/user-http-request :crowberto :get 200 path))))
            (testing "GET / filters by segment, and gives each test the Table of its segment"
              (is (= [[(:id created) segment-table]]
                     (map (juxt :id :table)
                          (mt/user-http-request :crowberto :get 200 "ee/segment-test" :segment-id segment-id))))
              (is (= [] (mt/user-http-request :crowberto :get 200 "ee/segment-test" :segment-id other-id)))
              (is (some #{(:id created)} (map :id (mt/user-http-request :crowberto :get 200 "ee/segment-test")))))
            (testing "PUT changes only the given keys"
              (is (=? {:name "Renamed" :description "abc" :segment_id other-id}
                      (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :segment_id other-id}))))
            (testing "DELETE removes the test"
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/SegmentTest :id (:id created))))
              (mt/user-http-request :crowberto :get 404 path))
            (finally
              (t2/delete! :model/SegmentTest :id (:id created)))))))))

(deftest put-of-a-name-another-test-of-the-segment-has-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Segment     {segment-id :id}         (data-testing.test-util/segment-on (mt/id :people) "A segment")
                   :model/SegmentTest {a :id}                  {:segment_id segment-id :name "A"}
                   :model/SegmentTest {b :id b-eid :entity_id} {:segment_id segment-id :name "B"}]
      (let [refused {:message    (format "This segment already has a test named \"A\", with id %d." a)
                     :error-code "segment-test.duplicate-name"}]
        (testing "a rename onto the name of another test of the segment is refused, by id and by entity id"
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/segment-test/" b) {:name "A"})))
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/segment-test/" b-eid) {:name "A"}))))
        (testing "and the refused requests renamed nothing"
          (is (= "B" (t2/select-one-fn :name :model/SegmentTest :id b))))
        (testing "control: a rename onto a free name is saved"
          (is (=? {:id b :name "C"} (mt/user-http-request :crowberto :put 200 (str "ee/segment-test/" b) {:name "C"})))
          (is (= "C" (t2/select-one-fn :name :model/SegmentTest :id b))))))))

(defn- segment-tests-state
  "The id, name and segment of every SegmentTest, to compare before and after a refused request."
  []
  (t2/select-fn-set (juxt :id :name :segment_id) :model/SegmentTest))

(deftest a-test-of-a-missing-segment-is-refused-as-forbidden-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/Segment     {other-id :id}   (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    (body segment-id)]
        (let [missing-id (inc (t2/select-one-fn :max-id [:model/Segment [[:max :id] :max-id]]))
              before     (segment-tests-state)]
          (testing "even for an admin, the permission check refuses a segment that does not exist"
            (mt/user-http-request :crowberto :post 403 "ee/segment-test" (body missing-id))
            (mt/user-http-request :crowberto :put 403 (str "ee/segment-test/" test-id) {:segment_id missing-id}))
          (testing "the refused requests created and changed no test"
            (is (= before (segment-tests-state))))
          (testing "control: moving the test to another existing segment succeeds"
            (is (=? {:segment_id other-id}
                    (mt/user-http-request :crowberto :put 200 (str "ee/segment-test/" test-id) {:segment_id other-id})))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    (body segment-id)]
        (testing "POST refuses a test missing an input, under the segment-test error prefix"
          (let [response (mt/user-http-request :crowberto :post 400 "ee/segment-test" (assoc (body segment-id) :inputs []))]
            (is (= "segment-test.missing-inputs" (:error-code response)))
            (is (= ["public.people"] (:tables response)))))
        (testing "POST refuses an input that lacks a column the segment's query reads, naming the table and the column"
          (is (=? {:error-code "segment-test.missing-input-columns"
                   :columns    {:public.people ["source"]}}
                  (mt/user-http-request :crowberto :post 400 "ee/segment-test"
                                        (assoc (body segment-id)
                                               :inputs [(-> (first data-testing.test-util/google-segment-inputs)
                                                            (assoc :columns [{:name "id" :cast_type "INTEGER"}])
                                                            (assoc :rows [{"id" 1} {"id" 2}]))])))))
        (testing "POST refuses a test with no data-testing.test-util/google-segment-expectations"
          (is (= "segment-test.no-expectations"
                 (:error-code (mt/user-http-request :crowberto :post 400 "ee/segment-test"
                                                    (assoc (body segment-id) :expectations []))))))
        (testing "PUT refuses a change that makes the test unrunnable, and keeps the test"
          (is (= "segment-test.missing-inputs"
                 (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/segment-test/" test-id) {:inputs []}))))
          (is (= 1 (count (:inputs (t2/select-one :model/SegmentTest :id test-id))))))))))

(deftest segment-test-of-segment-with-no-definition-is-forbidden-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                   :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                        :inputs       data-testing.test-util/google-segment-inputs
                                                        :expectations data-testing.test-util/google-segment-expectations}]
      (data-testing.test-util/empty-definition! :model/Segment segment-id)
      (let [tests  #(t2/select :model/SegmentTest :segment_id segment-id)
            runs   #(t2/count :model/DataTestRun :test_type "segment" :test_id test-id)
            before (tests)]
        (testing "an admin may not create a test of it, run one, or edit its inputs: its definition names no database"
          (mt/user-http-request :crowberto :post 403 "ee/segment-test" (body segment-id))
          (let [runs-before (runs)]
            (mt/user-http-request :crowberto :post 403 (str "ee/segment-test/" test-id "/run"))
            (is (= runs-before (runs))))
          (mt/user-http-request :crowberto :put 403 (str "ee/segment-test/" test-id)
                                {:inputs [(assoc (first data-testing.test-util/google-segment-inputs) :rows [{"id" 3 "source" "Google"}])]})
          (testing "and the refused requests created and changed no test"
            (is (= before (tests)))))))))

(deftest a-test-of-a-segment-with-no-table-to-read-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Table       {table-id :id}   {:db_id (mt/id) :name "DROPPED" :active true}
                     :model/Segment     {segment-id :id} (data-testing.test-util/segment-on table-id "On a dropped table")
                     :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                          :inputs       data-testing.test-util/google-segment-inputs
                                                          :expectations data-testing.test-util/google-segment-expectations}]
        (let [path (str "ee/segment-test/" test-id)]
          (try
            ;; Sync keeps the row of a dropped table and marks it inactive.
            (t2/update! :model/Table :id table-id {:active false})
            (testing "a segment whose table sync has marked inactive"
              (let [refusal {:error-code "segment-test.uncompilable-subject"
                             :message    "The segment's table no longer exists, so there is no query to test."}]
                (testing "POST refuses a test of it"
                  (is (=? refusal (mt/user-http-request :crowberto :post 422 "ee/segment-test" (body segment-id)))))
                (testing "a run of a saved test of it is refused the same way"
                  (is (=? refusal (mt/user-http-request :crowberto :post 422 (str path "/run")))))
                (testing "an edit of the data-testing.test-util/google-segment-inputs of a saved test of it is refused the same way, and changes nothing"
                  (let [before (t2/select-one :model/SegmentTest :id test-id)]
                    (is (=? refusal (mt/user-http-request :crowberto :put 422 path {:inputs (data-testing.test-util/changed-inputs data-testing.test-util/google-segment-inputs)})))
                    (is (= before (t2/select-one :model/SegmentTest :id test-id)))))))
            (testing "a segment whose definition names no table"
              ;; A raw write: the model refuses a definition with no source table.
              (t2/query-one {:update (t2/table-name :model/Segment)
                             :set    {:definition (str "{\"lib/type\":\"mbql/query\",\"database\":" (mt/id) ","
                                                       "\"stages\":[{\"lib/type\":\"mbql.stage/native\","
                                                       "\"native\":\"SELECT 1\"}]}")}
                             :where  [:= :id segment-id]})
              (is (=? {:error-code "segment-test.uncompilable-subject"
                       :message    "The segment's definition names no table, so there is no query to test."}
                      (mt/user-http-request :crowberto :post 422 "ee/segment-test" (body segment-id)))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id))))))))

(deftest a-revert-cannot-move-a-test-onto-an-archived-segment-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment {archived-id :id} (data-testing.test-util/from-google-segment)
                     :model/Segment {active-id :id}   (data-testing.test-util/from-google-segment)]
        (let [test-id     (:id (mt/user-http-request :crowberto :post 200 "ee/segment-test" (body archived-id)))
              path        (str "ee/segment-test/" test-id)
              _           (mt/user-http-request :crowberto :put 200 path {:segment_id active-id})
              creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/segment-test/" test-id))
                               (m/find-first :is_creation)
                               :id)]
          (try
            (t2/update! :model/Segment :id archived-id {:archived true})
            (testing "a revert to the revision on the archived segment is refused, and leaves the test where it is"
              (is (pos-int? creation-id))
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 "revision/revert"
                                            {:entity "segment-test" :id test-id :revision_id creation-id})))
              (is (= active-id (t2/select-one-fn :segment_id :model/SegmentTest :id test-id))))
            (testing "control: once the segment is restored, the same revert moves the test back"
              (t2/update! :model/Segment :id archived-id {:archived false})
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "segment-test" :id test-id :revision_id creation-id})
              (is (= archived-id (t2/select-one-fn :segment_id :model/SegmentTest :id test-id))))
            (finally
              (t2/delete! :model/SegmentTest :id test-id))))))))

(deftest run-saved-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      ;; A run counts as the test's run only if it started after the test was created. The with-temp default for
      ;; `created_at` is the JVM's clock and the run's start time is the app DB's, so the test is dated in the past.
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    (assoc (body segment-id) :created_at #t "2025-01-01T00:00:00Z")]
        (let [path (str "ee/segment-test/" test-id)]
          (try
            (testing "a run reports each expectation"
              (is (=? {:status       "passed"
                       :expectations [{:name "only people from Google" :status "passed"}]}
                      (mt/user-http-request :crowberto :post 200 (str path "/run")))))
            (testing "the run is the test's newest run, and is in the run history of the test"
              (let [{:keys [last_run]} (mt/user-http-request :crowberto :get 200 path)]
                (is (=? {:test_type "segment" :test_id test-id :status "passed"} last_run))
                (is (= [(:id last_run)]
                       (map :id (:data (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                             :test-type "segment" :test-id test-id)))))))
            (testing "a run refused by the runner publishes the segment-test prefix"
              (t2/update! :model/SegmentTest :id test-id {:inputs []})
              (is (= "segment-test.missing-inputs"
                     (:error-code (mt/user-http-request :crowberto :post 400 (str path "/run"))))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id))))))))

(deftest reads-need-data-studio-access-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {test-id :id}    {:segment_id segment-id}]
          (testing "premise: the user reads the Table of the segment"
            (mt/user-http-request :rasta :get 200 (str "table/" (mt/id :people))))
          (testing "a user who can read the Table but not enter Data Studio can neither list nor read segment tests"
            (mt/user-http-request :rasta :get 403 (str "ee/segment-test/" test-id))
            (mt/user-http-request :rasta :get 403 "ee/segment-test"))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a user who can enter Data Studio lists and reads the tests of the segments they can read"
              (is (= test-id (:id (mt/user-http-request :lucky :get 200 (str "ee/segment-test/" test-id)))))
              (is (contains? (set (map :id (mt/user-http-request :lucky :get 200 "ee/segment-test"))) test-id)))))))))

(deftest run-history-without-a-test-id-lists-segment-test-runs-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        ;; A run is listed only if it started after its test was created; see `run-saved-test-test`.
        (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {test-id :id}    {:segment_id segment-id :created_at #t "2025-01-01T00:00:00Z"}]
          (let [{run-id :id} (data-testing.run-tracking/start-run! :segment test-id)
                listed       (fn [user & params]
                               (set (map :id (:data (apply mt/user-http-request user :get 200 "ee/data-test-run"
                                                           :test-type "segment" params)))))]
            (try
              (data-testing.run-tracking/finish-run! run-id :passed)
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "control: with the test id, the run is listed"
                  (is (= #{run-id} (listed :lucky :test-id test-id))))
                (testing "without a test id, a data analyst who may read the test sees its run"
                  (is (contains? (listed :lucky) run-id))))
              (testing "without a test id, a user who may read the test but not enter Data Studio is refused"
                (is (= #{run-id} (listed :rasta :test-id test-id)))
                (mt/user-http-request :rasta :get 403 "ee/data-test-run" :test-type "segment"))
              (finally
                (t2/delete! :model/DataTestRun :id run-id)))))))))

(deftest permissions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {test-id :id}    (body segment-id)]
          (let [path (str "ee/segment-test/" test-id)]
            (try
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :blocked
                                                                            :perms/create-queries :no}
                (testing "no access to the segment's table: 403 on get and on run"
                  (mt/user-http-request :rasta :get 403 path)
                  (mt/user-http-request :rasta :post 403 (str path "/run"))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder-and-native}
                (testing "a user who may read the segment and write native queries: run and create, not edit or delete"
                  (is (= "passed" (:status (mt/user-http-request :rasta :post 200 (str path "/run")))))
                  (let [created (mt/user-http-request :rasta :post 200 "ee/segment-test" (assoc (body segment-id) :name (mt/random-name)))]
                    (t2/delete! :model/SegmentTest :id (:id created)))
                  (let [before (segment-tests-state)]
                    (mt/user-http-request :rasta :put 403 path {:name "nope"})
                    (mt/user-http-request :rasta :delete 403 path)
                    (testing "and the refused requests created, changed and deleted no test"
                      (is (= before (segment-tests-state))))))
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (testing "a data analyst who may edit the segment and write native queries: create and update"
                    (let [created (mt/user-http-request :lucky :post 200 "ee/segment-test" (assoc (body segment-id) :name (mt/random-name)))]
                      (t2/delete! :model/SegmentTest :id (:id created)))
                    (is (=? {:name "renamed"} (mt/user-http-request :lucky :put 200 path {:name "renamed"}))))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder}
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (testing "no native queries on the segment's database: 403 on create and on run"
                    (let [before (segment-tests-state)]
                      (mt/user-http-request :lucky :post 403 "ee/segment-test" (body segment-id))
                      (is (= before (segment-tests-state))))
                    (let [runs #(t2/count :model/DataTestRun :test_type "segment" :test_id test-id)
                          before (runs)]
                      (mt/user-http-request :lucky :post 403 (str path "/run"))
                      (is (= before (runs))))
                    (is (= test-id (:id (mt/user-http-request :lucky :get 200 path)))))))
              (finally
                (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id)))))))))

(def ^:private can-run-flags (partial data-testing.test-util/can-run-flags :segment))

(deftest can-run-follows-the-run-endpoint-permission-checks-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {test-id :id}    (body segment-id)
                       :model/SegmentTest _                (body segment-id)]
          (mt/with-model-cleanup [:model/DataTestRun]
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id)
                {:perms/view-data      :unrestricted
                 :perms/create-queries :query-builder-and-native}
                (testing "a user who may read the segment and write native queries: true, and the run is accepted"
                  (is (= {:get true :list true} (can-run-flags :lucky segment-id test-id)))
                  (is (= [true true] (map :can_run (mt/user-http-request :lucky :get 200 "ee/segment-test"
                                                                         :segment-id segment-id))))
                  (mt/user-http-request :lucky :post 200 (str "ee/segment-test/" test-id "/run"))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id)
                {:perms/view-data      :unrestricted
                 :perms/create-queries :query-builder}
                (testing (str "a user who may not write native queries on the segment's database: false, "
                              "and the run is refused")
                  (is (= {:get false :list false} (can-run-flags :lucky segment-id test-id)))
                  (mt/user-http-request :lucky :post 403 (str "ee/segment-test/" test-id "/run")))))))))))

(defn- fixture-body
  [segment-id fixture-eid]
  (assoc (body segment-id)
         :inputs [{:table {:schema "public" :name "people"} :format "fixture" :fixture_id fixture-eid}]))

(defn- people-fixture
  [fixture-name]
  (let [{:keys [columns rows]} (first data-testing.test-util/google-segment-inputs)]
    {:name fixture-name :columns columns :fixture_rows rows}))

(deftest list-endpoint-statements-do-not-grow-with-the-tests-of-a-segment-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Segment     {one-test-segment-id :id}    (data-testing.test-util/from-google-segment)
                     :model/Segment     {three-tests-segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/TestFixture {eid-1 :entity_id}           (people-fixture "people 1")
                     :model/TestFixture {eid-2 :entity_id}           (people-fixture "people 2")
                     :model/TestFixture {eid-3 :entity_id}           (people-fixture "people 3")
                     :model/SegmentTest _                            (fixture-body one-test-segment-id eid-1)
                     :model/SegmentTest _                            (fixture-body three-tests-segment-id eid-1)
                     :model/SegmentTest _                            (fixture-body three-tests-segment-id eid-2)
                     :model/SegmentTest _                            (fixture-body three-tests-segment-id eid-3)]
        (data-testing.test-util/check-list-statements-do-not-grow!
         :segment one-test-segment-id three-tests-segment-id)))))

(deftest tests-of-an-archived-segment-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/Segment     {active-id :id}  (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                          :inputs       data-testing.test-util/google-segment-inputs
                                                          :expectations data-testing.test-util/google-segment-expectations
                                                          :created_at   #t "2025-01-01T00:00:00Z"}]
        (let [path      (str "ee/segment-test/" test-id)
              run-ids   (atom #{})
              test-name (t2/select-one-fn :name :model/SegmentTest :id test-id)
              listed    (fn [& params]
                          (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 "ee/segment-test" params)))]
          (try
            (t2/update! :model/Segment :id segment-id {:archived true})
            (testing "the list leaves the test out, unless asked to include archived subjects"
              (is (not (contains? (listed) test-id)))
              (is (not (contains? (listed :segment-id segment-id) test-id)))
              (is (contains? (listed :include-archived true) test-id))
              (is (contains? (listed :segment-id segment-id :include-archived true) test-id)))
            (testing "the test is still readable by id"
              (is (=? {:id test-id} (mt/user-http-request :crowberto :get 200 path))))
            (testing "a run is refused, and records no run"
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 (str path "/run"))))
              (is (not (t2/exists? :model/DataTestRun :test_type "segment" :test_id test-id))))
            (testing "a new test of the segment is refused"
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 "ee/segment-test" (body segment-id)))))
            (testing "an edit that keeps the test on the segment is refused, and changes nothing"
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :put 422 path {:name "Renamed"})))
              (is (= test-name (t2/select-one-fn :name :model/SegmentTest :id test-id))))
            (testing "after the segment is restored, the test is listed and runs"
              (t2/update! :model/Segment :id segment-id {:archived false})
              (is (contains? (listed) test-id))
              (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
            (testing "moving the test off an archived segment, onto an active one, is allowed"
              (t2/update! :model/Segment :id segment-id {:archived true})
              (is (=? {:segment_id active-id} (mt/user-http-request :crowberto :put 200 path {:segment_id active-id}))))
            (testing "moving the test back onto the archived segment is refused"
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :put 422 path {:segment_id segment-id}))))
            (testing "a test of an archived segment can be deleted"
              ;; Deleting the test clears `test_id` on its runs, so the cleanup below finds them by id.
              (reset! run-ids (t2/select-pks-set :model/DataTestRun :test_type "segment" :test_id test-id))
              (t2/update! :model/SegmentTest :id test-id {:segment_id segment-id})
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/SegmentTest :id test-id))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id)
              (when (seq @run-ids)
                (t2/delete! :model/DataTestRun :id [:in @run-ids])))))))))

(deftest can-run-is-false-for-a-test-of-an-archived-segment-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    (body segment-id)]
        (let [path    (str "ee/segment-test/" test-id)
              can-run #(can-run-flags :crowberto segment-id test-id)]
          (mt/with-model-cleanup [:model/DataTestRun]
            (testing "before the segment is archived: true, and the run is accepted"
              (is (= {:get true :list true} (can-run)))
              (mt/user-http-request :crowberto :post 200 (str path "/run")))
            (t2/update! :model/Segment :id segment-id {:archived true})
            (testing "after the segment is archived: the run is refused, and can_run is false"
              (is (=? {:error-code "segment-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 (str path "/run"))))
              (is (= {:get false :list false} (can-run))))))))))

(deftest can-run-is-false-for-a-test-whose-fixture-is-missing-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id}                        (data-testing.test-util/from-google-segment)
                     :model/TestFixture {kept-eid :entity_id}                   (people-fixture "kept people")
                     :model/TestFixture {removed-id :id removed-eid :entity_id} (people-fixture "removed people")
                     :model/SegmentTest {kept-test-id :id}                      (fixture-body segment-id kept-eid)
                     :model/SegmentTest {removed-test-id :id}                   (fixture-body segment-id removed-eid)]
        (t2/delete! :model/TestFixture :id removed-id)
        (mt/with-model-cleanup [:model/DataTestRun]
          (testing "control: a test whose fixture exists: true, and the run is accepted"
            (is (= {:get true :list true} (can-run-flags :crowberto segment-id kept-test-id)))
            (mt/user-http-request :crowberto :post 200 (str "ee/segment-test/" kept-test-id "/run")))
          (testing "a test whose input names a fixture that no longer exists: the run is refused, and can_run is false"
            (is (=? {:error-code "segment-test.missing-fixture"}
                    (mt/user-http-request :crowberto :post 400 (str "ee/segment-test/" removed-test-id "/run"))))
            (is (= {:get false :list false} (can-run-flags :crowberto segment-id removed-test-id)))))))))

(defn- body-of-driver
  "[[body]] with inputs under the current driver's names."
  [segment-id]
  (assoc (body segment-id) :inputs (data-testing.test-util/google-segment-inputs-of-driver)))

;; The tests that save or run a valid segment test run on Postgres only: H2 does not run data tests.

(deftest now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/from-google-segment)]
        (mt/with-model-cleanup [:model/SegmentTest]
          (let [created (mt/user-http-request :crowberto :post 200 "ee/segment-test"
                                              (assoc (body-of-driver segment-id) :now "2026-10-13T09:00:00+09:00"))
                path    (str "ee/segment-test/" (:id created))]
            (testing "POST saves `now` as the moment it names"
              (is (= (t/instant "2026-10-13T00:00:00Z") (t/instant (:now created))))
              (is (= (t/instant "2026-10-13T00:00:00Z")
                     (t/instant (:now (mt/user-http-request :crowberto :get 200 path))))))
            (testing "PUT with a null `now` returns the test to the real clock"
              (is (=? {:now nil} (mt/user-http-request :crowberto :put 200 path {:now nil}))))
            (testing "a date-time without an offset is refused, since it names no moment, and only for that"
              (let [[refusal & more] (-> (mt/user-http-request :crowberto :post 400 "ee/segment-test"
                                                               (assoc (body-of-driver segment-id)
                                                                      :now "2026-10-13T00:00:00"))
                                         (get-in [:specific-errors :now])
                                         vec)]
                (is (empty? more))
                (is (re-find #"with an offset" refusal))))))))))

(deftest put-of-only-now-validates-the-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [runnable (select-keys (body-of-driver nil) [:inputs :expectations])]
        (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {bad-id :id}     (assoc runnable :segment_id segment-id)
                       :model/SegmentTest {good-id :id}    (assoc runnable :segment_id segment-id)]
          ;; The API refuses to save a test that could not run, so the app DB is written directly.
          (t2/update! :model/SegmentTest :id bad-id {:inputs []})
          (testing "control: a PUT of only the name is not validated, so it succeeds on the test that could not run"
            (is (=? {:name "Renamed"}
                    (mt/user-http-request :crowberto :put 200 (str "ee/segment-test/" bad-id) {:name "Renamed"}))))
          (testing "a PUT of only `now` on the test that could not run is refused, and `now` is not saved"
            (is (= "segment-test.missing-inputs"
                   (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/segment-test/" bad-id)
                                                      {:now "2026-10-13T00:00:00Z"}))))
            (is (nil? (t2/select-one-fn :now :model/SegmentTest :id bad-id))))
          (testing "control: the same PUT on a test that can run saves `now`"
            (is (= (t/instant "2026-10-13T00:00:00Z")
                   (t/instant (:now (mt/user-http-request :crowberto :put 200 (str "ee/segment-test/" good-id)
                                                          {:now "2026-10-13T00:00:00Z"})))))))))))

(deftest put-refuses-a-now-without-an-offset-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                   :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                        :inputs       data-testing.test-util/google-segment-inputs
                                                        :expectations data-testing.test-util/google-segment-expectations
                                                        :now          (t/offset-date-time "2026-10-13T00:00:00Z")}]
      (testing "a PUT of only a date-time without an offset is refused, and only for that"
        (let [[refusal & more] (-> (mt/user-http-request :crowberto :put 400 (str "ee/segment-test/" test-id)
                                                         {:now "2030-01-01T00:00:00"})
                                   (get-in [:specific-errors :now])
                                   vec)]
          (is (empty? more))
          (is (re-find #"with an offset" refusal))))
      (testing "the saved `now` is unchanged"
        (is (= (t/instant "2026-10-13T00:00:00Z")
               (some-> (t2/select-one-fn :now :model/SegmentTest :id test-id) t/instant)))))))

(deftest a-revert-to-a-state-that-an-edit-would-refuse-is-refused-segment-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment {subject-id :id} (data-testing.test-util/from-google-segment)]
        ;; Created through the model, which does not validate, so that its creation revision has no data-testing.test-util/google-segment-inputs. A revision is
        ;; recorded only under a current user.
        (let [test-id     (mt/with-current-user (mt/user->id :crowberto)
                            (:id (first (data-testing.models.segment-test/create-segment-tests! [{:segment_id   subject-id
                                                                                                  :name         "No data-testing.test-util/google-segment-inputs"
                                                                                                  :inputs       []
                                                                                                  :expectations (mapv #(update % :type keyword) data-testing.test-util/google-segment-expectations)
                                                                                                  :creator_id   (mt/user->id :crowberto)}]))))
              path        (str "ee/segment-test/" test-id)
              creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/segment-test/" test-id))
                               (m/find-first :is_creation)
                               :id)]
          (try
            (is (pos-int? creation-id) "premise: the test has a creation revision")
            (mt/user-http-request :crowberto :put 200 path {:inputs data-testing.test-util/google-segment-inputs})
            (testing "control: an edit back to no data-testing.test-util/google-segment-inputs is refused"
              (is (=? {:error-code "segment-test.missing-inputs"}
                      (mt/user-http-request :crowberto :put 400 path {:inputs []}))))
            (testing "a revert to the creation revision is refused the same way, and leaves the data-testing.test-util/google-segment-inputs"
              (is (=? {:error-code "segment-test.missing-inputs"}
                      (mt/user-http-request :crowberto :post 400 "revision/revert"
                                            {:entity "segment-test" :id test-id :revision_id creation-id})))
              (is (= 1 (count (:inputs (t2/select-one :model/SegmentTest :id test-id))))))
            (testing "a revert of the name alone is not validated, so it succeeds where an edit of the data-testing.test-util/google-segment-inputs is refused"
              (let [revision-id (-> (mt/user-http-request :crowberto :get 200 (str "revision/segment-test/" test-id))
                                    first
                                    :id)]
                (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
                ;; The segment now filters on a column that the data-testing.test-util/google-segment-inputs lack.
                (t2/update! :model/Segment :id subject-id
                            {:definition (let [mp (mt/metadata-provider)]
                                           (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                                       (lib/= (lib.metadata/field mp (mt/id :people :name)) "abc")))})
                (testing "premise: an edit of the data-testing.test-util/google-segment-inputs is refused"
                  (is (=? {:error-code "segment-test.missing-input-columns"}
                          (mt/user-http-request :crowberto :put 400 path {:inputs (data-testing.test-util/changed-inputs data-testing.test-util/google-segment-inputs)}))))
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity "segment-test" :id test-id :revision_id revision-id})
                (is (= "No data-testing.test-util/google-segment-inputs" (t2/select-one-fn :name :model/SegmentTest :id test-id)))))
            (finally
              (t2/delete! :model/SegmentTest :id test-id))))))))

(deftest a-test-with-an-expectation-that-is-a-statement-the-parser-keeps-as-text-is-refused-test
  ;; A segment's query is compiled from its filter, so only an expectation of a segment test can hold such a statement.
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [call    "CALL data_test_no_such_procedure()"
            calls   (fn [sql]
                      [{:type "empty" :name "calls" :sql sql}])
            refused {:error-code "segment-test.unreadable-statement"
                     :statements ["CALL"]
                     :message    (data-testing.test-util/unreadable-statement-message "expectation \"calls\"" "CALL")}]
        (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/from-google-segment)]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/segment-test" (body segment-id))
                  path          (str "ee/segment-test/" test-id)
                  tests-before  (t2/count :model/SegmentTest)]
              (try
                (testing "control: a test with an expectation that is a SELECT is saved and runs"
                  (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                (testing "the save refuses an expectation whose SQL is, or holds, such a statement, naming the expectation"
                  (is (= refused
                         (mt/user-http-request :crowberto :post 400 "ee/segment-test"
                                               (assoc (body segment-id) :expectations (calls call)))))
                  (is (= refused
                         (mt/user-http-request :crowberto :post 400 "ee/segment-test"
                                               (assoc (body segment-id)
                                                      :expectations (calls (str "SELECT * FROM {{output}} WHERE 1 = 0; " call))))))
                  (is (= tests-before (t2/count :model/SegmentTest))))
                (testing "the run of a stored test with such an expectation is refused, and records no run"
                  (mt/with-temp [:model/SegmentTest {calling :id} (assoc (body segment-id) :expectations (calls call))]
                    (let [segment-runs #(t2/count :model/DataTestRun :test_type "segment")
                          runs-before  (segment-runs)]
                      (is (= refused
                             (mt/user-http-request :crowberto :post 400 (format "ee/segment-test/%d/run" calling))))
                      (is (= runs-before (segment-runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id))))))))))

(deftest a-test-with-input-sql-that-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [one     "SELECT * FROM public.people WHERE source = 'Google' LIMIT 2"
            calling (str one "; CALL data_test_no_such_procedure()")
            refused {:error-code "segment-test.unreadable-statement"
                     :statements ["CALL"]
                     :message    (data-testing.test-util/unreadable-input-statement-message "public.people" "CALL")}]
        (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/from-google-segment)]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [body          (fn [sql]
                                  (assoc (body segment-id)
                                         :inputs [{:table {:schema "public" :name "people"} :format "sql" :sql sql}]))
                  {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/segment-test" (body one))
                  tests-before  (t2/count :model/SegmentTest)]
              (try
                (testing "control: a test whose input is the rows of a SELECT is saved and runs"
                  (is (=? {:status "passed"}
                          (mt/user-http-request :crowberto :post 200 (format "ee/segment-test/%d/run" test-id)))))
                (testing "the save refuses an input whose SQL holds such a statement after a SELECT, naming the input"
                  (is (= refused (mt/user-http-request :crowberto :post 400 "ee/segment-test" (body calling))))
                  (is (= tests-before (t2/count :model/SegmentTest))))
                (testing "the run of a stored test with such an input is refused, and records no run"
                  (mt/with-temp [:model/SegmentTest {stored :id} (body calling)]
                    (let [segment-runs #(t2/count :model/DataTestRun :test_type "segment")
                          runs-before  (segment-runs)]
                      (is (= refused
                             (mt/user-http-request :crowberto :post 400 (format "ee/segment-test/%d/run" stored))))
                      (is (= runs-before (segment-runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "segment" :test_id test-id))))))))))

(deftest segment-test-on-audit-database-table-is-forbidden-test
  (mt/test-driver :postgres
    (audit-test/with-audit-db-restoration!
      (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
        (let [mp           (lib-be/application-database-metadata-provider audit/audit-db-id)
              view         (t2/select-one :model/Table :db_id audit/audit-db-id {:where [:= [:lower :name] "v_users"]})
              inputs       [{:table {:schema (:schema view) :name (:name view)} :format "sql" :sql "SELECT 1"}]
              expectations [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}]]
          (mt/with-temp [:model/Segment     {segment-id :id}   (data-testing.test-util/from-google-segment)
                         :model/Segment     {audit-segment :id} {:name       "All audit users"
                                                                 :table_id   (:id view)
                                                                 :definition (lib/filter (lib/query mp (lib.metadata/table mp (:id view)))
                                                                                         (lib/= 1 1))}
                         :model/SegmentTest {audit-test-id :id} {:segment_id audit-segment :inputs inputs :expectations expectations}]
            (let [test-ids #(t2/select-pks-set :model/SegmentTest)
                  before   (test-ids)]
              (testing "control: an admin may create and run a test of a segment on the test data Database"
                (let [created (mt/user-http-request :crowberto :post 200 "ee/segment-test" (body segment-id))]
                  (try
                    (mt/user-http-request :crowberto :post 200 (str "ee/segment-test/" (:id created) "/run"))
                    (finally
                      (t2/delete! :model/DataTestRun :test_type "segment" :test_id (:id created))
                      (t2/delete! :model/SegmentTest :id (:id created))))))
              (testing "an admin may not create a test of a segment on an audit Database table"
                (mt/user-http-request :crowberto :post 403 "ee/segment-test"
                                      {:segment_id audit-segment :name "Audit" :inputs inputs :expectations expectations})
                (is (= before (test-ids))))
              (testing "an admin may not run a test of an audit Database segment, and the refused run is not recorded"
                (mt/user-http-request :crowberto :post 403 (str "ee/segment-test/" audit-test-id "/run"))
                (is (not (t2/exists? :model/DataTestRun :test_type "segment" :test_id audit-test-id)))))))))))

(deftest segment-test-entity-id-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "GET, PUT and DELETE /api/ee/segment-test/:id accept an entity id"
      (mt/with-temp [:model/Segment     {segment-id :id}                    (data-testing.test-util/segment-on
                                                                             (mt/id :people) "A segment")
                     :model/SegmentTest {test-id :id entity-id :entity_id} {:segment_id segment-id
                                                                            :name       "Entity id test"}]
        (testing "GET"
          (is (=? {:id test-id :name "Entity id test"}
                  (mt/user-http-request :crowberto :get 200 (str "ee/segment-test/" entity-id)))))
        (testing "PUT"
          (is (=? {:id test-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/segment-test/" entity-id)
                                        {:name "Renamed by entity id"}))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "ee/segment-test/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "ee/segment-test/" entity-id))
          (is (not (t2/exists? :model/SegmentTest :id test-id))))))))

(deftest table-hydration-statements-do-not-grow-with-subjects-test
  ;; the statements of the whole endpoint grow with the segments for other reasons, so this counts the hydration alone
  (mt/with-premium-features #{:transforms-testing}
    (let [calls (fn [model ids]
                  (let [tests (t2/select model :id [:in ids])]
                    (t2/with-call-count [call-count]
                      {:tables (count (filter :table (t2/hydrate tests :table)))
                       :calls  (call-count)})))]
      (mt/with-temp [:model/Segment     {segment-1 :id}
                     (data-testing.test-util/segment-on (mt/id :people) "Segment 1")
                     :model/Segment     {segment-2 :id}
                     (data-testing.test-util/segment-on (mt/id :venues) "Segment 2")
                     :model/Segment     {segment-3 :id}
                     (data-testing.test-util/segment-on (mt/id :checkins) "Segment 3")
                     :model/SegmentTest {seg-test-1 :id} {:segment_id segment-1 :name "S1"}
                     :model/SegmentTest {seg-test-2 :id} {:segment_id segment-2 :name "S2"}
                     :model/SegmentTest {seg-test-3 :id} {:segment_id segment-3 :name "S3"}
                     :model/Measure     {measure-1 :id}
                     (data-testing.test-util/measure-on (mt/id :venues) "Measure 1")
                     :model/Measure     {measure-2 :id}
                     (data-testing.test-util/measure-on (mt/id :checkins) "Measure 2")
                     :model/MeasureTest {mea-test-1 :id} {:measure_id measure-1 :name "M1"}
                     :model/MeasureTest {mea-test-2 :id} {:measure_id measure-2 :name "M2"}]
        (testing "the Tables of segment tests of three segments take as many statements as of one"
          (is (= [{:tables 1 :calls 1} {:tables 3 :calls 1}]
                 [(calls :model/SegmentTest [seg-test-1])
                  (calls :model/SegmentTest [seg-test-1 seg-test-2 seg-test-3])])))
        (testing "the Tables of measure tests of two measures take as many statements as of one"
          (is (= [{:tables 1 :calls 1} {:tables 2 :calls 1}]
                 [(calls :model/MeasureTest [mea-test-1]) (calls :model/MeasureTest [mea-test-1 mea-test-2])])))))))
