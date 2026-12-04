(ns metabase-enterprise.data-testing.measure-api-test
  "`/api/ee/measure-test`."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- body
  [measure-id]
  {:measure_id   measure-id
   :name         "My test"
   :inputs       data-testing.test-util/google-measure-inputs
   :expectations data-testing.test-util/google-measure-expectations})

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    {:measure_id measure-id}]
        (let [path (str "ee/measure-test/" test-id)]
          (doseq [request [[:get 402 "ee/measure-test"]
                           [:post 402 "ee/measure-test" (body measure-id)]
                           [:get 402 path]
                           [:put 402 path {:name "t"}]
                           [:delete 402 path]
                           [:post 402 (str path "/run")]]]
            (mt/assert-has-premium-feature-error
             "Transforms Testing"
             (apply mt/user-http-request :crowberto request))))))))

(deftest crud-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/Measure {other-id :id}   (data-testing.test-util/from-google-measure)]
      (let [created (mt/user-http-request :crowberto :post 200 "ee/measure-test" (assoc (body measure-id) :description "abc"))
            path    (str "ee/measure-test/" (:id created))]
        (try
          (testing "POST creates the test as the current user"
            (is (=? {:id           pos-int?
                     :entity_id    string?
                     :measure_id   measure-id
                     :creator_id   (mt/user->id :crowberto)
                     :name         "My test"
                     :description  "abc"
                     :inputs       [{:format "rows" :rows [{:ID 1 :SOURCE "Google"} {:ID 2 :SOURCE "Twitter"}]}]
                     :expectations data-testing.test-util/google-measure-expectations}
                    created)))
          (testing "GET returns the test with its newest run"
            (is (= (assoc created :last_run nil) (mt/user-http-request :crowberto :get 200 path))))
          (testing "GET / filters by measure"
            (is (= [(:id created)]
                   (map :id (mt/user-http-request :crowberto :get 200 "ee/measure-test" :measure-id measure-id))))
            (is (= [] (mt/user-http-request :crowberto :get 200 "ee/measure-test" :measure-id other-id)))
            (is (some #{(:id created)} (map :id (mt/user-http-request :crowberto :get 200 "ee/measure-test")))))
          (testing "PUT changes only the given keys"
            (is (=? {:name "Renamed" :description "abc" :measure_id other-id}
                    (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :measure_id other-id}))))
          (testing "DELETE removes the test"
            (mt/user-http-request :crowberto :delete 204 path)
            (is (not (t2/exists? :model/MeasureTest :id (:id created))))
            (mt/user-http-request :crowberto :get 404 path))
          (finally
            (t2/delete! :model/MeasureTest :id (:id created))))))))

(defn- measure-tests-state
  "The id, name and measure of every MeasureTest, to compare before and after a refused request."
  []
  (t2/select-fn-set (juxt :id :name :measure_id) :model/MeasureTest))

