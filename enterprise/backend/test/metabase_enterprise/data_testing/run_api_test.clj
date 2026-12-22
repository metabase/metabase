(ns metabase-enterprise.data-testing.run-api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models.data-test-run :as data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.revisions.core :as revisions]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; A deftest that lists runs without a test id gives its runs a start date that no other deftest in this namespace
;; uses, and filters the listing on that date, so that the runs of other deftests in the app DB do not match.

(defn- listed-runs
  "The ids and the `total` of the transform test runs that `user` lists with the query parameters `params`."
  [user & params]
  (let [{:keys [data total]} (apply mt/user-http-request user :get 200 "ee/data-test-run" :test-type "transform" params)]
    {:ids (into #{} (map :id) data) :total total}))

(deftest premium-feature-test
  (testing "the endpoint refuses an instance without the feature"
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic}
      (mt/assert-has-premium-feature-error
       "Transforms Testing"
       (mt/user-http-request :crowberto :get 402 "ee/data-test-run" :test-type "transform")))))

(deftest list-runs-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {transform-id :id} {}
                   ;; created when its oldest run starts: a run is listed when it starts no earlier than its test
                   :model/TransformTest {test-id :id}     {:transform_id transform-id
                                                           :created_at   #t "2026-01-01T10:00:00Z"}
                   :model/TransformTest {other-id :id}    {:transform_id transform-id}
                   :model/DataTestRun  {old-id :id}       {:test_type  :transform
                                                           :test_id    test-id
                                                           :status     :passed
                                                           :start_time #t "2026-01-01T10:00:00Z"
                                                           :end_time   #t "2026-01-01T10:00:02Z"}
                   :model/DataTestRun  {failed-id :id}    {:test_type    :transform
                                                           :test_id      test-id
                                                           :initiated_by (mt/user->id :crowberto)
                                                           :status       :failed
                                                           :start_time   #t "2026-02-01T10:00:00Z"
                                                           :end_time     #t "2026-02-01T10:00:02Z"}
                   :model/DataTestRun  {new-id :id}       {:test_type  :transform
                                                           :test_id    test-id
                                                           :status     :passed
                                                           :start_time #t "2026-03-01T10:00:00Z"
                                                           :end_time   #t "2026-03-01T10:00:02Z"}
                   :model/DataTestRun  _                  {:test_type  :transform
                                                           :test_id    other-id
                                                           :status     :error
                                                           :start_time #t "2026-04-01T10:00:00Z"}
                   :model/DataTestRun  _                  {:test_type  :card
                                                           :test_id    test-id
                                                           :status     :error
                                                           :start_time #t "2026-05-01T10:00:00Z"}]
      (let [path "ee/data-test-run"
            get! (fn [& args]
                   (apply mt/user-http-request :crowberto :get 200 path :test-type "transform" :test-id test-id args))]
        (testing "lists the runs of the test, newest first, with who started them and what they ran"
          (is (=? {:data   [{:id new-id :status "passed" :test_type "transform" :test_id test-id :initiated_by_user nil}
                            {:id failed-id :status "failed" :initiated_by_user {:common_name "Crowberto Corv"}}
                            {:id old-id :status "passed"}]
                   :total  3
                   :offset 0}
                  (get!))))
        (testing "pages"
          (is (=? {:data [{:id failed-id}] :total 3 :limit 1 :offset 1}
                  (get! :limit 1 :offset 1))))
        (testing "filters by status"
          (is (=? {:data [{:id failed-id}] :total 1}
                  (get! :statuses "failed"))))
        (testing "filters by start and end time"
          (is (=? {:data [{:id failed-id}] :total 1}
                  (get! :start-time "2026-02-01~2026-02-28")))
          (is (=? {:data [{:id new-id}] :total 1}
                  (get! :end-time "2026-03-01"))))
        (testing "needs a test type"
          (mt/user-http-request :crowberto :get 400 path :test-id test-id))
        (testing "refuses an unknown test type"
          (mt/user-http-request :crowberto :get 400 path :test-type "nonsense"))
        (testing "a card test that does not exist is not found"
          (mt/user-http-request :crowberto :get 404 path :test-type "card" :test-id Integer/MAX_VALUE))
        (testing "refuses users who can't read the test"
          (mt/user-http-request :rasta :get 403 path :test-type "transform" :test-id test-id))
        (testing "a test that does not exist is not found"
          (mt/user-http-request :crowberto :get 404 path :test-type "transform" :test-id Integer/MAX_VALUE))))))

(deftest last-run-is-the-first-listed-run-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {transform-id :id} {}
                   :model/TransformTest {test-id :id}     {:transform_id transform-id
                                                           :created_at   #t "2026-01-01T10:00:00Z"}
                   ;; The run with the higher id started earlier.
                   :model/DataTestRun  {later-start-id :id} {:test_type  :transform
                                                             :test_id    test-id
                                                             :status     :passed
                                                             :start_time #t "2026-03-01T10:00:00Z"}
                   :model/DataTestRun  {higher-id :id}      {:test_type  :transform
                                                             :test_id    test-id
                                                             :status     :passed
                                                             :start_time #t "2026-02-01T10:00:00Z"}
                   ;; Two runs that start at the same instant: the higher id is the newer.
                   :model/TransformTest {tied-test-id :id} {:transform_id transform-id
                                                            :created_at   #t "2026-01-01T10:00:00Z"}
                   :model/DataTestRun  _                   {:test_type  :transform
                                                            :test_id    tied-test-id
                                                            :status     :passed
                                                            :start_time #t "2026-02-01T10:00:00Z"}
                   :model/DataTestRun  {tied-newer-id :id} {:test_type  :transform
                                                            :test_id    tied-test-id
                                                            :status     :failed
                                                            :start_time #t "2026-02-01T10:00:00Z"}]
      (let [last-run-id (fn [id]
                          (-> (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" id)) :last_run :id))
            first-listed-id (fn [id]
                              (-> (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                        :test-type "transform" :test-id id)
                                  :data first :id))]
        (testing "the list shows the run that started last first"
          (is (= [later-start-id higher-id]
                 (->> (mt/user-http-request :crowberto :get 200 "ee/data-test-run" :test-type "transform" :test-id test-id)
                      :data
                      (map :id)))))
        (testing "the last run of a test is the run that started last, not the one with the highest id"
          (is (= later-start-id (last-run-id test-id))))
        (testing "between runs that start at the same instant, the last run is the one with the higher id"
          (is (= tied-newer-id (first-listed-id tied-test-id)))
          (is (= tied-newer-id (last-run-id tied-test-id))))))))

(deftest list-runs-by-type-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {transform-id :id} {}
                   :model/TransformTest {test-id :id}     {:transform_id transform-id
                                                           :created_at   #t "2000-01-01T00:00:00Z"}
                   :model/DataTestRun  {saved-id :id}     {:test_type :transform, :test_id test-id, :status :passed
                                                           :start_time #t "2001-01-01T10:00:00Z"}
                   :model/DataTestRun  _                  {:test_type :transform, :test_id nil, :status :failed
                                                           :start_time #t "2001-01-01T11:00:00Z"}
                   :model/DataTestRun  _                  {:test_type :card, :test_id test-id, :status :failed
                                                           :start_time #t "2001-01-01T12:00:00Z"}]
      (testing "without a test id, the runs of the tests of the type are listed, and no run of a deleted test"
        (is (= {:ids #{saved-id} :total 1}
               (listed-runs :crowberto :start-time "2001-01-01"))))
      (testing "without a test id, the caller needs data studio access"
        (mt/user-http-request :rasta :get 403 "ee/data-test-run" :test-type "transform")))))

(deftest list-runs-of-every-test-type-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (let [created-at #t "2025-01-01T00:00:00Z"]
      (mt/with-temp [:model/Transform     {transform-id :id}      {}
                     :model/TransformTest {transform-test-id :id} {:transform_id transform-id :created_at created-at}
                     :model/Card          {card-id :id}           {}
                     :model/CardTest      {card-test-id :id}      {:card_id card-id :created_at created-at}
                     :model/Segment       {segment-id :id}        (data-testing.test-util/from-google-segment)
                     :model/SegmentTest   {segment-test-id :id}   {:segment_id segment-id :created_at created-at}
                     :model/Measure       {measure-id :id}        (data-testing.test-util/from-google-measure)
                     :model/MeasureTest   {measure-test-id :id}   {:measure_id measure-id :created_at created-at}
                     :model/Card          {model-id :id}          {:type :model}
                     :model/Action        {action-id :id}         {:model_id model-id :type :query}
                     :model/ActionTest    {action-test-id :id}    {:action_id action-id :created_at created-at}]
        (let [type->test-id {:transform transform-test-id
                             :card      card-test-id
                             :segment   segment-test-id
                             :measure   measure-test-id
                             :action    action-test-id}
              listed-ids    (fn [test-type test-id & params]
                              (->> (apply mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                          :test-type (name test-type) :test-id test-id params)
                                   :data
                                   (mapv :id)))]
          (testing "every test type has a test here, so that a new type is not left out of the run history"
            (is (= (set (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
                   (set (keys type->test-id)))))
          (doseq [[test-type test-id] type->test-id]
            (testing test-type
              (let [{run-id :id} (data-testing.run-tracking/start-run! test-type test-id (mt/user->id :crowberto))]
                (try
                  (data-testing.run-tracking/finish-run! run-id :passed)
                  (testing "a recorded run is listed under its test type"
                    (is (= [run-id] (listed-ids test-type test-id)))
                    (is (= [run-id] (listed-ids test-type test-id :statuses "passed")))
                    (is (= [] (listed-ids test-type test-id :statuses "failed"))))
                  (testing "and under no other test type"
                    (doseq [[other-type other-id] (dissoc type->test-id test-type)]
                      (is (= [] (listed-ids other-type other-id)))))
                  (finally
                    (t2/delete! :model/DataTestRun :id run-id)))))))
        (testing "a test type that does not exist is refused"
          (mt/user-http-request :crowberto :get 400 "ee/data-test-run" :test-type "no-such-type"))))))

(deftest runs-outlive-their-test-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {transform-id :id} {}
                   :model/TransformTest {test-id :id}     {:transform_id transform-id
                                                           :created_at   #t "2000-01-01T00:00:00Z"}
                   :model/DataTestRun  {run-id :id}       {:test_type :transform, :test_id test-id, :status :passed
                                                           :start_time #t "2001-01-02T10:00:00Z"}]
      (testing "the run of a test is listed"
        (is (= {:ids #{run-id} :total 1}
               (listed-runs :crowberto :start-time "2001-01-02"))))
      (mt/user-http-request :crowberto :delete 204 (str "ee/transform-test/" test-id))
      (testing "after the test is deleted, the run stays, owned by no test, and is no longer listed"
        (is (t2/exists? :model/DataTestRun :id run-id))
        (is (nil? (t2/select-one-fn :test_id :model/DataTestRun :id run-id)))
        (is (= {:ids #{} :total 0}
               (listed-runs :crowberto :start-time "2001-01-02")))))))

(deftest list-runs-only-of-readable-tests-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {transform-id :id} (data-testing.test-util/id-transform :people)
                   :model/TransformTest {test-id :id}     {:transform_id transform-id
                                                           :created_at   #t "2000-01-01T00:00:00Z"}
                   :model/DataTestRun  {run-id :id}       {:test_type :transform, :test_id test-id, :status :passed
                                                           :start_time #t "2001-01-03T10:00:00Z"}]
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (testing "a data analyst who can read the transform sees the runs of its test"
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                        :perms/create-queries :query-builder}
            (is (= {:ids #{run-id} :total 1}
                   (listed-runs :lucky :start-time "2001-01-03")))))
        (testing "a data analyst who cannot read the transform sees no run of its test"
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                        :perms/view-data      :blocked
                                                                        :perms/create-queries :no}
            (is (= {:ids #{} :total 0}
                   (listed-runs :lucky :start-time "2001-01-03")))
            (testing "and cannot ask for them by test id"
              (mt/user-http-request :lucky :get 403 "ee/data-test-run"
                                    :test-type "transform" :test-id test-id))))))))

(deftest reused-test-id-lists-only-its-own-runs-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform    {hidden-transform :id} (data-testing.test-util/id-transform :people)
                   :model/Transform    {open-transform :id}   (data-testing.test-util/id-transform :venues)
                   :model/TransformTest {old-test-id :id}     {:transform_id hidden-transform
                                                               :created_at   #t "2000-01-01T00:00:00Z"}
                   ;; An explicit start time before the reused test's creation. A default start time is the
                   ;; transaction's now(), which on Postgres equals the default creation time of a test made in the same
                   ;; transaction, and the guard lists a run that starts when its test is created.
                   :model/DataTestRun  {run-id :id}           {:test_type    :transform
                                                               :test_id      old-test-id
                                                               :status       :failed
                                                               :initiated_by (mt/user->id :crowberto)
                                                               :start_time   #t "2001-01-04T10:00:00Z"}]
      (mt/with-data-analyst-role! (mt/user->id :lucky)
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/transforms     :no
                                                                      :perms/view-data      :unrestricted
                                                                      :perms/create-queries :query-builder}
          (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :people) :perms/create-queries :no
            (testing "a data analyst who cannot read a test cannot list its runs"
              (mt/user-http-request :lucky :get 403 "ee/data-test-run" :test-type "transform" :test-id old-test-id))
            (t2/delete! (t2/table-name :model/TransformTest) :id old-test-id)
            (testing "a test row deleted without the model leaves its id on the run"
              (is (= old-test-id (t2/select-one-fn :test_id :model/DataTestRun :id run-id))))
            (t2/insert! (t2/table-name :model/TransformTest) {:id           old-test-id
                                                              :transform_id open-transform
                                                              :name         "reused id"
                                                              :entity_id    "reused_test_id_entity"
                                                              :inputs       "[]"
                                                              :expectations "[]"
                                                              :creator_id   (mt/user->id :lucky)
                                                              :created_at   #t "2001-01-04T11:00:00Z"
                                                              :updated_at   #t "2001-01-04T11:00:00Z"})
            (try
              (testing "the data analyst can read the test that has the reused id"
                (mt/user-http-request :lucky :get 200 (str "ee/transform-test/" old-test-id)))
              (testing "a test with a reused id does not list the runs of the deleted test"
                (is (not (contains? (:ids (listed-runs :lucky :test-id old-test-id)) run-id))))
              (testing "a test with a reused id has no last run from the deleted test"
                (is (nil? (get-in (mt/user-http-request :lucky :get 200 (str "ee/transform-test/" old-test-id))
                                  [:last_run :id]))))
              (finally
                (t2/delete! :model/TransformTest :id old-test-id)))))))))

;; The deftests that run a test run on Postgres only: data tests refuse H2.

(defn- people-query
  "A native query reading `id` and `name` from the people table of the Postgres test data."
  []
  (lib/native-query (mt/metadata-provider) "SELECT id, name FROM public.people"))

(def ^:private people-input
  {:table {:schema "public" :name "people"} :format :sql :sql "SELECT 1 AS id, 'abc' AS name"})

(def ^:private created-before-its-runs
  "A `created_at` before the runs of a deftest's test: the default is the JVM's clock, and a run's start time the app
  DB's."
  #t "2025-01-01T00:00:00Z")

(defn- newest-run
  "The newest run of the `test-type` test `test-id` as `GET /api/ee/data-test-run/:id` returns it."
  [test-type test-id]
  (let [run-id (t2/select-one-fn :id :model/DataTestRun :test_type test-type :test_id test-id {:order-by [[:id :desc]]})]
    (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id))))

(deftest run-stores-what-its-caller-received-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform {transform-id :id}
                     {:source {:type :query :query (people-query)}
                      :target {:type "table" :schema "public" :name "people_summary" :database (mt/id)}}]
        (let [run (fn [expected-status transform-test f]
                    (mt/with-temp [:model/TransformTest {test-id :id} (assoc transform-test
                                                                             :transform_id transform-id
                                                                             :created_at   created-before-its-runs)]
                      (f (mt/user-http-request :crowberto :post expected-status (format "ee/transform-test/%d/run" test-id))
                         (newest-run :transform test-id))))]
          (testing "a passed run stores its result"
            (run 200
                 {:inputs       [people-input]
                  :expectations [{:type :empty :name "one id" :sql "SELECT * FROM public.people_summary WHERE id <> 1"}]}
                 (fn [response run]
                   (is (= "passed" (:status response) (:status run)))
                   (is (= response (:result run))))))
          (testing "a failed run stores each expectation's result with its rows"
            (run 200
                 {:inputs       [people-input]
                  :expectations [{:type :empty :name "no abc" :sql "SELECT * FROM public.people_summary WHERE name = 'abc'"}
                                 {:type    :equals
                                  :name    "rows"
                                  :format  :rows
                                  :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
                                  :rows    [{"id" 2 "name" "def"}]}
                                 {:type :empty :name "broken" :sql "SELECT no_such_column FROM public.people_summary"}]}
                 (fn [response run]
                   (is (= "failed" (:status response) (:status run)))
                   (is (=? [{:name "no abc" :status "failed" :sample [{:id 1 :name "abc"}]}
                            {:name         "rows"
                             :status       "failed"
                             :extra-rows   [{:id 1 :name "abc"}]
                             :missing-rows [{:id 2 :name "def"}]}
                            {:name "broken" :status "error" :error {:message string?}}]
                           (:expectations (:result run))))
                   (is (= response (:result run))))))
          (testing "a run that is refused after it starts stores the message and error code of the refusal"
            (run 422
                 {:inputs       [(assoc people-input :sql "SELECT * FROM no_such_table")]
                  :expectations [{:type :empty :name "never reached" :sql "SELECT * FROM public.people_summary"}]}
                 (fn [response run]
                   (is (= "error" (:status run)))
                   (is (= "transform-test.setup-failed" (:error-code response)))
                   (is (= (select-keys response [:message :error-code]) (:result run))))))
          (testing "a run that ends in an untyped exception stores no result"
            (mt/with-dynamic-fn-redefs [data-testing.executor/table-columns
                                        (fn [& _] (throw (RuntimeException. "Connection reset")))]
              (run 500
                   {:inputs       [people-input]
                    :expectations [{:type :empty :name "never reached" :sql "SELECT * FROM public.people_summary"}]}
                   (fn [_response run]
                     (is (=? {:status "error" :result nil} run)))))))))))

(defn- latest-revision-id
  "The id of the newest Revision of the `model` row `id`."
  [model id]
  (:id (revisions/latest-revision (name model) id)))

(deftest run-names-what-it-tested-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform   {transform-id :id}                   {:source {:type :query :query (people-query)}
                                                                              :target {:type     "table"
                                                                                       :schema   "public"
                                                                                       :name     "people_summary"
                                                                                       :database (mt/id)}}
                     :model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "abc"
                                                                                 :columns      [{:name "id" :cast_type "INTEGER"}
                                                                                                {:name "name" :cast_type "VARCHAR"}]
                                                                                 :fixture_rows [{"id" 1 "name" "abc"}]}]
        (mt/with-model-cleanup [:model/TransformTest]
          ;; Writes through the API, by a user, so that each records a Revision.
          (mt/user-http-request :crowberto :put 200 (str "transform/" transform-id) {:name "People"})
          (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/transform-test"
                                                    {:transform_id transform-id
                                                     :name         "no abc"
                                                     :inputs       [{:table      {:schema "public" :name "people"}
                                                                     :format     "fixture"
                                                                     :fixture_id fixture-eid}]
                                                     :expectations [{:type "empty"
                                                                     :name "no abc"
                                                                     :sql  "SELECT * FROM public.people_summary WHERE name = 'abc'"}]})
                _             (t2/update! :model/TransformTest :id test-id {:created_at created-before-its-runs})
                run-and-read! (fn []
                                (mt/user-http-request :crowberto :post 200 (format "ee/transform-test/%d/run" test-id))
                                (newest-run :transform test-id))
                tested-revisions {:subject_revision_id (latest-revision-id :model/Transform transform-id)
                                  :test_revision_id    (latest-revision-id :model/TransformTest test-id)}
                {run-id :id :as run} (run-and-read!)
                get-run       #(mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id))]
            (testing "a failed run names the Revisions it tested, and nothing changed since"
              (is (some? (:subject_revision_id tested-revisions)))
              (is (some? (:test_revision_id tested-revisions)))
              (is (=? (merge tested-revisions {:status "failed" :subject_changed false :test_changed false})
                      run))
              (testing "and keeps its hashes to itself"
                (is (not-any? #(contains? run %) [:subject_definition_hash :test_definition_hash]))))
            (testing "an edit of the subject's name changes nothing a run reads"
              (mt/user-http-request :crowberto :put 200 (str "transform/" transform-id) {:name "Renamed"})
              (is (=? (merge tested-revisions {:subject_changed false :test_changed false})
                      (get-run))))
            (testing "after the subject's query is edited, the run still names the Revision it tested, and the subject changed"
              (mt/user-http-request :crowberto :put 200 (str "transform/" transform-id)
                                    {:source {:type  "query"
                                              :query (lib/native-query (mt/metadata-provider)
                                                                       "SELECT id, name FROM public.people WHERE id > 0")}})
              (is (not= (:subject_revision_id tested-revisions) (latest-revision-id :model/Transform transform-id)))
              (is (=? (merge tested-revisions {:subject_changed true :test_changed false})
                      (get-run))))
            (testing "after the fixture the test names is edited, the test changed"
              (mt/user-http-request :crowberto :put 200 (str "ee/test-fixture/" fixture-id) {:rows [{"id" 2 "name" "def"}]})
              (is (=? (merge tested-revisions {:subject_changed true :test_changed true})
                      (get-run))))
            (testing "after an edit of the test made without a Revision, a run names no Revision of the test"
              (t2/update! :model/TransformTest :id test-id
                          {:expectations [{:type "empty" :name "no def" :sql "SELECT * FROM public.people_summary WHERE name = 'def'"}]})
              (is (=? {:status              "failed"
                       :subject_revision_id (latest-revision-id :model/Transform transform-id)
                       :test_revision_id    nil
                       :subject_changed     false
                       :test_changed        false}
                      (run-and-read!))))))))))

(deftest run-recorded-before-runs-recorded-what-they-tested-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :created_at   #t "2026-01-01T10:00:00Z"}
                   :model/DataTestRun   {run-id :id}       {:test_type  :transform
                                                            :test_id    test-id
                                                            :status     :failed
                                                            :start_time #t "2026-02-01T10:00:00Z"}]
      (testing "a run that recorded nothing of what it tested reads as not knowing whether it changed"
        (is (=? {:subject_revision_id nil :test_revision_id nil :subject_changed nil :test_changed nil}
                (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id))))))))

(deftest card-test-run-stores-what-its-caller-received-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Card     {card-id :id}  {:dataset_query (people-query)}
                     :model/CardTest {failed-id :id} {:card_id      card-id
                                                      :created_at   created-before-its-runs
                                                      :inputs       [people-input]
                                                      :expectations [{:type :empty
                                                                      :name "no abc"
                                                                      :sql  "SELECT * FROM {{output}} WHERE name = 'abc'"}]}
                     :model/CardTest {error-id :id}  {:card_id      card-id
                                                      :created_at   created-before-its-runs
                                                      :inputs       [(assoc people-input :sql "SELECT * FROM no_such_table")]
                                                      :expectations [{:type :empty
                                                                      :name "never reached"
                                                                      :sql  "SELECT * FROM {{output}}"}]}]
        (testing "a failed run stores its result"
          (let [response (mt/user-http-request :crowberto :post 200 (format "ee/card-test/%d/run" failed-id))]
            (is (=? {:status "failed" :result response :database_id (mt/id)}
                    (newest-run :card failed-id)))))
        (testing "a refused run stores the error code of its own test type"
          (let [response (mt/user-http-request :crowberto :post 422 (format "ee/card-test/%d/run" error-id))]
            (is (= "card-test.setup-failed" (:error-code response)))
            (is (=? {:status "error" :result (select-keys response [:message :error-code])}
                    (newest-run :card error-id)))))))))

(deftest segment-test-run-stores-what-its-caller-received-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {passed-id :id}  {:segment_id   segment-id
                                                          :created_at   created-before-its-runs
                                                          :inputs       data-testing.test-util/google-segment-inputs
                                                          :expectations data-testing.test-util/google-segment-expectations}
                     :model/SegmentTest {error-id :id}   {:segment_id   segment-id
                                                          :created_at   created-before-its-runs
                                                          :inputs       [{:table  {:schema "public" :name "people"}
                                                                          :format :sql
                                                                          :sql    "SELECT * FROM no_such_table"}]
                                                          :expectations data-testing.test-util/google-segment-expectations}]
        (try
          (testing "a passed run stores its result"
            (let [response (mt/user-http-request :crowberto :post 200 (format "ee/segment-test/%d/run" passed-id))]
              (is (=? {:status "passed" :result response}
                      (newest-run :segment passed-id)))))
          (testing "a refused run stores the error code of its own test type"
            (let [response (mt/user-http-request :crowberto :post 422 (format "ee/segment-test/%d/run" error-id))]
              (is (= "segment-test.setup-failed" (:error-code response)))
              (is (=? {:status "error" :result (select-keys response [:message :error-code])}
                      (newest-run :segment error-id)))))
          (finally
            (t2/delete! :model/DataTestRun :test_type "segment" :test_id [:in [passed-id error-id]])))))))

