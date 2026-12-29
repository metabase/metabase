(ns metabase-enterprise.data-testing.measure-api-test
  "`/api/ee/measure-test`."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.audit-app.core :as audit]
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
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/Measure {other-id :id}   (data-testing.test-util/from-google-measure)]
        (mt/with-model-cleanup [:model/MeasureTest]
          (let [measure-table (into {} (t2/select-one [:model/Table :id :db_id :schema]
                                                      :id (t2/select-one-fn :table_id :model/Measure :id measure-id)))
                created (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                              (assoc (body measure-id) :description "abc"))
                path    (str "ee/measure-test/" (:id created))]
            (testing "POST creates the test as the current user"
              (is (=? {:id           pos-int?
                       :entity_id    string?
                       :measure_id   measure-id
                       :creator_id   (mt/user->id :crowberto)
                       :name         "My test"
                       :description  "abc"
                       :inputs       [{:format "rows" :rows [{:id 1 :source "Google"} {:id 2 :source "Twitter"}]}]
                       :expectations data-testing.test-util/google-measure-expectations}
                      created)))
            (testing "POST of another test of the measure with the name is refused with a 400 naming the test"
              (is (= {:message    (format "This measure already has a test named \"My test\", with id %d." (:id created))
                      :error-code "measure-test.duplicate-name"}
                     (mt/user-http-request :crowberto :post 400 "ee/measure-test" (body measure-id)))))
            (testing "GET returns the test with its measure's Table, newest run and whether the user may run it"
              (is (= (assoc created :table measure-table :last_run nil :database_refusal nil :can_run true)
                     (mt/user-http-request :crowberto :get 200 path))))
            (testing "GET / filters by measure, and gives each test the Table of its measure"
              (is (= [[(:id created) measure-table]]
                     (map (juxt :id :table)
                          (mt/user-http-request :crowberto :get 200 "ee/measure-test" :measure-id measure-id))))
              (is (= [] (mt/user-http-request :crowberto :get 200 "ee/measure-test" :measure-id other-id)))
              (is (some #{(:id created)} (map :id (mt/user-http-request :crowberto :get 200 "ee/measure-test")))))
            (testing "PUT changes only the given keys"
              (is (=? {:name "Renamed" :description "abc" :measure_id other-id}
                      (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :measure_id other-id}))))
            (testing "DELETE removes the test"
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/MeasureTest :id (:id created))))
              (mt/user-http-request :crowberto :get 404 path))))))))

(deftest put-of-a-name-another-test-of-the-measure-has-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id}         (data-testing.test-util/measure-on (mt/id :people) "A measure")
                   :model/MeasureTest {a :id}                  {:measure_id measure-id :name "A"}
                   :model/MeasureTest {b :id b-eid :entity_id} {:measure_id measure-id :name "B"}]
      (let [refused {:message    (format "This measure already has a test named \"A\", with id %d." a)
                     :error-code "measure-test.duplicate-name"}]
        (testing "a rename onto the name of another test of the measure is refused, by id and by entity id"
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" b) {:name "A"})))
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" b-eid) {:name "A"}))))
        (testing "and the refused requests renamed nothing"
          (is (= "B" (t2/select-one-fn :name :model/MeasureTest :id b))))
        (testing "control: a rename onto a free name is saved"
          (is (=? {:id b :name "C"} (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" b) {:name "C"})))
          (is (= "C" (t2/select-one-fn :name :model/MeasureTest :id b))))))))

(defn- measure-tests-state
  "The id, name and measure of every MeasureTest, to compare before and after a refused request."
  []
  (t2/select-fn-set (juxt :id :name :measure_id) :model/MeasureTest))

(deftest a-test-of-a-missing-measure-is-refused-as-forbidden-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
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
                    (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" test-id) {:measure_id other-id})))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    (body measure-id)]
        (testing "POST refuses a test missing an input, under the measure-test error prefix"
          (let [response (mt/user-http-request :crowberto :post 400 "ee/measure-test" (assoc (body measure-id) :inputs []))]
            (is (= "measure-test.missing-inputs" (:error-code response)))
            (is (= ["public.people"] (:tables response)))))
        (testing "POST refuses an input that lacks a column the measure's query reads, naming the table and the column"
          (is (=? {:error-code "measure-test.missing-input-columns"
                   :columns    {:public.people ["source"]}}
                  (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                        (assoc (body measure-id)
                                               :inputs [(-> (first data-testing.test-util/google-measure-inputs)
                                                            (assoc :columns [{:name "id" :cast_type "INTEGER"}])
                                                            (assoc :rows [{"id" 1} {"id" 2}]))])))))
        (testing "POST refuses a test with no expectations"
          (is (= "measure-test.no-expectations"
                 (:error-code (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                                    (assoc (body measure-id) :expectations []))))))
        (testing "PUT refuses a change that makes the test unrunnable, and keeps the test"
          (is (= "measure-test.missing-inputs"
                 (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/measure-test/" test-id) {:inputs []}))))
          (is (= 1 (count (:inputs (t2/select-one :model/MeasureTest :id test-id))))))))))

(deftest measure-test-of-measure-with-no-definition-is-forbidden-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                   :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                        :inputs       data-testing.test-util/google-measure-inputs
                                                        :expectations data-testing.test-util/google-measure-expectations}]
      (data-testing.test-util/empty-definition! :model/Measure measure-id)
      (let [tests  #(t2/select :model/MeasureTest :measure_id measure-id)
            runs   #(t2/count :model/DataTestRun :test_type "measure" :test_id test-id)
            before (tests)]
        (testing "an admin may not create a test of it, run one, or edit its inputs: its definition names no database"
          (mt/user-http-request :crowberto :post 403 "ee/measure-test" (body measure-id))
          (let [runs-before (runs)]
            (mt/user-http-request :crowberto :post 403 (str "ee/measure-test/" test-id "/run"))
            (is (= runs-before (runs))))
          (mt/user-http-request :crowberto :put 403 (str "ee/measure-test/" test-id)
                                {:inputs [(assoc (first data-testing.test-util/google-measure-inputs) :rows [{"id" 3 "source" "Google"}])]})
          (testing "and the refused requests created and changed no test"
            (is (= before (tests)))))))))