(deftest a-test-of-a-missing-measure-is-refused-as-forbidden-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/Measure     {other-id :id}   (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    (body measure-id)]
      (let [missing-id (inc (t2/select-one-fn :max-id [:model/Measure [[:max :id] :max-id]]))
            before     (measure-tests-state)]
        (testing "even for an admin, the permission check refuses a measure that does not exist"
          (mt/user-http-request :crowberto :post 403 "ee/measure-test" (body missing-id))
          (mt/user-http-request :crowberto :put 403 (str "ee/measure-test/" test-id) {:measure_id missing-id}))
        (testing "the refused requests created and changed no test"
          (is (= before (measure-tests-state))))
        (testing "control: moving the test to another existing measure succeeds"
          (is (=? {:measure_id other-id}
                  (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" test-id) {:measure_id other-id}))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    (body measure-id)]
      (testing "POST refuses a test missing an input, under the measure-test error prefix"
        (let [response (mt/user-http-request :crowberto :post 400 "ee/measure-test" (assoc (body measure-id) :inputs []))]
          (is (= "measure-test.missing-inputs" (:error-code response)))
          (is (= ["PUBLIC.PEOPLE"] (:tables response)))))
      (testing "POST refuses an input that lacks a column the measure's query reads, naming the table and the column"
        (is (=? {:error-code "measure-test.missing-input-columns"
                 :columns    {:PUBLIC.PEOPLE ["SOURCE"]}}
                (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                      (assoc (body measure-id)
                                             :inputs [(-> (first data-testing.test-util/google-measure-inputs)
                                                          (assoc :columns [{:name "ID" :cast_type "INTEGER"}])
                                                          (assoc :rows [{"ID" 1} {"ID" 2}]))])))))
      (testing "POST refuses a test with no expectations"
        (is (= "measure-test.no-expectations"
               (:error-code (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                                  (assoc (body measure-id) :expectations []))))))
      (testing "PUT refuses a change that makes the test unrunnable, and keeps the test"
        (is (= "measure-test.missing-inputs"
               (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" test-id) {:inputs []}))))
        (is (= 1 (count (:inputs (t2/select-one :model/MeasureTest :id test-id)))))))))

(deftest a-test-of-a-measure-with-no-definition-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       data-testing.test-util/google-measure-inputs
                                                        :expectations data-testing.test-util/google-measure-expectations}]
      (data-testing.test-util/empty-measure-definition! measure-id)
      (testing "POST refuses a test of a measure with no definition, as one whose query cannot be compiled"
        (is (=? {:error-code "measure-test.uncompilable-subject"}
                (mt/user-http-request :crowberto :post 422 "ee/measure-test" (body measure-id)))))
      (testing "a run of a saved test of it is refused the same way"
        (is (=? {:error-code "measure-test.uncompilable-subject"}
                (mt/user-http-request :crowberto :post 422 (str "ee/measure-test/" test-id "/run")))))
      (testing "an edit of the inputs of a saved test of it is refused the same way, and changes nothing"
        (let [before (t2/select-one :model/MeasureTest :id test-id)]
          (is (=? {:error-code "measure-test.uncompilable-subject"}
                  (mt/user-http-request :crowberto :put 422 (str "ee/measure-test/" test-id)
                                        {:inputs [(assoc (first data-testing.test-util/google-measure-inputs) :rows [{"ID" 3 "SOURCE" "Google"}])]})))
          (is (= before (t2/select-one :model/MeasureTest :id test-id))))))))

(deftest a-test-of-a-measure-with-no-table-to-read-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Table       {table-id :id}   {:db_id (mt/id) :name "DROPPED" :active true}
                   :model/Measure     {measure-id :id} (data-testing.test-util/measure-on table-id "On a dropped table")
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       data-testing.test-util/google-measure-inputs
                                                        :expectations data-testing.test-util/google-measure-expectations}]
      (let [path (str "ee/measure-test/" test-id)]
        (try
          ;; Sync keeps the row of a dropped table and marks it inactive.
          (t2/update! :model/Table :id table-id {:active false})
          (testing "a measure whose table sync has marked inactive"
            (let [refusal {:error-code "measure-test.uncompilable-subject"
                           :message    "The measure's table no longer exists, so there is no query to test."}]
              (testing "POST refuses a test of it"
                (is (=? refusal (mt/user-http-request :crowberto :post 422 "ee/measure-test" (body measure-id)))))
              (testing "a run of a saved test of it is refused the same way"
                (is (=? refusal (mt/user-http-request :crowberto :post 422 (str path "/run")))))
              (testing "an edit of the inputs of a saved test of it is refused the same way, and changes nothing"
                (let [before (t2/select-one :model/MeasureTest :id test-id)]
                  (is (=? refusal (mt/user-http-request :crowberto :put 422 path {:inputs data-testing.test-util/google-measure-inputs})))
                  (is (= before (t2/select-one :model/MeasureTest :id test-id)))))))
          (testing "a measure whose definition names no table"
            ;; A raw write: the model refuses a definition with no source table.
            (t2/query-one {:update (t2/table-name :model/Measure)
                           :set    {:definition (str "{\"lib/type\":\"mbql/query\",\"database\":" (mt/id) ","
                                                     "\"stages\":[{\"lib/type\":\"mbql.stage/native\","
                                                     "\"native\":\"SELECT 1\"}]}")}
                           :where  [:= :id measure-id]})
            (is (=? {:error-code "measure-test.uncompilable-subject"
                     :message    "The measure's definition names no table, so there is no query to test."}
                    (mt/user-http-request :crowberto :post 422 "ee/measure-test" (body measure-id)))))
          (finally
            (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id)))))))

