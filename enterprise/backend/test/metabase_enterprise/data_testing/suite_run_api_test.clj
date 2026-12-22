(ns metabase-enterprise.data-testing.suite-run-api-test
  "`POST /api/ee/test-suite/:id/run`, `GET /api/ee/test-suite/:id/runs` and `GET /api/ee/test-suite/:id/runs/:run-id`."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.suite :as data-testing.suite]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.audit-app.core :as audit]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private inputs
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "name" "abc"}]}])

(def ^:private passing
  "Expectations the card below meets with [[inputs]]."
  [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE id <> 1"}])

(def ^:private failing
  "Expectations the card below fails with [[inputs]]: its output has one row."
  [{:type "empty" :name "no rows" :sql "SELECT * FROM {{output}}"}])

(defn- native-card
  "A native card with the query `sql`, in the collection `collection-id`."
  [collection-id sql]
  {:name          "People"
   :collection_id collection-id
   :dataset_query (lib/native-query (mt/metadata-provider) sql)})

(defn- card
  "A native card reading the table that [[inputs]] stands in for, in the collection `collection-id`."
  [collection-id]
  (native-card collection-id "SELECT id, name FROM public.people"))

(defn- run-path [suite-id] (str "ee/test-suite/" suite-id "/run"))

(defn- runs-path [suite-id] (str "ee/test-suite/" suite-id "/runs"))

(defn- tracked-events!
  "Drain the fake Snowplow collector and return the data of the data test events it holds."
  []
  (into []
        (comp (map :data) (filter #(some-> (get % "event") (str/starts-with? "data_test_"))))
        (snowplow-test/pop-event-data-and-user-id!)))

(deftest snowplow-events-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card      {card-id :id}            (card nil)
                     :model/CardTest  {pass-id :id
                                       pass-eid :entity_id}    {:card_id      card-id
                                                                :name         "Pass"
                                                                :inputs       inputs
                                                                :expectations passing}
                     :model/CardTest  {fail-id :id
                                       fail-eid :entity_id}    {:card_id      card-id
                                                                :name         "Fail"
                                                                :inputs       inputs
                                                                :expectations failing}
                     :model/CardTest  {refused-eid :entity_id} {:card_id      card-id
                                                                :name         "Refused"
                                                                :inputs       []
                                                                :expectations passing}
                     :model/TestSuite {suite-id :id}           {}]
        (data-testing.test-util/add-members! suite-id [[:card pass-eid] [:card fail-eid] [:card refused-eid]])
        (snowplow-test/with-fake-snowplow-collector
          (testing (str "a suite run sends an event for each member that ran, then one for the suite; "
                        "a refused member sends none")
            (mt/user-http-request :crowberto :post 200 (run-path suite-id))
            (is (=? [{"event"          "data_test_run_completed"
                      "target_id"      pass-id
                      "event_detail"   "card"
                      "result"         "passed"
                      "triggered_from" "suite"
                      "duration_ms"    nat-int?}
                     {"event"          "data_test_run_completed"
                      "target_id"      fail-id
                      "result"         "failed"
                      "triggered_from" "suite"}
                     {"event"       "data_test_suite_run_completed"
                      "target_id"   suite-id
                      "result"      "failed"
                      "duration_ms" nat-int?}]
                    (tracked-events!))))
          (testing "a run through the test's own endpoint is direct"
            (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" pass-id "/run"))
            (is (=? [{"event"          "data_test_run_completed"
                      "target_id"      pass-id
                      "result"         "passed"
                      "triggered_from" "direct"}]
                    (tracked-events!))))
          (testing "a run that throws after it starts sends error"
            (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table!
                                        (fn [& _] (throw (ex-info "boom" {})))]
              (mt/user-http-request :crowberto :post (str "ee/card-test/" pass-id "/run")))
            (is (=? [{"event" "data_test_run_completed" "target_id" pass-id "result" "error" "triggered_from" "direct"}]
                    (tracked-events!))))
          (testing "a run already timed out when it finishes sends timeout"
            (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table!
                                        (fn [& _]
                                          (t2/update! :model/DataTestRun
                                                      {:test_type :card :test_id pass-id :status :started}
                                                      {:status :timeout})
                                          (throw (ex-info "boom" {})))]
              (mt/user-http-request :crowberto :post (str "ee/card-test/" pass-id "/run")))
            (is (=? [{"event" "data_test_run_completed" "target_id" pass-id "result" "timeout"}]
                    (tracked-events!))))
          (testing "a suite run that throws sends error"
            (mt/with-dynamic-fn-redefs [data-testing.suite/runnable-answers (fn [_] (throw (ex-info "boom" {})))]
              (mt/user-http-request :crowberto :post 500 (run-path suite-id)))
            (is (=? [{"event" "data_test_suite_run_completed" "target_id" suite-id "result" "error"}]
                    (tracked-events!)))))))))