(deftest a-test-of-a-measure-with-no-table-to-read-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Table       {table-id :id}   {:db_id (mt/id) :name "DROPPED" :active true}
                     :model/Measure     {measure-id :id} (data-testing.test-util/measure-on table-id "On a dropped table")
                     :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                          :inputs       data-testing.test-util/google-measure-inputs
                                                          :expectations data-testing.test-util/google-measure-expectations}]
        (mt/with-model-cleanup [:model/DataTestRun]
          (let [path (str "ee/measure-test/" test-id)]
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
                    (is (=? refusal (mt/user-http-request :crowberto :put 422 path {:inputs (data-testing.test-util/changed-inputs data-testing.test-util/google-measure-inputs)})))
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
                      (mt/user-http-request :crowberto :post 422 "ee/measure-test" (body measure-id)))))))))))

(deftest a-revert-cannot-move-a-test-onto-an-archived-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure {archived-id :id} (data-testing.test-util/from-google-measure)
                     :model/Measure {active-id :id}   (data-testing.test-util/from-google-measure)]
        (mt/with-model-cleanup [:model/MeasureTest]
          (let [test-id     (:id (mt/user-http-request :crowberto :post 200 "ee/measure-test" (body archived-id)))
                path        (str "ee/measure-test/" test-id)
                _           (mt/user-http-request :crowberto :put 200 path {:measure_id active-id})
                creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/measure-test/" test-id))
                                 (m/find-first :is_creation)
                                 :id)]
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
              (is (= archived-id (t2/select-one-fn :measure_id :model/MeasureTest :id test-id))))))))))

(deftest reads-need-data-studio-access-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    {:measure_id measure-id}]
          (testing "premise: the user reads the Table of the measure"
            (mt/user-http-request :rasta :get 200 (str "table/" (mt/id :people))))
          (testing "a user who can read the Table but not enter Data Studio can neither list nor read measure tests"
            (mt/user-http-request :rasta :get 403 (str "ee/measure-test/" test-id))
            (mt/user-http-request :rasta :get 403 "ee/measure-test"))
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "a user who can enter Data Studio lists and reads the tests of the measures they can read"
              (is (= test-id (:id (mt/user-http-request :lucky :get 200 (str "ee/measure-test/" test-id)))))
              (is (contains? (set (map :id (mt/user-http-request :lucky :get 200 "ee/measure-test"))) test-id)))))))))

