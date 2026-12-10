(ns metabase-enterprise.sandbox.api.gtap-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.api.gtap-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.api.response :as api.response]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.test-util :as queries.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(deftest require-auth-test
  (testing "Must be authenticated to query for GTAPs"
    (mt/with-premium-features #{:sandboxes}
      (is (= (get api.response/response-unauthentic :body)
             (client/client :get 401 "mt/gtap")))
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "mt/gtap"))))))

(def ^:private default-gtap-results
  {:id                   true
   :card_id              true
   :table_id             true
   :group_id             true
   :attribute_remappings {:foo 1}
   :upgrade_failure      nil})

(defmacro ^:private with-gtap-cleanup!
  "Invokes `body` ensuring any `Sandbox` created will be removed afterward. Leaving behind a GTAP can
  case referential integrity failures for any related `Card` that would be cleaned up as part of a `with-temp*` call"
  [& body]
  `(mt/with-premium-features #{:sandboxes}
     (mt/with-model-cleanup [:model/Sandbox]
       ~@body)))

(defn- gtap-post
  "`gtap-data` is a map to be POSTed to the GTAP endpoint"
  [gtap-data]
  (mt/user-http-request :crowberto :post 200 "mt/gtap" gtap-data))

(defn- without-questions
  [sandbox]
  (dissoc sandbox :questions))

(defn- without-states
  [sandbox]
  (update sandbox :questions (partial mapv #(dissoc % :state))))

(deftest validate-token-test
  (testing "POST /api/mt/gtap"
    (testing "Must have a valid token to use GTAPs"
      (with-redefs [premium-features/enable-sandboxes? (constantly false)]
        (mt/with-temporary-setting-values [premium-embedding-token nil]
          (mt/with-temp [:model/Table            {table-id :id} {}
                         :model/PermissionsGroup {group-id :id} {}
                         :model/Card             {card-id :id}  {}]
            (mt/assert-has-premium-feature-error "Sandboxes" (mt/user-http-request :crowberto :post 402 "mt/gtap"
                                                                                   {:table_id             table-id
                                                                                    :group_id             group-id
                                                                                    :card_id              card-id
                                                                                    :attribute_remappings {"foo" 1}}))))))))

(deftest fetch-gtap-test
  (testing "GET /api/mt/gtap/"
    (with-gtap-cleanup!
      (mt/with-temp [:model/Table                  {table-id-1 :id} {}
                     :model/Table                  {table-id-2 :id} {}
                     :model/PermissionsGroup       {group-id-1 :id} {}
                     :model/PermissionsGroup       {group-id-2 :id} {}
                     :model/Card                   {card-id :id} {}
                     :model/Sandbox {gtap-id-1 :id} {:table_id table-id-1
                                                     :group_id group-id-1
                                                     :card_id  card-id}
                     :model/Sandbox {gtap-id-2 :id} {:table_id table-id-2
                                                     :group_id group-id-2
                                                     :card_id  card-id}]
        (testing "Test that we can fetch the list of all GTAPs"
          (is (partial=
               [{:id gtap-id-1 :table_id table-id-1 :group_id group-id-1}
                {:id gtap-id-2 :table_id table-id-2 :group_id group-id-2}]
               (filter
                #(#{gtap-id-1 gtap-id-2} (:id %))
                (mt/user-http-request :crowberto :get 200 "mt/gtap/")))))
        (testing "Test that we can fetch the GTAP for a specific table and group"
          (is (partial=
               {:id gtap-id-1 :table_id table-id-1 :group_id group-id-1}
               (mt/user-http-request :crowberto :get 200 "mt/gtap/"
                                     :group_id group-id-1 :table_id table-id-1))))))))

(deftest create-gtap-test
  (testing "POST /api/mt/gtap"
    (mt/with-temp [:model/Table            {table-id :id} {}
                   ;; the columns of a sandbox's query are checked against those of its Table
                   :model/Field            _              {:table_id table-id :name "ID" :base_type :type/BigInteger}
                   :model/PermissionsGroup {group-id :id} {}]
      (testing "Test that we can create a new GTAP"
        (mt/with-model-cleanup [:model/Card]
          (with-gtap-cleanup!
            (let [post-results (gtap-post {:table_id             table-id
                                           :group_id             group-id
                                           :query                (mt/mbql-query venues)
                                           :attribute_remappings {"foo" 1}})]
              (is (= default-gtap-results
                     (mt/boolean-ids-and-timestamps (without-questions post-results))))
              (is (= post-results
                     (without-states
                      (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" (:id post-results))))))))))
      (testing "Test that we can create a new GTAP without a card, a card_id of null being ignored"
        (with-gtap-cleanup!
          (let [post-results (gtap-post {:table_id             table-id
                                         :group_id             group-id
                                         :card_id              nil
                                         :attribute_remappings {"foo" 1}})]
            (is (= (assoc default-gtap-results :card_id false)
                   (mt/boolean-ids-and-timestamps (without-questions post-results))))
            (is (= post-results
                   (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" (:id post-results))))))))
      (testing "Meaningful errors should be returned if you create an invalid GTAP"
        (mt/with-temp [:model/Field _ {:name "My field" :table_id table-id :base_type :type/Integer}]
          (mt/with-model-cleanup [:model/Card]
            (with-gtap-cleanup!
              (is (=? {:message  "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
                       :expected "type/Integer"
                       :actual   "type/Text"}
                      (mt/user-http-request :crowberto :post 400 "mt/gtap"
                                            {:table_id             table-id
                                             :group_id             group-id
                                             :query                (mt/mbql-query venues
                                                                     {:fields      [[:expression "My field"]]
                                                                      :expressions {"My field" [:ltrim "wow"]}})
                                             :attribute_remappings {"foo" 1}})))
              (is (not (t2/exists? :model/Sandbox :group_id group-id))))))))))

(defn- text-id-query
  "A query of Categories whose `ID` column is text, which a sandbox of Venues refuses."
  []
  (let [mp    (mt/metadata-provider)
        query (-> (lib/query mp (lib.metadata/table mp (mt/id :categories)))
                  (lib/expression "ID" (lib/concat "a" "b")))]
    (lib/with-fields query [(lib/expression-ref query "ID")])))

(defn- row-counts []
  {:cards     (t2/count :model/Card)
   :sandboxes (t2/count :model/Sandbox)})

(deftest validate-sandbox-test
  (testing "POST /api/mt/gtap/validate answers as a save would, and writes nothing"
    (mt/with-premium-features #{:sandboxes}
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Database   {other-db :id} {:engine :h2 :details (:details (mt/db))}
                       :model/PermissionsGroup {group-id :id} {}]
          (met/with-gtaps! {:gtaps {:venues {}}}
            (let [sandbox-id (t2/select-one-pk :model/Sandbox :group_id (:id &group) :table_id (mt/id :venues))
                  ordinary   (:id (mt/user-http-request :crowberto :post 200 "card"
                                                        {:name                   (mt/random-name)
                                                         :display                :table
                                                         :visualization_settings {}
                                                         :dataset_query          (queries.tu/venues-query)}))
                  copy       (:id (first (:questions (mt/user-http-request :crowberto :post 200 "mt/gtap/copy"
                                                                           {:card_ids [ordinary]}))))
                  before     (row-counts)]
              (testing "a write the save accepts"
                (doseq [write [{:id sandbox-id, :query (queries.tu/card-query copy), :source_question_id ordinary}
                               {:id sandbox-id, :query nil, :attribute_remappings {"foo" (mt/id :venues :id)}}
                               {:group_id group-id, :table_id (mt/id :venues), :query (queries.tu/venues-query)}]]
                  (mt/user-http-request :crowberto :post 204 "mt/gtap/validate" write))
                (is (= before (row-counts)))
                (is (nil? (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id))))
              (testing "a write the save refuses, with the save's reason and message"
                (doseq [[label write] {"a card_id"            {:card_id ordinary}
                                       "an ordinary question" {:query (queries.tu/card-query ordinary)}
                                       "another database"     {:query (lib/native-query
                                                                       (lib-be/application-database-metadata-provider other-db)
                                                                       "SELECT ID, NAME FROM VENUES")}
                                       "column types"         {:query (text-id-query)}}]
                  (testing label
                    (let [refusal (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                                        (assoc write :id sandbox-id))]
                      (is (=? (select-keys (mt/user-http-request :crowberto :put 400 (str "mt/gtap/" sandbox-id) write)
                                           [:error-code :message])
                              refusal))
                      (is (some? (:message refusal)))
                      (is (= before (row-counts)))))))
              (testing "a database without :saved-question-sandboxing"
                (let [expected {:error-code "saved-question-sandboxing-unsupported"
                                :message    "Sandboxing with a saved question is not enabled for this database."}
                      query    (queries.tu/venues-query)]
                  (mt/with-dynamic-fn-redefs [driver.u/supports? (fn [_ feature _]
                                                                   (not= feature :saved-question-sandboxing))]
                    (testing "refuses a sandbox query on validate and every write endpoint"
                      (is (=? expected
                              (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                                    {:id sandbox-id, :query query})))
                      (is (=? expected
                              (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                                    {:group_id group-id, :table_id (mt/id :venues), :query query})))
                      (is (=? expected
                              (mt/user-http-request :crowberto :post 400 "mt/gtap"
                                                    {:group_id group-id, :table_id (mt/id :venues), :query query})))
                      (is (=? expected
                              (mt/user-http-request :crowberto :put 400 (str "mt/gtap/" sandbox-id)
                                                    {:query query})))
                      (is (=? expected
                              (mt/user-http-request :crowberto :put 400 "permissions/graph"
                                                    (assoc (data-perms.graph/api-graph)
                                                           :sandboxes [{:id sandbox-id, :query query}]))))
                      (is (= before (row-counts))))
                    (testing "accepts an attribute-only sandbox on validate and writes"
                      (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                            {:id sandbox-id, :query nil, :attribute_remappings {"foo" (mt/id :venues :id)}})
                      (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                            {:group_id group-id, :table_id (mt/id :venues), :attribute_remappings {"foo" (mt/id :venues :id)}})
                      (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id)
                                            {:query nil, :attribute_remappings {"foo" (mt/id :venues :id)}})
                      (is (= before (row-counts)))))))
              (testing "a sandbox that does not exist"
                (mt/user-http-request :crowberto :post 404 "mt/gtap/validate" {:id Integer/MAX_VALUE, :query nil}))
              (testing "a new sandbox without a table"
                (mt/user-http-request :crowberto :post 400 "mt/gtap/validate" {:group_id group-id, :query nil})))))))))

(deftest delete-gtap-test
  (testing "DELETE /api/mt/gtap/:id"
    (testing "Test that we can delete a GTAP"
      (mt/with-temp [:model/Table            {table-id :id} {}
                     :model/Field            _              {:table_id table-id :name "ID" :base_type :type/BigInteger}
                     :model/PermissionsGroup {group-id :id} {}]
        (with-gtap-cleanup!
          (let [{:keys [id]} (gtap-post {:table_id             table-id
                                         :group_id             group-id
                                         :query                (mt/mbql-query venues)
                                         :attribute_remappings {"foo" 1}})]
            (is (= default-gtap-results
                   (mt/boolean-ids-and-timestamps
                    (without-questions (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" id))))))
            (is (= nil
                   (mt/user-http-request :crowberto :delete 204 (format "mt/gtap/%s" id))))
            (is (= "Not found."
                   (mt/user-http-request :crowberto :get 404 (format "mt/gtap/%s" id))))))))))

(deftest update-gtap-test
  (testing "PUT /api/mt/gtap/:id"
    (mt/with-temp [:model/Table            {table-id :id} {}
                   :model/Field            _              {:table_id table-id :name "ID" :base_type :type/BigInteger}
                   :model/PermissionsGroup {group-id :id} {}
                   :model/Card             {card-id :id}  {}]
      (mt/with-premium-features #{:sandboxes}
        (testing "Test that we can update only the attribute remappings for a GTAP"
          (mt/with-temp [:model/Sandbox {gtap-id :id} {:table_id             table-id
                                                       :group_id             group-id
                                                       :card_id              card-id
                                                       :attribute_remappings {"foo" 1}}]
            (is (= (assoc default-gtap-results :attribute_remappings {:bar 2})
                   (mt/boolean-ids-and-timestamps
                    (without-questions
                     (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id)
                                           {:attribute_remappings {:bar 2}})))))))
        (testing "Test that we can add a query via PUT"
          (mt/with-model-cleanup [:model/Card]
            (mt/with-temp [:model/Sandbox {gtap-id :id} {:table_id             table-id
                                                         :group_id             group-id
                                                         :card_id              nil
                                                         :attribute_remappings {"foo" 1}}]
              (is (= default-gtap-results
                     (mt/boolean-ids-and-timestamps
                      (without-questions
                       (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id)
                                             {:query (mt/mbql-query venues)})))))
              ;; the sandbox questions go before the temporary Sandbox does
              (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id) {:query nil}))))
        (testing "Test that removing the card of a sandbox via PUT leaves an ordinary card alone"
          (mt/with-temp [:model/Sandbox {gtap-id :id} {:table_id             table-id
                                                       :group_id             group-id
                                                       :card_id              card-id
                                                       :attribute_remappings {"foo" 1}}]
            (is (= (assoc default-gtap-results :card_id false)
                   (mt/boolean-ids-and-timestamps
                    (without-questions
                     (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id)
                                           {:query nil})))))
            (is (t2/exists? :model/Card :id card-id))))
        (testing "Test that we can remove the card and change attribute remappings via PUT"
          (mt/with-temp [:model/Sandbox {gtap-id :id} {:table_id             table-id
                                                       :group_id             group-id
                                                       :card_id              card-id
                                                       :attribute_remappings {"foo" 1}}]
            (is (= (assoc default-gtap-results :card_id false, :attribute_remappings {:bar 2})
                   (mt/boolean-ids-and-timestamps
                    (without-questions
                     (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id)
                                           {:query                nil
                                            :attribute_remappings {:bar 2}})))))))))))

(deftest bulk-upsert-sandboxes-test
  (testing "PUT /api/permissions/graph"
    (mt/with-temp [:model/Table            {table-id-1 :id} {:db_id (mt/id) :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id} {:db_id (mt/id) :schema "PUBLIC"}
                   :model/Field            _                {:table_id table-id-1 :name "ID" :base_type :type/BigInteger}
                   :model/Field            _                {:table_id table-id-2 :name "ID" :base_type :type/BigInteger}
                   :model/PermissionsGroup {group-id :id}   {}]
      (mt/with-premium-features #{:sandboxes}
        (mt/with-model-cleanup [:model/Sandbox :model/Card]
          (testing "Test that we can create a new sandbox using the permission graph API"
            (let [graph  (-> (data-perms.graph/api-graph)
                             (assoc-in [:groups group-id (mt/id) :view-data] {"PUBLIC" {table-id-1 :sandboxed}})
                             (assoc :sandboxes [{:table_id             table-id-1
                                                 :group_id             group-id
                                                 :query                (mt/mbql-query venues)
                                                 :attribute_remappings {"foo" 1}}]))
                  result (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (=? [{:id                   (mt/malli=? :int)
                        :table_id             table-id-1
                        :group_id             group-id
                        :card_id              pos-int?
                        :attribute_remappings {:foo 1}
                        :questions            [{:id pos-int?}]}]
                      (:sandboxes result)))
              (is (t2/exists? :model/Sandbox :table_id table-id-1 :group_id group-id))))
          (testing "Test that we can update a sandbox using the permission graph API"
            (let [sandbox-id (t2/select-one-fn :id :model/Sandbox
                                               :table_id table-id-1
                                               :group_id group-id)
                  card-id    (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id)
                  graph      (-> (data-perms.graph/api-graph)
                                 (assoc :sandboxes [{:id                   sandbox-id
                                                     :query                (mt/mbql-query venues {:limit 1})
                                                     :attribute_remappings {"foo" 2}}]))
                  result     (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (partial= [{:table_id table-id-1 :group_id group-id}]
                            (:sandboxes result)))
              (is (partial= {:card_id              card-id
                             :attribute_remappings {"foo" 2}}
                            (t2/select-one :model/Sandbox
                                           :table_id table-id-1
                                           :group_id group-id)))))
          (testing "Test that we can create and update multiple sandboxes at once using the permission graph API"
            (let [sandbox-id (t2/select-one-fn :id :model/Sandbox
                                               :table_id table-id-1
                                               :group_id group-id)
                  graph       (-> (data-perms.graph/api-graph)
                                  (assoc-in [:groups group-id (mt/id) :view-data] {"PUBLIC" {table-id-2 :sandboxed}})
                                  (assoc :sandboxes [{:id                   sandbox-id
                                                      :attribute_remappings {"foo" 3}}
                                                     {:table_id             table-id-2
                                                      :group_id             group-id
                                                      :query                (mt/mbql-query venues)
                                                      :attribute_remappings {"foo" 10}}]))
                  result     (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (partial= [{:table_id table-id-1 :group_id group-id}
                             {:table_id table-id-2 :group_id group-id}]
                            (:sandboxes result)))
              ;; Updated sandbox
              (is (partial= {:attribute_remappings {"foo" 3}}
                            (t2/select-one :model/Sandbox
                                           :table_id table-id-1
                                           :group_id group-id)))
              ;; Created sandbox
              (is (=? {:card_id              pos-int?
                       :attribute_remappings {"foo" 10}}
                      (t2/select-one :model/Sandbox
                                     :table_id table-id-2
                                     :group_id group-id))))))))))

(deftest sandbox-and-create-queries-persist-together-test
  (testing "PUT /api/permissions/graph with a sandbox view-data change and a create-queries change persists both (#46450)"
    (mt/with-premium-features #{:sandboxes :advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup {gid :id} {}]
        (mt/with-model-cleanup [:model/Sandbox :model/Card]
          (let [tid   (mt/id :orders)
                graph (-> (data-perms.graph/api-graph)
                          (assoc-in [:groups gid (mt/id) :view-data]     {"PUBLIC" {tid :sandboxed}})
                          (assoc-in [:groups gid (mt/id) :create-queries] {"PUBLIC" {tid :query-builder}})
                          (assoc :sandboxes [{:table_id             tid
                                              :group_id             gid
                                              :query                (mt/mbql-query orders)
                                              :attribute_remappings {"foo" 1}}]))]
            (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)
            (is (t2/exists? :model/Sandbox :table_id tid :group_id gid))
            (is (= :query-builder
                   (get (data-perms/table-permissions-for-groups #{gid} :perms/create-queries {tid (mt/id)}) tid)))))))))

(deftest bulk-upsert-sandboxes-error-test
  (testing "PUT /api/permissions/graph"
    (testing "make sure an error is thrown if the :sandboxes key is included in the request, but the :sandboxes feature
             is not enabled"
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Table            {table-id :id} {:db_id (mt/id) :schema "PUBLIC"}]
        (with-redefs [premium-features/enable-sandboxes? (constantly false)]
          (mt/with-temporary-setting-values [premium-embedding-token nil]
            (mt/assert-has-premium-feature-error
             "Sandboxes"
             (mt/user-http-request :crowberto :put 402 "permissions/graph"
                                   (assoc (data-perms.graph/api-graph)
                                          :sandboxes [{:group_id group-id, :table_id table-id, :card_id 1}])))))))))

(deftest create-sandbox-refuses-worktree-card-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:sandboxes}
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
        (let [opts (worktree.tu/worktree-request-options worktree-id)
              mp   (mt/metadata-provider)]
          (is (= "A sandbox can only use a Card of the default worktree."
                 (mt/user-http-request :crowberto :post 400 "mt/gtap" opts
                                       {:table_id (mt/id :venues)
                                        :query    (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                        :group_id group-id})))
          (is (not (t2/exists? :model/Sandbox :group_id group-id))))))))
