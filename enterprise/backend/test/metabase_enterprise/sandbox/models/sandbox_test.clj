(ns metabase-enterprise.sandbox.models.sandbox-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.models.sandbox-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.sandbox.models.sandbox :as sandboxes]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase-enterprise.sandbox.test-util :as sbx.tu]
   [metabase-enterprise.test :as met]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.measures.test-util :as measures.tu]
   [metabase.native-query-snippets.models.native-query-snippet :as native-query-snippet]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(defn- create-and-delete-sandbox!
  "Create `sandbox` through [[sandboxes/create-sandboxes!]], delete it again, and return `:ok`."
  [sandbox]
  (let [[{sandbox-id :id}] (sandboxes/create-sandboxes! [sandbox])]
    (t2/delete! :model/Sandbox :id sandbox-id)
    :ok))

(deftest disallow-changing-table-id-test
  (testing "You can't change the table_id of a sandbox after it has been created."
    (mt/with-temp [:model/Sandbox gtap {:table_id (mt/id :venues)
                                        :group_id (u/the-id (perms-group/all-users))}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"You cannot change the table of a sandbox"
           (t2/update! :model/Sandbox :id (:id gtap) {:table_id (mt/id :checkins)}))))))

(deftest group-id-is-frozen-test
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/PermissionsGroup {other-group-id :id} {}
                 :model/Sandbox          {sandbox-id :id} {:table_id (mt/id :venues) :group_id group-id}]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"You cannot change the group of a sandbox"
         (t2/update! :model/Sandbox :id sandbox-id {:group_id other-group-id})))
    (is (= group-id (t2/select-one-fn :group_id :model/Sandbox :id sandbox-id)))
    (testing "writing the same group id is no change"
      (is (= 0 (t2/update! :model/Sandbox :id sandbox-id {:group_id group-id}))))))

(deftest attribute-remappings-shape-test
  (testing "schema"
    (doseq [remappings [{"cat" true} {"" "CATEGORY_ID"}]]
      (is (not (mr/validate ::sandbox.schema/sandbox.update {:id 1 :attribute_remappings remappings}))))
    (is (mr/validate ::sandbox.schema/sandbox.update {:id 1 :attribute_remappings {"cat" "CATEGORY_ID"}})))
  (testing "update normalizes the stored remappings"
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Sandbox {sandbox-id :id} {:table_id             (mt/id :venues)
                                                    :group_id             group-id
                                                    :attribute_remappings {"cat" "CATEGORY_ID"}}]
      (is (= 1 (t2/update! :model/Sandbox :id sandbox-id {:attribute_remappings {:cat (mt/id :venues :category_id)}})))
      (is (= {"cat" (mt/id :venues :category_id)}
             (t2/select-one-fn :attribute_remappings :model/Sandbox :id sandbox-id))))))

(deftest card-columns-checked-only-when-card-changes-test
  (testing "an update checks the sandbox Card's columns against the Table only when it sets the Card"
    (let [mp    (mt/metadata-provider)
          query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                     :model/Card             {card-id :id}  {:dataset_query   query
                                                             :result_metadata (qp.preprocess/query->expected-cols query)}
                     :model/Card             {other-id :id} {:dataset_query   query
                                                             :result_metadata (qp.preprocess/query->expected-cols query)}
                     :model/Sandbox          {sandbox-id :id} {:table_id (mt/id :venues) :group_id group-id :card_id card-id}]
        (let [checks (atom 0)]
          (mt/with-dynamic-fn-redefs [sandboxes/table-field-names->cols (let [f (mt/original-fn #'sandboxes/table-field-names->cols)]
                                                                          (fn [database-id table-id] (swap! checks inc) (f database-id table-id)))]
            (sandboxes/update-sandboxes! [{:id sandbox-id :attribute_remappings {"cat" "CATEGORY_ID"}}])
            (is (= 0 @checks))
            (sandboxes/update-sandboxes! [{:id sandbox-id :card_id card-id}])
            (is (= 0 @checks))
            (sandboxes/update-sandboxes! [{:id sandbox-id :card_id other-id}])
            (is (= 1 @checks))))))))

(deftest insert-removes-native-access-of-each-group-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (perms/set-database-permission! group-1 (mt/id) :perms/create-queries :query-builder-and-native)
    (perms/set-database-permission! group-2 (mt/id) :perms/create-queries :query-builder-and-native)
    (perms/set-database-permission! group-3 (mt/id) :perms/create-queries :no)
    (try
      (doseq [sandbox [{:table_id (mt/id :venues) :group_id group-1}
                       {:table_id (mt/id :checkins) :group_id group-2}
                       {:table_id (mt/id :venues) :group_id group-3}]]
        (sandboxes/create-sandboxes! [sandbox]))
      (is (= {(mt/id :venues) :query-builder}
             (perms/table-permissions-for-groups #{group-1} :perms/create-queries {(mt/id :venues) (mt/id)})))
      (is (= {(mt/id :checkins) :query-builder}
             (perms/table-permissions-for-groups #{group-2} :perms/create-queries {(mt/id :checkins) (mt/id)})))
      (testing "a group without native access keeps its access"
        (is (= {(mt/id :venues) :no}
               (perms/table-permissions-for-groups #{group-3} :perms/create-queries {(mt/id :venues) (mt/id)}))))
      (finally
        (t2/delete! :model/Sandbox :group_id [:in #{group-1 group-2 group-3}])))))

(deftest disallow-queries-that-add-columns-test
  (testing "Don't allow saving a Sandboxing query that contains columns not in the Table it replaces (#13715)"
    (doseq [[msg f] {"Create a new GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card card {:dataset_query   query
                                                        :result_metadata (qp.preprocess/query->expected-cols query)}]
                         (create-and-delete-sandbox! {:table_id (mt/id :venues)
                                                      :group_id (u/the-id (perms-group/all-users))
                                                      :card_id  (:id card)})))

                     "Update an existing GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card                   card {:dataset_query   query
                                                                          :result_metadata (qp.preprocess/query->expected-cols query)}
                                      :model/Sandbox gtap {:table_id (mt/id :venues)
                                                           :group_id (u/the-id (perms-group/all-users))}]
                         (sandboxes/update-sandboxes! [{:id (:id gtap) :card_id (:id card)}])
                         :ok))

                     "Update query for Card associated with an existing GTAP"
                     (fn [query]
                       (mt/with-temp [:model/Card                   card {:dataset_query   (mt/mbql-query venues)
                                                                          :result_metadata (qp.preprocess/query->expected-cols (mt/mbql-query venues))}
                                      :model/Sandbox _    {:table_id (mt/id :venues)
                                                           :group_id (u/the-id (perms-group/all-users))
                                                           :card_id  (:id card)}]
                         (t2/update! :model/Card :id (:id card) {:dataset_query query})
                         :ok))}]
      (testing (str "\n" msg "\n")
        (testing "sanity check"
          (is (= :ok
                 (f (mt/mbql-query venues)))))
        (testing "removing columns = ok"
          (is (= :ok
                 (f (mt/mbql-query venues {:fields [$id $name]})))))
        (testing "changing order of columns = ok"
          (is (= :ok
                 (f (mt/mbql-query venues
                      {:fields (for [id (shuffle (map :id (qp.preprocess/query->expected-cols (mt/mbql-query venues))))]
                                 [:field id nil])})))))))))

(deftest disallow-queries-that-change-types-test
  (testing "Don't allow saving a Sandboxing query that changes the type of a column vs. the type in the Table it replaces (#13715)"
    (mt/with-premium-features #{:sandboxes}
      (doseq [[msg f] {"Create a new GTAP"
                       (fn [metadata]
                         (mt/with-temp [:model/Card card {:dataset_query   (mt/mbql-query venues)
                                                          :result_metadata metadata}]
                           (create-and-delete-sandbox! {:table_id (mt/id :venues)
                                                        :group_id (u/the-id (perms-group/all-users))
                                                        :card_id  (:id card)})))

                       "Update an existing GTAP"
                       (fn [metadata]
                         (mt/with-temp [:model/Card                   card {:dataset_query   (mt/mbql-query venues)
                                                                            :result_metadata metadata}
                                        :model/Sandbox gtap {:table_id (mt/id :venues)
                                                             :group_id (u/the-id (perms-group/all-users))}]
                           (sandboxes/update-sandboxes! [{:id (:id gtap) :card_id (:id card)}])
                           :ok))

                       "Update query for Card associated with an existing GTAP"
                       (fn [metadata]
                         (mt/with-temp [:model/Card                   card {:dataset_query   (mt/mbql-query venues)
                                                                            :result_metadata (qp.preprocess/query->expected-cols (mt/mbql-query venues))}
                                        :model/Sandbox _    {:table_id (mt/id :venues)
                                                             :group_id (u/the-id (perms-group/all-users))
                                                             :card_id  (:id card)}]
                           (queries.card/update-cards! [{:id (:id card) :result_metadata metadata}])
                           :ok))}]
        (testing (str "\n" msg "\n")
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Sandbox Questions can't return columns that have different types than the Table they are sandboxing"
               (f (-> (vec (qp.preprocess/query->expected-cols (mt/mbql-query venues)))
                      (assoc-in [0 :base_type] :type/Text)))))
          (testing "type changes to a descendant type = ok"
            (is (= :ok
                   (f
                    (-> (vec (qp.preprocess/query->expected-cols (mt/mbql-query venues)))
                        (assoc-in [0 :base_type] :type/BigInteger)))))))))))

(deftest add-sandboxes-to-permissions-graph-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-full-data-perms-for-all-users!
      (testing "Sandbox definitions in the DB are automatically added to the permissions graph"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data
                  {"PUBLIC"
                   {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph {})))))
      (testing "When perms are set at the DB level, incorporating a sandbox breaks them out to table-level"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data {"PUBLIC"
                              {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph
                {(u/the-id (perms-group/all-users))
                 {(mt/id)
                  {:view-data :unrestricted}}})))))
      (testing "When perms are set at the schema level, incorporating a sandbox breaks them out to table-level"
        (mt/with-temp [:model/Sandbox _gtap {:table_id (mt/id :venues)
                                             :group_id (u/the-id (perms-group/all-users))}]
          (is (partial=
               {(u/the-id (perms-group/all-users))
                {(mt/id)
                 {:view-data
                  {"PUBLIC"
                   {(mt/id :venues) :sandboxed}}}}}
               (sandboxes/add-sandboxes-to-permissions-graph
                {(u/the-id (perms-group/all-users))
                 {(mt/id)
                  {:view-data :unrestricted}}}))))))))

