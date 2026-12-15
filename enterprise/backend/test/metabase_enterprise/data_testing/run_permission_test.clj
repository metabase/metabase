(ns ^:mb/driver-tests metabase-enterprise.data-testing.run-permission-test
  "What a saved test shows a user who may run it, and who may change what it runs."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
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
  {:table (data-testing.test-util/table-ref :venues) :format :sql :sql sql})

(def ^:private every-output-row
  [{:type :empty :name "no rows" :sql "SELECT * FROM {{output}}"}])

(defn- strings-in
  "Every string anywhere in `x`, a response body."
  [x]
  (into #{} (filter string?) (tree-seq coll? seq x)))

(defn- run-response
  "The `:status` of `user`'s run of the card test `test-id`, and every string in its body as `:strings`."
  [user test-id]
  (let [{:keys [status body]} (mt/user-http-request-full-response user :post (str "ee/card-test/" test-id "/run"))]
    {:status status :strings (strings-in body)}))

(defn- run-response-strings
  "Every string in the body of `user`'s run of the card test `test-id`, whatever its status."
  [user test-id]
  (:strings (run-response user test-id)))

(defn- refused-run-strings
  "Every string in the body of `user`'s run of the card test `test-id`, after asserting that the run is a 403."
  [user test-id]
  (let [{:keys [status strings]} (run-response user test-id)]
    (is (= 403 status))
    strings))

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

;;; ------------------------------------------ A run shows no hidden data ------------------------------------------

(deftest a-sandboxed-user-s-run-shows-no-row-the-sandbox-hides-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing :sandboxes}
      (met/with-gtaps! {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                        :attributes {"price" 1}}
        (data-testing.test-util/do-with-writable-connection!
         (fn []
           (mt/with-non-admin-groups-no-root-collection-perms
             (mt/with-temp [:model/Collection {coll-id :id} {}
                            :model/Card       {card-id :id} (venues-card coll-id)]
               (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
               (mt/with-model-cleanup [:model/CardTest :model/DataTestRun]
                 ;; An input table holds what the input SQL read on the default connection, unfiltered, and an
                 ;; expectation may read it. A sandboxed user must not be able to run a test that shows it.
                 (let [input   [(venues-input (str "SELECT * FROM " (data-testing.test-util/qualified :venues)))]
                       test-id (create-card-test! card-id input
                                                  [{:type :empty
                                                    :name "every venue reaches the output"
                                                    :sql  (str "SELECT * FROM "
                                                               (data-testing.test-util/qualified :venues)
                                                               " WHERE id NOT IN (SELECT id FROM {{output}})")}])
                       ;; Not [[create-card-test!]]: a second test of the card needs another name.
                       probe   (:id (mt/user-http-request
                                     :crowberto :post 200 "ee/card-test"
                                     {:card_id      card-id
                                      :name         "Admin's probe"
                                      :inputs       input
                                      :expectations [{:type :empty
                                                      :name "no venue costs more than 1"
                                                      :sql  (str "SELECT * FROM "
                                                                 (data-testing.test-util/qualified :venues)
                                                                 " WHERE price <> 1")}]}))
                       hidden  (set/difference (admin-names :venues)
                                               (set (map second (card-rows :rasta card-id))))]
                   (testing "premise: the sandbox hides venues from rasta in the ordinary query"
                     (is (every? #(= 1 %) (map last (card-rows :rasta card-id))))
                     (is (seq hidden)))
                   (testing "premise: the probe finds hidden venue names in a run's response"
                     (is (seq (set/intersection hidden (run-response-strings :crowberto probe)))))
                   (testing "premise: the admin's test passes for the admin"
                     (is (= "passed" (:status (mt/user-http-request :crowberto :post 200
                                                                    (str "ee/card-test/" test-id "/run"))))))
                   (testing "rasta's run of the admin's test is refused, and the response holds no hidden venue"
                     (is (empty? (set/intersection hidden (refused-run-strings :rasta test-id)))))))))))))))

(deftest a-run-shows-no-row-of-a-table-the-user-may-not-view-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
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
                  (let [users-sql (str "SELECT id, name, 1 AS price FROM " (data-testing.test-util/qualified :users))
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
                        (testing "rasta's run is refused, and the response holds no user name"
                          (is (empty? (set/intersection hidden (refused-run-strings :rasta test-id)))))))
                    (testing "an admin's passing test, whose card rasta may edit"
                      (let [test-id (create-card-test! nothing-id [(venues-input users-sql)] every-output-row)]
                        (testing "premise: before the edit, the test passes for the admin, and rasta's run is refused and holds no user name"
                          (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run")))))
                          (is (empty? (set/intersection hidden (refused-run-strings :rasta test-id)))))
                        (mt/user-http-request :rasta :put 200 (str "card/" nothing-id)
                                              {:dataset_query (:dataset_query (venues-card coll-id))})
                        (testing "after rasta edits the card, rasta's run is refused, and the response holds no user name"
                          (is (empty? (set/intersection hidden (refused-run-strings :rasta test-id)))))))))))))))))

