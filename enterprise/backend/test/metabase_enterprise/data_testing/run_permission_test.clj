(ns ^:mb/driver-tests metabase-enterprise.data-testing.run-permission-test
  "What a saved test shows a user who may run it, and who may change what it runs."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.revisions.core :as revisions]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- table-ref
  "The `{:schema :name}` of the test-data table `table-key`."
  [table-key]
  (let [{:keys [schema name]} (lib.metadata/table (mt/metadata-provider) (mt/id table-key))]
    {:schema schema :name name}))

(defn- qualified
  "`schema.name` of the test-data table `table-key`, for native SQL."
  [table-key]
  (let [{:keys [schema name]} (table-ref table-key)]
    (str schema "." name)))

(defn- venues-card
  "An MBQL card in the collection `collection-id` selecting the id, name and price of the venues, with `f` applied to
  its query."
  ([collection-id] (venues-card collection-id identity))
  ([collection-id f]
   (let [mp (mt/metadata-provider)]
     {:name          "Venues"
      :collection_id collection-id
      :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                         (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))
                                           (lib.metadata/field mp (mt/id :venues :name))
                                           (lib.metadata/field mp (mt/id :venues :price))])
                         f)})))

(defn- venues-input
  "An input standing in for the venues table with the rows of `sql`."
  [sql]
  {:table (table-ref :venues) :format :sql :sql sql})

(def ^:private every-output-row
  [{:type :empty :name "no rows" :sql "SELECT * FROM {{output}}"}])

(defn- strings-in
  "Every string anywhere in `x`, a response body."
  [x]
  (into #{} (filter string?) (tree-seq coll? seq x)))

(defn- run-response-strings
  "Every string in the body of `user`'s run of the card test `test-id`, whatever its status: a refusal shows no rows."
  [user test-id]
  (strings-in (:body (mt/user-http-request-full-response user :post (str "ee/card-test/" test-id "/run")))))

(defn- create-card-test!
  "Create a card test of `card-id` as crowberto through the API, and return its id."
  [card-id inputs expectations]
  (:id (mt/user-http-request :crowberto :post 200 "ee/card-test"
                             {:card_id card-id :name "Admin's test" :inputs inputs :expectations expectations})))

(defn- card-rows
  "The rows `user` gets running the card `card-id` through the ordinary query endpoint."
  [user card-id]
  (mt/rows (mt/user-http-request user :post 202 (str "card/" card-id "/query"))))

(defn- admin-names
  "The `name` column of the table `table-key`, all rows, as an admin reads them."
  [table-key]
  (set (map first (mt/rows (mt/user-http-request :crowberto :post 202 "dataset"
                                                 (let [mp (mt/metadata-provider)]
                                                   (-> (lib/query mp (lib.metadata/table mp (mt/id table-key)))
                                                       (lib/with-fields [(lib.metadata/field mp (mt/id table-key :name))]))))))))

;;; ------------------------------------------------ Claim 1: a run ------------------------------------------------

(deftest a-sandboxed-user-s-run-shows-no-row-the-sandbox-hides-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing :sandboxes}
      (met/with-gtaps! {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                        :attributes {"price" 1}}
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Card       {card-id :id} (venues-card coll-id)]
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
            (mt/with-model-cleanup [:model/CardTest :model/DataTestRun]
              ;; The query under test compiles through the query processor as the runner, so a sandboxed runner's output
              ;; is filtered. The input table is not: it holds what the input SQL read on the default connection, and an
              ;; expectation may read it. This one checks that every input venue reaches the output.
              (let [input   [(venues-input (str "SELECT * FROM " (qualified :venues)))]
                    test-id (create-card-test! card-id input
                                               [{:type :empty
                                                 :name "every venue reaches the output"
                                                 :sql  (str "SELECT * FROM " (qualified :venues)
                                                            " WHERE id NOT IN (SELECT id FROM {{output}})")}])
                    probe   (create-card-test! card-id input
                                               [{:type :empty
                                                 :name "no venue costs more than 1"
                                                 :sql  (str "SELECT * FROM " (qualified :venues) " WHERE price <> 1")}])
                    hidden  (set/difference (admin-names :venues)
                                            (set (map second (card-rows :rasta card-id))))]
                (testing "premise: the sandbox hides venues from rasta in the ordinary query"
                  (is (every? #(= 1 %) (map last (card-rows :rasta card-id))))
                  (is (seq hidden)))
                (testing "premise: the probe finds hidden venue names in a run's response"
                  (is (seq (set/intersection hidden (run-response-strings :crowberto probe)))))
                (testing "premise: the admin's test passes for the admin"
                  (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run"))))))
                (testing "rasta's run of the admin's test shows no venue the sandbox hides"
                  (is (empty? (set/intersection hidden (run-response-strings :rasta test-id)))))))))))))