(deftest stored-result-keeps-the-column-names-of-its-rows-test
  (let [row    {"a/b" 1, "a/b/c" "x", "/leading" nil, "with space" true, ":colon" 1.5, "kebab-case" 2, "Mixed.Dot" "y"}
        result {:status       :failed
                :expectations [{:name      "odd names"
                                :type      :empty
                                :status    :failed
                                :columns   (mapv (fn [column-name] {:name column-name :database_type "VARCHAR"})
                                                 (keys row))
                                :sample    [row]
                                :truncated 0}]
                :tables       {"mb_test/1" "PUBLIC.PEOPLE"}}]
    (mt/with-temp [:model/DataTestRun {run-id :id} {:status :failed :result result}]
      (is (= result
             (t2/select-one-fn :result [:model/DataTestRun :result] :id run-id))))))

(deftest get-run-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :created_at   #t "2026-01-01T10:00:00Z"}
                   :model/DataTestRun   {run-id :id}       {:test_type    :transform
                                                            :test_id      test-id
                                                            :initiated_by (mt/user->id :crowberto)
                                                            :status       :failed
                                                            :start_time   #t "2026-02-01T10:00:00Z"
                                                            :end_time     #t "2026-02-01T10:00:02Z"}
                   :model/DataTestRun   {before-id :id}    {:test_type  :transform
                                                            :test_id    test-id
                                                            :status     :failed
                                                            :start_time #t "2025-12-01T10:00:00Z"}
                   :model/DataTestRun   {orphan-id :id}    {:test_type :transform, :test_id nil, :status :failed}]
      (let [path (str "ee/data-test-run/" run-id)]
        (testing "a run that stored no result, as every run did before results were stored, reads back with none"
          (is (=? {:id                run-id
                   :test_type         "transform"
                   :test_id           test-id
                   :status            "failed"
                   :initiated_by_user {:common_name "Crowberto Corv"}
                   :result            nil}
                  (mt/user-http-request :crowberto :get 200 path))))
        (testing "the list and the last run of a test leave the result out"
          (let [listed (-> (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                 :test-type "transform" :test-id test-id)
                           :data
                           first)]
            (is (= run-id (:id listed)))
            (is (not (contains? listed :result))))
          (is (not (contains? (:last_run (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" test-id)))
                              :result))))
        (testing "refuses users who can't read the test"
          (mt/user-http-request :rasta :get 403 path))
        (testing "a run that does not exist is not found"
          (mt/user-http-request :crowberto :get 404 (str "ee/data-test-run/" Integer/MAX_VALUE)))
        (testing "a run that started before its test was created is not found"
          (mt/user-http-request :crowberto :get 404 (str "ee/data-test-run/" before-id)))
        (testing "the run of a deleted test is not found"
          (mt/user-http-request :crowberto :get 404 (str "ee/data-test-run/" orphan-id)))))))

(deftest get-run-result-only-for-its-initiator-and-admins-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (let [result  {:message "The query under test failed to run." :error-code "transform-test.query-failed"}
          run-of  (fn [test-id user]
                    {:test_type    :transform
                     :test_id      test-id
                     :initiated_by (some-> user mt/user->id)
                     :database_id  (mt/id)
                     :status       :error
                     :result       result})
          path    #(str "ee/data-test-run/" %)
          visible {:result result :can_read_result true}
          hidden  {:status "error" :result nil :can_read_result false}]
      (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :people)
                     :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                              :created_at   created-before-its-runs}
                     :model/DataTestRun   {own-id :id}       (run-of test-id :lucky)
                     :model/DataTestRun   {admin-id :id}     (run-of test-id :crowberto)
                     :model/DataTestRun   {nobody-id :id}    (run-of test-id nil)
                     :model/DataTestRun   {no-db-id :id}     (assoc (run-of test-id :lucky) :database_id nil)]
        (testing "an admin gets the stored result of any run"
          (doseq [run-id [own-id admin-id nobody-id]]
            (is (=? visible (mt/user-http-request :crowberto :get 200 (path run-id))))))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "a user who can run the test gets the stored result of a run they started"
            (is (=? visible (mt/user-http-request :lucky :get 200 (path own-id)))))
          (testing "but not of a run someone else started"
            (is (=? hidden (mt/user-http-request :lucky :get 200 (path admin-id))))
            (is (=? hidden (mt/user-http-request :lucky :get 200 (path nobody-id)))))
          (testing "nor of their own run that stored no database"
            (is (=? hidden (mt/user-http-request :lucky :get 200 (path no-db-id))))))))))