;;; --------------------------------------------- Who may run a saved test ---------------------------------------------

(def ^:private refusal-message
  "The whole body of the 403 that a user who may not run a test gets."
  "You don't have permissions to do that.")

(defn- venues-rows-input
  "An input standing in for the venues table with one venue."
  []
  [{:table   (data-testing.test-util/table-ref :venues)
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
      (data-testing.test-util/add-members! suite-id [[:card (:entity_id card-test)]
                                                     [:segment (:entity_id segment-test)]
                                                     [:transform (:entity_id transform-test)]])
      (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
        (data-testing.test-util/do-with-writable-connection!
         (fn []
           (f {:card           {:path (str "ee/card-test/" (:id card-test)) :subject card}
               :segment        {:path (str "ee/segment-test/" (:id segment-test)) :subject segment}
               :transform      {:path (str "ee/transform-test/" (:id transform-test)) :subject transform}
               :suite-run-path (str "ee/test-suite/" suite-id "/run")})))))))

(defn- test-types-in
  "The test types that `tests` holds a test of."
  [tests]
  (filterv tests [:card :segment :transform :action]))

(defn- runs-every-test
  "Asserts that `user` runs the test of each type among `tests` alone, and all of them in the suite."
  [user tests]
  (doseq [test-type (test-types-in tests)]
    (testing (str "the " (name test-type) " test runs")
      (is (= "passed" (:status (mt/user-http-request user :post 200 (str (get-in tests [test-type :path]) "/run")))))))
  (testing "the suite runs every member"
    (let [response (mt/user-http-request user :post 200 (:suite-run-path tests))]
      (is (= "passed" (:status response)))
      (is (= (mapv (constantly "passed") (test-types-in tests)) (mapv :status (:members response)))))))

