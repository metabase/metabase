(ns metabase-enterprise.data-testing.writable-connection-test
  "A test of any subject is refused, at save and at run, on a database with no writable connection."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.test :as met]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private people-inputs
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "name" "abc"}]}])

(defn- subjects
  "Per test type: the subject model and its instance, the test model, the test's subject key, and the inputs and
  expectations of a test that the validator accepts."
  []
  {"card"      {:subject-model :model/Card
                :subject       {:name          "People"
                                :dataset_query (lib/native-query (mt/metadata-provider)
                                                                 "SELECT id, name FROM public.people")}
                :test-model    :model/CardTest
                :subject-key   :card_id
                :inputs        people-inputs
                :expectations  [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE id <> 1"}]}
   "transform" {:subject-model :model/Transform
                :subject       {:source {:type  :query
                                         :query (lib/native-query (mt/metadata-provider)
                                                                  "SELECT id, name FROM public.people")}
                                :target {:type "table" :schema "public" :name "people_summary" :database (mt/id)}}
                :test-model    :model/TransformTest
                :subject-key   :transform_id
                :inputs        people-inputs
                :expectations  [{:type "empty" :name "no rows"
                                 :sql  "SELECT * FROM public.people_summary WHERE id IS NULL"}]}
   "segment"   {:subject-model :model/Segment
                :subject       (data-testing.test-util/from-google-segment)
                :test-model    :model/SegmentTest
                :subject-key   :segment_id
                :inputs        data-testing.test-util/google-segment-inputs
                :expectations  data-testing.test-util/google-segment-expectations}
   "measure"   {:subject-model :model/Measure
                :subject       (data-testing.test-util/from-google-measure)
                :test-model    :model/MeasureTest
                :subject-key   :measure_id
                :inputs        data-testing.test-util/google-measure-inputs
                :expectations  data-testing.test-util/google-measure-expectations}})

(def ^:private features
  #{:transforms-basic :transforms-testing})

(deftest a-test-is-refused-on-a-database-without-a-writable-connection-test
  (mt/test-driver :postgres
    (mt/with-premium-features (conj features :writable-connection)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (testing "premise: no writable connection is configured on the database"
          (is (nil? (:write_data_details (t2/select-one :model/Database :id (mt/id))))))
        (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
          (testing test-type
            (mt/with-temp [subject-model {subject-id :id} subject]
              (let [body {subject-key subject-id :name "My test" :inputs inputs :expectations expectations}
                    path (str "ee/" test-type "-test")
                    code (str test-type "-test.shared-write-login")]
                (testing "saving a test is refused, and nothing is saved"
                  (is (=? {:error-code code} (mt/user-http-request :crowberto :post 422 path body)))
                  (is (not (t2/exists? test-model subject-key subject-id))))
                (testing "a run of a test saved earlier is refused, and no run is recorded"
                  (mt/with-temp [test-model {test-id :id} body]
                    (is (=? {:error-code code}
                            (mt/user-http-request :crowberto :post 422 (str path "/" test-id "/run"))))
                    (is (not (t2/exists? :model/DataTestRun :test_type test-type :test_id test-id)))))))))))))

(deftest a-test-is-refused-where-the-writable-connection-feature-is-missing-test
  (testing "a writable connection that is saved on the database, on an instance without the feature, does not count"
    (mt/test-driver :postgres
      (data-testing.test-util/do-with-writable-connection!
       (fn []
         (mt/with-premium-features features
           (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
             (testing "premise: a writable connection is saved on the database, and the feature is off"
               (is (some? (:write_data_details (t2/select-one :model/Database :id (mt/id)))))
               (is (not (premium-features/has-feature? :writable-connection))))
             (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
               (testing test-type
                 (mt/with-temp [subject-model {subject-id :id} subject]
                   (is (=? {:error-code (str test-type "-test.shared-write-login")}
                           (mt/user-http-request :crowberto :post 422 (str "ee/" test-type "-test")
                                                 {subject-key   subject-id
                                                  :name         "My test"
                                                  :inputs       inputs
                                                  :expectations expectations})))
                   (is (not (t2/exists? test-model subject-key subject-id)))))))))))))

(deftest a-test-is-saved-and-run-on-a-database-with-a-writable-connection-test
  (testing "control: with a writable connection configured, even one with the default connection's own details, a test is saved and its run passes"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features features
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
            (testing test-type
              (mt/with-temp [subject-model {subject-id :id} subject]
                (let [path          (str "ee/" test-type "-test")
                      {test-id :id} (mt/user-http-request :crowberto :post 200 path
                                                          {subject-key   subject-id
                                                           :name         "My test"
                                                           :inputs       inputs
                                                           :expectations expectations})]
                  (try
                    (is (=? {:status "passed"}
                            (mt/user-http-request :crowberto :post 200 (str path "/" test-id "/run"))))
                    (finally
                      (t2/delete! :model/DataTestRun :test_type test-type :test_id test-id)
                      (t2/delete! test-model :id test-id))))))))))))

