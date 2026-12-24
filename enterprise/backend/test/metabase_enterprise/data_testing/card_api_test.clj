(ns metabase-enterprise.data-testing.card-api-test
  "`/api/ee/card-test`."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.audit-app.audit-test :as audit-test]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.data-testing.util :as data-testing.u]
   [metabase-enterprise.test :as met]
   [metabase.audit-app.core :as audit]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private inputs
  [{:table   {:schema "public" :name "people"}
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"}]
    :rows    [{"id" 1 "name" "abc"}]}])

(def ^:private expectations
  [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE id <> 1"}])

(defn- card
  "A native card reading the table `inputs` stands in for, in the collection `collection-id`."
  ([] (card nil))
  ([collection-id]
   {:name          "People"
    :collection_id collection-id
    :dataset_query (lib/native-query (mt/metadata-provider) "SELECT id, name FROM public.people")}))

(defn- mbql-card
  "An MBQL card reading the columns of the table `inputs` stands in for, in the collection `collection-id`."
  [collection-id]
  (let [mp (mt/metadata-provider)]
    {:name          "People"
     :collection_id collection-id
     :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                        (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))
                                          (lib.metadata/field mp (mt/id :people :name))]))}))

(defn- body
  [card-id]
  {:card_id card-id :name "My test" :inputs inputs :expectations expectations})

(deftest premium-feature-test
  (testing "every endpoint refuses an instance without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Card     {card-id :id} (card)
                     :model/CardTest {test-id :id} {:card_id card-id}]
        (let [path (str "ee/card-test/" test-id)]
          (doseq [request [[:get 402 "ee/card-test"]
                           [:post 402 "ee/card-test" (body card-id)]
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
      (mt/with-temp [:model/Card {card-id :id} (card)
                     :model/Card {other-id :id} (card)]
        (let [created (mt/user-http-request :crowberto :post 200 "ee/card-test" (assoc (body card-id) :description "abc"))
              path    (str "ee/card-test/" (:id created))]
          (try
            (testing "POST creates the test as the current user"
              (is (=? {:id           pos-int?
                       :entity_id    string?
                       :card_id      card-id
                       :creator_id   (mt/user->id :crowberto)
                       :name         "My test"
                       :description  "abc"
                       :inputs       [{:format "rows" :rows [{:id 1 :name "abc"}]}]
                       :expectations expectations}
                      created)))
            (testing "POST of another test of the card with the name is refused with a 400 naming the test"
              (is (= {:message    (format "This card already has a test named \"My test\", with id %d." (:id created))
                      :error-code "card-test.duplicate-name"}
                     (mt/user-http-request :crowberto :post 400 "ee/card-test" (body card-id)))))
            (testing "GET returns the test with its newest run and whether the user may run it"
              (is (= (assoc created :last_run nil :database_refusal nil :can_run true)
                     (mt/user-http-request :crowberto :get 200 path))))
            (testing "GET / filters by card"
              (is (= [(:id created)]
                     (map :id (mt/user-http-request :crowberto :get 200 "ee/card-test" :card-id card-id))))
              (is (= [] (mt/user-http-request :crowberto :get 200 "ee/card-test" :card-id other-id)))
              (is (some #{(:id created)} (map :id (mt/user-http-request :crowberto :get 200 "ee/card-test")))))
            (testing "PUT changes only the given keys"
              (is (=? {:name "Renamed" :description "abc" :card_id other-id}
                      (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :card_id other-id}))))
            (testing "DELETE removes the test"
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/CardTest :id (:id created))))
              (mt/user-http-request :crowberto :get 404 path))
            (finally
              (t2/delete! :model/CardTest :id (:id created)))))))))

(deftest put-of-a-name-another-test-of-the-card-has-is-refused-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id}            (card)
                   :model/CardTest {a :id}                  {:card_id card-id :name "A"}
                   :model/CardTest {b :id b-eid :entity_id} {:card_id card-id :name "B"}]
      (let [refused {:message    (format "This card already has a test named \"A\", with id %d." a)
                     :error-code "card-test.duplicate-name"}]
        (testing "a rename onto the name of another test of the card is refused, by id and by entity id"
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/card-test/" b) {:name "A"})))
          (is (= refused (mt/user-http-request :crowberto :put 400 (str "ee/card-test/" b-eid) {:name "A"}))))
        (testing "and the refused requests renamed nothing"
          (is (= "B" (t2/select-one-fn :name :model/CardTest :id b))))
        (testing "control: a rename onto a free name is saved"
          (is (=? {:id b :name "C"} (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" b) {:name "C"})))
          (is (= "C" (t2/select-one-fn :name :model/CardTest :id b))))))))

(deftest put-that-moves-a-test-onto-a-card-with-a-test-of-its-name-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id}  (card)
                     :model/Card     {other-id :id} (card)
                     :model/CardTest {a :id}        {:card_id other-id :name "A" :inputs inputs :expectations expectations}
                     :model/CardTest {b :id}        {:card_id card-id :name "A" :inputs inputs :expectations expectations}]
        (let [path (str "ee/card-test/" b)]
          (testing "a move onto a card that has a test of the name is refused"
            (is (= {:message    (format "This card already has a test named \"A\", with id %d." a)
                    :error-code "card-test.duplicate-name"}
                   (mt/user-http-request :crowberto :put 400 path {:card_id other-id}))))
          (testing "and the test stays on its card"
            (is (= card-id (t2/select-one-fn :card_id :model/CardTest :id b))))
          (testing "control: the same move with a free name is saved"
            (is (=? {:card_id other-id :name "B"}
                    (mt/user-http-request :crowberto :put 200 path {:card_id other-id :name "B"})))))))))

(deftest unsaved-run-endpoint-does-not-exist-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card {card-id :id} (card)]
      (testing "a card test runs only as a saved test"
        (mt/user-http-request :crowberto :post 404 "ee/card-test/run"
                              {:card {:dataset_query (:dataset_query (card))} :test (dissoc (body card-id) :card_id)})))))

