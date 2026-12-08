(ns metabase-enterprise.sandbox.api.card-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.api.card-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.queries-rest.api.card-test :as api.card-test]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest sandboxed-users-can-save-cards-test
  (testing "Users with sandboxed permissions should be able to save cards"
    (let [card-name (mt/random-name)]
      (mt/with-model-cleanup [:model/Card]
        (mt/with-temp [:model/Database                   db {}
                       :model/Collection                 collection {}
                       :model/Table                      table {:db_id (u/the-id db)}
                       :model/Field                      _field {:table_id (u/the-id table) :name "field"}
                       :model/PermissionsGroup           group {}
                       :model/Sandbox     _ {:group_id (u/the-id group)
                                             :table_id (u/the-id table)}]
          (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group}])
          (mt/with-db db
            (mt/with-no-data-perms-for-all-users!
              (data-perms/set-database-permission! group db :perms/view-data :unrestricted)
              (data-perms/set-table-permission! group table :perms/create-queries :query-builder)
              (perms/grant-collection-readwrite-permissions! group collection)
              (is (some? (mt/user-http-request :rasta :post 200 "card"
                                               (assoc (api.card-test/card-with-name-and-query card-name (api.card-test/mbql-count-query db table))
                                                      :collection_id (u/the-id collection))))))))))))

(deftest sandboxed-users-can-update-cards-test
  (testing "Users with sandboxed permissions should be able to update the query associated to a card"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Database                   db {}
                     :model/Collection                 collection {}
                     :model/Table                      table {:db_id (u/the-id db)}
                     :model/Field                      _field {:table_id (u/the-id table) :name "field"}
                     :model/PermissionsGroup           group {}
                     :model/Card                       card {:name "Some Name"
                                                             :collection_id (u/the-id collection)}
                     :model/Sandbox     _    {:group_id (u/the-id group)
                                              :table_id (u/the-id table)}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group}])
        (mt/with-db db
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! group db :perms/view-data :unrestricted)
            (data-perms/set-table-permission! group table :perms/create-queries :query-builder)
            (perms/grant-collection-readwrite-permissions! group collection)
            (is (= "Another Name"
                   (:name (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                                {:name          "Another Name"
                                                 :dataset_query (api.card-test/mbql-count-query db table)}))))))))))

(deftest legacy-no-self-service-update-card-test
  (testing "Legacy no self service doesn't override the sandbox when updating a card"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Database                   db {}
                     :model/Collection                 collection {}
                     :model/Table                      table {:db_id (u/the-id db)}
                     :model/Table                      other-table {:db_id (u/the-id db)}
                     :model/Field                      _field {:table_id (u/the-id table) :name "field"}
                     :model/PermissionsGroup           group {}
                     :model/Card                       card {:name "Some Name"
                                                             :collection_id (u/the-id collection)}
                     :model/Sandbox     _    {:group_id (u/the-id group)
                                              :table_id (u/the-id table)}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group}])
        (mt/with-db db
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! group db :perms/view-data :unrestricted)
            (data-perms/set-table-permission! group other-table :perms/view-data :legacy-no-self-service)
            (data-perms/set-table-permission! group table :perms/create-queries :query-builder)
            (perms/grant-collection-readwrite-permissions! group collection)
            (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card))
                                  {:name          "Another Name"
                                   :dataset_query (api.card-test/mbql-count-query db table)})))))))