(defn- stale-and-reap-suite-run!
  "Make the started run of the suite `suite-id` look orphaned, with a heartbeat 10 minutes old, then run the real
  suite-run reaper."
  [suite-id]
  (t2/update! :model/TestSuiteRun {:suite_id suite-id :status "started"}
              {:last_heartbeat (t/minus (t/offset-date-time) (t/minutes 10))})
  (data-testing.run-tracking/reap-orphaned-suite-runs! 1))

(defn- do-with-one-member-suite!
  "Call `f` with the id of a passing card test and the id of a suite whose only member it is, inside the fake Snowplow
  collector."
  [f]
  (mt/with-temp [:model/Card      {card-id :id}                      (card nil)
                 :model/CardTest  {pass-id :id pass-eid :entity_id} {:card_id      card-id
                                                                     :name         "Pass"
                                                                     :inputs       inputs
                                                                     :expectations passing}
                 :model/TestSuite {suite-id :id}                     {}]
    (data-testing.test-util/add-members! suite-id [[:card pass-eid]])
    (snowplow-test/with-fake-snowplow-collector
      (f pass-id suite-id))))

(deftest suite-timeout-event-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (do-with-one-member-suite!
       (fn [pass-id suite-id]
         (let [create! (mt/original-fn #'data-testing.executor/create-temp-table!)
               reaped? (atom false)]
           (mt/with-dynamic-fn-redefs [data-testing.executor/create-temp-table!
                                       (fn [& args]
                                         (when (compare-and-set! reaped? false true)
                                           (stale-and-reap-suite-run! suite-id))
                                         (apply create! args))]
             (let [response (mt/user-http-request :crowberto :post 200 (run-path suite-id))]
               (testing "premise: the reaper timed the suite run out while its member ran"
                 (is (= "timeout" (:status response)))
                 (is (= :timeout (t2/select-one-fn :status :model/TestSuiteRun :id (:id response)))))
               (testing "the suite event reports timeout"
                 (is (=? [{"event"          "data_test_run_completed"
                           "target_id"      pass-id
                           "result"         "passed"
                           "triggered_from" "suite"}
                          {"event" "data_test_suite_run_completed" "target_id" suite-id "result" "timeout"}]
                         (tracked-events!))))))))))))

(deftest suite-error-after-reaper-timeout-event-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (do-with-one-member-suite!
       (fn [_pass-id suite-id]
         (mt/with-dynamic-fn-redefs [data-testing.suite/runnable-answers
                                     (fn [_]
                                       (stale-and-reap-suite-run! suite-id)
                                       (throw (ex-info "boom" {})))]
           (mt/user-http-request :crowberto :post 500 (run-path suite-id)))
         (testing "premise: the reaper's timeout is the recorded status"
           (is (= :timeout (t2/select-one-fn :status :model/TestSuiteRun :suite_id suite-id))))
         (testing "a suite run that the reaper timed out and that then threw sends timeout, its recorded status"
           (is (=? [{"event" "data_test_suite_run_completed" "target_id" suite-id "result" "timeout"}]
                   (tracked-events!)))))))))

(deftest segment-run-event-detail-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}
                     {:segment_id   segment-id
                      :name         "Segment"
                      :inputs       data-testing.test-util/google-segment-inputs
                      :expectations data-testing.test-util/google-segment-expectations
                      :created_at   #t "2025-01-01T00:00:00Z"}]
        (snowplow-test/with-fake-snowplow-collector
          (mt/user-http-request :crowberto :post 200 (str "ee/segment-test/" test-id "/run"))
          (testing "a segment test's run event names its subject type"
            (is (=? [{"event"          "data_test_run_completed"
                      "target_id"      test-id
                      "event_detail"   "segment"
                      "result"         "passed"
                      "triggered_from" "direct"}]
                    (tracked-events!)))))))))

