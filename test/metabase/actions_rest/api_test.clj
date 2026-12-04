(ns ^:mb/driver-tests metabase.actions-rest.api-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.actions-rest.api-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.actions-rest.api-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.actions-rest.api :as api.action]
   [metabase.actions-rest.test-util :as actions-rest.tu]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.data-apps.core :as data-apps]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.core :as search]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures
  :once
  (fixtures/initialize :db :web-server))

(comment api.action/keep-me)

(def ^:private DefaultUser
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:email        ms/NonBlankString]
   [:first_name   ms/NonBlankString]
   [:last_name    ms/NonBlankString]
   [:common_name  ms/NonBlankString]
   [:last_login   :any]
   [:date_joined  :any]
   [:is_qbnewb    :boolean]
   [:is_superuser :boolean]
   [:tenant_id    [:maybe ms/PositiveInt]]
   [:is_data_analyst :boolean]])

(def ^:private ExpectedGetQueryActionAPIResponse
  "Expected schema for a query action as it should appear in the response for an API request to one of the GET endpoints."
  [:map
   [:id                     ms/PositiveInt]
   [:type                   [:= "query"]]
   [:model_id               ms/PositiveInt]
   [:database_id            ::lib.schema.id/database]
   [:dataset_query          [:map
                             [:database ::lib.schema.id/database]
                             [:stages   [:sequential
                                         {:min 1, :max 1}
                                         [:map
                                          [:lib/type [:= "mbql.stage/native"]]
                                          [:native   string?]]]]]]
   [:parameters             :any]
   [:parameter_mappings     :any]
   [:visualization_settings :map]
   [:public_uuid            [:maybe ms/UUIDString]]
   [:made_public_by_id      [:maybe ms/PositiveInt]]
   [:creator_id             ms/PositiveInt]
   [:creator                DefaultUser]])

(defn- all-actions-default
  [card-id]
  [{:name          "Query example"
    :description   "A simple update query action"
    :type          "query"
    :model_id      card-id
    :dataset_query (lib/native-query (mt/metadata-provider) "update users set name = 'foo' where id = {{x}}")
    :database_id   (t2/select-one-fn :database_id :model/Card :id card-id)
    :parameters    [{:id "x" :type "number"}]}
   {:name       "Implicit example"
    :type       "implicit"
    :model_id   card-id
    :kind       "row/create"
    :parameters [{:id "nonexistent" :special "shouldbeignored", :type "number"}
                 {:id "id" :special "hello", :type "number"}]}])