(defn- runs-no-test
  "Asserts that `user`, who reads each test among `tests` and may run its subject where `tests` gives one, is refused
  a run of each with a 403 that says nothing more, and that the suite runs no member for them."
  [user tests]
  (doseq [test-type (test-types-in tests)
          :let      [{:keys [path subject]} (get tests test-type)]]
    (testing (str "the " (name test-type) " test")
      (testing "premise: the user reads the test"
        (mt/user-http-request user :get 200 path))
      (when subject
        (testing "premise: the user may run its subject"
          (is (mt/with-test-user user (mi/can-query? (t2/hydrate subject :can_query))))))
      (testing "the run is refused, with the status and a plain message only"
        (is (= refusal-message (mt/user-http-request user :post 403 (str path "/run")))))))
  (testing "the suite runs no member"
    (let [response (mt/user-http-request user :post 200 (:suite-run-path tests))]
      (is (= "failed" (:status response)))
      (is (= (mapv (constantly "forbidden") (test-types-in tests)) (mapv :status (:members response))))
      (is (not-any? #(or (contains? % :result) (contains? % :error)) (:members response))))))

(deftest a-run-needs-native-queries-on-the-database-and-no-sandbox-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled (conj data-testing.test-util/data-analyst-features :sandboxes)
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (testing "an admin runs every test"
            (do-with-a-test-of-each-type! #(runs-every-test :crowberto %)))
          (perms.tu/with-no-data-perms-for-all-users!
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder}
              (testing "a user who views every table of the database, without native queries, runs none"
                (do-with-a-test-of-each-type!
                 (fn [tests]
                   (runs-no-test :lucky tests)
                   (testing "control: an admin runs them"
                     (runs-every-test :crowberto tests))))))
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              (testing "a user with native queries on the database runs every test"
                (do-with-a-test-of-each-type! #(runs-every-test :lucky %)))
              (testing "a user who may not view one table of the database, which no subject reads, runs none"
                (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :users) :perms/view-data :blocked
                  (do-with-a-test-of-each-type!
                   (fn [tests]
                     (runs-no-test :lucky tests)
                     (testing "control: an admin runs them"
                       (runs-every-test :crowberto tests))))))))
          (testing "a user with a sandbox on one table of the database, whose group has native queries there, runs none"
            (met/with-gtaps-for-user! :lucky {:gtaps      {:venues {:remappings {"price" [:dimension [:field (mt/id :venues :price) nil]]}}}
                                              :attributes {"price" 1}}
              (perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
              (perms/set-database-permission! &group (mt/id) :perms/create-queries :query-builder-and-native)
              (testing "premise: the sandbox is enforced for the user on the database"
                (is (perms/sandboxed-user-for-db? (mt/id))))
              (do-with-a-test-of-each-type!
               (fn [tests]
                 (runs-no-test :lucky tests)
                 (testing "control: an admin runs them"
                   (runs-every-test :crowberto tests)))))))))))

(defn- do-with-an-action-test!
  "Calls `f` with `{:action {:path}}` for a passing test of a query action that all users read, and `:suite-run-path`,
  the run path of a suite of that test."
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
        (data-testing.test-util/add-members! suite-id [[:action (:entity_id action-test)]])
        (mt/with-model-cleanup [:model/DataTestRun :model/TestSuiteRun]
          (f {:action         {:path (str "ee/action-test/" (:id action-test))}
              :suite-run-path (str "ee/test-suite/" suite-id "/run")}))))))

(deftest an-action-test-run-needs-native-queries-on-the-database-and-no-sandbox-test
  (mt/test-driver :postgres
    (mt/with-premium-features (conj data-testing.test-util/data-analyst-features :sandboxes)
      (data-testing.test-util/with-actions-test-data-and-a-writable-connection
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-data-analyst-role! (mt/user->id :lucky)
            (testing "an admin runs the test"
              (do-with-an-action-test! #(runs-every-test :crowberto %)))
            (perms.tu/with-no-data-perms-for-all-users!
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder}
                (testing "a user who views every table of the database, without native queries, does not run it"
                  (do-with-an-action-test!
                   (fn [tests]
                     (runs-no-test :lucky tests)
                     (testing "control: an admin runs it"
                       (runs-every-test :crowberto tests))))))
              (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                            :perms/create-queries :query-builder-and-native}
                (testing "a user with native queries on the database"
                  (do-with-an-action-test!
                   (fn [tests]
                     (runs-every-test :lucky tests)
                     (testing "is refused for the database when actions are disabled on it, as an admin is"
                       (mt/with-actions-disabled
                         (doseq [user [:lucky :crowberto]]
                           (is (= "action-test.actions-disabled"
                                  (:error-code (mt/user-http-request user :post 422
                                                                     (str (get-in tests [:action :path]) "/run")))))))))))
                (testing "a user who may not view a table of the database does not run it"
                  (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :categories) :perms/view-data :blocked
                    (do-with-an-action-test!
                     (fn [tests]
                       (runs-no-test :lucky tests)
                       (testing "control: an admin runs it"
                         (runs-every-test :crowberto tests))))))))
            (testing "a user with a sandbox on a table of the database, whose group has native queries there, does not run it"
              ;; The sandbox is set by hand: `with-gtaps!` works on a copy of the Database.
              (perms.tu/with-no-data-perms-for-all-users!
                (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                               :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :lucky)}
                               :model/Sandbox                    _              {:group_id             group-id
                                                                                 :table_id             (mt/id :categories)
                                                                                 :attribute_remappings {"name" [:dimension [:field (mt/id :categories :name) nil]]}}]
                  (perms/set-database-permission! group-id (mt/id) :perms/view-data :unrestricted)
                  (perms/set-database-permission! group-id (mt/id) :perms/create-queries :query-builder-and-native)
                  (met/with-user-attributes! :lucky {"name" "Toy"}
                    (testing "premise: the sandbox is enforced for the user"
                      (is (mt/with-test-user :lucky (perms/sandboxed-user-for-db? (mt/id)))))
                    (do-with-an-action-test!
                     (fn [tests]
                       (runs-no-test :lucky tests)
                       (testing "control: an admin runs it"
                         (runs-every-test :crowberto tests))))))))))))))