(deftest get-run-result-not-for-its-initiator-who-can-no-longer-run-the-test-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Collection  {coll-id :id} {}
                       :model/Card        {card-id :id} {:collection_id coll-id
                                                         :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                          "SELECT ID FROM PUBLIC.PEOPLE")}
                       :model/CardTest    {test-id :id} {:card_id card-id :created_at created-before-its-runs}
                       :model/DataTestRun {run-id :id}  {:test_type    :card
                                                         :test_id      test-id
                                                         :initiated_by (mt/user->id :rasta)
                                                         :database_id  (mt/id)
                                                         :status       :error
                                                         :result       {:message    "The query under test failed to run."
                                                                        :error-code "card-test.query-failed"}}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
          (let [path (str "ee/data-test-run/" run-id)]
            (testing "the user who started the run gets its result while they may run the test"
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder-and-native}
                (is (=? {:can_read_result true :result {:error-code "card-test.query-failed"}}
                        (mt/user-http-request :rasta :get 200 path)))))
            (testing "but not once they can read the test and no longer run it"
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder}
                (is (=? {:can_read_result false :result nil}
                        (mt/user-http-request :rasta :get 200 path)))))
            (testing "and they keep it after the card is archived, which only stops new runs"
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id)
                {:perms/view-data :unrestricted, :perms/create-queries :query-builder-and-native}
                (t2/update! :model/Card :id card-id {:archived true})
                (is (=? {:can_read_result true :result {:error-code "card-test.query-failed"}}
                        (mt/user-http-request :rasta :get 200 path)))))))))))