(deftest list-actions-test
  (search/reset-tracking!)
  (mt/with-actions-enabled
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-actions-test-data-tables #{"users"}
        (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query users)}
                          action-1 {:name                   "Query example"
                                    :type                   :query
                                    :model_id               card-id
                                    :dataset_query          (update (mt/native-query {:query "update venues set name = 'foo' where id = {{x}}"})
                                                                    :type name)
                                    :database_id            (mt/id)
                                    :parameters             [{:id "x" :type "number"}]
                                    :visualization_settings {:position "top"}}
                          action-2 {:name       "Implicit example"
                                    :type       :implicit
                                    :model_id   card-id
                                    :kind       "row/create"
                                    :parameters [{:id "x" :type "number"}]}
                          archived {:name                   "Archived example"
                                    :type                   :query
                                    :model_id               card-id
                                    :dataset_query          (update (mt/native-query {:query "update venues set name = 'foo' where id = {{x}}"})
                                                                    :type name)
                                    :database_id            (mt/id)
                                    :parameters             [{:id "x" :type "number"}]
                                    :visualization_settings {:position "top"}
                                    :archived               true}]
          (let [response (mt/user-http-request :crowberto :get 200 (str "action?model-id=" card-id))]
            (is (= (map :action-id [action-1 action-2])
                   (map :id response)))
            (doseq [action response
                    :when (= (:type action) "query")]
              (testing "Should return a query action deserialized (#23201)"
                (is (malli= ExpectedGetQueryActionAPIResponse
                            action)))))
          (testing "Should not be allowed to list actions without permission on the model"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (str "action?model-id=" card-id)))
                "Should not be able to list actions without read permission on the model"))
          (testing "Can list all actions"
            (let [response (mt/user-http-request :crowberto :get 200 "action")
                  action-ids (into #{} (map :id) response)]
              (is (set/subset? (into #{} (map :action-id) [action-1 action-2])
                               action-ids))
              (doseq [action response
                      :when (= (:type action) "query")]
                (testing "Should return a query action deserialized (#23201)"
                  (is (malli= ExpectedGetQueryActionAPIResponse
                              action))))
              (testing "Does not have archived actions"
                (is (not (contains? action-ids (:id archived)))))
              (testing "Does not return actions on models without permissions"
                (let [rasta-list (mt/user-http-request :rasta :get 200 "action")]
                  (is (empty? (set/intersection (into #{} (map :action-id) [action-1 action-2])
                                                (into #{} (map :id) rasta-list)))))))))))))

(deftest get-action-test
  (testing "GET /api/action/:id"
    (mt/with-actions-enabled
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-actions [{:keys [action-id]} {}]
          (let [action (mt/user-http-request :crowberto :get 200 (format "action/%d" action-id))]
            (testing "Should return a query action deserialized (#23201)"
              (is (malli= ExpectedGetQueryActionAPIResponse
                          action))))
          (testing "Should not be allowed to get the action without permission on the model"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 (format "action/%d" action-id))))))))))

(deftest action-model-db-disagree-test
  (let [cross-db-action (fn cross-db-action [model-id other-db-id]
                          {:type        :query
                           :model_id    model-id            ;; model against one-db
                           :database_id other-db-id         ;; action against test-data
                           :name        "cross db action"
                           :dataset_query
                           {:native
                            {:query         "update people
                                             set source = {{source}}
                                             where id = {{id}}",
                             :template-tags {:source {:id           "source",
                                                      :name         "source",
                                                      :display-name "Source",
                                                      :type         "text"},
                                             :id     {:id           "id",
                                                      :name         "id",
                                                      :display-name "Id",
                                                      :type         "number"}}},
                            :database other-db-id
                            :type     "native"}
                           :parameters  [{:id     "id"
                                          :slug   "id"
                                          :type   :number
                                          :target [:variable
                                                   [:template-tag "id"]]}
                                         {:id       "source"
                                          :slug     "source"
                                          :type     :text
                                          :required false
                                          :target   [:variable
                                                     [:template-tag "source"]]}]})]
    (testing "when action's database and model's database disagree"
      (testing "Both dbs are checked for actions enabled at creation"
        (mt/dataset test-data
          (let [test-data-id (mt/id)]
            (mt/dataset time-test-data
              (mt/with-actions-enabled
                (is (not= (mt/id) test-data-id))
                (mt/with-temp [:model/Card model {:type          :model
                                                  :dataset_query (mt/native-query {:query "select * from checkins limit 1"})}]
                  (let [action   (cross-db-action (:id model) test-data-id)
                        response (mt/user-http-request :crowberto :post 400 "action" action)]
                    (testing "Checks both databases for actions enabled"
                      (is (= "Actions are not enabled."
                             response))))))))))
      (testing "When executing, both dbs are checked for enabled"
        (mt/dataset test-data
          (let [test-data-id (mt/id)]
            (mt/with-actions-test-data-and-actions-enabled
              (mt/with-actions [{model-id :id} {:type :model, :dataset_query (mt/mbql-query categories)}
                                {action-on-other-id :action-id} (cross-db-action model-id test-data-id)]
                (is (= "Actions are not enabled."
                       (mt/user-http-request :rasta
                                             :post 400
                                             (format "action/%s/execute" action-on-other-id)
                                             ;; Twitter is the current value so effectively a no-op
                                             {:parameters {:id 1 :source "Twitter"}})))))))
        (testing "When actions are enabled on the other database"
          (mt/dataset test-data
            (let [test-data-id (mt/id)]
              (mt/with-actions-enabled
                (mt/with-temp [:model/Card model {:type          :model
                                                  :dataset_query (mt/native-query {:query "select * from checkins limit 1"})
                                                  :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}]
                  (let [action (cross-db-action (:id model) test-data-id)]
                    (testing "Action creation should succeed when both databases have actions enabled"
                      (is (= "You don't have permissions to do that." (mt/user-http-request :rasta :post 403 "action" action)))
                      (is (=? {:name "cross db action"} (mt/user-http-request :crowberto :post 200 "action" action))))
                    (testing "Action execution should succeed when both databases have actions enabled"
                      (let [response (mt/user-http-request :crowberto :post "action" action)
                            url      (format "action/%s/execute" (:id response))
                            params   {:parameters {:id 1 :source "Twitter"}}]
                        (is (=? "You don't have permissions to do that."
                                (mt/user-http-request :rasta :post 403 url params)))
                        (is (= {:rows-affected 1} (mt/user-http-request :crowberto :post 200 url params)))))))))))))))

(defn- write-query
  "A native write query targeting `db-id`."
  [db-id]
  {:type     "native"
   :database db-id
   :native   {:query "update people set source = 'pwned' where id = 1"}})

(defn- cross-db-native-action
  "A native query action whose declared `:database_id` and whose query's own `:database` disagree."
  [model-id declared-db-id query-db-id]
  {:name          "cross db native action"
   :type          "query"
   :model_id      model-id
   :database_id   declared-db-id
   :dataset_query (write-query query-db-id)
   :parameters    []})

(defn- model-card-def
  "A model Card on the current test database, in `user`'s personal collection."
  [user]
  {:type          :model
   :dataset_query (mt/native-query {:query "select * from checkins limit 1"})
   :collection_id (:id (collection/user->personal-collection (mt/user->id user)))})

(defn- do-with-two-actions-enabled-dbs!
  "Runs `f` with two test databases that both have actions enabled, passing it `[model-db-id query-db-id]`."
  [f]
  (mt/dataset test-data
    (let [query-db-id (mt/id)]
      (mt/with-actions-enabled
        (mt/dataset time-test-data
          (mt/with-actions-enabled
            (let [model-db-id (mt/id)]
              (is (not= model-db-id query-db-id))
              (f model-db-id query-db-id))))))))

(defn- do-with-actions-enabled-on-model-db-only!
  "Runs `f` with two test databases, passing it `[model-db-id other-db-id]`."
  [f]
  (mt/dataset test-data
    (let [other-db-id (mt/id)]                             ;; actions stay DISABLED here
      (mt/dataset time-test-data
        (mt/with-actions-enabled                           ;; enabled only on the model's DB
          (let [model-db-id (mt/id)]
            (is (not= model-db-id other-db-id))
            (f model-db-id other-db-id)))))))

(deftest action-query-db-differs-from-declared-db-test
  (testing "a query action cannot be created against a database other than the one its query targets"
    (mt/dataset test-data
      (let [target-db-id (mt/id)]                          ;; the DB the malicious query really targets; actions OFF here
        (mt/dataset time-test-data
          (mt/with-actions-enabled                         ;; actions enabled only on the model's DB (time-test-data)
            (let [model-db-id (mt/id)]
              (is (not= model-db-id target-db-id))
              (mt/with-temp [:model/Card model {:type          :model
                                                :dataset_query (mt/native-query {:query "select * from checkins limit 1"})}]
                (let [;; declare :database_id as the model's own (enabled) DB to try to pass every enablement gate...
                      ;; ...while the query points at target-db-id, whose actions are disabled.
                      action {:type          :query
                              :model_id      (:id model)
                              :database_id   model-db-id
                              :name          "sneaky cross db action"
                              :dataset_query {:type     "native"
                                              :database target-db-id
                                              :native   {:query "update people set source = 'pwned' where id = 1"}}
                              :parameters    []}]
                  (testing "creating it is refused because actions are disabled on the query's real DB"
                    (is (= "Actions are not enabled."
                           (mt/user-http-request :crowberto :post 400 "action" action)))))))))))))

(deftest action-query-db-differs-from-declared-db-execution-test
  (testing "a query action cannot execute against a database other than the one its query targets"
    (mt/dataset test-data
      (let [target-db-id (mt/id)]                          ;; the DB the query really targets; actions OFF here
        (mt/dataset time-test-data
          (mt/with-actions-enabled                         ;; actions enabled only on the model's DB (time-test-data)
            (let [model-db-id (mt/id)]
              (is (not= model-db-id target-db-id))
              ;; persisted through the model layer rather than the API, because the API now refuses this, see
              ;; action-query-db-differs-from-declared-db-test. This test ensures that an old action created before
              ;; still cannot execute against the query's real DB.
              (mt/with-actions [_model {:type          :model
                                        :dataset_query (mt/native-query {:query "select * from checkins limit 1"})}
                                ;; declare :database_id as the model's (enabled) DB while the query points at
                                ;; target-db-id, whose actions are off
                                {action-id :action-id} {:type          :query
                                                        :database_id   model-db-id
                                                        :name          "sneaky cross db action"
                                                        :dataset_query (write-query target-db-id)
                                                        :parameters    []}]
                (testing "the declared database_id is overwritten with the query's real database on save"
                  (is (=? {:database_id target-db-id}
                          (mt/user-http-request :crowberto :get 200 (format "action/%s" action-id)))))
                (testing "execution is blocked because actions are disabled on the query's real DB"
                  (is (= "Actions are not enabled."
                         (mt/user-http-request :crowberto :post 400
                                               (format "action/%s/execute" action-id)
                                               {:parameters {}}))))))))))))

(deftest action-update-cannot-repoint-database-id-without-the-query-test
  (testing "PUT /api/action/:id with only :database_id leaves a query action pointed at its query's database"
    (do-with-two-actions-enabled-dbs!
     (fn [model-db-id query-db-id]
       (mt/with-model-cleanup [:model/Action]
         (mt/with-temp [:model/Card {model-id :id} (model-card-def :crowberto)]
           (let [created (mt/user-http-request :crowberto :post 200 "action"
                                               (cross-db-native-action model-id model-db-id model-db-id))]
             (is (=? {:database_id model-db-id}
                     created))
             (testing "the declared database_id is re-derived from the existing query, not written through"
               (is (=? {:database_id model-db-id}
                       (mt/user-http-request :crowberto :put 200 (str "action/" (:id created))
                                             {:database_id query-db-id})))
               (is (=? {:database_id model-db-id}
                       (mt/user-http-request :crowberto :get 200 (str "action/" (:id created)))))))))))))

(deftest action-update-checks-actions-enabled-on-query-database-test
  (testing "PUT /api/action/:id checks actions-enabled on the database the updated query targets"
    (do-with-actions-enabled-on-model-db-only!
     (fn [model-db-id query-db-id]
       (mt/with-model-cleanup [:model/Action]
         (mt/with-temp [:model/Card {model-id :id} (model-card-def :crowberto)]
           (let [created (mt/user-http-request :crowberto :post 200 "action"
                                               (cross-db-native-action model-id model-db-id model-db-id))]
             (is (= "Actions are not enabled."
                    (mt/user-http-request :crowberto :put 400 (str "action/" (:id created))
                                          {:dataset_query (write-query query-db-id)}))))))))))

(deftest action-update-cannot-repoint-a-query-action-with-a-blanked-query-test
  (testing "PUT /api/action/:id can't repoint a query action whose query has no database"
    (do-with-actions-enabled-on-model-db-only!
     (fn [model-db-id other-db-id]
       (mt/with-model-cleanup [:model/Action]
         (mt/with-temp [:model/Card {model-id :id} (model-card-def :crowberto)]
           (let [created (mt/user-http-request :crowberto :post 200 "action"
                                               (cross-db-native-action model-id model-db-id model-db-id))
                 url     (str "action/" (:id created))]
             (testing "blanking the query is refused and leaves the action on the database it was created against"
               (is (=? {:specific-errors {:dataset_query some?}}
                       (mt/user-http-request :crowberto :put 400 url {:dataset_query {}}))))
             (testing "a database_id in the body is dropped"
               (is (=? {:database_id model-db-id}
                       (mt/user-http-request :crowberto :put 200 url {:database_id other-db-id}))))
             (is (=? {:database_id model-db-id}
                     (mt/user-http-request :crowberto :get 200 url))))))))))

(deftest unified-action-create-test
  (mt/test-helpers-set-global-values!
    (mt/with-actions-enabled
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-actions-test-data-tables #{"users" "categories"}
          (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query users)}
                            {exiting-implicit-action-id :action-id} {:type :implicit :kind "row/update"}]
            (doseq [initial-action (all-actions-default card-id)]
              (let [update-fn      (fn [m]
                                     (cond-> (assoc m :name "New name")
                                       (= (:type initial-action) "implicit")
                                       (assoc :kind "row/update" :description "A new description")

                                       (= (:type initial-action) "query")
                                       (assoc :dataset_query
                                              (lib/native-query (mt/metadata-provider) "update users set name = 'bar' where id = {{x}}"))))
                    expected-fn    (fn [m]
                                     (-> m
                                         (cond-> (= (:type initial-action) "implicit")
                                           (assoc :database_id (mt/id)
                                                  :parameters (if (= "row/create" (:kind initial-action))
                                                                []
                                                                [{:id "id" :type "number" :special "hello"}])))
                                         (m/update-existing :dataset_query (letfn [(update-template-tags [template-tags]
                                                                                     (update-vals template-tags #(dissoc % :id)))
                                                                                   (update-stage [stage]
                                                                                     (m/update-existing stage :template-tags update-template-tags))
                                                                                   (update-stages [stages]
                                                                                     (mapv update-stage stages))
                                                                                   (update-query [query]
                                                                                     (-> query
                                                                                         mt/obj->json->obj
                                                                                         (dissoc :lib/metadata)
                                                                                         (update :stages update-stages)))]
                                                                             update-query))))
                    updated-action (update-fn initial-action)]
                (testing "Create fails with"
                  (testing "no permission"
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :post 403 "action" initial-action))))
                  (testing "actions disabled"
                    (mt/with-actions-disabled
                      (is (= "Actions are not enabled."
                             (mt/user-http-request :crowberto :post 400 "action" initial-action)))))
                  (testing "an implicit action on a plain card instead of a model"
                    (mt/with-temp [:model/Card {plain-card-id :id} {:dataset_query (mt/mbql-query users)}]
                      (is (= "Actions must be made with models, not cards."
                             (mt/user-http-request :crowberto :post 400 "action" {:name     "implicit on a card"
                                                                                  :type     "implicit"
                                                                                  :kind     "row/create"
                                                                                  :model_id plain-card-id}))))))
                (let [created-action (mt/user-http-request :crowberto :post 200 "action" initial-action)
                      action-path    (str "action/" (:id created-action))]
                  (testing "Create"
                    (testing "works with acceptable params"
                      (is (partial= (expected-fn initial-action) created-action))))
                  (testing "Update"
                    (is (partial= (expected-fn updated-action)
                                  (mt/user-http-request :crowberto :put 200 action-path (update-fn {}))))
                    (testing "Update fails with"
                      (testing "no permission"
                        (is (= "You don't have permissions to do that."
                               (mt/user-http-request :rasta :put 403 action-path (update-fn {})))))
                      (testing "actions disabled"
                        (mt/with-actions-disabled
                          (is (= "Actions are not enabled."
                                 (mt/user-http-request :crowberto :put 400 action-path (update-fn {})))))))
                    (testing "Get"
                      (is (partial= (expected-fn updated-action)
                                    (mt/user-http-request :crowberto :get 200 action-path)))
                      (testing "Should not be possible without permission"
                        (is (= "You don't have permissions to do that."
                               (mt/user-http-request :rasta :get 403 action-path))))
                      (testing "Should still work if actions are disabled"
                        (mt/with-actions-disabled
                          (is (partial= (expected-fn updated-action)
                                        (mt/user-http-request :crowberto :get 200 action-path))))))
                    (testing "Get All"
                      (is (partial= [{:id exiting-implicit-action-id, :type "implicit", :kind "row/update"}
                                     (expected-fn updated-action)]
                                    (mt/user-http-request :crowberto :get 200 (str "action?model-id=" card-id))))
                      (testing "Should not be possible without permission"
                        (is (= "You don't have permissions to do that."
                               (mt/user-http-request :rasta :get 403 (str "action?model-id=" card-id)))))
                      (testing "Should still work if actions are disabled"
                        (mt/with-actions-disabled
                          (is (partial= [{:id exiting-implicit-action-id, :type "implicit", :kind "row/update"}
                                         (expected-fn updated-action)]
                                        (mt/user-http-request :crowberto :get 200 (str "action?model-id=" card-id))))))))
                  (testing "Delete"
                    (testing "Should not be possible without permission"
                      (is (= "You don't have permissions to do that."
                             (mt/user-http-request :rasta :delete 403 action-path))))
                    (is (nil? (mt/user-http-request :crowberto :delete 204 action-path)))
                    (is (= "Not found." (mt/user-http-request :crowberto :get 404 action-path)))))))))))))

(deftest implicit-actions-on-non-raw-model-test
  (testing "Implicit actions are not supported on models that have clauses (aggregation, sort, breakout, ...)"
    (mt/with-actions-enabled
      (mt/with-temp [:model/Card {model-id :id} {:dataset_query (mt/mbql-query users {:aggregation [[:count]]})
                                                 :type          :model}]
        (is (= "Implicit actions are not supported for models with clauses."
               (mt/user-http-request :crowberto :post 400 "action"
                                     {:name       "Implicit example"
                                      :type       "implicit"
                                      :model_id   model-id
                                      :kind       "row/create"
                                      :parameters [{:type "number", :id "nonexistent" :special "shouldbeignored"}
                                                   {:type "number", :id "id" :special "hello"}]})))))))

(deftest snowplow-test
  (snowplow-test/with-fake-snowplow-collector
    (mt/with-actions-enabled
      (testing "Should send a snowplow event when"
        (mt/with-temp
          [:model/Card {card-id :id} {:type :model :dataset_query (mt/mbql-query users)}]
          (doseq [{:keys [type parameters] :as action} (all-actions-default card-id)]
            (let [new-action (mt/user-http-request :crowberto :post 200 "action" action)]
              (testing (format "adding an action of type %s" type)
                (is (=? {:user-id (str (mt/user->id :crowberto))
                         :data    {"action_id"      (:id new-action)
                                   "event"          "action_created"
                                   "num_parameters" (count parameters)
                                   "type"           type}}
                        (last (snowplow-test/pop-event-data-and-user-id!)))))
              (testing (format "update an action of type %s" type)
                (let [updated-action (mt/user-http-request :crowberto :put 200 (str "action/" (:id new-action)) {:name "new name"})]
                  (is (=? {:user-id (str (mt/user->id :crowberto))
                           :data    {"action_id"      (:id updated-action)
                                     "event"          "action_updated"
                                     "type"           type}}
                          (last (snowplow-test/pop-event-data-and-user-id!))))))
              (testing (format "delete an action of type %s" type)
                (mt/user-http-request :crowberto :delete 204 (str "action/" (:id new-action)))
                (is (=? {:user-id (str (mt/user->id :crowberto))
                         :data    {"action_id"      (:id new-action)
                                   "event"          "action_deleted"
                                   "type"           type}}
                        (last (snowplow-test/pop-event-data-and-user-id!))))))))))))

(deftest action-parameters-test
  (mt/with-actions-enabled
    (mt/with-temp [:model/Card {card-id :id} {:type          :model
                                              :dataset_query (mt/mbql-query venues)}]
      (mt/with-model-cleanup [:model/Action]
        (let [initial-action {:name          "Query example"
                              :type          "query"
                              :model_id      card-id
                              :database_id   (mt/id)
                              :dataset_query (update (mt/native-query {:query "update venues set name = 'foo' where id = {{x}}"})
                                                     :type name)
                              :parameters    [{:id "x" :type "number"}]}
              _              (mt/user-http-request :crowberto :post 200 "action" initial-action)]
          (testing "Validate POST"
            (testing "Required fields"
              (is (=? {:errors {:name "string"},
                       :specific-errors {:name ["missing required key, received: nil"]}}
                      (mt/user-http-request :crowberto :post 400 "action" {:type "query"})))
              (is (= "An implicit action needs a table."
                     (mt/user-http-request :crowberto :post 400 "action" {:type "implicit" :name "test"}))))))))))

(deftest model-actions-cannot-be-archived-test
  (testing "a model's action can't be archived, only deleted"
    (mt/with-actions-enabled
      (mt/with-actions-test-data-tables #{"users"}
        (mt/with-actions [{:keys [action-id]} {:type :query}]
          (let [path (str "action/" action-id)]
            (is (= "A model's action can't be archived. Delete it instead."
                   (mt/user-http-request :crowberto :put 400 path {:archived true})))
            (is (false? (t2/select-one-fn :archived :model/Action :id action-id)))
            (mt/user-http-request :crowberto :delete 204 path)
            (is (not (t2/exists? :model/Action :id action-id)))))))))

(deftest only-admins-write-model-actions-test
  (testing "only admins can create, update, or delete an action of a model, whatever their permissions on the model"
    (mt/with-actions-enabled
      (mt/with-actions-test-data-tables #{"users"}
        (mt/with-model-cleanup [:model/Action]
          (mt/with-temp [:model/Card {model-id :id}
                         {:type          :model
                          :dataset_query (mt/mbql-query users)
                          :collection_id (:id (collection/user->personal-collection (mt/user->id :rasta)))}]
            (let [native-action   {:name          "native example"
                                   :type          "query"
                                   :model_id      model-id
                                   :database_id   (mt/id)
                                   :dataset_query (lib/native-query (mt/metadata-provider)
                                                                    "update users set name = 'foo' where id = {{x}}")
                                   :parameters    [{:id "x" :type "number"}]}
                  implicit-action {:name       "implicit example"
                                   :type       "implicit"
                                   :model_id   model-id
                                   :kind       "row/create"
                                   :parameters [{:id "id" :type "number"}]}]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "action" native-action)))
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "action" implicit-action)))
              (let [path (str "action/" (:id (mt/user-http-request :crowberto :post 200 "action" native-action)))]
                (is (=? {:can_write false} (mt/user-http-request :rasta :get 200 path)))
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :put 403 path {:name "Renamed"})))
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :delete 403 path)))
                (is (=? {:name "Renamed"} (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})))
                (mt/user-http-request :crowberto :delete 204 path)))))))))