;;; ------------------------------------------ sandbox dependency set guard -------------------------------------------

(def ^:private forbidden-msg
  #"You don't have permissions to do that")
(def ^:private forbidden-message
  "You don't have permissions to do that.")

(defn- untouched-test
  "Asserts a non-admin may still write an unrelated entity of the same kind: `write` is called with the map from
  `with-policy` and must return the number of rows it writes."
  [with-policy write]
  (testing "an unrelated entity of the same kind is untouched"
    (with-policy
      (fn [policy]
        (mt/with-test-user :rasta
          (is (= 1 (write policy))))))))

(defn- snippet-query
  "A native query on VENUES filtered by `{{snippet: <snippet-name>}}`; Lib resolves the tag's `:snippet-id` by name."
  [{snippet-name :name}]
  (lib/native-query (mt/metadata-provider) (format "SELECT * FROM VENUES WHERE {{snippet: %s}}" snippet-name)))

(defn- venues-cols
  "The result metadata of a query on VENUES returning only the columns named by `col-names`."
  [& col-names]
  (filterv (comp (set col-names) :name) (qp.preprocess/query->expected-cols (mt/mbql-query venues))))

(defn- with-card-policy [f]
  (mt/with-temp [:model/PermissionsGroup group {}
                 :model/Card             card  {:dataset_query   (mt/mbql-query venues)
                                                :result_metadata (venues-cols "ID" "NAME")}
                 :model/Card             other {:dataset_query (mt/mbql-query venues)}
                 :model/Sandbox          _     {:table_id (mt/id :venues), :group_id (:id group), :card_id (:id card)}]
    (f {:card card, :other other})))

(deftest only-admins-delete-sandbox-source-card-test
  (mt/with-premium-features #{:sandboxes}
    (testing "a non-admin who writes the card may not delete it, through the permission question or the endpoint"
      (with-card-policy
        (fn [{:keys [card]}]
          (mt/with-test-user :rasta
            (is (false? (boolean (queries/can-delete? card)))))
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :delete 403 (str "card/" (:id card)))))
          (is (t2/exists? :model/Card :id (:id card))))))
    (testing "an admin may delete it"
      (with-card-policy
        (fn [{:keys [card]}]
          (mt/with-test-user :crowberto
            (is (true? (boolean (queries/can-delete? card)))))
          (mt/user-http-request :crowberto :delete 204 (str "card/" (:id card)))
          (is (not (t2/exists? :model/Card :id (:id card)))))))
    (testing "a non-admin may delete an unrelated card"
      (with-card-policy
        (fn [{:keys [other]}]
          (mt/user-http-request :rasta :delete 204 (str "card/" (:id other)))
          (is (not (t2/exists? :model/Card :id (:id other)))))))
    (untouched-test
     with-card-policy
     (fn [{:keys [other]}]
       (t2/update! :model/Card :id (:id other) {:dataset_query (mt/mbql-query venues {:limit 1})})))))

(deftest only-admins-pass-update-check-on-sandbox-source-card-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(update-check [card changes]
              (api/update-check (t2/select-one :model/Card :id (:id card)) changes))
            (guarded-changes []
              [["query"           {:dataset_query (mt/mbql-query venues {:limit 1})}]
               ["result metadata" {:result_metadata (venues-cols "ID" "NAME" "LATITUDE")}]
               ["archive"         {:archived true}]
               ["type -> model"   {:type :model}]
               ["type -> metric"  {:type "metric"}]
               ["entity id"       {:entity_id (u/generate-nano-id)}]])]
      (testing "a non-admin is refused"
        (with-card-policy
          (fn [{:keys [card]}]
            (mt/with-test-user :rasta
              (doseq [[change-name changes] (guarded-changes)]
                (testing change-name
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (update-check card changes)))))))))
      (testing "an admin may do all of it"
        (with-card-policy
          (fn [{:keys [card]}]
            (mt/with-test-user :crowberto
              (doseq [[change-name changes] (guarded-changes)]
                (testing change-name
                  (is (true? (update-check card changes)))))))))
      (testing "a value the card already has is no change"
        (with-card-policy
          (fn [{:keys [card]}]
            (mt/with-test-user :rasta
              (is (true? (update-check card {:dataset_query   (:dataset_query card)
                                             :result_metadata (:result_metadata card)
                                             :archived        false
                                             :name            "Renamed"})))))))
      (testing "an unrelated card is untouched"
        (with-card-policy
          (fn [{:keys [other]}]
            (mt/with-test-user :rasta
              (is (true? (update-check other {:dataset_query (mt/mbql-query venues {:limit 1})}))))))))))

(deftest only-admins-pass-update-check-on-sandbox-source-card-for-every-column-test
  (mt/with-premium-features #{:sandboxes}
    (with-card-policy
      (fn [{:keys [card]}]
        (let [card (t2/select-one :model/Card :id (:id card))]
          (mt/with-temp [:model/Collection coll {}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll)
            (testing "a non-admin may still change what does not touch what a sandbox reads"
              (mt/with-test-user :rasta
                (doseq [[change-name changes] [["name"                   {:name (mt/random-name)}]
                                               ["description"            {:description "new"}]
                                               ["display"                {:display :bar}]
                                               ["visualization settings" {:visualization_settings {:table.pivot false}}]
                                               ["collection"             {:collection_id (:id coll)}]
                                               ["collection position"    {:collection_position 1}]
                                               ["parameters"             {:parameters [{:id "p", :type :category, :name "P", :slug "p"}]}]
                                               ["cache ttl"              {:cache_ttl 10}]]]
                  (testing change-name
                    (is (true? (api/update-check card changes)))))))
            (testing "a non-admin may send admin-only columns back unchanged, in the form an API client uses"
              (mt/with-test-user :rasta
                (is (keyword? (:type card)))
                (is (keyword? (:query_type card)))
                (is (true? (api/update-check card {:name       (mt/random-name)
                                                   :type       (name (:type card))
                                                   :query_type (name (:query_type card))})))
                (testing "but not with a new value in string form"
                  (doseq [changes [{:type "model"} {:type "metric"} {:query_type "native"}]]
                    (testing changes
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg
                                            (api/update-check card changes))))))))))))))

