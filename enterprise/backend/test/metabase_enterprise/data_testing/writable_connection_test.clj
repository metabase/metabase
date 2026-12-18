(ns metabase-enterprise.data-testing.writable-connection-test
  "How the configuration of a database's connections refuses data tests: no writable connection of its own, a default
  login that may change a table, or database routing. A database with a workspace schema is exempt from the first two."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.test :as met]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.premium-features.core :as premium-features]
   [metabase.revisions.core :as revisions]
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

(defn- check-refused-at-save-and-run!
  "For every test type, assert that saving a test is refused with `error-type`, and nothing is saved, and that a run of
  a test saved earlier is refused with it, and no run is recorded. A save's response also matches `save-response`."
  ([error-type]
   (check-refused-at-save-and-run! error-type {}))
  ([error-type save-response]
   (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
     (testing test-type
       (mt/with-temp [subject-model {subject-id :id} subject]
         (let [body {subject-key subject-id :name "My test" :inputs inputs :expectations expectations}
               path (str "ee/" test-type "-test")
               code (str test-type "-test." error-type)]
           (testing "saving a test is refused, and nothing is saved"
             (is (=? (assoc save-response :error-code code) (mt/user-http-request :crowberto :post 422 path body)))
             (is (not (t2/exists? test-model subject-key subject-id))))
           (testing "a run of a test saved earlier is refused, and no run is recorded"
             (mt/with-temp [test-model {test-id :id} body]
               (is (=? {:error-code code} (mt/user-http-request :crowberto :post 422 (str path "/" test-id "/run"))))
               (is (not (t2/exists? :model/DataTestRun :test_type test-type :test_id test-id)))))))))))

(defn- write-data-details []
  (t2/select-one-fn :write_data_details :model/Database :id (mt/id)))

(deftest a-test-is-refused-on-a-database-without-a-writable-connection-test
  (mt/test-driver :postgres
    (mt/with-premium-features (conj features :writable-connection)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (testing "premise: no writable connection is configured on the database"
          (is (nil? (write-data-details))))
        (check-refused-at-save-and-run! "shared-write-login")))))

(deftest a-test-is-refused-where-the-writable-connection-copies-the-default-connection-test
  (testing "a writable connection that sets no detail to a value other than the default connection's is refused"
    (mt/test-driver :postgres
      (mt/with-premium-features (conj features :writable-connection)
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          ;; Every writable connection that the API stores holds the marker `:write-data-connection`.
          (doseq [[description write-details] {"a copy of every detail" (assoc (:details (mt/db))
                                                                               :write-data-connection true)
                                               "the default user alone"  {:write-data-connection true
                                                                          :user (:user (:details (mt/db)))}}]
            (testing description
              (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details write-details}
                (check-refused-at-save-and-run! "shared-write-login")))))))))

(deftest a-test-is-refused-where-the-writable-connection-feature-is-missing-test
  (testing "a writable connection that is saved on the database, on an instance without the feature, does not count"
    (mt/test-driver :postgres
      (data-testing.test-util/do-with-writable-connection!
       (fn []
         (mt/with-premium-features features
           (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
             (testing "premise: a writable connection is saved on the database, and the feature is off"
               (is (some? (write-data-details)))
               (is (not (premium-features/has-feature? :writable-connection))))
             (check-refused-at-save-and-run!
              "shared-write-login"
              {:message "Data tests require a writable connection, which your plan does not include."}))))))))

(deftest a-test-is-saved-and-run-on-a-database-with-a-writable-connection-test
  (testing "control: with a writable connection configured, a test is saved and its run passes"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features features
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
            (testing test-type
              (mt/with-temp [subject-model {subject-id :id} subject]
                (mt/with-model-cleanup [:model/DataTestRun test-model]
                  (let [path          (str "ee/" test-type "-test")
                        {test-id :id} (mt/user-http-request :crowberto :post 200 path
                                                            {subject-key   subject-id
                                                             :name         "My test"
                                                             :inputs       inputs
                                                             :expectations expectations})]
                    (is (=? {:status "passed"}
                            (mt/user-http-request :crowberto :post 200 (str path "/" test-id "/run"))))))))))))))