(defn- model-less-query-action
  "A POST body for a query action on the categories table with no model, in the Collection with `collection-id`."
  [collection-id]
  {:name          "Rename Category"
   :type          "query"
   :collection_id collection-id
   :dataset_query {:database (mt/id)
                   :type     "native"
                   :native   {:query         "UPDATE categories SET name = {{name}} WHERE id = {{id}}"
                              :template-tags {"id"   {:name "id" :display-name "ID" :type "number" :required true}
                                              "name" {:name "name" :display-name "Name" :type "text" :required true}}}}
   :parameters    [{:id "id" :slug "id" :type "number" :target [:variable [:template-tag "id"]]}
                   {:id "name" :slug "name" :type "text" :target [:variable [:template-tag "name"]]}]})

(defn- data-actions-root
  "The data actions root Collection, for granting permissions on it."
  []
  (assoc collection/root-collection :namespace (name collection/data-actions-ns)))

(deftest action-without-model-test
  (testing "a query action without a model can be created, moved between data actions collections, and executed"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Collection {coll-id :id}  {:namespace "data-actions"}
                       :model/Collection {other-id :id} {:namespace "data-actions"}]
          (let [created (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action coll-id))
                path    (str "action/" (:id created))]
            (is (=? {:model_id nil :collection_id coll-id :database_id (mt/id)} created))
            (is (=? {:name "Renamed" :model_id nil :collection_id other-id}
                    (mt/user-http-request :crowberto :put 200 path {:name "Renamed" :collection_id other-id})))
            (is (=? {:name "Renamed" :model_id nil :collection_id nil}
                    (mt/user-http-request :crowberto :put 200 path {:collection_id nil})))
            (is (=? {:rows-affected 1}
                    (mt/user-http-request :crowberto :post 200 (str path "/execute")
                                          {:parameters {:id 1 :name "Renamed Category"}})))
            (is (= "Renamed Category"
                   (-> (mt/run-mbql-query categories {:fields [$name] :filter [:= $id 1]})
                       mt/rows
                       ffirst)))))))))