(deftest get-run-result-of-a-test-naming-a-fixture-only-while-its-initiator-may-read-fixtures-test
  (mt/with-premium-features #{:transforms-testing :advanced-permissions}
    (let [mp           (mt/metadata-provider)
          venues-query (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          result       {:message "The query under test failed to run." :error-code "card-test.query-failed"}
          run-of       (fn [test-id]
                         {:test_type    :card
                          :test_id      test-id
                          :initiated_by (mt/user->id :rasta)
                          :database_id  (mt/id)
                          :status       :error
                          :result       result})
          visible      {:result result :can_read_result true}
          hidden       {:result nil :can_read_result false}]
      (mt/with-temp [:model/Card        {card-id :id}            {:dataset_query venues-query}
                     :model/TestFixture {fixture-eid :entity_id} {}
                     :model/CardTest    {fixture-test-id :id}    {:card_id    card-id
                                                                  :created_at created-before-its-runs
                                                                  :inputs     [{:table      {:schema "PUBLIC"
                                                                                             :name   "PEOPLE"}
                                                                                :format     "fixture"
                                                                                :fixture_id fixture-eid}]}
                     :model/CardTest    {rows-test-id :id}       {:card_id    card-id
                                                                  :created_at created-before-its-runs
                                                                  :inputs     [people-input]}
                     :model/DataTestRun {fixture-run-id :id}     (run-of fixture-test-id)
                     :model/DataTestRun {rows-run-id :id}        (run-of rows-test-id)]
        (let [results (fn []
                        (update-vals {:fixture fixture-run-id :rows rows-run-id}
                                     #(select-keys (mt/user-http-request :rasta :get 200 (str "ee/data-test-run/" %))
                                                   [:result :can_read_result])))]
          (mt/with-data-analyst-role! (mt/user->id :rasta)
            (testing "the user who started the runs gets both results while they may read test fixtures"
              (is (= {:fixture visible :rows visible} (results))))
            (testing "once the instance loses advanced-permissions, only the result of the test that names no fixture"
              (mt/with-premium-features #{:transforms-testing}
                (is (= {:fixture hidden :rows visible} (results))))))
          (testing "once they leave the Data Analysts, only the result of the test that names no fixture"
            (is (= {:fixture hidden :rows visible} (results)))))))))

