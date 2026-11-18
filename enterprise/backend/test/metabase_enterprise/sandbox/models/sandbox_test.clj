(ns metabase-enterprise.sandbox.models.sandbox-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.models.sandbox-test]}}}}}}
  (:require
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
   [metabase.query-processor :as qp]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.request.core :as request]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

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

(defn- save-sandbox-write! [write]
  (mt/with-model-cleanup [:model/Sandbox]
    (-> (lib/normalize ::sandbox.schema/sandbox.write write)
        sandboxes/prepare-sandbox-write
        sandboxes/save-prepared-sandbox-write!)
    :ok))

(defn- create-sandbox-with-query! [query]
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
    (save-sandbox-write! {:table_id      (mt/id :venues)
                          :group_id      group-id
                          :dataset_query query})))

(defn- update-sandbox-with-query! [query]
  (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                 :model/Sandbox          gtap           {:table_id (mt/id :venues), :group_id group-id}]
    (save-sandbox-write! {:id (:id gtap), :dataset_query query})))

(deftest disallow-queries-that-add-columns-test
  (testing "Don't allow saving a Sandboxing query that contains columns not in the Table it replaces (#13715)"
    (doseq [[msg f] {"Create a new GTAP"      create-sandbox-with-query!
                     "Update an existing GTAP" update-sandbox-with-query!}]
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
      (doseq [[msg f] {"Create a new GTAP"      create-sandbox-with-query!
                       "Update an existing GTAP" update-sandbox-with-query!}]
        (testing (str "\n" msg "\n")
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Sandbox Questions can't return columns that have different types than the Table they are sandboxing"
               (f (mt/native-query {:query "SELECT 'not a number' AS ID FROM VENUES"}))))
          (testing "type changes to a descendant type = ok"
            (is (= :ok (f (mt/native-query {:query "SELECT CAST(ID AS BIGINT) AS ID FROM VENUES"}))))))))))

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


;;; ------------------------------------- content a sandbox query was copied from -------------------------------------

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- copy-source-question! [group card-id]
  (let [sandbox-id (t2/select-one-pk :model/Sandbox :table_id (mt/id :venues) :group_id (:id group))]
    (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:source_question_id card-id})))

(defn- sandboxed-rows
  ([] (sandboxed-rows (mt/user->id :rasta)))
  ([user-id]
   (request/with-current-user user-id
     (frequencies (mt/rows (qp/process-query (venues-query)))))))

(defn- non-admin-writes-test!
  "`ops` returns `[op-name thunk]` pairs, each thunk returning the number of rows it writes."
  [with-source-question ops]
  (mt/with-premium-features #{:sandboxes}
    (met/with-gtaps! {:gtaps {:venues {}}}
      (with-source-question
        (fn [{:keys [source-question] :as entities}]
          (copy-source-question! &group (:id source-question))
          (let [rows (sandboxed-rows)]
            (is (seq rows))
            (request/with-current-user (mt/user->id :lucky)
              (doseq [[op-name f] (ops entities)]
                (testing op-name
                  (is (= 1 (f)))
                  (is (= rows (sandboxed-rows))))))))))))

(defn- snippet-query
  "A native query on VENUES filtered by `{{snippet: <snippet-name>}}`; Lib resolves the tag's `:snippet-id` by name."
  [{snippet-name :name}]
  (lib/native-query (mt/metadata-provider) (format "SELECT * FROM VENUES WHERE {{snippet: %s}}" snippet-name)))

(defn- venues-cols
  "The result metadata of a query on VENUES returning only the columns named by `col-names`."
  [& col-names]
  (filterv (comp (set col-names) :name) (qp.preprocess/query->expected-cols (mt/mbql-query venues))))

(defn- id-above [n]
  (let [mp (mt/metadata-provider)]
    (lib/filter (venues-query) (lib/> (lib.metadata/field mp (mt/id :venues :id)) n))))