(deftest query-action-database-is-its-query-database-test
  (testing "a query action's database is always its query's: a database_id in a create or update body is dropped"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Database {other-db-id :id} {}]
          (let [created (mt/user-http-request :crowberto :post 200 "action"
                                              (assoc (model-less-query-action nil) :database_id other-db-id))
                path    (str "action/" (:id created))]
            (is (=? {:database_id (mt/id)} created))
            (is (=? {:database_id (mt/id)}
                    (mt/user-http-request :crowberto :put 200 path {:database_id other-db-id})))
            (is (= (mt/id) (t2/select-one-fn :database_id :model/QueryAction :action_id (:id created)))))))))
  (testing "a query action needs a query"
    (mt/with-actions-test-data-and-actions-enabled
      (is (=? {:specific-errors {:dataset_query some?}}
              (mt/user-http-request :crowberto :post 400 "action"
                                    (dissoc (model-less-query-action nil) :dataset_query))))
      (testing "that is not empty"
        (mt/with-model-cleanup [:model/Action]
          (is (=? {:specific-errors {:dataset_query some?}}
                  (mt/user-http-request :crowberto :post 400 "action"
                                        (assoc (model-less-query-action nil) :dataset_query {})))))))))

(deftest query-action-update-needs-real-query-test
  (testing "PUT /api/action/:id refuses an empty query, takes a native one, and edits an action whose stored query is empty"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (let [{id :id} (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
              path     (str "action/" id)]
          (is (=? {:specific-errors {:dataset_query some?}}
                  (mt/user-http-request :crowberto :put 400 path {:dataset_query {}})))
          (is (some? (mt/user-http-request :crowberto :put 200 path
                                           {:dataset_query {:database (mt/id)
                                                            :type     "native"
                                                            :native   {:query "UPDATE categories SET name = 'x' WHERE id = 1"}}})))
          (t2/query-one {:update (t2/table-name :model/QueryAction) :set {:dataset_query "{}"} :where [:= :action_id id]})
          (is (some? (mt/user-http-request :crowberto :get 200 path)))
          (is (=? {:name "Renamed"}
                  (mt/user-http-request :crowberto :put 200 path {:name "Renamed"}))))))))

(defn- table-query
  "A query of the test Table `table-key`."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(deftest implicit-action-without-model-test
  (testing "an implicit action without a model writes to its table, and a reader of its collection who can query the table runs and prefills it"
    (mt/with-actions-test-data-tables #{"categories" "venues"}
      (mt/with-actions-test-data-and-actions-enabled
        (perms.test-util/with-restored-perms!
          (mt/with-model-cleanup [:model/Action]
            (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
              (let [create!  (fn [kind]
                               (mt/user-http-request :crowberto :post 200 "action"
                                                     {:name "Table action" :type "implicit" :kind kind
                                                      :table_id (mt/id :categories) :collection_id coll-id}))
                    update   (create! "row/update")
                    path     (str "action/" (:id update))]
                (is (=? {:model_id    nil
                         :table_id    (mt/id :categories)
                         :database_id (mt/id)
                         :parameters  [{:id "id"} {:id "name"}]}
                        update))
                (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
                (mt/with-no-data-perms-for-all-users!
                  (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
                  (testing "prefilling reads the row as the user, so without query access to the table it fills in nothing"
                    (is (= {} (mt/user-http-request :rasta :post 200 (str path "/execute/values") {:parameters {"id" 1}}))))
                  (data-perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/create-queries :query-builder)
                  (is (= {:id 1 :name "African"}
                         (mt/user-http-request :rasta :post 200 (str path "/execute/values") {:parameters {"id" 1}})))
                  (is (=? {:rows-updated 1}
                          (mt/user-http-request :rasta :post 200 (str path "/execute")
                                                {:parameters {:id 1 :name "Renamed Category"}}))))
                (is (= {:id 1 :name "Renamed Category"}
                       (mt/user-http-request :crowberto :post 200 (str path "/execute/values") {:parameters {"id" 1}})))
                (testing "its table can be changed"
                  (is (=? {:table_id (mt/id :venues)}
                          (mt/user-http-request :crowberto :put 200 path {:table_id (mt/id :venues)}))))))))))))

(deftest implicit-insert-returns-only-action-columns-test
  (testing "the row an implicit insert returns has only the primary key and the columns the action has fields for, so no sensitive column"
    (mt/with-actions-test-data-tables #{"venues" "categories"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type "sensitive"}
          (mt/with-model-cleanup [:model/Action]
            (let [{action-id :id}       (mt/user-http-request :crowberto :post 200 "action"
                                                              {:name "Add venue" :type "implicit" :kind "row/create"
                                                               :table_id (mt/id :venues)})
                  {:keys [created-row]} (mt/user-http-request :crowberto :post 200 (str "action/" action-id "/execute")
                                                              {:parameters {:name "Bird" :category_id 1}})
                  columns               (set (map (comp u/lower-case-en name) (keys created-row)))]
              (is (contains? columns "id"))
              (is (contains? columns "name"))
              (is (not (contains? columns "price"))))))))))

(deftest only-admins-write-actions-without-model-test
  (testing "only admins can create or update an action without a model, whatever their permissions on its collection"
    (mt/with-actions-test-data-and-actions-enabled
      (perms.test-util/with-restored-perms!
        (mt/with-model-cleanup [:model/Action]
          (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
            (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
            (perms/grant-collection-readwrite-permissions! (perms/all-users-group) (data-actions-root))
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "action" (model-less-query-action coll-id))))
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "action" (model-less-query-action nil))))
            (let [path (str "action/" (:id (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action coll-id))))]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :put 403 path {:collection_id nil})))
              (is (=? {:collection_id coll-id} (mt/user-http-request :rasta :get 200 path))))))))))