(deftest only-admins-move-sandbox-source-card-into-a-container-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/Dashboard dashboard {}
                   :model/Document  document  {}]
      (testing "a non-admin may not move a policy Card into a Dashboard or a Document, whose delete would delete it"
        (with-card-policy
          (fn [{:keys [card other]}]
            (let [card  (t2/select-one :model/Card :id (:id card))
                  other (t2/select-one :model/Card :id (:id other))]
              (mt/with-test-user :rasta
                (doseq [changes [{:dashboard_id (:id dashboard)} {:document_id (:id document)}]]
                  (testing changes
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (api/update-check card changes)))
                    (testing "but may move an unrelated Card"
                      (is (true? (api/update-check other changes)))))))
              (mt/with-test-user :crowberto
                (testing "an admin may"
                  (is (true? (api/update-check card {:dashboard_id (:id dashboard)})))))))))
      (testing "a non-admin may move a policy Card out of a Dashboard or a Document"
        (with-card-policy
          (fn [{:keys [card]}]
            (doseq [[container changes] [[{:dashboard_id (:id dashboard)} {:dashboard_id nil}]
                                         [{:document_id (:id document)} {:document_id nil}]]]
              (testing changes
                (let [card (merge (t2/select-one :model/Card :id (:id card)) container)]
                  (mt/with-test-user :rasta
                    (is (true? (api/update-check card (assoc changes :collection_id nil))))))))))))))

(deftest non-admin-may-revert-a-rename-of-a-sandbox-source-card-test
  (testing "a non-admin may revert a policy Card to a revision that differs only in its name"
    (mt/with-premium-features #{:sandboxes}
      (with-card-policy
        (fn [{:keys [card]}]
          (let [card-id    (:id card)
                push!      (fn [creation?]
                             (revisions.tu/push-revision! {:object       (t2/select-one :model/Card :id card-id)
                                                           :entity       :model/Card
                                                           :id           card-id
                                                           :user-id      (mt/user->id :crowberto)
                                                           :is-creation? creation?}))
                _          (push! true)
                first-id   (t2/select-one-fn :id :model/Revision :model "Card" :model_id card-id)]
            (t2/update! :model/Card :id card-id {:name "Renamed"})
            (push! false)
            (mt/user-http-request :rasta :post 200 "revision/revert" {:entity      :card
                                                                      :id          card-id
                                                                      :revision_id first-id})
            (is (= (:name card) (t2/select-one-fn :name :model/Card :id card-id)))))))))

(deftest only-admins-change-sandbox-source-card-through-every-write-path-test
  (mt/with-premium-features #{:sandboxes}
    (with-card-policy
      (fn [{:keys [card]}]
        (let [card-id (:id card)
              query   (:dataset_query card)]
          (testing "PUT /api/card/:id"
            (mt/user-http-request :rasta :put 403 (str "card/" card-id) {:dataset_query (mt/mbql-query venues {:limit 1})})
            (is (= query (t2/select-one-fn :dataset_query :model/Card :id card-id))))
          (testing "POST /api/revision/revert"
            (revisions.tu/push-revision! {:object       (t2/select-one :model/Card :id card-id)
                                          :entity       :model/Card
                                          :id           card-id
                                          :user-id      (mt/user->id :crowberto)
                                          :is-creation? true})
            (let [first-revision-id (t2/select-one-fn :id :model/Revision :model "Card" :model_id card-id)]
              (t2/update! :model/Card :id card-id {:dataset_query (mt/mbql-query venues {:limit 2})})
              (let [changed (t2/select-one-fn :dataset_query :model/Card :id card-id)]
                (revisions.tu/push-revision! {:object       (t2/select-one :model/Card :id card-id)
                                              :entity       :model/Card
                                              :id           card-id
                                              :user-id      (mt/user->id :crowberto)
                                              :is-creation? false})
                (mt/user-http-request :rasta :post 403 "revision/revert" {:entity      :card
                                                                          :id          card-id
                                                                          :revision_id first-revision-id})
                (is (= changed (t2/select-one-fn :dataset_query :model/Card :id card-id))))))
          (testing "PUT /api/agent/v1/question/:id"
            (mt/user-http-request :rasta :put 403 (str "agent/v1/question/" card-id) {:archived true})
            (is (false? (t2/select-one-fn :archived :model/Card :id card-id))))
          (testing "the question_write MCP tool"
            (mt/with-test-user :rasta
              (let [{:keys [result error]} (registry/call-tool v2.tu/all-scopes (str (random-uuid)) "question_write"
                                                               {:method "update" :id card-id :archived true})]
                (is (or (:isError result) error) (some-> error :message message/render))
                (is (false? (t2/select-one-fn :archived :model/Card :id card-id)))))))))))

(defn- do-with-snippet-policy!
  "Call `f` with a policy whose snippet `outer` splices in snippet `inner`, which in turn reads Card `nested-card`
  through a `{{#card}}` tag."
  [f]
  (let [inner-name (mt/random-name)
        outer-name (mt/random-name)]
    (mt/with-temp [:model/PermissionsGroup group       {}
                   :model/Card             nested-card {:dataset_query (mt/mbql-query venues {:limit 1})}]
      (mt/with-model-cleanup [:model/NativeQuerySnippet]
        (let [[inner]       (native-query-snippet/create-snippets!
                             [{:name       inner-name
                               :content    (format "ID IN (SELECT ID FROM {{#%d-nested}})" (:id nested-card))
                               :creator_id (mt/user->id :crowberto)}])
              [outer other] (native-query-snippet/create-snippets!
                             [{:name       outer-name
                               :content    (format "{{snippet: %s}}" inner-name)
                               :creator_id (mt/user->id :crowberto)}
                              {:name       (mt/random-name)
                               :content    "1 = 1"
                               :creator_id (mt/user->id :crowberto)}])]
          (mt/with-temp [:model/Card    policy {:dataset_query (snippet-query outer)}
                         :model/Sandbox _      {:table_id (mt/id :venues)
                                                :group_id (:id group)
                                                :card_id  (:id policy)}]
            (f {:inner inner, :outer outer, :other other, :nested-card nested-card})))))))

(deftest only-admins-change-card-read-by-sandbox-through-snippet-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(update-check [nested-card]
              (api/update-check (t2/select-one :model/Card :id (:id nested-card)) {:dataset_query (mt/mbql-query venues)}))]
      (testing "a non-admin is refused the query of the nested Card"
        (do-with-snippet-policy!
         (fn [{:keys [nested-card]}]
           (mt/with-test-user :rasta
             (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (update-check nested-card)))))))
      (testing "a non-admin is refused the type of the nested Card"
        (do-with-snippet-policy!
         (fn [{:keys [nested-card]}]
           (mt/with-test-user :rasta
             (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg
                                   (api/update-check (t2/select-one :model/Card :id (:id nested-card)) {:type :model})))))))
      (testing "an admin may change it"
        (do-with-snippet-policy!
         (fn [{:keys [nested-card]}]
           (mt/with-test-user :crowberto
             (is (true? (update-check nested-card))))))))))