(deftest a-revert-cannot-move-a-test-onto-an-archived-measure-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure {archived-id :id} (data-testing.test-util/from-google-measure)
                   :model/Measure {active-id :id}   (data-testing.test-util/from-google-measure)]
      (let [test-id     (:id (mt/user-http-request :crowberto :post 200 "ee/measure-test" (body archived-id)))
            path        (str "ee/measure-test/" test-id)
            _           (mt/user-http-request :crowberto :put 200 path {:measure_id active-id})
            creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/measure-test/" test-id))
                             (m/find-first :is_creation)
                             :id)]
        (try
          (t2/update! :model/Measure :id archived-id {:archived true})
          (testing "a revert to the revision on the archived measure is refused, and leaves the test where it is"
            (is (pos-int? creation-id))
            (is (=? {:error-code "measure-test.archived-subject"}
                    (mt/user-http-request :crowberto :post 422 "revision/revert"
                                          {:entity "measure-test" :id test-id :revision_id creation-id})))
            (is (= active-id (t2/select-one-fn :measure_id :model/MeasureTest :id test-id))))
          (testing "control: once the measure is restored, the same revert moves the test back"
            (t2/update! :model/Measure :id archived-id {:archived false})
            (mt/user-http-request :crowberto :post 200 "revision/revert"
                                  {:entity "measure-test" :id test-id :revision_id creation-id})
            (is (= archived-id (t2/select-one-fn :measure_id :model/MeasureTest :id test-id))))
          (finally
            (t2/delete! :model/MeasureTest :id test-id)))))))

(deftest list-needs-data-studio-access-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    {:measure_id measure-id}]
          (testing "a user who can read the measure but not enter Data Studio cannot list measure tests"
            (is (= test-id (:id (mt/user-http-request :rasta :get 200 (str "ee/measure-test/" test-id)))))
            (mt/user-http-request :rasta :get 403 "ee/measure-test"))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a user who can enter Data Studio lists the tests of the measures they can read"
              (is (contains? (set (map :id (mt/user-http-request :lucky :get 200 "ee/measure-test"))) test-id)))))))))

(deftest run-history-without-a-test-id-lists-measure-test-runs-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        ;; A run is listed only if it started after its test was created; see `run-saved-test-test`.
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    {:measure_id measure-id :created_at #t "2025-01-01T00:00:00Z"}]
          (let [{run-id :id} (data-testing.run-tracking/start-run! :measure test-id)
                listed       (fn [user & params]
                               (set (map :id (:data (apply mt/user-http-request user :get 200 "ee/data-test-run"
                                                           :test-type "measure" params)))))]
            (try
              (data-testing.run-tracking/finish-run! run-id :passed)
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "control: with the test id, the run is listed"
                  (is (= #{run-id} (listed :lucky :test-id test-id))))
                (testing "without a test id, a data analyst who may read the test sees its run"
                  (is (contains? (listed :lucky) run-id))))
              (testing "without a test id, a user who may read the test but not enter Data Studio is refused"
                (is (= #{run-id} (listed :rasta :test-id test-id)))
                (mt/user-http-request :rasta :get 403 "ee/data-test-run" :test-type "measure"))
              (finally
                (t2/delete! :model/DataTestRun :id run-id)))))))))

(deftest permissions-test
  (mt/with-premium-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    (body measure-id)]
        (let [path (str "ee/measure-test/" test-id)]
          (try
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :blocked
                                                                          :perms/create-queries :no}
              (testing "no access to the measure's table: 403 on get and on run"
                (mt/user-http-request :rasta :get 403 path)
                (mt/user-http-request :rasta :post 403 (str path "/run"))))
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              (testing "a user who may read the measure and write native queries: get and create, but not update or delete"
                (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))
                (let [created (mt/user-http-request :rasta :post 200 "ee/measure-test" (body measure-id))]
                  (t2/delete! :model/MeasureTest :id (:id created)))
                (let [before (measure-tests-state)]
                  (mt/user-http-request :rasta :put 403 path {:name "nope"})
                  (mt/user-http-request :rasta :delete 403 path)
                  (testing "and the refused requests created, changed and deleted no test"
                    (is (= before (measure-tests-state))))))
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "a data analyst who may edit the measure and write native queries: create and update"
                  (let [created (mt/user-http-request :lucky :post 200 "ee/measure-test" (body measure-id))]
                    (t2/delete! :model/MeasureTest :id (:id created)))
                  (is (=? {:name "renamed"} (mt/user-http-request :lucky :put 200 path {:name "renamed"}))))))
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder}
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "no native queries on the measure's database: 403 on create, and the test is readable"
                  (let [before (measure-tests-state)]
                    (mt/user-http-request :lucky :post 403 "ee/measure-test" (body measure-id))
                    (is (= before (measure-tests-state))))
                  (is (= test-id (:id (mt/user-http-request :lucky :get 200 path)))))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id))))))))