(deftest premium-feature-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/TestSuite {suite-id :id} {}]
      (doseq [request [[:post 402 (run-path suite-id)]
                       [:get 402 (runs-path suite-id)]]]
        (mt/assert-has-premium-feature-error "Transforms Testing" (apply mt/user-http-request :crowberto request))))))

(deftest run-suite-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card      {card-id :id}         (card nil)
                     :model/CardTest  {pass-id :id
                                       pass-eid :entity_id} {:card_id card-id :name "Pass" :inputs inputs :expectations passing}
                     :model/CardTest  {fail-id :id
                                       fail-eid :entity_id} {:card_id card-id :name "Fail" :inputs inputs :expectations failing}
                     :model/CardTest  {refused-id :id
                                       refused-eid :entity_id} {:card_id card-id :name "Refused" :inputs [] :expectations passing}
                     :model/TestSuite {suite-id :id}        {}
                     :model/TestSuite {passing-suite :id}   {}
                     :model/TestSuite {missing-suite :id}   {}
                     :model/TestSuite {empty-suite :id}     {}]
        (let [missing-eid (u/generate-nano-id)]
          (data-testing.test-util/add-members! suite-id [[:card pass-eid] [:card fail-eid] [:card refused-eid] [:card missing-eid]])
          (data-testing.test-util/add-members! passing-suite [[:card pass-eid]])
          (data-testing.test-util/add-members! missing-suite [[:card pass-eid] [:card missing-eid]])
          (let [response (mt/user-http-request :crowberto :post 200 (run-path suite-id))
                [pass fail refused missing] (:members response)]
            (testing "each member reports its own outcome, in order, and the suite fails"
              (is (=? {:id       pos-int?
                       :suite_id suite-id
                       :status   "failed"
                       :members  [{:status "passed" :test_id pass-id :name "Pass" :position 0}
                                  {:status "failed" :test_id fail-id :name "Fail" :position 1}
                                  {:status "refused" :test_id refused-id :name "Refused" :position 2}
                                  {:status "missing" :test_entity_id missing-eid :position 3}]}
                      response)))
            (testing "a member that ran links its run and carries its result"
              (is (=? {:status :passed :test_id pass-id :test_type :card}
                      (t2/select-one :model/DataTestRun :id (:data_test_run_id pass))))
              (is (= "passed" (get-in pass [:result :status])))
              (is (= "failed" (get-in fail [:result :status]))))
            (testing "a refused member has the refusal's error code, prefixed by its test type, and no result"
              (is (= "card-test.missing-inputs" (get-in refused [:error :error_code])))
              (is (nil? (:result refused))))
            (testing "a missing member is reported by type and entity id only"
              (is (= {:test_type "card" :test_entity_id missing-eid :position 3 :status "missing"} missing)))
            (testing "the run is recorded with its outcome"
              (is (=? {:suite_id     suite-id
                       :status       :failed
                       :initiated_by (mt/user->id :crowberto)
                       :end_time     some?
                       :members      [{:status :passed :data_test_run_id (:data_test_run_id pass)}
                                      {:status :failed}
                                      {:status :refused :error {:error_code "card-test.missing-inputs"}}
                                      {:status :missing}]}
                      (t2/select-one :model/TestSuiteRun :id (:id response))))))
          (testing "control: a suite passes when every member passes"
            (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (run-path passing-suite))))))
          (testing "a missing member fails a suite whose other members pass"
            (is (=? {:status "failed" :members [{:status "passed"} {:status "missing"}]}
                    (mt/user-http-request :crowberto :post 200 (run-path missing-suite)))))
          (testing "an empty suite passes"
            (is (= {:status "passed" :members []}
                   (select-keys (mt/user-http-request :crowberto :post 200 (run-path empty-suite)) [:status :members]))))
          (testing "GET runs pages the history of one suite, newest first, without results or names"
            (let [{newest :id}                      (mt/user-http-request :crowberto :post 200 (run-path suite-id))
                  {:keys [data total limit offset]} (mt/user-http-request :crowberto :get 200 (runs-path suite-id) :limit 1)]
              (is (= [2 1 0] [total limit offset]))
              (is (=? [{:id                newest
                        :suite_id          suite-id
                        :status            "failed"
                        :initiated_by_user {:id (mt/user->id :crowberto)}
                        :members           [{:status "passed" :test_entity_id pass-eid :data_test_run_id pos-int?}
                                            {:status "failed"}
                                            {:status "refused" :error {:error_code "card-test.missing-inputs"}}
                                            {:status "missing"}]}]
                      data))
              (is (not-any? #(or (contains? % :result) (contains? % :name) (contains? % :test_id))
                            (:members (first data))))))
          (testing "a suite that does not exist is a 404"
            (let [no-suite (inc (t2/select-one-fn :max-id [:model/TestSuite [[:max :id] :max-id]]))]
              (mt/user-http-request :crowberto :post 404 (run-path no-suite))
              (mt/user-http-request :crowberto :get 404 (runs-path no-suite)))))))))