(deftest only-admins-can-change-a-snippet-a-sandbox-is-built-out-of-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(update-check [snippet changes]
              (api/update-check (t2/select-one :model/NativeQuerySnippet :id (:id snippet)) changes))
            (guarded-changes [{:keys [inner outer]}]
              [["content"                       outer {:content "1 = 1"}]
               ["name"                          outer {:name (mt/random-name)}]
               ["archive"                       outer {:archived true}]
               ["entity id"                     outer {:entity_id (u/generate-nano-id)}]
               ["content of the nested snippet" inner {:content "2 = 2"}]])]
      (testing "a non-admin is refused"
        (do-with-snippet-policy!
         (fn [policy]
           (mt/with-test-user :rasta
             (doseq [[change-name snippet changes] (guarded-changes policy)]
               (testing change-name
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (update-check snippet changes)))))))))
      (testing "an admin may do all of it"
        (do-with-snippet-policy!
         (fn [policy]
           (mt/with-test-user :crowberto
             (doseq [[change-name snippet changes] (guarded-changes policy)]
               (testing change-name
                 (is (true? (update-check snippet changes)))))))))
      (testing "a change that does not touch what the sandbox reads is allowed"
        (do-with-snippet-policy!
         (fn [{:keys [outer]}]
           (mt/with-test-user :rasta
             (is (true? (update-check outer {:description "A description"})))))))
      (testing "an unrelated snippet is untouched"
        (do-with-snippet-policy!
         (fn [{:keys [other]}]
           (mt/with-test-user :rasta
             (is (true? (update-check other {:content "2 = 2"}))))))))))

(deftest only-admins-change-sandbox-source-snippet-through-endpoint-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(put-url [snippet]
              (str "native-query-snippet/" (:id snippet)))]
      (do-with-snippet-policy!
       (fn [{:keys [inner outer other]}]
         (testing "a non-admin is refused"
           (doseq [[change-name snippet changes] [["content"                       outer {:content "1 = 1"}]
                                                  ["name"                          outer {:name (mt/random-name)}]
                                                  ["archive"                       outer {:archived true}]
                                                  ["content of the nested snippet" inner {:content "2 = 2"}]]]
             (testing change-name
               (is (= forbidden-message
                      (mt/user-http-request :rasta :put 403 (put-url snippet) changes))))))
         (testing "the snippets are unchanged"
           (is (= (:content outer) (t2/select-one-fn :content :model/NativeQuerySnippet :id (:id outer))))
           (is (= (:name outer) (t2/select-one-fn :name :model/NativeQuerySnippet :id (:id outer))))
           (is (false? (t2/select-one-fn :archived :model/NativeQuerySnippet :id (:id outer))))
           (is (= (:content inner) (t2/select-one-fn :content :model/NativeQuerySnippet :id (:id inner)))))
         (testing "an admin may change them"
           (is (=? {:content "1 = 1"}
                   (mt/user-http-request :crowberto :put 200 (put-url outer) {:content "1 = 1"}))))
         (testing "a non-admin may change an unrelated snippet"
           (is (=? {:content "2 = 2"}
                   (mt/user-http-request :rasta :put 200 (put-url other) {:content "2 = 2"})))))))))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- price-above
  "A Segment definition: VENUES.PRICE above `n`."
  [n]
  (lib/filter (venues-query)
              (lib/> (lib.metadata/field (mt/metadata-provider) (mt/id :venues :price)) n)))

(defn- with-segment-policy
  "A policy filtering on Segment `outer`, whose definition filters on Segment `inner`."
  [f]
  (mt/with-temp [:model/PermissionsGroup group  {}
                 :model/Segment          inner  {:table_id (mt/id :venues), :definition (price-above 2)}
                 :model/Segment          outer  {:table_id   (mt/id :venues)
                                                 :definition (lib/filter (venues-query)
                                                                         (lib.metadata/segment (mt/metadata-provider)
                                                                                               (:id inner)))}
                 :model/Segment          other  {:table_id (mt/id :venues), :definition (price-above 3)}
                 :model/Card             policy {:dataset_query (lib/filter (venues-query)
                                                                            (lib.metadata/segment (mt/metadata-provider)
                                                                                                  (:id outer)))}
                 :model/Sandbox          _      {:table_id (mt/id :venues)
                                                 :group_id (:id group)
                                                 :card_id  (:id policy)}]
    (f {:inner inner, :outer outer, :other other})))

(defn- with-table-writer!
  "Calls `thunk` as a data analyst, not an admin, who may write the Segments and Measures of VENUES."
  [thunk]
  (mt/with-premium-features #{:sandboxes :advanced-permissions}
    (mt/with-temp [:model/PermissionsGroup {group-id :id}   {}
                   :model/User             {analyst-id :id} {:is_data_analyst true}]
      (perms-group-membership/add-users-to-groups! [{:user analyst-id :group group-id}])
      (perms/set-table-permission! group-id (mt/id :venues) :perms/view-data :unrestricted)
      (mt/with-current-user analyst-id
        (thunk)))))

(deftest only-admins-can-change-a-segment-a-sandbox-is-built-out-of-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(update-check [segment changes]
              (api/update-check (t2/select-one :model/Segment :id (:id segment)) changes))
            (guarded-changes [{:keys [inner outer]}]
              [["definition"                       outer {:definition (price-above 4)}]
               ["archive"                          outer {:archived true}]
               ["table"                            outer {:table_id (mt/id :checkins)}]
               ["definition of the nested segment" inner {:definition (price-above 4)}]])]
      (testing "a non-admin is refused"
        (with-segment-policy
          (fn [policy]
            (mt/with-test-user :rasta
              (doseq [[change-name segment changes] (guarded-changes policy)]
                (testing change-name
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (update-check segment changes)))))))))
      (testing "an admin may do all of it"
        (with-segment-policy
          (fn [policy]
            (mt/with-test-user :crowberto
              (doseq [[change-name segment changes] (guarded-changes policy)]
                (testing change-name
                  (is (true? (update-check segment changes)))))))))
      (testing "an unrelated segment is untouched, for a non-admin who writes the Table's Segments"
        (with-segment-policy
          (fn [{:keys [other outer]}]
            (with-table-writer!
              (fn []
                (is (true? (update-check other {:definition (price-above 5)})))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg
                                      (update-check outer {:definition (price-above 5)})))))))))))

(defn- sum-where-measure-definition
  "A Measure definition summing VENUES.PRICE over the rows matching `segment-id`."
  [segment-id]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (venues-query)
                   (lib/sum-where (lib.metadata/field mp (mt/id :venues :price))
                                  (lib.metadata/segment mp segment-id)))))

(defn- sum-of-price
  "A Measure definition: the sum of VENUES.PRICE (or, for an even `n`, of VENUES.LATITUDE, so that consecutive writes
  change something)."
  [n]
  (measures.tu/measure-definition (mt/id :venues) (mt/id :venues (if (odd? n) :price :latitude))))

(defn- measure-then-filter-query
  "A two-stage query: aggregate VENUES by CATEGORY_ID with `measure-id`, then keep only the groups whose measure
  is above 10 -- the measure decides which rows come back."
  [measure-id]
  (let [mp            (mt/metadata-provider)
        aggregated    (-> (venues-query)
                          (lib/aggregate (lib.metadata/measure mp measure-id))
                          (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))
        measure-col-1 (m/find-first #(:is-aggregation (lib/display-info aggregated %))
                                    (lib/returned-columns aggregated))
        stage-2       (lib/append-stage aggregated)
        measure-col-2 (m/find-first #(= (lib/display-name stage-2 %) (lib/display-name aggregated measure-col-1))
                                    (lib/filterable-columns stage-2))]
    (lib/filter stage-2 (lib/> measure-col-2 10))))

(defn- with-measure-policy
  "A policy aggregating with Measure `measure`, whose `sum-where` reads Segment `segment`."
  [f]
  (mt/with-temp [:model/PermissionsGroup group   {}
                 :model/Segment          segment {:table_id (mt/id :venues), :definition (price-above 2)}
                 :model/Measure          measure {:definition (sum-where-measure-definition (:id segment))}
                 :model/Measure          other   {:definition (sum-of-price 1)}
                 :model/Card             policy  {:dataset_query (measure-then-filter-query (:id measure))}
                 :model/Sandbox          _       {:table_id (mt/id :venues)
                                                  :group_id (:id group)
                                                  :card_id  (:id policy)}]
    (f {:segment segment, :measure measure, :other other})))