(deftest list-actions-without-model-test
  (testing "the action list includes actions without a model, filtered by data actions collection permissions"
    (mt/with-actions-test-data-and-actions-enabled
      (perms.test-util/with-restored-perms!
        (mt/with-model-cleanup [:model/Action]
          (mt/with-temp [:model/Collection {visible-coll-id :id} {:namespace "data-actions"}
                         :model/Collection {locked-id :id}       {:namespace "data-actions"}]
            (perms/grant-collection-read-permissions! (perms/all-users-group) visible-coll-id)
            (let [visible    (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action visible-coll-id))
                  hidden     (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action locked-id))
                  at-root    (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
                  listed-ids (fn [user] (set (map :id (mt/user-http-request user :get 200 "action"))))]
              (is (set/subset? #{(:id visible) (:id hidden) (:id at-root)} (listed-ids :crowberto)))
              (is (contains? (listed-ids :rasta) (:id visible)))
              (is (not-any? #{(:id hidden) (:id at-root)} (listed-ids :rasta)))
              (testing "with read permission on the data actions root"
                (perms/grant-collection-read-permissions! (perms/all-users-group) (data-actions-root))
                (is (contains? (listed-ids :rasta) (:id at-root)))))))))))

(deftest list-archived-actions-test
  (testing "GET /api/action?archived=true lists archived actions instead of unarchived ones"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (let [active     (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
              archived   (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
              _          (mt/user-http-request :crowberto :put 200 (str "action/" (:id archived)) {:archived true})
              listed-ids (fn [& params] (set (map :id (apply mt/user-http-request :crowberto :get 200 "action" params))))]
          (is (contains? (listed-ids) (:id active)))
          (is (not (contains? (listed-ids) (:id archived))))
          (is (contains? (listed-ids :archived true) (:id archived)))
          (is (not (contains? (listed-ids :archived true) (:id active))))
          (testing "actions in an archived data actions folder are listed as archived"
            (mt/with-temp [:model/Collection {folder-id :id} {:namespace "data-actions"}]
              (let [in-folder (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action folder-id))]
                (mt/user-http-request :crowberto :put 200 (str "collection/" folder-id) {:archived true})
                (is (contains? (listed-ids :archived true) (:id in-folder)))
                (is (not (contains? (listed-ids) (:id in-folder))))))))))))

(deftest list-actions-by-type-test
  (testing "GET /api/action?type= returns only actions of that type, alone or combined with model-id"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-actions [{model-id :id}           {:type :model :dataset_query (mt/mbql-query categories)}
                          {query-id :action-id}    {}
                          {implicit-id :action-id} {:type :implicit :kind "row/update"}]
          (let [model-less (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
                list-ids   (fn [& params]
                             (set (map :id (apply mt/user-http-request :crowberto :get 200 "action" params))))]
            (testing "type=query includes query actions, and no implicit actions"
              (let [ids (list-ids :type "query")]
                (is (set/subset? #{query-id (:id model-less)} ids))
                (is (not (contains? ids implicit-id)))
                (is (= #{"query"}
                       (set (map :type (mt/user-http-request :crowberto :get 200 "action" :type "query")))))))
            (testing "type=implicit returns only implicit actions"
              (let [ids (list-ids :type "implicit")]
                (is (contains? ids implicit-id))
                (is (not-any? #{query-id (:id model-less)} ids))))
            (testing "type combines with model-id"
              (is (= #{query-id} (list-ids :model-id model-id :type "query")))
              (is (= #{implicit-id} (list-ids :model-id model-id :type "implicit")))
              (is (= #{query-id implicit-id} (list-ids :model-id model-id))))
            (testing "a model-less query action is returned with its creator"
              (is (=? {:id      (:id model-less)
                       :creator {:id (mt/user->id :crowberto)}}
                      (m/find-first #(= (:id model-less) (:id %))
                                    (mt/user-http-request :crowberto :get 200 "action" :type "query")))))
            (testing "an unknown type is rejected"
              (mt/user-http-request :crowberto :get 400 "action" :type "http"))))))))

(deftest action-can-write-test
  (testing "GET /api/action and GET /api/action/:id hydrate :can_write from the action's collection"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
          (let [action-id (:id (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action coll-id)))
                listed    (fn [user]
                            (m/find-first #(= action-id (:id %))
                                          (mt/user-http-request user :get 200 "action" :type "query")))]
            (testing "a user who can write the collection"
              (is (=? {:can_write true} (listed :crowberto)))
              (is (=? {:can_write true} (mt/user-http-request :crowberto :get 200 (str "action/" action-id)))))
            (testing "a user who can only read the collection"
              (is (=? {:can_write false} (listed :rasta)))
              (is (=? {:can_write false} (mt/user-http-request :rasta :get 200 (str "action/" action-id)))))))))))

(deftest attached-action-keeps-model-collection-test
  (testing "an action with a model can't be moved out of the model's collection"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-temp [:model/Collection {coll-id :id}  {}
                     :model/Collection {other-id :id} {}]
        (mt/with-actions [_                   {:type :model :dataset_query (table-query :categories) :collection_id coll-id}
                          {:keys [action-id]} {:public_uuid nil :made_public_by_id nil}]
          (let [model-collection (t2/select-one-fn :collection_id :model/Action :id action-id)]
            (is (= "A model's action goes in the model's collection."
                   (mt/user-http-request :crowberto :put 400 (str "action/" action-id) {:collection_id other-id})))
            (is (= model-collection (t2/select-one-fn :collection_id :model/Action :id action-id)))
            (testing "sending the collection it already has is fine"
              (is (=? {:collection_id model-collection}
                      (mt/user-http-request :crowberto :put 200 (str "action/" action-id)
                                            {:collection_id model-collection}))))))))))

(deftest action-without-model-collection-guards-test
  (testing "an action without a model can only go in the data actions root or an existing, unarchived data actions collection"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Collection {coll-id :id}     {:namespace "data-actions"}
                       :model/Collection {default-id :id}  {}
                       :model/Collection {snippets-id :id} {:namespace "snippets"}
                       :model/Collection {archived-id :id} {:namespace "data-actions" :archived true}]
          (is (re-find #"can only go in Collections in the"
                       (str (mt/user-http-request :crowberto :post 400 "action" (model-less-query-action snippets-id)))))
          (is (re-find #"can only go in a data actions or data app collection"
                       (str (mt/user-http-request :crowberto :post 400 "action" (model-less-query-action default-id)))))
          (is (= "Not found."
                 (mt/user-http-request :crowberto :post 404 "action" (model-less-query-action Integer/MAX_VALUE))))
          (let [path (str "action/" (:id (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action coll-id))))]
            (mt/user-http-request :crowberto :put 400 path {:collection_id archived-id})
            (mt/user-http-request :crowberto :put 400 path {:collection_id default-id})
            (is (= coll-id (:collection_id (mt/user-http-request :crowberto :get 200 path))))))))))

(deftest implicit-action-without-model-needs-single-pk-table-test
  (testing "the API refuses an implicit action without a model on a table without exactly one usable primary key"
    (mt/with-temp [:model/Database {db-id :id}           {:engine :h2}
                   :model/Table {no-pk-id :id}        {:db_id db-id :name "NO_PK"}
                   :model/Field _                      {:table_id no-pk-id :name "name" :base_type :type/Text}
                   :model/Table {composite-pk-id :id} {:db_id db-id :name "COMPOSITE_PK"}
                   :model/Field _                      {:table_id composite-pk-id :name "a" :base_type :type/Integer
                                                        :semantic_type :type/PK}
                   :model/Field _                      {:table_id composite-pk-id :name "b" :base_type :type/Integer
                                                        :semantic_type :type/PK}
                   :model/Table {sensitive-pk-id :id} {:db_id db-id :name "SENSITIVE_PK"}
                   :model/Field _                      {:table_id sensitive-pk-id :name "id" :base_type :type/Integer
                                                        :semantic_type :type/PK :visibility_type :sensitive}]
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-model-cleanup [:model/Action]
          (let [{action-id :id} (mt/user-http-request :crowberto :post 200 "action"
                                                      {:name "Good" :type "implicit" :kind "row/create"
                                                       :table_id (mt/id :categories)})]
            (doseq [[description table-id] {"no primary key"        no-pk-id
                                            "a composite one"       composite-pk-id
                                            "only a sensitive one"  sensitive-pk-id}]
              (testing description
                (is (= "An implicit action needs a table with exactly one primary key."
                       (mt/user-http-request :crowberto :post 400 "action"
                                             {:name "Bad" :type "implicit" :kind "row/create"
                                              :table_id table-id})))
                (is (= "An implicit action needs a table with exactly one primary key."
                       (mt/user-http-request :crowberto :put 400 (str "action/" action-id)
                                             {:table_id table-id})))))))))))

(deftest implicit-action-of-model-on-native-question-checks-actions-enabled-test
  (testing "an implicit action of a model built on a native question is refused while actions are off on its database"
    (mt/with-actions-test-data
      (mt/with-model-cleanup [:model/Action]
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {question-id :id} {:dataset_query (lib/native-query mp "SELECT * FROM categories")}
                         :model/Card {model-id :id}    {:type          :model
                                                        :dataset_query (lib/query mp (lib.metadata/card mp question-id))}]
            (is (= "Actions are not enabled."
                   (mt/user-http-request :crowberto :post 400 "action"
                                         {:name "Add" :type "implicit" :kind "row/create"
                                          :model_id model-id})))))))))

(deftest action-with-missing-model-test
  (testing "creating an action on a model that does not exist is a 404"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (is (= "Not found."
               (mt/user-http-request :crowberto :post 404 "action"
                                     (assoc (model-less-query-action nil) :model_id Integer/MAX_VALUE))))))))

(deftest action-model-cannot-change-test
  (testing "an action's model is set on create and can't be changed, added or removed"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-actions [{model-id :id}      {:type :model :dataset_query (table-query :categories)}
                          {:keys [action-id]} {:type :query}]
          (let [model-less (str "action/" (:id (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))))
                of-model   (str "action/" action-id)]
            (is (= "An action's model can't be changed."
                   (mt/user-http-request :crowberto :put 400 model-less {:model_id model-id})))
            (is (= "An action's model can't be changed."
                   (mt/user-http-request :crowberto :put 400 of-model {:model_id nil})))
            (is (=? {:model_id nil} (mt/user-http-request :crowberto :get 200 model-less)))
            (is (=? {:model_id model-id} (mt/user-http-request :crowberto :get 200 of-model)))
            (testing "sending the model it already has is fine"
              (is (=? {:name "Same model"}
                      (mt/user-http-request :crowberto :put 200 of-model {:name "Same model" :model_id model-id}))))))))))

