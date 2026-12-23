(ns metabase-enterprise.data-testing.writable-connection-test
  "How the configuration of a database's connections affects data tests. An action test is refused on a database with
  no writable connection of its own or with a default login that may change a table; a test of any other type is not,
  and no query of the default login's table privileges is sent for it. A database with a workspace schema is exempt.
  Database routing refuses every test."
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

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private people-inputs
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "name" "abc"}]}])

(defn- subjects
  "Per test type other than action: the subject model and its instance, the test model, the test's subject key, and
  the inputs and expectations of a test that the validator accepts and whose run passes."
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

(defn- do-counting-privilege-reads!
  "Calls `thunk` with an atom that counts the queries of the default login's table privileges, which still run."
  [thunk]
  (let [reads    (atom 0)
        original driver/current-user-table-privileges]
    ;; `with-redefs`: a multimethod, and the API request happens on a server thread.
    (with-redefs [driver/current-user-table-privileges (fn [& args]
                                                         (swap! reads inc)
                                                         (apply original args))]
      (thunk reads))))

(defn- check-one-saved-and-run!
  "Assert that a test of `test-type`, with the subject `subject` of `subject-model`, is saved; that the read endpoints
  give no refusal and `can_run` true; and that its run passes."
  [test-type {:keys [subject-model subject test-model subject-key inputs expectations]}]
  (mt/with-temp [subject-model {subject-id :id} subject]
    (mt/with-model-cleanup [:model/DataTestRun test-model]
      (let [path          (str "ee/" test-type "-test")
            {test-id :id} (mt/user-http-request :crowberto :post 200 path
                                                {subject-key   subject-id
                                                 :name         "My test"
                                                 :inputs       inputs
                                                 :expectations expectations})]
        (testing "the read endpoints give no refusal, and `can_run` true"
          (doseq [answer [(mt/user-http-request :crowberto :get 200 (str path "/" test-id))
                          (first (mt/user-http-request :crowberto :get 200 path
                                                       (keyword (str test-type "-id")) subject-id))]]
            (is (=? {:database_refusal nil :can_run true} answer))))
        (testing "the run passes"
          (is (=? {:status "passed"}
                  (mt/user-http-request :crowberto :post 200 (str path "/" test-id "/run")))))))))

(defn- check-saved-and-run!
  "For every test type other than action, assert [[check-one-saved-and-run!]], and that no query of the default
  login's table privileges is sent."
  []
  (do-counting-privilege-reads!
   (fn [reads]
     (doseq [[test-type spec] (subjects)]
       (testing test-type
         (check-one-saved-and-run! test-type spec)))
     (testing "no query of the default login's table privileges is sent"
       (is (= 0 @reads))))))

(defn- write-data-details []
  (t2/select-one-fn :write_data_details :model/Database :id (mt/id)))

(deftest a-test-runs-on-a-database-without-a-writable-connection-test
  (mt/test-driver :postgres
    (mt/with-premium-features (conj features :writable-connection)
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (testing "premise: no writable connection is configured on the database"
          (is (nil? (write-data-details))))
        (check-saved-and-run!)))))

(deftest a-test-runs-where-the-writable-connection-feature-is-missing-test
  (testing "a writable connection that is saved on the database, on an instance without the feature, does not count"
    (mt/test-driver :postgres
      (data-testing.test-util/do-with-writable-connection!
       (fn []
         (mt/with-premium-features features
           (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
             (testing "premise: a writable connection is saved on the database, and the feature is off"
               (is (some? (write-data-details)))
               (is (not (premium-features/has-feature? :writable-connection))))
             (check-saved-and-run!))))))))

(defn- do-with-a-writable-default-login!
  "Calls `thunk` with a writable connection on the test database, and its default login left as it is: the test
  login, which may change every table."
  [thunk]
  (mt/with-premium-features (conj features :writable-connection)
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details (data-testing.test-util/writable-copy
                                                                             (:details (mt/db)))}
        (thunk)))))

(deftest a-test-runs-where-the-default-login-may-change-a-table-test
  (mt/test-driver :postgres
    (do-with-a-writable-default-login!
     (fn []
       (testing "premise: the driver lists table privileges, and the default login may change the people table"
         (let [database (lib.metadata/database (mt/metadata-provider))]
           (is (driver/database-supports? :postgres :table-privileges database))
           (is (some #(and (= "people" (:table %)) (:insert %))
                     (driver/current-user-table-privileges :postgres database)))))
       (check-saved-and-run!)))))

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
                    (is (=? {:can_run false :database_refusal {:error_code code :database_id (mt/id)}}
                            (mt/user-http-request :crowberto :get 200 (str path "/" test-id))))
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