(deftest only-admins-can-change-a-measure-a-sandbox-is-built-out-of-test
  (mt/with-premium-features #{:sandboxes}
    (letfn [(update-check [model instance changes]
              (api/update-check (t2/select-one model :id (:id instance)) changes))
            (guarded-changes [{:keys [segment measure]}]
              [["definition of the nested segment" :model/Segment segment {:definition (price-above 3)}]
               ["definition"                       :model/Measure measure {:definition (sum-of-price 2)}]
               ["archive"                          :model/Measure measure {:archived true}]
               ["table"                            :model/Measure measure {:table_id (mt/id :checkins)}]])]
      (testing "a non-admin is refused"
        (with-measure-policy
          (fn [policy]
            (mt/with-test-user :rasta
              (doseq [[change-name model instance changes] (guarded-changes policy)]
                (testing change-name
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg
                                        (update-check model instance changes)))))))))
      (testing "an admin may do all of it"
        (with-measure-policy
          (fn [policy]
            (mt/with-test-user :crowberto
              (doseq [[change-name model instance changes] (guarded-changes policy)]
                (testing change-name
                  (is (true? (update-check model instance changes)))))))))
      (testing "an unrelated measure is untouched, for a non-admin who writes the Table's Measures"
        (with-measure-policy
          (fn [{:keys [other measure]}]
            (with-table-writer!
              (fn []
                (is (true? (update-check :model/Measure other {:definition (sum-of-price 2)})))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg
                                      (update-check :model/Measure measure {:definition (sum-of-price 2)})))))))))))

(deftest non-admin-cannot-rewrite-a-policy-snippet-through-the-api-test
  (testing "SEC-1094: a non-admin with native access to an unrelated Database only cannot rewrite a policy snippet"
    (mt/with-temp [:model/NativeQuerySnippet snippet {:content "ID = 1"}]
      (met/with-gtaps! {:gtaps {:venues {:query (snippet-query snippet)}}}
        (mt/with-temp [:model/Database                  other-db {}
                       :model/PermissionsGroup          editors  {}
                       :model/User                      editor   {}
                       :model/PermissionsGroupMembership _       {:user_id (:id editor), :group_id (:id editors)}]
          (perms/set-database-permission! editors (:id other-db) :perms/view-data :unrestricted)
          (perms/set-database-permission! editors (:id other-db) :perms/create-queries :query-builder-and-native)
          (letfn [(sandboxed-row-count []
                    (count (mt/rows (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues)))))]
            (is (= 1 (sandboxed-row-count)))
            (is (= forbidden-message
                   (mt/user-http-request editor :put 403 (str "native-query-snippet/" (:id snippet))
                                         {:content "1 = 1"})))
            (is (= "ID = 1" (t2/select-one-fn :content :model/NativeQuerySnippet :id (:id snippet))))
            (is (= 1 (sandboxed-row-count)))))))))

(defn- api-venues-col
  "The VENUES Field named `col-name`, as a client would send it in a Card's `:result_metadata`."
  [col-name]
  (let [{:keys [id base_type]} (t2/select-one [:model/Field :id :base_type] :table_id (mt/id :venues) :name col-name)]
    {:id             id
     :name           col-name
     :display_name   col-name
     :base_type      base_type
     :effective_type base_type
     :field_ref      [:field id nil]
     :table_id       (mt/id :venues)
     :source         :fields}))

(defn- sandboxed-venues-field-names []
  (mapv :name (:fields (mt/user-http-request :rasta :get 200 (str "table/" (mt/id :venues) "/query_metadata")))))

(deftest non-admin-cannot-widen-a-policy-card-column-allow-list-through-the-api-test
  (testing "a non-admin who curates the policy Card cannot widen the sandbox's column allow-list via :result_metadata"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {:query (sbx.tu/restricted-column-query (mt/id))}}}
        (perms/grant-collection-readwrite-permissions! (:id &group) collection/root-collection)
        (let [card-id  (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues) :group_id (:id &group))
              original (t2/select-one-fn :result_metadata :model/Card :id card-id)
              latitude (api-venues-col "LATITUDE")]
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names)))
          (is (= forbidden-message
                 (mt/user-http-request :rasta :put 403 (str "card/" card-id)
                                       {:result_metadata (conj (vec original) latitude)})))
          (is (= original (t2/select-one-fn :result_metadata :model/Card :id card-id)))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names))))))))

(deftest non-admin-may-still-make-cosmetic-edits-to-a-policy-card-test
  (testing "a non-admin may rename a policy Card while sending back the result metadata it was served"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {:query (sbx.tu/restricted-column-query (mt/id))}}}
        (perms/grant-collection-readwrite-permissions! (:id &group) collection/root-collection)
        (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues) :group_id (:id &group))
              served  (mt/user-http-request :rasta :get 200 (str "card/" card-id))]
          (is (= "Renamed"
                 (:name (mt/user-http-request :rasta :put 200 (str "card/" card-id)
                                              {:name            "Renamed"
                                               :result_metadata (:result_metadata served)}))))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names))))))))

(deftest non-admin-may-save-a-policy-card-as-the-frontend-sends-it-test
  (testing "a non-admin may rename a policy Card by sending back the whole Card, as the frontend does"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {:query (sbx.tu/restricted-column-query (mt/id))}}}
        (perms/grant-collection-readwrite-permissions! (:id &group) collection/root-collection)
        (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues) :group_id (:id &group))
              served  (select-keys (mt/user-http-request :crowberto :get 200 (str "card/" card-id))
                                   [:name :description :display :type :dataset_query :visualization_settings
                                    :parameters :parameter_mappings :collection_id :collection_position
                                    :result_metadata :cache_ttl :archived])]
          (is (= "Renamed"
                 (:name (mt/user-http-request :rasta :put 200 (str "card/" card-id) (assoc served :name "Renamed")))))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names)))
          (testing "the whole Card with a changed query is still refused"
            (is (= forbidden-message
                   (mt/user-http-request :rasta :put 403 (str "card/" card-id)
                                         (assoc served :dataset_query (lib/limit (venues-query) 1))))))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names))))))))

(deftest non-admin-cannot-change-the-type-or-container-of-a-policy-card-through-the-api-test
  (testing "a non-admin who curates the policy Card cannot turn it into a model or metric, or move it into a Dashboard"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {:query (sbx.tu/restricted-column-query (mt/id))}}}
        (perms/grant-collection-readwrite-permissions! (:id &group) collection/root-collection)
        (mt/with-temp [:model/Dashboard dashboard {}]
          (let [card-id   (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues) :group_id (:id &group))
                card      #(t2/select-one [:model/Card :type :dashboard_id] :id card-id)]
            (doseq [changes [{:type "model"} {:type "metric"} {:dashboard_id (:id dashboard)}]]
              (testing changes
                (is (= forbidden-message
                       (mt/user-http-request :rasta :put 403 (str "card/" card-id) changes)))
                (is (=? {:type :question, :dashboard_id nil} (card)))))
            (testing "the non-admin may still make cosmetic edits"
              (is (=? {:name "Renamed", :description "new", :display "bar", :collection_position 2}
                      (mt/user-http-request :rasta :put 200 (str "card/" card-id)
                                            {:name                   "Renamed"
                                             :description            "new"
                                             :display                "bar"
                                             :visualization_settings {:table.pivot false}
                                             :collection_position    2}))))
            (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names)))
            (testing "an admin may move it into the Dashboard"
              (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:dashboard_id (:id dashboard)})
              (is (=? {:dashboard_id (:id dashboard)} (card))))
            (testing "and the non-admin may move it back out, to a Collection"
              (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:dashboard_id nil, :collection_id nil})
              (is (=? {:dashboard_id nil} (card))))
            (testing "an admin may change the type"
              (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:type "model"})
              (is (=? {:type :model} (card))))))))))

(def ^:private card-columns-only-an-admin-may-change
  "The Card columns only an admin may change on a Card in the sandbox dependency set; the guard refuses every column
  outside its allow-list, so this list only records the decision for each column."
  #{;; what the sandbox reads
    :dataset_query :result_metadata :legacy_query :dataset_query_metrics_v2_migration_backup :card_schema :query_type
    ;; what the Card is, and what it is built on
    :type :database_id :table_id :source_card_id
    ;; its lifecycle: archiving it, or deleting the Dashboard or Document it is saved in, removes it
    :archived :archived_directly :dashboard_id :document_id
    ;; identity and worktree, which a sandbox shares with every worktree's Cards only from the default one
    :id :entity_id :creator_id :created_at :worktree_id})