(deftest a-test-of-a-missing-card-is-refused-as-forbidden-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} (card)
                     :model/CardTest {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
        (let [missing-id (inc (t2/select-one-fn :max-id [:model/Card [[:max :id] :max-id]]))]
          (testing "even for an admin, the permission check refuses a card that does not exist"
            (mt/user-http-request :crowberto :post 403 "ee/card-test" (body missing-id))
            (mt/user-http-request :crowberto :put 403 (str "ee/card-test/" test-id) {:card_id missing-id}))
          (testing "control: the same requests on the existing card succeed"
            (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" test-id) {:card_id card-id})))))))

(deftest card-test-of-card-with-no-query-is-forbidden-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id} (assoc (card) :dataset_query {})
                   :model/CardTest {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
      (let [tests #(t2/select :model/CardTest :card_id card-id)
            runs  #(t2/count :model/DataTestRun :test_type "card" :test_id test-id)
            before (tests)]
        (testing "premise: the card has no query"
          (is (= {} (t2/select-one-fn :dataset_query :model/Card :id card-id))))
        (testing "an admin may not create a test of it, run one, or edit its inputs: its query names no database"
          (mt/user-http-request :crowberto :post 403 "ee/card-test" (body card-id))
          (let [runs-before (runs)]
            (mt/user-http-request :crowberto :post 403 (str "ee/card-test/" test-id "/run"))
            (is (= runs-before (runs))))
          (mt/user-http-request :crowberto :put 403 (str "ee/card-test/" test-id)
                                {:inputs [(assoc (first inputs) :rows [{"id" 2 "name" "def"}])]})
          (testing "and the refused requests created and changed no test"
            (is (= before (tests)))))))))

(deftest archived-card-with-no-query-refusals-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id} (assoc (card) :dataset_query {} :archived true)
                   :model/CardTest {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
      (let [path  (str "ee/card-test/" test-id)
            tests #(t2/select :model/CardTest :card_id card-id)
            before (tests)]
        (testing "premise: the card is archived and has no query"
          (is (=? {:archived true :dataset_query {}} (t2/select-one :model/Card :id card-id))))
        (testing "creating a test and editing its inputs are forbidden: the query names no database"
          (mt/user-http-request :crowberto :post 403 "ee/card-test" (body card-id))
          (mt/user-http-request :crowberto :put 403 path {:inputs [(assoc (first inputs) :rows [{"id" 2 "name" "def"}])]}))
        (testing "an edit of the name is refused because the card has no query"
          (is (=? {:error-code "card-test.uncompilable-subject"}
                  (mt/user-http-request :crowberto :put 422 path {:name "Renamed"}))))
        (testing "the refused requests created and changed no test"
          (is (= before (tests))))))))

(deftest card-test-of-audit-database-card-is-forbidden-test
  (audit-test/with-audit-db-restoration!
    (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
      (let [mp     (lib-be/application-database-metadata-provider audit/audit-db-id)
            view   (t2/select-one :model/Table :db_id audit/audit-db-id {:where [:= [:lower :name] "v_users"]})
            query  (lib/query mp (lib.metadata/table mp (:id view)))
            audit-inputs [{:table {:schema (:schema view) :name (:name view)} :format "sql" :sql "SELECT 1"}]]
        (mt/with-temp [:model/Card     {card-id :id} {:name "Audit users" :dataset_query query}
                       :model/CardTest {test-id :id} {:card_id card-id :inputs audit-inputs :expectations expectations}]
          (testing "premise: the card's query is on the audit database"
            (is (= audit/audit-db-id (t2/select-one-fn :database_id :model/Card :id card-id))))
          (testing "an admin may not create a test of it, and the refused create writes no test"
            (let [tests  #(t2/select-pks-set :model/CardTest :card_id card-id)
                  before (tests)]
              (mt/user-http-request :crowberto :post 403 "ee/card-test"
                                    {:card_id card-id :name "My test" :inputs audit-inputs :expectations expectations})
              (is (= before (tests)))))
          (testing "an admin may not run a test of it, and the refused run is not recorded"
            (mt/user-http-request :crowberto :post 403 (str "ee/card-test/" test-id "/run"))
            (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id)))))))))

(deftest card-test-update-on-or-onto-audit-database-card-is-forbidden-test
  (mt/test-driver :postgres
    (audit-test/with-audit-db-restoration!
      (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
        (let [mp           (lib-be/application-database-metadata-provider audit/audit-db-id)
              view         (t2/select-one :model/Table :db_id audit/audit-db-id {:where [:= [:lower :name] "v_users"]})
              audit-query  (lib/query mp (lib.metadata/table mp (:id view)))
              audit-inputs [{:table {:schema (:schema view) :name (:name view)} :format "sql" :sql "SELECT 1"}]]
          (mt/with-temp [:model/Card     {card-id :id}       (card)
                         :model/Card     {audit-card-id :id} {:name "Audit users" :dataset_query audit-query}
                         :model/CardTest {test-id :id}       {:card_id card-id :inputs inputs :expectations expectations}
                         :model/CardTest {audit-test-id :id} {:card_id audit-card-id :inputs audit-inputs :expectations expectations}]
            (let [state  #(t2/select-fn-set (juxt :id :card_id :inputs) :model/CardTest :id [:in [test-id audit-test-id]])
                  before (state)]
              (testing "control: the same admin may change a test of an ordinary card"
                (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" test-id) {:name "Renamed"})
                (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" test-id)
                                      {:inputs [(assoc (first inputs) :rows [{"id" 2 "name" "def"}])]}))
              (t2/update! :model/CardTest :id test-id {:inputs inputs})
              (testing "an admin may not move a test onto an audit-database card"
                (mt/user-http-request :crowberto :put 403 (str "ee/card-test/" test-id)
                                      {:card_id audit-card-id :inputs audit-inputs}))
              (testing "an admin may not change the inputs of a test of an audit-database card"
                (mt/user-http-request :crowberto :put 403 (str "ee/card-test/" audit-test-id)
                                      {:inputs [(assoc (first audit-inputs) :sql "SELECT 2")]}))
              (testing "the refused requests changed no test's card or inputs"
                (is (= before (state)))))))))))

(deftest write-endpoints-refuse-a-test-that-could-not-run-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} (card)
                     :model/CardTest {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
        (testing "POST refuses a test missing an input, under the card-test error prefix"
          (let [response (mt/user-http-request :crowberto :post 400 "ee/card-test" (assoc (body card-id) :inputs []))]
            (is (= "card-test.missing-inputs" (:error-code response)))
            (is (= ["public.people"] (:tables response)))))
        (testing "POST refuses a test with no expectations"
          (is (= "card-test.no-expectations"
                 (:error-code (mt/user-http-request :crowberto :post 400 "ee/card-test" (assoc (body card-id) :expectations []))))))
        (testing "PUT refuses a change that makes the test unrunnable, and keeps the test"
          (is (= "card-test.missing-inputs"
                 (:error-code (mt/user-http-request :crowberto :put 400 (str "ee/card-test/" test-id) {:inputs []}))))
          (is (= 1 (count (:inputs (t2/select-one :model/CardTest :id test-id))))))))))