(deftest legacy-no-self-service-create-card-test
  (testing "Legacy no self service doesn't override the sandbox when creating a new card"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Database                   db {}
                     :model/Collection                 collection {}
                     :model/Table                      table {:db_id (u/the-id db)}
                     :model/Table                      other-table {:db_id (u/the-id db)}
                     :model/Field                      _field {:table_id (u/the-id table) :name "field"}
                     :model/PermissionsGroup           group {}
                     :model/Sandbox     _    {:group_id (u/the-id group)
                                              :table_id (u/the-id table)}]
        (perms-group-membership/add-users-to-groups! [{:user (mt/user->id :rasta) :group group}])
        (mt/with-db db
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! group db :perms/view-data :unrestricted)
            (data-perms/set-table-permission! group other-table :perms/view-data :legacy-no-self-service)
            (data-perms/set-table-permission! group table :perms/create-queries :query-builder)
            (perms/grant-collection-readwrite-permissions! group collection)
            (mt/user-http-request :rasta :post 200 "card"
                                  (assoc (api.card-test/card-with-name-and-query "foobar"
                                                                                 (api.card-test/mbql-count-query db table))
                                         :collection_id (u/the-id collection)))))))))

(deftest users-with-data-access-and-query-create-may-access-cards
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-model-cleanup [:model/User]
      (let [[{user-id :id}] (user/create-users! [{:email "card-data-access-user@example.com"}])]
        (mt/with-temp [:model/PermissionsGroup           group         {}
                       :model/Card                       card          {:name "Some Name" :dataset_query {:database (mt/id),
                                                                                                          :type :query,
                                                                                                          :query {:source-table (mt/id :venues)
                                                                                                                  :limit 1}}}]
          (perms-group-membership/add-users-to-groups! [{:user user-id :group group}])
          (let [cases [[:unrestricted           :query-builder-and-native true]
                       [:unrestricted           :query-builder            true]
                       [:unrestricted           :no                       true]
                       [:legacy-no-self-service :no                       false]
                       [:blocked                :no                       false]]
                ;; These are invalid permission combinations, so we don't test them:
                invalid-cases [[:legacy-no-self-service :query-builder-and-native]
                               [:legacy-no-self-service :query-builder]
                               [:blocked :query-builder-and-native]
                               [:blocked :query-builder]]]
            (is (= (count cases)
                   (- (* (-> permissions.schema/data-permissions :perms/view-data :values count)
                         (-> permissions.schema/data-permissions :perms/create-queries :values count))
                      (count invalid-cases)))
                "Please test these permissions settings behaviors exhaustively: if you add perms, add the tests for them.")
            (mt/with-no-data-perms-for-all-users!
              (doseq [[view-perm create-perm should-succeed?] cases]
                (data-perms/set-table-permission! group (mt/id :venues) :perms/view-data view-perm)
                (data-perms/set-table-permission! group (mt/id :venues) :perms/create-queries create-perm)
                (testing (str "view-data: " view-perm ", create-queries: " create-perm)
                  (if should-succeed?
                    (let [response (mt/user-http-request user-id :post 202 (str "card/" (u/the-id card) "/query"))]
                      (is (= 1 (count (mt/rows response)))))
                    (let [response (mt/user-http-request user-id :post 403 (str "card/" (u/the-id card) "/query"))]
                      (is (partial= {:error_type "missing-required-permissions"} response)))))))))))))

(deftest sandbox-join-permissions-test
  (testing "Sandboxed query can't be saved when sandboxed table is joined to a table that the current user doesn't have access to"
    (mt/with-temp [:model/Collection collection {}]
      (mt/with-model-cleanup [:model/Card]
        (met/with-gtaps! (mt/$ids orders
                           {:gtaps      {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}}
                            :attributes {"user_id" 1}})
          (perms/grant-collection-readwrite-permissions! &group collection)
          (data-perms/set-table-permission! &group (mt/id :products) :perms/view-data :legacy-no-self-service)
          (data-perms/set-table-permission! &group (mt/id :products) :perms/create-queries :no)
          (let [query (mt/mbql-query orders
                        {:limit 5
                         :aggregation [:count]
                         :joins [{:source-table $$products
                                  :fields       :all
                                  :alias        "Products"
                                  :condition    [:= $product_id &Products.products.id]}]})]
            (mt/user-http-request :rasta :post 403 "card"
                                  (assoc (api.card-test/card-with-name-and-query (mt/random-name) query)
                                         :collection_id (u/the-id collection))))
          (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query products)}]
            (let [query (mt/mbql-query orders
                          {:limit 5
                           :aggregation [:count]
                           :joins [{:source-table (str "card__" (:id card))
                                    :fields       :all
                                    :strategy     :left-join
                                    :alias        "Products"
                                    :condition    [:= $product_id &Products.products.id]}]})]
              (mt/user-http-request :rasta :post 403 "card"
                                    (assoc (api.card-test/card-with-name-and-query (mt/random-name) query)
                                           :collection_id (u/the-id collection))))))))))

