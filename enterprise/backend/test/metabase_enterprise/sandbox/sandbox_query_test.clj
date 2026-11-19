(ns metabase-enterprise.sandbox.sandbox-query-test
  "Tests for sandboxes that store their own query."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query
                                                            {:namespaces [metabase-enterprise.sandbox.sandbox-query-test]}
                                                            metabase.test.data/run-mbql-query
                                                            {:namespaces [metabase-enterprise.sandbox.sandbox-query-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.query-processor :as qp]
   [metabase.query-processor.util :as qp.util]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(defn- save-sandbox! [group table-kw body]
  (mt/user-http-request :crowberto :post 200 "mt/gtap"
                        (merge {:group_id (:id group), :table_id (mt/id table-kw)} body)))

(defn- with-sandboxed-rasta! [attributes f]
  (mt/with-model-cleanup [:model/Sandbox]
    (met/with-gtaps! {:gtaps {}, :attributes attributes}
      (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
      (data-perms/set-database-permission! &group (mt/id) :perms/create-queries :query-builder)
      (f &group))))

(defn- venues-rows
  "In a fresh request scope, so sandboxes written since are read again."
  []
  (mt/with-test-user :rasta
    (mt/rows (mt/run-mbql-query venues {:order-by [[:asc $id]]}))))

(deftest mbql-sandbox-query-test
  (testing "A sandbox saved with an MBQL query restricts a sandboxed user to that query's rows and columns"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (save-sandbox! group :venues
                       {:dataset_query        (mt/mbql-query venues
                                                {:fields [$id $name $category_id]
                                                 :filter [:< $id 5]})
                        :attribute_remappings {"cat" [:dimension (mt/$ids venues $category_id)]}})
        (is (= [[2 "Stout Burgers & Beers" 11]
                [3 "The Apple Pan" 11]]
               (venues-rows)))))))

(deftest native-sandbox-query-test
  (testing "A sandbox saved with a native query and a {{variable}} remapping restricts a sandboxed user to its rows"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (save-sandbox! group :venues
                       {:dataset_query        {:database (mt/id)
                                               :type     :native
                                               :native   {:query         (str "SELECT ID, NAME, CATEGORY_ID FROM VENUES"
                                                                              " WHERE ID < 5 AND CATEGORY_ID = {{cat}}")
                                                          :template-tags {"cat" {:name         "cat"
                                                                                 :display-name "Category"
                                                                                 :type         :number}}}}
                        :attribute_remappings {"cat" [:variable [:template-tag "cat"]]}})
        (is (= [[2 "Stout Burgers & Beers" 11]
                [3 "The Apple Pan" 11]]
               (venues-rows)))))))

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- id-above [n]
  (let [mp (mt/metadata-provider)]
    (lib/filter (venues-query) (lib/> (lib.metadata/field mp (mt/id :venues :id)) n))))

(defn- question-rows [card-id]
  (mt/with-test-user :crowberto
    (mt/rows (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id card-id)))))

(defn- check-edit-does-not-reach-sandbox! [group card-id edit!]
  (save-sandbox! group :venues {:source_question_id card-id})
  (let [sandboxed-rows  (venues-rows)
        question-before (question-rows card-id)]
    (is (= [96 97 98 99 100] (map first sandboxed-rows)))
    (request/with-current-user (mt/user->id :lucky)
      (is (= 1 (edit!))))
    (is (not= question-before (question-rows card-id)))
    (is (= sandboxed-rows (venues-rows)))))