(deftest a-test-whose-expectation-names-one-table-under-two-catalogs-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} (card)]
        (let [post! (fn [status test-name sql]
                      (mt/user-http-request :crowberto :post status "ee/card-test"
                                            (assoc (body card-id)
                                                   :name         test-name
                                                   :expectations [{:type "empty" :name "same rows" :sql sql}])))]
          (testing "control: a test whose expectation names the table under one catalog is saved"
            (let [created (post! 200 "one catalog" "SELECT id FROM erp.public.people EXCEPT SELECT id FROM erp.public.people")]
              (try
                (is (t2/exists? :model/CardTest :id (:id created)))
                (finally
                  (t2/delete! :model/CardTest :id (:id created))))))
          (testing "POST refuses a test whose expectation names the table under two catalogs, and saves nothing"
            (let [response (post! 400 "two catalogs"
                                  "SELECT id FROM erp.public.people EXCEPT SELECT id FROM archive.public.people")]
              (is (=? {:error-code "card-test.ambiguous-catalog"
                       :tables     ["public.people"]
                       :catalogs   {(keyword "public.people") ["archive" "erp"]}
                       :message    "The SQL of expectation \"same rows\" reads one table from more than one catalog, the name written before the schema: public.people (archive, erp). A test input stands in for a table by its schema and name alone, so the test cannot tell which tables the SQL names. Read each table from one catalog."}
                      response))
              (is (not (t2/exists? :model/CardTest :name "two catalogs"))))))))))

(deftest now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [mp (mt/metadata-provider)]
        ;; The query reads only the columns `inputs` declares.
        (mt/with-temp [:model/Card {mbql-id :id}   {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                                                       (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))
                                                                                         (lib.metadata/field mp (mt/id :people :name))]))}
                       :model/Card {native-id :id} (card)]
          (mt/with-model-cleanup [:model/CardTest]
            (let [created (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                (assoc (body mbql-id) :now "2026-10-13T09:00:00+09:00"))
                  path    (str "ee/card-test/" (:id created))]
              (testing "POST saves `now` as the moment it names"
                (is (= (t/instant "2026-10-13T00:00:00Z") (t/instant (:now created))))
                (is (= (t/instant "2026-10-13T00:00:00Z")
                       (t/instant (:now (mt/user-http-request :crowberto :get 200 path))))))
              (testing "PUT with a null `now` returns the test to the real clock"
                (is (=? {:now nil} (mt/user-http-request :crowberto :put 200 path {:now nil}))))
              (let [refusals (fn [now]
                               (-> (mt/user-http-request :crowberto :post 400 "ee/card-test" (assoc (body mbql-id) :now now))
                                   (get-in [:specific-errors :now])
                                   vec))]
                (testing "a date-time without an offset is refused, since it names no moment, and only for that"
                  (let [[refusal & more] (refusals "2026-10-13T00:00:00")]
                    (is (empty? more))
                    (is (re-find #"with an offset" refusal))))
                (testing "a moment an app DB cannot store is refused, and only for that"
                  (let [[refusal & more] (refusals "2040-01-01T00:00:00Z")]
                    (is (empty? more))
                    (is (re-find #"inclusive" refusal)))))
              (testing "`now` on a test of a native card is refused, as it is saved"
                (is (= "card-test.now-on-native-sql"
                       (:error-code (mt/user-http-request :crowberto :post 501 "ee/card-test"
                                                          (assoc (body native-id) :now "2026-10-13T00:00:00Z")))))
                (testing "and as it is changed"
                  (mt/with-temp [:model/CardTest {native-test-id :id} {:card_id native-id :inputs inputs :expectations expectations}]
                    (is (= "card-test.now-on-native-sql"
                           (:error-code (mt/user-http-request :crowberto :put 501 (str "ee/card-test/" native-test-id)
                                                              {:now "2026-10-13T00:00:00Z"}))))
                    (is (nil? (t2/select-one-fn :now :model/CardTest :id native-test-id)))))))))))))

(deftest run-saved-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      ;; A run counts as the test's run only if it started after the test was created. The with-temp default for
      ;; `created_at` is the JVM's clock and the run's start time is the app DB's, so the test is dated in the past.
      (mt/with-temp [:model/Card     {card-id :id} (card)
                     :model/CardTest {test-id :id} {:card_id      card-id
                                                    :inputs       inputs
                                                    :expectations expectations
                                                    :created_at   #t "2025-01-01T00:00:00Z"}]
        (let [path (str "ee/card-test/" test-id)]
          (try
            (testing "a run reports each expectation"
              (is (=? {:status       "passed"
                       :expectations [{:name "no other rows" :status "passed"}]}
                      (mt/user-http-request :crowberto :post 200 (str path "/run")))))
            (testing "the run is the test's newest run, and is in the run history of the test"
              (let [{:keys [last_run]} (mt/user-http-request :crowberto :get 200 path)]
                (is (=? {:test_type "card" :test_id test-id :status "passed"} last_run))
                (is (= [(:id last_run)]
                       (map :id (:data (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                             :test-type "card" :test-id test-id)))))))
            (testing "a run refused by the runner publishes the card-test prefix"
              (t2/update! :model/CardTest :id test-id {:inputs []})
              (is (= "card-test.missing-inputs"
                     (:error-code (mt/user-http-request :crowberto :post 400 (str path "/run"))))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))

(deftest run-history-of-card-tests-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {coll-id :id} {}
                     :model/Card        {card-id :id} (card coll-id)
                     :model/CardTest    {test-id :id} {:card_id card-id}
                     :model/DataTestRun {run-id :id}  {:test_type :card :test_id test-id}]
        (testing "the runs of a card test are listed by its type and id"
          (is (= [run-id] (map :id (:data (mt/user-http-request :crowberto :get 200 "ee/data-test-run"
                                                                :test-type "card" :test-id test-id))))))
        (testing "the read check follows the card"
          (mt/user-http-request :rasta :get 403 "ee/data-test-run" :test-type "card" :test-id test-id))))))

(deftest list-needs-data-studio-access-test
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id}        {}
                     :model/Collection {hidden-coll-id :id} {}
                     :model/Card       {card-id :id}        (card coll-id)
                     :model/Card       {hidden-card-id :id} (card hidden-coll-id)
                     :model/CardTest   {test-id :id}        {:card_id card-id}
                     :model/CardTest   {hidden-test-id :id} {:card_id hidden-card-id}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (testing "a user who can read the card but not enter Data Studio cannot list card tests"
          (is (= test-id (:id (mt/user-http-request :rasta :get 200 (str "ee/card-test/" test-id)))))
          (mt/user-http-request :rasta :get 403 "ee/card-test"))
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "a user who can enter Data Studio lists the tests of the cards they can read, and only those"
            (let [listed (set (map :id (mt/user-http-request :lucky :get 200 "ee/card-test")))]
              (is (contains? listed test-id))
              (is (not (contains? listed hidden-test-id))))))))))