(deftest a-run-shows-no-row-of-a-table-the-user-may-not-view-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder}
            (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :users) :perms/view-data :blocked
              (mt/with-temp [:model/Collection {coll-id :id}     {}
                             :model/Card       {card-id :id}     (venues-card coll-id)
                             :model/Card       {nothing-id :id}  (venues-card coll-id
                                                                              #(lib/filter % (lib/< (lib.metadata/field (mt/metadata-provider) (mt/id :venues :id)) 0)))]
                (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
                (mt/with-model-cleanup [:model/CardTest :model/DataTestRun]
                  (let [users-sql (str "SELECT id, name, 1 AS price FROM " (qualified :users))
                        hidden    (admin-names :users)]
                    (testing "premise: rasta may not read the users table through the query processor"
                      (is (not= "completed"
                                (:status (mt/user-http-request :rasta :post "dataset"
                                                               (let [mp (mt/metadata-provider)]
                                                                 (lib/query mp (lib.metadata/table mp (mt/id :users)))))))))
                    (testing "premise: rasta runs the venues card"
                      (is (seq (card-rows :rasta card-id))))
                    (testing "an admin's test whose input SQL reads the users table"
                      (let [test-id (create-card-test! card-id [(venues-input users-sql)] every-output-row)]
                        (testing "premise: an admin's run shows user names, so the probe can find them"
                          (is (seq (set/intersection hidden (run-response-strings :crowberto test-id)))))
                        (testing "rasta's run shows no user name"
                          (is (empty? (set/intersection hidden (run-response-strings :rasta test-id)))))))
                    (testing "an admin's passing test, whose card rasta may edit"
                      (let [test-id (create-card-test! nothing-id [(venues-input users-sql)] every-output-row)]
                        (testing "premise: before the edit, the test passes and shows no user name"
                          (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run")))))
                          (is (empty? (set/intersection hidden (run-response-strings :rasta test-id)))))
                        (mt/user-http-request :rasta :put 200 (str "card/" nothing-id)
                                              {:dataset_query (:dataset_query (venues-card coll-id))})
                        (testing "after rasta edits the card, rasta's run shows no user name"
                          (is (empty? (set/intersection hidden (run-response-strings :rasta test-id)))))))))))))))))

;;; --------------------------------------------- Who may run a saved test ---------------------------------------------

(def ^:private refusal-message
  "The whole body of the 403 that a user who may not run a test gets."
  "You don't have permissions to do that.")

(defn- venues-rows-input
  "An input standing in for the venues table with one venue."
  []
  [{:table   (table-ref :venues)
    :format  "rows"
    :columns [{:name "id" :cast_type "INTEGER"} {:name "name" :cast_type "VARCHAR"} {:name "price" :cast_type "INTEGER"}]
    :rows    [{"id" 1 "name" "One" "price" 1}]}])