(deftest source-question-edits-do-not-reach-sandbox-test
  (testing "After saving from a source question, a non-admin's edit does not change what the sandboxed user sees"
    (testing "to the question"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:filter [:> $id 95]})}]
            (check-edit-does-not-reach-sandbox!
             group card-id
             #(t2/update! :model/Card :id card-id {:dataset_query (mt/mbql-query venues {:filter [:> $id 90]})}))))))
    (testing "to a segment it used"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Segment {segment-id :id} {:table_id (mt/id :venues), :definition (id-above 95)}
                         :model/Card    {card-id :id}    {:dataset_query (lib/filter (venues-query)
                                                                                     (lib.metadata/segment
                                                                                      (mt/metadata-provider)
                                                                                      segment-id))}]
            (check-edit-does-not-reach-sandbox!
             group card-id
             #(t2/update! :model/Segment :id segment-id {:definition (id-above 90)}))))))
    (testing "to a snippet it used"
      (with-sandboxed-rasta! {}
        (fn [group]
          (let [snippet-name (mt/random-name)]
            (mt/with-temp [:model/NativeQuerySnippet {snippet-id :id} {:name snippet-name, :content "ID > 95"}
                           :model/Card               {card-id :id}    {:dataset_query
                                                                       (lib/native-query
                                                                        (mt/metadata-provider)
                                                                        (format "SELECT * FROM VENUES WHERE {{snippet: %s}}"
                                                                                snippet-name))}]
              (check-edit-does-not-reach-sandbox!
               group card-id
               #(t2/update! :model/NativeQuerySnippet :id snippet-id {:content "ID > 90"})))))))))

(defn- check-deletion-leaves-sandbox! [group card-id delete!]
  (let [{id :id} (save-sandbox! group :venues {:source_question_id card-id})
        rows     (venues-rows)]
    (is (= [96 97 98 99 100] (map first rows)))
    (delete!)
    (is (not (t2/exists? :model/Card :id card-id)))
    (is (=? {:id id, :source_question_id nil, :conversion_state "closed"}
            (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" id))))
    (is (= rows (venues-rows)))))

(defn- above-95-query []
  (lib/filter (venues-query) (lib/> (lib.metadata/field (mt/metadata-provider) (mt/id :venues :id)) 95)))

(deftest deleting-the-source-question-leaves-the-sandbox-test
  (testing "Deleting a source question leaves its sandbox in place and enforcing"
    (testing "directly"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (above-95-query)}]
            (check-deletion-leaves-sandbox! group card-id #(t2/delete! :model/Card :id card-id))))))
    (testing "through the dashboard that owns it"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Dashboard {dash-id :id} {}
                         :model/Card      {card-id :id} {:dashboard_id  dash-id
                                                         :dataset_query (above-95-query)}]
            (check-deletion-leaves-sandbox! group card-id #(t2/delete! :model/Dashboard :id dash-id))))))
    (testing "through the document that owns it"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Document {doc-id :id} {}
                         :model/Card     {card-id :id} {:document_id   doc-id
                                                        :dataset_query (above-95-query)}]
            (check-deletion-leaves-sandbox! group card-id #(t2/delete! :model/Document :id doc-id))))))))

(defn- id-below-query [n]
  (mt/mbql-query venues {:fields [$id $name $category_id], :filter [:< $id n]}))

(defn- update-sandbox! [sandbox-id body]
  (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) body))

(deftest write-with-neither-form-test
  (testing "A write with neither a query nor a source question leaves the stored query untouched"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (let [{id :id, :as saved} (save-sandbox! group :venues {:dataset_query (id-below-query 5)})
              updated             (update-sandbox! id {:attribute_remappings
                                                       {"cat" [:dimension (mt/$ids venues $category_id)]}})]
          (is (= (:dataset_query saved) (:dataset_query updated)))
          (is (= (:query_updated_at saved) (:query_updated_at updated)))
          (testing "and the remappings it carries take effect"
            (is (= [[2 "Stout Burgers & Beers" 11]
                    [3 "The Apple Pan" 11]]
                   (venues-rows))))
          (testing "an identical write leaves the content hash untouched"
            (is (= (:content_hash updated)
                   (:content_hash (update-sandbox! id {:attribute_remappings
                                                       {"cat" [:dimension (mt/$ids venues $category_id)]}}))))))))))

(def ^:private card-id-refusal
  "A sandbox no longer takes card_id. Use source_question_id or dataset_query.")

(deftest card-id-is-refused-test
  (testing "A write carrying card_id is refused, naming the fields that replace it"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-below-query 5)}]
          (let [{id :id, :as saved} (save-sandbox! group :venues {:source_question_id card-id})]
            (testing "on create"
              (is (= card-id-refusal
                     (mt/user-http-request :crowberto :post 400 "mt/gtap"
                                           {:group_id (:id group), :table_id (mt/id :venues), :card_id card-id}))))
            (testing "on update, even when it is the source question"
              (doseq [card-id [card-id nil]]
                (is (= card-id-refusal
                       (mt/user-http-request :crowberto :put 400 (str "mt/gtap/" id) {:card_id card-id})))))
            (testing "through the permissions graph"
              (is (= card-id-refusal
                     (mt/user-http-request :crowberto :put 400 "permissions/graph"
                                           (assoc (data-perms.graph/api-graph)
                                                  :sandboxes [{:id id, :card_id card-id}])))))
            (testing "on validate"
              (is (= card-id-refusal
                     (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                           {:table_id (mt/id :venues), :card_id card-id}))))
            (testing "and reads do not return it"
              (is (not (contains? saved :card_id)))
              (is (not-any? #(contains? % :card_id) (mt/user-http-request :crowberto :get 200 "mt/gtap")))
              (is (= saved (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" id)))))
            (is (= [1 2 3 4] (map first (venues-rows))))))))))

(deftest explicit-empty-query-test
  (testing "An explicit empty query makes the sandbox attribute-only"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-below-query 5)}]
          (let [{id :id} (save-sandbox! group :venues {:source_question_id   card-id
                                                       :attribute_remappings {"cat" [:dimension
                                                                                     (mt/$ids venues $category_id)]}})]
            (is (=? {:dataset_query      nil
                     :result_metadata    nil
                     :source_question_id nil
                     :conversion_state   "closed"}
                    (update-sandbox! id {:dataset_query nil})))
            (testing "every column and every row of category 11 comes back"
              (is (= (mt/with-test-user :crowberto
                       (mt/rows (mt/run-mbql-query venues {:filter [:= $category_id 11], :order-by [[:asc $id]]})))
                     (venues-rows))))))))))

(deftest content-hash-test
  (testing "The content hash covers the query and the remappings"
    (with-sandboxed-rasta! {}
      (fn [group]
        (let [{id :id, hash :content_hash} (save-sandbox! group :venues {:dataset_query (id-below-query 5)})]
          (is (string? hash))
          (testing "and is stable across an identical save"
            (is (= hash (:content_hash (update-sandbox! id {:dataset_query (id-below-query 5)})))))
          (testing "and changes with the query"
            (is (not= hash (:content_hash (update-sandbox! id {:dataset_query (id-below-query 6)})))))
          (testing "and changes with the remappings"
            (is (not= hash (:content_hash (update-sandbox! id {:dataset_query        (id-below-query 5)
                                                               :attribute_remappings {"cat" [:dimension
                                                                                             (mt/$ids venues
                                                                                               $category_id)]}}))))))))))

(defn- refused [group body]
  (let [response (mt/user-http-request :crowberto :post 400 "mt/gtap"
                                       (merge {:group_id (:id group), :table_id (mt/id :venues)} body))]
    (cond-> response (map? response) :message)))

(deftest save-time-checks-test
  (with-sandboxed-rasta! {}
    (fn [group]
      (testing "A query that cannot be closed is refused, naming what is missing"
        (let [segment-id (mt/with-temp [:model/Segment {id :id} {:table_id (mt/id :venues), :definition (id-above 95)}]
                           id)]
          (is (= (str "Cannot close the query: the segment with ID " segment-id " does not exist.")
                 (refused group {:dataset_query (mt/mbql-query venues {:filter [:segment segment-id]})})))))
      (testing "A query on another database is refused"
        (mt/with-temp [:model/Database {db-id :id} {:engine :h2}]
          (is (= "A sandbox query must use the same database as the table it sandboxes."
                 (refused group {:dataset_query {:database db-id, :type :native, :native {:query "SELECT 1"}}})))))
      (testing "A query whose columns have types incompatible with the table's is refused"
        (is (= "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
               (refused group {:dataset_query {:database (mt/id)
                                               :type     :native
                                               :native   {:query "SELECT 'not a number' AS ID FROM VENUES"}}}))))
      (testing "nothing was saved"
        (is (nil? (t2/select-one :model/Sandbox :group_id (:id group))))))))

(deftest source-question-of-another-worktree-test
  (testing "A source question outside the default worktree is refused, by save, validate and close"
    (worktree.tu/with-worktree [worktree-id]
      (with-sandboxed-rasta! {}
        (fn [group]
          (let [opts          (worktree.tu/worktree-request-options worktree-id)
                {card-id :id} (mt/user-http-request :crowberto :post 200 "card" opts
                                                    {:name                   "Worktree card"
                                                     :display                "table"
                                                     :visualization_settings {}
                                                     :dataset_query          (venues-query)})]
            (is (= "A sandbox can only use a Card of the default worktree."
                   (mt/user-http-request :crowberto :post 400 "mt/gtap" opts
                                         {:group_id           (:id group)
                                          :table_id           (mt/id :venues)
                                          :source_question_id card-id})))
            (is (= "A sandbox can only use a Card of the default worktree."
                   (mt/user-http-request :crowberto :post 400 "mt/gtap/validate" opts
                                         {:table_id           (mt/id :venues)
                                          :source_question_id card-id})))
            (is (= {:status  "refused"
                    :message "A sandbox can only use a Card of the default worktree."}
                   (mt/user-http-request :crowberto :post 200 "mt/gtap/close" opts
                                         {:table_id           (mt/id :venues)
                                          :source_question_id card-id})))
            (testing "also as the provenance of a copied query"
              (is (= "A sandbox can only use a Card of the default worktree."
                     (mt/user-http-request :crowberto :post 400 "mt/gtap" opts
                                           {:group_id           (:id group)
                                            :table_id           (mt/id :venues)
                                            :dataset_query      (venues-query)
                                            :source_question_id card-id}))))
            (is (nil? (t2/select-one :model/Sandbox :group_id (:id group))))))))))

(defn- graph-write! [group sandbox]
  (-> (mt/user-http-request :crowberto :put 200 "permissions/graph"
                            (-> (data-perms.graph/api-graph)
                                (assoc-in [:groups (:id group) (mt/id) :view-data]
                                          {"PUBLIC" {(mt/id :venues) :sandboxed}})
                                (assoc :sandboxes [sandbox])))
      :sandboxes
      first))

(deftest permissions-graph-test
  (testing "The permissions graph endpoint accepts and returns sandboxes in the same shape as the sandbox endpoint"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-below-query 5)}]
          (let [{id :id, :as written} (graph-write! group {:group_id           (:id group)
                                                           :table_id           (mt/id :venues)
                                                           :source_question_id card-id})]
            (is (=? {:dataset_query      {:database (mt/id), :stages [{:source-table (mt/id :venues)}]}
                     :result_metadata    [{:name "ID"} {:name "NAME"} {:name "CATEGORY_ID"}]
                     :content_hash       string?
                     :conversion_state   "closed"
                     :source_question_id card-id
                     :query_updated_at   string?}
                    written))
            (is (= written (mt/user-http-request :crowberto :get 200 (str "mt/gtap/" id))))
            (is (= [1 2 3 4] (map first (venues-rows))))
            (testing "and a query written through it replaces the stored one and clears the source question"
              (is (=? {:source_question_id nil}
                      (graph-write! group {:id id, :dataset_query (id-below-query 3)})))
              (is (= [1 2] (map first (venues-rows)))))))))))