(deftest permissions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card       {card-id :id} (card coll-id)
                         :model/CardTest   {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
            (let [path (str "ee/card-test/" test-id)]
              (try
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                              :perms/create-queries :query-builder-and-native}
                  (testing "no collection access to the card: 403 on get and on run"
                    (mt/user-http-request :rasta :get 403 path)
                    (mt/user-http-request :rasta :post 403 (str path "/run")))
                  (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
                  (testing "collection read and native queries: get, run and create, but not update or delete"
                    (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))
                    (is (= "passed" (:status (mt/user-http-request :rasta :post 200 (str path "/run")))))
                    (let [created (mt/user-http-request :rasta :post 200 "ee/card-test" (body card-id))]
                      (t2/delete! :model/CardTest :id (:id created)))
                    (mt/user-http-request :rasta :put 403 path {:name "nope"})
                    (mt/user-http-request :rasta :delete 403 path))
                  (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
                  (testing "collection write and native queries: create and update"
                    (let [created (mt/user-http-request :rasta :post 200 "ee/card-test" (body card-id))]
                      (t2/delete! :model/CardTest :id (:id created)))
                    (is (=? {:name "renamed"} (mt/user-http-request :rasta :put 200 path {:name "renamed"})))))
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                              :perms/create-queries :query-builder}
                  (testing "no native queries on the card's database: 403 on create and on run"
                    (mt/user-http-request :rasta :post 403 "ee/card-test" (body card-id))
                    (mt/user-http-request :rasta :post 403 (str path "/run"))
                    (is (= test-id (:id (mt/user-http-request :rasta :get 200 path))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))))

(def ^:private can-run-flags (partial data-testing.test-util/can-run-flags :card))

(defn- fixture-input
  [fixture-eid]
  [{:table {:schema "public" :name "people"} :format "fixture" :fixture_id fixture-eid}])

(defn- people-fixture
  [fixture-name]
  {:name fixture-name :columns (data-testing.test-util/id+name) :fixture_rows [{"id" 1 "name" "abc"}]})

(defn- do-with-a-card-a-data-analyst-may-read!
  [card-of create-queries f]
  (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Collection {coll-id :id} {}
                       :model/Card       {card-id :id} (card-of coll-id)
                       :model/CardTest   {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}
                       :model/CardTest   _             {:card_id card-id :inputs inputs :expectations expectations}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (mt/with-model-cleanup [:model/DataTestRun]
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id)
                {:perms/view-data      :unrestricted
                 :perms/create-queries create-queries}
                (f {:coll-id coll-id :card-id card-id :test-id test-id})))))))))

(deftest can-run-is-true-for-a-user-who-may-run-the-card-and-write-native-queries-test
  (mt/test-driver :postgres
    (do-with-a-card-a-data-analyst-may-read!
     card
     :query-builder-and-native
     (fn [{:keys [card-id test-id]}]
       (testing "true, and the run is accepted"
         (is (= {:get true :list true} (can-run-flags :lucky card-id test-id)))
         (mt/user-http-request :lucky :post 200 (str "ee/card-test/" test-id "/run")))
       (testing "every listed test carries the flag"
         (is (= [true true]
                (map :can_run (mt/user-http-request :lucky :get 200 "ee/card-test" :card-id card-id)))))))))

(deftest can-run-is-false-for-a-card-whose-query-reads-a-card-the-user-cannot-read-test
  (mt/test-driver :postgres
    (do-with-a-card-a-data-analyst-may-read!
     card
     :query-builder-and-native
     (fn [{:keys [coll-id card-id test-id]}]
       (mt/with-temp [:model/Collection {hidden-coll-id :id} {}
                      :model/Card       {hidden-id :id}      (card hidden-coll-id)]
         (let [tag   (str "#" hidden-id "-people")
               query (-> (lib/native-query (mt/metadata-provider) (str "SELECT * FROM {{" tag "}}"))
                         (lib/with-template-tags {tag {:type         :card
                                                       :name         tag
                                                       :display-name tag
                                                       :id           (str (random-uuid))
                                                       :card-id      hidden-id}}))]
           (mt/with-temp [:model/Card     {outer-id :id}      {:name          "Outer"
                                                               :collection_id coll-id
                                                               :dataset_query query}
                          :model/CardTest {outer-test-id :id} {:card_id      outer-id
                                                               :inputs       inputs
                                                               :expectations expectations}]
             (testing "control: the test of the card that reads no other card: true"
               (is (= {:get true :list true} (can-run-flags :lucky card-id test-id))))
             (testing "false, and the run is refused"
               (is (= {:get false :list false} (can-run-flags :lucky outer-id outer-test-id)))
               (mt/user-http-request :lucky :post 403 (str "ee/card-test/" outer-test-id "/run"))))))))))

(deftest can-run-is-false-for-a-user-who-may-not-write-native-queries-on-the-database-of-the-card-test
  (mt/test-driver :postgres
    (do-with-a-card-a-data-analyst-may-read!
     mbql-card
     :query-builder
     (fn [{:keys [card-id test-id]}]
       (testing "premise: the user may run the card's own query"
         (is (= "completed" (:status (mt/user-http-request :lucky :post 202 (str "card/" card-id "/query"))))))
       (testing "false, and the run is refused"
         (is (= {:get false :list false} (can-run-flags :lucky card-id test-id)))
         (mt/user-http-request :lucky :post 403 (str "ee/card-test/" test-id "/run")))))
    (testing "control: with native queries on that database: true"
      (do-with-a-card-a-data-analyst-may-read!
       mbql-card
       :query-builder-and-native
       (fn [{:keys [card-id test-id]}]
         (is (= {:get true :list true} (can-run-flags :lucky card-id test-id))))))))

(deftest can-run-of-a-batch-is-answered-for-each-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card        {card-id :id}                           (card)
                     :model/TestFixture {kept-eid :entity_id}                   (people-fixture "kept people")
                     :model/TestFixture {removed-id :id removed-eid :entity_id} (people-fixture "removed people")
                     :model/CardTest    rows-test                               {:card_id      card-id
                                                                                 :inputs       inputs
                                                                                 :expectations expectations}
                     :model/CardTest    fixture-test                            {:card_id      card-id
                                                                                 :inputs       (fixture-input kept-eid)
                                                                                 :expectations expectations}
                     :model/CardTest    removed-test                            {:card_id      card-id
                                                                                 :inputs       (fixture-input removed-eid)
                                                                                 :expectations expectations}]
        (t2/delete! :model/TestFixture :id removed-id)
        (let [can-run (fn [user card-tests]
                        (mt/with-test-user user
                          (mapv :can_run (t2/hydrate card-tests :can_run))))]
          (testing "an admin may run every test but the one whose fixture is missing, in either order"
            (is (= [true true false] (can-run :crowberto [rows-test fixture-test removed-test])))
            (is (= [false true true] (can-run :crowberto [removed-test fixture-test rows-test]))))
          (testing "a user who may not read fixtures may run only the test whose inputs are rows, in either order"
            (is (= [true false false] (can-run :rasta [rows-test fixture-test removed-test])))
            (is (= [false false true] (can-run :rasta [removed-test fixture-test rows-test])))))))))