(deftest a-test-is-refused-on-a-database-that-uses-routing-test
  (testing "a test on a router or a destination is refused for every user, at save and at run"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features (conj features :database-routing)
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (testing "premise: the router has a writable connection"
            (is (some? (write-data-details))))
          (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}] (subjects)]
            (testing (str "router: " test-type)
              (mt/with-temp [subject-model {subject-id :id} subject
                             test-model    {test-id :id}    {subject-key   subject-id
                                                             :name         "Saved earlier"
                                                             :inputs       inputs
                                                             :expectations expectations}]
                (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db_name"}]
                  (let [path (str "ee/" test-type "-test")
                        code (str test-type "-test.routing-database")]
                    (is (=? {:error-code code}
                            (mt/user-http-request :crowberto :post 422 path
                                                  {subject-key subject-id :name "My test"
                                                   :inputs inputs :expectations expectations})))
                    (is (= 1 (t2/count test-model subject-key subject-id)))
                    (is (=? {:error-code code}
                            (mt/user-http-request :crowberto :post 422 (str path "/" test-id "/run"))))
                    (is (not (t2/exists? :model/DataTestRun :test_type test-type :test_id test-id))))))))
          (testing "destination: card"
            (mt/with-temp [:model/DatabaseRouter _               {:database_id (mt/id) :user_attribute "db_name"}
                           :model/Database       {dest-id :id}   {:engine             :postgres
                                                                  :details            (:details (mt/db))
                                                                  :router_database_id (mt/id)}
                           :model/Card           {card-id :id}   {:dataset_query
                                                                  (lib/native-query
                                                                   (lib-be/application-database-metadata-provider
                                                                    dest-id)
                                                                   "SELECT id, name FROM public.people")}]
              (let [{:keys [inputs expectations]} (get (subjects) "card")]
                (is (=? {:error-code "card-test.routing-database"}
                        (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                              {:card_id card-id :name "My test"
                                               :inputs inputs :expectations expectations})))))))))))

(deftest a-routed-user-s-run-gets-the-routing-refusal-test
  (testing "a user whose queries are routed to a destination gets the routing refusal, not a 403"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features (conj features :database-routing)
        (mt/with-temp [:model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}
                       :model/Database       _             {:engine             :postgres
                                                            :name               "routed-destination"
                                                            :details            (:details (mt/db))
                                                            :router_database_id (mt/id)}
                       :model/Card           {card-id :id} (get-in (subjects) ["card" :subject])
                       :model/CardTest       {test-id :id} (let [{:keys [inputs expectations]} (get (subjects) "card")]
                                                             {:card_id card-id :name "Saved earlier"
                                                              :inputs inputs :expectations expectations})]
          (met/with-user-attributes! :crowberto {"db_name" "routed-destination"}
            (is (=? {:error-code "card-test.routing-database"}
                    (mt/user-http-request :crowberto :post 422 (str "ee/card-test/" test-id "/run"))))
            (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id)))))))))

(defn- do-with-a-writable-default-login!
  "Calls `thunk` with a writable connection on the test database, and its default login left as it is: the test
  login, which may change every table."
  [thunk]
  (mt/with-premium-features (conj features :writable-connection)
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details (data-testing.test-util/writable-copy
                                                                             (:details (mt/db)))}
        (thunk)))))