(def ^:private snippet-columns-only-an-admin-may-change
  #{:content :template_tags :name :archived :archived_directly :id :entity_id :creator_id :created_at :worktree_id})

(def ^:private segment-columns-only-an-admin-may-change
  #{:definition :table_id :archived :id :entity_id :creator_id :created_at :worktree_id})

(def ^:private measure-columns-only-an-admin-may-change
  #{:definition :table_id :archived :id :entity_id :creator_id :created_at :worktree_id})

;; The guard refuses any column not in an allow-list, so a forgotten new column is refused, which is safe but makes
;; non-admin edits that set it fail with a 403. This test makes each new column get a deliberate decision instead.
(deftest every-policy-dependency-column-is-classified-test
  (testing "every column of a policy dependency is one a non-admin may change or one only an admin may change"
    (mt/with-temp [:model/Card              card    {}
                   :model/NativeQuerySnippet snippet {}
                   :model/Segment           segment {}
                   :model/Measure           measure {}]
      (doseq [[model id allowed refused]
              [[:model/Card (:id card)
                @#'sandboxes/card-columns-a-non-admin-may-change card-columns-only-an-admin-may-change]
               [:model/NativeQuerySnippet (:id snippet)
                @#'sandboxes/snippet-columns-a-non-admin-may-change snippet-columns-only-an-admin-may-change]
               [:model/Segment (:id segment)
                @#'sandboxes/segment-columns-a-non-admin-may-change segment-columns-only-an-admin-may-change]
               [:model/Measure (:id measure)
                @#'sandboxes/measure-columns-a-non-admin-may-change measure-columns-only-an-admin-may-change]]]
        (testing model
          (let [columns (set (keys (t2/select-one (t2/table-name model) :id id)))]
            (testing "a new column must be added to the columns a non-admin may change in `metabase-enterprise.sandbox.models.sandbox`, or to those only an admin may change in this namespace"
              (is (= #{} (set/difference columns allowed refused))))
            (testing "no column is in both lists"
              (is (= #{} (set/intersection allowed refused))))
            (testing "the admin-only list names only columns that exist"
              (is (= #{} (set/difference refused columns))))))))))

(deftest non-admins-may-still-make-cosmetic-changes-to-a-segment-measure-or-snippet-test
  (mt/with-premium-features #{:sandboxes}
    (with-segment-policy
      (fn [{:keys [outer]}]
        (with-table-writer!
          (fn []
            (is (true? (api/update-check (t2/select-one :model/Segment :id (:id outer))
                                         {:name (mt/random-name), :description "new", :caveats "c"
                                          :points_of_interest "p", :show_in_getting_started true})))))))
    (with-measure-policy
      (fn [{:keys [measure]}]
        (with-table-writer!
          (fn []
            (is (true? (api/update-check (t2/select-one :model/Measure :id (:id measure))
                                         {:name (mt/random-name), :description "new"})))))))
    (do-with-snippet-policy!
     (fn [{:keys [outer]}]
       (mt/with-test-user :rasta
         (let [snippet (t2/select-one :model/NativeQuerySnippet :id (:id outer))]
           (is (true? (api/update-check snippet {:description "new"})))
           (testing "and may send the name back unchanged"
             (is (true? (api/update-check snippet {:name (:name snippet), :description "new"}))))))))))

(deftest running-a-policy-card-with-drifted-metadata-as-a-non-admin-test
  (testing "a non-admin running a policy Card whose stored metadata has drifted gets results, but the QP's metadata
           write-back is refused so the Card's column allow-list is unchanged"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {:query (sbx.tu/restricted-column-query (mt/id))}}}
        (perms/grant-collection-read-permissions! (:id &group) collection/root-collection)
        (let [card-id      (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues) :group_id (:id &group))
              stored-names #(mapv :name (t2/select-one-fn :result_metadata :model/Card :id card-id))
              run-card     (fn [user]
                             (mt/rows (mt/user-http-request user :post 202 (format "card/%d/query" card-id))))]
          (mt/with-test-user :crowberto
            (t2/update! :model/Card :id card-id {:result_metadata (venues-cols "ID" "NAME")}))
          (testing "the non-admin's query succeeds"
            (is (seq (run-card :rasta))))
          (testing "the drifted metadata is not overwritten by the non-admin's run"
            (is (= ["ID" "NAME"] (stored-names))))
          (testing "an admin's run does write it back"
            (is (seq (run-card :crowberto)))
            (is (= ["ID" "NAME" "CATEGORY_ID"] (stored-names)))))))))

(defn- with-mixed-policies!
  "Two sandboxes on VENUES, one per group, whose dependency chains mix every entity kind and are spread over six
  Collections:

    policy-a (policy-coll) -> {{snippet: outer}} (policy-snippet-coll) -> {{snippet: inner}} (dep-snippet-coll)
      -> {{#nested-card}} (chain-coll) -> [:segment seg-1]
    policy-b (policy-coll) -> source Card (chain-coll) -> [:measure measure] -> sum-where [:segment seg-2]

  `free-coll` and `free-snippet-coll` hold a Card and a snippet no policy reads. All Users may curate all six
  Collections and nothing else. Calls `f` with the Collections keyed `:policy`, `:chain`, `:free`, `:policy-snippet`,
  `:dep-snippet`, and `:free-snippet`."
  [f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-non-admin-groups-no-root-collection-for-namespace-perms "snippets"
      (let [inner-name (mt/random-name)
            outer-name (mt/random-name)
            mp         (mt/metadata-provider)]
        (mt/with-temp [:model/PermissionsGroup   group-a             {}
                       :model/PermissionsGroup   group-b             {}
                       :model/Collection         policy-coll         {}
                       :model/Collection         chain-coll          {}
                       :model/Collection         free-coll           {}
                       :model/Collection         policy-snippet-coll {:namespace "snippets"}
                       :model/Collection         dep-snippet-coll    {:namespace "snippets"}
                       :model/Collection         free-snippet-coll   {:namespace "snippets"}
                       :model/Segment            seg-1       {:table_id (mt/id :venues), :definition (price-above 2)}
                       :model/Segment            seg-2       {:table_id (mt/id :venues), :definition (price-above 3)}
                       :model/Measure            measure     {:definition (sum-where-measure-definition (:id seg-2))}
                       :model/Card               nested-card {:collection_id (:id chain-coll)
                                                              :dataset_query (lib/filter (venues-query)
                                                                                         (lib.metadata/segment mp (:id seg-1)))}
                       :model/Card               source      {:collection_id (:id chain-coll)
                                                              :dataset_query (measure-then-filter-query (:id measure))}
                       :model/Card               _free-card  {:collection_id (:id free-coll)
                                                              :dataset_query (mt/mbql-query venues)}]
          (mt/with-model-cleanup [:model/NativeQuerySnippet]
            (let [[_inner _free-snip] (native-query-snippet/create-snippets!
                                       [{:collection_id (:id dep-snippet-coll)
                                         :name          inner-name
                                         :content       (format "ID IN (SELECT ID FROM {{#%d-nested}})" (:id nested-card))
                                         :creator_id    (mt/user->id :crowberto)}
                                        {:collection_id (:id free-snippet-coll)
                                         :name          (mt/random-name)
                                         :content       "1 = 1"
                                         :creator_id    (mt/user->id :crowberto)}])
                  [outer]             (native-query-snippet/create-snippets!
                                       [{:collection_id (:id policy-snippet-coll)
                                         :name          outer-name
                                         :content       (format "{{snippet: %s}}" inner-name)
                                         :creator_id    (mt/user->id :crowberto)}])]
              (mt/with-temp [:model/Card               policy-a    {:collection_id (:id policy-coll)
                                                                    :dataset_query (snippet-query outer)}
                             :model/Card               policy-b    {:collection_id (:id policy-coll)
                                                                    :dataset_query (lib/query mp (lib.metadata/card mp (:id source)))}
                             :model/Sandbox            _           {:table_id (mt/id :venues)
                                                                    :group_id (:id group-a)
                                                                    :card_id  (:id policy-a)}
                             :model/Sandbox            _           {:table_id (mt/id :venues)
                                                                    :group_id (:id group-b)
                                                                    :card_id  (:id policy-b)}]
                (let [colls {:policy         policy-coll
                             :chain          chain-coll
                             :free           free-coll
                             :policy-snippet policy-snippet-coll
                             :dep-snippet    dep-snippet-coll
                             :free-snippet   free-snippet-coll}]
                  (doseq [coll (vals colls)]
                    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll))
                  (f colls))))))))))

(defn- archive-collection! [coll]
  (collections/update-collection! (:id coll) {:archived true}))

(defn- archived? [coll]
  (t2/select-one-fn :archived :model/Collection :id (:id coll)))

(deftest archiving-or-deleting-a-collection-respects-the-sandbox-dependency-set-test
  (testing "archiving or deleting a Collection cascades to its Cards and snippets, and the guard fires per row"
    (mt/with-premium-features #{:sandboxes}
      (testing "for a non-admin"
        (with-mixed-policies!
          (fn [{:keys [policy chain free policy-snippet dep-snippet free-snippet]}]
            (mt/with-test-user :rasta
              (doseq [coll [policy chain policy-snippet dep-snippet]]
                (testing (str "a Collection with a policy dependency in it: " (:name coll))
                  (testing "archiving is refused and rolled back"
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo forbidden-msg (archive-collection! coll)))
                    (is (false? (archived? coll)))
                    (is (not-any? :archived (t2/select :model/Card :collection_id (:id coll))))
                    (is (not-any? :archived (t2/select :model/NativeQuerySnippet :collection_id (:id coll)))))
                  (testing "deleting is for admins only"
                    (mt/user-http-request :rasta :delete 403 (str "collection/" (:id coll)))
                    (is (t2/exists? :model/Collection :id (:id coll))))))
              (doseq [coll [free free-snippet]]
                (testing (str "a Collection with no policy dependency in it: " (:name coll))
                  (testing "may be archived"
                    (archive-collection! coll)
                    (is (true? (archived? coll))))
                  (testing "and deleted"
                    (collection/delete-collections! [(:id coll)])
                    (is (not (t2/exists? :model/Collection :id (:id coll)))))))))))
      (testing "an admin may archive and then delete all of them"
        (with-mixed-policies!
          (fn [colls]
            (mt/with-test-user :crowberto
              (doseq [coll (vals colls)]
                (testing (:name coll)
                  (archive-collection! coll)
                  (is (true? (archived? coll)))))
              (doseq [coll (vals colls)]
                (testing (:name coll)
                  (collection/delete-collections! [(:id coll)])
                  (is (not (t2/exists? :model/Collection :id (:id coll)))))))))))))

(defn- delete-sandboxes-count!
  "The number of statements that deleting `n` Sandboxes, each of a new group, runs."
  [n]
  (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
    (let [group-ids   (t2/insert-returning-pks! :model/PermissionsGroup
                                                (for [_ (range n)] {:name (mt/random-name)}))
          sandbox-ids (t2/insert-returning-pks! :model/Sandbox
                                                (for [group-id group-ids]
                                                  {:group_id group-id :table_id (mt/id :venues)}))]
      (t2/with-call-count [call-count]
        (sandboxes/delete-sandboxes! sandbox-ids)
        (is (not (t2/exists? :model/Sandbox :id [:in sandbox-ids])))
        (call-count)))))

(deftest delete-sandboxes-runs-fixed-statement-count-test
  (delete-sandboxes-count! 1)
  (is (= (delete-sandboxes-count! 2) (delete-sandboxes-count! 6))))

(deftest delete-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])
            counted   (fn [group-id n]
                        (let [ids (t2/insert-returning-pks! :model/Sandbox
                                                            (mapv #(hash-map :group_id group-id :table_id %)
                                                                  (take n table-ids)))]
                          (events.tu/statement-count! #(sandboxes/delete-sandboxes! ids))))]
        (counted group-1 1)
        (is (= (counted group-2 2) (counted group-3 6)))))))

(deftest update-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/PermissionsGroup {group-3 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])
            changes   {:card_id nil :attribute_remappings {"cat" "CATEGORY_ID"}}
            counted   (fn [group-id n]
                        (let [ids (t2/insert-returning-pks! :model/Sandbox
                                                            (mapv #(hash-map :group_id group-id :table_id %)
                                                                  (take n table-ids)))]
                          (sandboxes/update-sandboxes! (mapv (fn [row-id] (assoc (select-keys changes [:attribute_remappings]) :id row-id)) (take-nth 2 ids)))
                          (events.tu/statement-count! #(sandboxes/update-sandboxes! (mapv (fn [id] (assoc changes :id id)) ids)))))]
        (counted group-1 1)
        (is (= (counted group-2 2) (counted group-3 6)))))))

(deftest update-sandboxes-refuses-in-input-order-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}
                 :model/Sandbox          {venues :id} {:group_id group-1 :table_id (mt/id :venues)}
                 :model/Sandbox          {users :id}  {:group_id group-2 :table_id (mt/id :users)}]
    (testing "a change of the group of a Sandbox is refused and writes nothing"
      (let [before (t2/select-one-fn :attribute_remappings :model/Sandbox :id venues)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot change the group of a sandbox"
                              (sandboxes/update-sandboxes! (mapv #(hash-map :id %
                                                                            :group_id group-1
                                                                            :attribute_remappings {"cat" "CATEGORY_ID"})
                                                                 [venues users]))))
        (is (= before (t2/select-one-fn :attribute_remappings :model/Sandbox :id venues)))))
    (testing "a row whose Sandbox does not exist is skipped and the others are written"
      (is (nil? (sandboxes/update-sandboxes! (mapv #(hash-map :id % :attribute_remappings {"cat" "CATEGORY_ID"})
                                                   [users venues Integer/MAX_VALUE]))))
      (is (= {"cat" "CATEGORY_ID"} (t2/select-one-fn :attribute_remappings :model/Sandbox :id users))))))

(deftest update-and-delete-sandboxes-publish-one-event-test
  (mt/with-temp [:model/PermissionsGroup {group-1 :id} {}
                 :model/PermissionsGroup {group-2 :id} {}]
    (mt/with-model-cleanup [:model/Sandbox]
      (let [table-ids (mapv mt/id [:venues :checkins :users :categories :orders :people])]
        (doseq [[group-id n] [[group-1 2] [group-2 6]]]
          (let [ids (t2/insert-returning-pks! :model/Sandbox (mapv #(hash-map :group_id group-id :table_id %) (take n table-ids)))]
            (testing (str "update of " n " sandboxes publishes one update event")
              (is (= [:event/sandbox-update]
                     (events.tu/published-topics!
                      #(sandboxes/update-sandboxes! (mapv (fn [id] {:id id :attribute_remappings {"cat" "CATEGORY_ID"}}) ids))))))
            (testing (str "delete of " n " sandboxes publishes one delete event")
              (is (= [:event/sandbox-delete]
                     (events.tu/published-topics! #(sandboxes/delete-sandboxes! ids)))))))))))

(defn- create-sandboxes-row-by-row!
  "Insert each of `rows` after taking native query access away from its group on the Database of its Table where the
  group has it on that Table, one row after another."
  [rows]
  (doseq [{:keys [group_id table_id] :as row} rows]
    (let [db-id (t2/select-one-fn :db_id :model/Table :id table_id)]
      (when (= :query-builder-and-native
               (get (perms/table-permissions-for-groups #{group_id} :perms/create-queries {table_id db-id}) table_id))
        (perms/set-database-permission! group_id db-id :perms/create-queries :query-builder)))
    (t2/insert! :model/Sandbox row)))

(defn- stored-permissions-by-role
  "The DataPermissions rows on the Databases with `db-ids` of each group of `role->group-id`, without ids, by role."
  [role->group-id db-ids]
  (let [group-id->role (zipmap (vals role->group-id) (keys role->group-id))]
    (update-vals (group-by (comp group-id->role :group_id)
                           (t2/select :model/DataPermissions
                                      :group_id [:in (vals role->group-id)]
                                      :db_id    [:in db-ids]))
                 (fn [rows]
                   (frequencies (map (juxt :perm_type :perm_value :db_id :table_id :schema_name) rows))))))

(deftest create-sandboxes-matches-row-by-row-on-mixed-batch-test
  (mt/with-temp [:model/Database {db-1 :id} {}
                 :model/Database {db-2 :id} {}
                 :model/Table    {a-1 :id}  {:db_id db-1 :schema "PUBLIC" :name "A1"}
                 :model/Table    {a-2 :id}  {:db_id db-1 :schema "PUBLIC" :name "A2"}
                 :model/Table    {b-1 :id}  {:db_id db-2 :schema "PUBLIC" :name "B1"}
                 :model/Table    {b-2 :id}  {:db_id db-2 :schema "PUBLIC" :name "B2"}]
    (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
      (let [roles        [:native-on-one-db :no-native :native-on-two-dbs :granular :native-sandboxed-on-two-dbs]
            groups!      (fn [tag]
                           (zipmap roles (t2/insert-returning-pks! :model/PermissionsGroup
                                                                   (for [role roles] {:name (str "mixed " tag " " (name role))}))))
            set-up!      (fn [{:keys [native-on-one-db no-native native-on-two-dbs granular native-sandboxed-on-two-dbs]}]
                           (perms/set-database-permission! native-on-one-db db-1 :perms/create-queries :query-builder-and-native)
                           (perms/set-database-permission! no-native db-1 :perms/create-queries :query-builder)
                           (doseq [group-id [native-on-two-dbs native-sandboxed-on-two-dbs granular]]
                             (perms/set-database-permission! group-id db-1 :perms/create-queries :query-builder-and-native))
                           (doseq [group-id [native-on-two-dbs native-sandboxed-on-two-dbs]]
                             (perms/set-database-permission! group-id db-2 :perms/create-queries :query-builder-and-native))
                           (perms/set-table-permissions! granular :perms/create-queries {b-1 :query-builder b-2 :no}))
            rows         (fn [{:keys [native-on-one-db no-native native-on-two-dbs granular native-sandboxed-on-two-dbs]}]
                           [{:group_id native-on-one-db :table_id a-1}
                            {:group_id no-native :table_id a-1}
                            {:group_id native-sandboxed-on-two-dbs :table_id a-2}
                            {:group_id native-on-one-db :table_id a-2}
                            {:group_id granular :table_id b-2}
                            {:group_id native-on-two-dbs :table_id b-1}
                            {:group_id granular :table_id a-1}
                            {:group_id native-sandboxed-on-two-dbs :table_id b-2}])
            batch        (groups! "batch")
            row-by-row (groups! "one at a time")]
        (set-up! batch)
        (set-up! row-by-row)
        (sandboxes/create-sandboxes! (rows batch))
        (create-sandboxes-row-by-row! (rows row-by-row))
        (testing "every group holds the same permission rows as when its sandboxes are created one at a time"
          (is (= (stored-permissions-by-role row-by-row [db-1 db-2])
                 (stored-permissions-by-role batch [db-1 db-2]))))
        (testing "native access is taken away only on the Databases of the new sandboxes where the group had it"
          (let [value (fn [role table-id db-id]
                        (get (perms/table-permissions-for-groups #{(batch role)} :perms/create-queries {table-id db-id})
                             table-id))]
            (is (= {:native-on-one-db            [:query-builder :query-builder]
                    :no-native                   [:query-builder]
                    :native-on-two-dbs           [:query-builder-and-native :query-builder]
                    :granular                    [:query-builder :query-builder :no]
                    :native-sandboxed-on-two-dbs [:query-builder :query-builder]}
                   {:native-on-one-db            [(value :native-on-one-db a-1 db-1) (value :native-on-one-db a-2 db-1)]
                    :no-native                   [(value :no-native a-1 db-1)]
                    :native-on-two-dbs           [(value :native-on-two-dbs a-1 db-1) (value :native-on-two-dbs b-1 db-2)]
                    :granular                    [(value :granular a-1 db-1) (value :granular b-1 db-2) (value :granular b-2 db-2)]
                    :native-sandboxed-on-two-dbs [(value :native-sandboxed-on-two-dbs a-1 db-1)
                                                  (value :native-sandboxed-on-two-dbs b-1 db-2)]}))))))))

(deftest create-sandboxes-statement-count-does-not-grow-with-rows-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup]
        (let [table-ids (vec (t2/insert-returning-pks! :model/Table (for [i (range 16)]
                                                                      (merge (mt/with-temp-defaults :model/Table)
                                                                             {:db_id db-id :schema "PUBLIC" :name (str "T" i)}))))
              groups!   (fn [tag n]
                          (vec (t2/insert-returning-pks! :model/PermissionsGroup
                                                         (for [i (range n)] {:name (format "sandbox count %s %d %d" tag n i)}))))
              native!   (fn [group-ids]
                          (doseq [group-id group-ids]
                            (perms/set-database-permission! group-id db-id :perms/create-queries :query-builder-and-native)))
              counted   (fn [thunk] (t2/with-call-count [call-count] (thunk) (call-count)))]
          (testing "one group with native access, n Tables"
            (let [run (fn [n]
                        (let [[group-id] (groups! "one group" n)]
                          (native! [group-id])
                          (counted #(sandboxes/create-sandboxes! (mapv (fn [table-id] {:group_id group-id :table_id table-id})
                                                                       (take n table-ids))))))]
              (run 2)
              (is (= (run 4) (run 16)))))
          (testing "n groups with native access, one Table each"
            (let [run (fn [n]
                        (let [group-ids (groups! "distinct groups" n)]
                          (native! group-ids)
                          (counted #(sandboxes/create-sandboxes! (mapv (fn [group-id table-id] {:group_id group-id :table_id table-id})
                                                                       group-ids table-ids)))))]
              (run 2)
              (is (= (run 4) (run 16)))))
          (testing "n new sandboxes of a permissions graph, one group"
            (let [run (fn [n]
                        (let [[group-id] (groups! "graph" n)]
                          (native! [group-id])
                          (counted #(sandboxes/upsert-sandboxes-for-graph! (mapv (fn [table-id] {:group_id group-id :table_id table-id})
                                                                                 (take n table-ids))))))]
              (run 2)
              (is (= (run 4) (run 16))))))))))

(deftest create-sandboxes-with-cards-statement-count-test
  (testing "sandboxes with Cards on fresh Tables are checked against the Database of each Table in as many statements for 2 rows as for 6"
    (mt/with-premium-features #{:sandboxes}
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
        (mt/with-temp [:model/Database {db-id :id}   {}
                       :model/Card     {card-id :id} {:dataset_query   query
                                                      :result_metadata (qp.preprocess/query->expected-cols query)}]
          (mt/with-model-cleanup [:model/Sandbox :model/PermissionsGroup :model/Table]
            (let [checked (atom #{})
                  run     (fn [n]
                            (let [table-ids (vec (t2/insert-returning-pks! :model/Table
                                                                           (for [i (range n)]
                                                                             (merge (mt/with-temp-defaults :model/Table)
                                                                                    {:db_id db-id :schema "PUBLIC" :name (format "S%d_%d" n i)}))))
                                  group-ids (vec (t2/insert-returning-pks! :model/PermissionsGroup
                                                                           (for [i (range n)] {:name (format "sandbox card count %d %d" n i)})))]
                              (mt/with-dynamic-fn-redefs [sandboxes/table-field-names->cols (fn [database-id _table-id]
                                                                                              (swap! checked conj database-id)
                                                                                              {})]
                                (t2/with-call-count [call-count]
                                  (sandboxes/create-sandboxes! (mapv (fn [group-id table-id]
                                                                       {:group_id group-id :table_id table-id :card_id card-id})
                                                                     group-ids table-ids))
                                  (call-count)))))]
              (run 1)
              (is (= (run 2) (run 6)))
              (is (= #{db-id} @checked)))))))))

(deftest create-sandboxes!-refuses-worktree-card-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/PermissionsGroup   {group-id :id}    {}
                   :model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (mt/with-temp [:model/Card {card-id :id} {}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox can only use a Card of the default worktree"
                                (sandboxes/create-sandboxes! [{:group_id group-id
                                                               :table_id (mt/id :venues)
                                                               :card_id  card-id}]))))))))