(defn- do-with-a-test-of-each-type!
  "Calls `f` with `{test-type {:run-path :get-path :subject}}` for a card test, a segment test and a transform test of
  subjects that read the venues table of the current Database, each of which passes, and `:suite-run-path`, the run
  path of a suite of the three."
  [f]
  (let [mp        (mt/metadata-provider)
        passing   [{:type "empty" :name "no other venue" :sql "SELECT * FROM {{output}} WHERE id <> 1"}]]
    (mt/with-temp [:model/Collection    {coll-id :id} {}
                   :model/Card          card           (venues-card coll-id)
                   :model/Segment       segment        {:name       "Cheap"
                                                        :table_id   (mt/id :venues)
                                                        :definition (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                                (lib/= (lib.metadata/field mp (mt/id :venues :price)) 1))}
                   :model/Transform     transform      (data-testing.test-util/id-transform :venues)
                   :model/CardTest      card-test      {:card_id (:id card) :inputs (venues-rows-input) :expectations passing}
                   :model/SegmentTest   segment-test   {:segment_id (:id segment) :inputs (venues-rows-input) :expectations passing}
                   :model/TransformTest transform-test {:transform_id (:id transform)
                                                        :inputs       (venues-rows-input)
                                                        :expectations [{:type "empty"
                                                                        :name "no other venue"
                                                                        :sql  "SELECT * FROM public.venues_summary WHERE id <> 1"}]}
                   :model/TestSuite     {suite-id :id} {}]
      (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
      (data-testing.test-util/add-members! suite-id [["card" (:entity_id card-test)]
                                                     ["segment" (:entity_id segment-test)]
                                                     ["transform" (:entity_id transform-test)]])
      (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
        (f {:card           {:path (str "ee/card-test/" (:id card-test)) :subject card}
            :segment        {:path (str "ee/segment-test/" (:id segment-test)) :subject segment}
            :transform      {:path (str "ee/transform-test/" (:id transform-test)) :subject transform}
            :suite-run-path (str "ee/test-suite/" suite-id "/run")})))))

(defn- runs-every-test
  "Asserts that `user` runs the test of each type among `tests` alone, and all of them in the suite."
  [user tests]
  (doseq [test-type [:card :segment :transform]]
    (testing (str "the " (name test-type) " test runs")
      (is (= "passed" (:status (mt/user-http-request user :post 200 (str (get-in tests [test-type :path]) "/run")))))))
  (testing "the suite runs every member"
    (is (=? {:status "passed" :members [{:status "passed"} {:status "passed"} {:status "passed"}]}
            (mt/user-http-request user :post 200 (:suite-run-path tests))))))

(defn- runs-no-test
  "Asserts that `user`, who reads each test among `tests` and may run its subject, is refused a run of each with a
  403 that says nothing more, and that the suite runs no member for them."
  [user tests]
  (doseq [test-type [:card :segment :transform]
          :let      [{:keys [path subject]} (get tests test-type)]]
    (testing (str "the " (name test-type) " test")
      (testing "premise: the user reads the test and may run its subject"
        (mt/user-http-request user :get 200 path)
        (is (mt/with-test-user user (mi/can-query? (t2/hydrate subject :can_query)))))
      (testing "the run is refused, with the status and a plain message only"
        (is (= refusal-message (mt/user-http-request user :post 403 (str path "/run")))))))
  (testing "the suite runs no member"
    (let [response (mt/user-http-request user :post 200 (:suite-run-path tests))]
      (is (=? {:status "failed" :members [{:status "forbidden"} {:status "forbidden"} {:status "forbidden"}]}
              response))
      (is (not-any? #(or (contains? % :result) (contains? % :error)) (:members response))))))

(deftest a-run-needs-unrestricted-view-of-the-whole-database-and-no-sandbox-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled (conj data-testing.test-util/data-analyst-features :sandboxes)
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "an admin runs every test"
            (do-with-a-test-of-each-type! #(runs-every-test :crowberto %)))
          (perms.tu/with-no-data-perms-for-all-users!
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder}
              (testing "a user who views every table of the database, without native queries, runs every test"
                (do-with-a-test-of-each-type! #(runs-every-test :lucky %)))
              (testing "a user who may not view one table of the database, which no subject reads, runs none"
                (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :users) :perms/view-data :blocked
                  (do-with-a-test-of-each-type!
                   (fn [tests]
                     (runs-no-test :lucky tests)
                     (testing "control: an admin runs them"
                       (runs-every-test :crowberto tests))))))))
          (testing "a user with a sandbox on one table of the database runs none"
            (met/with-gtaps-for-user! :lucky {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                                              :attributes {"price" 1}}
              (do-with-a-test-of-each-type!
               (fn [tests]
                 (runs-no-test :lucky tests)
                 (testing "control: an admin runs them"
                   (runs-every-test :crowberto tests)))))))))))

(defn- do-with-an-action-test!
  "Calls `f` with the `:path` of a passing test of a query action that all users read, and `:suite-run-path`, the run
  path of a suite of that test."
  [f]
  (mt/with-temp [:model/Collection {coll-id :id} {}]
    (mt/with-actions [_                   {:type          :model
                                           :dataset_query (data-testing.test-util/table-query :categories)
                                           :collection_id coll-id}
                      {:keys [action-id]} {}]
      (mt/with-temp [:model/ActionTest action-test    {:action_id    action-id
                                                       :parameters   {"id" 1 "name" "Wood"}
                                                       :inputs       [(data-testing.test-util/categories-input)]
                                                       :expectations [(data-testing.test-util/categories-named "Wood Shop" "Food")]}
                     :model/TestSuite  {suite-id :id} {}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (data-testing.test-util/add-members! suite-id [["action" (:entity_id action-test)]])
        (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
          (f {:path           (str "ee/action-test/" (:id action-test))
              :suite-run-path (str "ee/test-suite/" suite-id "/run")}))))))

(defn- runs-the-action-test
  "Asserts that `user` runs the action test of `tests` alone and in its suite."
  [user {:keys [path suite-run-path]}]
  (testing "the test runs"
    (is (= "passed" (:status (mt/user-http-request user :post 200 (str path "/run"))))))
  (testing "the suite runs it"
    (is (=? {:status "passed" :members [{:status "passed"}]}
            (mt/user-http-request user :post 200 suite-run-path)))))

(defn- runs-no-action-test
  "Asserts that `user`, who reads the action test of `tests`, is refused a run of it with a 403 that says nothing more,
  and that the suite does not run it for them."
  [user {:keys [path suite-run-path]}]
  (testing "premise: the user reads the test"
    (mt/user-http-request user :get 200 path))
  (testing "the run is refused, with the status and a plain message only"
    (is (= refusal-message (mt/user-http-request user :post 403 (str path "/run")))))
  (testing "the suite does not run it"
    (let [response (mt/user-http-request user :post 200 suite-run-path)]
      (is (=? {:status "failed" :members [{:status "forbidden"}]} response))
      (is (not-any? #(or (contains? % :result) (contains? % :error)) (:members response))))))

(deftest an-action-test-run-needs-unrestricted-view-of-the-whole-database-and-no-sandbox-test
  (mt/test-driver :postgres
    (mt/with-premium-features (conj data-testing.test-util/data-analyst-features :sandboxes)
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "an admin runs the test"
              (do-with-an-action-test! #(runs-the-action-test :crowberto %)))
            (perms.tu/with-no-data-perms-for-all-users!
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder}
                (testing "a user who views every table of the database, without native queries"
                  (do-with-an-action-test!
                   (fn [tests]
                     (runs-the-action-test :lucky tests)
                     (testing "is refused for the database when actions are disabled on it, as an admin is"
                       (mt/with-actions-disabled
                         (doseq [user [:lucky :crowberto]]
                           (is (= "action-test.actions-disabled"
                                  (:error-code (mt/user-http-request user :post 422 (str (:path tests) "/run")))))))))))
                (testing "a user who may not view a table of the database does not run it"
                  (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :categories) :perms/view-data :blocked
                    (do-with-an-action-test!
                     (fn [tests]
                       (runs-no-action-test :lucky tests)
                       (testing "control: an admin runs it"
                         (runs-the-action-test :crowberto tests))))))))
            (testing "a user with a sandbox on a table of the database does not run it"
              ;; The sandbox is set by hand: `with-gtaps!` works on a copy of the Database.
              (perms.tu/with-no-data-perms-for-all-users!
                (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                               :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :lucky)}
                               :model/Sandbox                    _              {:group_id             group-id
                                                                                 :table_id             (mt/id :categories)
                                                                                 :attribute_remappings {"name" [:dimension [:field (mt/id :categories :name) nil]]}}]
                  (perms/set-database-permission! group-id (mt/id) :perms/view-data :unrestricted)
                  (perms/set-database-permission! group-id (mt/id) :perms/create-queries :query-builder)
                  (met/with-user-attributes! :lucky {"name" "Toy"}
                    (testing "premise: the sandbox is enforced for the user"
                      (is (mt/with-test-user :lucky (perms/sandboxed-user-for-db? (mt/id)))))
                    (do-with-an-action-test!
                     (fn [tests]
                       (runs-no-action-test :lucky tests)
                       (testing "control: an admin runs it"
                         (runs-the-action-test :crowberto tests))))))))))))))