;;; --------------------------------------------------- A revert ---------------------------------------------------

(defn- check-revert-of-inputs
  "As an admin, changes the inputs of a test to `new-inputs` and then its name. Then asserts that `user` may rename the
  test and revert the rename, and is refused both an edit and a revert to `old-inputs`, which leave the inputs as they
  are. The test is the one of `model` with id `test-id` at `path`, which reverts as `entity` and which an admin saved
  as \"Admin's test\" with `old-inputs`."
  [user entity model test-id path old-inputs new-inputs]
  (let [sql-of #(get-in (t2/select-one model :id test-id) [:inputs 0 :sql])]
    (mt/user-http-request :crowberto :put 200 path {:inputs new-inputs})
    (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})
    (let [[_renamed new-inputs-rev creation] (revisions/revisions model test-id)
          revert! (fn [status revision]
                    (mt/user-http-request user :post status "revision/revert"
                                          {:entity entity :id test-id :revision_id (:id revision)}))]
      (testing "premise: the revisions are the creation, the new inputs, and the rename"
        (is (= (get-in old-inputs [0 :sql]) (get-in creation [:object :inputs 0 :sql])))
        (is (= "Admin's test" (get-in new-inputs-rev [:object :name])))
        (is (= (get-in new-inputs [0 :sql]) (sql-of))))
      (testing "control: the user may edit the test's name, and reverts a rename"
        (mt/user-http-request user :put 200 path {:name "The user's name"})
        (revert! 200 new-inputs-rev)
        (is (= "Admin's test" (t2/select-one-fn :name model :id test-id))))
      (testing "control: the user's direct edit of the inputs is refused"
        (mt/user-http-request user :put 403 path {:inputs old-inputs})
        (is (= (get-in new-inputs [0 :sql]) (sql-of))))
      (testing "the user's revert to the old inputs is refused, and the inputs stay"
        (revert! 403 creation)
        (is (= (get-in new-inputs [0 :sql]) (sql-of)))))))

(deftest a-revert-cannot-change-inputs-without-native-permission-test
  (mt/test-driver :postgres
    (let [old-inputs [(venues-input "SELECT 1 AS id, 'old' AS name, 1 AS price")]
          new-inputs [(venues-input "SELECT 2 AS id, 'new' AS name, 1 AS price")]]
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder}
            (testing "a card test"
              (data-testing.test-util/with-test-features #{:transforms-testing}
                (mt/with-temp [:model/Collection {coll-id :id} {}
                               :model/Card       {card-id :id} (venues-card coll-id)]
                  (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
                  (mt/with-model-cleanup [:model/CardTest]
                    (let [test-id (create-card-test! card-id old-inputs every-output-row)]
                      (check-revert-of-inputs :rasta "card-test" :model/CardTest test-id (str "ee/card-test/" test-id)
                                              old-inputs new-inputs))))))
            ;; A transform test has no such case: the permission to edit one is granted only with native query
            ;; permission on the database.
            (testing "a segment test"
              (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
                (mt/with-data-analyst-role! (mt/user->id :lucky)
                  (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/segment-on (mt/id :venues) "Venues")]
                    (mt/with-model-cleanup [:model/SegmentTest]
                      (testing "premise: the user may not run native queries on the database"
                        (is (= 403 (:status (mt/user-http-request-full-response
                                             :lucky :post "dataset"
                                             {:database (mt/id) :type "native" :native {:query "SELECT 1"}})))))
                      (let [test-id (:id (mt/user-http-request :crowberto :post 200 "ee/segment-test"
                                                               {:segment_id   segment-id
                                                                :name         "Admin's test"
                                                                :inputs       old-inputs
                                                                :expectations every-output-row}))]
                        (check-revert-of-inputs :lucky "segment-test" :model/SegmentTest test-id
                                                (str "ee/segment-test/" test-id) old-inputs new-inputs)))))))))))))