(deftest validate-test
  (testing "Validate accepts either write form and runs the save-time checks without saving"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (id-below-query 5)}]
          (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                {:table_id (mt/id :venues), :dataset_query (id-below-query 5)})
          (mt/user-http-request :crowberto :post 204 "mt/gtap/validate"
                                {:table_id (mt/id :venues), :source_question_id card-id})
          (is (= "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
                 (:message (mt/user-http-request :crowberto :post 400 "mt/gtap/validate"
                                                 {:table_id      (mt/id :venues)
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :native
                                                                  :native   {:query "SELECT 'x' AS ID FROM VENUES"}}}))))
          (is (nil? (t2/select-one :model/Sandbox :group_id (:id group)))))))))

(defn- native-venues-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(defn- close-check [body]
  (mt/user-http-request :crowberto :post 200 "mt/gtap/close" (merge {:table_id (mt/id :venues)} body)))

(defn- question-result [card-id]
  (mt/with-test-user :crowberto
    (qp/process-query (t2/select-one-fn :dataset_query :model/Card :id card-id))))

(defn- rows-of [query]
  (mt/with-test-user :crowberto
    (mt/rows (qp/process-query query))))

(deftest close-check-test
  (testing "The close check returns the query a sandbox write would store, and stores nothing"
    (with-sandboxed-rasta! {}
      (fn [group]
        (let [snippet-name (mt/random-name)]
          (mt/with-temp [:model/NativeQuerySnippet {} {:name snippet-name, :content "ID > 95"}
                         :model/Card {card-id :id} {:dataset_query
                                                    (lib/native-query
                                                     (mt/metadata-provider)
                                                     (format "SELECT * FROM VENUES WHERE {{snippet: %s}} ORDER BY ID"
                                                             snippet-name))}]
            (testing "from a source question, with its snippet written in"
              (let [{:keys [status dataset_query]} (close-check {:source_question_id card-id})]
                (is (= "closed" status))
                (is (= "SELECT * FROM VENUES WHERE ID > 95 ORDER BY ID"
                       (-> dataset_query :stages first :native)))
                (is (= [96 97 98 99 100] (map first (rows-of dataset_query))))))
            (testing "from a query"
              (is (=? {:status "closed", :dataset_query {:stages [{:native "SELECT ID FROM VENUES"}]}}
                      (close-check {:dataset_query (native-venues-query "SELECT ID FROM VENUES")}))))
            (is (nil? (t2/select-one :model/Sandbox :group_id (:id group))))))))))

(deftest close-check-refusal-test
  (testing "The close check returns a refusal as data, with the message an admin sees"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Segment {segment-id :id} {:table_id (mt/id :venues), :definition (id-above 95)}
                       :model/Card    {card-id :id}    {:dataset_query (lib/filter (venues-query)
                                                                                   (lib.metadata/segment
                                                                                    (mt/metadata-provider)
                                                                                    segment-id))}]
          (t2/delete! :model/Segment :id segment-id)
          (is (= {:status  "refused"
                  :message (str "Cannot close the query: the segment with ID " segment-id " does not exist.")}
                 (close-check {:source_question_id card-id})))
          (is (= {:status  "refused"
                  :message "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."}
                 (close-check {:dataset_query (native-venues-query "SELECT 'x' AS ID FROM VENUES")})))
          (is (nil? (t2/select-one :model/Sandbox :group_id (:id group))))
          (testing "only for admins"
            (mt/user-http-request :rasta :post 403 "mt/gtap/close"
                                  {:table_id (mt/id :venues), :source_question_id card-id})))))))