(deftest a-run-needs-permission-to-run-the-measure-test
  (mt/with-premium-features (conj data-testing.test-util/data-analyst-features :advanced-permissions)
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    (assoc (body measure-id) :created_at #t "2025-01-01T00:00:00Z")]
        (let [path (str "ee/measure-test/" test-id)]
          (try
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :no}
                (testing "a data analyst who reads the test but may not run the measure's definition may not run the test"
                  (is (= test-id (:id (mt/user-http-request :lucky :get 200 path))))
                  (mt/user-http-request :lucky :post 403 (str path "/run"))
                  (is (not (t2/exists? :model/DataTestRun :test_type "measure" :test_id test-id)))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder-and-native}
                (testing "control: with permission to run the measure, the analyst runs the test"
                  (is (=? {:status "passed"} (mt/user-http-request :lucky :post 200 (str path "/run")))))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id))))))))

(deftest tests-of-an-archived-measure-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/Measure     {active-id :id}  (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       data-testing.test-util/google-measure-inputs
                                                        :expectations data-testing.test-util/google-measure-expectations
                                                        :created_at   #t "2025-01-01T00:00:00Z"}]
      (let [path      (str "ee/measure-test/" test-id)
            run-ids   (atom #{})
            test-name (t2/select-one-fn :name :model/MeasureTest :id test-id)
            listed    (fn [& params]
                        (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 "ee/measure-test" params)))]
        (try
          (t2/update! :model/Measure :id measure-id {:archived true})
          (testing "the list leaves the test out, unless asked to include archived subjects"
            (is (not (contains? (listed) test-id)))
            (is (not (contains? (listed :measure-id measure-id) test-id)))
            (is (contains? (listed :include-archived true) test-id))
            (is (contains? (listed :measure-id measure-id :include-archived true) test-id)))
          (testing "the test is still readable by id"
            (is (=? {:id test-id} (mt/user-http-request :crowberto :get 200 path))))
          (testing "a run is refused, and records no run"
            (is (=? {:error-code "measure-test.archived-subject"}
                    (mt/user-http-request :crowberto :post 422 (str path "/run"))))
            (is (not (t2/exists? :model/DataTestRun :test_type "measure" :test_id test-id))))
          (testing "a new test of the measure is refused"
            (is (=? {:error-code "measure-test.archived-subject"}
                    (mt/user-http-request :crowberto :post 422 "ee/measure-test" (body measure-id)))))
          (testing "an edit that keeps the test on the measure is refused, and changes nothing"
            (is (=? {:error-code "measure-test.archived-subject"}
                    (mt/user-http-request :crowberto :put 422 path {:name "Renamed"})))
            (is (= test-name (t2/select-one-fn :name :model/MeasureTest :id test-id))))
          (testing "after the measure is restored, the test is listed"
            (t2/update! :model/Measure :id measure-id {:archived false})
            (is (contains? (listed) test-id)))
          (testing "moving the test off an archived measure, onto an active one, is allowed"
            (t2/update! :model/Measure :id measure-id {:archived true})
            (is (=? {:measure_id active-id} (mt/user-http-request :crowberto :put 200 path {:measure_id active-id}))))
          (testing "moving the test back onto the archived measure is refused"
            (is (=? {:error-code "measure-test.archived-subject"}
                    (mt/user-http-request :crowberto :put 422 path {:measure_id measure-id}))))
          (testing "a test of an archived measure can be deleted"
            ;; Deleting the test clears `test_id` on its runs, so the cleanup below finds them by id.
            (reset! run-ids (t2/select-pks-set :model/DataTestRun :test_type "measure" :test_id test-id))
            (t2/update! :model/MeasureTest :id test-id {:measure_id measure-id})
            (mt/user-http-request :crowberto :delete 204 path)
            (is (not (t2/exists? :model/MeasureTest :id test-id))))
          (finally
            (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id)
            (when (seq @run-ids)
              (t2/delete! :model/DataTestRun :id [:in @run-ids]))))))))