(deftest archiving-directly-test
  (testing "archiving an action through the API marks it as archived directly, and unarchiving clears that"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (let [action-id (:id (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil)))
              state     #((juxt :archived :archived_directly) (t2/select-one :model/Action :id action-id))]
          (mt/user-http-request :crowberto :put 200 (str "action/" action-id) {:archived true})
          (is (= [true true] (state)))
          (mt/user-http-request :crowberto :put 200 (str "action/" action-id) {:archived false})
          (is (= [false false] (state))))))))

(deftest server-populated-columns-not-writable-test
  (testing "creating or updating an action ignores the columns the server populates"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll-id)
          (let [spoofed {:creator_id        (mt/user->id :rasta)
                         :made_public_by_id (mt/user->id :rasta)
                         :public_uuid       (str (random-uuid))}
                stored  #(t2/select-one [:model/Action :creator_id :made_public_by_id :public_uuid] :id %)
                created (mt/user-http-request :crowberto :post 200 "action"
                                              (merge (model-less-query-action coll-id) spoofed))]
            (is (= {:creator_id (mt/user->id :crowberto) :made_public_by_id nil :public_uuid nil}
                   (into {} (stored (:id created)))))
            (mt/user-http-request :crowberto :put 200 (str "action/" (:id created)) (assoc spoofed :name "Renamed"))
            (is (= {:creator_id (mt/user->id :crowberto) :made_public_by_id nil :public_uuid nil}
                   (into {} (stored (:id created)))))))))))

(deftest update-checks-actions-enabled-test
  (testing "while actions are disabled on its database, a query action's query can't change but the rest of it can"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-model-cleanup [:model/Action]
        (let [created (mt/user-http-request :crowberto :post 200 "action" (model-less-query-action nil))
              path    (str "action/" (:id created))]
          (mt/with-actions-disabled
            (testing "changing the query is refused"
              (is (= "Actions are not enabled."
                     (mt/user-http-request :crowberto :put 400 path
                                           {:dataset_query (:dataset_query created)}))))
            (testing "renaming, settings and archiving are allowed"
              (is (=? {:name "Renamed"}
                      (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})))
              (is (=? {:visualization_settings {:successMessage "Done"}}
                      (mt/user-http-request :crowberto :put 200 path
                                            {:visualization_settings {:successMessage "Done"}})))
              (mt/user-http-request :crowberto :put 200 path {:archived true})
              (is (true? (t2/select-one-fn :archived :model/Action :id (:id created)))))))))))

(deftest remap-parameter-keys-test
  (testing "remap-parameter-keys translates incoming parameter keys to the destination parameter's :id"
    (let [action {:parameters [{:id "d800e41d-edde-49cb-b63b-2386aba34334"
                                :slug "id"
                                :name "ID"}
                               {:id "58c9e1ca-2f3a-4e57-96d9-2507c21a9a4b"
                                :slug "discount"
                                :name "Discount"}]}]
      (testing "slug-keyed input is remapped to :id"
        (is (= {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                "58c9e1ca-2f3a-4e57-96d9-2507c21a9a4b" 0.1}
               (#'api.action/remap-parameter-keys action
                                                  {"id" 1 "discount" 0.1}))))
      (testing "already-:id-keyed input is passed through unchanged"
        (is (= {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                "58c9e1ca-2f3a-4e57-96d9-2507c21a9a4b" 0.1}
               (#'api.action/remap-parameter-keys
                action
                {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                 "58c9e1ca-2f3a-4e57-96d9-2507c21a9a4b" 0.1}))))
      (testing "display-name keys (`:name`) are NOT accepted — they pass through unchanged"
        (is (= {"ID" 1 "Discount" 0.1}
               (#'api.action/remap-parameter-keys action
                                                  {"ID" 1 "Discount" 0.1}))))
      (testing "unknown keys pass through unchanged so downstream validation still fires"
        (is (= {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                "bogus" 42}
               (#'api.action/remap-parameter-keys action
                                                  {"id" 1 "bogus" 42}))))
      (testing "a mix of :id and :slug keys resolve together"
        (is (= {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                "58c9e1ca-2f3a-4e57-96d9-2507c21a9a4b" 0.1}
               (#'api.action/remap-parameter-keys
                action
                {"d800e41d-edde-49cb-b63b-2386aba34334" 1
                 "discount" 0.1}))))
      (testing "empty parameters map → empty result"
        (is (= {}
               (#'api.action/remap-parameter-keys action {}))))
      (testing "implicit-action style (no :slug) — :id-keyed input still passes through"
        (let [implicit-action {:parameters [{:id "name" :name "Name"}
                                            {:id "email" :name "Email"}]}]
          (is (= {"name" "Foo" "email" "foo@bar.com"}
                 (#'api.action/remap-parameter-keys
                  implicit-action
                  {"name" "Foo" "email" "foo@bar.com"}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            PUBLIC SHARING ENDPOINTS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private unshared-action-opts
  {:public_uuid       nil
   :made_public_by_id nil})

(defn- shared-action-opts []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)})

(deftest fetch-public-actions-test
  (testing "GET /api/action/public"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [action-opts (assoc (shared-action-opts) :name "Test action")]
        (mt/with-actions [{:keys [action-id model-id]} action-opts]
          (testing "Test that it requires superuser"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :get 403 "action/public"))))
          (testing "Test that superusers can fetch a list of publicly-accessible actions"
            (is (= [{:name "Test action" :id action-id :public_uuid (:public_uuid action-opts) :model_id model-id}]
                   (filter #(= (:id %) action-id) (mt/user-http-request :crowberto :get 200 "action/public"))))))
        (testing "We cannot fetch an archived action"
          (mt/with-actions [{} (assoc action-opts :archived true)]
            (is (= []
                   (mt/user-http-request :crowberto :get 200 "action/public")))))))))

(deftest share-action-test
  (testing "POST /api/action/:id/public_link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-actions-enabled
        (mt/with-non-admin-groups-no-root-collection-perms
          (testing "We can share an action"
            (mt/with-actions [{:keys [action-id]} unshared-action-opts]
              (let [uuid (:uuid (mt/user-http-request :crowberto :post 200
                                                      (format "action/%d/public_link" action-id)))]
                (is (t2/exists? :model/Action :id action-id, :public_uuid uuid))
                (testing "Test that if an Action has already been shared we reuse the existing UUID"
                  (is (= uuid
                         (:uuid (mt/user-http-request :crowberto :post 200
                                                      (format "action/%d/public_link" action-id)))))))))
          (testing "We cannot share an archived action"
            (mt/with-actions [{:keys [action-id]} (assoc unshared-action-opts :archived true)]
              (is (= "Not found."
                     (mt/user-http-request :crowberto :post 404
                                           (format "action/%d/public_link" action-id))))))
          (mt/with-actions [{:keys [action-id]} {}]
            (testing "We *cannot* share a Action if the setting is disabled"
              (mt/with-temporary-setting-values [enable-public-sharing false]
                (is (= "Public sharing is not enabled."
                       (mt/user-http-request :crowberto :post 400 (format "action/%d/public_link" action-id))))))
            (testing "We *cannot* share an action if actions are disabled"
              (mt/with-actions-disabled
                (is (= "Actions are not enabled."
                       (mt/user-http-request :crowberto :post 400 (format "action/%d/public_link" action-id))))))
            (testing "We get a 404 if the Action doesn't exist"
              (is (= "Not found."
                     (mt/user-http-request :crowberto :post 404 (format "action/%d/public_link" Integer/MAX_VALUE)))))))
        (testing "We *cannot* share an action if we aren't admins"
          (mt/with-actions [{:keys [action-id]} unshared-action-opts]
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 (format "action/%d/public_link" action-id))))))))))

(deftest disable-sharing-action-test
  (testing "DELETE /api/action/:id/public_link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-actions-enabled
        (let [action-opts (shared-action-opts)]
          (mt/with-actions [{:keys [action-id]} action-opts]
            (testing "We can unshare an action even when actions are disabled"
              (mt/with-actions-disabled
                (mt/user-http-request :crowberto :delete 204 (format "action/%d/public_link" action-id)))
              (is (= false
                     (t2/exists? :model/Action :id action-id, :public_uuid (:public_uuid action-opts)))))))
        (testing "Test that we cannot unshare an action if it's archived"
          (let [action-opts (merge {:archived true} (shared-action-opts))]
            (mt/with-actions [{:keys [action-id]} action-opts]
              (is (= "Not found."
                     (mt/user-http-request :crowberto :delete 404 (format "action/%d/public_link" action-id)))))))
        (testing "Test that we *cannot* unshare a action if we are not admins"
          (let [action-opts (shared-action-opts)]
            (mt/with-actions [{:keys [action-id]} action-opts]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :delete 403 (format "action/%d/public_link" action-id)))))))
        (testing "Test that we get a 404 if Action isn't shared"
          (mt/with-actions [{:keys [action-id]} unshared-action-opts]
            (is (= "Not found."
                   (mt/user-http-request :crowberto :delete 404 (format "action/%d/public_link" action-id))))))
        (testing "Test that we get a 404 if Action doesn't exist"
          (is (= "Not found."
                 (mt/user-http-request :crowberto :delete 404 (format "action/%d/public_link" Integer/MAX_VALUE)))))))))