;;; ------------------------------------ The default login's privileges, for actions -----------------------------------

(defn- do-with-action-of-this-worktree!
  "Calls `f` as [[do-with-action!]] does, with an action of the worktree that this thread works in, on the test data that
  the caller made with actions enabled."
  [f]
  (mt/with-actions [_                   {:type          :model
                                         :dataset_query (data-testing.test-util/table-query :categories)}
                    {:keys [action-id]} {}]
    (f action-id {:action_id    action-id
                  :name         "My test"
                  :parameters   {"id" 1 "name" "Wood"}
                  :inputs       [(data-testing.test-util/categories-input)]
                  :expectations [(data-testing.test-util/categories-named "Wood Shop" "Food")]})))

(defn- do-with-action!
  "Calls `f` with the id of a query action on a private copy of the Postgres test data with actions enabled, and the
  body of a test of it whose run passes."
  [f]
  (mt/test-driver :postgres
    (mt/with-actions-test-data-and-actions-enabled
      (do-with-action-of-this-worktree! f))))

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

(deftest an-action-test-is-refused-where-the-writable-connection-copies-the-default-connection-test
  (testing (str "a writable connection that sets no detail to a value other than the default connection's refuses an"
                " action test")
    (do-with-action!
     (fn [action-id body]
       (mt/with-premium-features (conj features :writable-connection)
         (mt/with-temp [:model/ActionTest {test-id :id} (assoc body :name "Saved earlier")]
           ;; Every writable connection that the API stores holds the marker `:write-data-connection`.
           (doseq [[description write-details] {"a copy of every detail"
                                                (assoc (:details (mt/db)) :write-data-connection true)
                                                "the default user alone"
                                                (assoc (select-keys (:details (mt/db)) [:user])
                                                       :write-data-connection true)}]
             (testing description
               (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details write-details}
                 (let [code "action-test.shared-write-login"]
                   (is (=? {:error-code code
                            :message    (str "Action tests on this database require a writable connection that"
                                             " differs from its default connection.")}
                           (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))
                   (is (=? {:error-code code}
                           (mt/user-http-request :crowberto :post 422 (str "ee/action-test/" test-id "/run"))))
                   (is (=? {:can_run false :database_refusal {:error_code code}}
                           (mt/user-http-request :crowberto :get 200 (str "ee/action-test/" test-id))))
                   (is (= 1 (t2/count :model/ActionTest :action_id action-id)))))))))))))