(defn- shown-copy [card-id]
  (let [{:keys [status dataset_query]} (close-check {:source_question_id card-id})]
    (is (= "closed" status))
    dataset_query))

(deftest unedited-copy-test
  (testing "An unedited copy stores the query the admin was shown and records the source question"
    (testing "even when the question is edited before the sandbox is saved"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (above-95-query)}]
            (let [shown (shown-copy card-id)]
              (t2/update! :model/Card :id card-id {:dataset_query (id-below-query 3)})
              (is (=? {:source_question_id card-id}
                      (save-sandbox! group :venues {:dataset_query shown, :source_question_id card-id})))
              (is (= [96 97 98 99 100] (map first (venues-rows)))))))))
    (testing "through the permissions graph"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (above-95-query)}]
            (is (=? {:source_question_id card-id}
                    (graph-write! group {:group_id           (:id group)
                                         :table_id           (mt/id :venues)
                                         :dataset_query      (shown-copy card-id)
                                         :source_question_id card-id})))
            (is (= [96 97 98 99 100] (map first (venues-rows))))))))
    (testing "of a native question whose snippet is edited before the sandbox is saved"
      (with-sandboxed-rasta! {}
        (fn [group]
          (let [snippet-name (mt/random-name)]
            (mt/with-temp [:model/NativeQuerySnippet {snippet-id :id} {:name snippet-name, :content "ID > 95"}
                           :model/Card {card-id :id} {:dataset_query
                                                      (native-venues-query
                                                       (format "SELECT * FROM VENUES WHERE {{snippet: %s}} ORDER BY ID"
                                                               snippet-name))}]
              (let [shown (shown-copy card-id)]
                (t2/update! :model/NativeQuerySnippet :id snippet-id {:content "ID > 90"})
                (is (=? {:source_question_id card-id
                         :dataset_query      {:stages [{:native "SELECT * FROM VENUES WHERE ID > 95 ORDER BY ID"}]}}
                        (save-sandbox! group :venues {:dataset_query shown, :source_question_id card-id})))
                (is (= [96 97 98 99 100] (map first (venues-rows))))))))))
    (testing "and a query that does not close is still refused"
      (with-sandboxed-rasta! {}
        (fn [group]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (above-95-query)}]
            (is (= "Sandbox Questions can't return columns that have different types than the Table they are sandboxing."
                   (refused group {:dataset_query      (native-venues-query "SELECT 'x' AS ID FROM VENUES")
                                   :source_question_id card-id})))
            (is (nil? (t2/select-one :model/Sandbox :group_id (:id group))))))))))