(deftest execute-action-test
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-actions [{:keys [action-id]} unshared-action-opts]
      (testing "Action execution"
        (snowplow-test/with-fake-snowplow-collector
          (is (=? {:rows-affected 1}
                  (mt/user-http-request :crowberto
                                        :post 200
                                        (format "action/%s/execute" action-id)
                                        {:parameters {:id 1 :name "European"}})))
          (testing "send a snowplow event"
            (is (= {:data {"action_id" action-id
                           "event"     "action_executed"
                           "source"    "model_detail"
                           "type"      "query"}
                    :user-id (str (mt/user->id :crowberto))}
                   (last (snowplow-test/pop-event-data-and-user-id!))))))))))

(deftest execute-action-test-2
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-actions [{:keys [action-id]} (assoc unshared-action-opts :archived true)]
      (testing "Check that we get a 404 if the action is archived"
        (is (= "Not found."
               (mt/user-http-request :crowberto
                                     :post 404
                                     (format "action/%s/execute" action-id)
                                     {:parameters {:id 1 :name "European"}})))))))

(deftest execute-action-by-entity-id-test
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-actions [{:keys [action-id]} unshared-action-opts]
      (let [entity-id (t2/select-one-fn :entity_id :model/Action :id action-id)]
        (testing "Action can be executed by entity_id"
          (is (=? {:rows-affected 1}
                  (mt/user-http-request :crowberto
                                        :post 200
                                        (format "action/%s/execute" entity-id)
                                        {:parameters {:id 1 :name "European"}}))))
        (testing "Unknown entity_id returns 404"
          (is (= "Not found."
                 (mt/user-http-request :crowberto
                                       :post 404
                                       (format "action/%s/execute"
                                               "AAAAAAAAAAAAAAAAAAAAA")
                                       {:parameters {:id 1 :name "European"}}))))))))

(deftest execute-adhoc-action-test
  (mt/with-actions-test-data-and-actions-enabled
    (let [action-count (t2/count :model/Action)
          implicit     {:name "Rename" :type "implicit" :kind "row/update" :table_id (mt/id :categories)}
          query        {:name          "Rename"
                        :type          "query"
                        :dataset_query (mt/native-query {:query         "UPDATE categories SET name = {{name}} WHERE id = 1"
                                                         :template-tags {"name" {:id           "name"
                                                                                 :name         "name"
                                                                                 :display-name "Name"
                                                                                 :type         "text"}}})
                        :parameters    [{:id "name" :slug "name" :type "string/="
                                         :target [:variable [:template-tag "name"]]}]}]
      (testing "a superuser runs an ad-hoc implicit action"
        (is (=? {:rows-updated some?}
                (mt/user-http-request :crowberto :post 200 "action/execute"
                                      {:action implicit :parameters {:id 1 :name "European"}}))))
      (testing "a superuser runs an ad-hoc query action"
        (is (=? {:rows-affected 1}
                (mt/user-http-request :crowberto :post 200 "action/execute"
                                      {:action query :parameters {:name "European"}}))))
      (testing "nobody else does"
        (mt/user-http-request :rasta :post 403 "action/execute" {:action implicit :parameters {:id 1 :name "European"}}))
      (testing "nothing is saved"
        (is (= action-count (t2/count :model/Action)))))))

(deftest execute-action-test-3
  (mt/with-actions-test-data-and-actions-enabled
    (mt/with-actions [{:keys [action-id]} unshared-action-opts]
      (let [nonexistent-id (inc (t2/select-one-pk :model/Action {:order-by [[:id :desc]]}))]
        (testing "Check that we get a 404 if the action doesn't exist"
          (is (= "Not found."
                 (mt/user-http-request :crowberto
                                       :post 404
                                       (format "action/%s/execute" nonexistent-id)
                                       {:parameters {:id 1 :name "European"}})))))
      (testing "Check that we get a 400 if actions are disabled for the database."
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-actions false}}
          (is (= "Actions are not enabled."
                 (mt/user-http-request :crowberto
                                       :post 400
                                       (format "action/%s/execute" action-id)
                                       {:parameters {:id 1 :name "European"}}))))))))

(deftest execute-action-permission-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query categories)
                           :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}
                        {query-action-id :action-id}  (assoc unshared-action-opts :type :query)
                        {implicit-action-id :action-id} (assoc unshared-action-opts :type :implicit :kind "row/update")]
        (testing "User without read permissions cannot execute a query action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403
                                       (format "action/%d/execute" query-action-id)
                                       {:parameters {:id 1 :name "European"}}))))
        (testing "User without read permissions cannot execute an implicit action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403
                                       (format "action/%d/execute" implicit-action-id)
                                       {:parameters {:id 1 :name "European"}}))))
        (testing "Admin can still execute actions"
          (is (=? {:rows-affected 1}
                  (mt/user-http-request :crowberto :post 200
                                        (format "action/%d/execute" query-action-id)
                                        {:parameters {:id 1 :name "European"}}))))))))

(deftest parameter-ignore-test
  (mt/with-actions-test-data-tables #{"users"}
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                        {action-id :action-id} {:type :implicit :kind "row/update"}]
        (testing "It strips out nil values"
          (let [run-action! #(mt/user-http-request :crowberto
                                                   :post 200
                                                   (format "action/%s/execute" action-id)
                                                   {:parameters {:id 1 :name % :last_login nil}})]
            (run-action! "Darth Vader")
            (let [[new-name last-login] (first (mt/rows (mt/run-mbql-query users {:breakout [$name $last_login] :filter [:= $id 1]})))]
              (is (= "Darth Vader" new-name))
              (is (some? last-login)))))))))

(deftest parameter-default-test
  (mt/with-actions-test-data-tables #{"users"}
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions-enabled
        (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                          {action-id :action-id} {:type :implicit :kind "row/update"
                                                  :visualization_settings {:fields {"last_login" {:id           "last_login"
                                                                                                  :defaultValue "2023-04-01T00:00:00Z"}}}}]
          (testing "Missing parameters should be filled in with default values"
            (let [run-action! #(mt/user-http-request :crowberto
                                                     :post 200
                                                     (format "action/%s/execute" action-id)
                                                     {:parameters (merge {:id 1} %)})]
              (run-action! {:name "Darth Vader"})
              (let [[new-name last-login] (first (mt/rows (mt/run-mbql-query users {:breakout [$name $last_login] :filter [:= $id 1]})))]
                (is (= "Darth Vader" new-name))
                (is (= "2023-04-01T00:00:00Z" last-login)))))
          (testing "{<param-id>: null} means a parameter is missing, and should not be replaced with a default value"
            (let [run-action! #(mt/user-http-request :crowberto
                                                     :post 200
                                                     (format "action/%s/execute" action-id)
                                                     {:parameters (merge {:id 1} %)})]
              (run-action! {:name "Darth Vader" :last_login nil})
              (let [[new-name last-login] (first (mt/rows (mt/run-mbql-query users {:breakout [$name $last_login] :filter [:= $id 1]})))]
                (is (= "Darth Vader" new-name))
                (is (= "2023-04-01T00:00:00Z" last-login))))))))))

(deftest hidden-parameter-test
  (mt/with-actions-test-data-tables #{"users"}
    (mt/with-actions-enabled
      (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                        {:keys [action-id]} {:type :implicit :kind "row/update"
                                             :visualization_settings {:fields {"name" {:id     "name"
                                                                                       :hidden true}}}}]
        (testing "Hidden parameter should fail gracefully"
          (testing "POST /api/action/:id/execute"
            (is (re-find #"^No destination parameter found for #\{\"name\"\}"
                         (:message (mt/user-http-request :crowberto :post 400 (format "action/%s/execute" action-id)
                                                         {:parameters {:name "Darth Vader"}}))))))))))