(deftest list-endpoint-statements-do-not-grow-with-the-tests-of-a-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Card        {one-test-card-id :id}    (card)
                     :model/Card        {three-tests-card-id :id} (card)
                     :model/TestFixture {eid-1 :entity_id}        (people-fixture "people 1")
                     :model/TestFixture {eid-2 :entity_id}        (people-fixture "people 2")
                     :model/TestFixture {eid-3 :entity_id}        (people-fixture "people 3")
                     :model/CardTest    _                         {:card_id one-test-card-id :inputs (fixture-input eid-1)}
                     :model/CardTest    _                         {:card_id three-tests-card-id :inputs (fixture-input eid-1)}
                     :model/CardTest    _                         {:card_id three-tests-card-id :inputs (fixture-input eid-2)}
                     :model/CardTest    _                         {:card_id three-tests-card-id :inputs (fixture-input eid-3)}]
        (data-testing.test-util/check-list-statements-do-not-grow! :card one-test-card-id three-tests-card-id)))))

(deftest card-run-endpoint-needs-native-queries-on-mbql-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card       {card-id :id} (mbql-card coll-id)
                         :model/CardTest   {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
            (let [path (str "ee/card-test/" test-id "/run")
                  runs #(t2/count :model/DataTestRun :test_type "card" :test_id test-id)]
              (try
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                              :perms/create-queries :query-builder}
                  (testing "premise: the user may run the card itself"
                    (is (true? (mt/with-current-user (mt/user->id :rasta)
                                 (mi/can-query? (t2/hydrate (t2/select-one :model/Card :id card-id) :can_query))))))
                  (testing "without native queries on the card's database, the run is refused and records no run"
                    (let [before (runs)]
                      (is (= "You don't have permissions to do that."
                             (mt/user-http-request :rasta :post 403 path)))
                      (is (= before (runs))))))
                (testing "control: with native queries, the same user runs it and the run is recorded"
                  (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                                :perms/create-queries :query-builder-and-native}
                    (let [before (runs)]
                      (is (= "passed" (:status (mt/user-http-request :rasta :post 200 path))))
                      (is (= (inc before) (runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))))

(deftest tests-of-a-card-referencing-an-unreadable-card-are-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-temp [:model/Collection {coll-id :id}        {}
                         :model/Collection {hidden-coll-id :id} {}
                         :model/Card       {hidden-id :id}      (card hidden-coll-id)]
            (let [tag     (str "#" hidden-id "-people")
                  query   (-> (lib/native-query (mt/metadata-provider) (str "SELECT * FROM {{" tag "}} AS p"))
                              (lib/with-template-tags {tag {:type         :card
                                                            :name         tag
                                                            :display-name tag
                                                            :id           (str (random-uuid))
                                                            :card-id      hidden-id}}))
                  created (atom [])]
              (mt/with-temp [:model/Card     {card-id :id} {:name "Outer" :collection_id coll-id :dataset_query query}
                             :model/CardTest {test-id :id} {:card_id      card-id
                                                            :inputs       inputs
                                                            :expectations expectations
                                                            :created_at   #t "2025-01-01T00:00:00Z"}]
                (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
                (try
                  (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                                :perms/create-queries :query-builder-and-native}
                    (testing "premise: the user cannot read the referenced card, so cannot run the card"
                      (mt/user-http-request :rasta :get 403 (str "card/" hidden-id))
                      (is (= "failed" (:status (mt/user-http-request :rasta :post 403 (str "card/" card-id "/query"))))))
                    (testing "creating and running a test of the card are refused"
                      (let [response (mt/user-http-request :rasta :post "ee/card-test" (body card-id))]
                        (when-let [id (:id response)] (swap! created conj id))
                        (is (= "You don't have permissions to do that." response)))
                      (mt/user-http-request :rasta :post 403 (str "ee/card-test/" test-id "/run")))
                    (perms/grant-collection-read-permissions! (perms-group/all-users) hidden-coll-id)
                    (testing "once the referenced card is readable, the card runs, and its tests are created and run"
                      (is (= "completed" (:status (mt/user-http-request :rasta :post 202 (str "card/" card-id "/query")))))
                      (swap! created conj (:id (mt/user-http-request :rasta :post 200 "ee/card-test" (body card-id))))
                      (is (= "passed" (:status (mt/user-http-request :rasta :post 200 (str "ee/card-test/" test-id "/run")))))))
                  (finally
                    (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id)
                    (when (seq @created)
                      (t2/delete! :model/CardTest :id [:in @created]))))))))))))

(deftest a-test-whose-input-lacks-a-column-the-card-reads-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} (card)]
        (testing "create refuses an input lacking a column the card's query reads, naming it, and saves nothing"
          (is (=? {:error-code "card-test.missing-input-columns"
                   :columns    {:public.people ["name"]}}
                  (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                        (assoc (body card-id)
                                               :name   "id only"
                                               :inputs [(assoc (first inputs)
                                                               :columns [{:name "id" :cast_type "INTEGER"}]
                                                               :rows    [{"id" 1}])]))))
          (is (not (t2/exists? :model/CardTest :name "id only"))))
        (testing "control: an input declaring every column the card's query reads is saved"
          (t2/delete! :model/CardTest :id (:id (mt/user-http-request :crowberto :post 200 "ee/card-test" (body card-id)))))
        (testing "the input's table is found in Metabase's metadata whatever the case of its name"
          (is (=? {:error-code "card-test.missing-input-columns"
                   :columns    {:public.PEOPLE ["name"]}}
                  (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                        (assoc (body card-id) :inputs [(-> (first inputs)
                                                                           (assoc-in [:table :name] "PEOPLE")
                                                                           (assoc :columns [{:name "id" :cast_type "INTEGER"}]
                                                                                  :rows    [{"id" 1}]))])))))))))

(deftest the-missing-columns-check-skips-a-table-that-metabase-hides-test
  (mt/test-driver :postgres
    ;; Pins the documented exception: the check reads metadata that leaves hidden tables out. Turns red when the check
    ;; covers them.
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} (card)]
        (mt/with-temp-vals-in-db :model/Table (mt/id :people) {:data_layer :hidden}
          (testing "an input for a table that Metabase hides, lacking a column the card reads, is saved"
            (t2/delete! :model/CardTest
                        :id (:id (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                       (assoc (body card-id)
                                                              :inputs [(assoc (first inputs)
                                                                              :columns [{:name "id" :cast_type "INTEGER"}]
                                                                              :rows    [{"id" 1}])]))))))))))

(deftest the-database-s-case-rule-decides-whether-a-declared-column-name-matches-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} (card)]
        (let [upper-case [(assoc (first inputs)
                                 :columns [{:name "ID" :cast_type "INTEGER"} {:name "NAME" :cast_type "VARCHAR"}]
                                 :rows    [{"ID" 1 "NAME" "abc"}])]
              create     (fn [status]
                           (mt/user-http-request :crowberto :post status "ee/card-test"
                                                 (assoc (body card-id) :name "upper case" :inputs upper-case)))]
          (testing "on Postgres, which keeps the case of column names, names that differ from the table's only in case are missing"
            (is (=? {:error-code "card-test.missing-input-columns"
                     :columns    {:public.people ["id" "name"]}}
                    (create 400)))
            (is (not (t2/exists? :model/CardTest :name "upper case"))))
          (testing "on a database that ignores case, the same names are the table's columns, and the test is saved"
            ;; Stands in for the databases that ignore case in column names, which no test of this namespace runs on.
            (with-redefs [data-testing.u/column-names-ignore-case? (constantly true)]
              (t2/delete! :model/CardTest :id (:id (create 200))))))))))

