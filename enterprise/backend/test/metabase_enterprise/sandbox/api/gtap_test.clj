(ns metabase-enterprise.sandbox.api.gtap-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.api.gtap-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.api.response :as api.response]
   [metabase.driver.util :as driver.util]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.request.core :as request]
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
   :table_id             true
   :group_id             true
   :attribute_remappings {:foo 1}
   :dataset_query        nil
   :result_metadata      nil
   :content_hash         string?
   :conversion_state     "closed"
   :query_updated_at     true
   :source_question_id   false})

(defn- venues-question []
  (let [mp (mt/metadata-provider)]
    {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}))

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

(deftest validate-token-test
  (testing "POST /api/mt/gtap"
    (testing "Must have a valid token to use GTAPs"
      (with-redefs [premium-features/enable-sandboxes? (constantly false)]
        (mt/with-temporary-setting-values [premium-embedding-token nil]
          (mt/with-temp [:model/Table            {table-id :id} {}
                         :model/PermissionsGroup {group-id :id} {}]
            (mt/assert-has-premium-feature-error "Sandboxes" (mt/user-http-request :crowberto :post 402 "mt/gtap"
                                                                                   {:table_id             table-id
                                                                                    :group_id             group-id
                                                                                    :dataset_query        nil
                                                                                    :attribute_remappings {"foo" 1}}))))))))