(defn- with-curator!
  "Calls `f` with a Collection `:coll` and another `:other` that Lucky, not an admin, curates, with query builder access
  to the test Database."
  [f]
  (mt/with-temp [:model/Collection               coll     {}
                 :model/Collection               other    {}
                 :model/PermissionsGroup         curators {}
                 :model/PermissionsGroupMembership _      {:user_id (mt/user->id :lucky), :group_id (:id curators)}]
    (perms/set-database-permission! curators (mt/id) :perms/view-data :unrestricted)
    (perms/set-database-permission! curators (mt/id) :perms/create-queries :query-builder)
    (doseq [c [coll other]]
      (perms/grant-collection-readwrite-permissions! curators c))
    (f {:coll coll, :other other})))

(deftest non-admin-may-change-a-former-source-question-test
  (testing "a non-admin with collection access may edit, move, archive and delete a source question"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {}}}
        (with-curator!
          (fn [{:keys [coll other]}]
            (mt/with-temp [:model/Card card {:collection_id (:id coll)
                                             :dataset_query (id-above 95)}]
              (copy-source-question! &group (:id card))
              (let [rows (sandboxed-rows)
                    url  (str "card/" (:id card))]
                (is (= 5 (count rows)))
                (doseq [[op-name f] [["edit"    #(mt/user-http-request :lucky :put 200 url {:dataset_query (id-above 50)})]
                                     ["move"    #(mt/user-http-request :lucky :put 200 url {:collection_id (:id other)})]
                                     ["archive" #(mt/user-http-request :lucky :put 200 url {:archived true})]
                                     ["delete"  #(mt/user-http-request :lucky :delete 204 url)]]]
                  (testing op-name
                    (f)
                    (is (= rows (sandboxed-rows)))))
                (is (not (t2/exists? :model/Card :id (:id card))))))))))))

(deftest non-admin-may-change-a-former-source-question-through-every-write-path-test
  (testing "a non-admin may revert, archive and restore a source question through each write path, and the sandbox is
           unchanged"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {}}}
        (with-curator!
          (fn [{:keys [coll]}]
            (mt/with-temp [:model/Card card {:collection_id (:id coll)
                                             :dataset_query (id-above 95)}]
              (copy-source-question! &group (:id card))
              (let [card-id (:id card)
                    rows    (sandboxed-rows)]
                (is (= 5 (count rows)))
                (testing "POST /api/revision/revert"
                  (revisions.tu/push-revision! {:object       (t2/select-one :model/Card :id card-id)
                                                :entity       :model/Card
                                                :id           card-id
                                                :user-id      (mt/user->id :crowberto)
                                                :is-creation? true})
                  (let [first-revision-id (t2/select-one-fn :id :model/Revision :model "Card" :model_id card-id)
                        original          (t2/select-one-fn :dataset_query :model/Card :id card-id)]
                    (t2/update! :model/Card :id card-id {:dataset_query (id-above 50)})
                    (revisions.tu/push-revision! {:object       (t2/select-one :model/Card :id card-id)
                                                  :entity       :model/Card
                                                  :id           card-id
                                                  :user-id      (mt/user->id :crowberto)
                                                  :is-creation? false})
                    (mt/user-http-request :lucky :post 200 "revision/revert" {:entity      :card
                                                                              :id          card-id
                                                                              :revision_id first-revision-id})
                    (is (= original (t2/select-one-fn :dataset_query :model/Card :id card-id)))
                    (is (= rows (sandboxed-rows)))))
                (testing "PUT /api/agent/v1/question/:id"
                  (mt/with-temporary-setting-values [deprecated-agent-api-enabled? true]
                    (mt/user-http-request :lucky :put 200 (str "agent/v1/question/" card-id) {:archived true}))
                  (is (true? (t2/select-one-fn :archived :model/Card :id card-id)))
                  (is (= rows (sandboxed-rows))))
                (testing "the question_write MCP tool"
                  (mt/with-test-user :lucky
                    (let [{:keys [result error]} (registry/call-tool v2.tu/all-scopes (str (random-uuid)) "question_write"
                                                                     {:method "update" :id card-id :archived false})]
                      (is (not (or (:isError result) error)) (some-> error :message message/render))
                      (is (false? (t2/select-one-fn :archived :model/Card :id card-id)))))
                  (is (= rows (sandboxed-rows))))))))))))