;;; ------------------------------------------------ Claim 2: a revert ------------------------------------------------

(deftest a-revert-cannot-change-inputs-without-native-permission-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder}
            (mt/with-temp [:model/Collection {coll-id :id} {}
                           :model/Card       {card-id :id} (venues-card coll-id)]
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
              (mt/with-model-cleanup [:model/CardTest]
                (let [old-inputs [(venues-input "SELECT 1 AS id, 'old' AS name, 1 AS price")]
                      new-inputs [(venues-input "SELECT 2 AS id, 'new' AS name, 1 AS price")]
                      test-id    (create-card-test! card-id old-inputs every-output-row)
                      path       (str "ee/card-test/" test-id)
                      sql-of     #(get-in (t2/select-one :model/CardTest :id test-id) [:inputs 0 :sql])]
                  (mt/user-http-request :crowberto :put 200 path {:inputs new-inputs})
                  (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
                  (let [[_renamed new-inputs-rev creation] (revisions/revisions :model/CardTest test-id)
                        revert! (fn [status revision]
                                  (mt/user-http-request :rasta :post status "revision/revert"
                                                        {:entity "card-test" :id test-id :revision_id (:id revision)}))]
                    (testing "premise: the revisions are the creation, the new inputs, and the rename"
                      (is (= "SELECT 1 AS id, 'old' AS name, 1 AS price" (get-in creation [:object :inputs 0 :sql])))
                      (is (= "Admin's test" (get-in new-inputs-rev [:object :name])))
                      (is (= "SELECT 2 AS id, 'new' AS name, 1 AS price" (sql-of))))
                    (testing "control: rasta may edit the test's name, and reverts a rename"
                      (mt/user-http-request :rasta :put 200 path {:name "Rasta's name"})
                      (revert! 200 new-inputs-rev)
                      (is (= "Admin's test" (t2/select-one-fn :name :model/CardTest :id test-id))))
                    (testing "control: rasta's direct edit of the inputs is refused"
                      (mt/user-http-request :rasta :put 403 path {:inputs old-inputs})
                      (is (= "SELECT 2 AS id, 'new' AS name, 1 AS price" (sql-of))))
                    (testing "rasta's revert to the old inputs is refused, and the inputs stay"
                      (revert! 403 creation)
                      (is (= "SELECT 2 AS id, 'new' AS name, 1 AS price" (sql-of))))))))))))))