(deftest list-measure-tests-statement-count-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (mt/with-model-cleanup [:model/Measure :model/MeasureTest]
            ;; This fixture has no workspace remappings. Avoid shared cache refills skewing the statement count.
            (binding [ws.remapping/*remapping-store* (ws.remapping/map-store {})]
              (let [add-tests! (fn [n]
                                 (dotimes [_ n]
                                   (let [measure-id (t2/insert-returning-pk! :model/Measure
                                                                             (merge (mt/with-temp-defaults :model/Measure)
                                                                                    (data-testing.test-util/from-google-measure)))]
                                     (t2/insert! :model/MeasureTest (merge (mt/with-temp-defaults :model/MeasureTest)
                                                                           {:measure_id measure-id})))))
                    users      [:crowberto :lucky]
                    statements (fn []
                                 (into {}
                                       (map (fn [user]
                                              [user (t2/with-call-count [call-count]
                                                      (mt/user-http-request user :get 200 "ee/measure-test")
                                                      (call-count))]))
                                       users))
                    _          (add-tests! 2)
                    _          (statements)
                    few        (statements)
                    _          (table-remapping/invalidate-database-ids!)
                    _          (add-tests! 4)
                    many       (statements)]
                (doseq [user users]
                  (testing (str "as " (name user) ", the statements of the list do not grow with its tests")
                    (is (= (few user) (many user)))))))))))))

(deftest run-history-without-a-test-id-lists-measure-test-runs-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (perms.tu/with-no-data-perms-for-all-users!
      (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                    :perms/create-queries :query-builder}
        ;; A run is listed only if it started after its test was created, so the test is dated in the past.
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    {:measure_id measure-id :created_at #t "2025-01-01T00:00:00Z"}]
          (mt/with-model-cleanup [:model/DataTestRun]
            (let [{run-id :id} (data-testing.run-tracking/start-run! :measure test-id)
                  listed       (fn [user & params]
                                 (set (map :id (:data (apply mt/user-http-request user :get 200 "ee/data-test-run"
                                                             :test-type "measure" params)))))]
              (data-testing.run-tracking/finish-run! run-id :passed)
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "control: with the test id, the run is listed"
                  (is (= #{run-id} (listed :lucky :test-id test-id))))
                (testing "without a test id, a data analyst who may read the test sees its run"
                  (is (contains? (listed :lucky) run-id))))
              (testing "without a test id, a user who may read the test but not enter Data Studio is refused"
                (is (= #{run-id} (listed :rasta :test-id test-id)))
                (mt/user-http-request :rasta :get 403 "ee/data-test-run" :test-type "measure")))))))))

(deftest permissions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    (body measure-id)]
          (mt/with-model-cleanup [:model/MeasureTest :model/DataTestRun]
            (let [path (str "ee/measure-test/" test-id)]
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :blocked
                                                                            :perms/create-queries :no}
                (testing "no access to the measure's table: 403 on get"
                  (mt/user-http-request :rasta :get 403 path)))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder-and-native}
                (testing "a user who may read the measure and write native queries: create, but not update or delete"
                  (mt/user-http-request :rasta :post 200 "ee/measure-test"
                                        (assoc (body measure-id) :name (mt/random-name)))
                  (let [before (measure-tests-state)]
                    (mt/user-http-request :rasta :put 403 path {:name "nope"})
                    (mt/user-http-request :rasta :delete 403 path)
                    (testing "and the refused requests created, changed and deleted no test"
                      (is (= before (measure-tests-state))))))
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (testing "a data analyst who may edit the measure and write native queries: create and update"
                    (mt/user-http-request :lucky :post 200 "ee/measure-test" (assoc (body measure-id) :name (mt/random-name)))
                    (is (=? {:name "renamed"} (mt/user-http-request :lucky :put 200 path {:name "renamed"}))))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder}
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (testing "no native queries on the measure's database: 403 on create and on run"
                    (let [before (measure-tests-state)]
                      (mt/user-http-request :lucky :post 403 "ee/measure-test" (body measure-id))
                      (is (= before (measure-tests-state))))
                    (let [runs   #(t2/count :model/DataTestRun :test_type "measure" :test_id test-id)
                          before (runs)]
                      (mt/user-http-request :lucky :post 403 (str path "/run"))
                      (is (= before (runs))))
                    (is (= test-id (:id (mt/user-http-request :lucky :get 200 path))))))))))))))

(defn- metric-measure
  "A measure on the people table whose one aggregation is the metric card `card-id`."
  [card-id]
  ;; The measure schema refuses a metric, so no user could save this; `mt/with-temp` writes it past that check. The test
  ;; needs a user with native queries on the measure's Database who may not run the measure, and no definition that
  ;; the schema accepts was found that denies such a user.
  (let [mp (mt/metadata-provider)]
    {:name       "Metric measure"
     :table_id   (mt/id :people)
     :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                     (lib/aggregate (lib.metadata/metric mp card-id)))}))

(deftest a-run-needs-permission-to-run-the-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features (conj data-testing.test-util/data-analyst-features :advanced-permissions)
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Collection  {coll-id :id}    {:name "Metrics"}
                       :model/Card        {card-id :id}    {:type          :metric
                                                            :collection_id coll-id
                                                            :dataset_query (let [mp (mt/metadata-provider)]
                                                                             (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                                                                 (lib/aggregate (lib/count))))}
                       :model/Measure     {measure-id :id} (metric-measure card-id)
                       :model/MeasureTest {test-id :id}    (assoc (body measure-id)
                                                                  :expectations [{:type "empty" :name "two"
                                                                                  :sql  "SELECT * FROM {{output}} WHERE result <> 2"}]
                                                                  :created_at #t "2025-01-01T00:00:00Z")]
          (mt/with-model-cleanup [:model/DataTestRun]
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              ;; reading one test needs Data Studio access
              (mt/with-data-analyst-role! (mt/user->id :rasta)
                (let [path (str "ee/measure-test/" test-id)
                      runs #(t2/count :model/DataTestRun :test_type "measure" :test_id test-id)]
                  (testing "control: with the metric's collection readable, the user runs the test"
                    (mt/with-all-users-permission (str "/collection/" coll-id "/read/")
                      (is (true? (:can_run (mt/user-http-request :rasta :get 200 path))))
                      (is (=? {:status "passed"} (mt/user-http-request :rasta :post 200 (str path "/run"))))))
                  (mt/with-non-admin-groups-no-collection-perms coll-id
                    (testing "premise: the user reads the test and may write native queries on the measure's database"
                      (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))
                      (mt/with-current-user (mt/user->id :rasta)
                        (is (false? (boolean (:can_query (t2/hydrate (t2/select-one :model/Measure :id measure-id)
                                                                     :can_query)))))))
                    (testing "a user who reads the test but may not run the measure's definition may not run the test"
                      (is (false? (:can_run (mt/user-http-request :rasta :get 200 path))))
                      (let [before (runs)]
                        (mt/user-http-request :rasta :post 403 (str path "/run"))
                        (is (= before (runs)))))))))))))))

(def ^:private can-run-flags (partial data-testing.test-util/can-run-flags :measure))

(defn- view-data-and
  [create-queries]
  {:perms/view-data :unrestricted :perms/create-queries create-queries})

(deftest can-run-is-false-for-a-user-who-may-not-write-native-queries-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                       :model/MeasureTest {test-id :id}    (body measure-id)
                       :model/MeasureTest _                (body measure-id)]
          (mt/with-model-cleanup [:model/DataTestRun]
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) (view-data-and :query-builder-and-native)
                (testing "a user who may read the measure and write native queries: true, and the run is accepted"
                  (is (= {:get true :list true} (can-run-flags :lucky measure-id test-id)))
                  (is (= [true true] (map :can_run (mt/user-http-request :lucky :get 200 "ee/measure-test"
                                                                         :measure-id measure-id))))
                  (mt/user-http-request :lucky :post 200 (str "ee/measure-test/" test-id "/run"))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) (view-data-and :query-builder)
                (testing "a user who may not write native queries on the database: false, and the run is refused"
                  (is (= {:get false :list false} (can-run-flags :lucky measure-id test-id)))
                  (mt/user-http-request :lucky :post 403 (str "ee/measure-test/" test-id "/run")))))))))))

(defn- fixture-body
  [measure-id fixture-entity-id]
  (assoc (body measure-id)
         :inputs [{:table {:schema "public" :name "people"} :format "fixture" :fixture_id fixture-entity-id}]))

(defn- people-fixture
  [fixture-name]
  (let [{:keys [columns rows]} (first data-testing.test-util/google-measure-inputs)]
    {:name fixture-name :columns columns :fixture_rows rows}))

(defn- listed-can-run-and-statements
  [measure-id]
  (t2/with-call-count [call-count]
    (let [listed (mt/user-http-request :crowberto :get 200 "ee/measure-test" :measure-id measure-id)]
      {:can-run (map :can_run listed) :statements (call-count)})))

(deftest list-endpoint-statements-do-not-grow-with-the-tests-of-a-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {one-test-id :id}       (data-testing.test-util/from-google-measure)
                     :model/Measure     {three-tests-id :id}    (data-testing.test-util/from-google-measure)
                     :model/TestFixture {entity-id-1 :entity_id} (people-fixture "people 1")
                     :model/TestFixture {entity-id-2 :entity_id} (people-fixture "people 2")
                     :model/TestFixture {entity-id-3 :entity_id} (people-fixture "people 3")
                     :model/MeasureTest _                       (fixture-body one-test-id entity-id-1)
                     :model/MeasureTest _                       (fixture-body three-tests-id entity-id-1)
                     :model/MeasureTest _                       (fixture-body three-tests-id entity-id-2)
                     :model/MeasureTest _                       (fixture-body three-tests-id entity-id-3)]
        (listed-can-run-and-statements one-test-id)
        (let [one   (listed-can-run-and-statements one-test-id)
              three (listed-can-run-and-statements three-tests-id)]
          (testing "premise: the lists hold one and three tests, each naming a fixture and each with can_run"
            (is (= [true] (:can-run one)))
            (is (= [true true true] (:can-run three))))
          (testing "the list of a measure with three tests takes as many statements as of a measure with one"
            (is (= (:statements one) (:statements three)))))))))

(deftest can-run-is-false-for-a-test-of-an-archived-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    (body measure-id)]
        (let [path    (str "ee/measure-test/" test-id)
              can-run #(can-run-flags :crowberto measure-id test-id)]
          (mt/with-model-cleanup [:model/DataTestRun]
            (testing "before the measure is archived: true, and the run is accepted"
              (is (= {:get true :list true} (can-run)))
              (mt/user-http-request :crowberto :post 200 (str path "/run")))
            (t2/update! :model/Measure :id measure-id {:archived true})
            (testing "after the measure is archived: the run is refused, and can_run is false"
              (is (=? {:error-code "measure-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 (str path "/run"))))
              (is (= {:get false :list false} (can-run))))))))))

(deftest can-run-is-false-for-a-test-whose-fixture-is-missing-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {measure-id :id}             (data-testing.test-util/from-google-measure)
                     :model/TestFixture {kept-entity-id :entity_id}  (people-fixture "kept people")
                     :model/TestFixture {removed-id        :id
                                         removed-entity-id :entity_id} (people-fixture "removed people")
                     :model/MeasureTest {kept-test-id :id}           (fixture-body measure-id kept-entity-id)
                     :model/MeasureTest {removed-test-id :id}        (fixture-body measure-id removed-entity-id)]
        (t2/delete! :model/TestFixture :id removed-id)
        (mt/with-model-cleanup [:model/DataTestRun]
          (testing "control: a test whose fixture exists: true, and the run is accepted"
            (is (= {:get true :list true} (can-run-flags :crowberto measure-id kept-test-id)))
            (mt/user-http-request :crowberto :post 200 (str "ee/measure-test/" kept-test-id "/run")))
          (testing "a test whose input names a fixture that no longer exists: the run is refused, and can_run is false"
            (is (=? {:error-code "measure-test.missing-fixture"}
                    (mt/user-http-request :crowberto :post 400 (str "ee/measure-test/" removed-test-id "/run"))))
            (is (= {:get false :list false} (can-run-flags :crowberto measure-id removed-test-id)))))))))

(deftest tests-of-an-archived-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/Measure     {active-id :id}  (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                          :inputs       data-testing.test-util/google-measure-inputs
                                                          :expectations data-testing.test-util/google-measure-expectations
                                                          :created_at   #t "2025-01-01T00:00:00Z"}]
        (mt/with-model-cleanup [:model/DataTestRun]
          (let [path      (str "ee/measure-test/" test-id)
                test-name (t2/select-one-fn :name :model/MeasureTest :id test-id)
                listed    (fn [& params]
                            (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 "ee/measure-test" params)))]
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
              (t2/update! :model/MeasureTest :id test-id {:measure_id measure-id})
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/MeasureTest :id test-id))))))))))

(deftest an-edit-of-a-test-of-an-archived-measure-with-no-definition-is-refused-for-no-query-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure     {empty-id :id}  (assoc (data-testing.test-util/from-google-measure) :archived true)
                     :model/MeasureTest {empty-test :id} {:measure_id empty-id}
                     :model/Measure     {intact-id :id} (assoc (data-testing.test-util/from-google-measure) :archived true)
                     :model/MeasureTest {intact-test :id} {:measure_id intact-id}]
        (data-testing.test-util/empty-definition! :model/Measure empty-id)
        (testing "a rename of a test of an archived measure with no definition is refused for having no query"
          (is (=? {:error-code "measure-test.uncompilable-subject"}
                  (mt/user-http-request :crowberto :put 422 (str "ee/measure-test/" empty-test) {:name "Renamed"}))))
        (testing "control: a rename of a test of an archived measure with a definition is refused as archived"
          (is (=? {:error-code "measure-test.archived-subject"}
                  (mt/user-http-request :crowberto :put 422 (str "ee/measure-test/" intact-test) {:name "Renamed"}))))))))

(deftest a-revert-to-a-state-that-an-edit-would-refuse-is-refused-measure-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Measure {subject-id :id} (data-testing.test-util/from-google-measure)]
        ;; Created through the model, which does not validate, so that its creation revision has no inputs. A revision is
        ;; recorded only under a current user.
        (mt/with-model-cleanup [:model/MeasureTest]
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
                          (mt/user-http-request :crowberto :put 400 path {:inputs (data-testing.test-util/changed-inputs data-testing.test-util/google-measure-inputs)}))))
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity "measure-test" :id test-id :revision_id revision-id})
                (is (= "No inputs" (t2/select-one-fn :name :model/MeasureTest :id test-id)))))))))))

(deftest run-saved-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      ;; A run counts as the test's run only if it started after the test was created. The with-temp default for
      ;; `created_at` is the JVM's clock and the run's start time is the app DB's, so the test is dated in the past.
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    (assoc (body measure-id) :created_at #t "2025-01-01T00:00:00Z")]
        (mt/with-model-cleanup [:model/DataTestRun]
          (let [path (str "ee/measure-test/" test-id "/run")]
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
                      (mt/user-http-request :crowberto :post 200 path))))))))))

(deftest now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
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
                (is (re-find #"with an offset" refusal))))))))))

(deftest put-of-only-now-validates-the-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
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
                                                          {:now "2026-10-13T00:00:00Z"})))))))))))

(deftest put-refuses-a-now-without-an-offset-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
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

(deftest a-test-with-an-expectation-that-is-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [call    "CALL data_test_no_such_procedure()"
            calls   (fn [sql]
                      [{:type "empty" :name "calls" :sql sql}])
            refused {:error-code "measure-test.unreadable-statement"
                     :statements ["CALL"]
                     :message    (data-testing.test-util/unreadable-statement-message "expectation \"calls\"" "CALL")}]
        (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
          (mt/with-model-cleanup [:model/MeasureTest :model/DataTestRun]
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/measure-test" (body measure-id))
                  path          (str "ee/measure-test/" test-id)
                  tests-before  (t2/count :model/MeasureTest)]
              (testing "control: a test with an expectation that is a SELECT is saved and runs"
                (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
              (testing "the save refuses an expectation whose SQL is, or holds, such a statement, naming the expectation"
                (is (= refused
                       (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                             (assoc (body measure-id) :expectations (calls call)))))
                (is (= refused
                       (mt/user-http-request :crowberto :post 400 "ee/measure-test"
                                             (assoc (body measure-id)
                                                    :expectations (calls (str "SELECT * FROM {{output}} WHERE 1 = 0; " call))))))
                (is (= tests-before (t2/count :model/MeasureTest))))
              (testing "the run of a stored test with such an expectation is refused, and records no run"
                (mt/with-temp [:model/MeasureTest {calling :id} (assoc (body measure-id) :expectations (calls call))]
                  (let [measure-runs #(t2/count :model/DataTestRun :test_type "measure")
                        runs-before  (measure-runs)]
                    (is (= refused
                           (mt/user-http-request :crowberto :post 400 (format "ee/measure-test/%d/run" calling))))
                    (is (= runs-before (measure-runs)))))))))))))

(deftest a-test-with-input-sql-that-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [one     "SELECT * FROM public.people WHERE source = 'Google' LIMIT 1"
            calling (str one "; CALL data_test_no_such_procedure()")
            refused {:error-code "measure-test.unreadable-statement"
                     :statements ["CALL"]
                     :message    (data-testing.test-util/unreadable-input-statement-message "public.people" "CALL")}]
        (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
          (mt/with-model-cleanup [:model/MeasureTest :model/DataTestRun]
            (let [body          (fn [sql]
                                  (assoc (body measure-id)
                                         :inputs [{:table {:schema "public" :name "people"} :format "sql" :sql sql}]))
                  {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/measure-test" (body one))
                  tests-before  (t2/count :model/MeasureTest)]
              (testing "control: a test whose input is the rows of a SELECT is saved and runs"
                (is (=? {:status "passed"}
                        (mt/user-http-request :crowberto :post 200 (format "ee/measure-test/%d/run" test-id)))))
              (testing "the save refuses an input whose SQL holds such a statement after a SELECT, naming the input"
                (is (= refused (mt/user-http-request :crowberto :post 400 "ee/measure-test" (body calling))))
                (is (= tests-before (t2/count :model/MeasureTest))))
              (testing "the run of a stored test with such an input is refused, and records no run"
                (mt/with-temp [:model/MeasureTest {stored :id} (body calling)]
                  (let [measure-runs #(t2/count :model/DataTestRun :test_type "measure")
                        runs-before  (measure-runs)]
                    (is (= refused
                           (mt/user-http-request :crowberto :post 400 (format "ee/measure-test/%d/run" stored))))
                    (is (= runs-before (measure-runs)))))))))))))

(deftest measure-test-on-audit-database-table-is-forbidden-test
  (mt/test-driver :postgres
    (audit-test/with-audit-db-restoration!
      (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
        (let [view         (t2/select-one :model/Table :db_id audit/audit-db-id {:where [:= [:lower :name] "v_users"]})
              inputs       [{:table {:schema (:schema view) :name (:name view)} :format "sql" :sql "SELECT 1"}]
              expectations [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}]]
          (mt/with-temp [:model/Measure     {measure-id :id}    (data-testing.test-util/from-google-measure)
                         :model/Measure     {audit-measure :id} (data-testing.test-util/measure-on (:id view) "Audit users")
                         :model/MeasureTest {audit-test-id :id} {:measure_id audit-measure :inputs inputs :expectations expectations}]
            (let [test-ids #(t2/select-pks-set :model/MeasureTest)
                  before   (test-ids)]
              (testing "control: an admin may create and run a test of a measure on the test data Database"
                (mt/with-model-cleanup [:model/MeasureTest :model/DataTestRun]
                  (let [created (mt/user-http-request :crowberto :post 200 "ee/measure-test" (body measure-id))]
                    (mt/user-http-request :crowberto :post 200 (str "ee/measure-test/" (:id created) "/run")))))
              (testing "an admin may not create a test of a measure on an audit Database table"
                (mt/user-http-request :crowberto :post 403 "ee/measure-test"
                                      {:measure_id audit-measure :name "Audit" :inputs inputs :expectations expectations})
                (is (= before (test-ids))))
              (testing "an admin may not run a test of an audit Database measure, and the refused run is not recorded"
                (mt/user-http-request :crowberto :post 403 (str "ee/measure-test/" audit-test-id "/run"))
                (is (not (t2/exists? :model/DataTestRun :test_type "measure" :test_id audit-test-id)))))))))))

(deftest measure-test-entity-id-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "GET, PUT and DELETE /api/ee/measure-test/:id accept an entity id"
      (mt/with-temp [:model/Measure     {measure-id :id}                    (data-testing.test-util/measure-on
                                                                             (mt/id :people) "A measure")
                     :model/MeasureTest {test-id :id entity-id :entity_id} {:measure_id measure-id
                                                                            :name       "Entity id test"}]
        (testing "GET"
          (is (=? {:id test-id :name "Entity id test"}
                  (mt/user-http-request :crowberto :get 200 (str "ee/measure-test/" entity-id)))))
        (testing "PUT"
          (is (=? {:id test-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" entity-id)
                                        {:name "Renamed by entity id"}))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "ee/measure-test/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "ee/measure-test/" entity-id))
          (is (not (t2/exists? :model/MeasureTest :id test-id))))))))