(defn- with-snippet-source-question!
  "A source question whose snippet `outer` splices in snippet `inner`, which in turn reads Card `nested-card` through a
  `{{#card}}` tag."
  [f]
  (let [inner-name (mt/random-name)
        outer-name (mt/random-name)]
    (mt/with-temp [:model/Card nested-card {:dataset_query (mt/mbql-query venues {:limit 1})}]
      (mt/with-model-cleanup [:model/NativeQuerySnippet]
        (let [[inner] (native-query-snippet/create-snippets!
                       [{:name       inner-name
                         :content    (format "ID IN (SELECT ID FROM {{#%d-nested}})" (:id nested-card))
                         :creator_id (mt/user->id :crowberto)}])
              [outer] (native-query-snippet/create-snippets!
                       [{:name       outer-name
                         :content    (format "{{snippet: %s}}" inner-name)
                         :creator_id (mt/user->id :crowberto)}])]
          (mt/with-temp [:model/Card source-question {:dataset_query (snippet-query outer)}]
            (f {:source-question source-question, :inner inner, :outer outer, :nested-card nested-card})))))))

(deftest non-admin-may-change-a-snippet-a-sandbox-query-used-test
  (non-admin-writes-test!
   with-snippet-source-question!
   (fn [{:keys [inner outer nested-card]}]
     [["content"                       #(t2/update! :model/NativeQuerySnippet :id (:id outer) {:content "1 = 1"})]
      ["name"                          #(t2/update! :model/NativeQuerySnippet :id (:id outer) {:name (mt/random-name)})]
      ["archive"                       #(t2/update! :model/NativeQuerySnippet :id (:id outer) {:archived true})]
      ["content of the nested snippet" #(t2/update! :model/NativeQuerySnippet :id (:id inner) {:content "2 = 2"})]
      ["query of the nested Card"      #(t2/update! :model/Card :id (:id nested-card)
                                                    {:dataset_query (mt/mbql-query venues)})]
      ["delete"                        #(t2/delete! :model/NativeQuerySnippet :id (:id outer))]])))

(deftest non-admin-may-change-the-snippets-a-sandbox-query-used-through-the-endpoint-test
  (testing "a non-admin may change the snippets a sandbox query was copied from through the endpoint, and the sandbox
           is unchanged"
    (mt/with-premium-features #{:sandboxes}
      (met/with-gtaps! {:gtaps {:venues {}}}
        (with-snippet-source-question!
          (fn [{:keys [source-question inner outer]}]
            (copy-source-question! &group (:id source-question))
            (mt/with-temp [:model/Database                  other-db {}
                           :model/PermissionsGroup          editors  {}
                           :model/PermissionsGroupMembership _       {:user_id (mt/user->id :lucky), :group_id (:id editors)}]
              (perms/set-database-permission! editors (:id other-db) :perms/view-data :unrestricted)
              (perms/set-database-permission! editors (:id other-db) :perms/create-queries :query-builder-and-native)
              (let [rows (sandboxed-rows)]
                (is (seq rows))
                (doseq [[change-name snippet changes] [["content"                       outer {:content "1 = 1"}]
                                                       ["name"                          outer {:name (mt/random-name)}]
                                                       ["archive"                       outer {:archived true}]
                                                       ["content of the nested snippet" inner {:content "2 = 2"}]]]
                  (testing change-name
                    (is (=? changes (mt/user-http-request :lucky :put 200 (str "native-query-snippet/" (:id snippet))
                                                          changes)))
                    (is (= rows (sandboxed-rows)))))))))))))

(defn- price-above
  "A Segment definition: VENUES.PRICE above `n`."
  [n]
  (lib/filter (venues-query)
              (lib/> (lib.metadata/field (mt/metadata-provider) (mt/id :venues :price)) n)))

(defn- with-segment-source-question
  "A source question filtering on Segment `outer`, whose definition filters on Segment `inner`."
  [f]
  (mt/with-temp [:model/Segment inner  {:table_id (mt/id :venues), :definition (price-above 2)}
                 :model/Segment outer  {:table_id   (mt/id :venues)
                                        :definition (lib/filter (venues-query)
                                                                (lib.metadata/segment (mt/metadata-provider)
                                                                                      (:id inner)))}
                 :model/Card    source-question {:dataset_query (lib/filter (venues-query)
                                                                            (lib.metadata/segment (mt/metadata-provider)
                                                                                                  (:id outer)))}]
    (f {:source-question source-question, :inner inner, :outer outer})))

(deftest non-admin-may-change-a-segment-a-sandbox-query-used-test
  (non-admin-writes-test!
   with-segment-source-question
   (fn [{:keys [inner outer]}]
     [["definition"                       #(t2/update! :model/Segment :id (:id outer) {:definition (price-above 4)})]
      ["archive"                          #(t2/update! :model/Segment :id (:id outer) {:archived true})]
      ["definition of the nested segment" #(t2/update! :model/Segment :id (:id inner) {:definition (price-above 4)})]
      ["delete"                           #(t2/delete! :model/Segment :id (:id outer))]])))

(defn- sum-where-measure-definition
  "A Measure definition summing VENUES.PRICE over the rows matching `segment-id`."
  [segment-id]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (venues-query)
                   (lib/sum-where (lib.metadata/field mp (mt/id :venues :price))
                                  (lib.metadata/segment mp segment-id)))))

(defn- sum-of-latitude []
  (measures.tu/measure-definition (mt/id :venues) (mt/id :venues :latitude)))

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

(defn- with-measure-source-question
  "A source question aggregating with Measure `measure`, whose `sum-where` reads Segment `segment`."
  [f]
  (mt/with-temp [:model/Segment segment {:table_id (mt/id :venues), :definition (price-above 2)}
                 :model/Measure measure {:table_id   (mt/id :venues)
                                         :definition (sum-where-measure-definition (:id segment))}
                 :model/Card    source-question {:dataset_query (measure-then-filter-query (:id measure))}]
    (f {:source-question source-question, :segment segment, :measure measure})))

(deftest non-admin-may-change-a-measure-a-sandbox-query-used-test
  (non-admin-writes-test!
   with-measure-source-question
   (fn [{:keys [segment measure]}]
     [["definition of the nested segment" #(t2/update! :model/Segment :id (:id segment) {:definition (price-above 3)})]
      ["definition"                       #(t2/update! :model/Measure :id (:id measure) {:definition (sum-of-latitude)})]
      ["archive"                          #(t2/update! :model/Measure :id (:id measure) {:archived true})]
      ["delete"                           #(t2/delete! :model/Measure :id (:id measure))]])))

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

(deftest table-writer-may-change-the-segments-and-measures-a-sandbox-query-used-test
  (testing "a non-admin who writes the Table's Segments and Measures passes the update check on those a sandbox query
           was copied from, and the sandbox is unchanged"
    (doseq [[with-source-question ops]
            [[with-segment-source-question
              (fn [{:keys [inner outer]}]
                [["segment definition"                     :model/Segment outer {:definition (price-above 4)}]
                 ["segment archive"                        :model/Segment outer {:archived true}]
                 ["definition of the nested segment"       :model/Segment inner {:definition (price-above 4)}]])]
             [with-measure-source-question
              (fn [{:keys [segment measure]}]
                [["definition of the measure's segment"   :model/Segment segment {:definition (price-above 3)}]
                 ["measure definition"                     :model/Measure measure {:definition (sum-of-latitude)}]
                 ["measure archive"                        :model/Measure measure {:archived true}]])]]]
      (mt/with-premium-features #{:sandboxes}
        (met/with-gtaps! {:gtaps {:venues {}}}
          (with-source-question
            (fn [{:keys [source-question] :as entities}]
              (copy-source-question! &group (:id source-question))
              (let [rows (sandboxed-rows)]
                (is (seq rows))
                (with-table-writer!
                  (fn []
                    (doseq [[op-name model entity changes] (ops entities)]
                      (testing op-name
                        (is (true? (api/update-check (t2/select-one model :id (:id entity)) changes)))
                        (is (= 1 (t2/update! model :id (:id entity) changes)))
                        (is (= rows (sandboxed-rows)))))))))))))))

(deftest non-admin-may-rewrite-a-former-policy-snippet-through-the-api-test
  (testing "SEC-1094: a non-admin may rewrite a snippet a sandbox query was copied from, and the sandbox is unchanged"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-temp [:model/NativeQuerySnippet snippet {:content "ID = 1"}
                     :model/Card               card    {:dataset_query (snippet-query snippet)}]
        (copy-source-question! &group (:id card))
        (mt/with-temp [:model/Database                  other-db {}
                       :model/PermissionsGroup          editors  {}
                       :model/User                      editor   {}
                       :model/PermissionsGroupMembership _       {:user_id (:id editor), :group_id (:id editors)}]
          (perms/set-database-permission! editors (:id other-db) :perms/view-data :unrestricted)
          (perms/set-database-permission! editors (:id other-db) :perms/create-queries :query-builder-and-native)
          (letfn [(sandboxed-row-count []
                    (count (mt/rows (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues)))))]
            (is (= 1 (sandboxed-row-count)))
            (is (= "1 = 1"
                   (:content (mt/user-http-request editor :put 200 (str "native-query-snippet/" (:id snippet))
                                                   {:content "1 = 1"}))))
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

(defn- with-former-policy-card! [f]
  (mt/with-premium-features #{:sandboxes}
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-temp [:model/Card {card-id :id} (let [query (sbx.tu/restricted-column-query (mt/id))]
                                                 {:dataset_query   query
                                                  :result_metadata (qp.preprocess/query->expected-cols query)})]
        (copy-source-question! &group card-id)
        (f &group card-id)))))

(deftest non-admin-may-widen-a-former-policy-card-result-metadata-test
  (testing "a non-admin who curates a source question may change its :result_metadata, and the sandbox's columns
           are unchanged"
    (with-former-policy-card!
      (fn [group card-id]
        (perms/grant-collection-readwrite-permissions! (:id group) collection/root-collection)
        (let [original (t2/select-one-fn :result_metadata :model/Card :id card-id)
              widened  (conj (vec original) (api-venues-col "LATITUDE"))]
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names)))
          (mt/user-http-request :rasta :put 200 (str "card/" card-id) {:result_metadata widened})
          (is (= ["ID" "NAME" "CATEGORY_ID" "LATITUDE"]
                 (mapv :name (t2/select-one-fn :result_metadata :model/Card :id card-id))))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names))))))))

(deftest non-admin-may-make-cosmetic-edits-to-a-former-policy-card-test
  (testing "a non-admin may rename a source question while sending back the result metadata it was served"
    (with-former-policy-card!
      (fn [group card-id]
        (perms/grant-collection-readwrite-permissions! (:id group) collection/root-collection)
        (let [served (mt/user-http-request :rasta :get 200 (str "card/" card-id))]
          (is (= "Renamed"
                 (:name (mt/user-http-request :rasta :put 200 (str "card/" card-id)
                                              {:name            "Renamed"
                                               :result_metadata (:result_metadata served)}))))
          (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names))))))))

(deftest running-a-former-policy-card-with-drifted-metadata-test
  (testing "running a source question whose stored metadata has drifted leaves the sandbox's columns unchanged"
    (with-former-policy-card!
      (fn [group card-id]
        (perms/grant-collection-read-permissions! (:id group) collection/root-collection)
        (mt/with-test-user :crowberto
          (t2/update! :model/Card :id card-id {:result_metadata (venues-cols "ID" "NAME")}))
        (is (seq (mt/rows (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id)))))
        (is (= ["ID" "NAME" "CATEGORY_ID"] (sandboxed-venues-field-names)))))))

(defn- create-nested-snippets!
  "Creates the snippets `inner` and then `outer`, which splices `inner` in, with the template tags their content names."
  [inner outer]
  (doseq [snippet [inner outer]]
    (native-query-snippet/create-snippets! [(assoc snippet :creator_id (mt/user->id :crowberto))])))

(defn- with-mixed-source-questions!
  "Sandboxes on VENUES for `&group` and `group-b`, from source questions spread over four Collections:

    question-a (question-coll) -> {{snippet: outer}} (question-snippet-coll) -> {{snippet: inner}} (dep-snippet-coll)
      -> {{#nested-card}} (chain-coll) -> [:segment seg-1]
    question-b (question-coll) -> source Card (chain-coll) -> [:measure measure] -> sum-where [:segment seg-2]

  Calls `f` with the Collections and a thunk returning each sandboxed user's rows."
  [f]
  (mt/with-premium-features #{:sandboxes}
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-non-admin-groups-no-root-collection-for-namespace-perms "snippets"
          (mt/with-model-cleanup [:model/NativeQuerySnippet]
            (let [inner-name (mt/random-name)
                  outer-name (mt/random-name)
                  mp         (mt/metadata-provider)]
              (mt/with-temp [:model/PermissionsGroup           group-b               {}
                             :model/User                       user-b                {}
                             :model/PermissionsGroupMembership _                     {:user_id  (:id user-b)
                                                                                      :group_id (:id group-b)}
                             :model/Collection                 question-coll         {}
                             :model/Collection                 chain-coll            {}
                             :model/Collection                 question-snippet-coll {:namespace "snippets"}
                             :model/Collection                 dep-snippet-coll      {:namespace "snippets"}
                             :model/Segment                    seg-1       {:table_id   (mt/id :venues)
                                                                            :definition (price-above 2)}
                             :model/Segment                    seg-2       {:table_id   (mt/id :venues)
                                                                            :definition (price-above 3)}
                             :model/Measure                    measure     {:table_id   (mt/id :venues)
                                                                            :definition (sum-where-measure-definition
                                                                                         (:id seg-2))}
                             :model/Card                       nested-card {:collection_id (:id chain-coll)
                                                                            :dataset_query (lib/filter
                                                                                            (venues-query)
                                                                                            (lib.metadata/segment
                                                                                             mp (:id seg-1)))}
                             :model/Card                       source      {:collection_id (:id chain-coll)
                                                                            :dataset_query (measure-then-filter-query
                                                                                            (:id measure))}
                             :model/Card                       question-b  {:collection_id (:id question-coll)
                                                                            :dataset_query (lib/query
                                                                                            mp
                                                                                            (lib.metadata/card
                                                                                             mp (:id source)))}]
                (create-nested-snippets! {:collection_id (:id dep-snippet-coll)
                                          :name          inner-name
                                          :content       (format "ID IN (SELECT ID FROM {{#%d-nested}})" (:id nested-card))}
                                         {:collection_id (:id question-snippet-coll)
                                          :name          outer-name
                                          :content       (format "{{snippet: %s}}" inner-name)})
                (mt/with-temp [:model/Card question-a {:collection_id (:id question-coll)
                                                       :dataset_query (snippet-query {:name outer-name})}]
                  (copy-source-question! &group (:id question-a))
                  (mt/user-http-request :crowberto :post 200 "mt/gtap"
                                        {:group_id           (:id group-b)
                                         :table_id           (mt/id :venues)
                                         :source_question_id (:id question-b)})
                  (perms/set-database-permission! group-b (mt/id) :perms/view-data :unrestricted)
                  (perms/set-table-permission! group-b (mt/id :venues) :perms/create-queries :query-builder)
                  (let [colls [question-coll chain-coll question-snippet-coll dep-snippet-coll]]
                    (doseq [coll colls]
                      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll))
                    (f colls
                       (fn []
                         [(sandboxed-rows)
                          (sandboxed-rows (:id user-b))]))))))))))))

(deftest non-admin-may-archive-and-delete-collections-holding-source-content-test
  (testing "archiving or deleting a Collection holding a source question or content it used leaves every
           sandbox unchanged"
    (with-mixed-source-questions!
      (fn [colls sandboxed-rows]
        (let [rows (sandboxed-rows)]
          (is (every? seq rows))
          (request/with-current-user (mt/user->id :lucky)
            (doseq [coll colls]
              (testing (str "archive " (:name coll))
                (collections/update-collection! (:id coll) {:archived true})
                (is (true? (t2/select-one-fn :archived :model/Collection :id (:id coll))))
                (is (= rows (sandboxed-rows)))))
            (doseq [coll colls]
              (testing (str "delete " (:name coll))
                (collection/delete-collections! [(:id coll)])
                (is (not (t2/exists? :model/Collection :id (:id coll))))
                (is (= rows (sandboxed-rows)))))))))))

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
                          (counted #(sandboxes/upsert-sandboxes-for-graph!
                                     (sandboxes/prepare-sandbox-writes (mapv (fn [table-id] {:group_id group-id :table_id table-id})
                                                                             (take n table-ids)))))))]
              (run 2)
              (is (= (run 4) (run 16))))))))))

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