(deftest run-suite-of-segment-tests-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [segment-inputs       data-testing.test-util/google-segment-inputs
            segment-expectations data-testing.test-util/google-segment-expectations]
        (mt/with-temp [:model/Segment     {segment-id :id}  (data-testing.test-util/from-google-segment)
                       :model/SegmentTest {pass-id :id
                                           pass-eid :entity_id} {:segment_id   segment-id
                                                                 :name         "Pass"
                                                                 :inputs       segment-inputs
                                                                 :expectations segment-expectations}
                       :model/SegmentTest {refused-id :id
                                           refused-eid :entity_id} {:segment_id segment-id :name "Refused"
                                                                    :inputs [] :expectations segment-expectations}
                       :model/TestSuite   {suite-id :id}    {}]
          (data-testing.test-util/add-members! suite-id [[:segment pass-eid] [:segment refused-eid]])
          (try
            (testing "each segment member reports the outcome of its own run endpoint"
              (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/segment-test/" pass-id "/run")))))
              (is (= "segment-test.missing-inputs"
                     (:error-code (mt/user-http-request :crowberto :post 400 (str "ee/segment-test/" refused-id "/run")))))
              (is (=? {:status  "failed"
                       :members [{:status "passed" :test_type "segment" :test_id pass-id :name "Pass"}
                                 {:status "refused" :test_type "segment" :test_id refused-id
                                  :error  {:error_code "segment-test.missing-inputs"}}]}
                      (mt/user-http-request :crowberto :post 200 (run-path suite-id)))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "segment" :test_id [:in [pass-id refused-id]]))))))))

(deftest run-suite-permissions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll-id :id}          {}
                       :model/Collection {hidden-coll-id :id}   {}
                       :model/Card       {card-id :id}          (card coll-id)
                       :model/Card       {hidden-card-id :id}   (card hidden-coll-id)
                       :model/CardTest   {readable-eid :entity_id} {:card_id card-id :name "Readable" :inputs [] :expectations passing}
                       :model/CardTest   {hidden-id :id
                                          hidden-eid :entity_id} {:card_id hidden-card-id :name "Hidden" :inputs [] :expectations passing}
                       :model/TestSuite  {suite-id :id}         {}]
          (data-testing.test-util/add-members! suite-id [[:card readable-eid] [:card hidden-eid]])
          (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
          (testing "a user who cannot enter Data Studio cannot run a suite or read its history"
            (mt/user-http-request :rasta :post 403 (run-path suite-id))
            (mt/user-http-request :rasta :get 403 (runs-path suite-id)))
          (testing "setup: an admin's run records a refusal, with its error, for both members"
            (is (=? {:members [{:status "refused"} {:status "refused" :error {:message string?}}]}
                    (mt/user-http-request :crowberto :post 200 (run-path suite-id)))))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "the history hides every error of a run the reader did not start"
              (let [[readable hidden] (-> (mt/user-http-request :lucky :get 200 (runs-path suite-id)) :data first :members)]
                (is (not (contains? readable :error)))
                (is (= {:test_type "card" :test_entity_id hidden-eid :position 1 :status "refused"} hidden))))
            (testing "a member the user cannot read is forbidden, shown without its name, and not run"
              (let [runs-before (t2/count :model/DataTestRun :test_type "card" :test_id hidden-id)]
                (is (= {:test_type "card" :test_entity_id hidden-eid :position 1 :status "forbidden"}
                       (second (:members (mt/user-http-request :lucky :post 200 (run-path suite-id))))))
                (is (= runs-before (t2/count :model/DataTestRun :test_type "card" :test_id hidden-id)))))
            (testing "the history shows the reader the errors of a run they started"
              (is (contains? (-> (mt/user-http-request :lucky :get 200 (runs-path suite-id)) :data first :members first)
                             :error)))
            (testing "and shows an admin the errors of a run someone else started"
              (is (contains? (-> (mt/user-http-request :crowberto :get 200 (runs-path suite-id)) :data first :members first)
                             :error)))))))))