(deftest an-edit-or-a-revert-of-now-needs-native-permission-test
  (testing "a user who may edit a card but not run native queries is refused an edit and a revert of `now`"
    (mt/test-driver :postgres
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder}
            (data-testing.test-util/with-test-features #{:transforms-testing}
              (mt/with-temp [:model/Collection {coll-id :id} {}
                             :model/Card       {card-id :id} (venues-card coll-id)]
                (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
                (mt/with-model-cleanup [:model/CardTest]
                  (let [inputs  [(venues-input "SELECT 1 AS id, 'old' AS name, 1 AS price")]
                        test-id (create-card-test! card-id inputs every-output-row)
                        path    (str "ee/card-test/" test-id)
                        now-of  #(some-> (t2/select-one-fn :now :model/CardTest :id test-id) t/instant str)]
                    (mt/user-http-request :crowberto :put 200 path {:now "2024-01-01T00:00:00Z"})
                    (let [[set-now creation] (revisions/revisions :model/CardTest test-id)]
                      (testing "premise: the revisions are the creation and the change of `now`"
                        (is (nil? (get-in creation [:object :now])))
                        (is (some? (get-in set-now [:object :now]))))
                      (testing "control: the user may rename the test"
                        (mt/user-http-request :rasta :put 200 path {:name "Renamed"}))
                      (testing "the user may send the stored `now` written with another offset"
                        (mt/user-http-request :rasta :put 200 path {:now "2024-01-01T02:00:00+02:00"})
                        (is (= "2024-01-01T00:00:00Z" (now-of))))
                      (testing "the user's edit of `now` is refused, and `now` stays"
                        (mt/user-http-request :rasta :put 403 path {:now "2025-01-01T00:00:00Z"})
                        (is (= "2024-01-01T00:00:00Z" (now-of))))
                      (testing "the user's revert to the creation, which clears `now`, is refused, and `now` stays"
                        (mt/user-http-request :rasta :post 403 "revision/revert"
                                              {:entity "card-test" :id test-id :revision_id (:id creation)})
                        (is (= "2024-01-01T00:00:00Z" (now-of)))))))))))))))

;;; ------------------------------------ A change of subject to another database ------------------------------------