(deftest execute-nested-value-refused-test
  (testing "a value that is an object, or a list holding a list or an object, gets a 400 that names its parameter, and
           the action doesn't run"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{query-id :action-id}  unshared-action-opts
                        {update-id :action-id} {:type :implicit :kind "row/update"}]
        (let [message    "This value must be a string, a number, a boolean, null or a list of them."
              query-path (format "action/%d/execute" query-id)
              adhoc      {:name "Rename" :type "implicit" :kind "row/update" :table_id (mt/id :categories)}]
          (doseq [[desc path body bad] [["a query action's object" query-path
                                         {:parameters {"id" 1 "name" {"k" 1}}} :name]
                                        ["a query action's list holding a list" query-path
                                         {:parameters {"id" 1 "name" ["a" ["b"]]}} :name]
                                        ["a query action's required value that is an object" query-path
                                         {:parameters {"id" {"k" 1} "name" "Bob"}} :id]
                                        ["an implicit action's list holding an object" (format "action/%d/execute" update-id)
                                         {:parameters {"id" 2 "name" ["a" {"b" 1}]}} :name]
                                        ["an ad-hoc action's object" "action/execute"
                                         {:action adhoc :parameters {"id" 2 "name" {"k" 1}}} :name]]]
            (testing desc
              (is (= {:message    (str "The parameters are invalid: " (name bad) ": " message)
                      :error-code "invalid-parameters"
                      :errors     {bad message}}
                     (mt/user-http-request :crowberto :post 400 path body))))))
        (is (= [[1 "African"] [2 "American"]]
               (mt/rows (mt/run-mbql-query categories {:fields [$id $name] :filter [:in $id 1 2] :order-by [[:asc $id]]}))))))))

(deftest implicit-update-timestamp-round-trip-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-tables #{"users"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                          {action-id :action-id} {:type :implicit :kind "row/update"}]
          (testing "a prefetched temporal value round-trips unchanged through an update execution (#32840)"
            (let [fetch!      #(mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" action-id)
                                                     {:parameters {"id" 1}})
                  {:keys [last_login] :as fetched} (fetch!)
                  local-value (.format ^java.time.OffsetDateTime last_login
                                       (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss"))]
              (is (some? last_login))
              (mt/user-http-request :crowberto :post 200 (format "action/%d/execute" action-id)
                                    {:parameters (assoc fetched :last_login local-value)})
              (is (= last_login (:last_login (fetch!)))))))))))

(deftest fetch-implicit-action-default-values-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-enabled
      (mt/with-actions [_                             {:type :model :dataset_query (mt/mbql-query venues {:fields [$id $name]})
                                                       :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}
                        {create-action-id :action-id} {:type :implicit :kind "row/create"}
                        {update-action-id :action-id} {:type :implicit :kind "row/update"}
                        {delete-action-id :action-id} {:type :implicit :kind "row/delete"}
                        {query-action-id :action-id}  {:type :query}]
        (testing "403 if user does not have permission to view the action"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "action/%d/execute/values" update-action-id) {:parameters {"id" 1}}))))
        (testing "404 if id does not exist"
          (is (= "Not found."
                 (mt/user-http-request :rasta :post 404 (format "action/%d/execute/values" Integer/MAX_VALUE) {:parameters {"id" 1}}))))
        (testing "returns empty map for query actions (not implicit)"
          (is (= {}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" query-action-id) {:parameters {"id" 1}}))))
        (testing "Can't fetch for create action"
          (is (= "Values can only be fetched for actions that require a Primary Key."
                 (mt/user-http-request :crowberto :post 400 (format "action/%d/execute/values" create-action-id) {:parameters {"id" 1}}))))
        (testing "fetch for update action return name and id"
          (is (= {:id 1 :name "Red Medicine"}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" update-action-id) {:parameters {"id" 1}}))))
        (testing "fetch for delete action returns the id only"
          (is (= {:id 1}
                 (mt/user-http-request :crowberto :post 200 (format "action/%d/execute/values" delete-action-id) {:parameters {"id" 1}}))))
        (mt/with-actions-disabled
          (testing "error if actions is disabled"
            (is (= "Actions are not enabled."
                   (mt/user-http-request :crowberto :post 400 (format "action/%d/execute/values" delete-action-id) {:parameters {"id" 1}})))))))))

;; This is just to test the flow, a comprehensive tests for error type ares in
;; [[metabase.driver.sql-jdbc.actions-test/action-error-handling-test]]
(deftest action-error-handling-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-enabled
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-actions [{_card-id :id}           {:dataset_query (mt/mbql-query checkins) :type :model}
                          {update-action :action-id} {:type :implicit
                                                      :kind "row/update"}]
          (testing "an error in SQL will be caught and parsed to a readable erorr message"
            (is (= {:message "Unable to update the record."
                    :errors {:user_id "This value does not exist in table \"users\"."}}
                   (mt/user-http-request :rasta :post 400 (format "action/%d/execute" update-action)
                                         {:parameters {"id" 1 "user_id" 99999}})))))))))

(defn- invalidate-cache
  "The answer to `user`'s request to clear the result cache of the action with `id`, its id or entity id."
  [user status id & request-options]
  (apply mt/user-http-request user :post status (format "action/%s/cache/invalidate" id) request-options))

(defn- answered-at
  "The `cache_invalidated_at` of the API answer `response`, as an instant."
  [response]
  (t/instant (t/offset-date-time (:cache_invalidated_at response))))

(defn- cache-invalidated-at
  "When the result cache of the action with `id` was last cleared, as an instant, or nil."
  [id]
  (some-> (t2/select-one-fn :cache_invalidated_at :model/Action :id id) t/instant))

(deftest invalidate-cache-endpoint-test
  (mt/with-premium-features #{:data-apps}
    ;; a past update time, since the test's transaction would give a write through the model the same `now()`
    (mt/with-temp [:model/Action {id :id eid :entity_id} (assoc (actions-rest.tu/request-discount)
                                                                :updated_at (t/offset-date-time "2026-01-01T00:00:00Z"))
                   :model/Action {query-id :id}          {:type :query :name "Query action"}]
      (let [updated-at (t2/select-one-fn :updated_at :model/Action :id id)]
        (testing "a superuser's clear sets the time to now and answers it"
          (let [before   (t/instant)
                response (volatile! nil)
                topics   (events.tu/published-topics! #(vreset! response (invalidate-cache :crowberto 200 id)))
                cleared  (answered-at @response)]
            (is (= [:cache_invalidated_at] (keys @response)))
            (is (not (t/before? cleared (t/minus before (t/millis 1)))))
            (is (not (t/after? cleared (t/instant))))
            (is (= cleared (cache-invalidated-at id)))
            (testing "as runtime state: the action's update time stays and no update event is published"
              (is (= updated-at (t2/select-one-fn :updated_at :model/Action :id id)))
              (is (not (some #{:event/action-update} topics))))
            (testing "a later clear, by entity id, moves it forward"
              (let [later (answered-at (invalidate-cache :crowberto 200 eid))]
                (is (t/after? later cleared))
                (is (= later (cache-invalidated-at id)))))))
        (testing "the action shows when its cache was last cleared"
          (is (= (cache-invalidated-at id) (answered-at (mt/user-http-request :crowberto :get 200 (str "action/" id))))))
        (testing "an update of the action can't set the time"
          (let [cleared (cache-invalidated-at id)]
            (mt/user-http-request :crowberto :put 200 (str "action/" id)
                                  {:description "Asks for a discount" :cache_invalidated_at "2020-01-01T00:00:00Z"})
            (is (= cleared (cache-invalidated-at id)))))
        (testing "only for a superuser"
          (invalidate-cache :rasta 403 id))
        (testing "only for an HTTP action"
          (invalidate-cache :crowberto 404 query-id)
          (is (nil? (cache-invalidated-at query-id))))
        (testing "only for an action that exists"
          (invalidate-cache :crowberto 404 Integer/MAX_VALUE))
        (testing "a request a data app sends is refused, even an admin's"
          (invalidate-cache :crowberto 403 id {:request-options {:headers {"x-metabase-client" "data-app"}}}))
        (testing "and so is any request confined to the data-app scope that gets to the endpoint"
          (mt/with-dynamic-fn-redefs [data-apps/data-app-request? (constantly true)]
            (invalidate-cache :crowberto 403 id)))
        (testing "an instance where remote sync keeps HTTP actions read-only still clears, as the time isn't synced"
          (mt/with-dynamic-fn-redefs [remote-sync/read-only? (constantly true)]
            (is (false? (:can_write (mt/user-http-request :crowberto :get 200 (str "action/" id)))))
            (invalidate-cache :crowberto 200 id)))))
    (testing "without the data apps feature"
      (mt/with-premium-features #{}
        (mt/with-temp [:model/Action {id :id} (actions-rest.tu/request-discount)]
          (invalidate-cache :crowberto 402 id)
          (is (nil? (cache-invalidated-at id))))))))

(deftest invalidate-cache-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-additional-premium-features #{:data-apps}
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Action {id :id} (actions-rest.tu/request-discount)]
            (testing "the main app finds no action of another worktree to clear"
              (invalidate-cache :crowberto 404 id)
              (is (nil? (cache-invalidated-at id))))
            (testing "a request in the worktree clears it there"
              (invalidate-cache :crowberto 200 id (worktree.tu/worktree-request-options worktree-id))
              (is (some? (cache-invalidated-at id))))))))))

(deftest http-action-type-rejected-test
  (testing "HTTP actions no longer exist, so the API rejects their type"
    (mt/with-actions-enabled
      (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query (mt/mbql-query venues)}]
        (is (contains? (:specific-errors (mt/user-http-request :crowberto :post 400 "action"
                                                               {:name "HTTP" :type "http" :model_id model-id}))
                       :type))))))