(deftest run-suite-member-without-native-queries-is-forbidden-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                        (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))
                                          (lib.metadata/field mp (mt/id :people :name))]))]
          (mt/with-temp [:model/Collection {coll-id :id}             {}
                         :model/Card       {card-id :id}             {:collection_id coll-id :dataset_query query}
                         :model/CardTest   {test-id :id eid :entity_id} {:card_id card-id :name "MBQL" :inputs inputs
                                                                         :expectations passing}
                         :model/TestSuite  {suite-id :id}            {}]
            (data-testing.test-util/add-members! suite-id [[:card eid]])
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (try
                (testing "control: with native queries on the card's database, the member runs"
                  (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                                :perms/create-queries :query-builder-and-native}
                    (is (=? {:members [{:status "passed"}]}
                            (mt/user-http-request :lucky :post 200 (run-path suite-id))))))
                (testing "without native queries on the card's database, the member is forbidden and not run"
                  (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                                :perms/create-queries :query-builder}
                    (let [runs-before (t2/count :model/DataTestRun :test_type "card" :test_id test-id)]
                      (is (=? {:members [{:status "forbidden"}]}
                              (mt/user-http-request :lucky :post 200 (run-path suite-id))))
                      (is (= runs-before (t2/count :model/DataTestRun :test_type "card" :test_id test-id))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))))

(deftest run-suite-forbids-member-before-its-subject-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Measure     {measure-id :id}             (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id eid :entity_id} {:measure_id   measure-id
                                                                      :name         "Member"
                                                                      :inputs       (data-testing.test-util/google-segment-inputs-of-driver)
                                                                      :expectations data-testing.test-util/google-measure-expectations}
                     :model/TestSuite   {suite-id :id}               {}]
        (data-testing.test-util/add-members! suite-id [[:measure eid]])
        (try
          (testing "premise: with the measure's table inactive, an admin's run of the test is refused"
            (mt/with-temp-vals-in-db :model/Table (mt/id :people) {:active false}
              (is (=? {:members [{:status "refused" :error {:error_code "measure-test.uncompilable-subject"}}]}
                      (mt/user-http-request :crowberto :post 200 (run-path suite-id))))))
          (perms.tu/with-no-data-perms-for-all-users!
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data             :unrestricted
                                                                          :perms/create-queries        :no
                                                                          :perms/manage-table-metadata :yes}
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (letfn [(member []
                          (-> (mt/user-http-request :lucky :post 200 (run-path suite-id)) :members first
                              (select-keys [:status :test_id :error])))]
                  (testing "premise: the caller may not run the test, and is not refused as an impersonated user"
                    (is (nil? (:error-code (mt/user-http-request :lucky :post 403 (str "ee/measure-test/" test-id "/run"))))))
                  (testing "control: with the measure's table active, the member is forbidden"
                    (is (= {:status "forbidden" :test_id test-id} (member))))
                  (mt/with-temp-vals-in-db :model/Table (mt/id :people) {:active false}
                    (testing "premise: with the measure's table inactive, the run endpoint still gives the caller a plain 403"
                      (is (nil? (:error-code (mt/user-http-request :lucky :post 403 (str "ee/measure-test/" test-id "/run"))))))
                    (testing "with the measure's table inactive, the member is forbidden, without the refusal"
                      (is (= {:status "forbidden" :test_id test-id} (member)))))))))
          (testing "a member whose measure has an empty definition, which no one may run, is forbidden for an admin too"
            (data-testing.test-util/empty-definition! :model/Measure measure-id)
            (mt/user-http-request :crowberto :post 403 (str "ee/measure-test/" test-id "/run"))
            (is (= {:status "forbidden" :test_id test-id}
                   (-> (mt/user-http-request :crowberto :post 200 (run-path suite-id)) :members first
                       (select-keys [:status :test_id :error])))))
          (finally
            (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id)))))))