(deftest a-routed-user-s-test-is-refused-test
  (testing "a user whom database routing sends to a destination may not save or run a test, whatever the router's writable connection"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features (conj features :database-routing)
        (mt/with-temp [:model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}
                       :model/Database       _             {:engine             :postgres
                                                            :name               "data-test-destination"
                                                            :details            (:details (mt/db))
                                                            :router_database_id (mt/id)}
                       :model/Card           {card-id :id} (get-in (subjects) ["card" :subject])
                       :model/TestSuite      {suite-id :id} {}]
          (let [{:keys [inputs expectations]} (get (subjects) "card")
                body {:card_id card-id :name "My test" :inputs inputs :expectations expectations}]
            (testing "premise: the router has a writable connection"
              (is (some? (:write_data_details (t2/select-one :model/Database :id (mt/id))))))
            (testing "control: an admin with no routing attribute reaches the router itself, and saves the test"
              (let [{test-id :id eid :entity_id} (mt/user-http-request :crowberto :post 200 "ee/card-test" body)]
                (data-testing.test-util/add-members! suite-id [[:card eid]])
                (testing "a routed admin's run of that test is refused, and no run is recorded"
                  (met/with-user-attributes! :crowberto {"db_name" "data-test-destination"}
                    (is (=? {:error-code "card-test.routed-user"}
                            (mt/user-http-request :crowberto :post 403 (str "ee/card-test/" test-id "/run"))))
                    (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id)))))
                (testing "a suite run by a routed admin finds the member forbidden, with no error, and records no run of it"
                  (met/with-user-attributes! :crowberto {"db_name" "data-test-destination"}
                    (let [result (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run"))]
                      (is (= ["forbidden"] (map :status (:members result))) (pr-str result))
                      (is (not-any? :error (:members result)) (pr-str result))
                      (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id))))))
                (testing "control: the same suite run by the admin with no routing attribute runs the member"
                  (let [result (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run"))]
                    (is (= ["passed"] (map :status (:members result))) (pr-str result))))
                (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id)
                (t2/delete! :model/CardTest :id test-id)))
            (testing "a routed admin's save is refused, and nothing is saved"
              (met/with-user-attributes! :crowberto {"db_name" "data-test-destination"}
                (is (=? {:error-code "card-test.routed-user"}
                        (mt/user-http-request :crowberto :post 403 "ee/card-test" body)))
                (is (not (t2/exists? :model/CardTest :card_id card-id)))))))))))

(defn- do-with-a-writable-default-login!
  "Calls `thunk` with a writable connection on the test database, and its default login left as it is: the test
  login, which may change every table."
  [thunk]
  (mt/with-premium-features (conj features :writable-connection)
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details (:details (mt/db))}
        (thunk)))))

(deftest a-test-is-refused-where-the-default-login-may-change-a-table-test
  (testing "on a driver that lists the login's table privileges, a default login that may change a table refuses every test"
    (mt/test-driver :postgres
      (do-with-a-writable-default-login!
       (fn []
         (testing "premise: the driver lists table privileges, and the default login may change the people table"
           (let [database (lib.metadata/database (mt/metadata-provider))]
             (is (driver/database-supports? :postgres :table-privileges database))
             (is (some #(and (= "people" (:table %)) (:insert %))
                       (driver/current-user-table-privileges :postgres database)))))
         (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
           (testing test-type
             (mt/with-temp [subject-model {subject-id :id} subject]
               (let [body {subject-key subject-id :name "My test" :inputs inputs :expectations expectations}
                     path (str "ee/" test-type "-test")]
                 (testing "saving a test is refused, the message names a table and its privileges, and nothing is saved"
                   (is (=? {:error-code (str test-type "-test.writable-default-login")
                            :message    #"(?s).*need its default connection to be read-only.*\(insert, update, delete\).*"}
                           (mt/user-http-request :crowberto :post 422 path body)))
                   (is (not (t2/exists? test-model subject-key subject-id))))
                 (testing "a run of a test saved earlier is refused, and no run is recorded"
                   (mt/with-temp [test-model {test-id :id} body]
                     (is (=? {:error-code (str test-type "-test.writable-default-login")}
                             (mt/user-http-request :crowberto :post 422 (str path "/" test-id "/run"))))
                     (is (not (t2/exists? :model/DataTestRun :test_type test-type :test_id test-id))))))))))))))

(deftest a-test-runs-where-the-driver-cannot-list-table-privileges-test
  (testing "on a driver that cannot list the login's table privileges, a test runs, whatever the default login may do"
    (mt/test-driver :postgres
      (do-with-a-writable-default-login!
       (fn []
         (let [supports? driver/database-supports?]
           (with-redefs [driver/database-supports? (fn [driver feature database]
                                                     (and (not= :table-privileges feature)
                                                          (supports? driver feature database)))]
             (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
               (let [{:keys [inputs expectations]} (get (subjects) "card")
                     {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                         {:card_id      card-id
                                                          :name         "My test"
                                                          :inputs       inputs
                                                          :expectations expectations})]
                 (try
                   (is (=? {:status "passed"}
                           (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run"))))
                   (finally
                     (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id)
                     (t2/delete! :model/CardTest :id test-id))))))))))))