(deftest an-edit-of-a-test-of-an-archived-measure-with-no-definition-is-refused-for-no-query-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {empty-id :id}  (assoc (data-testing.test-util/from-google-measure) :archived true)
                   :model/MeasureTest {empty-test :id} {:measure_id empty-id}
                   :model/Measure     {intact-id :id} (assoc (data-testing.test-util/from-google-measure) :archived true)
                   :model/MeasureTest {intact-test :id} {:measure_id intact-id}]
      (data-testing.test-util/empty-measure-definition! empty-id)
      (testing "a rename of a test of an archived measure with no definition is refused for having no query"
        (is (=? {:error-code "measure-test.uncompilable-subject"}
                (mt/user-http-request :crowberto :put 422 (str "ee/measure-test/" empty-test) {:name "Renamed"}))))
      (testing "control: a rename of a test of an archived measure with a definition is refused as archived"
        (is (=? {:error-code "measure-test.archived-subject"}
                (mt/user-http-request :crowberto :put 422 (str "ee/measure-test/" intact-test) {:name "Renamed"})))))))

(deftest a-revert-to-a-state-that-an-edit-would-refuse-is-refused-measure-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure {subject-id :id} (data-testing.test-util/from-google-measure)]
      ;; Created through the model, which does not validate, so that its creation revision has no inputs. A revision is
      ;; recorded only under a current user.
      (let [test-id     (mt/with-current-user (mt/user->id :crowberto)
                          (:id (first (data-testing.models.measure-test/create-measure-tests! [{:measure_id   subject-id
                                                                                                :name         "No inputs"
                                                                                                :inputs       []
                                                                                                :expectations (mapv #(update % :type keyword) data-testing.test-util/google-measure-expectations)
                                                                                                :creator_id   (mt/user->id :crowberto)}]))))
            path        (str "ee/measure-test/" test-id)
            creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/measure-test/" test-id))
                             (m/find-first :is_creation)
                             :id)]
        (try
          (is (pos-int? creation-id) "premise: the test has a creation revision")
          (mt/user-http-request :crowberto :put 200 path {:inputs data-testing.test-util/google-measure-inputs})
          (testing "control: an edit back to no inputs is refused"
            (is (=? {:error-code "measure-test.missing-inputs"}
                    (mt/user-http-request :crowberto :put 400 path {:inputs []}))))
          (testing "a revert to the creation revision is refused the same way, and leaves the inputs"
            (is (=? {:error-code "measure-test.missing-inputs"}
                    (mt/user-http-request :crowberto :post 400 "revision/revert"
                                          {:entity "measure-test" :id test-id :revision_id creation-id})))
            (is (= 1 (count (:inputs (t2/select-one :model/MeasureTest :id test-id))))))
          (testing "a revert of the name alone is not validated, so it succeeds where an edit of the inputs is refused"
            (let [revision-id (-> (mt/user-http-request :crowberto :get 200 (str "revision/measure-test/" test-id))
                                  first
                                  :id)]
              (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
              ;; The measure now reads a column that the inputs lack.
              (t2/update! :model/Measure :id subject-id
                          {:definition (let [mp (mt/metadata-provider)]
                                         (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                             (lib/aggregate (lib/count-where (lib/= (lib.metadata/field mp (mt/id :people :name)) "abc")))))})
              (testing "premise: an edit of the inputs is refused"
                (is (=? {:error-code "measure-test.missing-input-columns"}
                        (mt/user-http-request :crowberto :put 400 path {:inputs data-testing.test-util/google-measure-inputs}))))
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "measure-test" :id test-id :revision_id revision-id})
              (is (= "No inputs" (t2/select-one-fn :name :model/MeasureTest :id test-id)))))
          (finally
            (t2/delete! :model/MeasureTest :id test-id)))))))