(deftest run-suite-member-on-audit-database-is-forbidden-test
  (mt/test-driver :postgres
    (audit-test/with-audit-db-restoration!
      (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
        (let [mp         (lib-be/application-database-metadata-provider audit/audit-db-id)
              view       (t2/select-one :model/Table :db_id audit/audit-db-id {:where [:= [:lower :name] "v_users"]})
              audit-sql  [{:table {:schema (:schema view) :name (:name view)} :format "sql" :sql "SELECT 1"}]]
          (mt/with-temp [:model/Card      {card-id :id}       (card nil)
                         :model/Card      {audit-card-id :id} {:name          "Audit users"
                                                               :dataset_query (lib/query mp (lib.metadata/table mp (:id view)))}
                         :model/CardTest  {ok-eid :entity_id} {:card_id card-id :name "Ordinary" :inputs inputs :expectations passing}
                         :model/CardTest  {audit-id :id
                                           audit-eid :entity_id} {:card_id audit-card-id :name "Audit" :inputs audit-sql
                                                                  :expectations [{:type "empty" :name "none" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}]}
                         :model/TestSuite {suite-id :id}      {}]
            (data-testing.test-util/add-members! suite-id [[:card ok-eid] [:card audit-eid]])
            (testing "an admin's suite run marks the audit member forbidden with no run recorded, and runs the other"
              (is (=? {:members [{:test_entity_id ok-eid :status "passed"}
                                 {:test_entity_id audit-eid :status "forbidden"}]}
                      (mt/user-http-request :crowberto :post 200 (run-path suite-id))))
              (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id audit-id))))))))))

(def ^:private failing-sql
  "SQL that fails on the warehouse; the failure message names the column it reads, which is the marker."
  "SELECT id, name FROM public.people WHERE \"SECRET_MARKER\" = 1")

(deftest run-history-withholds-errors-from-reader-who-cannot-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll-id :id}        {}
                       :model/Collection {hidden-coll-id :id} {}
                       :model/Card       {source-id :id}      (native-card hidden-coll-id failing-sql)]
          (let [mp (mt/metadata-provider)]
            (mt/with-temp [:model/Card      {card-id :id}             {:name          "On source"
                                                                       :collection_id coll-id
                                                                       :dataset_query (lib/query mp (lib.metadata/card mp source-id))}
                           :model/CardTest  {test-id :id eid :entity_id} {:card_id card-id :name "Readable" :inputs inputs :expectations passing}
                           :model/TestSuite {suite-id :id}            {}]
              (data-testing.test-util/add-members! suite-id [[:card eid]])
              (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
              (mt/user-http-request :crowberto :post 200 (run-path suite-id))
              (testing "control: a reader who may run the test sees the error, which quotes the source card's SQL"
                (is (str/includes? (-> (mt/user-http-request :crowberto :get 200 (runs-path suite-id))
                                       :data first :members first :error :message str)
                                   "SECRET_MARKER")))
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "premise: the reader reads the test and its card, not the source card, and may not run the test"
                  (mt/user-http-request :lucky :get 200 (str "ee/card-test/" test-id))
                  (mt/user-http-request :lucky :get 200 (str "card/" card-id))
                  (mt/user-http-request :lucky :get 403 (str "card/" source-id))
                  (mt/user-http-request :lucky :post 403 (str "ee/card-test/" test-id "/run")))
                (testing "the history withholds a member's error message from a reader who may not run its test"
                  (is (nil? (-> (mt/user-http-request :lucky :get 200 (runs-path suite-id))
                                :data first :members first :error :message))))))))))))