(deftest tests-of-an-archived-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id}   (card)
                     :model/Card     {active-id :id} (card)
                     :model/CardTest {test-id :id}   {:card_id      card-id
                                                      :inputs       inputs
                                                      :expectations expectations
                                                      :created_at   #t "2025-01-01T00:00:00Z"}]
        (let [path      (str "ee/card-test/" test-id)
              run-ids   (atom #{})
              test-name (t2/select-one-fn :name :model/CardTest :id test-id)
              listed    (fn [& params]
                          (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 "ee/card-test" params)))]
          (try
            (t2/update! :model/Card :id card-id {:archived true})
            (testing "the list leaves the test out, unless asked to include archived subjects"
              (is (not (contains? (listed) test-id)))
              (is (not (contains? (listed :card-id card-id) test-id)))
              (is (contains? (listed :include-archived true) test-id))
              (is (contains? (listed :card-id card-id :include-archived true) test-id)))
            (testing "the test is still readable by id"
              (is (=? {:id test-id} (mt/user-http-request :crowberto :get 200 path))))
            (testing "a run is refused, and records no run"
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 (str path "/run"))))
              (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id))))
            (testing "a new test of the card is refused"
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 "ee/card-test" (body card-id)))))
            (testing "an edit that keeps the test on the card is refused, and changes nothing"
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :put 422 path {:name "Renamed"})))
              (is (= test-name (t2/select-one-fn :name :model/CardTest :id test-id))))
            (testing "after the card is restored, the test is listed and runs"
              (t2/update! :model/Card :id card-id {:archived false})
              (is (contains? (listed) test-id))
              (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
            (testing "moving the test off an archived card, onto an active one, is allowed"
              (t2/update! :model/Card :id card-id {:archived true})
              (is (=? {:card_id active-id} (mt/user-http-request :crowberto :put 200 path {:card_id active-id}))))
            (testing "moving the test back onto the archived card is refused"
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :put 422 path {:card_id card-id}))))
            (testing "a test of an archived card can be deleted"
              ;; Deleting the test clears `test_id` on its runs, so the cleanup below finds them by id.
              (reset! run-ids (t2/select-pks-set :model/DataTestRun :test_type "card" :test_id test-id))
              (t2/update! :model/CardTest :id test-id {:card_id card-id})
              (mt/user-http-request :crowberto :delete 204 path)
              (is (not (t2/exists? :model/CardTest :id test-id))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id)
              (when (seq @run-ids)
                (t2/delete! :model/DataTestRun :id [:in @run-ids])))))))))

(deftest can-run-is-false-for-a-test-of-an-archived-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} (card)
                     :model/CardTest {test-id :id} {:card_id card-id :inputs inputs :expectations expectations}]
        (let [path    (str "ee/card-test/" test-id)
              can-run #(can-run-flags :crowberto card-id test-id)]
          (mt/with-model-cleanup [:model/DataTestRun]
            (testing "before the card is archived: true, and the run is accepted"
              (is (= {:get true :list true} (can-run)))
              (mt/user-http-request :crowberto :post 200 (str path "/run")))
            (t2/update! :model/Card :id card-id {:archived true})
            (testing "after the card is archived: the run is refused, and can_run is false"
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 (str path "/run"))))
              (is (= {:get false :list false} (can-run))))))))))

(deftest can-run-is-false-when-the-user-may-not-read-a-fixture-input-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card        {card-id :id}            (card)
                     :model/TestFixture {fixture-eid :entity_id} (people-fixture "people")
                     :model/CardTest    {rows-test-id :id}       {:card_id      card-id
                                                                  :inputs       inputs
                                                                  :expectations expectations}
                     :model/CardTest    {fixture-test-id :id}    {:card_id      card-id
                                                                  :inputs       (fixture-input fixture-eid)
                                                                  :expectations expectations}]
        (let [can-run (fn [user test-id]
                        (:can_run (mt/user-http-request user :get 200 (str "ee/card-test/" test-id))))
              run     (fn [user status test-id]
                        (mt/user-http-request user :post status (str "ee/card-test/" test-id "/run")))]
          (mt/with-model-cleanup [:model/DataTestRun]
            (testing (str "a user without Data Studio access runs a test whose inputs are rows: true, "
                          "and the run is accepted")
              (is (true? (can-run :rasta rows-test-id)))
              (run :rasta 200 rows-test-id))
            (testing "an admin runs the test whose input names a fixture: true, and the run is accepted"
              (is (true? (can-run :crowberto fixture-test-id)))
              (run :crowberto 200 fixture-test-id))
            (testing (str "a user without Data Studio access may not read test fixtures: "
                          "the run is refused, and can_run is false")
              (is (=? {:error-code "card-test.unreadable-fixture"}
                      (run :rasta 403 fixture-test-id)))
              (is (false? (can-run :rasta fixture-test-id))))))))))

(deftest can-run-is-true-for-a-data-analyst-on-a-test-whose-input-names-a-fixture-test
  (mt/test-driver :postgres
    (do-with-a-card-a-data-analyst-may-read!
     card
     :query-builder-and-native
     (fn [{:keys [card-id test-id]}]
       (mt/with-temp [:model/TestFixture {fixture-eid :entity_id} (people-fixture "people")
                      :model/CardTest    {fixture-test-id :id}    {:card_id      card-id
                                                                   :inputs       (fixture-input fixture-eid)
                                                                   :expectations expectations}]
         (let [get-can-run (fn [user test-id]
                             (:can_run (mt/user-http-request user :get 200 (str "ee/card-test/" test-id))))]
           (testing "control: a user who is neither admin nor data analyst may run the test whose inputs are rows"
             (is (true? (get-can-run :rasta test-id))))
           (testing "an admin: true"
             (is (= {:get true :list true} (can-run-flags :crowberto card-id fixture-test-id))))
           (testing "a data analyst: true, and the run is accepted"
             (is (= {:get true :list true} (can-run-flags :lucky card-id fixture-test-id)))
             (mt/user-http-request :lucky :post 200 (str "ee/card-test/" fixture-test-id "/run")))
           (testing (str "a user who is neither, with the same data and collection permissions: false, and the run "
                         "is refused; the list refuses that user, who cannot enter Data Studio")
             (is (false? (get-can-run :rasta fixture-test-id)))
             (is (=? {:error-code "card-test.unreadable-fixture"}
                     (mt/user-http-request :rasta :post 403 (str "ee/card-test/" fixture-test-id "/run"))))
             (mt/user-http-request :rasta :get 403 "ee/card-test" :card-id card-id))))))))