(deftest edited-copy-test
  (testing "An edited copy is sent as a query alone, which clears the source question"
    (with-sandboxed-rasta! {}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (above-95-query)}]
          (let [{id :id} (save-sandbox! group :venues {:dataset_query (shown-copy card-id), :source_question_id card-id})]
            (is (=? {:source_question_id nil}
                    (update-sandbox! id {:dataset_query (id-below-query 3)})))
            (is (= [1 2] (map first (venues-rows))))))))))

(defn- save-columns! [card-id]
  (t2/update! :model/Card :id card-id {:result_metadata (-> (question-result card-id) :data :results_metadata :columns)}))

(defn- do-with-question-on-native-question! [f]
  (mt/with-temp [:model/Card {native-id :id} {:name          "Expensive venues SQL"
                                              :dataset_query (native-venues-query
                                                              "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE ID > 95")}]
    (save-columns! native-id)
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} {:name          "Expensive venues"
                                                :dataset_query (lib/query mp (lib.metadata/card mp native-id))}]
        (save-columns! card-id)
        (f native-id card-id)))))

(deftest unedited-copy-of-question-on-native-question-test
  (testing "An unedited copy of a question on a native question with saved columns returns rows for the sandboxed group"
    (with-sandboxed-rasta! {}
      (fn [group]
        (do-with-question-on-native-question!
         (fn [_native-id card-id]
           (is (=? {:source_question_id card-id}
                   (save-sandbox! group :venues {:dataset_query (shown-copy card-id), :source_question_id card-id})))
           (is (= [96 97 98 99 100] (map first (venues-rows)))))))))
  (testing "An unedited copy of a question on a native question stores the shown query after the question changes"
    (with-sandboxed-rasta! {}
      (fn [group]
        (do-with-question-on-native-question!
         (fn [native-id card-id]
           (let [shown (shown-copy card-id)]
             (t2/update! :model/Card :id native-id
                         {:dataset_query (native-venues-query "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE ID > 90")})
             (is (=? {:source_question_id card-id
                      :dataset_query      {:stages [{:native             "SELECT ID, NAME, CATEGORY_ID FROM VENUES WHERE ID > 95"
                                                     :lib/stage-metadata {:columns [{:name "ID"} {:name "NAME"}
                                                                                    {:name "CATEGORY_ID"}]}}
                                                    {}]}}
                     (save-sandbox! group :venues {:dataset_query shown, :source_question_id card-id})))
             (is (= [96 97 98 99 100] (map first (venues-rows)))))))))))