(defn- check-change-of-subject
  "Asserts, for the tests of `model` at `path`, which revert as `entity`, name their subject under `subject-key` and
  are created by `create!` from a subject's id: `user`, who may run native queries on the Database of the subject
  `on-a` and not on the Database of the subject `on-b`, may edit the inputs of a test of `on-a`, and is refused an edit
  of the inputs of a test of `on-b`, a change of a test's subject from `on-a` to `on-b`, and a revert that makes that
  change; an admin makes both changes. With `skip-input-edits?`, the two edits of inputs are not made."
  [user {:keys [entity model path subject-key create! skip-input-edits?]} on-a on-b]
  (let [test-a  (create! on-a)
        test-b  (create! on-b)
        subject #(t2/select-one-fn subject-key model :id %)
        put!    (fn [who status test-id body]
                  (mt/user-http-request who :put status (str path test-id) body))
        revert! (fn [who status test-id revision]
                  (mt/user-http-request who :post status "revision/revert"
                                        {:entity entity :id test-id :revision_id (:id revision)}))]
    (when-not skip-input-edits?
      (let [inputs [(venues-input "SELECT 2 AS id, 'two' AS name, 2 AS price")]]
        (testing "control: the user edits the inputs of the test whose subject is on A"
          (put! user 200 test-a {:inputs inputs}))
        (testing "control: the user's edit of the inputs of the test whose subject is on B is refused"
          (put! user 403 test-b {:inputs inputs}))))
    (testing "the user's change of the subject to the one on B is refused, and the subject stays"
      (put! user 403 test-a {subject-key on-b})
      (is (= on-a (subject test-a))))
    (testing "control: an admin makes the same change"
      (put! :crowberto 200 test-a {subject-key on-b})
      (is (= on-b (subject test-a))))
    (testing "a revert, to its first revision, which has the subject on B, of a test that an admin moved to the subject on A"
      (put! :crowberto 200 test-b {subject-key on-a})
      (let [creation (last (revisions/revisions model test-b))]
        (testing "premise: the first revision has the subject on B, and the test now has the one on A"
          (is (= on-b (get-in creation [:object subject-key])))
          (is (= on-a (subject test-b))))
        (testing "is refused for the user, and the subject stays"
          (revert! user 403 test-b creation)
          (is (= on-a (subject test-b))))
        (testing "control: an admin reverts it"
          (revert! :crowberto 200 test-b creation)
          (is (= on-b (subject test-b))))))))

(defn- native-query-status
  "The status of `user`'s native query on the Database `db-id`."
  [user db-id]
  (:status (mt/user-http-request-full-response user :post "dataset"
                                               {:database db-id :type "native" :native {:query "SELECT 1"}})))

(deftest a-change-of-subject-to-another-database-needs-native-queries-there-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (perms.tu/with-no-data-perms-for-all-users!
            (mt/with-temp [:model/Collection {coll-id :id} {}]
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
              (let [db-a        (mt/id)
                    card-a      (venues-card coll-id)
                    segment-a   (data-testing.test-util/segment-on (mt/id :venues) "Venues on A")
                    transform-a (data-testing.test-util/id-transform :venues)
                    inputs      [(venues-input "SELECT 1 AS id, 'one' AS name, 1 AS price")]
                    create!     (fn [path subject-key expectations]
                                  (fn [subject-id]
                                    (:id (mt/user-http-request :crowberto :post 200 path
                                                               {subject-key   subject-id
                                                                ;; Random: the moved test's name must differ from the names of the other subject's tests.
                                                                :name         (mt/random-name)
                                                                :inputs       inputs
                                                                :expectations expectations}))))]
                (mt/with-db-perms-for-group! (perms-group/all-users) db-a {:perms/view-data      :unrestricted
                                                                           :perms/create-queries :query-builder-and-native
                                                                           :perms/transforms     :yes}
                  ;; Database B is a second Database with the tables of A.
                  (mt/with-temp-copy-of-db
                    (data-testing.test-util/do-with-writable-connection!
                     (fn []
                       (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id)
                         {:perms/view-data      :unrestricted
                          :perms/create-queries :query-builder
                          :perms/transforms     :no}
                         (mt/with-temp [:model/Card      {card-a-id :id}      card-a
                                        :model/Card      {card-b-id :id}      (venues-card coll-id)
                                        :model/Segment   {segment-a-id :id}   segment-a
                                        :model/Segment   {segment-b-id :id}   (data-testing.test-util/segment-on
                                                                               (mt/id :venues) "Venues on B")
                                        :model/Transform {transform-a-id :id} transform-a
                                        :model/Transform {transform-b-id :id} (data-testing.test-util/id-transform
                                                                               :venues)]
                           (mt/with-model-cleanup [:model/CardTest :model/SegmentTest :model/TransformTest]
                             (testing "premise: the user may run native queries on A and not on B"
                               (is (= 202 (native-query-status :lucky db-a)))
                               (is (= 403 (native-query-status :lucky (mt/id)))))
                             (testing "a card test"
                               (check-change-of-subject
                                :lucky
                                {:entity      "card-test"
                                 :model       :model/CardTest
                                 :path        "ee/card-test/"
                                 :subject-key :card_id
                                 :create!     (create! "ee/card-test" :card_id every-output-row)}
                                card-a-id card-b-id))
                             (testing "a segment test"
                               (check-change-of-subject
                                :lucky
                                {:entity      "segment-test"
                                 :model       :model/SegmentTest
                                 :path        "ee/segment-test/"
                                 :subject-key :segment_id
                                 :create!     (create! "ee/segment-test" :segment_id every-output-row)}
                                segment-a-id segment-b-id))
                             ;; Of the transform assertions, only the `PUT` depends on the rule for a change of
                             ;; subject: the user has no transforms permission on B, so the revert is refused with or
                             ;; without the rule.
                             (testing "a transform test"
                               (check-change-of-subject
                                :lucky
                                {:entity      "transform-test"
                                 :model       :model/TransformTest
                                 :path        "ee/transform-test/"
                                 :subject-key :transform_id
                                 :create!     (create! "ee/transform-test" :transform_id
                                                       [{:type :empty
                                                         :name "no rows"
                                                         :sql  "SELECT * FROM public.venues_summary WHERE id < 0"}])}
                                transform-a-id transform-b-id)))))))))))))))))