(deftest can-run-is-false-on-a-router-for-every-user-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing :database-routing}
      (mt/with-temp [:model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}
                     :model/Card           {card-id :id} (card)
                     :model/CardTest       {test-id :id} {:card_id      card-id
                                                          :inputs       inputs
                                                          :expectations expectations}]
        (let [can-run (fn [user]
                        (:can_run (mt/user-http-request user :get 200 (str "ee/card-test/" test-id))))
              run     (fn [user status]
                        (mt/user-http-request user :post status (str "ee/card-test/" test-id "/run")))]
          (mt/with-model-cleanup [:model/DataTestRun]
            (testing "a user whom routing gives a connection: false, and the run is refused for routing"
              (doseq [[user attributes] [[:rasta {"db_name" "__METABASE_ROUTER__"}]
                                         [:crowberto {}]]]
                (testing user
                  (met/with-user-attributes! user attributes
                    (is (false? (can-run user)))
                    (is (=? {:error-code "card-test.routing-database"} (run user 422)))))))
            (testing "a user whom routing gives no connection: false, and the run is refused as forbidden"
              (doseq [[user attributes] [[:rasta {}]
                                         [:rasta {"db_name" "no such destination"}]
                                         [:crowberto {"db_name" "no such destination"}]]]
                (testing [user attributes]
                  (met/with-user-attributes! user attributes
                    (is (false? (can-run user)))
                    (run user 403)))))
            (testing "no run is recorded"
              (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id test-id))))))))))

(deftest can-run-is-false-for-a-test-whose-fixture-is-missing-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card        {card-id :id}                           (card)
                     :model/TestFixture {kept-eid :entity_id}                   (people-fixture "kept people")
                     :model/TestFixture {removed-id :id removed-eid :entity_id} (people-fixture "removed people")
                     :model/CardTest    {kept-test-id :id}                      {:card_id      card-id
                                                                                 :inputs       (fixture-input kept-eid)
                                                                                 :expectations expectations}
                     :model/CardTest    {removed-test-id :id}                   {:card_id      card-id
                                                                                 :inputs       (fixture-input removed-eid)
                                                                                 :expectations expectations}]
        (t2/delete! :model/TestFixture :id removed-id)
        (mt/with-model-cleanup [:model/DataTestRun]
          (testing "control: a test whose fixture exists: true, and the run is accepted"
            (is (= {:get true :list true} (can-run-flags :crowberto card-id kept-test-id)))
            (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" kept-test-id "/run")))
          (testing "a test whose input names a fixture that no longer exists: the run is refused, and can_run is false"
            (is (=? {:error-code "card-test.missing-fixture"}
                    (mt/user-http-request :crowberto :post 400 (str "ee/card-test/" removed-test-id "/run"))))
            (is (= {:get false :list false} (can-run-flags :crowberto card-id removed-test-id)))))))))

(deftest a-revert-cannot-move-a-test-onto-an-archived-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {archived-id :id} (card)
                     :model/Card {active-id :id}   (card)]
        (let [test-id     (:id (mt/user-http-request :crowberto :post 200 "ee/card-test" (body archived-id)))
              path        (str "ee/card-test/" test-id)
              _           (mt/user-http-request :crowberto :put 200 path {:card_id active-id})
              creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" test-id))
                               (m/find-first :is_creation)
                               :id)]
          (try
            (t2/update! :model/Card :id archived-id {:archived true})
            (testing "a revert to the revision on the archived card is refused, and leaves the test where it is"
              (is (pos-int? creation-id))
              (is (=? {:error-code "card-test.archived-subject"}
                      (mt/user-http-request :crowberto :post 422 "revision/revert"
                                            {:entity "card-test" :id test-id :revision_id creation-id})))
              (is (= active-id (t2/select-one-fn :card_id :model/CardTest :id test-id))))
            (testing "control: once the card is restored, the same revert moves the test back"
              (t2/update! :model/Card :id archived-id {:archived false})
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "card-test" :id test-id :revision_id creation-id})
              (is (= archived-id (t2/select-one-fn :card_id :model/CardTest :id test-id))))
            (finally
              (t2/delete! :model/CardTest :id test-id))))))))

(deftest a-revert-to-a-state-that-an-edit-would-refuse-is-refused-card-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-temp [:model/Card {subject-id :id} (card)]
        ;; Created through the model, which does not validate, so that its creation revision has no inputs. A revision is
        ;; recorded only under a current user.
        (let [test-id     (mt/with-current-user (mt/user->id :crowberto)
                            (:id (first (data-testing.models.card-test/create-card-tests! [{:card_id      subject-id
                                                                                            :name         "No inputs"
                                                                                            :inputs       []
                                                                                            :expectations (mapv #(update % :type keyword) expectations)
                                                                                            :creator_id   (mt/user->id :crowberto)}]))))
              path        (str "ee/card-test/" test-id)
              creation-id (->> (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" test-id))
                               (m/find-first :is_creation)
                               :id)]
          (try
            (is (pos-int? creation-id) "premise: the test has a creation revision")
            (mt/user-http-request :crowberto :put 200 path {:inputs inputs})
            (testing "control: an edit back to no inputs is refused"
              (is (=? {:error-code "card-test.missing-inputs"}
                      (mt/user-http-request :crowberto :put 400 path {:inputs []}))))
            (testing "a revert to the creation revision is refused the same way, and leaves the inputs"
              (is (=? {:error-code "card-test.missing-inputs"}
                      (mt/user-http-request :crowberto :post 400 "revision/revert"
                                            {:entity "card-test" :id test-id :revision_id creation-id})))
              (is (= 1 (count (:inputs (t2/select-one :model/CardTest :id test-id))))))
            (testing "a revert of the name alone is not validated, so it succeeds where an edit of the inputs is refused"
              (let [revision-id (-> (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" test-id))
                                    first
                                    :id)]
                (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
                ;; The card now reads a column that the inputs lack.
                (t2/update! :model/Card :id subject-id
                            {:dataset_query (lib/native-query (mt/metadata-provider)
                                                              "SELECT id, name, email FROM public.people")})
                (testing "premise: an edit of the inputs is refused"
                  (is (=? {:error-code "card-test.missing-input-columns"}
                          (mt/user-http-request :crowberto :put 400 path {:inputs (data-testing.test-util/changed-inputs inputs)}))))
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity "card-test" :id test-id :revision_id revision-id})
                (is (= "No inputs" (t2/select-one-fn :name :model/CardTest :id test-id)))))
            (finally
              (t2/delete! :model/CardTest :id test-id))))))))