(deftest an-action-default-login-that-may-only-update-or-delete-is-refused-test
  (testing "the refusal counts every table the login may change, by any privilege, and names three in order"
    (do-with-action!
     (fn [_action-id body]
       (do-with-table-privileges!
        (into [{:schema "public" :table "only_update" :update true}
               {:schema "public" :table "only_delete" :delete true}
               {:schema "public" :table "read_only" :select true}]
              (for [n (range 3)]
                {:schema "public" :table (str "only_insert_" n) :insert true}))
        (fn []
          (let [{:keys [message error-code]} (mt/user-http-request :crowberto :post 422 "ee/action-test" body)]
            (is (= "action-test.writable-default-login" error-code))
            (is (re-find #"may change 5 tables or views" message))
            (is (= ["public.only_delete" "public.only_insert_0" "public.only_insert_1"]
                   (map second (re-seq #"(public\.\w+) \(" message))))
            (is (not (re-find #"read_only" message))))))))))

(deftest an-action-default-login-that-may-change-one-table-is-named-alone-test
  (testing "the refusal of a login that may change one table names that table"
    (do-with-action!
     (fn [_action-id body]
       (do-with-table-privileges!
        [{:schema "public" :table "only_update" :update true}]
        (fn []
          (is (=? {:message #".*Its login may change public\.only_update \(update\)\."}
                  (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))))))))

(deftest an-action-test-runs-where-the-driver-cannot-list-table-privileges-test
  (testing (str "on a driver that cannot list the login's table privileges, an action test runs, whatever the default"
                " login may do")
    (do-with-action!
     (fn [_action-id body]
       (mt/with-premium-features (conj features :writable-connection)
         (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details (data-testing.test-util/writable-copy
                                                                                (:details (mt/db)))}
           (let [supports? driver/database-supports?]
             (with-redefs [driver/database-supports? (fn [driver feature database]
                                                       (and (not= :table-privileges feature)
                                                            (supports? driver feature database)))]
               (mt/with-model-cleanup [:model/DataTestRun :model/ActionTest]
                 (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" body)
                       run-path      (str "ee/action-test/" test-id "/run")]
                   (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 run-path)))))))))))))

(deftest an-action-test-whose-privilege-query-fails-is-refused-and-its-run-recorded-test
  (testing "when the privilege query fails, a save is refused with a typed 422, and a run is recorded as an error"
    (do-with-action!
     (fn [_action-id body]
       (mt/with-model-cleanup [:model/DataTestRun :model/ActionTest]
         (let [{test-id :id} (data-testing.test-util/with-test-features features
                               (mt/user-http-request :crowberto :post 200 "ee/action-test" body))]
           (do-with-table-privileges!
            (java.sql.SQLException. "connection refused")
            (fn []
              (is (=? {:error-code "action-test.privilege-check-failed"}
                      (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))
              (is (=? {:error-code "action-test.privilege-check-failed"}
                      (mt/user-http-request :crowberto :post 422 (str "ee/action-test/" test-id "/run"))))
              (is (=? [{:status :error
                        :result {:error-code "action-test.privilege-check-failed"}}]
                      (t2/select [:model/DataTestRun :status :result] :test_type "action" :test_id test-id)))))))))))

(deftest an-action-privilege-query-that-times-out-says-so-test
  (testing "a privilege query that the statement timeout cancels is refused with a message that names the timeout"
    (do-with-action!
     (fn [_action-id body]
       (do-with-table-privileges!
        (org.postgresql.util.PSQLException. "ERROR: canceling statement due to user request"
                                            org.postgresql.util.PSQLState/QUERY_CANCELED)
        (fn []
          (is (=? {:error-code "action-test.privilege-check-failed"
                   :message    #"(?s).*the query took longer than 30 seconds\."}
                  (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))))))))

(deftest an-action-privilege-list-that-fails-while-it-is-read-is-a-typed-refusal-test
  (testing "a privilege list whose rows fail to read is refused as `privilege-check-failed`"
    (do-with-action!
     (fn [_action-id body]
       (do-with-table-privileges!
        (lazy-seq (throw (java.sql.SQLException. "row read failed")))
        (fn []
          (is (=? {:error-code "action-test.privilege-check-failed"}
                  (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))))))))

(deftest the-privilege-query-is-not-sent-for-an-action-test-that-another-check-refuses-test
  (testing (str "an action test that a check reading no warehouse refuses gets that refusal, and the privilege query"
                " is not sent")
    (do-with-action!
     (fn [_action-id body]
       (let [reads (atom 0)]
         (data-testing.test-util/with-test-features features
           ;; The default login is reported to change a table, so a privilege check made first would refuse the test.
           (with-redefs [driver/current-user-table-privileges (fn [& _]
                                                                (swap! reads inc)
                                                                [{:schema "public" :table "categories" :insert true}])]
             (testing "control: a test that no other check refuses gets the privilege refusal"
               (is (=? {:error-code "action-test.writable-default-login"}
                       (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))
               (is (= 1 @reads)))
             (reset! reads 0)
             (is (=? {:error-code "action-test.unparseable-source"}
                     (mt/user-http-request :crowberto :post 400 "ee/action-test"
                                           (assoc body :expectations [{:type "empty" :name "broken"
                                                                       :sql  "SELECT * FROM categories WHERE"}]))))
             (is (= 0 @reads)))))))))

(deftest ^:synchronized only-a-database-with-a-workspace-schema-is-exempt-test
  (testing "an action test on a database without a workspace schema is refused like any other"
    (mt/test-driver :postgres
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-premium-features (conj features :writable-connection)
          (mt/with-temp [:model/Database {other-db :id} {:engine :postgres :details (:details (mt/db))}]
            (let [read-answer (fn [body]
                                (mt/with-temp [:model/ActionTest {test-id :id} (assoc body :name "Saved earlier")]
                                  (select-keys (mt/user-http-request :crowberto :get 200 (str "ee/action-test/" test-id))
                                               [:can_run :database_refusal])))]
              (testing "premise: the test database has no writable connection"
                (is (nil? (write-data-details))))
              (ws.tu/with-workspace-db!
                other-db "ws_other"
                (fn []
                  (do-with-action-of-this-worktree!
                   (fn [_action-id body]
                     (is (=? {:error-code "action-test.shared-write-login"}
                             (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))
                     (is (=? {:can_run false :database_refusal {:error_code "action-test.shared-write-login"}}
                             (read-answer body)))))))
              (testing "control: with a workspace schema of its own, the test database is exempt"
                (ws.tu/with-workspace-db!
                  (mt/id) "ws_data_test"
                  (fn []
                    (do-with-action-of-this-worktree!
                     (fn [_action-id body]
                       (is (= {:can_run true :database_refusal nil} (read-answer body)))
                       (mt/with-model-cleanup [:model/ActionTest]
                         (mt/user-http-request :crowberto :post 200 "ee/action-test" body))))))))))))))

(deftest ^:synchronized a-database-with-a-workspace-schema-is-refused-when-it-uses-routing-test
  (testing "the workspace exemption from an action test's connection refusals does not cover database routing"
    (mt/test-driver :postgres
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-premium-features (conj features :writable-connection :database-routing)
          (testing "premise: the database has no writable connection"
            (is (nil? (write-data-details))))
          (ws.tu/with-workspace-db!
            (mt/id) "ws_data_test"
            (fn []
              (do-with-action-of-this-worktree!
               (fn [_action-id body]
                 (testing "control: with the workspace schema and no routing, the test is saved"
                   (mt/with-model-cleanup [:model/ActionTest]
                     (mt/user-http-request :crowberto :post 200 "ee/action-test" body)))
                 (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db_name"}]
                   (is (=? {:error-code "action-test.routing-database"}
                           (mt/user-http-request :crowberto :post 422 "ee/action-test" body)))))))))))))

(deftest ^:synchronized a-suite-run-reads-no-privileges-for-card-tests-test
  (testing "a suite of card tests passes without a writable connection, and sends no privilege query"
    (mt/test-driver :postgres
      (mt/with-premium-features (conj features :writable-connection)
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (let [{:keys [subject inputs expectations]} (get (subjects) "card")]
            (mt/with-temp [:model/Card      {card-id :id}      subject
                           :model/CardTest  {a-eid :entity_id} {:card_id card-id :name "A" :inputs inputs
                                                                :expectations expectations}
                           :model/CardTest  {b-eid :entity_id} {:card_id card-id :name "B" :inputs inputs
                                                                :expectations expectations}
                           :model/TestSuite {suite-id :id}     {}]
              (data-testing.test-util/add-members! suite-id [[:card a-eid] [:card b-eid]])
              (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
                (testing "premise: no writable connection is configured on the database"
                  (is (nil? (write-data-details))))
                (do-counting-privilege-reads!
                 (fn [reads]
                   (is (=? {:status "passed" :members [{:status "passed"} {:status "passed"}]}
                           (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run"))))
                   (is (= 0 @reads))))))))))))

(deftest ^:synchronized a-suite-run-reports-the-refusals-of-action-tests-and-reads-privileges-once-test
  (do-with-action!
   (fn [action-id body]
     (data-testing.test-util/with-test-features features
       (mt/with-temp [:model/ActionTest {a-eid :entity_id} (assoc body :name "A")
                      :model/ActionTest {b-eid :entity_id} (assoc body :name "B")
                      :model/TestSuite  {suite-id :id}     {}]
         (data-testing.test-util/add-members! suite-id [[:action a-eid] [:action b-eid]])
         (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
           (let [run-suite!    #(mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run"))
                 reads         (atom [])
                 read-original driver/current-user-table-privileges]
             (testing "premise: both tests are of the action"
               (is (= 2 (t2/count :model/ActionTest :action_id action-id))))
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
                       refused  {:status "refused" :error {:error_code "action-test.privilege-check-failed"}}]
                   (is (=? {:status "failed" :members [refused refused]} response))
                   (testing "the query is sent once"
                     (is (= [:failed] @reads)))
                   (testing "each member links its own run, recorded with the status `error`"
                     (let [run-ids (map :data_test_run_id (t2/select-one-fn :members :model/TestSuiteRun
                                                                            :id (:id response)))]
                       (is (= 2 (count (distinct run-ids))))
                       (is (= [:error :error]
                              (map #(t2/select-one-fn :status :model/DataTestRun :id %) run-ids))))))))
             (testing "no writable connection refuses each member"
               (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details nil}
                 (is (=? {:status  "failed"
                          :members [{:status "refused" :error {:error_code "action-test.shared-write-login"}}
                                    {:status "refused" :error {:error_code "action-test.shared-write-login"}}]}
                         (run-suite!))))))))))))

(deftest ^:synchronized an-edit-or-a-revert-of-an-action-test-is-checked-only-when-it-changes-the-definition-test
  (testing "on a database whose connections now refuse action tests"
    (do-with-action!
     (fn [_action-id body]
       (data-testing.test-util/with-test-features features
         (mt/with-model-cleanup [:model/ActionTest]
           (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" body)
                 test-path     (str "ee/action-test/" test-id)
                 other         [{:type "empty" :name "no rows" :sql "SELECT * FROM categories WHERE 1 = 0"}]]
             (mt/user-http-request :crowberto :put 200 test-path {:expectations other})
             (mt/user-http-request :crowberto :put 200 test-path {:name "Renamed"})
             (let [stored                      (mt/user-http-request :crowberto :get 200 test-path)
                   [_renamed changed creation] (revisions/revisions :model/ActionTest test-id)]
               (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details nil}
                 (testing "a PUT that repeats the stored definition and changes the name is accepted"
                   (is (=? {:name "Renamed again"}
                           (mt/user-http-request :crowberto :put 200 test-path
                                                 (assoc (select-keys stored [:action_id :inputs :expectations])
                                                        :name "Renamed again")))))
                 (testing "a PUT that changes the expectations is refused"
                   (is (=? {:error-code "action-test.shared-write-login"}
                           (mt/user-http-request :crowberto :put 422 test-path
                                                 {:expectations (:expectations body)}))))
                 (testing "a revert that changes only the name is accepted"
                   (mt/user-http-request :crowberto :post 200 "revision/revert"
                                         {:entity "action-test" :id test-id :revision_id (:id changed)}))
                 (testing "a revert that changes the expectations is refused"
                   (is (=? {:error-code "action-test.shared-write-login"}
                           (mt/user-http-request :crowberto :post 422 "revision/revert"
                                                 {:entity "action-test" :id test-id
                                                  :revision_id (:id creation)})))))))))))))

(deftest ^:synchronized a-suite-gives-a-card-test-and-an-action-test-on-one-database-their-own-answers-test
  (testing "on a database with no writable connection, the suite's card test passes and its action test is refused"
    (do-with-action!
     (fn [_action-id body]
       (mt/with-premium-features (conj features :writable-connection)
         (mt/with-temp [:model/Card       {card-id :id}
                        {:dataset_query (lib/native-query (mt/metadata-provider) "SELECT id, name FROM categories")}

                        :model/CardTest   {card-eid :entity_id}
                        {:card_id      card-id
                         :name         "Card"
                         :inputs       (:inputs body)
                         :expectations [(data-testing.test-util/categories-named "Toy" "Food")]}

                        :model/ActionTest {action-eid :entity_id} (assoc body :name "Action")
                        :model/TestSuite  {suite-id :id}         {}]
           (testing "premise: the database has no writable connection"
             (is (nil? (write-data-details))))
           (data-testing.test-util/add-members! suite-id [[:card card-eid] [:action action-eid]])
           (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
             (is (=? {:status  "failed"
                      :members [{:status "passed"}
                                {:status "refused" :error {:error_code "action-test.shared-write-login"}}]}
                     (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run")))))))))))

(defn- check-edit-and-revert-accepted!
  "Assert that a test of `test-type` accepts, with no writable connection on its database, a revert and an edit that
  each rename its first expectation."
  [test-type {:keys [subject-model subject test-model subject-key inputs expectations]}]
  (mt/with-temp [subject-model {subject-id :id} subject]
    (mt/with-model-cleanup [test-model]
      (let [path          (str "ee/" test-type "-test")
            {test-id :id} (mt/user-http-request :crowberto :post 200 path
                                                {subject-key subject-id :name "My test"
                                                 :inputs     inputs     :expectations expectations})
            renamed       (assoc-in (vec expectations) [0 :name] "renamed")
            stored-name   #(:name (first (t2/select-one-fn :expectations test-model :id test-id)))]
        (mt/user-http-request :crowberto :put 200 (str path "/" test-id) {:expectations renamed})
        (let [[_renamed creation] (revisions/revisions test-model test-id)]
          (mt/with-temp-vals-in-db :model/Database (mt/id) {:write_data_details nil}
            (testing "a revert that changes the expectations"
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity (str test-type "-test") :id test-id :revision_id (:id creation)})
              (is (= (:name (first expectations)) (stored-name))))
            (testing "a PUT that changes the expectations"
              (mt/user-http-request :crowberto :put 200 (str path "/" test-id) {:expectations renamed})
              (is (= "renamed" (stored-name))))))))))

(deftest ^:synchronized an-edit-or-a-revert-of-another-test-is-accepted-without-a-writable-connection-test
  (testing "an edit or a revert that changes what a run reads is accepted on a database with no writable connection"
    (mt/test-driver :postgres
      (data-testing.test-util/with-test-features features
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (do-counting-privilege-reads!
           (fn [reads]
             (doseq [[test-type spec] (subjects)]
               (testing test-type
                 (check-edit-and-revert-accepted! test-type spec)))
             (testing "no query of the default login's table privileges is sent"
               (is (= 0 @reads))))))))))