(deftest parameters-with-source-is-card-test
  (testing "a card with a parameter whose source is a card should respect sandboxing"
    (met/with-gtaps! {:gtaps {:categories {:query (mt/mbql-query categories {:filter [:<= $id 3]})}}}
      (mt/with-temp
        [:model/Card {source-card-id :id} {:database_id   (mt/id)
                                           :table_id      (mt/id :categories)
                                           :dataset_query (mt/mbql-query categories)}
         :model/Card {card-id         :id} {:database_id     (mt/id)
                                            :dataset_query   (mt/mbql-query categories)
                                            :parameters      [{:id                   "abc"
                                                               :type                 "category"
                                                               :name                 "CATEGORY"
                                                               :values_source_type   "card"
                                                               :values_source_config {:card_id     source-card-id
                                                                                      :value_field (mt/$ids $categories.name)}}]
                                            :table_id        (mt/id :venues)}]
        (testing "when getting values"
          (let [get-values (fn [user]
                             (mt/user-http-request user :get 200 (api.card-test/param-values-url card-id "abc")))]
            ;; returns much more if not sandboxed
            (is (> (-> (get-values :crowberto) :values count) 3))
            (is (=? {:values          [["African"] ["American"] ["Artisan"]]
                     :has_more_values false}
                    (get-values :rasta)))))
        (testing "when searching values"
          ;; return BBQ if not sandboxed
          (let [search (fn [user]
                         (mt/user-http-request user :get 200 (api.card-test/param-values-url card-id "abc" "bbq")))]
            (is (=? {:values          [["BBQ"]]
                     :has_more_values false}
                    (search :crowberto)))
            (is (=? {:values          []
                     :has_more_values false}
                    (search :rasta)))))))))

(deftest is-sandboxed-test
  (testing "Adding a GTAP to the all users group to a table makes it such that is_sandboxed returns true."
    (met/with-gtaps! {:gtaps {:categories {:query (mt/mbql-query categories {:filter [:<= $id 3]})}}}
      (mt/with-temp [:model/Card card {:database_id   (mt/id)
                                       :table_id      (mt/id :categories)
                                       :dataset_query (mt/mbql-query categories)}]
        (is (=? {:data {:is_sandboxed true}}
                (qp/process-query (qp/userland-query (:dataset_query card)))))))))

(def ^:private hidden-category-remap
  "An internal remap of Venues CATEGORY_ID, saved with the labels of categories the sandbox below hides."
  {:lib/type              :metadata.column.remapping/internal
   :id                    1
   :name                  "Category ID [internal remap]"
   :values                [50 2 40]
   :human-readable-values ["Mexican" "HIDDEN-2" "HIDDEN-40"]})

(defn- venues-id-and-category-query
  "The first two Venues by ID, with their ID and CATEGORY_ID."
  [mp]
  (let [id (lib.metadata/field mp (mt/id :venues :id))]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/with-fields [id (lib.metadata/field mp (mt/id :venues :category_id))])
        (lib/order-by id :asc)
        (lib/limit 2))))

(defn- result-metadata-with-hidden-remap
  "The result metadata of `query`, with [[hidden-category-remap]] on CATEGORY_ID, as a Card saved it before."
  [query]
  (mapv #(cond-> %
           (= (:name %) "CATEGORY_ID") (assoc :lib/internal-remap hidden-category-remap))
        (qp.preprocess/query->expected-cols query)))