(deftest unreadable-stored-result-reads-as-none-test
  (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :created_at   created-before-its-runs}
                   :model/DataTestRun   {run-id :id}       {:test_type :transform, :test_id test-id, :status :failed}]
      (doseq [stored ["not json"
                      "{\"bogus\":1}"
                      "{\"status\":1,\"expectations\":[{\"type\":1,\"status\":2}],\"tables\":{}}"]]
        (testing stored
          (t2/update! :data_test_run :id run-id {:result stored})
          (is (=? {:id run-id :status "failed" :result nil :can_read_result true}
                  (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id)))))))))

(deftest stored-result-is-bounded-test
  (let [stored-result #(t2/select-one-fn :result [:model/DataTestRun :result] :id %)]
    (testing "a long string of a result is cut"
      (doseq [[n stored-message] [[1000 (str/join (repeat 1000 "x"))]
                                  [1001 (str (str/join (repeat 997 "x")) "...")]]]
        (mt/with-temp [:model/DataTestRun {run-id :id} {:status :error
                                                        :result {:message    (str/join (repeat n "x"))
                                                                 :error-code "transform-test.query-failed"}}]
          (is (= stored-message (:message (stored-result run-id)))))))
    (testing "the name of an expectation is not cut, since a page finds the expectation in its test by it"
      (let [long-name (str/join (repeat 1500 "n"))
            passed    {:name long-name :type :empty :status :passed}
            result    {:status       :passed
                       :expectations [passed
                                      (assoc passed
                                             :name   "short"
                                             :status :error
                                             :error  {:type :x, :message (str/join (repeat 1500 "m"))})]
                       :tables       {}}]
        (mt/with-temp [:model/DataTestRun {run-id :id} {:status :passed :result result}]
          (is (= [long-name "short"] (mapv :name (:expectations (stored-result run-id)))))
          (is (= (str (str/join (repeat 997 "m")) "...")
                 (get-in (stored-result run-id) [:expectations 1 :error :message]))))))
    (testing "a result that is still too large is stored without its rows, which its expectations count as truncated"
      (let [column-names (mapv #(str "C" %) (range 12))
            columns      (mapv (fn [column-name] {:name column-name :database_type "VARCHAR"}) column-names)
            rows         (fn [n] (vec (repeat n (zipmap column-names (repeat (str/join (repeat 1000 "x")))))))
            equals       {:name            "rows"
                          :type            :equals
                          :status          :failed
                          :columns         columns
                          :row-counts      {:actual 60 :expected 57}
                          :extra-rows      (rows 50)
                          :missing-rows    (rows 50)
                          :cell-mismatches [{:column "C0" :expected "y" :actual "z"}]
                          :truncated       17}
            sample       {:name "none" :type :empty :status :failed :columns columns :sample (rows 2) :truncated 3}
            passed       {:name "passed" :type :empty :status :passed}
            result       {:status :failed :expectations [equals sample passed] :tables {"mb_test_1" "PEOPLE"}}]
        (mt/with-temp [:model/DataTestRun {run-id :id} {:status :failed :result result}]
          (is (= (assoc result :expectations [(assoc equals
                                                     :extra-rows [] :missing-rows [] :cell-mismatches []
                                                     :truncated 117)
                                              (assoc sample :sample [] :truncated 5)
                                              passed])
                 (stored-result run-id))))))
    (testing "the limit is on the length of the JSON, not of the text"
      (let [result      {:status       :failed
                         :expectations [{:name      "n"
                                         :type      :empty
                                         :status    :failed
                                         :columns   [{:name "a\"b" :database_type "INTEGER"}]
                                         :sample    (vec (repeat 30 {"a\"b" 1000}))
                                         :truncated 0}]
                         :tables       {"mb_test_1" "T"}}
            json-length (count (mi/json-in result))
            stored      (fn [limit]
                          (with-redefs [data-testing.models.data-test-run/max-stored-result-length limit]
                            (mt/with-temp [:model/DataTestRun {run-id :id} {:status :failed :result result}]
                              (stored-result run-id))))]
        (is (= result (stored json-length)))
        (is (= (update-in result [:expectations 0] assoc :sample [] :truncated 30)
               (stored (dec json-length))))))
    (testing "a result that is too large without its rows as well is not stored"
      (with-redefs [data-testing.models.data-test-run/max-stored-result-length 10]
        (mt/with-temp [:model/DataTestRun {run-id :id} {:status :error
                                                        :result {:message    "The query under test failed to run."
                                                                 :error-code "transform-test.query-failed"}}]
          (is (nil? (stored-result run-id))))))))

(deftest run-finishes-without-a-result-that-is-not-a-stored-run-result-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}      {:transform_id transform-id}]
    (let [{run-id :id} (data-testing.run-tracking/start-run! :transform test-id)]
      (try
        ;; production builds do not check schemas
        (mu/disable-enforcement
          (data-testing.run-tracking/finish-run! run-id :failed {:bogus 1}))
        (is (=? {:status :failed :end_time some?}
                (t2/select-one :model/DataTestRun :id run-id)))
        ;; the raw column, which the model hides
        (is (nil? (t2/select-one-fn :result :data_test_run :id run-id)))
        (is (not (contains? @@#'data-testing.run-tracking/active-runs run-id)))
        (finally
          (t2/delete! :model/DataTestRun :id run-id))))))

(deftest run-finishes-without-a-result-that-cannot-be-stored-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}      {:transform_id transform-id}]
    (let [{run-id :id}  (data-testing.run-tracking/start-run! :transform test-id)
          finish!       (mt/original-fn #'data-testing.db/finish-started-test-run!)
          result        {:message "The query under test failed to run." :error-code "transform-test.query-failed"}
          logged-finish #(some (fn [{:keys [message]}] (str/includes? (str message) "finished the run without it")) %)]
      (try
        (mt/with-log-messages-for-level [messages [metabase-enterprise.data-testing :trace]]
          (mt/with-dynamic-fn-redefs [data-testing.db/finish-started-test-run! (fn [run-id status result]
                                                                                 (when result
                                                                                   (throw (ex-info "Packet too large" {})))
                                                                                 (finish! run-id status result))]
            (data-testing.run-tracking/finish-run! run-id :failed result))
          (is (=? {:status :failed :end_time some? :result nil}
                  (t2/select-one [:model/DataTestRun :*] :id run-id)))
          (is (logged-finish (messages))))
        (finally
          (t2/delete! :model/DataTestRun :id run-id)))
      (testing "when the write without the result fails too, the run stays started and is not logged as finished"
        (let [{run-id :id} (data-testing.run-tracking/start-run! :transform test-id)]
          (try
            (mt/with-log-messages-for-level [messages [metabase-enterprise.data-testing :trace]]
              (mt/with-dynamic-fn-redefs [data-testing.db/finish-started-test-run! (fn [& _]
                                                                                     (throw (java.sql.SQLException. "Connection refused")))]
                (is (thrown? java.sql.SQLException
                             (data-testing.run-tracking/finish-run! run-id :failed result))))
              (is (=? {:status :started} (t2/select-one :model/DataTestRun :id run-id)))
              (is (not (logged-finish (messages)))))
            (finally
              (t2/delete! :model/DataTestRun :id run-id)))))
      (testing "an interrupt of the write is rethrown, and the run is not finished without its result"
        (let [{run-id :id} (data-testing.run-tracking/start-run! :transform test-id)]
          (try
            (mt/with-dynamic-fn-redefs [data-testing.db/finish-started-test-run! (fn [run-id status result]
                                                                                   (when result
                                                                                     (throw (InterruptedException.)))
                                                                                   (finish! run-id status result))]
              (is (thrown? InterruptedException
                           (data-testing.run-tracking/finish-run! run-id :failed result))))
            (is (=? {:status :started} (t2/select-one :model/DataTestRun :id run-id)))
            (finally
              (t2/delete! :model/DataTestRun :id run-id))))))))

(deftest failed-write-of-a-result-keeps-its-rows-out-of-the-log-test
  (let [row-value "row-value-alice@example.com"
        finish!   (mt/original-fn #'data-testing.db/finish-started-test-run!)]
    (doseq [[what write-throws? result]
            [["the write throws"            true  {:status :failed :expectations [] :tables {"mb_test_1" row-value}}]
             ["the result fails its schema" false {:status :failed :expectations [] :tables {} :extra row-value}]]]
      (testing what
        (mt/with-temp [:model/Transform     {transform-id :id} {}
                       :model/TransformTest {test-id :id}      {:transform_id transform-id}]
          (let [{run-id :id} (data-testing.run-tracking/start-run! :transform test-id)]
            (try
              (mt/with-log-messages-for-level [messages [metabase-enterprise.data-testing :trace]]
                ;; a failed app DB write throws with the statement's parameters, the result among them, in its ex-data
                (mt/with-dynamic-fn-redefs [data-testing.db/finish-started-test-run! (fn [run-id status result]
                                                                                       (when (and write-throws? result)
                                                                                         (throw (ex-info (str "Packet too large: " row-value)
                                                                                                         {:params [result]})))
                                                                                       (finish! run-id status result))]
                  (data-testing.run-tracking/finish-run! run-id :failed result))
                (is (=? {:status :failed :result nil}
                        (t2/select-one [:model/DataTestRun :*] :id run-id)))
                (is (seq (messages)))
                (is (not (str/includes? (pr-str (messages)) row-value))))
              (finally
                (t2/delete! :model/DataTestRun :id run-id)))))))))

(deftest failed-write-of-a-result-does-not-log-a-finish-that-updated-no-run-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}      {:transform_id transform-id}]
    (let [{run-id :id} (data-testing.run-tracking/start-run! :transform test-id)
          finish!      (mt/original-fn #'data-testing.db/finish-started-test-run!)
          result       {:message "The query under test failed to run." :error-code "transform-test.query-failed"}]
      (try
        (mt/with-log-messages-for-level [messages [metabase-enterprise.data-testing :trace]]
          (mt/with-dynamic-fn-redefs [data-testing.db/finish-started-test-run!
                                      (fn [run-id status result]
                                        (when result
                                          ;; the cluster reaper times the run out while the write of its result fails
                                          (t2/update! :model/DataTestRun :id run-id {:status :timeout})
                                          (throw (ex-info "Packet too large" {})))
                                        (finish! run-id status result))]
            (data-testing.run-tracking/finish-run! run-id :failed result))
          (is (=? {:status :timeout :end_time nil}
                  (t2/select-one :model/DataTestRun :id run-id)))
          (is (= []
                 (filterv #(str/includes? % "finished the run without it") (map (comp str :message) (messages))))))
        (finally
          (t2/delete! :model/DataTestRun :id run-id))))))

(deftest run-stores-a-result-with-a-blank-column-name-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform     {transform-id :id :as transform}
                     {:source {:type  :query
                               :query (lib/native-query (mt/metadata-provider) "SELECT * FROM public.people")}
                      :target {:type "table" :schema "public" :name "people_summary" :database (mt/id)}}
                     :model/TransformTest {test-id :id :as transform-test}
                     {:transform_id transform-id
                      :inputs       [people-input]
                      :expectations [{:type :empty
                                      :name "blank column name"
                                      :sql  "SELECT id AS \" \" FROM public.people_summary"}]}]
        (try
          (let [result (mt/with-current-user (mt/user->id :crowberto)
                         ;; production builds do not check the schema of what an expectation reports
                         (mu/disable-enforcement
                           (data-testing.runner/run-test! :transform transform transform-test)))]
            (is (=? {:status :failed :expectations [{:status :failed :columns [{:name " "}]}]}
                    result))
            (is (= result
                   (t2/select-one-fn :result [:model/DataTestRun :result] :test_type :transform :test_id test-id))))
          (finally
            (t2/delete! :model/DataTestRun :test_type :transform :test_id test-id)))))))

(deftest get-run-result-not-for-its-initiator-who-cannot-see-every-row-of-its-database-test
  (data-testing.test-util/with-test-features #{:transforms-testing :sandboxes :advanced-permissions}
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/PermissionsGroup           {group-id :id}     {}
                         :model/PermissionsGroupMembership _                  {:group_id group-id :user_id (mt/user->id :rasta)}
                         :model/Database                   {other-db-id :id}  {:engine :h2}
                         :model/Collection                 {coll-id :id}      {}
                         :model/Card                       {card-id :id}      {:collection_id coll-id
                                                                               :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :checkins)))}
                         :model/CardTest                   {test-id :id}      {:card_id card-id :created_at created-before-its-runs}
                         :model/DataTestRun                {run-id :id}       {:test_type    :card
                                                                               :test_id      test-id
                                                                               :initiated_by (mt/user->id :rasta)
                                                                               :database_id  (mt/id)
                                                                               :status       :error
                                                                               :result       {:message "x" :error-code "card-test.query-failed"}}
                         :model/DataTestRun                {other-run-id :id} {:test_type    :card
                                                                               :test_id      test-id
                                                                               :initiated_by (mt/user->id :rasta)
                                                                               :database_id  other-db-id
                                                                               :status       :error
                                                                               :result       {:message "x" :error-code "card-test.query-failed"}}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
            (doseq [group [(perms-group/all-users) group-id]]
              (perms/set-database-permission! group other-db-id :perms/view-data :blocked))
            (perms.tu/with-db-perms-for-group! group-id (mt/id) {:perms/view-data :unrestricted :perms/create-queries :query-builder-and-native}
              (let [get-run #(mt/user-http-request :rasta :get 200 (str "ee/data-test-run/" %))
                    hidden  {:can_read_result false :result nil}]
                (testing "the initiator reads the result of a run of a database they see every row of"
                  (is (=? {:can_read_result true} (get-run run-id))))
                (testing "but not of a run of a database they are blocked on, though they can query the test's card"
                  (is (=? hidden (get-run other-run-id))))
                (testing "nor once they are sandboxed on the run's database"
                  (mt/with-temp [:model/Sandbox _ {:group_id group-id :table_id (mt/id :venues)}]
                    (is (=? hidden (get-run run-id)))))
                (testing "nor once their connection to the run's database is impersonated"
                  (mt/with-temp [:model/ConnectionImpersonation _ {:db_id (mt/id) :group_id group-id :attribute "role"}]
                    (is (=? hidden (get-run run-id)))))))))))))