(defn- venues-fields-query [& field-kws]
  (let [mp (mt/metadata-provider)]
    (lib/with-fields (venues-query) (for [k field-kws] (lib.metadata/field mp (mt/id :venues k))))))

(defn- with-venues-metric! [f]
  (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                              :dataset_query (lib/aggregate (venues-query) (lib/count))}]
    (f metric-id)))

(defn- table-metadata-columns []
  (->> (mt/user-http-request :rasta :get 200 (str "table/" (mt/id :venues) "/query_metadata"))
       :fields
       (into #{} (map :name))))

(defn- database-metadata-columns []
  (->> (mt/user-http-request :rasta :get 200 (str "database/" (mt/id) "/metadata"))
       :tables
       (some #(when (= (mt/id :venues) (:id %)) %))
       :fields
       (into #{} (map :name))))

(defn- metric-dimension-columns [metric-id]
  (into #{}
        (map :name)
        (:dimensions (mt/user-http-request :rasta :get 200 (str "metric/" metric-id)))))

(def ^:private all-venues-columns #{"ID" "NAME" "CATEGORY_ID" "LATITUDE" "LONGITUDE" "PRICE"})

(deftest sandbox-query-restricts-table-metadata-test
  (testing "A sandboxed user's table metadata omits the columns the sandbox query does not return"
    (with-sandboxed-rasta! {}
      (fn [group]
        (let [{id :id} (save-sandbox! group :venues {:dataset_query (venues-fields-query :id :name :category_id)})]
          (is (= #{"ID" "NAME" "CATEGORY_ID"} (table-metadata-columns)))
          (testing "and so does its database metadata"
            (is (= #{"ID" "NAME" "CATEGORY_ID"} (database-metadata-columns))))
          (testing "for a native sandbox query"
            (update-sandbox! id {:dataset_query (native-venues-query "SELECT ID, PRICE FROM VENUES")})
            (is (= #{"ID" "PRICE"} (table-metadata-columns))))
          (testing "for an attribute-only sandbox, none"
            (update-sandbox! id {:dataset_query nil})
            (is (= all-venues-columns (table-metadata-columns)))))))))

(deftest sandbox-query-restricts-metric-dimensions-test
  (testing "Metric permission checks treat the columns the sandbox query does not return as restricted"
    (with-sandboxed-rasta! {}
      (fn [group]
        (with-venues-metric!
          (fn [metric-id]
            (let [{id :id} (save-sandbox! group :venues {:dataset_query (venues-fields-query :id :name :category_id)})]
              (is (= #{"ID" "NAME" "CATEGORY_ID"} (metric-dimension-columns metric-id)))
              (testing "for a native sandbox query"
                (update-sandbox! id {:dataset_query (native-venues-query "SELECT ID, PRICE FROM VENUES")})
                (is (= #{"ID" "PRICE"} (metric-dimension-columns metric-id))))
              (testing "for an attribute-only sandbox, none"
                (update-sandbox! id {:dataset_query nil})
                (is (= all-venues-columns (metric-dimension-columns metric-id)))))))))))

(deftest source-question-changes-do-not-reach-restricted-columns-test
  (testing "Changing the source question does not change the columns a sandboxed user's metadata restricts"
    (with-sandboxed-rasta! {}
      (fn [group]
        (with-venues-metric!
          (fn [metric-id]
            (mt/with-temp [:model/Card       {card-id :id} {:dataset_query (venues-fields-query :id :name :category_id)}
                           :model/Collection {coll-id :id} {}]
              (save-sandbox! group :venues {:source_question_id card-id})
              (let [restricted #{"ID" "NAME" "CATEGORY_ID"}]
                (is (= restricted (table-metadata-columns) (metric-dimension-columns metric-id)))
                (testing "when a non-admin edits it to return other columns"
                  (request/with-current-user (mt/user->id :lucky)
                    (t2/update! :model/Card :id card-id {:dataset_query (venues-fields-query :id :price)}))
                  (is (= restricted (table-metadata-columns) (metric-dimension-columns metric-id))))
                (testing "when it is moved"
                  (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:collection_id coll-id})
                  (is (= restricted (table-metadata-columns) (metric-dimension-columns metric-id))))
                (testing "when it is archived"
                  (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:archived true})
                  (is (= restricted (table-metadata-columns) (metric-dimension-columns metric-id))))
                (testing "when it is deleted"
                  (t2/delete! :model/Card :id card-id)
                  (is (= restricted (table-metadata-columns) (metric-dimension-columns metric-id))))))))))))

(deftest failed-conversion-sandbox-restricts-every-column-test
  (testing "A sandbox that failed conversion hides every column, unlike an attribute-only one"
    (with-sandboxed-rasta! {}
      (fn [group]
        (with-venues-metric!
          (fn [metric-id]
            (let [{id :id} (save-sandbox! group :venues {:dataset_query (venues-fields-query :id :name :category_id)})]
              (t2/query-one {:update :sandboxes
                             :set    {:conversion_state "failed"
                                      :dataset_query    nil
                                      :result_metadata  nil
                                      :content_hash     nil}
                             :where  [:= :id id]})
              (is (= #{} (table-metadata-columns) (metric-dimension-columns metric-id))))))))))

(defn- logged-sandbox-details []
  (binding [qp.util/*execute-async?* false]
    (mt/with-test-user :rasta
      (qp/process-query (qp/userland-query (mt/mbql-query venues {:aggregation [[:count]]})
                                           {:context :ad-hoc, :executed-by (mt/user->id :rasta)})))
    (let [qe-id (t2/select-one-pk :model/QueryExecution :executor_id (mt/user->id :rasta) {:order-by [[:id :desc]]})]
      {:query-execution (t2/select-one-fn :sandbox_details :model/QueryExecution :id qe-id)
       :query-log       (-> (t2/query-one {:select [:sandbox_details] :from [:v_query_log] :where [:= :entity_id qe-id]})
                            :sandbox_details
                            json/decode)})))

(deftest sandbox-details-record-the-sandbox-query-test
  (testing "A query run under a sandbox logs its id, content hash and source question"
    (with-sandboxed-rasta! {"cat" "11"}
      (fn [group]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues {:filter [:> $id 5]})}]
          (let [remappings       {"cat" [:dimension (mt/$ids venues $category_id)]}
                {sandbox-id :id} (save-sandbox! group :venues {:source_question_id   card-id
                                                               :attribute_remappings remappings})
                content-hash     (t2/select-one-fn :content_hash :model/Sandbox :id sandbox-id)
                entry            (fn [source-question-id]
                                   {"table_id"           (mt/id :venues)
                                    "sandbox_id"         sandbox-id
                                    "group_id"           (:id group)
                                    "content_hash"       content-hash
                                    "source_question_id" source-question-id
                                    "attributes"         {"cat" {"field_id" (mt/id :venues :category_id)}}})]
            (is (string? content-hash))
            (is (= {:query-execution [(entry card-id)]
                    :query-log       [(entry card-id)]}
                   (logged-sandbox-details)))
            (testing "deleting the source question changes only the provenance"
              (t2/delete! :model/Card :id card-id)
              (is (= {:query-execution [(entry nil)]
                      :query-log       [(entry nil)]}
                     (logged-sandbox-details))))))))))