(deftest sandboxed-card-endpoints-omit-internal-remap-values-test
  (testing "A Card saved with an internal remap in result_metadata does not send the labels of hidden rows"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                      :attributes {"cat" 50}}
      ;; set up inside the sandbox, which runs against a temp copy of the test DB
      (mt/with-column-remappings [venues.category_id {50 "Mexican", 2 "HIDDEN-2", 40 "HIDDEN-40"}]
        (let [query           (venues-id-and-category-query (mt/metadata-provider))
              result-metadata (result-metadata-with-hidden-remap query)]
          (mt/with-temp [:model/Collection    {collection-id :id} {}
                         :model/Card          {card-id :id}       {:dataset_query   query
                                                                   :collection_id   collection-id
                                                                   :result_metadata result-metadata}
                         :model/Dashboard     {dashboard-id :id}  {:collection_id collection-id}
                         :model/DashboardCard {dashcard-id :id}   {:dashboard_id dashboard-id
                                                                   :card_id      card-id}]
            (perms/grant-collection-read-permissions! &group collection-id)
            (is (str/includes? (t2/select-one-fn :result_metadata :report_card :id card-id) "HIDDEN"))
            (doseq [url [(format "card/%d" card-id)
                         (format "card/%d/query_metadata" card-id)
                         (format "dashboard/%d" dashboard-id)]]
              (testing url
                (is (not (str/includes? (pr-str (mt/user-http-request :rasta :get 200 url)) "HIDDEN")))))
            (doseq [url [(format "card/%d/query" card-id)
                         (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id)]]
              (testing url
                (let [result (mt/user-http-request :rasta :post 202 url)]
                  (is (true? (-> result :data :is_sandboxed)))
                  (is (= [[22 50 "Mexican"] [23 50 "Mexican"]]
                         (mt/rows result)))
                  (is (not (str/includes? (pr-str result) "HIDDEN"))))))))))))

(deftest sandboxed-model-revisions-omit-internal-remap-values-test
  (testing "Revisions of a model saved with an internal remap in result_metadata do not send the labels of hidden rows"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}
                      :attributes {"cat" 50}}
      (let [query           (venues-id-and-category-query (mt/metadata-provider))
            result-metadata (result-metadata-with-hidden-remap query)]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card       {card-id :id}       {:type            :model
                                                              :dataset_query   query
                                                              :collection_id   collection-id
                                                              :result_metadata result-metadata}]
          ;; the first Revision has no internal remap, so a diff that kept one would show it
          (let [revision (fn [card-name result-metadata]
                           {:model    "Card"
                            :model_id card-id
                            :user_id  (mt/user->id :crowberto)
                            :object   (assoc (select-keys (t2/select-one :model/Card :id card-id)
                                                          [:name :display :type :dataset_query :collection_id
                                                           :database_id :table_id :query_type])
                                             :name            card-name
                                             :result_metadata result-metadata)})]
            (mt/with-temp [:model/Revision {revision-1 :id} (revision "Before"
                                                                      (qp.preprocess/query->expected-cols query))
                           :model/Revision {revision-2 :id} (revision "After" result-metadata)]
              (perms/grant-collection-read-permissions! &group collection-id)
              (is (not (str/includes? (t2/select-one-fn :object :revision :id revision-1) "HIDDEN")))
              (is (str/includes? (t2/select-one-fn :object :revision :id revision-2) "HIDDEN"))
              (doseq [url [(format "revision?entity=card&id=%d" card-id)
                           (format "revision/card/%d" card-id)]]
                (testing url
                  (let [revisions (mt/user-http-request :rasta :get 200 url)]
                    (is (= 2 (count revisions)))
                    (is (not (str/includes? (pr-str revisions) "HIDDEN")))))))))))))