(defn- record-run!
  "Insert a failed run of the `test-type` test `saved-test` as an admin's run records one, and return its id."
  [test-type subject saved-test]
  (let [tested (mt/with-current-user (mt/user->id :crowberto)
                 (#'data-testing.runner/tested test-type subject saved-test
                                               (data-testing.fixture/fixtures-by-entity-id [(:inputs saved-test)])))
        run    (data-testing.db/insert-test-run! test-type (:id saved-test) (mt/user->id :crowberto) nil tested)]
    (t2/update! :model/DataTestRun :id (:id run) {:status :failed})
    (:id run)))

(deftest run-hides-whether-a-fixture-changed-from-users-who-may-not-read-it-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card        {card-id :id}                      {:dataset_query (data-testing.test-util/table-query :venues)}
                   :model/TestFixture {fixture-id :id fixture-eid :entity_id}
                   {:columns      [{:name "id" :cast_type "INTEGER"}]
                    :fixture_rows [{"id" 1}]}
                   :model/CardTest    {test-id :id :as card-test}        {:card_id      card-id
                                                                          :created_at   created-before-its-runs
                                                                          :inputs       [{:table      {:schema "PUBLIC" :name "VENUES"}
                                                                                          :format     "fixture"
                                                                                          :fixture_id fixture-eid}]
                                                                          :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
      (let [run-id  (record-run! :card (t2/select-one :model/Card :id card-id) card-test)
            get-run (fn [user] (mt/user-http-request user :get 200 (str "ee/data-test-run/" run-id)))]
        (testing "the user reads the test and may not read its fixture"
          (mt/user-http-request :rasta :get 200 (str "ee/card-test/" test-id))
          (mt/user-http-request :rasta :get 403 (str "ee/test-fixture/" fixture-id)))
        (testing "before the fixture changes, a user who may read fixtures is told that the test is unchanged"
          (is (=? {:test_changed false} (get-run :crowberto))))
        (testing "a user who may not read fixtures is told nothing, before the change as after it, so that the answer
                  itself does not change"
          (is (=? {:test_changed nil} (get-run :rasta))))
        (t2/update! :model/TestFixture :id fixture-id {:fixture_rows [{"id" 2}]})
        (testing "once the fixture changes, a user who may read fixtures is told that the test changed"
          (is (=? {:test_changed true} (get-run :crowberto))))
        (testing "a user who may not read fixtures is still told nothing"
          (is (=? {:test_changed nil} (get-run :rasta))))))))