(deftest run-history-withholds-errors-of-deleted-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {hidden-coll-id :id} {}
                       :model/Card       {hidden-card-id :id} (native-card hidden-coll-id failing-sql)
                       :model/CardTest   {hidden-id :id
                                          hidden-eid :entity_id} {:card_id hidden-card-id :name "Hidden" :inputs inputs :expectations passing}
                       :model/TestSuite  {suite-id :id}       {}]
          (data-testing.test-util/add-members! suite-id [[:card hidden-eid]])
          (testing "premise: the run recorded an error that quotes the hidden card's SQL"
            (is (str/includes? (-> (mt/user-http-request :crowberto :post 200 (run-path suite-id))
                                   :members first :error :message str)
                               "SECRET_MARKER")))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (letfn [(member-as [user] (-> (mt/user-http-request user :get 200 (runs-path suite-id)) :data first :members first))]
              (testing "control: while the test exists, an admin sees its error, and a reader who cannot read it does not"
                (is (=? {:status "refused" :error {:message #(str/includes? % "SECRET_MARKER")}} (member-as :crowberto)))
                (is (=? {:status "refused"} (member-as :lucky)))
                (is (not (contains? (member-as :lucky) :error))))
              (t2/delete! :model/CardTest :id hidden-id)
              (testing "after the test is deleted, the history withholds its error from every reader, the admin too"
                (doseq [user [:lucky :crowberto]]
                  (testing user
                    (is (=? {:status "refused"} (member-as user)))
                    (is (not (contains? (member-as user) :error)))))))))))))

(deftest run-response-agrees-with-stored-run-when-reaped-mid-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card      {card-id :id}      (card nil)
                     :model/CardTest  {eid-0 :entity_id} {:card_id card-id :name "First" :inputs inputs :expectations passing}
                     :model/CardTest  {eid-1 :entity_id} {:card_id card-id :name "Second" :inputs inputs :expectations passing}
                     :model/TestSuite {suite-id :id}     {}]
        (data-testing.test-util/add-members! suite-id [[:card eid-0] [:card eid-1]])
        (let [run-test! (mt/original-fn #'data-testing.runner/run-test!)
              calls     (atom 0)
              reaped    (atom nil)]
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-test! (fn [& args]
                                                                      (when (= 2 (swap! calls inc))
                                                                        (t2/query {:update (t2/table-name :model/TestSuiteRun)
                                                                                   :set    {:last_heartbeat (t/minus (t/offset-date-time) (t/minutes 10))}
                                                                                   :where  [:and [:= :suite_id suite-id] [:= :status "started"]]})
                                                                        (reset! reaped (mapv :id (data-testing.run-tracking/reap-orphaned-suite-runs! 5))))
                                                                      (apply run-test! args))]
            (let [response (mt/user-http-request :crowberto :post 200 (run-path suite-id))
                  stored   (-> (mt/user-http-request :crowberto :get 200 (runs-path suite-id)) :data first)]
              (testing "premise: the reaper timed the run out between its members"
                (is (= [(:id response)] @reaped)))
              (testing "the response and the stored run report the same status and member outcomes"
                (is (= [(:status response) (mapv :status (:members response))]
                       [(:status stored) (mapv :status (:members stored))]))))))))))

(deftest member-exception-before-its-run-is-its-error-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card      {card-id :id}            (card nil)
                     :model/CardTest  {eid-0 :entity_id}       {:card_id card-id :name "First" :inputs inputs :expectations passing}
                     :model/CardTest  {id-1 :id eid-1 :entity_id} {:card_id card-id :name "Second" :inputs inputs :expectations passing}
                     :model/CardTest  {eid-2 :entity_id}       {:card_id card-id :name "Third" :inputs inputs :expectations passing}
                     :model/TestSuite {suite-id :id}           {}]
        (data-testing.test-util/add-members! suite-id [[:card eid-0] [:card eid-1] [:card eid-2]])
        (letfn [(run-and-stored []
                  (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto :post (run-path suite-id))]
                    [status
                     (select-keys body [:status :members])
                     (select-keys (-> (mt/user-http-request :crowberto :get 200 (runs-path suite-id)) :data first)
                                  [:status :members])]))
                (outcome [message]
                  {:status  "failed"
                   :members [{:status "passed"}
                             {:status "error" :error {:message message}}
                             {:status "passed"}]})]
          (testing "control: an exception inside a member's run is that member's error"
            (let [run-test! (mt/original-fn #'data-testing.runner/run-test!)]
              (mt/with-dynamic-fn-redefs [data-testing.runner/run-test! (fn [test-type subject saved-test & more]
                                                                          (if (= id-1 (:id saved-test))
                                                                            (throw (ex-info "inside the run" {}))
                                                                            (apply run-test! test-type subject saved-test more)))]
                (is (=? [200 (outcome "inside the run") (outcome "inside the run")]
                        (run-and-stored))))))
          (testing "an exception in a member's permission check is that member's error"
            (let [answers (mt/original-fn #'data-testing.models/assoc-can-query)]
              (mt/with-dynamic-fn-redefs [data-testing.models/assoc-can-query
                                          (fn [tests & more]
                                            (if (some #(= id-1 (:id %)) tests)
                                              (throw (ex-info "in the permission check" {}))
                                              (apply answers tests more)))]
                (let [[status response stored] (run-and-stored)]
                  (is (=? [200 (outcome "in the permission check")] [status response]))
                  (testing "and the history, whose own check of that member throws too, withholds the error"
                    (is (=? {:status "failed" :members [{:status "passed"} {:status "error"} {:status "passed"}]} stored))
                    (is (not (contains? (second (:members stored)) :error)))))))))))))

