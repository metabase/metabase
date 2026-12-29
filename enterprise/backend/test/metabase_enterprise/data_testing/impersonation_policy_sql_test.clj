(ns metabase-enterprise.data-testing.impersonation-policy-sql-test
  "On a database where a group has a connection impersonation policy, the SQL of the inputs and expectations of a
  data test by a user who is not an admin must be what that user's native queries there must be: one SELECT that
  the parser can check."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.test :as mt]
   [metabase.test.data.users :as test.users]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private one-select "SELECT 1 AS id, 'abc' AS name")

(def ^:private two-statements "SELECT 1 AS id, 'abc' AS name; SELECT 2")

(defn- body
  "The body of a card test of the card `card-id`, whose input SQL is `input-sql` and whose expectation SQL is
  `expectation-sql`."
  [card-id input-sql expectation-sql]
  {:card_id      card-id
   :name         "My test"
   :inputs       [{:table {:schema "public" :name "people"} :format "sql" :sql input-sql}]
   :expectations [{:type "empty" :name "only id 1" :sql expectation-sql}]})

(def ^:private passing-expectation "SELECT * FROM {{output}} WHERE id <> 1")

(defn- do-with-lucky-allowed-native-sql!
  "Calls `thunk` with lucky, who is not an admin, in a group of his own with unrestricted view data and native query
  permission on the test database."
  [thunk]
  (test.users/with-group-for-user [group :lucky]
    (data-perms/set-database-permission! group (mt/id) :perms/view-data :unrestricted)
    (data-perms/set-database-permission! group (mt/id) :perms/create-queries :query-builder-and-native)
    (thunk)))

(defn- check-lucky-refused!
  "Assert that lucky's save of a test of the card `card-id` with each kind of offending SQL is refused, naming the input
  or the expectation; that a run of a test with offending input SQL that `saved-test-id` names is refused with no run
  recorded; and that his test of single SELECTs is saved."
  [card-id saved-test-id]
  (testing "input SQL of two statements"
    (is (=? {:error-code "card-test.impersonation-statement"
             :message    #"The SQL of the test input for public.people must be a single SELECT statement .*"}
            (mt/user-http-request :lucky :post 403 "ee/card-test" (body card-id two-statements passing-expectation)))))
  (testing "expectation SQL of two statements"
    (is (=? {:error-code "card-test.impersonation-statement"
             :message    #"The SQL of expectation \"only id 1\" must be a single SELECT statement .*"}
            (mt/user-http-request :lucky :post 403 "ee/card-test"
                                  (body card-id one-select (str passing-expectation "; SELECT 1"))))))
  (testing "a run of a test that an admin saved"
    (is (=? {:error-code "card-test.impersonation-statement"}
            (mt/user-http-request :lucky :post 403 (str "ee/card-test/" saved-test-id "/run"))))
    (is (not (t2/exists? :model/DataTestRun :test_type "card" :test_id saved-test-id))))
  (testing "control: a test of single SELECTs is saved"
    (mt/with-model-cleanup [:model/CardTest]
      (is (pos-int? (:id (mt/user-http-request :lucky :post 200 "ee/card-test"
                                               (body card-id one-select passing-expectation))))))))

(deftest a-database-with-an-impersonation-policy-holds-test-sql-to-one-select-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing :advanced-permissions}
      (mt/with-temp [:model/Card     {card-id :id}
                     {:dataset_query (lib/native-query (mt/metadata-provider) "SELECT id, name FROM public.people")}

                     :model/CardTest {saved-test-id :id}
                     (assoc (body card-id two-statements passing-expectation) :name "Saved earlier")]
        (testing "control: with no impersonation policy on the database, lucky's test of two statements is saved"
          (mt/with-no-data-perms-for-all-users!
            (do-with-lucky-allowed-native-sql!
             (fn []
               (mt/with-model-cleanup [:model/CardTest]
                 (is (pos-int? (:id (mt/user-http-request :lucky :post 200 "ee/card-test"
                                                          (body card-id two-statements passing-expectation))))))))))
        ;; The policy is for rasta's group; lucky is in another group, and is not impersonated.
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "role_attr"}]
                                                       :attributes     {"role_attr" "limited_role"}}
          (do-with-lucky-allowed-native-sql!
           (fn []
             (testing "premise: lucky is not impersonated on the database"
               (mt/with-test-user :lucky
                 (is (false? (perms/impersonation-enforced-for-db? (mt/id))))))
             (check-lucky-refused! card-id saved-test-id)
             (testing "an admin's test of two statements is saved"
               (mt/with-model-cleanup [:model/CardTest]
                 (is (pos-int? (:id (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                          (body card-id two-statements passing-expectation))))))))))))))