(deftest run-hides-the-revision-of-a-subject-the-user-may-not-read-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {open-id :id}   {}
                     :model/Collection {closed-id :id} {}
                     :model/Card       {a-id :id :as a} {:collection_id closed-id :dataset_query (mt/native-query {:query "SELECT 'a'"})}
                     :model/Card       {b-id :id}       {:collection_id open-id :dataset_query (mt/native-query {:query "SELECT 'b'"})}
                     :model/CardTest   {test-id :id :as card-test}
                     {:card_id a-id :created_at created-before-its-runs :inputs []
                      :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) open-id)
        (revisions.tu/push-revision! {:object a :entity :model/Card :id a-id :user-id (mt/user->id :crowberto) :is-creation? true})
        (let [run-id          (record-run! :card a card-test)
              a-revision-id   (latest-revision-id :model/Card a-id)
              get-run         (fn [user] (mt/user-http-request user :get 200 (str "ee/data-test-run/" run-id)))
              card-status     (fn [user] (:status (mt/user-http-request-full-response user :get (str "card/" a-id))))]
          (testing "the run records the Revision of the card it tested"
            (is (some? a-revision-id))
            (is (= a-revision-id (:subject_revision_id (get-run :crowberto)))))
          (t2/update! :model/CardTest :id test-id {:card_id b-id})
          (testing "the user may not read the card the Revision belongs to, and an admin may"
            (is (= 403 (card-status :rasta)))
            (is (= 200 (card-status :crowberto))))
          (testing "an admin is told the Revision that the run tested"
            (is (= a-revision-id (:subject_revision_id (get-run :crowberto)))))
          (testing "a user who may not read the Revision is not told its id, or whether the subject changed"
            (is (=? {:subject_revision_id nil :subject_changed nil} (get-run :rasta)))))))))