(deftest a-test-with-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (let [call        "CALL data_test_no_such_procedure()"
            native-card (fn [sql]
                          (assoc (card) :dataset_query (lib/native-query (mt/metadata-provider) sql)))
            calls       (fn [sql]
                          [{:type "empty" :name "calls" :sql sql}])
            refused     (fn [whose word]
                          {:error-code "card-test.unreadable-statement"
                           :statements [word]
                           :message    (data-testing.test-util/unreadable-statement-message whose word)})
            card-runs   #(t2/count :model/DataTestRun :test_type "card")]
        (mt/with-temp [:model/Card {card-id :id}  (card)
                       :model/Card {call-id :id}  (native-card call)
                       :model/Card {after-id :id} (native-card (str "SELECT id, name FROM public.people; " call))]
          (mt/with-model-cleanup [:model/CardTest]
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/card-test" (body card-id))
                  path          (str "ee/card-test/" test-id)
                  tests-before  (t2/count :model/CardTest)]
              (try
                (testing "control: a test of a SELECT, with an expectation that is a SELECT, is saved and runs"
                  (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                (testing "the save refuses a test of a card whose SQL is such a statement"
                  (is (= (refused "the query under test" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                               (assoc (body call-id) :inputs [])))))
                (testing "and of a card whose SQL holds one after a SELECT"
                  (is (= (refused "the query under test" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/card-test" (body after-id)))))
                (testing "the save refuses an expectation whose SQL is, or holds, such a statement, naming the expectation"
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                               (assoc (body card-id) :expectations (calls call)))))
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                               (assoc (body card-id)
                                                      :expectations (calls (str "SELECT * FROM {{output}} WHERE id <> 1; " call))))))
                  (is (= (refused "expectation \"calls\"" "SHOW")
                         (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                               (assoc (body card-id) :expectations (calls "SHOW search_path"))))))
                (testing "an update that gives the test such an expectation is refused, and the test keeps its expectations"
                  (is (= (refused "expectation \"calls\"" "CALL")
                         (mt/user-http-request :crowberto :put 400 path {:expectations (calls call)})))
                  (is (= ["no other rows"] (map :name (t2/select-one-fn :expectations :model/CardTest :id test-id)))))
                (testing "the refused saves stored no test"
                  (is (= tests-before (t2/count :model/CardTest))))
                (testing "the run of a stored test is refused the same way, and records no run"
                  (mt/with-temp [:model/CardTest {of-call :id}      {:card_id call-id :inputs [] :expectations expectations}
                                 :model/CardTest {calling :id}      {:card_id      card-id
                                                                     :inputs       inputs
                                                                     :expectations (calls call)}]
                    (let [runs-before (card-runs)]
                      (is (= (refused "the query under test" "CALL")
                             (mt/user-http-request :crowberto :post 400 (format "ee/card-test/%d/run" of-call))))
                      (is (= (refused "expectation \"calls\"" "CALL")
                             (mt/user-http-request :crowberto :post 400 (format "ee/card-test/%d/run" calling))))
                      (is (= runs-before (card-runs))))))
                (finally
                  (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))))

(deftest a-test-with-input-sql-that-holds-a-statement-the-parser-keeps-as-text-is-refused-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (data-testing.test-util/do-with-counted-procedure!
       (fn [called?]
         (let [call      "CALL data_test_counted_procedure()"
               one       "SELECT 1 AS id, 'abc' AS name"
               input     (fn [sql]
                           [{:table {:schema "public" :name "people"} :format "sql" :sql sql}])
               refused   {:error-code "card-test.unreadable-statement"
                          :statements ["CALL"]
                          :message    (data-testing.test-util/unreadable-input-statement-message "public.people" "CALL")}
               card-runs #(t2/count :model/DataTestRun :test_type "card")]
           (mt/with-temp [:model/Card {card-id :id} (card)]
             (mt/with-model-cleanup [:model/CardTest]
               (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                         (assoc (body card-id) :inputs (input one)))
                     path          (str "ee/card-test/" test-id)
                     tests-before  (t2/count :model/CardTest)]
                 (try
                   (testing "control: a test whose input is the rows of a SELECT is saved and runs"
                     (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                   (testing "control: an update to an input that is a VALUES list is taken, and the test runs"
                     (mt/user-http-request :crowberto :put 200 path
                                           {:inputs (input "SELECT * FROM (VALUES (1, 'abc')) AS v (id, name)")})
                     (is (=? {:status "passed"} (mt/user-http-request :crowberto :post 200 (str path "/run")))))
                   (testing "the save refuses an input whose SQL is such a statement, naming the input"
                     (is (= refused
                            (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                                  (assoc (body card-id) :inputs (input call))))))
                   (testing "and an input whose SQL holds one after a SELECT"
                     (is (= refused
                            (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                                  (assoc (body card-id) :inputs (input (str one "; " call)))))))
                   (testing "an update that gives the test such an input is refused, and the test keeps its input"
                     (is (= refused
                            (mt/user-http-request :crowberto :put 400 path {:inputs (input (str one "; " call))})))
                     (is (= ["SELECT * FROM (VALUES (1, 'abc')) AS v (id, name)"]
                            (map :sql (t2/select-one-fn :inputs :model/CardTest :id test-id)))))
                   (testing "the refused saves stored no test"
                     (is (= tests-before (t2/count :model/CardTest))))
                   (testing "the run of a stored test is refused the same way, and records no run"
                     (mt/with-temp [:model/CardTest {calling :id} {:card_id      card-id
                                                                   :inputs       (input (str one "; " call))
                                                                   :expectations expectations}]
                       (let [runs-before (card-runs)]
                         (is (= refused
                                (mt/user-http-request :crowberto :post 400 (format "ee/card-test/%d/run" calling))))
                         (is (= runs-before (card-runs))))))
                   (testing "the procedure was not called"
                     (is (false? (called?))))
                   (finally
                     (t2/delete! :model/DataTestRun :test_type "card" :test_id test-id))))))))))))

(deftest card-test-entity-id-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "GET, PUT and DELETE /api/ee/card-test/:id accept an entity id"
      (mt/with-temp [:model/Card     {card-id :id}                       {}
                     :model/CardTest {test-id :id entity-id :entity_id} {:card_id card-id :name "Entity id test"}]
        (testing "GET"
          (is (=? {:id test-id :name "Entity id test"}
                  (mt/user-http-request :crowberto :get 200 (str "ee/card-test/" entity-id)))))
        (testing "PUT"
          (is (=? {:id test-id :name "Renamed by entity id"}
                  (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" entity-id)
                                        {:name "Renamed by entity id"}))))
        (testing "an unknown entity id is a 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :get 404 "ee/card-test/aaaaaaaaaaaaaaaaaaaaa"))))
        (testing "DELETE"
          (mt/user-http-request :crowberto :delete 204 (str "ee/card-test/" entity-id))
          (is (not (t2/exists? :model/CardTest :id test-id))))))))