(deftest fetch-gtap-test
  (testing "GET /api/mt/gtap/"
    (with-gtap-cleanup!
      (mt/with-temp [:model/Table                  {table-id-1 :id} {}
                     :model/Table                  {table-id-2 :id} {}
                     :model/PermissionsGroup       {group-id-1 :id} {}
                     :model/PermissionsGroup       {group-id-2 :id} {}
                     :model/Sandbox {gtap-id-1 :id} {:table_id table-id-1
                                                     :group_id group-id-1}
                     :model/Sandbox {gtap-id-2 :id} {:table_id table-id-2
                                                     :group_id group-id-2}]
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
    (mt/with-temp [:model/Table            {table-id :id} {:db_id (mt/id)}
                   :model/PermissionsGroup {group-id :id} {}]
      (testing "Test that we can create a new GTAP from a source question"
        (mt/with-temp [:model/Field _ {:table_id table-id}]
          (mt/with-temp [:model/Card {card-id :id} (venues-question)]
            (with-gtap-cleanup!
              (let [post-results (gtap-post {:table_id             table-id
                                             :group_id             group-id
                                             :source_question_id   card-id
                                             :attribute_remappings {"foo" 1}})]
                (is (=? (assoc default-gtap-results
                               :dataset_query      {:database (mt/id)}
                               :result_metadata    seq
                               :source_question_id true)
                        (mt/boolean-ids-and-timestamps post-results)))
                (is (= post-results
                       (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" (:id post-results))))))))))
      (testing "Test that we can create a new attribute-only GTAP"
        (with-gtap-cleanup!
          (let [post-results (gtap-post {:table_id             table-id
                                         :group_id             group-id
                                         :dataset_query        nil
                                         :attribute_remappings {"foo" 1}})]
            (is (=? default-gtap-results
                    (mt/boolean-ids-and-timestamps post-results)))
            (is (= post-results
                   (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" (:id post-results))))))))
      (testing "Meaningful errors should be returned if you create an invalid GTAP"
        (mt/with-temp [:model/Field _ {:name "My field" :table_id table-id :base_type :type/Integer}]
          (with-gtap-cleanup!
            (is (=? {:message  "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
                     :expected "type/Integer"
                     :actual   "type/Text"}
                    (mt/user-http-request :crowberto :post 400 "mt/gtap"
                                          {:table_id             table-id
                                           :group_id             group-id
                                           :dataset_query        (mt/mbql-query venues
                                                                   {:fields      [[:expression "My field"]]
                                                                    :expressions {"My field" [:ltrim "wow"]}})
                                           :attribute_remappings {"foo" 1}})))))))))

(deftest validate-sandbox-test
  (testing "POST /api/mt/gtap/validate"
    (mt/with-premium-features #{:sandboxes}
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id)}]
        (testing "A valid sandbox passes validation and returns no error"
          (mt/with-temp [:model/Field _ {:table_id table-id}
                         :model/Card {card-id :id} (venues-question)]
            (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                  {:table_id           table-id
                                   :source_question_id card-id})))
        (testing "An attribute-only sandbox passes validation, because the validation is not applicable in this case"
          (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                {:table_id      table-id
                                 :dataset_query nil}))
        (testing "An invalid sandbox results in a 400 error being returned"
          (mt/with-temp [:model/Field _ {:name "My field", :table_id table-id, :base_type :type/Integer}]
            (is (=? {:message  "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
                     :expected "type/Integer"
                     :actual   "type/Text"}
                    (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                          {:table_id      table-id
                                           :dataset_query (mt/mbql-query venues
                                                            {:fields      [[:expression "My field"]]
                                                             :expressions {"My field" [:ltrim "wow"]}})})))))
        (testing "A database without the saved question sandboxing features returns a 400 error"
          (mt/with-dynamic-fn-redefs [driver.util/supports? (fn [_ feature _]
                                                              (not= feature :saved-question-sandboxing))]
            (mt/with-temp [:model/Card {card-id :id} (venues-question)]
              (is (=? {:message  "Sandboxing with a saved question is not enabled for this database."}
                      (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                            {:table_id           table-id
                                             :source_question_id card-id}))))))))))

(deftest delete-gtap-test
  (testing "DELETE /api/mt/gtap/:id"
    (testing "Test that we can delete a GTAP"
      (mt/with-temp [:model/Table            {table-id :id} {}
                     :model/PermissionsGroup {group-id :id} {}]
        (with-gtap-cleanup!
          (let [{:keys [id]} (gtap-post {:table_id             table-id
                                         :group_id             group-id
                                         :dataset_query        nil
                                         :attribute_remappings {"foo" 1}})]
            (is (=? default-gtap-results
                    (mt/boolean-ids-and-timestamps
                     (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%s" id)))))
            (is (= nil
                   (mt/user-http-request :crowberto :delete 204 (format "mt/gtap/%s" id))))
            (is (= "Not found."
                   (mt/user-http-request :crowberto :get 404 (format "mt/gtap/%s" id))))))))))

(deftest update-gtap-test
  (testing "PUT /api/mt/gtap/:id"
    (mt/with-temp [:model/Table            {table-id :id} {:db_id (mt/id)}
                   :model/Field            _              {:table_id table-id}
                   :model/PermissionsGroup {group-id :id} {}
                   :model/Card             {card-id :id}  (venues-question)]
      (let [with-sandbox (fn [f]
                           (with-gtap-cleanup!
                             (f (:id (gtap-post {:table_id             table-id
                                                 :group_id             group-id
                                                 :dataset_query        nil
                                                 :attribute_remappings {"foo" 1}})))))
            put!         (fn [gtap-id body]
                           (mt/boolean-ids-and-timestamps
                            (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%s" gtap-id) body)))]
        (testing "Test that we can update only the attribute remappings for a GTAP"
          (with-sandbox
            (fn [gtap-id]
              (is (=? (assoc default-gtap-results :attribute_remappings {:bar 2})
                      (put! gtap-id {:attribute_remappings {:bar 2}}))))))
        (testing "Test that we can copy a source question's query via PUT"
          (with-sandbox
            (fn [gtap-id]
              (is (=? (assoc default-gtap-results
                             :dataset_query      {:database (mt/id)}
                             :result_metadata    seq
                             :source_question_id true)
                      (put! gtap-id {:source_question_id card-id}))))))
        (testing "Test that we can remove the sandbox query via PUT"
          (with-sandbox
            (fn [gtap-id]
              (put! gtap-id {:source_question_id card-id})
              (is (=? default-gtap-results
                      (put! gtap-id {:dataset_query nil}))))))
        (testing "Test that we can remove the sandbox query and change attribute remappings via PUT"
          (with-sandbox
            (fn [gtap-id]
              (put! gtap-id {:source_question_id card-id})
              (is (=? (assoc default-gtap-results :attribute_remappings {:bar 2})
                      (put! gtap-id {:dataset_query        nil
                                     :attribute_remappings {:bar 2}}))))))))))

(deftest bulk-upsert-sandboxes-test
  (testing "PUT /api/permissions/graph"
    (mt/with-temp [:model/Table            {table-id-1 :id} {:db_id (mt/id) :schema "PUBLIC"}
                   :model/Table            {table-id-2 :id} {:db_id (mt/id) :schema "PUBLIC"}
                   :model/Field            _                {:table_id table-id-1}
                   :model/Field            _                {:table_id table-id-2}
                   :model/PermissionsGroup {group-id :id}   {}
                   :model/Card             {card-id-1 :id}  (venues-question)
                   :model/Card             {card-id-2 :id}  (venues-question)]
      (mt/with-premium-features #{:sandboxes}
        (with-gtap-cleanup!
          (testing "Test that we can create a new sandbox using the permission graph API"
            (let [graph  (-> (data-perms.graph/api-graph)
                             (assoc-in [:groups group-id (mt/id) :view-data] {"PUBLIC" {table-id-1 :sandboxed}})
                             (assoc :sandboxes [{:table_id             table-id-1
                                                 :group_id             group-id
                                                 :source_question_id   card-id-1
                                                 :attribute_remappings {"foo" 1}}]))
                  result (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (=? [{:id                   (mt/malli=? :int)
                        :table_id             table-id-1
                        :group_id             group-id
                        :source_question_id   card-id-1
                        :attribute_remappings {:foo 1}}]
                      (:sandboxes result)))
              (is (t2/exists? :model/Sandbox :table_id table-id-1 :group_id group-id))))
          (testing "Test that we can update a sandbox using the permission graph API"
            (let [sandbox-id (t2/select-one-fn :id :model/Sandbox
                                               :table_id table-id-1
                                               :group_id group-id)
                  graph      (-> (data-perms.graph/api-graph)
                                 (assoc :sandboxes [{:id                   sandbox-id
                                                     :source_question_id   card-id-2
                                                     :attribute_remappings {"foo" 2}}]))
                  result     (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (partial= [{:table_id table-id-1 :group_id group-id}]
                            (:sandboxes result)))
              (is (partial= {:card_id              card-id-2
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
                                                      :source_question_id   card-id-1
                                                      :attribute_remappings {"foo" 3}}
                                                     {:table_id             table-id-2
                                                      :group_id             group-id
                                                      :source_question_id   card-id-2
                                                      :attribute_remappings {"foo" 10}}]))
                  result     (mt/user-http-request :crowberto :put 200 "permissions/graph" graph)]
              (is (partial= [{:table_id table-id-1 :group_id group-id}
                             {:table_id table-id-2 :group_id group-id}]
                            (:sandboxes result)))
              ;; Updated sandbox
              (is (partial= {:card_id              card-id-1
                             :attribute_remappings {"foo" 3}}
                            (t2/select-one :model/Sandbox
                                           :table_id table-id-1
                                           :group_id group-id)))
              ;; Created sandbox
              (is (partial= {:card_id              card-id-2
                             :attribute_remappings {"foo" 10}}
                            (t2/select-one :model/Sandbox
                                           :table_id table-id-2
                                           :group_id group-id))))))))))

(deftest sandbox-and-create-queries-persist-together-test
  (testing "PUT /api/permissions/graph with a sandbox view-data change and a create-queries change persists both (#46450)"
    (mt/with-premium-features #{:sandboxes :advanced-permissions}
      (mt/with-temp [:model/PermissionsGroup {gid :id} {}
                     :model/Card             {cid :id} {:dataset_query (mt/mbql-query orders)}]
        (with-gtap-cleanup!
          (let [tid   (mt/id :orders)
                graph (-> (data-perms.graph/api-graph)
                          (assoc-in [:groups gid (mt/id) :view-data]     {"PUBLIC" {tid :sandboxed}})
                          (assoc-in [:groups gid (mt/id) :create-queries] {"PUBLIC" {tid :query-builder}})
                          (assoc :sandboxes [{:table_id             tid
                                              :group_id             gid
                                              :source_question_id   cid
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
                                          :sandboxes [{:group_id      group-id
                                                       :table_id      table-id
                                                       :dataset_query nil}])))))))))

(deftest create-sandbox-refuses-worktree-card-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-additional-premium-features #{:sandboxes}
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
        (let [opts           (worktree.tu/worktree-request-options worktree-id)
              mp             (mt/metadata-provider)
              {card-id :id}  (mt/user-http-request :crowberto :post 200 "card" opts
                                                   {:name                   "Worktree card"
                                                    :display                "table"
                                                    :visualization_settings {}
                                                    :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))})]
          (is (= "A sandbox can only use a Card of the default worktree."
                 (mt/user-http-request :crowberto :post 400 "mt/gtap" opts
                                       {:table_id (mt/id :venues) :source_question_id card-id :group_id group-id})))
          (is (not (t2/exists? :model/Sandbox :group_id group-id))))))))

(deftest failed-sandboxes-test
  (testing "GET /api/mt/gtap/failed"
    (with-gtap-cleanup!
      (let [failed-ids (fn [response] (set (map :id (:data response))))
            baseline   (:total (mt/user-http-request :crowberto :get 200 "mt/gtap/failed"))]
        (mt/with-temp [:model/PermissionsGroup {group-id :id}     {:name "Failed sandbox group"}
                       :model/Table            {table-1 :id}      {:db_id        (mt/id)
                                                                   :schema       "PUBLIC"
                                                                   :display_name "Failed table 1"}
                       :model/Table            {table-2 :id}      {:db_id        (mt/id)
                                                                   :schema       "PUBLIC"
                                                                   :display_name "Failed table 2"}
                       :model/Table            {table-3 :id}      {:db_id        (mt/id)
                                                                   :schema       nil
                                                                   :display_name "Unconverted table"}
                       :model/Table            {healthy-table :id} {:db_id (mt/id)}
                       :model/Card             {card-id :id}      (venues-question)
                       :model/Sandbox          {failed-1 :id}     {:group_id group-id :table_id table-1
                                                                   :conversion_state :failed}
                       :model/Sandbox          {failed-2 :id}     {:group_id group-id :table_id table-2
                                                                   :conversion_state :failed}
                       :model/Sandbox          {unconverted :id}  {:group_id group-id :table_id table-3
                                                                   :card_id card-id :conversion_state nil}
                       :model/Sandbox          {healthy :id}      {:group_id group-id :table_id healthy-table
                                                                   :conversion_state :closed}]
          (testing "lists every failed-conversion sandbox with its group, table, database and schema"
            (let [response (mt/user-http-request :crowberto :get 200 "mt/gtap/failed")]
              (is (= (+ baseline 3) (:total response)))
              (is (=? {failed-1    {:group_id    group-id
                                    :group_name  "Failed sandbox group"
                                    :table_id    table-1
                                    :table_name  "Failed table 1"
                                    :database_id (mt/id)
                                    :schema      "PUBLIC"}
                       unconverted {:table_name "Unconverted table"
                                    :schema     nil}}
                      (m/index-by :id (:data response))))
              (is (not (contains? (failed-ids response) healthy)))))
          (testing "`limit` caps the list but not the count"
            (let [response (mt/user-http-request :crowberto :get 200 "mt/gtap/failed" :limit 1)]
              (is (= (+ baseline 3) (:total response)))
              (is (= 1 (count (:data response))))))
          (testing "a failed sandbox saved again is no longer listed"
            (mt/user-http-request :crowberto :put 200 (format "mt/gtap/%d" failed-2) {:dataset_query nil})
            (let [response (mt/user-http-request :crowberto :get 200 "mt/gtap/failed")]
              (is (= (+ baseline 2) (:total response)))
              (is (not (contains? (failed-ids response) failed-2)))))
          (testing "only admins can read the list"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 "mt/gtap/failed")))))))))

(deftest conversion-failure-test
  (testing "GET /api/mt/gtap/:id/failure"
    (with-gtap-cleanup!
      (mt/with-temp [:model/PermissionsGroup {group-id :id}     {}
                     :model/Segment          {segment-id :id}   {:table_id   (mt/id :venues)
                                                                 :definition (lib/filter
                                                                              (:dataset_query (venues-question))
                                                                              (lib/> (lib.metadata/field
                                                                                      (mt/metadata-provider)
                                                                                      (mt/id :venues :id))
                                                                                     95))}
                     :model/Card             {base-id :id}      (venues-question)
                     :model/Card             {closes-id :id}    {:name          "Venues on a question"
                                                                 :dataset_query (lib/query (mt/metadata-provider)
                                                                                           (lib.metadata/card
                                                                                            (mt/metadata-provider)
                                                                                            base-id))}
                     :model/Card             {refused-id :id}   {:name          "Venues in a segment"
                                                                 :dataset_query (lib/filter
                                                                                 (:dataset_query (venues-question))
                                                                                 (lib.metadata/segment
                                                                                  (mt/metadata-provider)
                                                                                  segment-id))}
                     :model/Sandbox          {closes :id}       {:group_id group-id :table_id (mt/id :venues)
                                                                 :card_id closes-id :conversion_state :failed
                                                                 :attribute_remappings {"a" [:dimension [:field (mt/id :venues :id) nil]]}}
                     :model/Sandbox          {refused :id}      {:group_id group-id :table_id (mt/id :checkins)
                                                                 :card_id refused-id :conversion_state :failed}
                     :model/Sandbox          {deleted :id}      {:group_id group-id :table_id (mt/id :users)
                                                                 :card_id nil :conversion_state :failed}
                     :model/Sandbox          {healthy :id}      {:group_id group-id :table_id (mt/id :categories)
                                                                 :conversion_state :closed}
                     :model/PermissionsGroup {group-2 :id}      {}
                     :model/Sandbox          {unconverted :id}  {:group_id group-2 :table_id (mt/id :venues)
                                                                 :card_id closes-id :conversion_state nil}]
        (let [failure (fn [id] (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%d/failure" id)))]
          (testing "an old question that would close now is named and its query returned unclosed"
            (is (=? {:status          "closes"
                     :source_question {:id            closes-id
                                       :name          "Venues on a question"
                                       :dataset_query {:stages [{:source-card base-id}]}}}
                    (failure closes))))
          (testing "a refused old question carries the refusal and its query unclosed"
            (request/as-admin (t2/delete! :model/Segment :id segment-id))
            (is (=? {:status          "refused"
                     :message         #"Cannot close the query: the segment with ID \d+ does not exist\."
                     :source_question {:id            refused-id
                                       :name          "Venues in a segment"
                                       :dataset_query {:stages [{:filters [["segment" {} segment-id]]}]}}}
                    (failure refused))))
          (testing "a card sandbox that was never converted is explained like a failed one"
            (is (=? {:status          "closes"
                     :source_question {:id closes-id}}
                    (failure unconverted))))
          (testing "a deleted old question"
            (is (= {:status "deleted"} (failure deleted))))
          (testing "nothing is stored"
            (is (=? {:conversion_state :failed, :dataset_query nil, :card_id closes-id}
                    (t2/select-one :model/Sandbox :id closes))))
          (testing "a sandbox that did not fail has no failure"
            (mt/user-http-request :crowberto :get 404 (format "mt/gtap/%d/failure" healthy)))
          (testing "only admins can read a failure"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (format "mt/gtap/%d/failure" closes))))))))))

(deftest conversion-failure-of-a-worktree-question-test
  (testing "GET /api/mt/gtap/:id/failure names a source question outside the default worktree"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-additional-premium-features #{:sandboxes}
        (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
          (let [{card-id :id} (mt/user-http-request :crowberto :post 200 "card"
                                                    (worktree.tu/worktree-request-options worktree-id)
                                                    (merge {:name                   "Worktree venues"
                                                            :display                "table"
                                                            :visualization_settings {}}
                                                           (venues-question)))]
            (mt/with-temp [:model/Sandbox {sandbox-id :id} {:group_id         group-id
                                                            :table_id         (mt/id :venues)
                                                            :card_id          card-id
                                                            :conversion_state :failed}]
              (let [failure (mt/user-http-request :crowberto :get 200 (format "mt/gtap/%d/failure" sandbox-id))]
                (is (=? {:status          "refused"
                         :message         (str "Cannot use the question: a sandbox can only use a question of the "
                                               "default worktree. Open its query to copy it into this sandbox.")
                         :source_question {:id            card-id
                                           :name          "Worktree venues"
                                           :dataset_query {:stages [{:source-table (mt/id :venues)}]}}}
                        failure))
                (testing "its query closes as a sandbox query"
                  (is (=? {:status "closed"}
                          (mt/user-http-request :crowberto :post 200 "mt/gtap/close"
                                                {:table_id      (mt/id :venues)
                                                 :dataset_query (get-in failure [:source_question :dataset_query])}))))))))))))