(deftest get-one-run-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/TestSuite    {suite-id :id}   {}
                   :model/TestSuite    {other-id :id}   {}
                   :model/TestSuiteRun {run-id :id}     {:suite_id     suite-id
                                                         :initiated_by (mt/user->id :crowberto)
                                                         :status       :failed
                                                         :end_time     (t/instant)
                                                         :members      [{:test_type      :card
                                                                         :test_entity_id (u/generate-nano-id)
                                                                         :position       0
                                                                         :status         :missing}]}
                   :model/TestSuiteRun {other-run :id}  {:suite_id other-id :status :passed :end_time (t/instant)}]
      (let [run-path #(str (runs-path %1) "/" %2)]
        (testing "the run is shown as GET /:id/runs lists it"
          (is (= (first (:data (mt/user-http-request :crowberto :get 200 (runs-path suite-id))))
                 (mt/user-http-request :crowberto :get 200 (run-path suite-id run-id))))
          (is (=? {:id                run-id
                   :suite_id          suite-id
                   :status            "failed"
                   :initiated_by_user {:id (mt/user->id :crowberto)}
                   :members           [{:status "missing" :position 0}]}
                  (mt/user-http-request :crowberto :get 200 (run-path suite-id run-id)))))
        (testing "a run of another suite is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 (run-path suite-id other-run)))))
        (testing "a run that does not exist is a 404"
          (let [no-run (inc (t2/select-one-fn :max-id [:model/TestSuiteRun [[:max :id] :max-id]]))]
            (is (= "Not found."
                   (mt/user-http-request :crowberto :get 404 (run-path suite-id no-run))))))
        (testing "a suite that does not exist is a 404"
          (let [no-suite (inc (t2/select-one-fn :max-id [:model/TestSuite [[:max :id] :max-id]]))]
            (is (= "Not found."
                   (mt/user-http-request :crowberto :get 404 (run-path no-suite run-id))))))
        (testing "a user who cannot enter Data Studio cannot read the run"
          (mt/user-http-request :rasta :get 403 (run-path suite-id run-id)))
        (testing "a user who cannot enter Data Studio gets the same answer for a suite that does not exist"
          (let [no-suite (inc (t2/select-one-fn :max-id [:model/TestSuite [[:max :id] :max-id]]))]
            (mt/user-http-request :rasta :get 403 (run-path no-suite run-id))))
        (testing "a Data Studio user can"
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (is (=? {:id run-id} (mt/user-http-request :lucky :get 200 (run-path suite-id run-id))))))))))

(deftest one-run-withholds-errors-of-deleted-test-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/TestSuite    {suite-id :id} {}
                   :model/TestSuiteRun {run-id :id}   {:suite_id     suite-id
                                                       :initiated_by (mt/user->id :crowberto)
                                                       :status       :failed
                                                       :end_time     (t/instant)
                                                       :members      [{:test_type      :card
                                                                       :test_entity_id (u/generate-nano-id)
                                                                       :position       0
                                                                       :status         :error
                                                                       :error          {:message "SECRET_MARKER"}}]}]
      (let [one-run (mt/user-http-request :crowberto :get 200 (str (runs-path suite-id) "/" run-id))]
        (testing "the error of a member whose test is gone is withheld, even from the admin who started the run"
          (is (=? {:id      run-id
                   :members [{:status "error" :position 0 :error (symbol "nil #_\"key is not present.\"")}]}
                  one-run)))))))