(deftest run-saved-test-test
  (mt/with-premium-features #{:transforms-testing}
    ;; A run counts as the test's run only if it started after the test was created. The with-temp default for
    ;; `created_at` is the JVM's clock and the run's start time is the app DB's, so the test is dated in the past.
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    (assoc (body measure-id) :created_at #t "2025-01-01T00:00:00Z")]
      (let [path (str "ee/measure-test/" test-id "/run")]
        (try
          (testing "a run of a test whose expectation holds passes, and reports the expectation"
            (is (=? {:status       "passed"
                     :expectations [{:name "one person from Google" :status "passed"}]}
                    (mt/user-http-request :crowberto :post 200 path))))
          (testing "control: the same run with an expectation that does not hold (the measure counts 1, not 2) fails"
            (t2/update! :model/MeasureTest :id test-id
                        {:expectations [{:type "empty"
                                         :name "two people from Google"
                                         :sql  "SELECT * FROM {{output}} WHERE result <> 2"}]})
            (is (=? {:status       "failed"
                     :expectations [{:name "two people from Google" :status "failed"}]}
                    (mt/user-http-request :crowberto :post 200 path))))
          (finally
            (t2/delete! :model/DataTestRun :test_type "measure" :test_id test-id)))))))

(deftest now-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
      (mt/with-model-cleanup [:model/MeasureTest]
        (let [created (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                            (assoc (body measure-id) :now "2026-10-13T09:00:00+09:00"))
              path    (str "ee/measure-test/" (:id created))]
          (testing "POST saves `now` as the moment it names"
            (is (= (t/instant "2026-10-13T00:00:00Z") (t/instant (:now created))))
            (is (= (t/instant "2026-10-13T00:00:00Z")
                   (t/instant (:now (mt/user-http-request :crowberto :get 200 path))))))
          (testing "PUT with a null `now` returns the test to the real clock"
            (is (=? {:now nil} (mt/user-http-request :crowberto :put 200 path {:now nil}))))
          (testing "a date-time without an offset is refused, since it names no moment, and only for that"
            (let [[refusal & more] (-> (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                                             (assoc (body measure-id) :now "2026-10-13T00:00:00"))
                                       (get-in [:specific-errors :now])
                                       vec)]
              (is (empty? more))
              (is (re-find #"with an offset" refusal)))))))))

(deftest put-of-only-now-validates-the-test-test
  (mt/with-premium-features #{:transforms-testing}
    (let [runnable (select-keys (body nil) [:inputs :expectations])]
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {bad-id :id}     (assoc runnable :measure_id measure-id)
                     :model/MeasureTest {good-id :id}    (assoc runnable :measure_id measure-id)]
        ;; The API refuses to save a test that could not run, so the app DB is written directly.
        (t2/update! :model/MeasureTest :id bad-id {:inputs []})
        (testing "control: a PUT of only the name is not validated, so it succeeds on the test that could not run"
          (is (=? {:name "Renamed"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" bad-id) {:name "Renamed"}))))
        (testing "a PUT of only `now` on the test that could not run is refused, and `now` is not saved"
          (is (= "measure-test.missing-inputs"
                 (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" bad-id)
                                                    {:now "2026-10-13T00:00:00Z"}))))
          (is (nil? (t2/select-one-fn :now :model/MeasureTest :id bad-id))))
        (testing "control: the same PUT on a test that can run saves `now`"
          (is (= (t/instant "2026-10-13T00:00:00Z")
                 (t/instant (:now (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" good-id)
                                                        {:now "2026-10-13T00:00:00Z"}))))))))))

(deftest put-refuses-a-now-without-an-offset-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       data-testing.test-util/google-measure-inputs
                                                        :expectations data-testing.test-util/google-measure-expectations
                                                        :now          (t/offset-date-time "2026-10-13T00:00:00Z")}]
      (testing "a PUT of only a date-time without an offset is refused, and only for that"
        (let [[refusal & more] (-> (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" test-id)
                                                         {:now "2030-01-01T00:00:00"})
                                   (get-in [:specific-errors :now])
                                   vec)]
          (is (empty? more))
          (is (re-find #"with an offset" refusal))))
      (testing "the saved `now` is unchanged"
        (is (= (t/instant "2026-10-13T00:00:00Z")
               (some-> (t2/select-one-fn :now :model/MeasureTest :id test-id) t/instant)))))))
