(ns ^:mb/driver-tests metabase-enterprise.data-testing.run-permission-test
  "What a saved test shows a user who may run it, and who may change what it runs."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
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