(deftest only-a-user-who-may-edit-the-action-changes-the-subject-of-an-action-test-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (data-testing.test-util/with-actions-test-data-and-a-writable-connection
        (mt/with-non-admin-groups-no-root-collection-perms
          (perms.tu/with-no-data-perms-for-all-users!
            (mt/with-temp [:model/Collection {coll-id :id} {}]
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
              (let [db-a   (mt/id)
                    native {:perms/view-data      :unrestricted
                            :perms/create-queries :query-builder-and-native}
                    ;; The table is named with its schema: a copy of a Database has no default schema.
                    renames-category
                    #(data-testing.test-util/query-action-with-sql
                      (data-testing.test-util/renames-category-sql (data-testing.test-util/qualified :categories) "\n" ""))
                    create! (fn [action-id]
                              (:id (mt/user-http-request
                                    :crowberto :post 200 "ee/action-test"
                                    {:action_id    action-id
                                     ;; Random: the moved test's name must differ from the names of the other action's tests.
                                     :name         (mt/random-name)
                                     :parameters   {"id" 1 "name" "Wood"}
                                     :inputs       [(data-testing.test-util/categories-input)]
                                     :expectations [(data-testing.test-util/categories-named "Wood Shop" "Food")]})))]
                (mt/with-actions [_                 {:type          :model
                                                     :dataset_query (data-testing.test-util/table-query :categories)
                                                     :collection_id coll-id}
                                  {on-a :action-id} (renames-category)]
                  ;; Database B is a second Database with the tables of A.
                  (mt/with-temp-copy-of-db
                    (data-testing.test-util/do-with-writable-connection!
                     (fn []
                       (mt/with-actions [_                 {:type          :model
                                                            :dataset_query (data-testing.test-util/table-query :categories)
                                                            :collection_id coll-id}
                                         {on-b :action-id} (renames-category)]
                         (mt/with-model-cleanup [:model/ActionTest]
                           (mt/with-db-perms-for-group! (perms-group/all-users) db-a native
                             (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) native
                               (testing "premise: the user, who writes the actions' collection, may run native queries on A and on B"
                                 (is (= 202 (native-query-status :rasta db-a)))
                                 (is (= 202 (native-query-status :rasta (mt/id)))))
                               (testing "the user may not rename a test: only a user who may edit the action saves a test of it"
                                 (mt/user-http-request :rasta :put 403 (str "ee/action-test/" (create! on-a))
                                                       {:name "The user's name"}))
                               ;; The user has native queries on both Databases, so no refusal below comes from the rule
                               ;; for a change of subject to another Database: the user may edit no action test.
                               (check-change-of-subject
                                :rasta
                                {:entity            "action-test"
                                 :model             :model/ActionTest
                                 :path              "ee/action-test/"
                                 :subject-key       :action_id
                                 :create!           create!
                                 :skip-input-edits? true}
                                on-a on-b)))))))))))))))))