(deftest run-of-a-subject-stored-in-legacy-mbql-names-its-revision-and-reads-unchanged-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (let [filtered     (fn [] {:database (mt/id)
                               :type     "query"
                               :query    {:source-table (mt/id :venues)
                                          :filter       [:= [:field (mt/id :venues :price) nil] 1]}})
          ;; a read gives the aggregation and its ref in the order-by one new uuid each
          sorted-count (fn [] {:database (mt/id)
                               :type     "query"
                               :query    {:source-table (mt/id :venues)
                                          :aggregation  [[:count]]
                                          :breakout     [[:field (mt/id :venues :price) nil]]
                                          :order-by     [[:desc [:aggregation 0]]]}})
          detail-of   (fn [legacy-query]
                        (mt/with-temp [:model/Card     {card-id :id}  {:dataset_query (lib/filter (data-testing.test-util/table-query :venues)
                                                                                                  (lib/= (lib.metadata/field (mt/metadata-provider)
                                                                                                                             (mt/id :venues :price))
                                                                                                         1))}
                                       :model/CardTest card-test
                                       {:card_id card-id :created_at created-before-its-runs :inputs []
                                        :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
                          (when legacy-query
                            (t2/update! (t2/table-name :model/Card) {:id card-id} {:dataset_query (json/encode (legacy-query))}))
                          (let [snapshot (cond-> (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                           legacy-query (assoc :dataset_query (legacy-query)))]
                            (t2/insert! :model/Revision {:model "Card" :model_id card-id :user_id (mt/user->id :crowberto)
                                                         :object snapshot :is_creation true}))
                          (let [run-id (record-run! :card (t2/select-one :model/Card :id card-id) card-test)]
                            {:revision-id (latest-revision-id :model/Card card-id)
                             :detail      (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id))})))]
      (testing "a card stored in MBQL 5 records its Revision and reads as unchanged"
        (let [{:keys [revision-id detail]} (detail-of nil)]
          (is (some? revision-id))
          (is (=? {:subject_revision_id revision-id :subject_changed false} detail))))
      (testing "a card stored in legacy MBQL records its Revision and reads as unchanged"
        (let [{:keys [revision-id detail]} (detail-of filtered)]
          (is (some? revision-id))
          (is (=? {:subject_revision_id revision-id :subject_changed false} detail))))
      (testing "so does a legacy card sorted by its count, whose order-by refers to the aggregation"
        (let [{:keys [revision-id detail]} (detail-of sorted-count)]
          (is (some? revision-id))
          (is (=? {:subject_revision_id revision-id :subject_changed false} detail)))))))

(deftest run-still-says-that-its-subject-changed-once-the-revision-it-tested-is-pruned-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id :as card} {:dataset_query (mt/native-query {:query "SELECT 0"})}
                   :model/CardTest card-test
                   {:card_id card-id :created_at created-before-its-runs :inputs []
                    :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
      (let [push!   (fn [] (revisions.tu/push-revision! {:object  (t2/select-one :model/Card :id card-id)
                                                         :entity  :model/Card
                                                         :id      card-id
                                                         :user-id (mt/user->id :crowberto)}))
            _       (push!)
            tested  (latest-revision-id :model/Card card-id)
            run-id  (record-run! :card card card-test)
            get-run (fn [] (mt/user-http-request :crowberto :get 200 (str "ee/data-test-run/" run-id)))]
        (doseq [n (range 1 (inc revision/max-revisions))]
          (t2/update! :model/Card :id card-id {:dataset_query (mt/native-query {:query (str "SELECT " n)})})
          (push!))
        (testing "while the Revision exists, an admin is told that the subject changed"
          (is (t2/exists? :model/Revision :id tested))
          (is (=? {:subject_revision_id tested :subject_changed true} (get-run))))
        (testing "once the Revision is pruned, as the server prunes it after a write"
          (revision/settle-revisions! [["Card" card-id]])
          (is (not (t2/exists? :model/Revision :id tested)))
          (testing "an admin is still told the Revision that the run tested, and that the subject changed"
            (is (=? {:subject_revision_id tested :subject_changed true} (get-run)))))))))

(deftest run-does-not-compare-a-subject-the-user-may-not-read-when-it-recorded-no-revision-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {open-id :id}   {}
                     :model/Collection {closed-id :id} {}
                     :model/Card       {a-id :id :as a} {:collection_id closed-id :dataset_query (mt/native-query {:query "SELECT 'a'"})}
                     :model/Card       {b-id :id}       {:collection_id open-id :dataset_query (mt/native-query {:query "SELECT 'b'"})}
                     :model/CardTest   {test-id :id :as card-test}
                     {:card_id a-id :created_at created-before-its-runs :inputs []
                      :expectations [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}]}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) open-id)
        (let [run-id  (record-run! :card a card-test)
              changed (fn [user] (:subject_changed (mt/user-http-request user :get 200 (str "ee/data-test-run/" run-id))))
              _       (t2/update! :model/CardTest :id test-id {:card_id b-id})
              answers (fn [sql]
                        (t2/update! :model/Card :id b-id {:dataset_query (mt/native-query {:query sql})})
                        {:admin (changed :crowberto) :rasta (changed :rasta)})
              guessed (answers "SELECT 'a'")
              other   (answers "SELECT 'b'")]
          (testing "the user may not read the card that the run tested"
            (is (= 403 (:status (mt/user-http-request-full-response :rasta :get (str "card/" a-id))))))
          (testing "an admin is told whether the subject now is what the run tested"
            (is (= [false true] (map :admin [guessed other]))))
          (testing "the user's answer does not tell whether the readable card has the text of the closed one"
            (is (= (:rasta guessed) (:rasta other)))))))))

(deftest analyst-sees-the-flags-of-a-run-after-a-change-that-records-no-revision-test
  (testing "on an instance whose content arrives by import, which records no Revision, a reader of the test still learns
            whether the subject and the test changed"
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id :as card} {:dataset_query (data-testing.test-util/table-query :venues)}
                     :model/CardTest card-test              {:card_id      card-id
                                                             :created_at   created-before-its-runs
                                                             :inputs       []
                                                             :expectations [{:type :empty :name "none" :sql "SELECT 1"}]}]
        (let [run-id  (record-run! :card card card-test)
              get-run #(mt/user-http-request :rasta :get 200 (str "ee/data-test-run/" run-id))]
          (testing "premise: neither the card nor its test has a Revision"
            (is (=? {:subject_revision_id nil :test_revision_id nil} (get-run))))
          (is (=? {:subject_changed false :test_changed false} (get-run)))
          (t2/update! :model/Card :id card-id {:dataset_query (lib/limit (data-testing.test-util/table-query :venues) 1)})
          (is (=? {:subject_changed true :test_changed false} (get-run))))))))

(deftest analyst-gets-no-flag-for-a-transform-moved-from-a-database-they-may-not-query-test
  (testing "a run that recorded the Revision of a transform's source on a database the analyst may not query tells the
            analyst neither the Revision nor whether the transform changed"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :transforms-testing :hosting}
      (let [source (fn [db-id sql] {:type :query :query (lib/native-query (lib-be/application-database-metadata-provider db-id) sql)})]
        (mt/with-temp [:model/Database      {x-db :id} {}
                       :model/Database      {y-db :id} {}
                       :model/Transform     {transform-id :id} {:source (source x-db "SELECT 2")}
                       :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                                :created_at   created-before-its-runs
                                                                :inputs       []
                                                                :expectations [{:type :empty :name "none" :sql "SELECT 1"}]}]
          (revisions.tu/push-revision! {:object       (t2/select-one :model/Transform :id transform-id)
                                        :entity       :model/Transform
                                        :id           transform-id
                                        :user-id      (mt/user->id :crowberto)
                                        :is-creation? true})
          (let [run-id  (record-run! :transform (t2/select-one :model/Transform :id transform-id)
                                     (t2/select-one :model/TransformTest :id test-id))
                get-run (fn [user] (mt/user-http-request user :get 200 (str "ee/data-test-run/" run-id)))]
            (t2/update! :model/Transform :id transform-id {:source (source y-db "SELECT 1")})
            (testing "an admin is told the Revision, and that the transform changed"
              (is (=? {:subject_revision_id pos-int? :subject_changed true} (get-run :crowberto))))
            (mt/with-data-analyst-role! (mt/user->id :rasta)
              (mt/with-restored-data-perms!
                (perms/set-database-permission! (perms-group/all-users) y-db :perms/view-data :unrestricted)
                (perms/set-database-permission! (perms-group/all-users) y-db :perms/create-queries :query-builder-and-native)
                (perms/set-database-permission! (perms-group/all-users) y-db :perms/transforms :yes)
                (perms/set-database-permission! (perms-group/all-users) x-db :perms/create-queries :no)
                (is (=? {:subject_revision_id nil :subject_changed nil} (get-run :rasta)))))))))))