(deftest a-test-is-refused-where-the-default-login-may-change-a-table-test
  (testing "where the driver lists table privileges, a default login that may change a table refuses every test"
    (mt/test-driver :postgres
      (do-with-a-writable-default-login!
       (fn []
         (testing "premise: the driver lists table privileges, and the default login may change the people table"
           (let [database (lib.metadata/database (mt/metadata-provider))]
             (is (driver/database-supports? :postgres :table-privileges database))
             (is (some #(and (= "people" (:table %)) (:insert %))
                       (driver/current-user-table-privileges :postgres database)))))
         (testing "the save's message names a table and its privileges"
           (check-refused-at-save-and-run!
            "writable-default-login"
            {:message #"(?s).*require a read-only default connection.*\(insert, update, delete\).*"})))))))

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
               (mt/with-model-cleanup [:model/DataTestRun :model/CardTest]
                 (let [{:keys [inputs expectations]} (get (subjects) "card")
                       {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                           {:card_id      card-id
                                                            :name         "My test"
                                                            :inputs       inputs
                                                            :expectations expectations})]
                   (is (=? {:status "passed"}
                           (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run"))))))))))))))

(defn- do-with-table-privileges!
  "Calls `thunk` with the read-only test setup, and with the driver reporting the default login's table privileges as
  `privileges`, or throwing it when it is an exception."
  [privileges thunk]
  (data-testing.test-util/with-test-features features
    ;; `with-redefs`: a multimethod, and the API request happens on a server thread.
    (with-redefs [driver/current-user-table-privileges (fn [_driver _database & _options]
                                                         (if (instance? Throwable privileges)
                                                           (throw privileges)
                                                           privileges))]
      (thunk))))

(deftest a-default-login-that-may-only-update-or-delete-is-refused-test
  (testing "the refusal counts every table the login may change, by any privilege, and names three in order"
    (mt/test-driver :postgres
      (do-with-table-privileges!
       (into [{:schema "public" :table "only_update" :update true}
              {:schema "public" :table "only_delete" :delete true}
              {:schema "public" :table "read_only" :select true}]
             (for [n (range 3)]
               {:schema "public" :table (str "only_insert_" n) :insert true}))
       (fn []
         (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
           (let [{:keys [inputs expectations]} (get (subjects) "card")
                 {:keys [message]} (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                                         {:card_id card-id :name "My test"
                                                          :inputs inputs :expectations expectations})]
             (is (re-find #"may change 5 tables or views" message))
             (is (= ["public.only_delete" "public.only_insert_0" "public.only_insert_1"]
                    (map second (re-seq #"(public\.\w+) \(" message))))
             (is (not (re-find #"read_only" message))))))))))

(deftest a-default-login-that-may-change-one-table-is-named-alone-test
  (testing "the refusal of a login that may change one table names that table"
    (mt/test-driver :postgres
      (do-with-table-privileges!
       [{:schema "public" :table "only_update" :update true}]
       (fn []
         (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
           (let [{:keys [inputs expectations]} (get (subjects) "card")]
             (is (=? {:message #".*Its login may change public\.only_update \(update\)\."}
                     (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                           {:card_id card-id :name "My test"
                                            :inputs inputs :expectations expectations}))))))))))

(deftest a-failed-privilege-query-is-a-typed-refusal-and-a-recorded-run-test
  (testing "when the privilege query fails, a save is refused with a typed 422, and a run is recorded as an error"
    (mt/test-driver :postgres
      (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
        (let [{:keys [inputs expectations]} (get (subjects) "card")
              body {:card_id card-id :name "My test" :inputs inputs :expectations expectations}]
          (mt/with-model-cleanup [:model/DataTestRun :model/CardTest]
            (let [{test-id :id} (data-testing.test-util/with-test-features features
                                  (mt/user-http-request :crowberto :post 200 "ee/card-test" body))]
              (do-with-table-privileges!
               (java.sql.SQLException. "connection refused")
               (fn []
                 (is (=? {:error-code "card-test.privilege-check-failed"}
                         (mt/user-http-request :crowberto :post 422 "ee/card-test" body)))
                 (is (=? {:error-code "card-test.privilege-check-failed"}
                         (mt/user-http-request :crowberto :post 422 (str "ee/card-test/" test-id "/run"))))
                 (testing "the run records what it tested"
                   (is (=? [{:status                  :error
                             :result                  {:error-code "card-test.privilege-check-failed"}
                             :test_revision_id        (:id (revisions/latest-revision "CardTest" test-id))
                             :subject_definition_hash #"[0-9a-f]{64}"
                             :test_definition_hash    #"[0-9a-f]{64}"}]
                           (t2/select [:model/DataTestRun :status :result
                                       :test_revision_id :subject_definition_hash :test_definition_hash]
                                      :test_type "card" :test_id test-id)))
                   (is (some? (revisions/latest-revision "CardTest" test-id)))))))))))))

(deftest a-privilege-query-that-times-out-says-so-test
  (testing "a privilege query that the statement timeout cancels is refused with a message that names the timeout"
    (mt/test-driver :postgres
      (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
        (let [{:keys [inputs expectations]} (get (subjects) "card")]
          (do-with-table-privileges!
           (org.postgresql.util.PSQLException. "ERROR: canceling statement due to user request"
                                               org.postgresql.util.PSQLState/QUERY_CANCELED)
           (fn []
             (is (=? {:error-code "card-test.privilege-check-failed"
                      :message    #"(?s).*the query took longer than 30 seconds\."}
                     (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                           {:card_id card-id :name "My test"
                                            :inputs inputs :expectations expectations}))))))))))

(deftest the-privilege-query-is-not-sent-for-a-test-that-another-check-refuses-test
  (testing "a test that a check reading no warehouse refuses gets that refusal, and the privilege query is not sent"
    (mt/test-driver :postgres
      (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
        (let [reads (atom 0)]
          (data-testing.test-util/with-test-features features
            ;; The default login is reported to change a table, so a privilege check made first would refuse the test.
            (with-redefs [driver/current-user-table-privileges (fn [& _]
                                                                 (swap! reads inc)
                                                                 [{:schema "public" :table "people" :insert true}])]
              (is (=? {:error-code "card-test.unparseable-source"}
                      (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                            {:card_id      card-id
                                             :name         "My test"
                                             :inputs       (get-in (subjects) ["card" :inputs])
                                             :expectations [{:type "empty" :name "broken"
                                                             :sql  "SELECT * FROM {{output}} WHERE"}]})))
              (is (= 0 @reads)))))))))

(deftest a-privilege-list-that-fails-while-it-is-read-is-a-typed-refusal-test
  (testing "a privilege list whose rows fail to read is refused as `privilege-check-failed`"
    (mt/test-driver :postgres
      (mt/with-temp [:model/Card {card-id :id} (get-in (subjects) ["card" :subject])]
        (let [{:keys [inputs expectations]} (get (subjects) "card")]
          (data-testing.test-util/with-test-features features
            (with-redefs [driver/current-user-table-privileges
                          (fn [& _] (lazy-seq (throw (java.sql.SQLException. "row read failed"))))]
              (is (=? {:error-code "card-test.privilege-check-failed"}
                      (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                            {:card_id card-id :name "My test"
                                             :inputs inputs :expectations expectations}))))))))))

(deftest ^:synchronized only-a-database-with-a-workspace-schema-is-exempt-test
  (testing "on a workspace instance, a database without a workspace schema is refused like any other"
    (mt/test-driver :postgres
      (mt/with-premium-features (conj features :writable-connection)
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-temp [:model/Database {other-db :id} {:engine :postgres :details (:details (mt/db))}
                         :model/Card     {card-id :id}  (get-in (subjects) ["card" :subject])]
            (let [{:keys [inputs expectations]} (get (subjects) "card")
                  body {:card_id card-id :name "My test" :inputs inputs :expectations expectations}]
              (testing "premise: the test database has no writable connection"
                (is (nil? (write-data-details))))
              (ws.tu/with-workspace-db!
                other-db "ws_other"
                (fn []
                  (is (=? {:error-code "card-test.shared-write-login"}
                          (mt/user-http-request :crowberto :post 422 "ee/card-test" body)))))
              (testing "control: with a workspace schema of its own, the test database is exempt"
                (ws.tu/with-workspace-db!
                  (mt/id) "ws_data_test"
                  (fn []
                    (mt/with-model-cleanup [:model/CardTest]
                      (mt/user-http-request :crowberto :post 200 "ee/card-test" body))))))))))))

(deftest ^:synchronized a-database-with-a-workspace-schema-is-refused-when-it-uses-routing-test
  (testing "the workspace exemption does not cover database routing"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features (conj features :database-routing)
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-temp [:model/Card           {card-id :id} (get-in (subjects) ["card" :subject])
                         :model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}]
            (let [{:keys [inputs expectations]} (get (subjects) "card")]
              (ws.tu/with-workspace-db!
                (mt/id) "ws_data_test"
                (fn []
                  (is (=? {:error-code "card-test.routing-database"}
                          (mt/user-http-request :crowberto :post 422 "ee/card-test"
                                                {:card_id card-id :name "My test"
                                                 :inputs inputs :expectations expectations}))))))))))))

(deftest ^:synchronized can-run-is-false-and-the-refusal-given-on-a-database-that-refuses-tests-test
  (testing "the read endpoints give the database's refusal, and `can_run` false, where it refuses every test"
    (mt/test-driver :postgres
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}]
                (select-keys (subjects) ["card" "transform" "segment" "measure"])]
          (testing test-type
            (mt/with-temp [subject-model {subject-id :id} subject
                           test-model    {test-id :id}    {subject-key   subject-id
                                                           :name         "Saved earlier"
                                                           :inputs       inputs
                                                           :expectations expectations}]
              (let [path   (str "ee/" test-type "-test")
                    answer (fn []
                             (let [one    (mt/user-http-request :crowberto :get 200 (str path "/" test-id))
                                   listed (first (mt/user-http-request :crowberto :get 200 path
                                                                       (keyword (str test-type "-id")) subject-id))]
                               {:can-run  [(:can_run one) (:can_run listed)]
                                :refusals (mapv #(some-> % :database_refusal (select-keys [:error_code :database_id]))
                                                [one listed])}))
                    refused (fn [error-type]
                              (let [refusal {:error_code (str test-type "-test." error-type) :database_id (mt/id)}]
                                {:can-run [false false] :refusals [refusal refusal]}))]
                (mt/with-premium-features (conj features :writable-connection)
                  (testing "no writable connection"
                    (is (= (refused "shared-write-login") (answer))))
                  (testing "a writable connection that copies the default one"
                    (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details
                                                                      (assoc (:details (mt/db))
                                                                             :write-data-connection true)}
                      (is (= (refused "shared-write-login") (answer)))))
                  (testing "a workspace schema stands in for the writable connection"
                    (ws.tu/with-workspace-db!
                      (mt/id) "ws_data_test"
                      (fn []
                        (is (= {:can-run [true true] :refusals [nil nil]} (answer)))))))
                (data-testing.test-util/with-test-features (conj features :database-routing)
                  (testing "control: a writable connection of its own"
                    (is (= {:can-run [true true] :refusals [nil nil]} (answer))))
                  (testing "database routing"
                    (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db_name"}]
                      (is (= (refused "routing-database") (answer))))))))))))))

(deftest ^:synchronized a-suite-run-reports-these-refusals-and-reads-privileges-once-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features features
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (let [{:keys [subject inputs expectations]} (get (subjects) "card")]
          (mt/with-temp [:model/Card      {card-id :id}    subject
                         :model/CardTest  {a-eid :entity_id} {:card_id card-id :name "A" :inputs inputs
                                                              :expectations expectations}
                         :model/CardTest  {b-eid :entity_id} {:card_id card-id :name "B" :inputs inputs
                                                              :expectations expectations}
                         :model/TestSuite {suite-id :id}     {}]
            (data-testing.test-util/add-members! suite-id [[:card a-eid] [:card b-eid]])
            (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
              (let [run-suite!    #(mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run"))
                    reads         (atom [])
                    read-original driver/current-user-table-privileges]
                (testing "control: both members pass, and the privileges are read once, with a timeout"
                  (with-redefs [driver/current-user-table-privileges (fn [& args]
                                                                       (swap! reads conj (drop 2 args))
                                                                       (apply read-original args))]
                    (is (=? {:status "passed" :members [{:status "passed"} {:status "passed"}]} (run-suite!))))
                  (is (= [[:timeout-seconds 30]] @reads)))
                (testing "a privilege query that fails refuses each member, with a run recorded as an error"
                  (with-redefs [driver/current-user-table-privileges (fn [& _]
                                                                       (swap! reads conj :failed)
                                                                       (throw (ex-info "catalog unreachable" {})))]
                    (reset! reads [])
                    (let [response (run-suite!)
                          refused  {:status "refused" :error {:error_code "card-test.privilege-check-failed"}}]
                      (is (=? {:status "failed" :members [refused refused]} response))
                      (testing "the query is sent once"
                        (is (= [:failed] @reads)))
                      (testing "each member links its own run, recorded with the status `error`"
                        (let [run-ids (map :data_test_run_id (:members (t2/select-one :model/TestSuiteRun
                                                                                      :id (:id response))))]
                          (is (= 2 (count (distinct run-ids))))
                          (is (= [:error :error]
                                 (map #(t2/select-one-fn :status :model/DataTestRun :id %) run-ids))))))))
                (testing "no writable connection refuses each member"
                  (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details nil}
                    (is (=? {:status  "failed"
                             :members [{:status "refused" :error {:error_code "card-test.shared-write-login"}}
                                       {:status "refused" :error {:error_code "card-test.shared-write-login"}}]}
                            (run-suite!)))))))))))))

(deftest ^:synchronized an-edit-or-a-revert-is-checked-only-when-it-changes-the-definition-test
  (testing "on a database whose connections now refuse tests"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features features
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (doseq [[test-type {:keys [subject-model subject test-model subject-key inputs expectations]}]
                  (dissoc (subjects) "transform")]
            (testing test-type
              (mt/with-temp [subject-model {subject-id :id} subject]
                (mt/with-model-cleanup [test-model]
                  (let [path          (str "ee/" test-type "-test")
                        {test-id :id} (mt/user-http-request :crowberto :post 200 path
                                                            {subject-key   subject-id
                                                             :name         "My test"
                                                             :inputs       inputs
                                                             :expectations expectations})
                        test-path     (str path "/" test-id)
                        other         [{:type "empty" :name "no rows" :sql "SELECT * FROM {{output}} WHERE 1 = 0"}]]
                    (mt/user-http-request :crowberto :put 200 test-path {:expectations other})
                    (mt/user-http-request :crowberto :put 200 test-path {:name "Renamed"})
                    (let [stored                       (mt/user-http-request :crowberto :get 200 test-path)
                          [_renamed changed creation] (revisions/revisions test-model test-id)]
                      (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details nil}
                        (testing "a PUT that repeats the stored definition and changes the name is accepted"
                          (is (=? {:name "Renamed again"}
                                  (mt/user-http-request :crowberto :put 200 test-path
                                                        (assoc (select-keys stored [subject-key :inputs :expectations])
                                                               :name "Renamed again")))))
                        (testing "a PUT that changes the expectations is refused"
                          (is (=? {:error-code (str test-type "-test.shared-write-login")}
                                  (mt/user-http-request :crowberto :put 422 test-path {:expectations expectations}))))
                        (testing "a revert that changes only the name is accepted"
                          (mt/user-http-request :crowberto :post 200 "revision/revert"
                                                {:entity (str test-type "-test") :id test-id
                                                 :revision_id (:id changed)}))
                        (testing "a revert that changes the expectations is refused"
                          (is (=? {:error-code (str test-type "-test.shared-write-login")}
                                  (mt/user-http-request :crowberto :post 422 "revision/revert"
                                                        {:entity (str test-type "-test") :id test-id
                                                         :revision_id (:id creation)}))))))))))))))))
