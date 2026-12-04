(ns ^:mb/driver-tests metabase.dashboards-rest.api-test
  "Tests for /api/dashboard endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.dashboards-rest.api-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.dashboards-rest.api-test]}}}}}}
  (:require
   [clojure.data.csv :as csv]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.api.response :as api.response]
   [metabase.api.test-util :as api.test-util]
   [metabase.channel.render.core :as channel.render]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.dashboards-rest.api :as api.dashboard]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.dashboards.models.dashboard-card :as dashboard-card]
   [metabase.dashboards.models.dashboard-test :as dashboard-test]
   [metabase.dashboards.write :as dashboards.write]
   [metabase.driver :as driver]
   [metabase.lib-be.metadata.jvm :as lib.metadata.jvm]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.models.interface :as mi]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.chain-filter-test :as chain-filter-test]
   [metabase.parameters.dashboard :as parameters.dashboard]
   [metabase.permissions-rest.data-permissions.graph :as data-perms.graph]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.public-sharing.test-util :as public-sharing.test-util]
   [metabase.pulse.broken-subscriptions :as pulse.broken-subscriptions]
   [metabase.pulse.dashboard-subscription-test :as dashboard-subscription-test]
   [metabase.queries-rest.api.card-test :as api.card-test]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.query-processor.streaming.test-util :as streaming.test-util]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [methodical.core :as methodical]
   [ring.util.codec :as codec]
   [toucan2.core :as t2]
   [toucan2.protocols :as t2.protocols]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :db :web-server))

(deftest ^:parallel update-colvalmap-setting-test
  (testing "update-colvalmap-setting function with regex matching"
    (let [id->new-card {123 {:id 456}
                        789 {:id 987}}
          col->val-source {:COLUMN_1 [{:sourceId "card:123" :originalName "sum" :name "COLUMN_1"}]
                           :COLUMN_2 [{:sourceId "card:789" :originalName "count" :name "COLUMN_2"}]
                           :COLUMN_3 [{:sourceId "card:999" :originalName "avg" :name "COLUMN_3"}]
                           :COLUMN_4 [{:sourceId "not-a-card" :originalName "x" :name "COLUMN_4"}]
                           :COLUMN_5 [{:sourceId "card:abc" :originalName "invalid" :name "COLUMN_5"}]
                           :COLUMN_6 [{:name "No source ID"}]}
          result (#'dashboards.write/update-colvalmap-setting col->val-source id->new-card)]
      (testing "should update valid card IDs that exist in the map"
        (is (= "card:456" (-> result :COLUMN_1 first :sourceId)))
        (is (= "card:987" (-> result :COLUMN_2 first :sourceId))))
      (testing "should not modify card IDs that don't exist in the map"
        (is (= "card:999" (-> result :COLUMN_3 first :sourceId))))
      (testing "should not modify non-card sourceIds"
        (is (= "not-a-card" (-> result :COLUMN_4 first :sourceId))))
      (testing "should not modify invalid card IDs (non-numeric)"
        (is (= "card:abc" (-> result :COLUMN_5 first :sourceId))))
      (testing "should handle items without sourceId"
        (is (= {:name "No source ID"} (-> result :COLUMN_6 first)))))))

(defn- remove-ids-and-booleanize-timestamps [x]
  (cond
    (map? x)
    (into {} (for [[k v] x]
               (when-not (or (#{:id :card_schema} k)
                             (str/ends-with? k "_id"))
                 (if (#{:created_at :updated_at} k)
                   [k (boolean v)]
                   [k (remove-ids-and-booleanize-timestamps v)]))))

    (coll? x)
    (mapv remove-ids-and-booleanize-timestamps x)

    :else
    x))

(defn- dashcard-response [{:keys [action_id card created_at updated_at] :as dashcard}]
  (-> (into {} dashcard)
      (dissoc :id :dashboard_id :card_id)
      (cond-> (nil? action_id) (dissoc :action_id))
      (assoc :created_at (boolean created_at)
             :updated_at (boolean updated_at)
             :card       (-> (into {} card)
                             (dissoc :id :database_id :table_id :created_at :updated_at :query_average_duration)
                             (update :collection_id boolean)
                             (update :collection boolean)))))

(defn- dashboard-response [{:keys [creator dashcards created_at updated_at] :as dashboard}]
  ;; todo: should be udpated to use mt/boolean-ids-and-timestamps
  (let [dash (-> (into {} dashboard)
                 (dissoc :id)
                 (assoc :created_at (boolean created_at)
                        :updated_at (boolean updated_at))
                 (update :entity_id boolean)
                 (update :collection_id boolean)
                 (update :collection boolean))]
    (cond-> dash
      (contains? dash :last-edit-info)
      (update :last-edit-info (fn [info]
                                (-> info
                                    (update :id boolean)
                                    (update :timestamp boolean))))
      creator       (update :creator #(into {} %))
      dashcards (update :dashcards #(mapv dashcard-response %)))))

(defn- do-with-dashboards-in-a-collection! [grant-collection-perms-fn! dashboards-or-ids f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      (grant-collection-perms-fn! (perms-group/all-users) collection)
      (doseq [dashboard-or-id dashboards-or-ids]
        (t2/update! :model/Dashboard :id (u/the-id dashboard-or-id) {:collection_id (u/the-id collection)}))
      (f))))

(defmacro ^:private with-dashboards-in-readable-collection! [dashboards-or-ids & body]
  `(do-with-dashboards-in-a-collection! perms/grant-collection-read-permissions! ~dashboards-or-ids (fn [] ~@body)))

(defmacro ^:private with-dashboards-in-writeable-collection! [dashboards-or-ids & body]
  `(do-with-dashboards-in-a-collection! perms/grant-collection-readwrite-permissions! ~dashboards-or-ids (fn [] ~@body)))

(defn- move-cards-to-dashboard-collection!
  [dashboard-or-id card-ids]
  (t2/update! :model/Card {:id [:in card-ids]}
              {:collection_id (t2/select-one-fn :collection_id :model/Dashboard :id (u/the-id dashboard-or-id))}))

(defn- implicit-fk-column-ref
  "The legacy `[:field id {:source-field fk-id}]` ref for the column with `target-field-id`, as reached implicitly via
  an FK from `from-table-key` (e.g. `products.category` reached via `orders.product_id`)."
  [mp from-table-key target-field-id]
  (let [query (lib/query mp (lib.metadata/table mp (mt/id from-table-key)))
        col   (m/find-first #(= (:id %) target-field-id) (lib/filterable-columns query))]
    (lib.convert/->legacy-MBQL-ref (lib/ref col))))

(defn do-with-simple-dashboard-with-tabs
  [f]
  (mt/with-temp
    [:model/Dashboard           {dashboard-id :id} {}

     :model/Card                {card-id-1 :id}    {}

     :model/Card                {card-id-2 :id}    {}
     :model/DashboardTab {dashtab-id-1 :id} {:name         "Tab 1"
                                             :dashboard_id dashboard-id
                                             :position     0}
     :model/DashboardTab {dashtab-id-2 :id} {:name         "Tab 2"
                                             :dashboard_id dashboard-id
                                             :position     1}
     :model/DashboardCard       {dashcard-id-1 :id} {:dashboard_id     dashboard-id
                                                     :card_id          card-id-1
                                                     :dashboard_tab_id dashtab-id-1
                                                     :row              1}
     :model/DashboardCard       {dashcard-id-2 :id} {:dashboard_id     dashboard-id
                                                     :card_id          card-id-2
                                                     :dashboard_tab_id dashtab-id-2
                                                     :row              2}]
    (f {:dashboard-id  dashboard-id
        :card-id-1     card-id-1
        :card-id-2     card-id-1
        :dashtab-id-1  dashtab-id-1
        :dashtab-id-2  dashtab-id-2
        :dashcard-id-1 dashcard-id-1
        :dashcard-id-2 dashcard-id-2})))

(defmacro with-simple-dashboard-with-tabs
  "Create a simple dashboard with 2 tabs and 2 cards in each tab and run `body` with the dashboard and cards ids bound to"
  [[bindings] & body]
  `(do-with-simple-dashboard-with-tabs (fn [~bindings] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     /api/dashboard/* AUTHENTICATION Tests                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

;; We assume that all endpoints for a given context are enforced by the same middleware, so we don't run the same
;; authentication test on every single individual endpoint

(deftest ^:parallel auth-test
  (is (= (get api.response/response-unauthentic :body)
         (client/client :get 401 "dashboard")
         (client/client :put 401 "dashboard/13"))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              POST /api/dashboard                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest create-dashboard-validation-test
  (testing "POST /api/dashboard"
    (is (= {:errors {:name "value must be a non-blank string."}
            :specific-errors {:name ["missing required key, received: nil"]}}
           (mt/user-http-request :rasta :post 400 "dashboard" {})))))

(deftest create-dashboard-validation-test-2
  (testing "POST /api/dashboard"
    (is (= {:errors {:parameters "nullable sequence of parameter must be a map with :id and :type keys"}
            :specific-errors {:parameters ["invalid type, received: \"abc\""]}}
           (mt/user-http-request :crowberto :post 400 "dashboard" {:name       "Test"
                                                                   :parameters "abc"})))))

(deftest update-dashboard-refuses-invalid-parameters-test
  (testing "PUT /api/dashboard/:id refuses parameters of the wrong shape"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:parameters []}]
      (is (=? {:errors {:parameters some?}}
              (mt/user-http-request :crowberto :put 400 (str "dashboard/" dashboard-id) {:parameters [{:id 100}]}))))))

(deftest create-dashboard-test
  (testing "POST /api/dashboard"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (let [test-dashboard-name "Test Create Dashboard"]
          (mt/with-model-cleanup [:model/Dashboard]
            (let [{dashboard-id :id
                   :as          created} (mt/user-http-request :rasta :post 200 "dashboard"
                                                               {:name          test-dashboard-name
                                                                :parameters    [{:id "abc123", :name "test", :type "date"}]
                                                                :cache_ttl     1234
                                                                :collection_id (u/the-id collection)})]
              (is (=? {:name           test-dashboard-name
                       :creator_id     (mt/user->id :rasta)
                       :parameters     [{:id "abc123", :name "test", :type "date"}]
                       :cache_ttl      1234
                       :last-edit-info {:first_name "Rasta"
                                        :last_name "Toucan"
                                        :email "rasta@metabase.com"}}
                      created))
              (testing "A POST /api/dashboard should return the same essential data as a GET of that same dashboard after creation (#34828)"
                (let [retrieved (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id))]
                  (is (= (update created :last-edit-info dissoc :timestamp)
                         (update retrieved :last-edit-info dissoc :timestamp))))))))))))

(deftest create-dashboard-with-collection-position-test
  (testing "POST /api/dashboard"
    (testing "Make sure we can create a Dashboard with a Collection position"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection collection]
          (mt/with-model-cleanup [:model/Dashboard]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (let [dashboard-name (mt/random-name)]
              (mt/user-http-request :rasta :post 200 "dashboard" {:name                dashboard-name
                                                                  :collection_id       (u/the-id collection)
                                                                  :collection_position 1000})
              (is (=? {:collection_id true, :collection_position 1000}
                      (some-> (t2/select-one [:model/Dashboard :collection_id :collection_position] :name dashboard-name)
                              (update :collection_id (partial = (u/the-id collection))))))))
          (testing "..but not if we don't have permissions for the Collection"
            (mt/with-temp [:model/Collection collection]
              (let [dashboard-name (mt/random-name)]
                (mt/user-http-request :rasta :post 403 "dashboard" {:name                dashboard-name
                                                                    :collection_id       (u/the-id collection)
                                                                    :collection_position 1000})
                (is (not (t2/select-one [:model/Dashboard :collection_id :collection_position] :name dashboard-name)))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               GET /api/dashboard/                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest get-dashboards-test
  (mt/with-temp
    [:model/Dashboard {rasta-dash-id :id} {:creator_id (mt/user->id :rasta)}
     :model/Dashboard {crowberto-dash-id :id
                       :as               crowberto-dash}    {:creator_id    (mt/user->id :crowberto)
                                                             :collection_id (:id (collection/user->personal-collection (mt/user->id :crowberto)))}
     :model/Dashboard {archived-dash-id :id} {:archived          true
                                              :archived_directly true
                                              :collection_id     (:id (collection/user->personal-collection (mt/user->id :crowberto)))
                                              :creator_id        (mt/user->id :crowberto)}]
    (testing "should include creator info and last edited info"
      (revisions.tu/push-revision!
       {:entity       :model/Dashboard
        :id           crowberto-dash-id
        :user-id      (mt/user->id :crowberto)
        :is-creation? true
        :object       crowberto-dash})
      (is (=? (merge crowberto-dash
                     {:creator {:id          (mt/user->id :crowberto)
                                :email       "crowberto@metabase.com"
                                :first_name  "Crowberto"
                                :last_name   "Corv"
                                :common_name "Crowberto Corv"}}
                     {:last-edit-info {:id         (mt/user->id :crowberto)
                                       :first_name "Crowberto"
                                       :last_name  "Corv"
                                       :email      "crowberto@metabase.com"
                                       :timestamp  true}})
              (-> (m/find-first #(= (:id %) crowberto-dash-id)
                                (mt/user-http-request :crowberto :get 200 "dashboard" :f "mine"))
                  (update-in [:last-edit-info :timestamp] boolean)))))
    (testing "f=all shouldn't return archived dashboards"
      (is (set/subset?
           #{rasta-dash-id crowberto-dash-id}
           (set (map :id (mt/user-http-request :crowberto :get 200 "dashboard" :f "all")))))
      (is (not (set/subset?
                #{archived-dash-id}
                (set (map :id (mt/user-http-request :crowberto :get 200 "dashboard" :f "all"))))))
      (testing "and should respect read perms"
        (is (set/subset?
             #{rasta-dash-id}
             (set (map :id (mt/user-http-request :rasta :get 200 "dashboard" :f "all")))))
        (is (not (set/subset?
                  #{crowberto-dash-id archived-dash-id}
                  (set (map :id (mt/user-http-request :rasta :get 200 "dashboard" :f "all"))))))))
    (testing "f=archvied return archived dashboards"
      (is (= #{archived-dash-id}
             (set (map :id (mt/user-http-request :crowberto :get 200 "dashboard" :f "archived")))))
      (testing "and should return read perms"
        (is (= #{}
               (set (map :id (mt/user-http-request :rasta :get 200 "dashboard" :f "archived")))))))
    (testing "f=mine return dashboards created by caller but do not include archived"
      (let [ids (set (map :id (mt/user-http-request :crowberto :get 200 "dashboard" :f "mine")))]
        (is (contains? ids crowberto-dash-id)      "Should contain Crowberto's dashboard")
        (is (not (contains? ids rasta-dash-id))    "Should not contain Rasta's dashboard")
        (is (not (contains? ids archived-dash-id)) "Should not contain archied dashboard")))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             GET /api/dashboard/:id                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest get-dashboard-test
  (mt/dataset test-data
    (mt/with-column-remappings [orders.user_id people.name]
      (mt/with-test-user :crowberto
        (mt/with-temp
          [:model/Dashboard {dashboard-id :id} {:name             "Test Dashboard"
                                                :creator_id       (mt/user->id :crowberto)
                                                :embedding_params {:id "enabled", :name "enabled", :source "enabled", :user_id "enabled"}
                                                :parameters       [{:name "Id", :slug "id", :id "a", :type :id}
                                                                   {:name "Name", :slug "name", :id "b", :type :category}
                                                                   {:name "Source", :slug "source", :id "c", :type :category}
                                                                   {:name "User", :slug "user_id", :id "d", :type :id}]}
           :model/Card {card-id :id} {:database_id   (mt/id)
                                      :query_type    :native
                                      :name          "test question"
                                      :creator_id    (mt/user->id :crowberto)
                                      :dataset_query {:type     :native
                                                      :native   {:query "SELECT COUNT(*) FROM people WHERE {{id}} AND {{name}} AND {{source}} /* AND {{user_id}} */"
                                                                 :template-tags
                                                                 {"id"      {:name         "id"
                                                                             :display-name "Id"
                                                                             :id           "_id_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :id)
                                                                             :widget-type  :id
                                                                             :default      nil}
                                                                  "name"    {:name         "name"
                                                                             :display-name "Name"
                                                                             :id           "_name_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :name)
                                                                             :widget-type  :category
                                                                             :default      nil}
                                                                  "source"  {:name         "source"
                                                                             :display-name "Source"
                                                                             :id           "_source_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :source)
                                                                             :widget-type  :category
                                                                             :default      nil}
                                                                  "user_id" {:name         "user_id"
                                                                             :display-name "User"
                                                                             :id           "_user_id_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :orders :user_id)
                                                                             :widget-type  :id
                                                                             :default      nil}}}
                                                      :database (mt/id)}}
           :model/DashboardCard _ {:parameter_mappings [{:parameter_id "a", :card_id card-id, :target [:dimension [:template-tag "id"]]}
                                                        {:parameter_id "b", :card_id card-id, :target [:dimension [:template-tag "name"]]}
                                                        {:parameter_id "c", :card_id card-id, :target [:dimension [:template-tag "source"]]}
                                                        {:parameter_id "d", :card_id card-id, :target [:dimension [:template-tag "user_id"]]}]
                                   :card_id            card-id
                                   :dashboard_id       dashboard-id}]
          (is (#'api.dashboard/get-dashboard dashboard-id)))))))

(deftest get-dashboard-creator-test
  (testing "GET /api/dashboard/:id includes the dashboard's creator"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:creator_id (mt/user->id :rasta)}]
      (is (=? {:creator {:id         (mt/user->id :rasta)
                         :email      "rasta@metabase.com"
                         :first_name "Rasta"}}
              (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id)))))))

(deftest get-dashboard-param-fields-has-target-test
  (testing "param-fields for fk has target (#44231)"
    (mt/with-temp
      [:model/Card          {orders-card-id :id}   {:database_id   (mt/id)
                                                    :table_id      (mt/id :orders)
                                                    :dataset_query (mt/mbql-query orders)}
       :model/Dashboard     {dash-id :id} {:parameters [{:name "__ID__", :slug "id", :id "a", :type :id}]}
       :model/DashboardCard _             {:card_id            orders-card-id
                                           :dashboard_id       dash-id
                                           :parameter_mappings [{:parameter_id "__ID__"
                                                                 :card_id      orders-card-id
                                                                 :target       [:dimension (mt/$ids orders $user_id)]}]}]
      (is (=? {"__ID__" [{:id                 (mt/id :orders :user_id)
                          :semantic_type      :type/FK
                          :fk_target_field_id (mt/id :people :id)
                          :target             {:id (mt/id :people :id)
                                               :name_field {:id (mt/id :people :name)}}}]}
              (:param_fields (mt/with-test-user :crowberto
                               (#'api.dashboard/get-dashboard dash-id))))))))

(deftest last-used-parameter-value-test
  (mt/test-helpers-set-global-values!
    (mt/with-temporary-setting-values [synchronous-batch-updates true
                                       dashboards-save-last-used-parameters true]
      (mt/dataset test-data
        (mt/with-column-remappings [orders.user_id people.name]
          (mt/as-admin
            (mt/with-temp
              [:model/Dashboard {dashboard-a-id :id} {:name       "Test Dashboard"
                                                      :creator_id (mt/user->id :crowberto)
                                                      :parameters [{:name    "Name", :slug "name", :id "a" :type :string/contains
                                                                    :default ["default_value"]}]}
               :model/Dashboard {dashboard-b-id :id} {:name       "Test Dashboard"
                                                      :creator_id (mt/user->id :crowberto)
                                                      :parameters [{:name "Name", :slug "name", :id "a" :type :string/contains}]}
               :model/Card {card-id :id} {:database_id   (mt/id)
                                          :query_type    :native
                                          :name          "test question"
                                          :creator_id    (mt/user->id :crowberto)
                                          :dataset_query {:type     :native
                                                          :native   {:query "SELECT COUNT(*) FROM people WHERE {{name}}"
                                                                     :template-tags
                                                                     {"name" {:name         "Name"
                                                                              :display-name "name"
                                                                              :id           "_name_"
                                                                              :type         :dimension
                                                                              :field-id     (mt/id :people :name)
                                                                              :widget-type  :string/contains}}}
                                                          :database (mt/id)}}
               :model/DashboardCard {dashcard-a-id :id} {:parameter_mappings [{:parameter_id "a", :card_id card-id, :target [:dimension [:template-tag "id"]]}]
                                                         :card_id            card-id
                                                         :dashboard_id       dashboard-a-id}
               :model/DashboardCard {dashcard-b-id :id} {:parameter_mappings [{:parameter_id "a", :card_id card-id, :target [:dimension [:template-tag "id"]]}]
                                                         :card_id            card-id
                                                         :dashboard_id       dashboard-b-id}]
              (testing "User's set parameter is saved and sent back in the dashboard response, unique per dashboard."
                ;; api request mimicking a user setting a parameter value
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value ["initial value"]}]})))
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-b-id dashcard-b-id card-id)
                                                 {:parameters [{:id "a" :value ["initial value"]}]})))
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value ["new value"]}]})))
                (is (= {:dashboard-a {:a ["new value"]}
                        :dashboard-b {:a ["initial value"]}}
                       {:dashboard-a (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-a-id)))
                        :dashboard-b (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-b-id)))})))
              (testing "If a User unsets a parameter's value, the default is NOT used."
                ;; api request mimicking a user clearing parameter value, and no default exists
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value nil}]})))
                (is (= {}
                       (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-a-id)))))
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value nil :default ["default value"]}]})))
                (is (= {:a nil}
                       (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-a-id)))))))))))))

(deftest last-used-parameter-value-disabled-test
  (mt/test-helpers-set-global-values!
    (mt/with-temporary-setting-values [synchronous-batch-updates true
                                       dashboards-save-last-used-parameters false]
      (mt/dataset test-data
        (mt/with-column-remappings [orders.user_id people.name]
          (mt/as-admin
            (mt/with-temp
              [:model/Dashboard {dashboard-a-id :id} {:name       "Test Dashboard"
                                                      :creator_id (mt/user->id :crowberto)
                                                      :parameters [{:name    "Name", :slug "name", :id "a" :type :string/contains
                                                                    :default ["default_value"]}]}
               :model/Dashboard {dashboard-b-id :id} {:name       "Test Dashboard"
                                                      :creator_id (mt/user->id :crowberto)
                                                      :parameters [{:name "Name", :slug "name", :id "a" :type :string/contains}]}
               :model/Card {card-id :id} {:database_id   (mt/id)
                                          :query_type    :native
                                          :name          "test question"
                                          :creator_id    (mt/user->id :crowberto)
                                          :dataset_query {:type     :native
                                                          :native   {:query "SELECT COUNT(*) FROM people WHERE {{name}}"
                                                                     :template-tags
                                                                     {"name" {:name         "Name"
                                                                              :display-name "name"
                                                                              :id           "_name_"
                                                                              :type         :dimension
                                                                              :field-id     (mt/id :people :name)
                                                                              :widget-type  :string/contains}}}
                                                          :database (mt/id)}}
               :model/DashboardCard {dashcard-a-id :id} {:parameter_mappings [{:parameter_id "a", :card_id card-id, :target [:dimension [:template-tag "id"]]}]
                                                         :card_id            card-id
                                                         :dashboard_id       dashboard-a-id}
               :model/DashboardCard {dashcard-b-id :id} {:parameter_mappings [{:parameter_id "a", :card_id card-id, :target [:dimension [:template-tag "id"]]}]
                                                         :card_id            card-id
                                                         :dashboard_id       dashboard-b-id}]
              (testing "User's set parameter is not saved when saving is disabled"
                ;; api request mimicking a user setting a parameter value
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value ["initial value"]}]})))
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-b-id dashcard-b-id card-id)
                                                 {:parameters [{:id "a" :value ["initial value"]}]})))
                (is (some? (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query" dashboard-a-id dashcard-a-id card-id)
                                                 {:parameters [{:id "a" :value ["new value"]}]})))
                (is (= {:dashboard-a nil
                        :dashboard-b nil}
                       {:dashboard-a (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-a-id)))
                        :dashboard-b (:last_used_param_values (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-b-id)))}))))))))))

(deftest fetch-dashboard-test
  (testing "GET /api/dashboard/:id"
    (testing "fetch a dashboard WITH a dashboard card on it"
      (mt/with-temp [:model/Dashboard           {dashboard-id :id
                                                 :as          dashboard}    {:name "Test Dashboard"}
                     :model/Card                {card-id :id
                                                 :as     card}         {:name "Dashboard Test Card"}
                     :model/DashboardTab {dashtab-id :id}   {:name "Test Dashboard Tab" :position 0 :dashboard_id dashboard-id}
                     :model/DashboardCard       dashcard           {:dashboard_id dashboard-id :card_id card-id :dashboard_tab_id dashtab-id}
                     :model/User                {user-id :id}      {:first_name "Test" :last_name "User"
                                                                    :email      "test@example.com"}
                     :model/Revision            _                  {:user_id  user-id
                                                                    :model    "Dashboard"
                                                                    :model_id dashboard-id
                                                                    :object   (revision/snapshot :model/Dashboard dashboard)}]
        (with-dashboards-in-readable-collection! [dashboard-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (is (=? {:name                       "Test Dashboard"
                     :creator_id                 (mt/user->id :rasta)
                     :collection                 true
                     :collection_id              true
                     :collection_authority_level nil
                     :can_write                  false
                     :param_fields               {}
                     :last-edit-info             {:timestamp true :id true :first_name "Test" :last_name "User" :email "test@example.com"}
                     :tabs                       [{:name "Test Dashboard Tab" :position 0 :id dashtab-id :dashboard_id dashboard-id}]
                     :dashcards                  [{:size_x                     4
                                                   :size_y                     4
                                                   :col                        0
                                                   :row                        0
                                                   :collection_authority_level nil
                                                   :updated_at                 true
                                                   :created_at                 true
                                                   :entity_id                  (:entity_id dashcard)
                                                   :parameter_mappings         []
                                                   :visualization_settings     {}
                                                   :dashboard_tab_id           dashtab-id
                                                   :card                       (merge api.card-test/card-defaults-no-hydrate
                                                                                      {:name                   "Dashboard Test Card"
                                                                                       :creator_id             (mt/user->id :rasta)
                                                                                       :can_write              false ;; hydrate :can_write for issue #35077
                                                                                       :collection_id          true
                                                                                       :display                "table"
                                                                                       :entity_id              (:entity_id card)
                                                                                       :visualization_settings {}
                                                                                       :result_metadata        nil})
                                                   :series                     []}]}
                    (dashboard-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id)))))))))))

(deftest fetch-dashboard-test-2
  (testing "GET /api/dashboard/:id"
    (testing "a dashboard that has link cards on it"
      (let [link-card-info-from-resp
            (fn [resp]
              (->> resp
                   :dashcards
                   (map (fn [dashcard] (or (get-in dashcard [:visualization_settings :link :entity])
                                           ;; get for link card
                                           (get-in dashcard [:visualization_settings :link]))))))]
        (mt/with-temp
          [:model/Dashboard dashboard {:name "Test Dashboard"}]
          (dashboard-subscription-test/with-link-card-fixture-for-dashboard dashboard [{:keys [collection-id
                                                                                               database-id
                                                                                               table-id
                                                                                               dashboard-id
                                                                                               card-id
                                                                                               model-id]}]
            (is (= [{:id collection-id :model "collection" :name "Linked collection name"  :description "Linked collection desc"  :display nil
                     :db_id nil   :collection_id     nil}
                    {:id database-id   :model "database"  :name "Linked database name"  :description "Linked database desc"  :display nil
                     :db_id nil   :collection_id     nil}
                    {:id table-id      :model "table"     :name "Linked table dname" :description "Linked table desc"     :display nil
                     :db_id database-id :collection_id     nil}
                    {:id dashboard-id  :model "dashboard" :name "Linked Dashboard name" :description "Linked Dashboard desc" :display nil
                     :db_id nil   :collection_id     collection-id}
                    {:id card-id  :model "card"      :name "Linked card name"      :description "Linked card desc"      :display "bar"
                     :db_id nil   :collection_id     collection-id}
                    {:id model-id :model "dataset"   :name "Linked model name"     :description "Linked model desc"     :display "table"
                     :db_id nil   :collection_id     collection-id}
                    {:url "https://metabase.com"}]
                   (link-card-info-from-resp
                    (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (:id dashboard))))))
            (testing "should return restricted if user doesn't have permission to view the models"
              (mt/with-no-data-perms-for-all-users!
                (is (= #{{:restricted true} {:url "https://metabase.com"}}
                       (set (link-card-info-from-resp
                             (mt/user-http-request :lucky :get 200 (format "dashboard/%d" (:id dashboard)))))))))))))))

(deftest fetch-dashboard-test-3
  (testing "GET /api/dashboard/:id"
    (testing "fetch a dashboard with a param in it"
      (mt/with-temp [:model/Table         {table-id :id} {}
                     :model/Field         {field-id :id display-name :display_name} {:table_id table-id}

                     :model/Dashboard     {dashboard-id :id} {:name "Test Dashboard"}
                     :model/Card          {card-id :id
                                           :as     card}     {:name "Dashboard Test Card"}
                     :model/DashboardCard dashcard           {:dashboard_id       dashboard-id
                                                              :card_id            card-id
                                                              :parameter_mappings [{:card_id      1
                                                                                    :parameter_id "foo"
                                                                                    :target       [:dimension [:field field-id nil]]}]}]
        (with-dashboards-in-readable-collection! [dashboard-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (is (=? {:name                       "Test Dashboard"
                     :creator_id                 (mt/user->id :rasta)
                     :collection_id              true
                     :collection_authority_level nil
                     :can_write                  false
                     :param_fields               {:foo [{:id               field-id
                                                         :table_id         table-id
                                                         :display_name     display-name
                                                         :base_type        "type/Text"
                                                         :semantic_type    nil
                                                         :has_field_values "search"
                                                         :name_field       nil
                                                         :dimensions       []}]}
                     :tabs                       []
                     :dashcards                  [{:size_x                     4
                                                   :size_y                     4
                                                   :col                        0
                                                   :row                        0
                                                   :updated_at                 true
                                                   :created_at                 true
                                                   :entity_id                  (:entity_id dashcard)
                                                   :collection_authority_level nil
                                                   :parameter_mappings         [{:card_id      1
                                                                                 :parameter_id "foo"
                                                                                 :target       ["dimension" ["field" field-id nil]]}]
                                                   :visualization_settings     {}
                                                   :dashboard_tab_id           nil
                                                   :card                       (merge api.card-test/card-defaults-no-hydrate
                                                                                      {:name                   "Dashboard Test Card"
                                                                                       :creator_id             (mt/user->id :rasta)
                                                                                       :collection_id          true
                                                                                       :collection             false
                                                                                       :entity_id              (:entity_id card)
                                                                                       :display                "table"
                                                                                       :query_type             nil
                                                                                       :visualization_settings {}
                                                                                       :result_metadata        nil})
                                                   :series                     []}]}
                    (dashboard-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id)))))))))))

(deftest fetch-dashboard-test-4
  (testing "GET /api/dashboard/:id"
    (testing "fetch a dashboard from an official collection includes the collection type"
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:name "Test Dashboard"}
                     :model/Card          {card-id :id}      {:name "Dashboard Test Card"}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id, :card_id card-id}]
        (with-dashboards-in-readable-collection! [dashboard-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (is (nil?
                 (-> (dashboard-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id)))
                     :collection_authority_level)))
            (let [collection-id (:collection_id (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id)))]
              (collection/update-collections! [{:id collection-id :authority_level "official"}] nil))
            (is (= "official"
                   (-> (dashboard-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id)))
                       :collection_authority_level)))))))))

(deftest fetch-dashboard-permissions-test
  (testing "GET /api/dashboard/:id"
    (testing "Fetch Dashboard with a series, should fail if the User doesn't have access to the Collection"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection          {coll-id :id}      {:name "Collection 1"}
                       :model/Dashboard           {dashboard-id :id} {:name       "Test Dashboard"
                                                                      :creator_id (mt/user->id :crowberto)}
                       :model/Card                {card-id :id}      {:name          "Dashboard Test Card"
                                                                      :collection_id coll-id}
                       :model/Card                {card-id2 :id}     {:name          "Dashboard Test Card 2"
                                                                      :collection_id coll-id}
                       :model/DashboardCard       {dbc_id :id}       {:dashboard_id dashboard-id, :card_id card-id}
                       :model/DashboardCardSeries _                  {:dashboardcard_id dbc_id, :card_id card-id2
                                                                      :position         0}]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "dashboard/%d" dashboard-id)))))))))

;;; ------------------------------------------- PDF export ----------------------------------------------------------

;; The actual server-side render is exercised by metabase.channel.render.pdf-test (golden + smoke tests); here we
;; stub it so these tests cover only the HTTP contract: parameter threading, paper size, and content negotiation.
(deftest dashboard-pdf-test
  (testing "POST /api/dashboard/:id/pdf"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:name "My Bird Dashboard"}]
      (let [calls    (atom [])
            fake-pdf (.getBytes "%PDF-1.4 fake")]
        (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                    (fn [dashboard-id user-id parameters paper-key]
                                      (swap! calls conj {:dashboard-id dashboard-id
                                                         :user-id      user-id
                                                         :parameters   parameters
                                                         :paper-key    paper-key})
                                      fake-pdf)]
          (testing "defaults to empty parameters and A4, streaming a non-empty PDF body"
            (reset! calls [])
            (let [resp (mt/user-http-request :rasta :post 200 (format "dashboard/%d/pdf" dash-id)
                                             {:request-options {:as :byte-array}}
                                             {})]
              (is (pos? (count resp)))
              (is (= [{:dashboard-id dash-id
                       :user-id      (mt/user->id :rasta)
                       :parameters   []
                       :paper-key    :a4}]
                     @calls))))
          (testing "threads parameter overrides (array form) and paper_size through to the renderer"
            (reset! calls [])
            (mt/user-http-request :rasta :post 200 (format "dashboard/%d/pdf" dash-id)
                                  {:request-options {:as :byte-array}}
                                  {:parameters [{:id "p1" :value "CA"}]
                                   :paper_size "letter"})
            (is (= [{:id "p1" :value "CA"}] (:parameters (first @calls))))
            (is (= :letter (:paper-key (first @calls)))))
          (testing "accepts parameters as a JSON-encoded string (for <form>-driven downloads)"
            (reset! calls [])
            (mt/user-http-request :rasta :post 200 (format "dashboard/%d/pdf" dash-id)
                                  {:request-options {:as :byte-array}}
                                  {:parameters (json/encode [{:id "p1" :value "NY"}])})
            (is (= [{:id "p1" :value "NY"}] (:parameters (first @calls)))))
          (testing "a JSON string that is valid JSON but not a well-formed parameter list is a 400 (not a 500)"
            ;; an object instead of an array
            (is (mt/user-http-request :rasta :post 400 (format "dashboard/%d/pdf" dash-id)
                                      {:parameters (json/encode {:id "p1" :value "x"})}))
            ;; an array whose entry is missing the required :id
            (is (mt/user-http-request :rasta :post 400 (format "dashboard/%d/pdf" dash-id)
                                      {:parameters (json/encode [{:value "x"}])})))
          (testing "rejects an invalid paper_size"
            (mt/user-http-request :rasta :post 400 (format "dashboard/%d/pdf" dash-id)
                                  {:paper_size "a3"})))))))

(deftest dashboard-pdf-permissions-test
  (testing "POST /api/dashboard/:id/pdf requires read permission on the dashboard"
    (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf (fn [& _] (.getBytes "x"))]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll-id :id} {:name "No-read Collection"}
                       :model/Dashboard  {dash-id :id} {:collection_id coll-id}]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 (format "dashboard/%d/pdf" dash-id) {}))))))))

(deftest put-dashboard-hides-unreadable-cards-test
  (testing "PUT /api/dashboard/:id should hide card details from collections the user cannot access (#UXW-3571)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection    {accessible-coll-id :id} {:name "Accessible Collection"}
                     :model/Collection    {restricted-coll-id :id} {:name "Restricted Collection"}
                     :model/Card          {readable-card-id :id}   {:name          "Readable Card"
                                                                    :collection_id accessible-coll-id
                                                                    :dataset_query (mt/mbql-query venues)}
                     :model/Card          {restricted-card-id :id} {:name          "Restricted Card"
                                                                    :collection_id restricted-coll-id
                                                                    :dataset_query (mt/mbql-query venues)}
                     :model/Dashboard     {dashboard-id :id}       {:name          "Test Dashboard"
                                                                    :collection_id accessible-coll-id}
                     :model/DashboardCard _                        {:dashboard_id dashboard-id
                                                                    :card_id      readable-card-id}
                     :model/DashboardCard _                        {:dashboard_id dashboard-id
                                                                    :card_id      restricted-card-id}]
        ;; Grant read+write to accessible collection, no access to restricted collection
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) accessible-coll-id)
        (let [get-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id))
              put-response (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                                 {:name "Test Dashboard"})
              get-cards    (set (map :card (:dashcards get-response)))
              put-cards    (set (map :card (:dashcards put-response)))]
          (letfn [(restricted-card [cards]
                    (first (filter #(= (:id %) restricted-card-id) cards)))
                  (sensitive-keys [card]
                    (select-keys card [:name :dataset_query :collection_id :creator_id :result_metadata :database_id]))]
            (testing "GET hides restricted card details"
              (is (empty? (sensitive-keys (restricted-card get-cards)))
                  "Restricted card should not contain sensitive fields"))
            (testing "PUT hides restricted card details the same way as GET"
              (is (empty? (sensitive-keys (restricted-card put-cards)))
                  "Restricted card should not contain sensitive fields"))
            (testing "PUT and GET return the same card representations for restricted cards"
              (is (= (restricted-card get-cards) (restricted-card put-cards))))))))))

(deftest fetch-dashboard-in-personal-collection-test
  (testing "GET /api/dashboard/:id"
    (let [crowberto-personal-coll (t2/select-one :model/Collection :personal_owner_id (mt/user->id :crowberto))]
      (mt/with-temp
        [:model/Dashboard {dash-id :id} {:collection_id (:id crowberto-personal-coll)}]
        (is (= (assoc crowberto-personal-coll :is_personal true :effective_location "/")
               (:collection (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" dash-id)))))))))

(deftest dashboard-entity-id-test
  (testing "Dashboard endpoints accept entity IDs"
    (mt/with-temp [:model/Dashboard {dashboard-id :id dashboard-entity-id :entity_id}
                   {:name "Test Dashboard"}]
      (with-dashboards-in-readable-collection! [dashboard-id]
        (testing "GET /api/dashboard/:id works with entity ID"
          (is (=? {:name "Test Dashboard"}
                  (dashboard-response (mt/user-http-request :rasta :get 200 (str "dashboard/" dashboard-entity-id))))))
        (testing "GET /api/dashboard/:id/query_metadata works with entity ID"
          (is (map? (mt/user-http-request :rasta :get 200
                                          (str "dashboard/" dashboard-entity-id "/query_metadata")))))))))

(deftest ^:parallel fetch-a-dashboard-with-param-linked-to-a-field-filter-that-is-not-existed
  (testing "when fetching a dashboard that has a param linked to a field filter that no longer exists, we shouldn't throw an error (#15494)"
    (mt/with-temp
      [:model/Card          {card-id :id} {:name "Native card"
                                           :database_id   (mt/id)
                                           :dataset_query (mt/native-query
                                                           {:query "SELECT category FROM products LIMIT 10;"})
                                           :type          :model}
       :model/Dashboard     {dash-id :id} {:parameters [{:name      "Text"
                                                         :slug      "text"
                                                         :id        "_TEXT_"
                                                         :type      :string/=
                                                         :sectionId "string"}]}
       :model/DashboardCard {}            {:dashboard_id       dash-id
                                           :card_id            card-id
                                           :parameter_mappings [{:parameter_id "_TEXT_"
                                                                 :card_id      card-id
                                                                 :target       [:dimension [:template-tag "not-existed-filter"]]}]}]
      (mt/with-log-messages-for-level [messages [metabase.parameters.params :trace]]
        (is (some? (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id))))
        (is (=? [{:level   :trace
                  :message "Could not find matching Field ID for target template tag"}]
                (messages)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             PUT /api/dashboard/:id                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest update-dashboard-test
  (testing "PUT /api/dashboard/:id"
    (mt/test-helpers-set-global-values!
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Test Dashboard"}]
          (with-dashboards-in-writeable-collection! [dashboard-id]
            (testing "GET before update"
              (is (=? {:name          "Test Dashboard"
                       :creator_id    (mt/user->id :rasta)
                       :collection    false
                       :collection_id true}
                      (dashboard-response (t2/select-one :model/Dashboard :id dashboard-id)))))
            (testing "PUT response"
              (let [put-response (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                                       {:name        "My Cool Dashboard"
                                                        :description "Some awesome description"
                                                        :cache_ttl   1234
                                                        ;; these things should fail to update
                                                        :creator_id  (mt/user->id :trashbird)})
                    get-response (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id))]
                (is (=? {:name           "My Cool Dashboard"
                         :dashcards      []
                         :tabs           []
                         :description    "Some awesome description"
                         :creator_id     (mt/user->id :rasta)
                         :cache_ttl      1234
                         :last-edit-info {:timestamp true :id true :first_name "Rasta"
                                          :last_name "Toucan" :email "rasta@metabase.com"}
                         :collection     true
                         :collection_id  true}
                        (dashboard-response put-response)))
                (testing "A PUT should return the updated value so a follow-on GET is not needed (#34828)"
                  (is (= (update put-response :last-edit-info dissoc :timestamp)
                         (update get-response :last-edit-info dissoc :timestamp))))))
            (testing "GET after update"
              (is (=? {:name          "My Cool Dashboard"
                       :description   "Some awesome description"
                       :cache_ttl     1234
                       :creator_id    (mt/user->id :rasta)
                       :collection    false
                       :collection_id true
                       :view_count    1}
                      (dashboard-response (t2/select-one :model/Dashboard :id dashboard-id)))))
            (testing "No-op PUT: Do not return 500"
              (mt/with-temp [:model/Card {card-id :id} {}
                             :model/DashboardCard dashcard {:card_id card-id, :dashboard_id dashboard-id}]
                ;; so, you can't actually set `:cards` with THIS endpoint (you have to use PUT /api/dashboard/:id/cards)
                ;; but the e2e tests are trying to do it. With Toucan 1, it would silently do nothing and return truthy for
                ;; whatever reason (I'm guessing it was a bug?) if you did something like (update! Dashboard 1 {}). Toucan 2
                ;; returns falsey, since it doesn't do anything, which is what Toucan 1 SAID it was supposed to do.
                ;;
                ;; In the interest of un-busting the e2e tests let's just check to make sure the endpoint no-ops
                (is (=? {:id dashboard-id}
                        (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                              {:cards [(select-keys dashcard [:id :card_id :row_col :size_x :size_y])]})))))))
        (testing "auto_apply_filters test"
          (doseq [enabled? [true false]]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name               "Test Dashboard"
                                                                :auto_apply_filters enabled?}]
              (testing "Can set it"
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:auto_apply_filters (not enabled?)})
                (is (= (not enabled?)
                       (t2/select-one-fn :auto_apply_filters :model/Dashboard :id dashboard-id))))
              (testing "If not in put it is not changed"
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:description "foo"})
                (is (= (not enabled?)
                       (t2/select-one-fn :auto_apply_filters :model/Dashboard :id dashboard-id)))))))))))

(deftest update-dashboard-guide-columns-test
  (testing "PUT /api/dashboard/:id"
    (testing "allow `:caveats` and `:points_of_interest` to be empty strings, and `:show_in_getting_started` should be a boolean"
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Test Dashboard"}]
        (with-dashboards-in-writeable-collection! [dashboard-id]
          (is (=? {:name                    "Test Dashboard"
                   :creator_id              (mt/user->id :rasta)
                   :collection              true
                   :collection_id           true
                   :dashcards               []
                   :tabs                    []
                   :caveats                 ""
                   :points_of_interest      ""
                   :cache_ttl               1337
                   :last-edit-info
                   {:timestamp true, :id true, :first_name "Rasta"
                    :last_name "Toucan", :email "rasta@metabase.com"}
                   :show_in_getting_started true}
                  (dashboard-response (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                                            {:caveats                 ""
                                                             :points_of_interest      ""
                                                             :cache_ttl               1337
                                                             :show_in_getting_started true})))))))))

(deftest update-dashboard-clear-description-test
  (testing "PUT /api/dashboard/:id"
    (testing "Can we clear the description of a Dashboard? (#4738)"
      (mt/with-temp [:model/Dashboard dashboard {:description "What a nice Dashboard"}]
        (with-dashboards-in-writeable-collection! [dashboard]
          (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard)) {:description nil})
          (is (= nil
                 (t2/select-one-fn :description :model/Dashboard :id (u/the-id dashboard))))
          (testing "Set to a blank description"
            (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard)) {:description ""})
            (is (= ""
                   (t2/select-one-fn :description :model/Dashboard :id (u/the-id dashboard))))))))))

(deftest update-dashboard-change-collection-id-test
  (testing "PUT /api/dashboard/:id"
    (testing "Can we change the Collection a Dashboard is in (assuming we have the permissions to do so)?"
      (dashboard-test/with-dash-in-collection! [_db collection dash]
        (mt/with-temp [:model/Collection new-collection]
          ;; grant Permissions for both new and old collections
          (doseq [coll [collection new-collection]]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll))
          ;; now make an API call to move collections
          (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dash)) {:collection_id (u/the-id new-collection)})
          ;; Check to make sure the ID has changed in the DB
          (is (= (t2/select-one-fn :collection_id :model/Dashboard :id (u/the-id dash))
                 (u/the-id new-collection))))))))

(deftest update-dashboard-change-collection-id-test-2
  (testing "PUT /api/dashboard/:id"
    (testing "if we don't have the Permissions for the old collection, we should get an Exception"
      (mt/with-non-admin-groups-no-root-collection-perms
        (dashboard-test/with-dash-in-collection! [_db _collection dash]
          (mt/with-temp [:model/Collection new-collection]
            ;; grant Permissions for only the *new* collection
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) new-collection)
            ;; now make an API call to move collections. Should fail
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 (str "dashboard/" (u/the-id dash))
                                         {:collection_id (u/the-id new-collection)})))))))))

(deftest update-dashboard-change-collection-id-test-3
  (testing "PUT /api/dashboard/:id"
    (testing "if we don't have the Permissions for the new collection, we should get an Exception"
      (mt/with-non-admin-groups-no-root-collection-perms
        (dashboard-test/with-dash-in-collection! [_db collection dash]
          (mt/with-temp [:model/Collection new-collection]
            ;; grant Permissions for only the *old* collection
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            ;; now make an API call to move collections. Should fail
            (is (=? "You don't have permissions to do that."
                    (mt/user-http-request :rasta :put 403 (str "dashboard/" (u/the-id dash))
                                          {:collection_id (u/the-id new-collection)})))))))))

(deftest update-dashboard-width-setting-test
  (testing "PUT /api/dashboard/:id"
    (testing "We can change the dashboard's width between 'fixed' and 'full' settings."
      (mt/with-temp [:model/Dashboard dashboard {}]
        (with-dashboards-in-writeable-collection! [dashboard]
          (testing "the default dashboard width value is 'fixed'."
            (is (= "fixed"
                   (t2/select-one-fn :width :model/Dashboard :id (u/the-id dashboard)))))
          (testing "changing the width setting to 'full' works."
            (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard)) {:width "full"})
            (is (= "full"
                   (t2/select-one-fn :width :model/Dashboard :id (u/the-id dashboard)))))
          (testing "values that are not 'fixed' or 'full' error."
            (is (=? {:specific-errors {:width ["should be either \"fixed\" or \"full\", received: 1200"]}
                     :errors          {:width "enum of fixed, full"}}
                    (mt/user-http-request :rasta :put 400 (str "dashboard/" (u/the-id dashboard)) {:width 1200})))))))))

(deftest update-dashboard-add-time-granularity-param
  (testing "PUT /api/dashboard/:id"
    (testing "We can add a time granularity parameter to a dashboard"
      (mt/with-temp [:model/Dashboard dashboard {}]
        (with-dashboards-in-writeable-collection! [dashboard]
          (testing "the dashboard starts with no parameters."
            (is (= []
                   (t2/select-one-fn :parameters :model/Dashboard :id (u/the-id dashboard)))))
          (testing "adding a new time granularity parameter works."
            (let [params [{:name      "Time Unit"
                           :slug      "time_unit"
                           :id        "927e929"
                           :type      :temporal-unit
                           :sectionId "temporal-unit"
                           :temporal_units [:week :month]}]]
              (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard)) {:parameters params})
              (is (= params
                     (t2/select-one-fn :parameters :model/Dashboard :id (u/the-id dashboard))))))
          (testing "Update dashboard with parameters works (#50371)"
            (let [put-response (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard))
                                                     {:archived :true})]
              (is (=? {:archived true
                       :parameters
                       [{:name      "Time Unit"
                         :slug      "time_unit"
                         :id        "927e929"
                         :type      "temporal-unit"
                         :sectionId "temporal-unit"
                         :temporal_units ["week" "month"]}]}
                      put-response)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    UPDATING DASHBOARD CARD IN DASHCARD                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest update-dashcard-reference-in-dashboard-test
  (testing "PUT /api/dashboard/:id"
    (testing "Let creators swap out dashboard questions with a different question (#36497)"
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Test Dashboard"}
                     :model/Card {card-id        :id
                                  card-entity-id :entity_id} {:name "Original Card"}
                     :model/DashboardCard {dashcard-entity-id :entity_id
                                           :as                dashcard} {:dashboard_id dashboard-id
                                                                         :card_id      card-id}]
        (let [{original-dashcard-entity-id          :entity_id
               {original-card-entity-id :entity_id} :card} (-> (mt/user-http-request :rasta :get 200 (str "dashboard/" dashboard-id))
                                                               dashboard-response
                                                               (get-in [:dashcards 0]))]
          (testing "Check that the before state is as expected -- it looks just like our fixture data"
            (testing "Before the update the dashcard is the same as the one we started with"
              (is (= dashcard-entity-id original-dashcard-entity-id)))
            (testing "Before the update, the card on the dashcard is the "
              (is (= card-entity-id original-card-entity-id))))
          (mt/with-temp [:model/Card {new-card-id            :id
                                      swapped-card-entity-id :entity_id} {:name "Swapped Card"}]
            ;; Update the card_id.
            (let [updated-card-payload {:dashcards [(assoc
                                                     (select-keys dashcard [:id :entity_id :size_x :size_y :row :col])
                                                     :card_id new-card-id)]}
                  {updated-dashcard-entity-id          :entity_id
                   {updated-card-entity-id :entity_id} :card} (-> (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                                                                        updated-card-payload)
                                                                  dashboard-response
                                                                  (get-in [:dashcards 0]))]
              (testing "After the update the dashcard is the same as the one we started with"
                (is (= dashcard-entity-id updated-dashcard-entity-id)))
              (testing "After the update, the card on the dashcard is updated to our newly swapped card"
                (is (= swapped-card-entity-id updated-card-entity-id))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    UPDATING DASHBOARD COLLECTION POSITIONS                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest update-dashboard-change-collection-position-test
  (testing "PUT /api/dashboard/:id"
    (testing "Can we change the Collection position of a Dashboard?"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection collection {}
                       :model/Dashboard  dashboard {:collection_id (u/the-id collection)}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard))
                                {:collection_position 1})
          (is (= 1
                 (t2/select-one-fn :collection_position :model/Dashboard :id (u/the-id dashboard))))
          (testing "...and unset (unpin) it as well?"
            (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard))
                                  {:collection_position nil})
            (is (= nil
                   (t2/select-one-fn :collection_position :model/Dashboard :id (u/the-id dashboard))))))
        (testing "we shouldn't be able to if we don't have permissions for the Collection"
          (mt/with-temp [:model/Collection collection {}
                         :model/Dashboard  dashboard {:collection_id (u/the-id collection)}]
            (mt/user-http-request :rasta :put 403 (str "dashboard/" (u/the-id dashboard))
                                  {:collection_position 1})
            (is (= nil
                   (t2/select-one-fn :collection_position :model/Dashboard :id (u/the-id dashboard)))))
          (mt/with-temp [:model/Collection collection {}
                         :model/Dashboard  dashboard {:collection_id (u/the-id collection), :collection_position 1}]
            (mt/user-http-request :rasta :put 403 (str "dashboard/" (u/the-id dashboard))
                                  {:collection_position nil})
            (is (= 1
                   (t2/select-one-fn :collection_position :model/Dashboard :id (u/the-id dashboard))))))))))

(deftest update-dashboard-position-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (letfn [(move-dashboard! [dashboard new-position]
                (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id dashboard))
                                      {:collection_position new-position}))
              (items []
                (api.card-test/get-name->collection-position :rasta collection))]
        (testing "Check that we can update a dashboard's position in a collection of only dashboards"
          (api.card-test/with-ordered-items collection [:model/Dashboard a
                                                        :model/Dashboard b
                                                        :model/Dashboard c
                                                        :model/Dashboard d]
            (move-dashboard! b 4)
            (is (= {"a" 1, "c" 2, "d" 3, "b" 4}
                   (items)))))
        (testing "Check that updating a dashboard at position 3 to position 1 will increment the positions before 3, not after"
          (api.card-test/with-ordered-items collection [:model/Card      a
                                                        :model/Pulse     b
                                                        :model/Dashboard c
                                                        :model/Dashboard d]
            (move-dashboard! c 1)
            (is (= {"c" 1, "a" 2, "b" 3, "d" 4}
                   (items)))))
        (testing "Check that updating position 1 to 3 will cause b and c to be decremented"
          (api.card-test/with-ordered-items collection [:model/Dashboard a
                                                        :model/Card      b
                                                        :model/Pulse     c
                                                        :model/Dashboard d]
            (move-dashboard! a 3)
            (is (= {"b" 1, "c" 2, "a" 3, "d" 4}
                   (items)))))
        (testing "Check that updating position 1 to 4 will cause a through c to be decremented"
          (api.card-test/with-ordered-items collection [:model/Dashboard a
                                                        :model/Card      b
                                                        :model/Pulse     c
                                                        :model/Pulse     d]
            (move-dashboard! a 4)
            (is (= {"b" 1, "c" 2, "d" 3, "a" 4}
                   (items)))))
        (testing "Check that updating position 4 to 1 will cause a through c to be incremented"
          (api.card-test/with-ordered-items collection [:model/Card      a
                                                        :model/Pulse     b
                                                        :model/Card      c
                                                        :model/Dashboard d]
            (move-dashboard! d 1)
            (is (= {"d" 1, "a" 2, "b" 3, "c" 4}
                   (items)))))))))

(deftest move-dashboard-to-different-collection-test
  (testing "Check that moving a dashboard to another collection will fixup both collections"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection-1 {}
                     :model/Collection collection-2 {}]
        (api.card-test/with-ordered-items collection-1 [:model/Dashboard a
                                                        :model/Card      b
                                                        :model/Card      c
                                                        :model/Pulse     d]
          (api.card-test/with-ordered-items collection-2 [:model/Pulse     e
                                                          :model/Pulse     f
                                                          :model/Dashboard g
                                                          :model/Card      h]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-1)
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-2)
            ;; Move the first dashboard in collection-1 to collection-1
            (mt/user-http-request :rasta :put 200 (str "dashboard/" (u/the-id a))
                                  {:collection_position 1, :collection_id (u/the-id collection-2)})
            ;; "a" should now be gone from collection-1 and all the existing dashboards bumped down in position
            (testing "original collection"
              (is (= {"b" 1
                      "c" 2
                      "d" 3}
                     (api.card-test/get-name->collection-position :rasta collection-1))))
            ;; "a" is now first, all other dashboards in collection-2 bumped down 1
            (testing "new collection"
              (is (= {"a" 1
                      "e" 2
                      "f" 3
                      "g" 4
                      "h" 5}
                     (api.card-test/get-name->collection-position :rasta collection-2))))))))))

(deftest insert-dashboard-increment-existing-collection-position-test
  (testing "POST /api/dashboard"
    (testing "Check that adding a new Dashboard at Collection position 3 will increment position of the existing item at position 3"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection collection]
          (mt/with-model-cleanup [:model/Dashboard]
            (api.card-test/with-ordered-items collection [:model/Card  a
                                                          :model/Pulse b
                                                          :model/Card  d]
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
              (is (= {"a" 1
                      "b" 2
                      "d" 3}
                     (api.card-test/get-name->collection-position :rasta collection)))
              (mt/user-http-request :rasta :post 200 "dashboard" {:name                "c"
                                                                  :collection_id       (u/the-id collection)
                                                                  :collection_position 3})
              (is (= {"a" 1
                      "b" 2
                      "c" 3
                      "d" 4}
                     (api.card-test/get-name->collection-position :rasta collection))))))))))

(deftest insert-dashboard-no-position-test
  (testing "POST /api/dashboard"
    (testing "Check that adding a new Dashboard without a position, leaves the existing positions unchanged"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection collection]
          (api.card-test/with-ordered-items collection [:model/Dashboard a
                                                        :model/Card      b
                                                        :model/Pulse     d]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (is (= {"a" 1
                    "b" 2
                    "d" 3}
                   (api.card-test/get-name->collection-position :rasta collection)))
            (mt/with-model-cleanup [:model/Dashboard]
              (mt/user-http-request :rasta :post 200 "dashboard" {:name          "c"
                                                                  :collection_id (u/the-id collection)})
              (is (= {"a" 1
                      "b" 2
                      "c" nil
                      "d" 3}
                     (api.card-test/get-name->collection-position :rasta collection))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           DELETE /api/dashboard/:id                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest delete-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id}]
    (with-dashboards-in-writeable-collection! [dashboard-id]
      (is (= nil
             (mt/user-http-request :rasta :delete 204 (format "dashboard/%d" dashboard-id))))
      (is (= nil
             (t2/select-one :model/Dashboard :id dashboard-id))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         POST /api/dashboard/:id/copy                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest copy-dashboard-test
  (mt/with-model-cleanup [:model/Dashboard]
    (testing "POST /api/dashboard/:id/copy"
      (testing "A plain copy with nothing special"
        (mt/with-temp [:model/Dashboard dashboard {:name        "Test Dashboard"
                                                   :description "A description"
                                                   :width       "full"
                                                   :creator_id  (mt/user->id :rasta)}]
          (let [response (mt/user-http-request :rasta :post 200 (format "dashboard/%d/copy" (:id dashboard)))]
            (is (=? {:name          "Test Dashboard"
                     :description   "A description"
                     :width         "full"
                     :creator_id    (mt/user->id :rasta)
                     :collection    false
                     :collection_id false}
                    (dashboard-response response)))
            (is (some? (:entity_id response)))
            (is (not=  (:entity_id dashboard) (:entity_id response))
                "The copy should have a new entity ID generated")))))))

(deftest copy-dashboard-keeps-inaccessible-timeline-selection-test
  (testing "POST /api/dashboard/:id/copy deep copies a card whose selected timeline the user cannot read"
    (mt/with-model-cleanup [:model/Dashboard :model/Card]
      (mt/with-temp [:model/Collection collection {}
                     :model/Timeline timeline {:collection_id (:id collection)}
                     :model/Card card {:dataset_query          (mt/mbql-query venues)
                                       :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard dashboard {}
                     :model/DashboardCard _ {:dashboard_id (:id dashboard) :card_id (:id card)}]
        (perms/revoke-collection-permissions! (perms-group/all-users) collection)
        (let [response       (mt/user-http-request :rasta :post 200 (format "dashboard/%d/copy" (:id dashboard))
                                                   {:is_deep_copy true})
              copied-card-id (t2/select-one-fn :card_id :model/DashboardCard :dashboard_id (:id response))]
          (is (not= (:id card) copied-card-id))
          (is (= [(:id timeline)]
                 (get-in (t2/select-one :model/Card :id copied-card-id)
                         [:visualization_settings :timeline.selected_timeline_ids]))))))))

(deftest add-card-with-restricted-timeline-to-shared-dashboard-test
  (testing "PUT /api/dashboard/:id adding a card whose selected timeline the user cannot read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/Dashboard {embedded-id :id} {:enable_embedding true}
                     :model/Dashboard {private-id :id} {}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id embedded-id private-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (let [dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]]
              (testing "is rejected on a public dashboard"
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                             {:dashcards dashcards :tabs []})))
                (is (empty? (t2/select :model/DashboardCard :dashboard_id public-id))))
              (testing "is rejected on an embedded dashboard"
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :put 403 (format "dashboard/%d" embedded-id)
                                             {:dashcards dashcards :tabs []}))))
              (testing "is allowed on a dashboard that is not shared"
                (is (= [card-id]
                       (map :card_id (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" private-id)
                                                                       {:dashcards dashcards :tabs []}))))))
              (testing "is allowed for a user who can read the timeline"
                (is (= [card-id]
                       (map :card_id (:dashcards (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" public-id)
                                                                       {:dashcards dashcards :tabs []}))))))
              (testing "a card already on the dashboard can still be saved"
                (let [[dashcard] (t2/select :model/DashboardCard :dashboard_id public-id)]
                  (is (= [card-id]
                         (map :card_id (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" public-id)
                                                                         {:dashcards [(assoc dashcard :row 1)] :tabs []}))))))))))))))

(deftest add-series-with-restricted-timeline-to-shared-dashboard-test
  (testing "PUT /api/dashboard/:id allows a series whose card selects an unreadable timeline, since a dashcard only shows its own card's events"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {series-id :id} {:display                :line
                                                  :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Card {card-id :id} {:display :line}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-readable-collection! [card-id series-id]
            (is (= [card-id]
                   (map :card_id (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" public-id)
                                                                   {:dashcards [{:id -1 :card_id card-id
                                                                                 :row 0 :col 0 :size_x 4 :size_y 4
                                                                                 :series [{:id series-id}]}]
                                                                    :tabs []})))))
            (is (= [series-id]
                   (map :card_id (t2/select :model/DashboardCardSeries
                                            :dashboardcard_id (t2/select-one-pk :model/DashboardCard
                                                                                :dashboard_id public-id)))))))))))

(deftest add-card-showing-no-events-to-shared-dashboard-test
  (testing "PUT /api/dashboard/:id allows a card that never draws its selected timeline, whatever it names"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {table-card-id :id} {:display                :table
                                                      :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Card {disabled-card-id :id} {:display                :line
                                                         :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]
                                                                                  :timeline_events.enabled        false}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-readable-collection! [table-card-id disabled-card-id]
            (doseq [[description card-id] [["a display that cannot draw events" table-card-id]
                                           ["events turned off" disabled-card-id]]]
              (testing description
                (is (= [card-id]
                       (map :card_id (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" public-id)
                                                                       {:dashcards [{:id -1 :card_id card-id
                                                                                     :row 0 :col 0 :size_x 4 :size_y 4}]
                                                                        :tabs []})))))))))))))

(deftest convert-action-dashcard-to-plain-on-shared-dashboard-test
  (testing "PUT /api/dashboard/:id rejects clearing action_id, which turns a dashcard that hid its card's events into one that shows them"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Collection restricted {}
                         :model/Timeline timeline {:collection_id (:id restricted)}
                         :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id public-id
                                                                 :action_id    action-id
                                                                 :card_id      model-id
                                                                 :row 0 :col 0 :size_x 4 :size_y 4}]
            (t2/update! :model/Card :id model-id {:display                :line
                                                  :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}})
            (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
            (with-dashboards-in-writeable-collection! [public-id]
              (api.card-test/with-cards-in-readable-collection! [model-id]
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                             {:dashcards [{:id dashcard-id :card_id model-id :action_id nil
                                                           :row 0 :col 0 :size_x 4 :size_y 4}]
                                              :tabs []})))
                (is (= [action-id]
                       (map :action_id (t2/select :model/DashboardCard :dashboard_id public-id))))))))))))

(deftest move-card-between-tabs-on-shared-dashboard-test
  (testing "PUT /api/dashboard/:id deleting a tab and re-adding its card on another tab exposes nothing new"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/DashboardTab {tab-a-id :id} {:dashboard_id public-id :name "A" :position 0}
                     :model/DashboardTab tab-b {:dashboard_id public-id :name "B" :position 1}
                     :model/DashboardCard _ {:dashboard_id public-id :dashboard_tab_id tab-a-id
                                             :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (mt/user-http-request :rasta :put 200 (format "dashboard/%d" public-id)
                                  {:tabs      [tab-b]
                                   :dashcards [{:id -1 :card_id card-id :dashboard_tab_id (:id tab-b)
                                                :row 0 :col 0 :size_x 4 :size_y 4}]})
            (is (= [(:id tab-b)]
                   (map :dashboard_tab_id (t2/select :model/DashboardCard :dashboard_id public-id))))))))))

(deftest convert-hidden-dashcard-to-plain-on-shared-dashboard-test
  (testing "PUT /api/dashboard/:id rejects turning a dashcard that hides its card's events into one that shows them"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (doseq [[description hidden-settings]
                    [["a visualizer dashcard" {:visualization {:display "line" :columnValuesMapping {} :settings {}}}]
                     ["a virtual dashcard"    {:virtual_card {:display "text"}}]]]
              (testing description
                (mt/with-temp [:model/DashboardCard {dashcard-id :id} {:dashboard_id           public-id
                                                                       :card_id                card-id
                                                                       :visualization_settings hidden-settings
                                                                       :row 0 :col 0 :size_x 4 :size_y 4}]
                  (is (= "You don't have permissions to do that."
                         (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                               {:dashcards [{:id dashcard-id :card_id card-id
                                                             :row 0 :col 0 :size_x 4 :size_y 4
                                                             :visualization_settings {}}]
                                                :tabs []})))
                  (is (= [hidden-settings]
                         (map :visualization_settings
                              (t2/select :model/DashboardCard :dashboard_id public-id)))))))))))))

(deftest point-dashcard-at-archived-restricted-timeline-card-test
  (testing "PUT /api/dashboard/:id cannot point a dashcard at an archived card whose selected timeline the user cannot read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {archived-id :id} {:display                :line
                                                    :archived               true
                                                    :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Card {placed-id :id} {}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id public-id :card_id placed-id
                                                             :row 0 :col 0 :size_x 4 :size_y 4}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-writeable-collection! [archived-id placed-id]
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                         {:dashcards [{:id dashcard-id :card_id archived-id
                                                       :row 0 :col 0 :size_x 4 :size_y 4}]
                                          :tabs []})))
            (testing "so unarchiving the card cannot put its events on the shared dashboard"
              (mt/user-http-request :rasta :put 200 (str "card/" archived-id) {:archived false})
              (is (= [placed-id]
                     (map :card_id (t2/select :model/DashboardCard :dashboard_id public-id)))))))))))

(deftest add-visualizer-dashcard-with-restricted-timeline-to-shared-dashboard-test
  (testing "PUT /api/dashboard/:id allows a visualizer dashcard whose card selects an unreadable timeline, since a shared dashboard never shows its events"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (with-dashboards-in-writeable-collection! [public-id]
          (api.card-test/with-cards-in-readable-collection! [card-id]
            (let [visualizer {:visualization {:display "line" :columnValuesMapping {} :settings {}}}]
              (is (= [card-id]
                     (map :card_id (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" public-id)
                                                                     {:dashcards [{:id -1 :card_id card-id
                                                                                   :row 0 :col 0 :size_x 4 :size_y 4
                                                                                   :visualization_settings visualizer}]
                                                                      :tabs []})))))
              (is (= [visualizer]
                     (map :visualization_settings (t2/select :model/DashboardCard :dashboard_id public-id))))
              (testing "but turning it back into a plain dashcard would show them, so it is rejected"
                (let [[dashcard] (t2/select :model/DashboardCard :dashboard_id public-id)]
                  (is (= "You don't have permissions to do that."
                         (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                               {:dashcards [(assoc dashcard :visualization_settings {})]
                                                :tabs []})))
                  (testing "nor can a second plain dashcard be added for the same card"
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :put 403 (format "dashboard/%d" public-id)
                                                 {:dashcards [dashcard {:id -1 :card_id card-id
                                                                        :row 4 :col 0 :size_x 4 :size_y 4}]
                                                  :tabs []}))))
                  (is (= [visualizer]
                         (map :visualization_settings
                              (t2/select :model/DashboardCard :dashboard_id public-id)))))))))))))

(deftest copy-dashboard-with-dashboard-questions
  (testing "`is_deep_copy=true` works for dashboards regardless of whether they have dashboard questions"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {:collection_id coll-id
                                                  :dashboard_id dash-id
                                                  :database_id (mt/id)
                                                  :dataset_query (mt/$ids
                                                                   {:database (mt/id)
                                                                    :type     :query
                                                                    :query    {:source-table $$orders
                                                                               :aggregation  [[:avg $orders.total]]
                                                                               :breakout     [!month.orders.created_at]}})}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id card-id}]
          (let [response (mt/user-http-request :rasta :post 200
                                               (format "dashboard/%d/copy" dash-id)
                                               {:is_deep_copy true})]
            (is (some? (:id response)))
            (is (not= dash-id (:id response)))
            (let [copied-cards (t2/select :model/Card :dashboard_id (:id response))]
              (is (= 1 (count copied-cards)))
              (is (not= card-id (:id (first copied-cards)))))))))))

(deftest copy-dashboard-with-dashboard-questions-2
  (testing "`is_deep_copy=false` errors for dashboards containing dashboard questions"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/Card {card-id :id} {:collection_id coll-id
                                              :dashboard_id dash-id}
                   :model/DashboardCard _ {:dashboard_id dash-id
                                           :card_id card-id}]
      (is (= "You cannot do a shallow copy of this dashboard because it contains Dashboard Questions."
             (mt/user-http-request :rasta :post 400
                                   (format "dashboard/%d/copy" dash-id)
                                   {:is_deep_copy false}))))))

(deftest copy-dashboard-with-dashboard-questions-3
  (testing "`is_deep_copy=false` works for a dashboard without any dashboard questions"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {:collection_id coll-id}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id card-id}]
          (let [response (mt/user-http-request :rasta :post 200
                                               (format "dashboard/%d/copy" dash-id)
                                               {:is_deep_copy false})]
            (is (some? (:id response)))
            (is (not= dash-id (:id response)))
            (is (zero? (t2/count :model/Card :dashboard_id (:id response))))))))))

(deftest copy-dashboard-with-dashboard-questions-4
  (testing "`is_deep_copy=false` works for a dashboard with archived dashboard questions"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Dashboard {dash-id :id} {:collection_id coll-id}
                       :model/Card {card-id :id} {:collection_id coll-id
                                                  :dashboard_id dash-id
                                                  :database_id (mt/id)
                                                  :archived true
                                                  :dataset_query (mt/$ids
                                                                   {:database (mt/id)
                                                                    :type     :query
                                                                    :query    {:source-table $$orders
                                                                               :aggregation  [[:avg $orders.total]]
                                                                               :breakout     [!month.orders.created_at]}})}
                       :model/DashboardCard _ {:dashboard_id dash-id
                                               :card_id card-id}]
          (let [response (mt/user-http-request :rasta :post 200
                                               (format "dashboard/%d/copy" dash-id)
                                               {:is_deep_copy false})]
            (is (some? (:id response)))
            (is (not= dash-id (:id response)))
            ;; Verify no cards were copied
            (is (zero? (t2/count :model/Card :dashboard_id (:id response))))
            (is (zero? (t2/count :model/DashboardCard :dashboard_id (:id response))))))))))

(deftest copy-dashboard-test-2
  (mt/with-model-cleanup [:model/Dashboard]
    (testing "POST /api/dashboard/:id/copy"
      (testing "Ensure name / description / user set when copying"
        (mt/with-temp [:model/Dashboard dashboard  {:name        "Test Dashboard"
                                                    :description "An old description"}]
          (let [response (mt/user-http-request :crowberto :post 200 (format "dashboard/%d/copy" (:id dashboard))
                                               {:name        "Test Dashboard - Duplicate"
                                                :description "A new description"})]
            (is (=? {:name          "Test Dashboard - Duplicate"
                     :description   "A new description"
                     :creator_id    (mt/user->id :crowberto)
                     :collection_id false
                     :collection    false}
                    (dashboard-response response)))
            (is (some? (:entity_id response)))
            (is (not= (:entity_id dashboard) (:entity_id response))
                "The copy should have a new entity ID generated")))))))

(deftest copy-dashboard-test-3
  (testing "Deep copy: POST /api/dashboard/:id/copy"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Collection source-coll {:name "Source collection"}
         :model/Collection dest-coll   {:name "Destination collection"}
         :model/Dashboard  dashboard {:name          "Dashboard to be Copied"
                                      :description   "A description"
                                      :collection_id (u/the-id source-coll)
                                      :creator_id    (mt/user->id :rasta)}
         :model/Card       total-card  {:name "Total orders per month"
                                        :collection_id (u/the-id source-coll)
                                        :display :line
                                        :visualization_settings
                                        {:graph.dimensions ["CREATED_AT"]
                                         :graph.metrics ["sum"]}
                                        :dataset_query
                                        (mt/$ids
                                          {:database (mt/id)
                                           :type     :query
                                           :query    {:source-table $$orders
                                                      :aggregation  [[:sum $orders.total]]
                                                      :breakout     [!month.orders.created_at]}})}
         :model/Card      avg-card  {:name "Average orders per month"
                                     :collection_id (u/the-id source-coll)
                                     :display :line
                                     :visualization_settings
                                     {:graph.dimensions ["CREATED_AT"]
                                      :graph.metrics ["sum"]}
                                     :dataset_query
                                     (mt/$ids
                                       {:database (mt/id)
                                        :type     :query
                                        :query    {:source-table $$orders
                                                   :aggregation  [[:avg $orders.total]]
                                                   :breakout     [!month.orders.created_at]}})}
         :model/Card          model {:name "A model"
                                     :collection_id (u/the-id source-coll)
                                     :type :model
                                     :dataset_query
                                     (mt/$ids
                                       {:database (mt/id)
                                        :type :query
                                        :query {:source-table $$orders
                                                :limit 4}})}
         :model/DashboardCard dashcard {:dashboard_id (u/the-id dashboard)
                                        :card_id    (u/the-id total-card)
                                        :size_x 6, :size_y 6}
         :model/DashboardCard _textcard {:dashboard_id (u/the-id dashboard)
                                         :visualization_settings
                                         {:virtual_card
                                          {:display :text}
                                          :text "here is some text"}}
         :model/DashboardCard _        {:dashboard_id (u/the-id dashboard)
                                        :card_id    (u/the-id model)
                                        :size_x 6, :size_y 6}
         :model/DashboardCardSeries _ {:dashboardcard_id (u/the-id dashcard)
                                       :card_id (u/the-id avg-card)
                                       :position 0}]
        (mt/with-model-cleanup [:model/Card :model/Dashboard :model/DashboardCard :model/DashboardCardSeries]
          (let [resp (mt/user-http-request :crowberto :post 200
                                           (format "dashboard/%d/copy" (:id dashboard))
                                           {:name        "New dashboard"
                                            :description "A new description"
                                            :is_deep_copy true
                                            :collection_id (u/the-id dest-coll)})]
            (is (= (:collection_id resp) (u/the-id dest-coll))
                "Dashboard should go into the destination collection")
            (is (= 3 (count (t2/select 'Card :collection_id (u/the-id source-coll)))))
            (let [copied-cards (t2/select 'Card :collection_id (u/the-id dest-coll))
                  copied-db-cards (t2/select 'DashboardCard :dashboard_id (u/the-id (:id resp)))
                  source-db-cards (t2/select 'DashboardCard :dashboard_id (u/the-id dashboard))]
              (testing "Copies all of the questions on the dashboard"
                (is (= 2 (count copied-cards))))
              (testing "Copies all of the dashboard cards"
                (is (= (count copied-db-cards) (count source-db-cards)))
                (testing "Including text cards"
                  (is (some (comp nil? :card_id) copied-db-cards))
                  (is (some (comp :text :visualization_settings) copied-db-cards))))
              (testing "Should copy cards"
                (is (= #{"Total orders per month" "Average orders per month"}
                       (into #{} (map :name) copied-cards))
                    "Should preserve the titles of the original cards"))
              (testing "Should not deep-copy models"
                (is (every? #(= (:type %) :question) copied-cards)
                    "Copied a model")))))))))

(deftest copy-dashboard-test-4
  (testing "Deep copy: POST /api/dashboard/:id/copy"
    (mt/dataset test-data
      (testing "When there are cards the user lacks write perms for"
        (mt/with-model-cleanup [:model/Collection]
          (let [source-coll (first (collection/create-collections! [{:location "/" :name "Source collection"}]))
                no-read-coll (first (collection/create-collections! [{:location "/" :name "Crowberto lacks write coll"}]))
                dest-coll (first (collection/create-collections! [{:location "/" :name "Destination collection"}]))]
            (mt/with-temp [:model/Dashboard  dashboard {:name          "Dashboard to be Copied"
                                                        :description   "A description"
                                                        :collection_id (u/the-id source-coll)
                                                        :creator_id    (mt/user->id :rasta)}
                           :model/Card       total-card  {:name "Total orders per month"
                                                          :collection_id (u/the-id no-read-coll)
                                                          :display :line
                                                          :visualization_settings
                                                          {:graph.dimensions ["CREATED_AT"]
                                                           :graph.metrics ["sum"]}
                                                          :dataset_query
                                                          (mt/$ids
                                                            {:database (mt/id)
                                                             :type     :query
                                                             :query    {:source-table $$orders
                                                                        :aggregation  [[:sum $orders.total]]
                                                                        :breakout     [!month.orders.created_at]}})}
                           :model/Card      avg-card  {:name "Average orders per month"
                                                       :collection_id (u/the-id source-coll)
                                                       :display :line
                                                       :visualization_settings
                                                       {:graph.dimensions ["CREATED_AT"]
                                                        :graph.metrics ["sum"]}
                                                       :dataset_query
                                                       (mt/$ids
                                                         {:database (mt/id)
                                                          :type     :query
                                                          :query    {:source-table $$orders
                                                                     :aggregation  [[:avg $orders.total]]
                                                                     :breakout     [!month.orders.created_at]}})}
                           :model/Card          card {:name "A card"
                                                      :collection_id (u/the-id source-coll)
                                                      :dataset_query
                                                      (mt/$ids
                                                        {:database (mt/id)
                                                         :type :query
                                                         :query {:source-table $$orders
                                                                 :limit 4}})}
                           :model/DashboardCard dashcard {:dashboard_id (u/the-id dashboard)
                                                          :card_id    (u/the-id total-card)
                                                          :size_x 6, :size_y 6}
                           :model/DashboardCard _        {:dashboard_id (u/the-id dashboard)
                                                          :card_id    (u/the-id card)
                                                          :size_x 6, :size_y 6}
                           :model/DashboardCardSeries _ {:dashboardcard_id (u/the-id dashcard)
                                                         :card_id (u/the-id avg-card)
                                                         :position 0}]
              (mt/with-model-cleanup [:model/Card :model/Dashboard :model/DashboardCard :model/DashboardCardSeries]
                (perms/revoke-collection-permissions! (perms-group/all-users) no-read-coll)
                (let [resp (mt/user-http-request :rasta :post 200
                                                 (format "dashboard/%d/copy" (:id dashboard))
                                                 {:name        "New dashboard"
                                                  :description "A new description"
                                                  :is_deep_copy true
                                                  :collection_id (u/the-id dest-coll)})]
                  (is (= (:collection_id resp) (u/the-id dest-coll))
                      "Dashboard should go into the destination collection")
                  (let [copied-cards (t2/select 'Card :collection_id (u/the-id dest-coll))
                        copied-db-cards (t2/select 'DashboardCard :dashboard_id (u/the-id (:id resp)))]
                    (testing "Copies only one of the questions on the dashboard"
                      (is (= 1 (count copied-cards))))
                    (testing "Copies one of the dashboard cards"
                      (is (= 1 (count copied-db-cards))))
                    (testing "Should copy cards"
                      (is (= #{"A card"}
                             (into #{} (map :name) copied-cards))
                          "Should preserve the titles of the original cards"))
                    (testing "Should not create dashboardcardseries because the base card lacks permissions"
                      (is (empty? (t2/select :model/DashboardCardSeries :card_id [:in (map :id copied-cards)]))))
                    (testing "Response includes uncopied cards"
                      ;; cards might be full cards or just a map {:id 1} due to permissions Any card with lack of
                      ;; permissions is just {:id 1}. Cards in a series which you have permissions for, but the base card
                      ;; you lack permissions for are also not copied, but you can see the whole card.
                      (is (= 2 (->> resp :uncopied count))))))))))))))

(deftest copy-dashboard-test-5
  (testing "Deep copy: POST /api/dashboard/:id/copy"
    (mt/dataset test-data
      (testing "When source and destination are the same"
        (mt/with-model-cleanup [:model/Collection]
          (let [source-coll (first (collection/create-collections! [{:location "/" :name "Source collection"}]))]
            (mt/with-temp [:model/Dashboard  dashboard {:name          "Dashboard to be Copied"
                                                        :description   "A description"
                                                        :collection_id (u/the-id source-coll)
                                                        :creator_id    (mt/user->id :rasta)}
                           :model/Card       total-card  {:name "Total orders per month"
                                                          :collection_id (u/the-id source-coll)
                                                          :display :line
                                                          :visualization_settings
                                                          {:graph.dimensions ["CREATED_AT"]
                                                           :graph.metrics ["sum"]}
                                                          :dataset_query
                                                          (mt/$ids
                                                            {:database (mt/id)
                                                             :type     :query
                                                             :query    {:source-table $$orders
                                                                        :aggregation  [[:sum $orders.total]]
                                                                        :breakout     [!month.orders.created_at]}})}
                           :model/Card      avg-card  {:name "Average orders per month"
                                                       :collection_id (u/the-id source-coll)
                                                       :display :line
                                                       :visualization_settings
                                                       {:graph.dimensions ["CREATED_AT"]
                                                        :graph.metrics ["sum"]}
                                                       :dataset_query
                                                       (mt/$ids
                                                         {:database (mt/id)
                                                          :type     :query
                                                          :query    {:source-table $$orders
                                                                     :aggregation  [[:avg $orders.total]]
                                                                     :breakout     [!month.orders.created_at]}})}
                           :model/Card          card {:name "A card"
                                                      :collection_id (u/the-id source-coll)
                                                      :dataset_query
                                                      (mt/$ids
                                                        {:database (mt/id)
                                                         :type :query
                                                         :query {:source-table $$orders
                                                                 :limit 4}})}
                           :model/DashboardCard dashcard {:dashboard_id (u/the-id dashboard)
                                                          :card_id    (u/the-id total-card)
                                                          :size_x 6, :size_y 6}
                           :model/DashboardCard _        {:dashboard_id (u/the-id dashboard)
                                                          :card_id    (u/the-id card)
                                                          :size_x 6, :size_y 6}
                           :model/DashboardCardSeries _ {:dashboardcard_id (u/the-id dashcard)
                                                         :card_id (u/the-id avg-card)
                                                         :position 0}]
              (mt/with-model-cleanup [:model/Card :model/Dashboard :model/DashboardCard :model/DashboardCardSeries]
                (let [_resp (mt/user-http-request :rasta :post 200
                                                  (format "dashboard/%d/copy" (:id dashboard))
                                                  {:name        "New dashboard"
                                                   :description "A new description"
                                                   :is_deep_copy true
                                                   :collection_id (u/the-id source-coll)})
                      cards-in-coll (t2/select 'Card :collection_id (u/the-id source-coll))]
                  ;; original 3 plust 3 duplicates
                  (is (= 6 (count cards-in-coll)) "Not all cards were copied")
                  (is (= (into #{} (comp (map :name)
                                         (mapcat (fn [n] [n (str n " - Duplicate")])))
                               [total-card avg-card card])
                         (set (map :name cards-in-coll)))
                      "Cards should have \"- Duplicate\" appended"))))))))))

(defn- dashcards-by-position
  "Returns dashcards for a dashboard ordered by their position instead of creation like [[dashboard/dashcards]] does."
  [dashboard-or-id]
  (let [dashboard (t2/hydrate (if (map? dashboard-or-id)
                                dashboard-or-id
                                (t2/select-one :model/Dashboard :id dashboard-or-id))
                              :dashcards)]
    (sort dashboard-card/dashcard-comparator (:dashcards dashboard))))

(deftest copy-dashboard-with-tab-test
  (testing "POST /api/dashboard/:id/copy"
    (testing "for a dashboard that has tabs"
      (with-simple-dashboard-with-tabs [{:keys [dashboard-id]}]
        (mt/with-model-cleanup [:model/Dashboard]
          (let [new-dash-id        (:id (mt/user-http-request :rasta :post 200
                                                              (format "dashboard/%d/copy" dashboard-id)
                                                              {:name        "New dashboard"
                                                               :description "A new description"}))
                original-tabs      (t2/select [:model/DashboardTab :id :position :name]
                                              :dashboard_id dashboard-id
                                              {:order-by [[:position :asc]]})
                new-tabs           (t2/select [:model/DashboardTab :id :position :name]
                                              :dashboard_id new-dash-id
                                              {:order-by [[:position :asc]]})
                new->old-tab-id   (zipmap (map :id new-tabs) (map :id original-tabs))]
            (testing "Cards are located correctly between tabs"
              (is (= (map #(select-keys % [:dashboard_tab_id :card_id :row :col :size_x :size_y :dashboard_tab_id])
                          (dashcards-by-position dashboard-id))
                     (map #(select-keys % [:dashboard_tab_id :card_id :row :col :size_x :size_y :dashboard_tab_id])
                          (for [card (dashcards-by-position new-dash-id)]
                            (assoc card :dashboard_tab_id (new->old-tab-id (:dashboard_tab_id card))))))))
            (testing "new tabs should have the same name and position"
              (is (= (map #(dissoc % :id) original-tabs)
                     (map #(dissoc % :id) new-tabs))))))))))

(def ^:dynamic ^:private
  ^{:doc "Set of ids that will report [[mi/can-write]] as true."}
  *readable-card-ids* #{})

(methodical/defmethod t2/simple-hydrate [::dispatches-on-dynamic :can_read]
  [_model k fake-model]
  (vary-meta fake-model assoc k (boolean (contains? *readable-card-ids* (:id fake-model)))))

(defn- card-model
  "Return a card \"model\" that reports as a `::dispatches-on-dynamic` model type, and checking `mi/can-write?` checks
  if the `:id` is in the dynamic variable `*writable-card-ids*."
  [card]
  (with-meta card {`t2.protocols/model
                   (fn [_] ::dispatches-on-dynamic)
                   `t2.protocols/dispatch-value
                   (fn [_] ::dispatches-on-dynamic)}))

(deftest cards-to-copy-test
  (testing "Identifies all cards to be copied"
    (let [dashcards [{:id 11, :card_id 1 :card (card-model {:id 1}) :series [(card-model {:id 2})]}
                     {:id 13, :card_id 3 :card (card-model {:id 3})}
                     ;; this guy does not even reach the discard pile
                     {:id 14, :action_id 123}]]
      (binding [*readable-card-ids* #{1 2 3}]
        (is (= {:copy {1 {:id 1} 2 {:id 2} 3 {:id 3}}
                :reference {}
                :discard []}
               (#'dashboards.write/cards-to-copy true dashcards))))))
  (testing "Identifies cards which cannot be copied"
    (testing "If they are in a series"
      (let [dashcards [{:id 11, :card_id 1 :card (card-model {:id 1}) :series [(card-model {:id 2})]}
                       {:id 13, :card_id 3 :card (card-model {:id 3})}]]
        (binding [*readable-card-ids* #{1 3}]
          (is (= {:copy {1 {:id 1} 3 {:id 3}}
                  :reference {}
                  :discard [{:id 2}]}
                 (#'dashboards.write/cards-to-copy true dashcards))))))
    (testing "When the base of a series lacks permissions"
      (let [dashcards [{:id 11, :card_id 1 :card (card-model {:id 1}) :series [(card-model {:id 2})]}
                       {:id 13, :card_id 3 :card (card-model {:id 3})}]]
        (binding [*readable-card-ids* #{3}]
          (is (= {:copy {3 {:id 3}}
                  :reference {}
                  :discard [{:id 1} {:id 2}]}
                 (#'dashboards.write/cards-to-copy true dashcards)))))))
  (testing "Identifies cards to be referenced"
    (let [dashcards [{:id 11, :card_id 1 :card (card-model {:id 1}) :series [(card-model {:id 2})]}
                     {:id 13, :card_id 3 :card (card-model {:id 3})}]]
      (binding [*readable-card-ids* #{1 2 3}]
        (is (= {:reference {1 {:id 1}
                            2 {:id 2}
                            3 {:id 3}}
                :copy {}
                :discard []}
               (#'dashboards.write/cards-to-copy false dashcards))))))
  (testing "Identifies cards that cannot be referenced"
    (let [dashcards [{:id 11, :card_id 1 :card (card-model {:id 1}) :series [(card-model {:id 2})]}
                     {:id 13, :card_id 3 :card (card-model {:id 3})}]]
      (binding [*readable-card-ids* #{1 3}]
        (is (= {:reference {1 {:id 1}
                            3 {:id 3}}
                :copy {}
                :discard [{:id 2}]}
               (#'dashboards.write/cards-to-copy false dashcards)))))))

(deftest update-cards-for-copy-test
  (testing "Returns the original dashcards for referenced dashcards"
    (let [dashcards [{:card_id 1 :card {:id 1} :series [{:id 2}]}
                     {:card_id 3 :card {:id 3}}]]
      (is (= dashcards
             (dashboards.write/update-cards-for-copy dashcards
                                                     nil
                                                     {1 {:id 1}
                                                      2 {:id 2}
                                                      3 {:id 3}}
                                                     nil))))
    (testing "with tab-ids updated if dashboard has tab"
      (is (= [{:card_id 1 :card {:id 1} :dashboard_tab_id 10}
              {:card_id 3 :card {:id 3} :dashboard_tab_id 20}]
             (dashboards.write/update-cards-for-copy [{:card_id 1 :card {:id 1} :dashboard_tab_id 1}
                                                      {:card_id 3 :card {:id 3} :dashboard_tab_id 2}]
                                                     nil
                                                     {1 {:id 1}
                                                      2 {:id 2}
                                                      3 {:id 3}}
                                                     {1 10
                                                      2 20}))))))

(deftest update-cards-for-copy-test-2
  (testing "When copy style is deep"
    (let [dashcards [{:card_id 1 :card {:id 1} :series [{:id 2} {:id 3}]}]]
      (testing "Can omit series cards"
        (is (= [{:card_id 5 :card {:id 5} :series [{:id 6}]}]
               (dashboards.write/update-cards-for-copy dashcards
                                                       {1 {:id 5}
                                                        2 {:id 6}}
                                                       nil
                                                       nil)))))
    (testing "Can omit whole card with series if not copied"
      (let [dashcards [{:card_id 1 :card {} :series [{:id 2} {:id 3}]}
                       {:card_id 4 :card {} :series [{:id 5} {:id 6}]}]]
        (is (= [{:card_id 7 :card {:id 7} :series [{:id 8} {:id 9}]}]
               (dashboards.write/update-cards-for-copy dashcards
                                                       {1 {:id 7}
                                                        2 {:id 8}
                                                        3 {:id 9}
                                                        ;; not copying id 4 which is the base of the following two
                                                        5 {:id 10}
                                                        6 {:id 11}}
                                                       nil
                                                       nil)))))
    (testing "Updates parameter mappings to new card ids"
      (let [dashcards [{:card_id            1
                        :card               {:id 1}
                        :parameter_mappings [{:parameter_id "72d27de6"
                                              :card_id      1
                                              :target       [:dimension
                                                             [:field 63 nil]]}]}]]
        (is (= [{:card_id            2
                 :card               {:id 2}
                 :parameter_mappings [{:parameter_id "72d27de6"
                                       :card_id      2
                                       :target       [:dimension
                                                      [:field 63 nil]]}]}]
               (dashboards.write/update-cards-for-copy dashcards
                                                       {1 {:id 2}}
                                                       nil
                                                       nil)))))
    (testing "Does not think action cards are text cards"
      (let [dashcards [{:card_id 1 :card {:id 1}}
                       {:visualization_settings {:virtual_card {:display "text"}
                                                 :text         "whatever"}}
                       {:visualization_settings {:virtual_card {:display "heading"}
                                                 :text         "keep me!"}}
                       {:action_id 123}]]
        (is (= (butlast dashcards)
               (dashboards.write/update-cards-for-copy dashcards
                                                       {1 {:id 1}}
                                                       nil
                                                       nil)))))
    (testing "Copies iframe cards"
      (let [dashcards [{:card_id 1 :card {:id 1}}
                       {:visualization_settings
                        {:virtual_card {:display "iframe"}
                         :iframe "<iframe src=\"https://www.youtube.com/embed/dQw4w9WgXcQ\" />"}}]]
        (is (= dashcards
               (dashboards.write/update-cards-for-copy dashcards
                                                       {1 {:id 1}}
                                                       nil
                                                       nil)))))))

(deftest copy-dashboard-cards-test
  (testing "POST /api/dashboard/:id/copy"
    (testing "Ensure dashboard cards and parameters are copied (#23685)"
      (mt/with-temp [:model/Dashboard     {dashboard-id :id}  {:name       "Test Dashboard"
                                                               :parameters [{:name "Category ID"
                                                                             :slug "category_id"
                                                                             :id   "_CATEGORY_ID_"
                                                                             :type :category}
                                                                            {:name "Unit"
                                                                             :slug "unit"
                                                                             :id   "_unit_"
                                                                             :type :temporal-unit}]}
                     :model/Card          {card-id :id} {}
                     :model/Card          {card-id2 :id} {}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                             :card_id            card-id
                                                             :parameter_mappings [{:parameter_id "random-id"
                                                                                   :card_id      card-id
                                                                                   :target       [:dimension [:field (mt/id :venues :name) nil]]}
                                                                                  {:parameter_id "also-random"
                                                                                   :card_id      card-id
                                                                                   :target       [:dimension [:field (mt/id :orders :created_at) {:temporal-unit "month"}]]}]}
                     :model/DashboardCard _ {:dashboard_id dashboard-id, :card_id card-id2}] {}
        (let [copy-id (u/the-id (mt/user-http-request :rasta :post 200 (format "dashboard/%d/copy" dashboard-id)))]
          (try
            (is (= 2
                   (count (t2/select-pks-set :model/DashboardCard, :dashboard_id copy-id))))
            (is (=? [{:name "Category ID" :slug "category_id" :id "_CATEGORY_ID_" :type :category}
                     {:name "Unit", :slug "unit", :id "_unit_", :type :temporal-unit}]
                    (t2/select-one-fn :parameters :model/Dashboard :id copy-id)))
            (is (=? [{:parameter_id "random-id"
                      :card_id      card-id
                      :target       [:dimension [:field (mt/id :venues :name) nil]]}
                     {:parameter_id "also-random"
                      :card_id      card-id
                      :target       [:dimension [:field (mt/id :orders :created_at) {:temporal-unit :month}]]}]
                    (t2/select-one-fn :parameter_mappings :model/DashboardCard :id dashcard-id)))
            (finally
              (t2/delete! :model/Dashboard :id copy-id))))))))

(deftest copy-dashboard-into-correct-collection-test
  (testing "POST /api/dashboard/:id/copy"
    (testing "Ensure the correct collection is set when copying"
      (dashboard-test/with-dash-in-collection! [_db collection dash]
        (mt/with-temp [:model/Collection new-collection]
          ;; grant Permissions for both new and old collections
          (doseq [coll [collection new-collection]]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll))
          (let [response (mt/user-http-request :rasta :post 200 (format "dashboard/%d/copy" (u/the-id dash)) {:collection_id (u/the-id new-collection)})]
            (try
              ;; Check to make sure the ID of the collection is correct
              (is (= (t2/select-one-fn :collection_id :model/Dashboard :id
                                       (u/the-id response))
                     (u/the-id new-collection)))
              (finally
                (t2/delete! :model/Dashboard :id (u/the-id response))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          PUT /api/dashboard/:id/cards                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-add-card-parameter-mapping-permissions-fixtures! [f]
  (mt/with-temp-copy-of-db
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:parameters [{:name "Category ID"
                                                                        :slug "category_id"
                                                                        :id   "_CATEGORY_ID_"
                                                                        :type "category"}]}
                     :model/Card      {card-id :id} {:database_id   (mt/id)
                                                     :table_id      (mt/id :venues)
                                                     :dataset_query (mt/mbql-query venues)}]
        (let [mappings [{:parameter_id "_CATEGORY_ID_"
                         :target       [:dimension [:field (mt/id :venues :category_id) nil]]}]]
          ;; TODO -- check series as well?
          (f {:dashboard-id dashboard-id
              :card-id      card-id
              :mappings     mappings
              :add-card!    (fn [expected-status-code]
                              (mt/user-http-request :rasta
                                                    :put expected-status-code (format "dashboard/%d" dashboard-id)
                                                    {:dashcards [{:id                 -1
                                                                  :card_id            card-id
                                                                  :row                0
                                                                  :col                0
                                                                  :size_x             4
                                                                  :size_y             4
                                                                  :parameter_mappings mappings}]
                                                     :tabs      []}))
              :dashcards    (fn [] (t2/select :model/DashboardCard :dashboard_id dashboard-id))}))))))

(defn- dashcard-like-response
  [id]
  (t2/hydrate (t2/select-one :model/DashboardCard :id id) :series))

(defn- current-cards
  "Returns the current ordered cards of a dashboard."
  [dashboard-id]
  (-> (t2/select-one :model/Dashboard :id dashboard-id)
      (t2/hydrate [:dashcards :series])
      :dashcards))

(defn- tabs
  "Returns the tabs of a dashboard."
  [dashboard-id]
  (-> (t2/select-one :model/Dashboard :id dashboard-id)
      (t2/hydrate :tabs)
      :tabs))

(defn do-with-update-cards-parameter-mapping-permissions-fixtures! [f]
  (do-with-add-card-parameter-mapping-permissions-fixtures!
   (fn [{:keys [dashboard-id card-id mappings]}]
     (mt/with-temp [:model/DashboardCard dashboard-card {:dashboard_id       dashboard-id
                                                         :card_id            card-id
                                                         :parameter_mappings mappings}]
       (let [dashcard-info     (select-keys dashboard-card [:id :size_x :size_y :row :col :parameter_mappings])
             new-mappings      [{:parameter_id "_CATEGORY_ID_"
                                 :target       [:dimension [:field (mt/id :venues :price) nil]]}]
             new-dashcard-info (assoc dashcard-info :size_x 20)]
         (f {:dashboard-id           dashboard-id
             :card-id                card-id
             :original-mappings      mappings
             :new-mappings           new-mappings
             :original-dashcard-info dashcard-info
             :new-dashcard-info      new-dashcard-info
             :update-mappings!       (fn [expected-status-code]
                                       (mt/user-http-request :rasta :put expected-status-code
                                                             (format "dashboard/%d" dashboard-id)
                                                             {:dashcards [(assoc dashcard-info :parameter_mappings new-mappings)]
                                                              :tabs      []}))
             :update-size!           (fn []
                                       (mt/user-http-request :rasta :put 200
                                                             (format "dashboard/%d" dashboard-id)
                                                             {:dashcards [new-dashcard-info]
                                                              :tabs      []}))}))))))

(deftest e2e-update-dashboard-cards-and-tabs-test
  (testing "PUT /api/dashboard/:id with updating dashboard and create/update/delete of dashcards and tabs in a single req"
    (mt/test-helpers-set-global-values!
      (mt/with-temp
        [:model/Dashboard               {dashboard-id :id}  {}
         :model/Card                    {card-id-1 :id}     {}
         :model/Card                    {card-id-2 :id}     {}
         :model/DashboardTab     {dashtab-id-1 :id}  {:name "Tab 1" :dashboard_id dashboard-id :position 0}
         :model/DashboardTab     {dashtab-id-2 :id}  {:name "Tab 2" :dashboard_id dashboard-id :position 1}
         :model/DashboardTab     {dashtab-id-3 :id}  {:name "Tab 3" :dashboard_id dashboard-id :position 2}
         :model/DashboardCard           {dashcard-id-1 :id} {:dashboard_id dashboard-id, :card_id card-id-1, :dashboard_tab_id dashtab-id-1}
         :model/DashboardCard           {dashcard-id-2 :id} {:dashboard_id dashboard-id, :card_id card-id-1, :dashboard_tab_id dashtab-id-2}
         :model/DashboardCard           {dashcard-id-3 :id} {:dashboard_id dashboard-id, :card_id card-id-1, :dashboard_tab_id dashtab-id-2}]
        (let [resp (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                         {:name      "Updated dashboard name"
                                          :tabs      [{:id   dashtab-id-1
                                                       :name "Tab 1 edited"}
                                                      {:id   dashtab-id-2
                                                       :name "Tab 2"}
                                                      {:id   -1
                                                       :name "New tab"}]
                                          :dashcards [{:id               dashcard-id-1
                                                       :size_x           4
                                                       :size_y           4
                                                       :col              1
                                                       :row              1
                                                       ;; initialy was in tab1, now in tab 2
                                                       :dashboard_tab_id dashtab-id-2
                                                       :card_id          card-id-1}
                                                      {:id               dashcard-id-2
                                                       :dashboard_tab_id dashtab-id-2
                                                       :size_x           2
                                                       :size_y           2
                                                       :col              2
                                                       :row              2}
                                                      ;; remove the dashcard3 and create a new card using negative numbers
                                                      ;; and assign into the newly created dashcard
                                                      {:id               -1
                                                       :size_x           1
                                                       :size_y           1
                                                       :col              3
                                                       :row              3
                                                       :dashboard_tab_id -1
                                                       :card_id          card-id-2}]})]
          (testing "name got updated correctly"
            (is (= "Updated dashboard name"
                   (t2/select-one-fn :name :model/Dashboard :id dashboard-id)
                   (:name resp))))
          (testing "tabs got updated correctly "
            (is (=? [{:id           dashtab-id-1
                      :dashboard_id dashboard-id
                      :name         "Tab 1 edited"
                      :position     0}
                     {:id           dashtab-id-2
                      :dashboard_id dashboard-id
                      :name         "Tab 2"
                      :position 1}
                     {:id           (mt/malli=? [:fn pos-int?])
                      :dashboard_id dashboard-id
                      :name         "New tab"
                      :position     2}]
                    (:tabs resp)))
            (testing "dashtab 3 got deleted"
              (is (nil? (t2/select-one :model/DashboardTab :id dashtab-id-3)))))
          (testing "dashcards got updated correctly"
            (let [new-tab-id (t2/select-one-pk :model/DashboardTab :name "New tab" :dashboard_id dashboard-id)]
              (is (=? [{:id               dashcard-id-1
                        :card_id          card-id-1
                        :dashboard_tab_id dashtab-id-2
                        :size_x           4
                        :size_y           4
                        :col              1
                        :row              1}
                       {:id               dashcard-id-2
                        :dashboard_tab_id dashtab-id-2
                        :size_x           2
                        :size_y           2
                        :col              2
                        :row              2}
                       {:id               (mt/malli=? [:fn pos-int?])
                        :size_x           1
                        :size_y           1
                        :col              3
                        :row              3
                        :dashboard_tab_id new-tab-id
                        :card_id           card-id-2}]
                      (:dashcards resp))))
            (testing "dashcard 3 got deleted"
              (is (nil? (t2/select-one :model/DashboardCard :id dashcard-id-3))))))))))

(deftest e2e-update-cards-only-test
  (testing "PUT /api/dashboard/:id/cards with create/update/delete in a single req"
    (mt/test-helpers-set-global-values!
      (mt/with-temp
        [:model/Dashboard           {dashboard-id :id}  {}
         :model/Card                {card-id-1 :id}     {}
         :model/Card                {card-id-2 :id}     {}
         :model/DashboardCard       {dashcard-id-1 :id} {:dashboard_id dashboard-id, :card_id card-id-1}
         :model/DashboardCard       {dashcard-id-2 :id} {:dashboard_id dashboard-id, :card_id card-id-1}
         :model/DashboardCard       {dashcard-id-3 :id} {:dashboard_id dashboard-id, :card_id card-id-1}
         :model/Card                {series-id-1 :id}   {:name "Series Card 1"}
         :model/Card                {series-id-2 :id}   {:name "Series Card 2"}
         :model/DashboardCardSeries _                   {:dashboardcard_id dashcard-id-1, :card_id series-id-1
                                                         :position         0}]
        ;; send a request that update and create and delete some cards at the same time
        (let [get-revision-count (fn [] (t2/count :model/Revision :model_id dashboard-id :model "Dashboard"))
              revisions-before   (get-revision-count)
              cards              (:dashcards (mt/user-http-request
                                              :crowberto :put 200 (format "dashboard/%d" dashboard-id)
                                              {:dashcards [{:id      dashcard-id-1
                                                            :size_x  4
                                                            :size_y  4
                                                            :col     1
                                                            :row     1
                                                            ;; update series for card 1
                                                            :series  [{:id series-id-2}]
                                                            :card_id card-id-1}
                                                           {:id     dashcard-id-2
                                                            :size_x 2
                                                            :size_y 2
                                                            :col    2
                                                            :row    2}
                                                           ;; remove the dashcard3 and create a new card using negative numbers
                                                           {:id      -1
                                                            :size_x  1
                                                            :size_y  1
                                                            :col     3
                                                            :row     3
                                                            :card_id card-id-2
                                                            :series  [{:id series-id-1}]}]
                                               :tabs      []}))
              updated-card-1     {:id           dashcard-id-1
                                  :card_id      card-id-1
                                  :dashboard_id dashboard-id
                                  :size_x       4
                                  :size_y       4
                                  :action_id    nil
                                  :row          1
                                  :col          1
                                  :series       [{:name "Series Card 2"}]}
              updated-card-2     {:id           dashcard-id-2
                                  :card_id      card-id-1
                                  :dashboard_id dashboard-id
                                  :size_x       2
                                  :size_y       2
                                  :action_id    nil
                                  :row          2
                                  :col          2
                                  :series       []}
              new-card           {:card_id      card-id-2
                                  :dashboard_id dashboard-id
                                  :size_x       1
                                  :size_y       1
                                  :action_id    nil
                                  :row          3
                                  :col          3
                                  :series       [{:name "Series Card 1"}]}
              revisions-after    (get-revision-count)]
          (is (=? [updated-card-1
                   updated-card-2
                   new-card]
                  cards))
          (is (nil? (t2/select-one :model/DashboardCard :id dashcard-id-3))
              "dashcard 3 is deleted")
          (testing "only one revision is created from the request"
            (is (= 1 (- revisions-after revisions-before)))))))))

(deftest e2e-update-tabs-only-test
  (testing "PUT /api/dashboard/:id/cards with create/update/delete tabs in a single req"
    (with-simple-dashboard-with-tabs [{:keys [dashboard-id dashtab-id-1 dashtab-id-2]}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        ;; send a request that update and create and delete some cards at the same time
        (is (some? (t2/select-one :model/DashboardTab :id dashtab-id-2)))
        (let [tabs (:tabs (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                                {:tabs  [{:name "Tab new"
                                                          :id   -1}
                                                         {:name "Tab 1 moved to second position"
                                                          :id   dashtab-id-1}]
                                                 :dashcards []}))]
          (is (=? [{:dashboard_id dashboard-id
                    :name         "Tab new"
                    :position     0}
                   {:id           dashtab-id-1
                    :dashboard_id dashboard-id
                    :name         "Tab 1 moved to second position"
                    :position     1}]
                  tabs))
          ;; dashtab 2 is deleted
          (is (nil? (t2/select-one :model/DashboardTab :id dashtab-id-2))))))))

(deftest upgrade-from-non-tab-dashboard-to-has-tabs
  (testing "we introduced tabs in 47 but there are dashboards without tabs before this
           this test check the flow to upgrade a dashboard pre-47 to have tabs"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id}  {}
       :model/Card          {card-id-1 :id}     {}
       :model/Card          {card-id-2 :id}     {}
       :model/DashboardCard {dashcard-1-id :id} {:card_id      card-id-1
                                                 :dashboard_id dashboard-id}]
      ;; create 2 tabs, assign the existing dashcard to the 1st tab
      ;; create 2 new dashcards, 1 for each tab
      (let [resp (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                       {:tabs      [{:id   -1
                                                     :name "New Tab 1"}
                                                    {:id   -2
                                                     :name "New Tab 2"}]
                                        :dashcards [{:id               dashcard-1-id
                                                     :size_x           4
                                                     :size_y           4
                                                     :col              1
                                                     :row              1
                                                     :dashboard_tab_id -1
                                                     :card_id          card-id-1}
                                                    {:id               -2
                                                     :size_x           4
                                                     :size_y           4
                                                     :col              1
                                                     :row              2
                                                     :dashboard_tab_id -1
                                                     :card_id          card-id-1}
                                                    {:id               -1
                                                     :size_x           4
                                                     :size_y           4
                                                     :col              1
                                                     :row              3
                                                     :dashboard_tab_id -2
                                                     :card_id          card-id-2}]})
            tab-1-id (t2/select-one-pk :model/DashboardTab :name "New Tab 1" :dashboard_id dashboard-id)
            tab-2-id (t2/select-one-pk :model/DashboardTab :name "New Tab 2" :dashboard_id dashboard-id)]
        (is (=? {:dashcards [{:id               dashcard-1-id
                              :card_id          card-id-1
                              :dashboard_id     dashboard-id
                              :dashboard_tab_id tab-1-id}
                             {:id               pos-int?
                              :card_id          card-id-1
                              :dashboard_id     dashboard-id
                              :dashboard_tab_id tab-1-id}
                             {:id               pos-int?
                              :card_id          card-id-2
                              :dashboard_id     dashboard-id
                              :dashboard_tab_id tab-2-id}]
                 :tabs      [{:id           tab-1-id
                              :dashboard_id dashboard-id
                              :name         "New Tab 1"
                              :position     0}
                             {:id           tab-2-id
                              :dashboard_id dashboard-id
                              :name         "New Tab 2"
                              :position     1}]}
                (update resp :dashcards #(sort dashboard-card/dashcard-comparator %))))))))

(deftest update-cards-error-handling-test
  (testing "PUT /api/dashboard/:id"
    (with-simple-dashboard-with-tabs [{:keys [dashboard-id]}]
      (testing "if a dashboard has multiple tabs, check if all cards from the request has a tab_id"
        (is (= "This dashboard has tab, makes sure every card has a tab"
               (mt/user-http-request :crowberto :put 400 (format "dashboard/%d" dashboard-id)
                                     {:dashcards (conj
                                                  (current-cards dashboard-id)
                                                  {:id     -1
                                                   :size_x 4
                                                   :size_y 4
                                                   :col    1
                                                   :row    1})
                                      :tabs      (tabs dashboard-id)})))))))

(deftest update-cards-auto-assign-single-tab-test
  (testing "PUT /api/dashboard/:id - auto-assign null dashboard_tab_id to the single tab (metabase#67971)"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id} {}
       :model/Card          {card-id :id}      {}
       :model/DashboardTab  {tab-id :id}       {:name "Tab 1" :dashboard_id dashboard-id :position 0}
       :model/DashboardCard _                  {:dashboard_id     dashboard-id
                                                :card_id          card-id
                                                :dashboard_tab_id tab-id}]
      (testing "when dashboard has exactly one tab, cards with null dashboard_tab_id are auto-assigned to that tab"
        (let [resp (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dashboard-id)
                                         {:dashcards (conj
                                                      (current-cards dashboard-id)
                                                      {:id     -1
                                                       :size_x 4
                                                       :size_y 4
                                                       :col    1
                                                       :row    1
                                                       :card_id card-id})
                                          :tabs      [{:id tab-id :name "Tab 1"}]})
              new-card (last (sort-by :id (:dashcards resp)))]
          ;; The new card should have been auto-assigned to the single tab
          (is (= tab-id (:dashboard_tab_id new-card))))))))

(deftest update-tabs-track-snowplow-test
  (mt/with-temp
    [:model/Dashboard               {dashboard-id :id}  {}
     :model/DashboardTab     {dashtab-id-1 :id}  {:name "Tab 1" :dashboard_id dashboard-id :position 0}
     :model/DashboardTab     {dashtab-id-2 :id}  {:name "Tab 2" :dashboard_id dashboard-id :position 1}
     :model/DashboardTab     _                   {:name "Tab 3" :dashboard_id dashboard-id :position 2}]
    (testing "create and delete tabs events are tracked"
      (snowplow-test/with-fake-snowplow-collector
        (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                              {:tabs      [{:id   dashtab-id-1
                                            :name "Tab 1 edited"}
                                           {:id   dashtab-id-2
                                            :name "Tab 2"}
                                           {:id   -1
                                            :name "New tab 1"}
                                           {:id   -2
                                            :name "New tab 2"}]
                               :dashcards []})
        (is (= [{:data {"dashboard_id"   dashboard-id
                        "num_tabs"       1
                        "total_num_tabs" 4
                        "event"          "dashboard_tab_deleted"},
                 :user-id (str (mt/user->id :rasta))}
                {:data {"dashboard_id"   dashboard-id
                        "num_tabs"       2
                        "total_num_tabs" 4
                        "event"          "dashboard_tab_created"}
                 :user-id (str (mt/user->id :rasta))}]
               (take-last 2 (snowplow-test/pop-event-data-and-user-id!))))))
    (testing "send nothing if tabs are unchanged"
      (snowplow-test/with-fake-snowplow-collector
        (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                              {:tabs      (tabs dashboard-id)
                               :dashcards []})
        (is (= 0 (count (snowplow-test/pop-event-data-and-user-id!))))))))

(deftest update-dashcards-track-question-added-snowplow-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {card-id :id}      {}]
    (with-dashboards-in-writeable-collection! [dashboard-id]
      (api.card-test/with-cards-in-readable-collection! [card-id]
        (snowplow-test/with-fake-snowplow-collector
          (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                {:dashcards [{:id     -1
                                              :card_id card-id
                                              :row    0
                                              :col    0
                                              :size_x 4
                                              :size_y 4}]
                                 :tabs      []})
          (is (some #{{:data    {"dashboard_id" dashboard-id
                                 "question_id"  card-id
                                 "event"        "question_added_to_dashboard"}
                       :user-id (str (mt/user->id :rasta))}}
                    (snowplow-test/pop-event-data-and-user-id!))))))))

;;; -------------------------------------- Create dashcards tests ---------------------------------------

(deftest simple-creation-with-no-additional-series-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card {card-id :id}] {}
    (with-dashboards-in-writeable-collection! [dashboard-id]
      (api.card-test/with-cards-in-readable-collection! [card-id]
        (let [resp (:dashcards (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                                     {:dashcards [{:id                     -1
                                                                   :card_id                card-id
                                                                   :row                    4
                                                                   :col                    4
                                                                   :size_x                 4
                                                                   :size_y                 4
                                                                   :parameter_mappings     [{:parameter_id "abc"
                                                                                             :card_id      123
                                                                                             :target       [:dimension [:template-tag "foo"]]}]
                                                                   :visualization_settings {}}]
                                                      :tabs      []}))]
          ;; extra sure here because the dashcard we given has a negative id
          (testing "the inserted dashcards has ids auto-generated"
            (is (pos-int? (:id (first resp)))))
          (is (=? {:size_x                     4
                   :size_y                     4
                   :col                        4
                   :row                        4
                   :series                     []
                   :dashboard_tab_id           nil
                   :parameter_mappings         [{:parameter_id "abc" :card_id 123, :target ["dimension" ["template-tag" "foo"]]}]
                   :visualization_settings     {}
                   :created_at                 true
                   :updated_at                 true
                   :collection_authority_level nil}
                  (-> resp
                      first
                      (dissoc :id :dashboard_id :action_id :card_id :entity_id)
                      (update :created_at boolean)
                      (update :updated_at boolean))))
          (is (= [{:size_x                 4
                   :size_y                 4
                   :col                    4
                   :row                    4
                   :parameter_mappings     [{:parameter_id "abc", :card_id 123, :target [:dimension [:template-tag "foo"]]}]
                   :visualization_settings {}}]
                 (map (partial into {})
                      (t2/select [:model/DashboardCard :size_x :size_y :col :row :parameter_mappings :visualization_settings]
                                 :dashboard_id dashboard-id)))))))))

(deftest can-update-card-parameter-with-legacy-field-and-expression-test
  (testing "PUT /api/dashboard/:id/cards accepts legacy field as parameter's target"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Card      {card-id :id}      {}]
      (let [resp (:cards (mt/user-http-request :crowberto :put 200 (format "dashboard/%d/cards" dashboard-id)
                                               {:cards [{:id                     -1
                                                         :card_id                card-id
                                                         :row                    0
                                                         :col                    0
                                                         :size_x                 4
                                                         :size_y                 4
                                                         :parameter_mappings     [{:parameter_id "abc"
                                                                                   :card_id card-id
                                                                                   :target [:dimension [:field-id (mt/id :venues :id)]]}]}]}))]
        (is (some? (t2/select-one :model/DashboardCard :id (:id (first resp))))))))
  (testing "PUT /api/dashboard/:id/cards accepts expression as parammeter's target"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Card      {card-id :id}      {:dataset_query (mt/mbql-query venues {:expressions {"A" [:+ (mt/$ids $venues.price) 1]}})}]
      (let [resp (:cards (mt/user-http-request :crowberto :put 200 (format "dashboard/%d/cards" dashboard-id)
                                               {:cards [{:id                     -1
                                                         :card_id                card-id
                                                         :row                    0
                                                         :col                    0
                                                         :size_x                 4
                                                         :size_y                 4
                                                         :parameter_mappings     [{:parameter_id "abc"
                                                                                   :card_id card-id
                                                                                   :target [:dimension [:expression "A"]]}]}]}))]
        (is (some? (t2/select-one :model/DashboardCard :id (:id (first resp)))))))))

(deftest new-dashboard-card-with-additional-series-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Card      {card-id :id} {}
                 :model/Card      {series-id-1 :id} {:name "Series Card"}]
    (with-dashboards-in-writeable-collection! [dashboard-id]
      (api.card-test/with-cards-in-readable-collection! [card-id series-id-1]
        (let [dashboard-cards (:dashcards (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dashboard-id)
                                                                {:dashcards [{:id      -1
                                                                              :card_id card-id
                                                                              :row     4
                                                                              :col     4
                                                                              :size_x  4
                                                                              :size_y  4
                                                                              :series  [{:id series-id-1}]}]
                                                                 :tabs      []}))]
          (is (=? [{:row                        4
                    :col                        4
                    :size_x                     4
                    :size_y                     4
                    :parameter_mappings         []
                    :visualization_settings     {}
                    :series                     [{:name                   "Series Card"
                                                  :description            nil
                                                  :dataset_query          (:dataset_query api.card-test/card-defaults)
                                                  :display                "table"
                                                  :visualization_settings {}}]
                    :created_at                 true
                    :updated_at                 true}]
                  (remove-ids-and-booleanize-timestamps dashboard-cards)))
          (is (= [{:size_x 4
                   :size_y 4
                   :col    4
                   :row    4}]
                 (map (partial into {})
                      (t2/select [:model/DashboardCard :size_x :size_y :col :row], :dashboard_id dashboard-id))))
          (is (= #{0}
                 (t2/select-fn-set :position :model/DashboardCardSeries, :dashboardcard_id (:id (first dashboard-cards))))))))))

(deftest dashcard-action-create-update-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (doseq [action-type [:implicit :query]]
        (mt/with-actions [{:keys [action-id]} {:type action-type :visualization_settings {:hello true}}]
          (testing (str "Creating dashcard with action: " action-type)
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
              (is (partial= [{:visualization_settings {:label "Update"}
                              :action_id              action-id
                              :card_id                nil}]
                            (:dashcards (mt/user-http-request :crowberto :put 200 (format "dashboard/%s" dashboard-id)
                                                              {:dashcards [{:id                     -1
                                                                            :size_x                 1
                                                                            :size_y                 1
                                                                            :row                    1
                                                                            :col                    1
                                                                            :card_id                nil
                                                                            :action_id              action-id
                                                                            :visualization_settings {:label "Update"}}]
                                                               :tabs      []}))))
              (is (partial= {:dashcards [{:action {:visualization_settings   {:hello true}
                                                   :type                     (name action-type)
                                                   :parameters               [{:id "id"}]
                                                   :database_enabled_actions true
                                                   :database_id              (mt/id)}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))))))))

(deftest dashcard-action-database-enabled-actions-test
  (testing "database_enabled_actions should hydrate according to database-enable-actions setting"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (mt/with-actions-test-data
        (doseq [enable-actions? [true false]
                encrypt-db?     [true false]]
          (mt/with-temp-env-var-value! [mb-encryption-secret-key encrypt-db?]
            (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-actions enable-actions?}}
              (mt/with-actions [{:keys [action-id]} {:type :query :visualization_settings {:hello true}}]
                (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                               :model/DashboardCard _ {:action_id action-id, :dashboard_id dashboard-id}]
                  (is (partial= {:dashcards [{:action {:database_enabled_actions enable-actions?}}]}
                                (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))))))))))

(deftest dashcard-action-can-write-test
  (testing "Dashcard actions hydrate can_write, which only admins have"
    (mt/test-driver :h2
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard _ {:action_id action-id :card_id model-id :dashboard_id dashboard-id}]
            (doseq [[user can-write?] [[:crowberto true] [:rasta false]]]
              (testing user
                (is (partial= {:dashcards [{:action {:id action-id :can_write can-write?}}]}
                              (mt/user-http-request user :get 200 (format "dashboard/%s" dashboard-id))))))))))))

(deftest add-card-parameter-mapping-permissions-test
  (testing "PUT /api/dashboard/:id"
    (testing "Should check current user's data permissions for the `parameter_mapping`"
      (do-with-add-card-parameter-mapping-permissions-fixtures!
       (fn [{:keys [card-id mappings add-card! dashcards]}]
         (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
         (is (= "You must have data permissions to add a parameter referencing this Field."
                (add-card! 403)))
         (is (= []
                (dashcards)))
         (testing "Permissions for a different table in the same DB should not count"
           (data-perms/set-table-permission! (perms-group/all-users) (mt/id :categories) :perms/create-queries :query-builder)
           (is (= "You must have data permissions to add a parameter referencing this Field."
                  (add-card! 403)))
           (is (= []
                  (dashcards))))
         (testing "If they have data permissions, it should be ok"
           (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
           (is (=? [{:card_id            card-id
                     :parameter_mappings [{:parameter_id "_CATEGORY_ID_"
                                           :target       ["dimension" ["field" (mt/id :venues :category_id) nil]]}]}]
                   (:dashcards (add-card! 200))))
           (is (=? [{:card_id            card-id
                     :parameter_mappings mappings}]
                   (dashcards)))))))))

(deftest adding-archived-cards-to-dashboard-is-not-allowed
  (mt/with-temp
    [:model/Dashboard {dashboard-id :id} {}
     :model/Card      {card-id :id}      {:archived true}]
    (is (= "The object has been archived."
           (:message (mt/user-http-request :rasta :put 404 (format "dashboard/%d" dashboard-id)
                                           {:dashcards [{:id                     -1
                                                         :card_id                card-id
                                                         :row                    4
                                                         :col                    4
                                                         :size_x                 4
                                                         :size_y                 4
                                                         :parameter_mappings     [{:parameter_id "abc"
                                                                                   :card_id      123
                                                                                   :target       [:dimension [:template-tag "foo"]]}]
                                                         :visualization_settings {}}]
                                            :tabs      []}))))))

;;; -------------------------------------- Update dashcards only tests ---------------------------------------

(deftest update-cards-test
  (testing "PUT /api/dashboard/:id"
    ;; fetch a dashboard WITH a dashboard card on it
    (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                   :model/Card          {card-id :id} {}
                   :model/DashboardCard {dashcard-id-1 :id} {:dashboard_id dashboard-id, :card_id card-id}
                   :model/DashboardCard {dashcard-id-2 :id} {:dashboard_id dashboard-id, :card_id card-id}
                   :model/Card          {series-id-1 :id}   {:name "Series Card"}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        (move-cards-to-dashboard-collection! dashboard-id [card-id series-id-1])
        (is (= {:size_x                     4
                :size_y                     4
                :col                        0
                :row                        0
                :series                     []
                :parameter_mappings         []
                :inline_parameters          []
                :visualization_settings     {}
                :created_at                 true
                :updated_at                 true}
               (remove-ids-and-booleanize-timestamps (dashboard-card/retrieve-dashboard-card dashcard-id-1))))
        (is (= {:size_x                     4
                :size_y                     4
                :col                        0
                :row                        0
                :parameter_mappings         []
                :inline_parameters          []
                :visualization_settings     {}
                :series                     []
                :created_at                 true
                :updated_at                 true}
               (remove-ids-and-booleanize-timestamps (dashboard-card/retrieve-dashboard-card dashcard-id-2))))
        ;; TODO adds tests for return
        (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                              {:dashcards [{:id     dashcard-id-1
                                            :size_x 4
                                            :size_y 2
                                            :col    0
                                            :row    0
                                            :series [{:id series-id-1}]}
                                           {:id     dashcard-id-2
                                            :size_x 1
                                            :size_y 1
                                            :col    1
                                            :row    3}]
                               :tabs      []})
        (is (= {:size_x                     4
                :size_y                     2
                :col                        0
                :row                        0
                :parameter_mappings         []
                :inline_parameters          []
                :visualization_settings     {}
                :series                     [{:name                   "Series Card"
                                              :description            nil
                                              :display                :table
                                              :type                   :question
                                              :dataset_query          {}
                                              :visualization_settings {}}]
                :created_at                 true
                :updated_at                 true}
               (remove-ids-and-booleanize-timestamps (dashboard-card/retrieve-dashboard-card dashcard-id-1))))
        (is (= {:size_x                     1
                :size_y                     1
                :col                        1
                :row                        3
                :parameter_mappings         []
                :inline_parameters          []
                :visualization_settings     {}
                :series                     []
                :created_at                 true
                :updated_at                 true}
               (remove-ids-and-booleanize-timestamps (dashboard-card/retrieve-dashboard-card dashcard-id-2))))))))

(deftest update-cards-empty-card-title-test
  (testing "PUT /api/dashboard/:id keeps an empty card.title, so a cleared title stays cleared (metabase#12013, metabase#36788)"
    (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                   :model/Card          {card-id :id}      {:name "Orders"}
                   :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id, :card_id card-id}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        (move-cards-to-dashboard-collection! dashboard-id [card-id])
        (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                              {:dashcards [{:id                     dashcard-id
                                            :size_x                 4
                                            :size_y                 4
                                            :col                    0
                                            :row                    0
                                            :visualization_settings {:card.title ""}}]
                               :tabs      []})
        (is (= {:card.title ""}
               (-> (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dashboard-id))
                   :dashcards
                   first
                   :visualization_settings)))))))

(deftest update-cards-parameter-mapping-permissions-test
  (testing "PUT /api/dashboard/:id"
    (testing "Should check current user's data permissions for the `parameter_mapping`"
      (do-with-update-cards-parameter-mapping-permissions-fixtures!
       (fn [{:keys [dashboard-id card-id original-mappings update-mappings! update-size! new-dashcard-info new-mappings]}]
         (testing "Should *NOT* be allowed to update the `:parameter_mappings` without proper data permissions"
           (is (= "You must have data permissions to add a parameter referencing this Field."
                  (update-mappings! 403)))
           (is (= original-mappings
                  (t2/select-one-fn :parameter_mappings :model/DashboardCard :dashboard_id dashboard-id, :card_id card-id))))
         (testing "Changing another column should be ok even without data permissions."
           (update-size!)
           (is (= (:size_x new-dashcard-info)
                  (t2/select-one-fn :size_x :model/DashboardCard :dashboard_id dashboard-id, :card_id card-id))))
         (testing "Should be able to update `:parameter_mappings` *with* proper data permissions."
           (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
           (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
           (update-mappings! 200)
           (is (= new-mappings
                  (t2/select-one-fn :parameter_mappings :model/DashboardCard :dashboard_id dashboard-id, :card_id card-id)))))))))

(deftest update-action-cards-test
  (mt/with-actions-enabled
    (testing "PUT /api/dashboard/:id"
      ;; fetch a dashboard WITH a dashboard card on it
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                     :model/Card          {model-id :id} {:type :model}
                     :model/Card          {model-id-2 :id} {:type :model}
                     :model/Action        {action-id :id} {:model_id model-id :type :implicit :name "action"}
                     ;; Put the **same** card on the dashboard as both an action card and a question card
                     :model/DashboardCard action-card {:dashboard_id dashboard-id
                                                       :action_id action-id
                                                       :card_id model-id}
                     :model/DashboardCard question-card {:dashboard_id dashboard-id, :card_id model-id}]
        (with-dashboards-in-writeable-collection! [dashboard-id]
          (move-cards-to-dashboard-collection! dashboard-id [model-id model-id-2])
          ;; TODO adds test for return
          ;; Update **both** cards to use the new card id
          (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dashboard-id)
                                {:dashcards [(assoc action-card :card_id model-id-2)
                                             (assoc question-card :card_id model-id-2)]
                                 :tabs      []})
          (testing "Both updated card ids should be reflected after making the dashcard changes."
            (is (partial= [{:card_id model-id-2}
                           {:card_id model-id-2}]
                          (t2/select :model/DashboardCard :dashboard_id dashboard-id {:order-by [:id]})))))))))

(deftest update-tabs-test
  (with-simple-dashboard-with-tabs [{:keys [dashboard-id dashtab-id-1 dashtab-id-2]}]
    (testing "change tab name and change the position"
      (is (=? [{:id       dashtab-id-2
                :name     "Tab 2"}
               {:id       dashtab-id-1
                :name     "Tab 1 edited"}]
              (:tabs (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dashboard-id)
                                           {:tabs      [{:id   dashtab-id-2
                                                         :name "Tab 2"}
                                                        {:id   dashtab-id-1
                                                         :name "Tab 1 edited"}]
                                            :dashcards (current-cards dashboard-id)})))))))

;;; -------------------------------------- Delete dashcards tests ---------------------------------------

(deftest delete-cards-test
  (testing "PUT /api/dashboard/id to delete"
    (testing "partial delete"
      ;; fetch a dashboard WITH a dashboard card on it
      (mt/with-temp [:model/Dashboard           {dashboard-id :id}   {}
                     :model/Card                {card-id :id}        {}
                     :model/Card                {series-id-1 :id}    {}
                     :model/Card                {series-id-2 :id}    {}
                     :model/DashboardCard       {dashcard-id-1 :id}  {:dashboard_id dashboard-id, :card_id card-id}
                     :model/DashboardCard       {_dashcard-id-2 :id} {:dashboard_id dashboard-id, :card_id card-id}
                     :model/DashboardCard       {dashcard-id-3 :id}  {:dashboard_id dashboard-id, :card_id card-id}
                     :model/DashboardCardSeries _                    {:dashboardcard_id dashcard-id-1, :card_id series-id-1, :position 0}
                     :model/DashboardCardSeries _                    {:dashboardcard_id dashcard-id-1, :card_id series-id-2, :position 1}
                     :model/DashboardCardSeries _                    {:dashboardcard_id dashcard-id-3, :card_id series-id-1, :position 0}]
        (with-dashboards-in-writeable-collection! [dashboard-id]
          (move-cards-to-dashboard-collection! dashboard-id [card-id series-id-1 series-id-2])
          (is (= 3
                 (count (t2/select-pks-set :model/DashboardCard, :dashboard_id dashboard-id))))
          (is (=? {:dashcards [{:id     dashcard-id-3
                                :series [{:id series-id-1}]}]
                   :tabs      []}
                  (mt/user-http-request :rasta :put 200
                                        (format "dashboard/%d" dashboard-id) {:dashcards [(dashcard-like-response dashcard-id-3)]
                                                                              :tabs      []})))
          (is (= 1
                 (count (t2/select-pks-set :model/DashboardCard, :dashboard_id dashboard-id)))))))
    (testing "prune"
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                     :model/Card          {card-id :id}      {}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id, :card_id card-id}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id, :card_id card-id}]
        (with-dashboards-in-writeable-collection! [dashboard-id]
          (is (= 2
                 (count (t2/select-pks-set :model/DashboardCard, :dashboard_id dashboard-id))))
          (is (=? {:tabs      []
                   :dashcards []}
                  (mt/user-http-request :rasta :put 200
                                        (format "dashboard/%d" dashboard-id) {:dashcards []
                                                                              :tabs      []})))
          (is (= 0
                 (count (t2/select-pks-set :model/DashboardCard, :dashboard_id dashboard-id)))))))))

(deftest delete-tabs-test
  (testing "PUT /api/dashboard/:id to delete"
    (testing "partial delete"
      (with-simple-dashboard-with-tabs [{:keys [dashboard-id dashtab-id-1 dashtab-id-2]}]
        (testing "we have 2 tabs, each has 1 card to begin with"
          (is (= 2
                 (t2/count :model/DashboardCard, :dashboard_id dashboard-id)))
          (is (= 2
                 (t2/count :model/DashboardTab :dashboard_id dashboard-id))))
        (is (=? {:tabs [{:id dashtab-id-1}]}
                (mt/user-http-request :rasta :put 200
                                      (format "dashboard/%d" dashboard-id)
                                      {:tabs      [(t2/select-one :model/DashboardTab :id dashtab-id-1)]
                                       :dashcards (remove #(= (:dashboard_tab_id %) dashtab-id-2) (current-cards dashboard-id))})))
        (testing "deteted 1 tab, we should have"
          (testing "1 card left"
            (is (= 1
                   (t2/count :model/DashboardCard :dashboard_id dashboard-id))))
          (testing "1 tab left"
            (is (= 1
                   (t2/count :model/DashboardTab :dashboard_id dashboard-id)))))))
    (testing "prune"
      (with-simple-dashboard-with-tabs [{:keys [dashboard-id]}]
        (testing "we have 2 tabs, each has 1 card to begin with"
          (is (= 2
                 (t2/count :model/DashboardCard, :dashboard_id dashboard-id)))
          (is (= 2
                 (t2/count :model/DashboardTab :dashboard_id dashboard-id))))
        (is (=? {:tabs      []
                 :dashcards []}
                (mt/user-http-request :rasta :put 200
                                      (format "dashboard/%d" dashboard-id)
                                      {:tabs      []
                                       :dashcards []})))
        (testing "dashboard should be empty"
          (testing "0 card left"
            (is (= 0
                   (t2/count :model/DashboardCard :dashboard_id dashboard-id))))
          (testing "0 tab left"
            (is (= 0
                   (t2/count :model/DashboardTab :dashboard_id dashboard-id)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            PUBLIC SHARING ENDPOINTS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- shared-dashboard []
  {:public_uuid       (str (random-uuid))
   :made_public_by_id (mt/user->id :crowberto)})

;;; -------------------------------------- POST /api/dashboard/:id/public_link ---------------------------------------

(deftest share-dashboard-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (testing "Test that we can share a Dashboard"
      (mt/with-temp [:model/Dashboard dashboard]
        (let [{uuid :uuid} (mt/user-http-request :crowberto :post 200
                                                 (format "dashboard/%d/public_link" (u/the-id dashboard)))]
          (is (t2/exists? :model/Dashboard :id (u/the-id dashboard), :public_uuid uuid))
          (testing "Test that if a Dashboard has already been shared we reuse the existing UUID"
            (is (= uuid
                   (:uuid (mt/user-http-request :crowberto :post 200
                                                (format "dashboard/%d/public_link" (u/the-id dashboard))))))))))
    (mt/with-temp [:model/Dashboard dashboard]
      (testing "Test that we *cannot* share a Dashboard if we aren't admins"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 (format "dashboard/%d/public_link" (u/the-id dashboard))))))
      (testing "Test that we *cannot* share a Dashboard if the setting is disabled"
        (mt/with-temporary-setting-values [enable-public-sharing false]
          (is (= "Public sharing is not enabled."
                 (mt/user-http-request :crowberto :post 400 (format "dashboard/%d/public_link" (u/the-id dashboard))))))))
    (testing "Test that we get a 404 if the Dashboard doesn't exist"
      (is (= "Not found."
             (mt/user-http-request :crowberto :post 404 (format "dashboard/%d/public_link" Integer/MAX_VALUE)))))))

(deftest share-dashboard-on-routed-database-test
  (when config/ee-available?
    (testing "POST /api/dashboard/:id/public_link"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (mt/with-premium-features #{:database-routing}
          (testing "a Dashboard with a Card on a routed database that does not allow anonymous access cannot be shared"
            (mt/with-temp [:model/DatabaseRouter _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard     dashboard  {}
                           :model/Card          card       {}
                           :model/DashboardCard _          {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "dashboard/%d/public_link" (u/the-id dashboard)))))
              (is (not (t2/exists? :model/Dashboard :id (u/the-id dashboard), :public_uuid [:not= nil])))))
          (testing "a Dashboard whose Cards live elsewhere but whose filter draws its value list from the routed
                 database refuses: it reaches that database through something it renders, not through its own Cards"
            (mt/with-temp [:model/DatabaseRouter _            {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Database       other        {}
                           :model/Card           value-source {}
                           :model/Card           main         {:database_id (u/the-id other)}
                           :model/Dashboard      dashboard
                           {:parameters [(public-sharing.test-util/card-value-source-parameter
                                          (u/the-id value-source))]}
                           :model/DashboardCard  _            {:dashboard_id (u/the-id dashboard)
                                                               :card_id      (u/the-id main)}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "dashboard/%d/public_link" (u/the-id dashboard)))))
              (is (not (t2/exists? :model/Dashboard :id (u/the-id dashboard), :public_uuid [:not= nil])))))
          (testing "a Card reaching the routed database only as a series on one of its DashboardCards refuses too"
            (mt/with-temp [:model/DatabaseRouter      _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Database            other     {}
                           :model/Dashboard           dashboard {}
                           :model/Card                main      {:database_id (u/the-id other)}
                           :model/DashboardCard       dashcard  {:dashboard_id (u/the-id dashboard)
                                                                 :card_id      (u/the-id main)}
                           :model/Card                series    {}
                           :model/DashboardCardSeries _         {:dashboardcard_id (u/the-id dashcard)
                                                                 :card_id          (u/the-id series)}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
          (testing "the permission check runs before the refusal, so a non-admin is refused generically and the
                 explanation naming the database reaches only a viewer who could act on it"
            (mt/with-temp [:model/DatabaseRouter _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard      dashboard {}
                           :model/Card           card      {}
                           :model/DashboardCard  _         {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403
                                           (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
          (testing "an already-shared Dashboard still returns its existing link, so a dead one stays deletable"
            (mt/with-temp [:model/DatabaseRouter _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard     dashboard  (shared-dashboard)
                           :model/Card          card       {}
                           :model/DashboardCard _          {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (= (:public_uuid dashboard)
                     (:uuid (mt/user-http-request :crowberto :post 200
                                                  (format "dashboard/%d/public_link" (u/the-id dashboard))))))))
          (testing "once an admin allows anonymous access it can"
            (mt/with-temp [:model/DatabaseRouter _         {:database_id              (mt/id)
                                                            :user_attribute           "db_name"
                                                            :anonymous_access_granted true}
                           :model/Dashboard     dashboard  {}
                           :model/Card          card       {}
                           :model/DashboardCard _          {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
          (testing "a Dashboard whose only Card on the routed database is archived renders nothing anonymously -- the
                 public dashcard route 404s on it -- so it can"
            (mt/with-temp [:model/DatabaseRouter _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard      dashboard {}
                           :model/Card           card      {:archived true}
                           :model/DashboardCard  _         {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
          (testing "an empty Dashboard on a routed database queries nothing, so it can"
            (mt/with-temp [:model/DatabaseRouter _        {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard     dashboard {}]
              (is (=? {:uuid string?}
                      (mt/user-http-request :crowberto :post 200
                                            (format "dashboard/%d/public_link" (u/the-id dashboard))))))))
        (testing "without the database-routing feature it is still refused: the router refuses anonymous queries either way"
          (mt/with-premium-features #{}
            (mt/with-temp [:model/DatabaseRouter _         {:database_id (mt/id), :user_attribute "db_name"}
                           :model/Dashboard     dashboard  {}
                           :model/Card          card       {}
                           :model/DashboardCard _          {:dashboard_id (u/the-id dashboard)
                                                            :card_id      (u/the-id card)}]
              (is (= (public-sharing.test-util/anonymous-access-refused-message (:name (mt/db)))
                     (mt/user-http-request :crowberto :post 400
                                           (format "dashboard/%d/public_link" (u/the-id dashboard)))))
              (is (not (t2/exists? :model/Dashboard :id (u/the-id dashboard), :public_uuid [:not= nil]))))))))))

(deftest delete-public-link-test
  (testing "DELETE /api/dashboard/:id/public_link"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (testing "Test that we can unshare a Dashboard"
        (mt/with-temp [:model/Dashboard dashboard (shared-dashboard)]
          (mt/user-http-request :crowberto :delete 204 (format "dashboard/%d/public_link" (u/the-id dashboard)))
          (is (= false
                 (t2/exists? :model/Dashboard :id (u/the-id dashboard), :public_uuid (:public_uuid dashboard))))))
      (testing "Test that we *cannot* unshare a Dashboard if we are not admins"
        (mt/with-temp [:model/Dashboard dashboard (shared-dashboard)]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :delete 403 (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
      (testing "Test that we get a 404 if Dashboard isn't shared"
        (mt/with-temp [:model/Dashboard dashboard]
          (is (= "Not found."
                 (mt/user-http-request :crowberto :delete 404 (format "dashboard/%d/public_link" (u/the-id dashboard)))))))
      (testing "Test that we get a 404 if Dashboard doesn't exist"
        (is (= "Not found."
               (mt/user-http-request :crowberto :delete 404 (format "dashboard/%d/public_link" Integer/MAX_VALUE))))))))

;;
(deftest fetch-public-dashboards-test
  (testing "GET /api/dashboard/public"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Dashboard _dashboard (shared-dashboard)]
        (testing "Test that it requires superuser"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "dashboard/public"))))
        (testing "Test that superusers can fetch a list of publicly-accessible dashboards"
          (is (= [{:name true, :id true, :public_uuid true}]
                 (for [dash (mt/user-http-request :crowberto :get 200 "dashboard/public")]
                   (m/map-vals boolean (select-keys dash [:name :id :public_uuid]))))))))))

(deftest fetch-embeddable-dashboards-test
  (testing "GET /api/dashboard/embeddable"
    (testing "Test that we can fetch a list of embeddable-accessible dashboards"
      (mt/with-temporary-setting-values [enable-embedding-modular true]
        (mt/with-temp [:model/Dashboard _ {:enable_embedding true}]
          (is (= [{:name true, :id true}]
                 (for [dash (mt/user-http-request :crowberto :get 200 "dashboard/embeddable")]
                   (m/map-vals boolean (select-keys dash [:name :id]))))))))
    (testing "and that we can still see them once guest embeds are turned off"
      (mt/with-temporary-setting-values [enable-embedding-modular false]
        (mt/with-temp [:model/Dashboard _ {:enable_embedding true}]
          (is (= [{:name true, :id true}]
                 (for [dash (mt/user-http-request :crowberto :get 200 "dashboard/embeddable")]
                   (m/map-vals boolean (select-keys dash [:name :id]))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                Tests for including query average duration info                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- base-64-encode-byte-arrays
  "Walk form `x` and convert any byte arrays in the results to base-64-encoded strings. This is useful when writing
  tests that return byte arrays (such as things that work with query hashes), since identical arrays are not
  considered equal."
  [x]
  (match/replace-all x #'bytes? (codec/base64-encode &match)))

(defn- fake-query [x]
  (lib/native-query (lib.tu/mock-metadata-provider {:database (assoc meta/database :id 55001)})
                    (format "SELECT %s" (pr-str x))))

(deftest ^:parallel dashcard->query-hashes-test
  (doseq [[dashcard expected]
          [[{:card {:dataset_query (fake-query 1)}}
            ["S7xKRDQIVA4k/rzNGAc6PyMCvMiYs2MTkAJK5gwBGHU="
             "F2yzgei1xfnQhNcakBq9c/q3lg0K9QDtWUHYOKGpBsM="]]
           [{:card   {:dataset_query (fake-query 2)}
             :series [{:dataset_query (fake-query 3)}
                      {:dataset_query (fake-query 4)}]}
            ["Kwc08fDZ5ei23pNS0lwowiWGfBi10DWnTDWYy77Ytp8="
             "Vr+1nZAZnqppFuXuxTZSo4tD4QbKzHXF/zeXsYMw8sg="
             "LTCeTqzWT5nW1vzfopiEmat+O0dxfB493ufMf/XGRiU="
             "uYWx5Pm/jhmibG/8+DM44fiPeWTSs5YXYN159yOr1Vs="
             "SIMWVAbMGgvozr1bSIWol6uCKKUDEqCL469OsN4dlsI="
             "thIvyA4Q/suKFAQiq0xJJLtSML2i5UHgw9WoTOdRGs4="]]]]
    (testing (pr-str dashcard)
      (is (= expected
             (base-64-encode-byte-arrays (#'api.dashboard/dashcard->query-hashes dashcard)))))))

(deftest ^:parallel dashcards->query-hashes-test
  (is (= ["S7xKRDQIVA4k/rzNGAc6PyMCvMiYs2MTkAJK5gwBGHU="
          "F2yzgei1xfnQhNcakBq9c/q3lg0K9QDtWUHYOKGpBsM="
          "Kwc08fDZ5ei23pNS0lwowiWGfBi10DWnTDWYy77Ytp8="
          "Vr+1nZAZnqppFuXuxTZSo4tD4QbKzHXF/zeXsYMw8sg="
          "LTCeTqzWT5nW1vzfopiEmat+O0dxfB493ufMf/XGRiU="
          "uYWx5Pm/jhmibG/8+DM44fiPeWTSs5YXYN159yOr1Vs="
          "SIMWVAbMGgvozr1bSIWol6uCKKUDEqCL469OsN4dlsI="
          "thIvyA4Q/suKFAQiq0xJJLtSML2i5UHgw9WoTOdRGs4="]
         (base-64-encode-byte-arrays
          (#'api.dashboard/dashcards->query-hashes
           [{:card {:dataset_query (fake-query 1)}}
            {:card   {:dataset_query (fake-query 2)}
             :series [{:dataset_query (fake-query 3)}
                      {:dataset_query (fake-query 4)}]}])))))

(deftest ^:parallel add-query-average-duration-to-dashcards-test
  (is (= [{:card   {:dataset_query (fake-query 1), :query_average_duration 111}
           :series []}
          {:card   {:dataset_query (fake-query 2), :query_average_duration 333}
           :series [{:dataset_query (fake-query 3), :query_average_duration 555}
                    {:dataset_query (fake-query 4), :query_average_duration 777}]}]
         (#'api.dashboard/add-query-average-duration-to-dashcards
          [{:card {:dataset_query (fake-query 1)}}
           {:card   {:dataset_query (fake-query 2)}
            :series [{:dataset_query (fake-query 3)}
                     {:dataset_query (fake-query 4)}]}]
          (into {} (for [[k v] {"S7xKRDQIVA4k/rzNGAc6PyMCvMiYs2MTkAJK5gwBGHU=" 111
                                "F2yzgei1xfnQhNcakBq9c/q3lg0K9QDtWUHYOKGpBsM=" 222
                                "Kwc08fDZ5ei23pNS0lwowiWGfBi10DWnTDWYy77Ytp8=" 333
                                "Vr+1nZAZnqppFuXuxTZSo4tD4QbKzHXF/zeXsYMw8sg=" 444
                                "LTCeTqzWT5nW1vzfopiEmat+O0dxfB493ufMf/XGRiU=" 555
                                "uYWx5Pm/jhmibG/8+DM44fiPeWTSs5YXYN159yOr1Vs=" 666
                                "SIMWVAbMGgvozr1bSIWol6uCKKUDEqCL469OsN4dlsI=" 777
                                "thIvyA4Q/suKFAQiq0xJJLtSML2i5UHgw9WoTOdRGs4=" 888}]
                     [(mapv int (codec/base64-decode k)) v]))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Test related/recommended entities                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest related-and-recommended-entities-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id}]
    (is (= #{:cards}
           (-> (mt/user-http-request :crowberto :get 200 (format "dashboard/%s/related" dashboard-id)) keys set)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Chain Filter Endpoints                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-chain-filter-fixtures
  ([f]
   (do-with-chain-filter-fixtures nil f))

  ([dashboard-values f]
   (mt/with-temp
     [:model/Card          {source-card-id :id} (merge (mt/card-with-source-metadata-for-query (mt/mbql-query categories {:limit 5}))
                                                       {:database_id (mt/id)
                                                        :table_id    (mt/id :categories)})
      :model/Dashboard     dashboard (merge {:parameters [{:name "Category Name"
                                                           :slug "category_name"
                                                           :id   "_CATEGORY_NAME_"
                                                           :type "category"}
                                                          {:name "Category ID"
                                                           :slug "category_id"
                                                           :id   "_CATEGORY_ID_"
                                                           :type "category"}
                                                          {:name "Price"
                                                           :slug "price"
                                                           :id   "_PRICE_"
                                                           :type "category"}
                                                          {:name "ID"
                                                           :slug "id"
                                                           :id   "_ID_"
                                                           :type "category"}
                                                          {:name                 "Static Category"
                                                           :slug                 "static_category"
                                                           :id                   "_STATIC_CATEGORY_"
                                                           :type                 "category"
                                                           :values_source_type   "static-list"
                                                           :values_source_config {:values ["African" "American" "Asian"]}}
                                                          {:name                 "Static Category label"
                                                           :slug                 "static_category_label"
                                                           :id                   "_STATIC_CATEGORY_LABEL_"
                                                           :type                 "category"
                                                           :values_source_type   "static-list"
                                                           :values_source_config {:values [["African" "Af"] ["American" "Am"] ["Asian" "As"]]}}
                                                          {:id                   "_CARD_"
                                                           :type                 "category"
                                                           :name                 "CATEGORY"
                                                           :values_source_type   "card"
                                                           :values_source_config {:card_id     source-card-id
                                                                                  :value_field (mt/$ids $categories.name)}}
                                                          {:name "Not Category Name"
                                                           :slug "not_category_name"
                                                           :id   "_NOT_CATEGORY_NAME_"
                                                           :type :string/!=}
                                                          {:name    "Category Contains"
                                                           :slug    "category_contains"
                                                           :id      "_CATEGORY_CONTAINS_"
                                                           :type    :string/contains
                                                           :options {:case-sensitive false}}
                                                          {:name "Name", :slug "name", :id "_name_", :type :string/=}
                                                          {:name "Not Name", :slug "notname", :id "_notname_", :type :string/!=}
                                                          {:name "Contains", :slug "contains", :id "_contains_", :type :string/contains}]}
                                            dashboard-values)
      :model/Card          card {:database_id   (mt/id)
                                 :table_id      (mt/id :venues)
                                 :dataset_query (mt/mbql-query venues)}
      :model/Card          card2 {:database_id   (mt/id)
                                  :query_type    :native
                                  :name          "test question"
                                  :creator_id    (mt/user->id :crowberto)
                                  :dataset_query {:database (mt/id)
                                                  :type     :native
                                                  :native   {:query "SELECT COUNT(*) FROM categories WHERE {{name}} AND {{noname}}"
                                                             :template-tags
                                                             {"name"     {:name         "name"
                                                                          :display-name "Name"
                                                                          :id           "_CARD_ID_"
                                                                          :type         :dimension
                                                                          :field-id     (mt/id :categories :name)
                                                                          :widget-type  :string/=}
                                                              "notname"  {:name         "notname"
                                                                          :display-name "Not Name"
                                                                          :id           "_CARD_NOTNAME_"
                                                                          :type         :dimension
                                                                          :field-id     (mt/id :categories :name)
                                                                          :widget-type  :string/!=}
                                                              "contains" {:name         "contains"
                                                                          :display-name "Name Contains"
                                                                          :id           "_CARD_CONTAINS_"
                                                                          :type         :dimension
                                                                          :field-id     (mt/id :categories :name)
                                                                          :widget-type  :string/contains
                                                                          :options      {:case-sensitive false}}}}}}
      :model/DashboardCard dashcard {:card_id            (:id card)
                                     :dashboard_id       (:id dashboard)
                                     :parameter_mappings [{:parameter_id "_CATEGORY_NAME_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}
                                                          {:parameter_id "_CATEGORY_ID_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id)]}
                                                          {:parameter_id "_PRICE_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $price)]}
                                                          {:parameter_id "_ID_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $id)]}
                                                          {:parameter_id "_ID_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $id)]}
                                                          {:parameter_id "_STATIC_CATEGORY_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}
                                                          {:parameter_id "_STATIC_CATEGORY_LABEL_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}
                                                          {:parameter_id "_NOT_CATEGORY_NAME_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}
                                                          {:parameter_id "_CATEGORY_CONTAINS_"
                                                           :card_id      (:id card)
                                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}]}
      :model/DashboardCard dashcard2 {:card_id      (:id card2)
                                      :dashboard_id (:id dashboard)
                                      :parameter_mappings
                                      [{:parameter_id "_name_", :card_id (:id card2), :target [:dimension [:template-tag "name"]]}
                                       {:parameter_id "_notname_", :card_id (:id card2), :target [:dimension [:template-tag "notname"]]}
                                       {:parameter_id "_contains_", :card_id (:id card2), :target [:dimension [:template-tag "contains"]]}]}]
     (f {:dashboard  dashboard
         :card       card
         :dashcard   dashcard
         :card2      card2
         :dashcard2  dashcard2
         :param-keys {:category-name         "_CATEGORY_NAME_"
                      :category-id           "_CATEGORY_ID_"
                      :price                 "_PRICE_"
                      :id                    "_ID_"
                      :static-category       "_STATIC_CATEGORY_"
                      :static-category-label "_STATIC_CATEGORY_LABEL_"
                      :card                  "_CARD_"
                      :not-category-name     "_NOT_CATEGORY_NAME_"
                      :category-contains     "_CATEGORY_CONTAINS_"}}))))

(defmacro with-chain-filter-fixtures [[binding dashboard-values] & body]
  `(do-with-chain-filter-fixtures ~dashboard-values (fn [~binding] ~@body)))

(defn- add-query-params [url query-params]
  (let [query-params-str (str/join "&" (for [[k v] (partition 2 query-params)]
                                         (codec/form-encode {k v})))]
    (cond-> url
      (seq query-params-str) (str "?" query-params-str))))

(defn chain-filter-values-url [dashboard-or-id param-key & query-params]
  (add-query-params (format "dashboard/%d/params/%s/values" (u/the-id dashboard-or-id) (name param-key))
                    query-params))

(defn chain-filter-search-url [dashboard-or-id param-key query & query-params]
  {:pre [(some? param-key)]}
  (add-query-params (str (format "dashboard/%d/params/%s/search/" (u/the-id dashboard-or-id) (name param-key))
                         query)
                    query-params))

(deftest dashboard-chain-filter-permissions-test
  (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
    (let [url (chain-filter-values-url dashboard (:category-name param-keys))]
      (testing (str "\nGET /api/" url "\n")
        (testing "\nShow me names of categories that have expensive venues (price = 4), while I lack permissions."
          (mt/with-dynamic-fn-redefs [chain-filter/use-cached-field-values? (constantly false)]
            (binding [qp.perms/*card-id* nil] ;; this situation was observed when running constrained chain filters.
              (is (= {:values [["African"] ["American"] ["Artisan"] ["Asian"]] :has_more_values false}
                     (chain-filter-test/take-n-values 4 (mt/user-http-request :rasta :get 200 url)))))))))
    (let [url (chain-filter-values-url dashboard (:category-name param-keys) (:price param-keys) 4)]
      (testing (str "\nGET /api/" url "\n")
        (testing "\nShow me names of categories that have expensive venues (price = 4), while I lack permissions."
          (mt/with-dynamic-fn-redefs [chain-filter/use-cached-field-values? (constantly false)]
            (binding [qp.perms/*card-id* nil]
              (is (= {:values [["Japanese"] ["Steakhouse"]], :has_more_values false}
                     (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))))))))

(deftest dashboard-chain-filter-test
  (testing "GET /api/dashboard/:id/params/:param-key/values"
    (mt/with-full-data-perms-for-all-users!
      (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
        ;; make sure we have a clean start
        (field-values/delete-field-values! (field-values/ids-of-fields [(mt/id :categories :name)]))
        (testing "Show me names of categories"
          (is (= {:values          [["African"] ["American"] ["Artisan"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 (chain-filter-values-url
                                                                                           (:id dashboard)
                                                                                           (:category-name param-keys)))))))
        (mt/let-url [url (chain-filter-values-url dashboard (:category-name param-keys) (:price param-keys) 4)]
          (testing "\nShow me names of categories that have expensive venues (price = 4)"
            (is (= {:values          [["Japanese"] ["Steakhouse"]]
                    :has_more_values false}
                   (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))
        ;; this is the format the frontend passes multiple values in (pass the parameter multiple times), and our
        ;; middleware does the right thing and converts the values to a vector
        (mt/let-url [url (chain-filter-values-url dashboard (:category-name param-keys))]
          (testing "\nmultiple values"
            (testing "Show me names of categories that have (somewhat) expensive venues (price = 3 *or* 4)"
              (is (= {:values          [["American"] ["Asian"] ["BBQ"]]
                      :has_more_values false}
                     (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url
                                                                              (keyword (:price param-keys)) 3
                                                                              (keyword (:price param-keys)) 4))))))))
      (testing "Should require perms for the Dashboard"
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection collection]
            (with-chain-filter-fixtures [{:keys [dashboard param-keys]} {:collection_id (:id collection)}]
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :get 403 (chain-filter-values-url
                                                            (:id dashboard)
                                                            (:category-name param-keys)))))))))
      (testing "Should work if Dashboard has multiple mappings for a single param"
        (with-chain-filter-fixtures [{:keys [dashboard card dashcard param-keys]}]
          (mt/with-temp [:model/Card          card-2 (dissoc card :id :entity_id)
                         :model/DashboardCard _dashcard-2 (-> dashcard
                                                              (dissoc :id :card_id :entity_id)
                                                              (assoc  :card_id (:id card-2)))]
            (is (= {:values          [["African"] ["American"] ["Artisan"]]
                    :has_more_values false}
                   (->> (chain-filter-values-url (:id dashboard) (:category-name param-keys))
                        (mt/user-http-request :rasta :get 200)
                        (chain-filter-test/take-n-values 3)))))))
      (testing "should check perms for the Fields in question"
        (mt/with-temp-copy-of-db
          (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
            (mt/with-no-data-perms-for-all-users!
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :query-builder)
              ;; HACK: we currently 403 on chain-filter calls that require running a MBQL
              ;; but 200 on calls that we could just use the cache.
              ;; It's not ideal and we definitely need to have a consistent behavior
              (mt/with-dynamic-fn-redefs [chain-filter/use-cached-field-values? (fn [_] false)]
                (is (= {:values          [["African"] ["American"] ["Artisan"]]
                        :has_more_values false}
                       (->> (chain-filter-values-url (:id dashboard) (:category-name param-keys))
                            (mt/user-http-request :rasta :get 200)
                            (chain-filter-test/take-n-values 3)))))))))
      (testing "missing data perms should not affect perms for the Fields in question when users have collection access"
        (mt/with-temp-copy-of-db
          (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
            (mt/with-no-data-perms-for-all-users!
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :no)
              (is (= {:values          [["African"] ["American"] ["Artisan"]]
                      :has_more_values false}
                     (->> (chain-filter-values-url (:id dashboard) (:category-name param-keys))
                          (mt/user-http-request :rasta :get 200)
                          (chain-filter-test/take-n-values 3)))))))))))

(deftest chain-filter-can-fetch-remapped-values-from-model
  (testing "Remapping works with aggregated queries on models #53059"
    (mt/with-temp
      [:model/Card {saved-query-id :id} {:database_id   (mt/id)
                                         :table_id      (mt/id :orders)
                                         :dataset_query (mt/mbql-query orders)}
       :model/Card {card-id :id}        {:database_id   (mt/id)
                                         :dataset_query {:database (mt/id)
                                                         :type     :query
                                                         :query    {:source-table (str "card__" saved-query-id)
                                                                    :aggregation  [[:count]]}}}
       :model/Dashboard {dash-id :id}   {:parameters    [{:id   "__ID__"
                                                          :name "ID"
                                                          :type "id"
                                                          :slug "id"}]}
       :model/DashboardCard _           {:card_id            card-id
                                         :dashboard_id       dash-id
                                         :parameter_mappings [{:parameter_id "__ID__"
                                                               :card_id      card-id
                                                               :target       [:dimension
                                                                              [:field
                                                                               "PRODUCT_ID"
                                                                               {:base-type :type/Integer}]]}]}]
      (mt/with-column-remappings [orders.product_id products.title]
        (is (=? {:values         [[(mt/malli=? pos-int?) "Aerodynamic Bronze Hat"]
                                  [(mt/malli=? pos-int?) "Aerodynamic Concrete Bench"]
                                  [(mt/malli=? pos-int?) "Aerodynamic Concrete Lamp"]]
                 :has_more_values false}
                (chain-filter-test/take-n-values
                 3
                 (mt/user-http-request :rasta :get 200 (chain-filter-values-url dash-id "__ID__")))))))))

(deftest chain-filter-result-can-have-mixed-of-remapped-and-non-remapped-values-test
  (testing (str "getting values of a parameter that maps to 2 id fields: "
                "one with remapped values, one with raw id shouldn't fail #44231")
    (mt/with-temp
      [:model/Card {orders-card-id :id}   {:database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (mt/mbql-query orders)}
       :model/Card {products-card-id :id} {:database_id   (mt/id)
                                           :table_id      (mt/id :products)
                                           :dataset_query (mt/mbql-query products)}
       :model/Dashboard {dash-id :id}     {:parameters    [{:id   "__ID__"
                                                            :name "ID"
                                                            :type "id"
                                                            :slug "id"}]}
       :model/DashboardCard _             {:card_id            orders-card-id
                                           :dashboard_id       dash-id
                                           :parameter_mappings [{:parameter_id "__ID__"
                                                                 :card_id      orders-card-id
                                                                 :target       [:dimension (mt/$ids orders $product_id)]}]}
       :model/DashboardCard _             {:card_id            products-card-id
                                           :dashboard_id       dash-id
                                           :parameter_mappings [{:parameter_id "__ID__"
                                                                 :card_id      products-card-id
                                                                 :target       [:dimension (mt/$ids products $id)]}]}]
      (mt/with-column-remappings [products.id products.title]
        (is (=? {:values         [[(mt/malli=? pos-int?) "Aerodynamic Bronze Hat"]
                                  [(mt/malli=? pos-int?) "Aerodynamic Concrete Bench"]
                                  [(mt/malli=? pos-int?) "Aerodynamic Concrete Lamp"]]
                 :has_more_values false}
                (chain-filter-test/take-n-values
                 3
                 (mt/user-http-request :rasta :get 200 (chain-filter-values-url dash-id "__ID__")))))))))

(deftest can-filter-on-series-params
  (let [mp (mt/metadata-provider)]
    (mt/with-temp
      [:model/Card          _ (merge (mt/card-with-source-metadata-for-query (mt/mbql-query categories {:limit 5}))
                                     {:database_id (mt/id)
                                      :table_id    (mt/id :categories)})
       :model/Dashboard     dashboard {:parameters [{:name "Category"
                                                     :slug "category"
                                                     :id   "_CATEGORY_"
                                                     :type "category"}]}
       :model/Card          card {:database_id   (mt/id)
                                  :table_id      (mt/id :venues)
                                  :dataset_query (mt/mbql-query venues)}
       :model/Card          model {:database_id   (mt/id)
                                   :table_id      (mt/id :products)
                                   :dataset_query (mt/mbql-query products)}
       :model/Card          card2 {:database_id   (mt/id)
                                   :table_id      (mt/id :venues)
                                   :dataset_query (lib/query mp (lib.metadata/card mp (:id model)))}
       :model/DashboardCard dashcard {:card_id            (:id card)
                                      :dashboard_id       (:id dashboard)
                                      :parameter_mappings [{:parameter_id "_CATEGORY_"
                                                            :card_id      (:id card2)
                                                            :target       [:dimension [:field "CATEGORY" {:base-type :type/Text}] {:stage-number 0}]}]}
       :model/DashboardCardSeries _ {:card_id (:id card2)
                                     :dashboardcard_id (:id dashcard)
                                     :position 0}]
      ;; make sure we have a clean start
      (field-values/delete-field-values! (field-values/ids-of-fields [(mt/id :categories :name)]))
      (testing "Can get field values for parameters tied to series #58328"
        (is (= {:values          [["Doohickey"] ["Gadget"] ["Gizmo"]]
                :has_more_values false}
               (->> (chain-filter-values-url
                     (:id dashboard)
                     "_CATEGORY_")
                    (mt/user-http-request :rasta :get 200)
                    (chain-filter-test/take-n-values 3))))))))

(deftest block-data-should-not-expose-field-values
  (testing "block data perms should not allow access to field values (private#196)"
    (when config/ee-available?
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-temp-copy-of-db
          (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
            (mt/with-no-data-perms-for-all-users!
              (is (= "You don't have permissions to do that."
                     (->> (chain-filter-values-url (:id dashboard) (:category-name param-keys))
                          (mt/user-http-request :rasta :get 403))))
              (testing "search"
                (is (= "You don't have permissions to do that."
                       (->> (chain-filter-search-url (:id dashboard) (:category-name param-keys) "BBQ")
                            (mt/user-http-request :rasta :get 403))))))))))))

(deftest dashboard-with-static-list-parameters-test
  (testing "A dashboard that has parameters that has static values"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (testing "we could get the values"
        (is (= {:has_more_values false
                :values          [["African"] ["American"] ["Asian"]]}
               (mt/user-http-request :rasta :get 200
                                     (chain-filter-values-url (:id dashboard) (:static-category param-keys)))))
        (is (= {:has_more_values false
                :values          [["African" "Af"] ["American" "Am"] ["Asian" "As"]]}
               (mt/user-http-request :rasta :get 200
                                     (chain-filter-values-url (:id dashboard) (:static-category-label param-keys))))))
      (testing "we could search the values"
        (is (= {:has_more_values false
                :values          [["African"]]}
               (mt/user-http-request :rasta :get 200
                                     (chain-filter-search-url (:id dashboard) (:static-category param-keys) "af"))))
        (is (= {:has_more_values false
                :values          [["African" "Af"]]}
               (mt/user-http-request :rasta :get 200
                                     (chain-filter-search-url (:id dashboard) (:static-category-label param-keys) "f")))))
      (testing "we could edit the values list"
        (let [dashboard (mt/user-http-request :rasta :put 200 (str "dashboard/" (:id dashboard))
                                              {:parameters [{:name                 "Static Category"
                                                             :slug                 "static_category"
                                                             :id                   "_STATIC_CATEGORY_"
                                                             :type                 "category"
                                                             :values_query_type    "search"
                                                             :values_source_type   "static-list"
                                                             :values_source_config {"values" ["BBQ" "Bakery" "Bar"]}}]})]
          (is (= [{:name                 "Static Category"
                   :slug                 "static_category"
                   :id                   "_STATIC_CATEGORY_"
                   :type                 "category"
                   :values_query_type    "search"
                   :values_source_type   "static-list"
                   :values_source_config {:values ["BBQ" "Bakery" "Bar"]}}]
                 (:parameters dashboard))))))))

(deftest ^:parallel dashboard-with-static-list-parameters-test-2
  (testing "A dashboard that has parameters that has static values"
    (testing "`values_source_config` must be a map and `values_source_type` must be `card` or `static-list` must be a string"
      (is (= {:values_source_type "nullable enum of :static-list, :card"}
             (get-in (mt/user-http-request :rasta :post 400 "dashboard"
                                           {:name       "a dashboard"
                                            :parameters [{:id                   "_value_"
                                                          :name                 "value"
                                                          :type                 "category"
                                                          :values_source_type   "random-type"
                                                          :values_source_config {"values" [1 2 3]}}]})
                     [:errors :parameters]))))))

(deftest ^:parallel dashboard-with-static-list-parameters-test-2b
  (testing "A dashboard that has parameters that has static values"
    (testing "`values_source_config` must be a map and `values_source_type` must be `card` or `static-list` must be a string"
      ;; actually, this works now because normalization will remove `values_source_config` when it's not a map.
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (is (=? {:parameters [{:values_source_config nil}]}
                (mt/user-http-request :rasta :post 200 "dashboard"
                                      {:name       "a dashboard"
                                       :parameters [{:id                   "_value_"
                                                     :name                 "value"
                                                     :type                 "category"
                                                     :values_source_type   "static-list"
                                                     :values_source_config []}]})))))))

(deftest native-query-get-params-test
  (testing "GET /api/dashboard/:id/params/:param-key/values works for native queries"
    (mt/dataset test-data
      ;; Note that we can directly query the values for the model, but this is
      ;; nonsensical from a dashboard standpoint as the returned values aren't
      ;; usable for filtering...
      (mt/with-temp [:model/Card {model-id :id :as native-card} {:database_id   (mt/id)
                                                                 :name          "Native Query"
                                                                 :dataset_query (mt/native-query
                                                                                 {:query "SELECT category FROM products LIMIT 10;"})
                                                                 :type          :model}]
        (let [metadata (-> (:dataset_query native-card)
                           qp/process-query :data :results_metadata :columns)]
          (is (seq metadata) "Did not get metadata")
          (t2/update! :model/Card {:id model-id}
                      {:result_metadata (assoc-in metadata [0 :id]
                                                  (mt/id :products :category))}))
        ;; ...so instead we create a question on top of this model (note that
        ;; metadata must be present on the model) and use the question on the
        ;; dashboard.
        (mt/with-temp [:model/Card {question-id :id} {:database_id   (mt/id)
                                                      :name          "card on native query"
                                                      :dataset_query {:type     :query
                                                                      :database (mt/id)
                                                                      :query    {:source-table (str "card__" model-id)}}
                                                      :type          :model}
                       :model/Dashboard dashboard {:name       "Dashboard"
                                                   :parameters [{:name      "Native Dropdown"
                                                                 :slug      "native_dropdown"
                                                                 :id        "_NATIVE_CATEGORY_NAME_"
                                                                 :type      :string/=
                                                                 :sectionId "string"}]}
                       :model/DashboardCard _dashcard {:parameter_mappings
                                                       [{:parameter_id "_NATIVE_CATEGORY_NAME_"
                                                         :card_id      question-id
                                                         :target       [:dimension
                                                                        [:field "CATEGORY" {:base-type :type/Text}]]}]
                                                       :card_id      question-id
                                                       :dashboard_id (:id dashboard)}]
          (let [url (format "dashboard/%d/params/%s/values" (u/the-id dashboard) "_NATIVE_CATEGORY_NAME_")]
            (is (=? {:values          [["Doohickey"]
                                       ["Gadget"]
                                       ["Gizmo"]
                                       ["Widget"]]
                     :has_more_values false}
                    (mt/user-http-request :rasta :get 200 url)))))))))

(deftest chain-filter-search-test
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (let [url (chain-filter-search-url dashboard (:category-name param-keys) "bar")]
        (testing (str "\n" url)
          (testing "\nShow me names of categories that include 'bar' (case-insensitive)"
            (is (= {:values          [["Bar"] ["Gay Bar"] ["Juice Bar"]]
                    :has_more_values false}
                   (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))))
      (mt/let-url [url (chain-filter-search-url dashboard (:category-name param-keys) "house" (:price param-keys) 4)]
        (testing "\nShow me names of categories that include 'house' that have expensive venues (price = 4)"
          (is (= {:values          [["Steakhouse"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))
      (testing "Should require a non-empty query"
        (doseq [query ["   " "\n"]]
          (mt/let-url [url (chain-filter-search-url dashboard (:category-name param-keys) query)]
            (is (=? {:errors {:query "value must be a non-blank string."}}
                    (mt/user-http-request :rasta :get 400 url)))))
        (doseq [query [nil ""]]
          (mt/let-url [url (chain-filter-search-url dashboard (:category-name param-keys) query)]
            (is (= "API endpoint does not exist."
                   (mt/user-http-request :rasta :get 404 url)))))))))

(deftest chain-filter-search-test-2
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
    (testing "Should require perms for the Dashboard"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection collection]
          (with-chain-filter-fixtures [{:keys [dashboard param-keys]} {:collection_id (:id collection)}]
            (let [url (chain-filter-search-url dashboard (:category-name param-keys) "s")]
              (testing (str "\n" url)
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :get 403 url)))))))))))

(deftest chain-filter-not-found-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id}]
    (testing "GET /api/dashboard/:id/params/:param-key/values returns 400 if param not found"
      (mt/user-http-request :rasta :get 400 (format "dashboard/%d/params/non-existing-param/values" dashboard-id)))
    (testing "GET /api/dashboard/:id/params/:param-key/search/:query returns 400 if param not found"
      (mt/user-http-request :rasta :get 400 (format "dashboard/%d/params/non-existing-param/search/bar" dashboard-id)))))

(deftest chain-filter-invalid-parameters-test
  (testing "GET /api/dashboard/:id/params/:param-key/values"
    (testing "If some Dashboard parameters do not have valid Field IDs, we should ignore them"
      (with-chain-filter-fixtures [{:keys [dashcard card dashboard]}]
        (t2/update! :model/DashboardCard :id (:id dashcard)
                    {:parameter_mappings [{:parameter_id "_CATEGORY_NAME_"
                                           :card_id      (:id card)
                                           :target       [:dimension (mt/$ids venues $category_id->categories.name)]}
                                          {:parameter_id "_PRICE_"
                                           :card_id      (:id card)
                                           :target       [:dimension [:template-tag "WOW"]]}]})
        (testing "Since the _PRICE_ param is not mapped to a valid Field, it should get ignored"
          (mt/let-url [url (chain-filter-values-url dashboard "_CATEGORY_NAME_" "_PRICE_" 4)]
            (is (= {:values          [["African"] ["American"] ["Artisan"]]
                    :has_more_values false}
                   (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))))))

(deftest chain-filter-human-readable-values-remapping-test
  (testing "Chain filtering for Fields that have Human-Readable values\n"
    (chain-filter-test/with-human-readable-values-remapping!
      (with-chain-filter-fixtures [{:keys [dashboard]}]
        (testing "GET /api/dashboard/:id/params/:param-key/values"
          (mt/let-url [url (chain-filter-values-url dashboard "_CATEGORY_ID_" "_PRICE_" 4)]
            (is (= {:values          [[40 "Japanese"]
                                      [67 "Steakhouse"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url)))))
        (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
          (mt/let-url [url (chain-filter-search-url dashboard "_CATEGORY_ID_" "house" "_PRICE_" 4)]
            (is (= {:values          [[67 "Steakhouse"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url)))))))))

(deftest chain-filter-field-to-field-remapping-test
  (testing "Chain filtering for Fields that have a Field -> Field remapping\n"
    (with-chain-filter-fixtures [{:keys [dashboard]}]
      (testing "GET /api/dashboard/:id/params/:param-key/values"
        (mt/let-url [url (chain-filter-values-url dashboard "_ID_")]
          (is (= {:values          [[29 "20th Century Cafe"]
                                    [8 "25°"]
                                    [93 "33 Taps"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))
        (mt/let-url [url (chain-filter-values-url dashboard "_ID_" "_PRICE_" 4)]
          (is (= {:values          [[55 "Dal Rae Restaurant"]
                                    [61 "Lawry's The Prime Rib"]
                                    [16 "Pacific Dining Car - Santa Monica"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))
      (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
        (mt/let-url [url (chain-filter-search-url dashboard "_ID_" "fish")]
          (is (= {:values          [[90 "Señor Fish"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))
        (mt/let-url [url (chain-filter-search-url dashboard "_ID_" "sushi" "_PRICE_" 4)]
          (is (= {:values          [[77 "Sushi Nakazawa"]
                                    [79 "Sushi Yasuda"]
                                    [81 "Tanoshi Sushi & Sake Bar"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))))))

(deftest chain-filter-fk-field-to-field-remapping-test
  (testing "Chain filtering for Fields that have a FK Field -> Field remapping\n"
    (chain-filter-test/with-fk-field-to-field-remapping!
      (with-chain-filter-fixtures [{:keys [dashboard]}]
        (testing "GET /api/dashboard/:id/params/:param-key/values"
          (mt/let-url [url (chain-filter-values-url dashboard "_CATEGORY_ID_" "_PRICE_" 4)]
            (is (= {:values          [[40 "Japanese"]
                                      [67 "Steakhouse"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url)))))
        (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
          (mt/let-url [url (chain-filter-search-url dashboard "_CATEGORY_ID_" "house" "_PRICE_" 4)]
            (is (= {:values          [[67 "Steakhouse"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url)))))))))

(deftest ^:parallel chain-filter-multiple-test
  (testing "Chain filtering works when a few filters are specified"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (testing "GET /api/dashboard/:id/params/:param-key/values"
        (mt/let-url [url (chain-filter-values-url dashboard (:category-name param-keys)
                                                  (:not-category-name param-keys) "American")]
          (is (= {:values          [["African"] ["Artisan"] ["Asian"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))))))

(deftest ^:parallel chain-filter-multiple-test-2
  (testing "Chain filtering works when a few filters are specified"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (testing "GET /api/dashboard/:id/params/:param-key/values"
        (mt/let-url [url (chain-filter-values-url dashboard (:category-name param-keys)
                                                  (:category-contains param-keys) "m")]
          (is (= {:values          [["American"] ["Comedy Club"] ["Dim Sum"]]
                  :has_more_values false}
                 (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))))))

(deftest ^:parallel chain-filter-multiple-test-3
  (testing "Chain filtering works when a few filters are specified"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (testing "GET /api/dashboard/:id/params/:param-key/values"
        (testing "contains is case insensitive"
          (mt/let-url [url (chain-filter-values-url dashboard (:category-name param-keys)
                                                    (:not-category-name param-keys) "American"
                                                    (:category-contains param-keys) "am")]
            (is (= {:values          [["Latin American"] ["Ramen"]]
                    :has_more_values false}
                   (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))))))

(deftest chain-filter-template-tags
  (testing "Chain filtering works for a native query with template tags"
    (with-chain-filter-fixtures [{:keys [dashboard]}]
      (mt/let-url [url (chain-filter-values-url dashboard "_name_")]
        (is (= {:values          [["African"] ["American"] ["Artisan"]]
                :has_more_values false}
               (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))
      (mt/let-url [url (chain-filter-values-url dashboard "_name_" "_notname_" "American")]
        (is (= {:values          [["African"] ["Artisan"] ["Asian"]]
                :has_more_values false}
               (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url)))))
      (mt/let-url [url (chain-filter-values-url dashboard "_name_" "_contains_" "am")]
        (is (= {:values          [["American"] ["Latin American"] ["Ramen"]]
                :has_more_values false}
               (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))))

(deftest chain-filter-should-use-cached-field-values-test
  (testing "Chain filter endpoints should use cached FieldValues if applicable (#13832)"
    ;; ignore the cache entries added by #23699
    ;; Request the complete FieldValues instead of relying on another test to create it. The row is lazy, and
    ;; creating it within `with-temp` rolls it back afterward.
    (mt/with-temp-vals-in-db :model/FieldValues (field-values/get-or-create-full-field-values!
                                                 (t2/select-one :model/Field :id (mt/id :categories :name)))
                             {:values ["Good" "Bad"]}
      (with-chain-filter-fixtures [{:keys [dashboard]}]
        (testing "GET /api/dashboard/:id/params/:param-key/values"
          (mt/let-url [url (chain-filter-values-url dashboard "_CATEGORY_NAME_")]
            (is (= {:values          [["Bad"] ["Good"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url))))
          (testing "Shouldn't use cached FieldValues if the request has any additional constraints"
            (mt/let-url [url (chain-filter-values-url dashboard "_CATEGORY_NAME_" "_PRICE_" 4)]
              (is (= {:values          [["Japanese"] ["Steakhouse"]]
                      :has_more_values false}
                     (mt/user-http-request :rasta :get 200 url))))))
        (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
          (mt/let-url [url (chain-filter-search-url dashboard "_CATEGORY_NAME_" "ood")]
            (is (= {:values          [["Good"]]
                    :has_more_values false}
                   (mt/user-http-request :rasta :get 200 url)))))))))

;; See the commented-out test below which calls this helper, and the TODO on why it's disabled.
#_(defn- card-fields-from-table-metadata
    [card-id]
    (:fields (mt/user-http-request :rasta :get 200 (format "/table/card__%d/query_metadata" card-id))))

(deftest parameter-values-from-card-test
  (testing "getting values"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (testing "It uses the results of the card's query execution"
        (mt/let-url [url (chain-filter-values-url dashboard (:card param-keys))]
          (is (= {:values          [["African"] ["American"] ["Artisan"] ["Asian"] ["BBQ"]]
                  :has_more_values false}
                 (mt/user-http-request :rasta :get 200 url)))))
      (testing "it only returns search matches"
        (mt/let-url [url (chain-filter-search-url dashboard (:card param-keys) "afr")]
          (is (= {:values          [["African"]]
                  :has_more_values false}
                 (mt/user-http-request :rasta :get 200 url))))))))

(deftest parameter-values-from-card-test-2
  (testing "fallback to chain-filter"
    (let [mock-chain-filter-result {:has_more_values true
                                    :values [["chain-filter"]]}]
      (mt/with-dynamic-fn-redefs [parameters.dashboard/chain-filter (constantly mock-chain-filter-result)]
        (testing "if value-field not found in source card"
          (mt/with-temp [:model/Card       {card-id :id} {}
                         :model/Dashboard  dashboard     {:parameters    [{:id                   "abc"
                                                                           :type                 "category"
                                                                           :name                 "CATEGORY"
                                                                           :values_source_type   "card"
                                                                           :values_source_config {:card_id     card-id
                                                                                                  :value_field (mt/$ids $venues.name)}}]}]
            (mt/let-url [url (chain-filter-values-url dashboard "abc")]
              (is (= mock-chain-filter-result (mt/user-http-request :rasta :get 200 url))))))
        (testing "if card is archived"
          (mt/with-temp [:model/Card       {card-id :id} {:archived true}
                         :model/Dashboard  dashboard     {:parameters    [{:id                   "abc"
                                                                           :type                 "category"
                                                                           :name                 "CATEGORY"
                                                                           :values_source_type   "card"
                                                                           :values_source_config {:card_id     card-id
                                                                                                  :value_field (mt/$ids $venues.name)}}]}]
            (mt/let-url [url (chain-filter-values-url dashboard "abc")]
              (is (= mock-chain-filter-result (mt/user-http-request :rasta :get 200 url))))))))))

(deftest parameter-values-from-card-test-3
  (testing "users must have permissions to read the collection that source card is in"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp
        [:model/Collection coll1 {:name "Source card collection"}
         :model/Card       {source-card-id :id} {:collection_id (:id coll1)
                                                 :database_id   (mt/id)
                                                 :table_id      (mt/id :venues)
                                                 :dataset_query (mt/mbql-query venues {:limit 5})}
         :model/Collection coll2 {:name "Dashboard collections"}
         :model/Dashboard  {dashboard-id :id} {:collection_id (:id coll2)
                                               :parameters    [{:id                   "abc"
                                                                :type                 "category"
                                                                :name                 "CATEGORY"
                                                                :values_source_type   "card"
                                                                :values_source_config {:card_id     source-card-id
                                                                                       :value_field (mt/$ids $venues.name)}}]}]
        (testing "Fail because user doesn't have read permissions to coll1"
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (chain-filter-values-url dashboard-id "abc"))))
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (chain-filter-search-url dashboard-id "abc" "red")))))
        ;; grant permission to read the collection contains the card
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll2)
        (testing "having read permissions to the card collection is not enough"
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (chain-filter-values-url dashboard-id "abc"))))
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :get 403 (chain-filter-search-url dashboard-id "abc" "red")))))
        ;; grant permission to read the collection contains the source card
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll1)
        (testing "success if has read permission to the source card's collection"
          (is (some? (mt/user-http-request :rasta :get 200 (chain-filter-values-url dashboard-id "abc"))))
          (is (some? (mt/user-http-request :rasta :get 200 (chain-filter-search-url dashboard-id "abc" "red")))))))))

(deftest parameter-values-from-card-nested-source-card-test
  (testing "users must have permissions to read every card the source card's query nests, not just the source card (SEC-1158)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp
        [:model/Collection private-coll {:name "Private nested card collection"}
         :model/Card       {nested-card-id :id} {:collection_id (:id private-coll)
                                                 :database_id   (mt/id)
                                                 :table_id      (mt/id :venues)
                                                 :dataset_query (mt/mbql-query venues {:limit 5})}
         :model/Collection wrapper-coll {:name "Readable wrapper card collection"}
         :model/Card       {wrapper-card-id :id} {:collection_id (:id wrapper-coll)
                                                  :database_id   (mt/id)
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (str "card__" nested-card-id)}}}
         :model/Collection dash-coll {:name "Dashboard collection"}
         :model/Dashboard  {dashboard-id :id} {:collection_id (:id dash-coll)
                                               :parameters    [{:id                   "abc"
                                                                :type                 "category"
                                                                :name                 "CATEGORY"
                                                                :values_source_type   "card"
                                                                :values_source_config {:card_id     wrapper-card-id
                                                                                       :value_field (mt/$ids $venues.name)}}]}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) dash-coll)
        (perms/grant-collection-read-permissions! (perms-group/all-users) wrapper-coll)
        (testing "read permission on the wrapper card is not enough when its query nests a card the user cannot read"
          (is (= (format "You do not have permissions to view Card %d." nested-card-id)
                 (mt/user-http-request :rasta :get 403 (chain-filter-values-url dashboard-id "abc"))))
          (is (= (format "You do not have permissions to view Card %d." nested-card-id)
                 (mt/user-http-request :rasta :get 403 (chain-filter-search-url dashboard-id "abc" "red")))))
        ;; grant permission to read the collection containing the nested card
        (perms/grant-collection-read-permissions! (perms-group/all-users) private-coll)
        (testing "success once the user can read the nested card too"
          (is (=? {:values seq}
                  (mt/user-http-request :rasta :get 200 (chain-filter-values-url dashboard-id "abc"))))
          (is (=? {:values seq}
                  (mt/user-http-request :rasta :get 200 (chain-filter-search-url dashboard-id "abc" "red")))))))))

(deftest parameter-values-from-card-test-4
  ;; TODO: Re-enable this test, or delete it. Now that mapping dashboard filters to fields on cards is powered by Lib,
  ;; the FE does not use the /api/table/:card__id/query_metadata API call to determine the fields which can be filtered
  ;; on a saved question. It uses `Lib.filterableColumns` instead, which given a saved question with aggregations in the
  ;; last stage will return the pre-aggregation columns on that last stage. That allows linking the dashboard filter not
  ;; to the aggregations and breakouts, but to the pre-aggregation columns which feed into the aggregations.
  ;; This is typically what's wanted for filtering an aggregated query in a dashboard: filtering SUM(subtotal) to a
  ;; time range, product category, etc.
  ;; This test should either (1) be rehabilitated to use Lib to get the set of columns for filtering a dashcard (like
  ;; the FE); or (2) just be dropped if it's not providing value.
  #_(testing "field selection should compatible with field-id from /api/table/:card__id/query_metadata"
      ;; FE use the id returned by /api/table/:card__id/query_metadata
      ;; for the `values_source_config.value_field`, so we need to test to make sure
      ;; the id is a valid field that we could use to retrieve values.
      (mt/with-temp
        ;; card with agggregation and binning columns
        [Card {mbql-card-id :id} (merge (mt/card-with-source-metadata-for-query
                                         (mt/mbql-query venues
                                           {:limit 5
                                            :aggregation [:count]
                                            :breakout [[:field %latitude {:binning {:strategy :num-bins :num-bins 10}}]]}))
                                        {:name        "MBQL question"
                                         :database_id (mt/id)
                                         :table_id    (mt/id :venues)})
         Card {native-card-id :id} (merge (mt/card-with-source-metadata-for-query
                                           (mt/native-query {:query "select name from venues;"}))
                                          {:name        "Native question"
                                           :database_id (mt/id)
                                           :table_id    (mt/id :venues)})]
        (let [mbql-card-fields   (card-fields-from-table-metadata mbql-card-id)
              native-card-fields (card-fields-from-table-metadata native-card-id)
              _ (prn "mbql-card-fields" mbql-card-fields)
              fields->parameter  (fn [fields card-id]
                                   (for [{:keys [id field_ref name]} fields]
                                     {:id                   (format "id_%s" name)
                                      :type                 "category"
                                      :name                 name
                                      :values_source_type   "card"
                                      :values_source_config {:card_id     card-id
                                                             :value_field (if (number? id)
                                                                            field_ref
                                                                            id)}}))
              parameters         (concat
                                  (fields->parameter mbql-card-fields mbql-card-id)
                                  (fields->parameter native-card-fields native-card-id))]
          (mt/with-temp [Dashboard {dash-id :id} {:parameters parameters}]
            (doseq [param parameters]
              (mt/let-url [url (chain-filter-values-url dash-id (:id param))]
                (is (some? (mt/user-http-request :rasta :get 200 url))))))))))

(deftest ^:parallel valid-filter-fields-test
  (testing "GET /api/dashboard/params/valid-filter-fields"
    (letfn [(result= [expected {:keys [filtered filtering]}]
              (testing "\nGET dashboard/params/valid-filter-fields"
                (is (= expected
                       (mt/user-http-request :rasta :get 200 "dashboard/params/valid-filter-fields"
                                             :filtered filtered :filtering filtering)))))]
      (mt/$ids
        (testing (format "\nvenues.price = %d categories.name = %d\n" %venues.price %categories.name)
          (result= {%venues.price [%categories.name]}
                   {:filtered [%venues.price], :filtering [%categories.name]})
          (testing "Multiple Field IDs for each param"
            (result= {%venues.price    (sort [%venues.price %categories.name])
                      %categories.name (sort [%venues.price %categories.name])}
                     {:filtered [%venues.price %categories.name], :filtering [%categories.name %venues.price]}))
          (testing "filtered-ids cannot be nil"
            (is (= {:errors {:filtered "vector of Valid Field ID"}
                    :specific-errors
                    {:filtered ["missing required key, received: nil"]}}
                   (mt/user-http-request :rasta :get 400 "dashboard/params/valid-filter-fields" :filtering [%categories.name])))))))))

(deftest valid-filter-fields-test-2
  (testing "GET /api/dashboard/params/valid-filter-fields"
    (testing "should check perms for the Fields in question"
      (mt/with-temp-copy-of-db
        (perms.test-util/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/$ids (mt/user-http-request :rasta :get 403 "dashboard/params/valid-filter-fields"
                                                :filtered [%venues.price] :filtering [%categories.name])))))))))

(deftest uuid-id-column-is-not-implicitly-remapped-test
  (mt/test-drivers
    (mt/normal-drivers-with-feature :native-parameters :uuid-type
                                    :test/uuids-in-create-table-statements
                                    :test/dynamic-dataset-loading)
    (testing "Values for uuid fields are searched using test pattern (#59020)"
      (mt/dataset
        uuid-dogs
        (mt/with-temp
          [:model/Card          card      {:dataset_query (let [mp (mt/metadata-provider)]
                                                            (lib/query mp (lib.metadata/table mp (mt/id :dogs))))}
           :model/Dashboard     dashboard {:parameters [{:name      "Text"
                                                         :slug      "text"
                                                         :id        "_text_"
                                                         :type      "string/="
                                                         :sectionId "string"
                                                         :default   ["Doohickey"]}]}
           :model/DashboardCard _dashcard {:parameter_mappings     [{:parameter_id "_text_"
                                                                     :card_id      (:id card)
                                                                     :target
                                                                     [:dimension [:field (mt/id :dogs :id) nil]]}]
                                           :card_id                (:id card)
                                           :visualization_settings {}
                                           :dashboard_id           (:id dashboard)}]
          (is (=? {:values [["27e164bc-54f8-47a0-a85a-9f0e90dd7667"]
                            ["3a0c0508-6b00-40ff-97f6-549666b2d16b"]]}
                  (mt/user-http-request :rasta :get 200 (format "/dashboard/%d/params/%s/search/%s"
                                                                (:id dashboard)
                                                                "_text_"
                                                                ;; a0 is part of first 2 rows of queried table
                                                                "a0")))))))))

(deftest field-filter-uuid-operator-dashboard-test
  (testing "Dashboard ID filter with operator parameter type on a UUID native field filter (#73758)"
    (mt/test-drivers (mt/normal-drivers-with-feature :native-parameters :uuid-type
                                                     :test/uuids-in-create-table-statements)
      (mt/dataset uuid-dogs
        (let [uuid-value "d6b02fa2-bf7b-4b32-80d5-060b649c9859"]
          (doseq [param-type ["string/=" "number/="]]
            (testing (str "param type " (pr-str param-type))
              (mt/with-temp
                [:model/Card {card-id :id}
                 {:dataset_query {:database (mt/id)
                                  :type     :native
                                  :native   (assoc (mt/count-with-field-filter-query
                                                    driver/*driver* :people :id uuid-value)
                                                   :template-tags
                                                   {"id" {:name         "id"
                                                          :display-name "id"
                                                          :type         :dimension
                                                          :widget-type  :id
                                                          :field-id     (mt/id :people :id)}})}}
                 :model/Dashboard {dashboard-id :id}
                 {:parameters [{:name "id" :slug "id" :id "_id_" :type param-type}]}
                 :model/DashboardCard {dashcard-id :id}
                 {:dashboard_id       dashboard-id
                  :card_id            card-id
                  :parameter_mappings [{:parameter_id "_id_"
                                        :card_id      card-id
                                        :target       [:dimension [:template-tag "id"]]}]}]
                ;; In production, malli checks are switched off (see metabase.util.malli.fn/instrument-ns?), and
                ;; this code path produces a non-final intermediate value that doesn't satisfy the legacy
                ;; ::mbql.s/Filter schema. We disable enforcement here to match production runtime.
                (mu/disable-enforcement
                  (is (=? {:row_count 1
                           :data      {:rows [[1]]}}
                          (mt/user-http-request :rasta :post 202
                                                (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                        dashboard-id dashcard-id card-id)
                                                {:parameters [{:id    "_id_"
                                                               :type  param-type
                                                               :target [:dimension [:template-tag "id"]]
                                                               :value [uuid-value]}]}))))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                             POST /api/dashboard/:dashboard-id/card/:card-id/query                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn dashboard-card-query-url
  "The URL for a request to execute a query for a Card on a Dashboard."
  [dashboard-id card-id dashcard-id]
  (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id))

(defn- dashboard-card-query-expected-results-schema [& {:keys [row-count], :or {row-count 100}}]
  [:map
   [:database_id [:= (mt/id)]]
   [:row_count   [:= row-count]]
   [:data        [:map
                  [:rows :any]]]])

(deftest dashboard-card-query-test
  (testing "POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query"
    (mt/with-temp-copy-of-db
      (with-chain-filter-fixtures [{{dashboard-id :id} :dashboard, {card-id :id} :card, {dashcard-id :id} :dashcard}]
        (letfn [(url [& {:keys [dashboard-id card-id]
                         :or   {dashboard-id dashboard-id
                                card-id      card-id}}]
                  (dashboard-card-query-url dashboard-id card-id dashcard-id))
                (dashboard-card-query-expected-results-schema [& {:keys [row-count], :or {row-count 100}}]
                  [:map
                   [:database_id [:= (mt/id)]]
                   [:row_count   [:= row-count]]
                   [:data        [:map
                                  [:rows :any]]]])]
          (testing "Should return Card results"
            (is (malli= (dashboard-card-query-expected-results-schema)
                        (mt/user-http-request :rasta :post 202 (url))))
            (testing "Should *not* require create query permissions"
              (mt/with-no-data-perms-for-all-users!
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
                (is (malli= (dashboard-card-query-expected-results-schema)
                            (mt/user-http-request :rasta :post 202 (url))))))
            (testing "Should return 403 if user does not have view-data permission (GHY-3228)"
              (mt/with-no-data-perms-for-all-users!
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :blocked)
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :post 403 (url))))))
            (testing "Should return 403 for blocked view-data even with invalid parameters (GHY-3228)"
              (mt/with-no-data-perms-for-all-users!
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :blocked)
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :post 403 (url)
                                             {:parameters [{:id    "FAKE_PARAM"
                                                            :value "fake"}]}))))))
          (testing "Validation"
            (testing "404s"
              (testing "Should return 404 if Dashboard doesn't exist"
                (is (= "Not found."
                       (mt/user-http-request :rasta :post 404 (url :dashboard-id Integer/MAX_VALUE)))))
              (testing "Should return 404 if Card doesn't exist"
                (is (= "Not found."
                       (mt/user-http-request :rasta :post 404 (url :card-id Integer/MAX_VALUE))))))
            (testing "perms"
              (mt/with-temp [:model/Collection {collection-id :id}]
                (perms/revoke-collection-permissions! (perms-group/all-users) collection-id)
                (testing "Should return error if current User doesn't have read perms for the Dashboard"
                  (mt/with-temp-vals-in-db :model/Dashboard dashboard-id {:collection_id collection-id}
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :post 403 (url))))))
                (testing "Should return error if current User doesn't have query perms for the Card"
                  (mt/with-temp-vals-in-db :model/Card card-id {:collection_id collection-id}
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :post 403 (url))))))))))))))

(deftest dashboard-card-query-metric-sourced-from-inaccessible-model-test
  (testing "POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query with a metric sourced from a model"
    (testing "is refused for a caller without collection access to the source model"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection    model-coll {}
                       :model/Collection    dash-coll  {}
                       :model/Card          model      {:type          :model
                                                        :collection_id (u/the-id model-coll)
                                                        :dataset_query (let [mp (mt/metadata-provider)]
                                                                         (lib/query mp (lib.metadata/table mp (mt/id :orders))))}
                       :model/Card          metric     {:type          :metric
                                                        :collection_id (u/the-id dash-coll)
                                                        :dataset_query (let [mp (mt/metadata-provider)]
                                                                         (-> (lib/query mp (lib.metadata/card mp (u/the-id model)))
                                                                             (lib/aggregate (lib/count))))}
                       :model/Dashboard     dashboard  {:collection_id (u/the-id dash-coll)}
                       :model/DashboardCard dashcard   {:dashboard_id (u/the-id dashboard)
                                                        :card_id      (u/the-id metric)}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) dash-coll)
          (is (re-find #"You do not have permissions to view Card"
                       (str (mt/user-http-request :rasta :post 403
                                                  (dashboard-card-query-url
                                                   (u/the-id dashboard) (u/the-id metric) (u/the-id dashcard)))))))))
    (testing "runs for a user without query-building data perms"
      (mt/with-temp [:model/Collection    coll      {}
                     :model/Card          model     {:type          :model
                                                     :collection_id (u/the-id coll)
                                                     :dataset_query (let [mp (mt/metadata-provider)]
                                                                      (lib/query mp (lib.metadata/table mp (mt/id :orders))))}
                     :model/Card          metric    {:type          :metric
                                                     :collection_id (u/the-id coll)
                                                     :dataset_query (let [mp (mt/metadata-provider)]
                                                                      (-> (lib/query mp (lib.metadata/card mp (u/the-id model)))
                                                                          (lib/aggregate (lib/count))))}
                     :model/Dashboard     dashboard {:collection_id (u/the-id coll)}
                     :model/DashboardCard dashcard  {:dashboard_id (u/the-id dashboard)
                                                     :card_id      (u/the-id metric)}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll)
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
          (is (= [[18760]]
                 (mt/rows (mt/user-http-request :rasta :post 202
                                                (dashboard-card-query-url
                                                 (u/the-id dashboard) (u/the-id metric) (u/the-id dashcard)))))))))))

;; see also [[metabase.query-processor.dashboard-test]]
(deftest dashboard-card-query-parameters-test
  (testing "POST /api/dashboard/:dashboard-id/card/:card-id/query"
    (with-chain-filter-fixtures [{{dashboard-id :id} :dashboard, {card-id :id} :card, {dashcard-id :id} :dashcard}]
      (let [url (dashboard-card-query-url dashboard-id card-id dashcard-id)]
        (testing "parameters"
          (testing "Should respect valid parameters"
            (is (malli= (dashboard-card-query-expected-results-schema :row-count 6)
                        (mt/user-http-request :rasta :post 202 url
                                              {:parameters [{:id    "_PRICE_"
                                                             :value 4}]})))
            (is (malli= (dashboard-card-query-expected-results-schema :row-count 100)
                        (mt/user-http-request :rasta :post 202 url
                                              {:parameters [{:id    "_PRICE_"
                                                             :value nil}]})))
            (testing "New parameter types"
              (testing :number/=
                (is (malli= (dashboard-card-query-expected-results-schema :row-count 94)
                            (mt/user-http-request :rasta :post 202 url
                                                  {:parameters [{:id    "_PRICE_"
                                                                 :type  :number/=
                                                                 :value [1 2 3]}]}))))))
          (testing "Should return error if parameter doesn't exist"
            (is (= "Dashboard does not have a parameter with ID \"_THIS_PARAMETER_DOES_NOT_EXIST_\"."
                   (mt/user-http-request :rasta :post 400 url
                                         {:parameters [{:id    "_THIS_PARAMETER_DOES_NOT_EXIST_"
                                                        :value 3}]}))))
          (testing "Should return sensible error message for invalid parameter input"
            (is (= {:errors {:parameters "nullable sequence of parameter must be a map with an :id key"},
                    :specific-errors {:parameters ["invalid type, received: {:_PRICE_ 3}"]}}
                   (mt/user-http-request :rasta :post 400 url
                                         {:parameters {"_PRICE_" 3}}))))
          (testing "Should ignore parameters that are valid for the Dashboard but not part of this Card (no mapping)"
            (testing "Sanity check"
              (is (malli= (dashboard-card-query-expected-results-schema :row-count 6)
                          (mt/user-http-request :rasta :post 202 url
                                                {:parameters [{:id    "_PRICE_"
                                                               :value 4}]}))))
            (mt/with-temp-vals-in-db :model/DashboardCard dashcard-id {:parameter_mappings []}
              (is (malli= (dashboard-card-query-expected-results-schema :row-count 100)
                          (mt/user-http-request :rasta :post 202 url
                                                {:parameters [{:id    "_PRICE_"
                                                               :value 4}]})))))
          ;; don't let people try to be sneaky and get around our validation by passing in a different `:target`
          (testing "Should ignore incorrect `:target` passed in to API endpoint"
            (is (malli= (dashboard-card-query-expected-results-schema :row-count 6)
                        (mt/user-http-request :rasta :post 202 url
                                              {:parameters [{:id     "_PRICE_"
                                                             :target [:dimension [:field (mt/id :venues :id) nil]]
                                                             :value  4}]})))))))))

;; see also [[metabase.query-processor.dashboard-test]]
(deftest dashboard-native-card-query-parameters-test
  (testing "POST /api/dashboard/:dashboard-id/card/:card-id/query"
    (mt/dataset test-data
      (let [query (mt/native-query {:query         "SELECT * FROM \"PRODUCTS\" WHERE {{cat}}"
                                    :template-tags {"cat" {:id           "__cat__"
                                                           :name         "cat"
                                                           :display-name "Cat"
                                                           :type         :dimension
                                                           :field-id     (mt/id :products :category)
                                                           :widget-type  :string/=
                                                           :default      ["Gizmo"]}}})]
        (mt/with-temp [:model/Card          {card-id :id} {:dataset_query query}
                       :model/Dashboard     {dashboard-id :id} {:parameters [{:name      "Text"
                                                                              :slug      "text"
                                                                              :id        "_text_"
                                                                              :type      "string/="
                                                                              :sectionId "string"
                                                                              :default   ["Doohickey"]}]}
                       :model/DashboardCard {dashcard-id :id} {:parameter_mappings     [{:parameter_id "_text_"
                                                                                         :card_id      card-id
                                                                                         :target       [:dimension [:template-tag "cat"]]}]
                                                               :card_id                card-id
                                                               :visualization_settings {}
                                                               :dashboard_id           dashboard-id}]
          (let [url (dashboard-card-query-url dashboard-id card-id dashcard-id)]
            (testing "Sanity check: we can apply a parameter to a native query"
              (is (malli= (dashboard-card-query-expected-results-schema :row-count 53)
                          (mt/user-http-request :rasta :post 202 url
                                                {:parameters [{:id    "_text_"
                                                               :value ["Gadget"]}]}))))
            (testing "if the parameter is specified with a nil value the default should not apply"
              (is (malli= (dashboard-card-query-expected-results-schema :row-count 200)
                          (mt/user-http-request :rasta :post 202 url
                                                {:parameters [{:id    "_text_"
                                                               :value nil}]}))))
            (testing "if the parameter isn't specified the default should apply"
              (is (malli= (dashboard-card-query-expected-results-schema :row-count 51)
                          (mt/user-http-request :rasta :post 202 url
                                                {:parameters []}))))))))))

(defn- parse-export-format-results [^bytes results export-format]
  (with-open [is (java.io.ByteArrayInputStream. results)]
    (streaming.test-util/parse-result export-format is)))

(deftest dashboard-card-query-export-format-test
  (testing "POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query/:export-format"
    (mt/test-helpers-set-global-values!
      (with-chain-filter-fixtures [{{dashboard-id :id} :dashboard, {card-id :id} :card, {dashcard-id :id} :dashcard}]
        (doseq [export-format [:csv :json :xlsx]
                body-type     [:json :form-encoded]]
          (testing (format "Export format = %s JSON body type = %s" export-format body-type)
            (let [url (format "%s/%s" (dashboard-card-query-url dashboard-id card-id dashcard-id) (name export-format))
                  params [{:id    "_PRICE_"
                           :value 4}]]
              (is (= (streaming.test-util/process-query-basic-streaming
                      export-format
                      (mt/mbql-query venues {:filter [:= $price 4]}))
                     (parse-export-format-results
                      (mt/user-real-request :rasta :post 200 url
                                            {:request-options {:as      :byte-array
                                                               :headers {"content-type" (case body-type
                                                                                          :json         "application/json"
                                                                                          :form-encoded "application/x-www-form-urlencoded")}}}
                                            {:format_rows true
                                             :parameters  (cond-> params
                                                            (= body-type :form-encoded) json/encode)})
                      export-format))))))))))

(defn- dashcard-pivot-query-endpoint [dashboard-id card-id dashcard-id]
  (format "dashboard/pivot/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id))

(deftest dashboard-card-query-pivot-test
  (testing "POST /api/dashboard/pivot/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query"
    (mt/test-drivers (api.pivots/applicable-drivers)
      (mt/dataset test-data
        (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                       :model/Card          {card-id :id} (api.pivots/pivot-card)
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id :card_id card-id}]
          (let [result (mt/user-http-request :rasta :post 202 (dashcard-pivot-query-endpoint dashboard-id card-id dashcard-id))
                rows   (mt/rows result)]
            (is (= 1144 (:row_count result)))
            (is (= "completed" (:status result)))
            (is (= 6 (count (get-in result [:data :cols]))))
            (is (= 1144 (count rows)))
            (is (= ["AK" "Affiliate" "Doohickey" 0 18 81] (first rows)))
            (is (= ["MS" "Organic" "Gizmo" 0 16 42] (nth rows 445)))
            (is (= [nil nil nil 7 18760 69540] (last rows)))))))))

(defn- has-valid-action-execution-error-message? [response]
  (string? (:message response)))

(deftest dashcard-archived-action-execution-test
  (testing "A dashcard can't run an archived action until an admin unarchives it"
    (mt/test-driver :h2
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id
                                                                  :action_id    action-id
                                                                  :card_id      model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (t2/update! :model/Action :id action-id {:archived true :archived_directly true})
              (is (= "Not found."
                     (mt/user-http-request :crowberto :post 404 execute-path {:parameters {"id" 1}})))
              (mt/user-http-request :crowberto :put 200 (str "action/" action-id) {:archived false})
              (is (partial= {:rows-affected 1}
                            (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1}}))))))))))

(deftest dashcard-query-action-execution-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{:keys [action-id model-id]} {}]
        (testing "Executing dashcard with action"
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                       dashboard-id
                                       dashcard-id)]
              (testing "Dashcard parameter"
                (is (partial= {:rows-affected 1}
                              (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"id" 1}})))
                (is (= [1 "Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Missing required parameter according to the template tag"
                (is (=? {:message #"Error executing Action: .* Error building query parameter map: Error determining value for parameter \"id\": You'll need to pick a value for 'ID' before this query can run."}
                        (mt/user-http-request :crowberto :post 500 execute-path
                                              {:parameters {"name" "Bird"}})))
                (is (= [1 "Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Extra target parameter"
                (is (partial= {:rows-affected 1}
                              (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"id" 1 "name" "Bird"}})))
                (is (= [1 "Bird Shop"]
                       (mt/first-row
                        (mt/run-mbql-query categories {:filter [:= $id 1]})))))
              (testing "Should affect 0 rows if id is out of range"
                (is (= {:rows-affected 0}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" Integer/MAX_VALUE}}))))
              (testing "Should 404 if bad dashcard-id"
                (is (= "Not found."
                       (mt/user-http-request :crowberto :post 404 (format "dashboard/%d/dashcard/%s/execute"
                                                                          dashboard-id
                                                                          Integer/MAX_VALUE)
                                             {}))))
              (testing "Missing parameter should fail gracefully"
                (is (has-valid-action-execution-error-message?
                     (mt/user-http-request :crowberto :post 500 execute-path
                                           {:parameters {}}))))
              (testing "Sending an invalid number should fail gracefully"
                (is (has-valid-action-execution-error-message?
                     (mt/user-http-request :crowberto :post 500 execute-path
                                           {:parameters {"id" "BAD"}}))))
              (testing "should send a snowplow event"
                (snowplow-test/with-fake-snowplow-collector
                  (mt/user-http-request :crowberto :post 200 execute-path
                                        {:parameters {"id" 1}})
                  (is (= {:data {"action_id" action-id
                                 "event"     "action_executed"
                                 "source"    "dashboard"
                                 "type"      "query"}
                          :user-id (str (mt/user->id :crowberto))}
                         (last (snowplow-test/pop-event-data-and-user-id!)))))))))))))

(deftest dashcard-implicit-action-execution-insert-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard insert"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/create"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  new-row (-> (mt/user-http-request :crowberto :post 200 execute-path
                                                    {:parameters {"name" "Birds"}})
                              :created-row
                              (update-keys (comp keyword u/lower-case-en name)))]
              (testing "Should be able to insert"
                (is (pos? (:id new-row)))
                (is (partial= {:name "Birds"}
                              new-row)))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1}}))))
              (testing "Missing other parameters should fail gracefully"
                (is (partial= "Implicit parameters must be provided."
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {}})))))))))))

(deftest dashcard-implicit-action-execution-update-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard update"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/update"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (testing "Should be able to update"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" 1 "name" "Birds"}}))))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1 "id" 1}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"name" "Birds"}}))))
              (testing "Missing other parameters should fail gracefully"
                (is (partial= "Implicit parameters must be provided."
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"id" 1}})))))))))))

(deftest dashcard-implicit-action-execution-delete-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Executing dashcard delete"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/delete"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
              (testing "Should be able to delete"
                (is (= {:rows-deleted 1}
                       (mt/user-http-request :crowberto :post 200 execute-path
                                             {:parameters {"id" 1}}))))
              (testing "Extra parameter should fail gracefully"
                (is (partial= {:message "No destination parameter found for #{\"extra\"}. Found: #{\"id\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"extra" 1 "id" 1}}))))
              (testing "Extra parameter should fail even if it's a model field"
                (is (partial= {:message "No destination parameter found for #{\"name\"}. Found: #{\"id\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {"id"   1
                                                                  "name" "Birds"}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request :crowberto :post 400 execute-path
                                                    {:parameters {}})))))))))))

(deftest dashcard-hidden-parameter-test
  (mt/with-actions-test-data-tables #{"users"}
    (mt/with-actions-enabled
      (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query users)}
                        {:keys [action-id model-id]} {:type                   :implicit
                                                      :visualization_settings {:fields {"name" {:id     "name"
                                                                                                :hidden true}}}}]
        (testing "Supplying a hidden parameter value should fail gracefully for POST /api/dashboard/:id/dashcard/:id/execute"
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id    action-id
                                                                 :card_id      model-id}]
            (is (partial= {:message "No destination parameter found for #{\"name\"}. Found: #{\"last_login\" \"id\"}"}
                          (mt/user-http-request :crowberto :post 400 (format "dashboard/%s/dashcard/%s/execute"
                                                                             dashboard-id
                                                                             dashcard-id)
                                                {:parameters {:name "Darth Vader"}})))))))))

(defn- custom-action-for-field [field-name]
  ;; It seems the :type of parameters or template-tag doesn't matter??
  ;; How to go from base-type (type/Integer) to param type (number)?
  {:type :query
   :parameters [{:id field-name :slug field-name :target ["variable" ["template-tag" field-name]] :type :text}]
   :dataset_query (mt/native-query
                   {:query (format "insert into types (%s) values ({{%s}})"
                                   (u/upper-case-en field-name)
                                   field-name)
                    :template-tags {field-name {:id field-name, :name field-name, :type :text, :display-name field-name}}})})

(deftest dashcard-action-execution-type-test
  (mt/test-drivers (disj (mt/normal-drivers-with-feature :actions) :mysql)
    (let [types [{:field-name "atext" :base-type :type/Text ::good "hello"}
                 {:field-name "aboolean" :base-type :type/Boolean ::good true ::bad "not boolean"}
                 {:field-name "ainteger" :base-type :type/Integer ::good 100}
                 {:field-name "afloat" :base-type :type/Float ::good 0.4}
                 ;; h2 and postgres handle this differently str vs #uuid, in and out
                 {:field-name "auuid" :base-type :type/UUID #_#_::good (random-uuid)}
                 ;; These comeback with timezone, date comes back with time
                 {:field-name "adate" :base-type :type/Date #_#_::good "2020-02-02"}
                 {:field-name "adatetime" :base-type :type/DateTime #_#_::good "2020-02-02 14:39:59"}
                 ;; Difference between h2 and postgres, in and out
                 {:field-name "adatetimetz" :base-type :type/DateTimeWithTZ #_#_::good "2020-02-02 14:39:59-0700" ::bad "not date"}]]
      (mt/with-temp-test-data
        [["types"
          (map #(dissoc % ::good ::bad) types)
          [["init"]]]]
        (mt/with-actions-enabled
          (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                            {:keys [action-id]} {:type :implicit :kind "row/create"}]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :action_id action-id
                                                                   :card_id card-id}]
              (testing "Good data"
                (doseq [{:keys [field-name] value ::good} (filter ::good types)]
                  (testing (str "Attempting to implicitly insert " field-name)
                    (mt/user-http-request :crowberto :post 200  (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                          {:parameters {field-name value}})
                    (let [{{:keys [rows cols]} :data} (qp/process-query
                                                       (assoc-in (mt/mbql-query types)
                                                                 [:query :order_by] [["asc", ["field", (mt/id :types :id) nil]]]))]
                      (is (partial= {field-name value}
                                    (zipmap (map (comp u/lower-case-en :name) cols)
                                            (last rows))))))
                  (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                                    {:keys [action-id]} (custom-action-for-field field-name)]
                    (mt/with-temp [:model/DashboardCard {custom-dashcard-id :id} {:dashboard_id dashboard-id
                                                                                  :action_id action-id
                                                                                  :card_id card-id}]
                      (testing (str "Attempting to custom insert " field-name)
                        (mt/user-http-request :crowberto :post 200
                                              (format "dashboard/%s/dashcard/%s/execute" dashboard-id custom-dashcard-id)
                                              {:parameters {field-name value}})
                        (let [{{:keys [rows cols]} :data} (qp/process-query
                                                           (assoc-in (mt/mbql-query types)
                                                                     [:query :order_by] [["asc", ["field", (mt/id :types :id) nil]]]))]
                          (is (partial= {field-name value}
                                        (zipmap (map (comp u/lower-case-en :name) cols)
                                                (last rows))))))))))
              (testing "Bad data"
                (doseq [{:keys [field-name] value ::bad} (filter ::bad types)]
                  (testing (str "Attempting to implicitly insert bad " field-name)
                    (is (has-valid-action-execution-error-message?
                         (mt/user-http-request :crowberto :post 400
                                               (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                               {:parameters {field-name value}}))))
                  (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                                    {action-id :action-id} (custom-action-for-field field-name)]
                    (mt/with-temp [:model/DashboardCard {custom-dashcard-id :id} {:dashboard_id dashboard-id
                                                                                  :action_id action-id
                                                                                  :card_id card-id}]
                      (testing (str "Attempting to custom insert bad " field-name)
                        (is (has-valid-action-execution-error-message?
                             (mt/user-http-request :crowberto :post 500
                                                   (format "dashboard/%s/dashcard/%s/execute" dashboard-id custom-dashcard-id)
                                                   {:parameters {field-name value}})))))))))))))))

(deftest dashcard-implicit-action-execution-auth-test
  (mt/with-temp-copy-of-db
    (mt/with-actions-test-data
      (testing "Executing dashcard with action"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit :kind "row/create"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                       dashboard-id
                                       dashcard-id)]
              (testing "Without actions enabled"
                (is (= "Actions are not enabled."
                       (mt/user-http-request :crowberto :post 400 execute-path
                                             {:parameters {"name" "Birds"}}))))
              ;; Actions cannot run with access to the DB blocked, which is an enterprise feature.  See tests in
              ;; enterprise/backend/test/metabase_enterprise/advanced_permissions/common_test.clj and at the bottom of
              ;; this file
              (testing "Works without read rights on the DB (but access not blocked)"
                (mt/with-no-data-perms-for-all-users!
                  (data-perms/set-database-permission! (perms-group/all-users) (mt/db) :perms/view-data :unrestricted)
                  (data-perms/set-database-permission! (perms-group/all-users) (mt/db) :perms/create-queries :no)
                  (mt/with-actions-enabled
                    (is (contains? #{{:ID 76, :NAME "Birds"}
                                     {:id 76, :name "Birds"}}
                                   (-> (mt/user-http-request :rasta :post 200 execute-path
                                                             {:parameters {"name" "Birds"}})
                                       :created-row))))))
              (testing "Works with execute rights on the DB"
                (mt/with-full-data-perms-for-all-users!
                  (mt/with-actions-enabled
                    (is (contains? #{{:ID 77, :NAME "Avians"}
                                     {:id 77, :name "Avians"}}
                                   (-> (mt/user-http-request :rasta :post 200 execute-path
                                                             {:parameters {"name" "Avians"}})
                                       :created-row)))))))))))))

(deftest dashcard-custom-action-execution-auth-test
  (mt/with-temp-copy-of-db
    (mt/with-actions-test-data
      (mt/with-actions [{:keys [action-id model-id]} {}]
        (testing "Executing dashcard with action"
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id model-id}]
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                       dashboard-id
                                       dashcard-id)]
              (testing "Fails with actions disabled"
                (is (= "Actions are not enabled."
                       (mt/user-http-request :crowberto :post 400 execute-path
                                             {:parameters {"id" 1}}))))
              ;; Actions cannot run with access to the DB blocked, which is an enterprise feature.  See tests in
              ;; enterprise/backend/test/metabase_enterprise/advanced_permissions/common_test.clj and at the bottom of
              ;; this file.
              (testing "Works with read rights on the DB"
                (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted
                                                               :create-queries :query-builder}}
                  (mt/with-actions-enabled
                    (is (= {:rows-affected 1}
                           (mt/user-http-request :rasta :post 200 execute-path
                                                 {:parameters {"id" 1}})))))))))))))

(deftest dashcard-execution-fetch-prefill-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-and-actions-enabled
      (testing "Prefetching dashcard update"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id model-id
                                                                 :action_id action-id}]
            (let [path (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "It succeeds with appropriate parameters"
                (is (partial= {:id 1 :name "African"}
                              (mt/user-http-request :crowberto :post 200
                                                    path {:parameters {"id" 1}}))))
              (testing "Missing pk parameter should fail gracefully"
                (is (partial= "Missing primary key parameter: \"id\""
                              (mt/user-http-request
                               :crowberto :post 400
                               path {:parameters {"name" 1}})))))))))))

(deftest dashcard-implicit-action-only-expose-and-allow-model-fields
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-tables #{"venues" "categories"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query venues {:fields [$id $name]})}
                          {:keys [action-id]} {:type :implicit :kind "row/update"}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id card-id}]
            (testing "Dashcard should only have id and name params"
              (is (partial= {:dashcards [{:action {:parameters [{:id "id"} {:id "name"}]}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  values-path  (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "Prefetch should limit to id and name"
                (let [values (mt/user-http-request :crowberto :post 200 values-path {:parameters {"id" 1}})]
                  (is (= {:id 1 :name "Red Medicine"} values))))
              (testing "Update should only allow name"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1 "name" "Blueberries"}})))
                (is (partial= {:message "No destination parameter found for #{\"price\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path {:parameters {"id" 1 "name" "Blueberries" "price" 1234}})))))))))))

(deftest dashcard-implicit-action-needs-read-access-to-the-action-test
  (testing "running or prefilling an implicit action from a dashcard needs read access to the action, not only to the dashboard"
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {dashboard-coll :id} {}
                       :model/Collection {model-coll :id}     {}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) dashboard-coll)
          (let [mp (mt/metadata-provider)]
            (mt/with-actions [{model-id :id}      {:type          :model
                                                   :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :categories)))
                                                   :collection_id model-coll}
                              {:keys [action-id]} {:type :implicit :kind "row/update"}]
              (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:collection_id dashboard-coll}
                             :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id
                                                                      :action_id    action-id
                                                                      :card_id      model-id}]
                (let [path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
                  (mt/user-http-request :rasta :post 403 (str path "/values") {:parameters {"id" 1}})
                  (mt/user-http-request :rasta :post 403 path {:parameters {"id" 1 "name" "Renamed"}})
                  (is (= {:id 1 :name "African"}
                         (mt/user-http-request :crowberto :post 200 (str path "/values") {:parameters {"id" 1}}))))))))))))

(deftest dashcard-implicit-action-only-expose-unhidden-fields
  (mt/test-drivers (mt/normal-drivers-with-feature :actions)
    (mt/with-actions-test-data-tables #{"venues" "categories"}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{card-id :id} {:type :model, :dataset_query (mt/mbql-query venues {:fields [$id $name $price]})}
                          {:keys [action-id]} {:type :implicit
                                               :kind "row/update"
                                               :visualization_settings {:fields {"id"    {:id     "id"
                                                                                          :hidden false}
                                                                                 "name"  {:id     "name"
                                                                                          :hidden false}
                                                                                 "price" {:id     "price"
                                                                                          :hidden true}}}}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :action_id action-id
                                                                 :card_id card-id}]
            (testing "Dashcard should only have id and name params"
              (is (partial= {:dashcards [{:action {:parameters [{:id "id"} {:id "name"}]}}]}
                            (mt/user-http-request :crowberto :get 200 (format "dashboard/%s" dashboard-id)))))
            (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                  values-path  (format "dashboard/%s/dashcard/%s/execute/values" dashboard-id dashcard-id)]
              (testing "Prefetch should only return non-hidden fields"
                (is (= {:id 1 :name "Red Medicine"} ; price is hidden
                       (mt/user-http-request :crowberto :post 200 values-path {:parameters {"id" 1}}))))
              (testing "Update should only allow name"
                (is (= {:rows-updated 1}
                       (mt/user-http-request :crowberto :post 200 execute-path {:parameters {"id" 1 "name" "Blueberries"}})))
                (is (partial= {:message "No destination parameter found for #{\"price\"}. Found: #{\"id\" \"name\"}"}
                              (mt/user-http-request :crowberto :post 400 execute-path {:parameters {"id" 1 "name" "Blueberries" "price" 1234}})))))))))))

(deftest dashcard-action-execution-granular-auth-test
  (when config/ee-available?
    (mt/with-temp-copy-of-db
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (testing "Executing dashcard with action"
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :action_id action-id
                                                                   :card_id model-id}]
              (let [execute-path (format "dashboard/%s/dashcard/%s/execute"
                                         dashboard-id
                                         dashcard-id)]
                (testing "with :advanced-permissions feature flag"
                  (mt/with-premium-features #{:advanced-permissions}
                    (testing "for non-magic group"
                      (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                                     :model/PermissionsGroupMembership _ {:user_id  (mt/user->id :rasta)
                                                                          :group_id group-id}]
                        (data-perms.graph/update-data-perms-graph!* [group-id (mt/id) :view-data] :blocked)
                        (data-perms.graph/update-data-perms-graph!* [(:id (perms-group/all-users)) (mt/id) :view-data] :blocked)
                        (is (partial= {:message "You don't have permissions to do that."}
                                      (mt/user-http-request :rasta :post 403 execute-path
                                                            {:parameters {"id" 1}}))
                            "Data permissions should be required")))))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                GET /api/dashboard/:id/params/:param-key/values                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest param-values-no-field-ids-test
  (testing "Ensure param value lookup works for values where field ids are not provided, but field refs are."
    ;; This is a common case for nested queries
    (mt/dataset test-data
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :people) :perms/create-queries :query-builder)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (let [query (mt/native-query {:query "select * from people"})]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name       "Test Dashboard"
                                                                :parameters [{:name      "User Source"
                                                                              :slug      "user_source"
                                                                              :id        "_USER_SOURCE_"
                                                                              :type      :string/=
                                                                              :sectionId "string"}
                                                                             {:name      "City is not"
                                                                              :slug      "city_name"
                                                                              :id        "_CITY_IS_NOT_"
                                                                              :type      :string/!=
                                                                              :sectionId "string"}]}
                           :model/Card {native-card-id :id} (mt/card-with-source-metadata-for-query query)
                           :model/Card {final-card-id :id} {:dataset_query {:query    {:source-table (str "card__" native-card-id)}
                                                                            :type     :query
                                                                            :database (mt/id)}}
                           :model/DashboardCard {_ :id} {:dashboard_id       dashboard-id
                                                         :card_id            final-card-id
                                                         :parameter_mappings [{:card_id      final-card-id
                                                                               :parameter_id "_USER_SOURCE_"
                                                                               :target       [:dimension
                                                                                              [:field "SOURCE" {:base-type :type/Text}]]}
                                                                              {:card_id      final-card-id
                                                                               :parameter_id "_CITY_IS_NOT_"
                                                                               :target       [:dimension
                                                                                              [:field "CITY" {:base-type :type/Text}]]}]}]
              (let [param    "_USER_SOURCE_"
                    url      (str "dashboard/" dashboard-id "/params/" param "/values")
                    response (mt/user-http-request :rasta :get 200 url)]
                (is (= {:values          [["Affiliate"] ["Facebook"] ["Google"] ["Organic"] ["Twitter"]]
                        :has_more_values false}
                       response)))
              (let [param    "_CITY_IS_NOT_"
                    url      (str "dashboard/" dashboard-id "/params/" param "/values")
                    response (mt/user-http-request :rasta :get 200 url)]
                (is (= {:values          [["Abbeville"] ["Aberdeen"] ["Abilene"] ["Abiquiu"] ["Ackworth"]]
                        :has_more_values true}
                       (update response :values (partial take 5))))))))))))

(deftest param-values-expression-test
  (testing "Ensure param value lookup works for when the value is an expression"
    (mt/dataset test-data
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name       "Test Dashboard"
                                                              :parameters [{:name      "Vendor Title"
                                                                            :slug      "vendor_title"
                                                                            :id        "_VENDOR_TITLE_"
                                                                            :type      :string/=
                                                                            :sectionId "string"}]}
                         :model/Card {base-card-id :id} {:dataset_query {:database (mt/id)
                                                                         :type     :query
                                                                         :query    {:source-table (mt/id :products)}}}
                         :model/Card {final-card-id :id} {:dataset_query {:database (mt/id)
                                                                          :type     :query
                                                                          :query    {:expressions  {"VendorTitle" [:concat
                                                                                                                   [:field
                                                                                                                    "VENDOR"
                                                                                                                    {:base-type :type/Text}]
                                                                                                                   "🦜🦜🦜"
                                                                                                                   [:field
                                                                                                                    "TITLE"
                                                                                                                    {:base-type :type/Text}]]},
                                                                                     :source-table (format "card__%s" base-card-id)}}}
                         :model/DashboardCard {_ :id} {:dashboard_id       dashboard-id
                                                       :card_id            final-card-id
                                                       :parameter_mappings [{:card_id      final-card-id
                                                                             :parameter_id "_VENDOR_TITLE_"
                                                                             :target       [:dimension [:expression "VendorTitle"]]}]}]
            (let [param "_VENDOR_TITLE_"
                  url   (str "dashboard/" dashboard-id "/params/" param "/values")
                  {:keys [values has_more_values]} (mt/user-http-request :rasta :get 200 url)]
              (is (false? has_more_values))
              (testing "We have values and they all match the expression concatenation"
                (is (pos? (count values)))
                (is (every? (partial re-matches #"[^🦜]+🦜🦜🦜[^🦜]+") (map first values)))))))))))

(deftest param-values-permissions-test
  (testing "Users without permissions should not see all options in a dashboard filter (private#196)"
    (when config/ee-available?
      (mt/with-premium-features #{:advanced-permissions}
        (mt/with-temp-copy-of-db
          (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
            (testing "Return values with access"
              (is (=? {:values (comp #(contains? % ["African"]) set)}
                      (mt/user-http-request :rasta :get 200
                                            (str "dashboard/" (:id dashboard) "/params/" (:category-name param-keys) "/values")))))
            (testing "Return values with no self-service (#26874)"
              (mt/with-no-data-perms-for-all-users!
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
                (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
                (is (=? {:values (comp #(contains? % ["African"]) set)}
                        (mt/user-http-request :rasta :get 200
                                              (str "dashboard/" (:id dashboard) "/params/" (:category-name param-keys) "/values"))))))
            (testing "Return values for admin"
              (data-perms.graph/update-data-perms-graph!* [(:id (perms-group/all-users)) (mt/id) :view-data] :blocked)
              (is (=? {:values (comp #(contains? % ["African"]) set)}
                      (mt/user-http-request :crowberto :get 200
                                            (str "dashboard/" (:id dashboard) "/params/" (:category-name param-keys) "/values")))))
            (testing "Don't return with block perms."
              (data-perms.graph/update-data-perms-graph!* [(:id (perms-group/all-users)) (mt/id) :view-data] :blocked)
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :get 403
                                           (str "dashboard/" (:id dashboard) "/params/" (:category-name param-keys) "/values")))))))))))

(deftest param-value-remapping-test
  (let [id-param-id   "id-param-id"
        list-param-id "static-labeled-list"]
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:parameters [{:name      "ID"
                                                                      :id        id-param-id
                                                                      :type      :id}
                                                                     {:name                 "Static Category label"
                                                                      :id                   list-param-id
                                                                      :type                 "category"
                                                                      :values_source_type   "static-list"
                                                                      :values_source_config {:values [["A frican" "Af"]
                                                                                                      ["American" "Am"]
                                                                                                      ["A   sian" "As"]]}}]}
                   :model/Card {orders-card-id :id} {:dataset_query (mt/mbql-query orders)}
                   :model/Card {people-card-id :id} {:dataset_query (mt/mbql-query people)}
                   :model/DashboardCard _ {:dashboard_id       dashboard-id
                                           :card_id            orders-card-id
                                           :parameter_mappings [{:parameter_id id-param-id
                                                                 :card_id      orders-card-id
                                                                 :target       [:dimension [:field
                                                                                            (mt/id :orders :user_id)
                                                                                            {:base-type :type/Integer}]
                                                                                {:stage-number 0}]}]}
                   :model/DashboardCard _ {:dashboard_id       dashboard-id
                                           :card_id            people-card-id
                                           :parameter_mappings [{:parameter_id id-param-id
                                                                 :card_id      people-card-id
                                                                 :target       [:dimension [:field
                                                                                            (mt/id :people :id)
                                                                                            {:base-type :type/Integer}]
                                                                                {:stage-number 0}]}]}]
      (let [url #(str "dashboard/" dashboard-id "/params/" %1 "/remapping?value=" %2)]
        (is (= [1 "Hudson Borer"]
               (mt/user-http-request :crowberto :get 200 (url id-param-id 1))))
        (is (= [(str Integer/MAX_VALUE)]
               (mt/user-http-request :crowberto :get 200 (url id-param-id Integer/MAX_VALUE))))
        (is (= ["A   sian" "As"]
               (mt/user-http-request :crowberto :get 200 (url list-param-id "A   sian"))))))))

(defn- test-handle-broken-subscription-notification!
  [{:keys [disable-links? email-body-pattern match-email-body-pattern?]}]
  (let [param {:name "Source"
               :slug "source"
               :id   "_SOURCE_PARAM_ID_"
               :type :string/=}]
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card {card-id :id} {:name          "Native card"
                                    :database_id   (mt/id)
                                    :dataset_query {:database (mt/id)
                                                    :type     :query
                                                    :query    {:source-table (mt/id :people)
                                                               :limit        5
                                                               :fields       [[:field (mt/id :people :id)
                                                                               {:base-type :type/BigInteger}]
                                                                              [:field (mt/id :people :name)
                                                                               {:base-type :type/Text}]
                                                                              [:field (mt/id :people :source)
                                                                               {:base-type :type/Text}]]}}
                                    :type          :model}
         :model/Dashboard {dash-id        :id
                           dashboard-name :name} {:name       "My Awesome Dashboard"
                                                  :parameters [param]}
         :model/DashboardCard {dash-card-id :id} {:dashboard_id       dash-id
                                                  :card_id            card-id
                                                  :parameter_mappings [{:parameter_id "_SOURCE_PARAM_ID_"
                                                                        :card_id      card-id
                                                                        :target       [:dimension
                                                                                       [:field (mt/id :people :source)
                                                                                        {:base-type :type/Text}]]}]}

         :model/Pulse {bad-pulse-id :id} {:name          "Bad Pulse"
                                          :dashboard_id  dash-id
                                          :creator_id    (mt/user->id :trashbird)
                                          :parameters    [(assoc param :value ["Twitter", "Facebook"])]
                                          :disable_links disable-links?}
         :model/PulseCard _ {:pulse_id          bad-pulse-id
                             :card_id           card-id
                             :dashboard_card_id dash-card-id}
         :model/PulseChannel {pulse-channel-id :id} {:channel_type :email
                                                     :pulse_id     bad-pulse-id
                                                     :enabled      true}
         :model/PulseChannelRecipient _ {:pulse_channel_id pulse-channel-id
                                         :user_id          (mt/user->id :rasta)}
         :model/PulseChannelRecipient _ {:pulse_channel_id pulse-channel-id
                                         :user_id          (mt/user->id :crowberto)}
         ;; Broken slack pulse
         :model/Pulse {bad-slack-pulse-id :id} {:name          "Bad Slack Pulse"
                                                :dashboard_id  dash-id
                                                :creator_id    (mt/user->id :trashbird)
                                                :parameters    [(assoc param :value ["LinkedIn"])]
                                                :disable_links disable-links?}
         :model/PulseCard _ {:pulse_id          bad-slack-pulse-id
                             :card_id           card-id
                             :dashboard_card_id dash-card-id}
         :model/PulseChannel _ {:channel_type :slack
                                :pulse_id     bad-slack-pulse-id
                                :details      {:channel "#my-channel"}
                                :enabled      true}
         ;; Non broken pulse
         :model/Pulse {good-pulse-id :id} {:name         "Good Pulse"
                                           :dashboard_id dash-id
                                           :creator_id   (mt/user->id :trashbird)}
         :model/PulseCard _ {:pulse_id          good-pulse-id
                             :card_id           card-id
                             :dashboard_card_id dash-card-id}
         :model/PulseChannel {good-pulse-channel-id :id} {:channel_type :email
                                                          :pulse_id     good-pulse-id
                                                          :enabled      true}
         :model/PulseChannelRecipient _ {:pulse_channel_id good-pulse-channel-id
                                         :user_id          (mt/user->id :rasta)}
         :model/PulseChannelRecipient _ {:pulse_channel_id good-pulse-channel-id
                                         :user_id          (mt/user->id :crowberto)}]
        (testing "The pulses are active"
          (is (false? (t2/select-one-fn :archived :model/Pulse :id bad-pulse-id)))
          (is (false? (t2/select-one-fn :archived :model/Pulse :id good-pulse-id))))
        (mt/with-fake-inbox
          (let [{:keys [parameters]} (dashboard-response (mt/user-http-request
                                                          :rasta :put 200 (str "dashboard/" dash-id)
                                                          {:parameters []}))
                title            (format "Subscription to %s removed" dashboard-name)
                ;; Keep only the relevant messages. If not, you might get some other side-effecting email, such
                ;; as "We've Noticed a New Metabase Login, Rasta".
                inbox            (update-vals
                                  @mt/inbox
                                  (fn [messages]
                                    (filterv (comp #{title} :subject) messages)))
                emails-received? (fn [recipient-email]
                                   (testing "The first email was received"
                                     (is (true? (some-> (get-in inbox [recipient-email 0 :body 0 :content])
                                                        (str/includes? title)))))
                                   (testing "The second email (about the broken slack pulse) was received"
                                     (is (= match-email-body-pattern? (some-> (get-in inbox [recipient-email 1 :body 0 :content])
                                                                              (str/includes? email-body-pattern))))))]
            (testing "The dashboard parameters were removed"
              (is (empty? parameters)))
            (testing "The broken pulse was archived"
              (is (true? (t2/select-one-fn :archived :model/Pulse :id bad-pulse-id))))
            (testing "The unbroken pulse is still active"
              (is (false? (t2/select-one-fn :archived :model/Pulse :id good-pulse-id))))
            (testing "The dashboard and pulse creators were emailed about the removed pulse"
              (is (= #{"trashbird@metabase.com" "rasta@metabase.com"}
                     (set (keys inbox)))))
            (testing "Notification emails were sent to the dashboard and pulse creators"
              (emails-received? "rasta@metabase.com")
              (emails-received? "trashbird@metabase.com"))))))))

(defmacro ^:private with-broken-subscription-emails-sent-at-once
  "Run `body` with the broken-subscription emails sent where they are scheduled, not on a background thread, and
  outside with-temp's transaction, which would never commit and so never send them."
  [& body]
  `(mt/test-helpers-set-global-values!
     (mt/with-dynamic-fn-redefs [pulse.broken-subscriptions/send-in-background! (fn [f#] (f#))]
       ~@body)))

(deftest handle-broken-subscriptions-due-to-bad-parameters-test
  (with-broken-subscription-emails-sent-at-once
    (testing "When a subscriptions is broken, archive it and notify the dashboard and subscription creator (#30100)"
      (test-handle-broken-subscription-notification!
       {:disable-links?            false
        :email-body-pattern        "#my-channel"
        :match-email-body-pattern? true}))
    (testing "When a subscriptions is broken, archive it and notify the dashboard and subscription creator (#30100) with email links when disable_links: false"
      (test-handle-broken-subscription-notification!
       {:disable-links?            false
        :email-body-pattern        "href="
        :match-email-body-pattern? true}))
    (testing "When a subscriptions is broken, archive it and notify the dashboard and subscription creator (#30100) without email links when disable_links: true"
      (test-handle-broken-subscription-notification!
       {:disable-links?            true
        :email-body-pattern        "href="
        :match-email-body-pattern? false}))))

(deftest update-response-leaves-out-archived-subscriptions-test
  (testing "a REST save that archives a subscription doesn't return what the archive reports"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Dashboard {dash-id :id}  {:parameters [{:id   "gone"
                                                                    :name "Gone"
                                                                    :slug "gone"
                                                                    :type "category"}]}
                     :model/Pulse     {pulse-id :id} {:dashboard_id dash-id
                                                      :creator_id   (mt/user->id :rasta)
                                                      :parameters   [{:id "gone", :name "Gone", :value ["a"]}]}]
        (let [response (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:parameters []})]
          (is (true? (t2/select-one-fn :archived :model/Pulse :id pulse-id)))
          (is (not-any? #(re-find #"archived.subscriptions" (name %)) (keys response))))))))

(deftest run-mbql5-dashcard-query-test
  (testing "POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id"
    (testing "Should be able to run a query for a DashCard with an MBQL 5 query (#39024)"
      (let [metadata-provider (mt/metadata-provider)
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            query             (-> (lib/query metadata-provider venues)
                                  (lib/order-by (lib.metadata/field metadata-provider (mt/id :venues :id)))
                                  (lib/limit 2))]
        (mt/with-temp [:model/Card          {card-id :id}      {:dataset_query query}
                       :model/Dashboard     {dashboard-id :id} {}
                       :model/DashboardCard {dashcard-id :id}  {:card_id card-id, :dashboard_id dashboard-id}]
          (is (=? {:data {:rows [[1 "Red Medicine" 4 10.0646 -165.374 3]
                                 [2 "Stout Burgers & Beers" 11 34.0996 -118.329 2]]}}
                  (mt/user-http-request :crowberto :post 202 (dashboard-card-query-url dashboard-id card-id dashcard-id)))))))))

(deftest ^:parallel format-export-middleware-test
  (testing "The `:format-export?` query processor middleware has the intended effect on file exports."
    (let [q             {:database (mt/id)
                         :type     :native
                         :native   {:query "SELECT 2000 AS number, '2024-03-26'::DATE AS date;"}}
          output-helper {:csv  (fn [output] (->> output csv/read-csv last))
                         :json (fn [output] (->> output (map (juxt :NUMBER :DATE)) last))}]
      (mt/with-temp [:model/Card {card-id :id} {:display :table :dataset_query q}
                     :model/Dashboard {dashboard-id :id} {}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                             :card_id      card-id}]
        (doseq [[export-format apply-formatting? expected] [[:csv true ["2,000" "March 26, 2024"]]
                                                            [:csv false ["2000" "2024-03-26"]]
                                                            [:json true ["2,000" "March 26, 2024"]]
                                                            [:json false [2000 "2024-03-26"]]]]
          (testing (format "export_format %s yields expected output for %s exports." apply-formatting? export-format)
            (is (= expected
                   (->> (mt/user-http-request
                         :crowberto :post 200
                         (format "/dashboard/%s/dashcard/%s/card/%s/query/%s" dashboard-id dashcard-id card-id (name export-format))
                         {:format_rows apply-formatting?})
                        ((get output-helper export-format)))))))))))

(deftest can-restore
  (let [can-restore? (fn [dash-id user]
                       (:can_restore (mt/user-http-request user :get 200 (str "dashboard/" dash-id))))]
    (testing "I can restore a simply trashed dashboard"
      (mt/with-model-cleanup [:model/Collection]
        (let [{coll-id :id} (first (collection/create-collections! [{:location "/" :name "A"}]))]
          (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "My Dashboard"
                                                         :collection_id coll-id}]
            (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:archived true})
            (is (true? (can-restore? dash-id :rasta)))))))
    (testing "I can't restore a trashed dashboard if the coll it was from was trashed"
      (mt/with-model-cleanup [:model/Collection]
        (let [{coll-id :id} (first (collection/create-collections! [{:location "/" :name "A"}]))]
          (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "My Dashboard"
                                                         :collection_id coll-id}]
            (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:archived true})
            (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived true})
            (is (false? (can-restore? dash-id :rasta)))))))
    (testing "I can't restore a trashed dashboard if it isn't archived in the first place"
      (mt/with-model-cleanup [:model/Collection]
        (let [{coll-id :id} (first (collection/create-collections! [{:location "/" :name "A"}]))]
          (mt/with-temp [:model/Dashboard {dash-id :id} {:name          "My Dashboard"
                                                         :collection_id coll-id}]
            (is (false? (can-restore? dash-id :crowberto)))))))))

(deftest dependent-metadata-test
  (mt/with-temp
    [:model/Dashboard           {dashboard-id :id}  {}
     :model/Dashboard           {link-dash :id}     {}
     :model/Card                {link-card :id}     {:dataset_query (mt/mbql-query reviews)
                                                     :database_id (mt/id)}
     :model/Card                {card-id-1 :id}     {:dataset_query (mt/mbql-query products)
                                                     :database_id (mt/id)}
     :model/Card                {card-id-2 :id}     {:dataset_query
                                                     {:type     :native
                                                      :native   {:query "SELECT COUNT(*) FROM people WHERE {{id}} AND {{name}} AND {{source}} /* AND {{user_id}} */"
                                                                 :template-tags
                                                                 {"id"      {:name         "id"
                                                                             :display-name "Id"
                                                                             :id           "_id_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :id)
                                                                             :widget-type  :id
                                                                             :default      nil}
                                                                  "name"    {:name         "name"
                                                                             :display-name "Name"
                                                                             :id           "_name_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :name)
                                                                             :widget-type  :category
                                                                             :default      nil}
                                                                  "source"  {:name         "source"
                                                                             :display-name "Source"
                                                                             :id           "_source_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :people :source)
                                                                             :widget-type  :category
                                                                             :default      nil}
                                                                  "user_id" {:name         "user_id"
                                                                             :display-name "User"
                                                                             :id           "_user_id_"
                                                                             :type         :dimension
                                                                             :field-id     (mt/id :orders :user_id)
                                                                             :widget-type  :id
                                                                             :default      nil}}}
                                                      :database (mt/id)}
                                                     :query_type :native
                                                     :database_id (mt/id)}
     :model/DashboardCard       {dashcard-id-1 :id} {:dashboard_id dashboard-id,
                                                     :card_id card-id-1
                                                     :visualization_settings {:column_settings
                                                                              {"[\"name\",\"ID\"]" ;; FE reference that must be json formatted
                                                                               {:click_behavior {:type "link"
                                                                                                 :linkType "dashboard"
                                                                                                 :targetId link-dash}}}}}
     :model/DashboardCard       _                   {:dashboard_id dashboard-id,
                                                     :card_id card-id-2
                                                     :visualization_settings {:click_behavior {:type "link"
                                                                                               :linkType "question"
                                                                                               :targetId link-card}}}
     :model/Card                {series-id-1 :id}   {:name "Series Card 1"
                                                     :dataset_query (mt/mbql-query checkins)
                                                     :database_id (mt/id)}
     :model/Card                {series-id-2 :id}   {:name "Series Card 2"
                                                     :dataset_query (mt/mbql-query venues)
                                                     :database_id (mt/id)}
     :model/DashboardCardSeries _                   {:dashboardcard_id dashcard-id-1,
                                                     :card_id series-id-1
                                                     :position 0}
     :model/DashboardCardSeries _                   {:dashboardcard_id dashcard-id-1,
                                                     :card_id series-id-2
                                                     :position 1}]
    (is (=?
         {:fields (sort-by :id
                           [{:id (mt/id :people :id)}
                            {:id (mt/id :orders :user_id)}
                            {:id (mt/id :people :source)}
                            {:id (mt/id :people :name)}])
          :tables (sort-by :id
                           [{:id (mt/id :categories)}
                            {:id (mt/id :users)}
                            {:id (mt/id :checkins)}
                            {:id (mt/id :reviews)}
                            {:id (mt/id :products)
                             :fields sequential?}
                            {:id (mt/id :venues)}])
          :cards (sort-by :id [{:id card-id-2} {:id link-card}])
          :databases [{:id (mt/id) :engine string?}]
          :dashboards [{:id link-dash}]}
         (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id "/query_metadata"))))))

(deftest dashboard-query-metadata-with-archived-and-deleted-source-card-test
  (testing "Don't throw an error if source card is deleted (#48461)"
    (mt/with-temp
      [:model/Card          {card-id-1 :id}    (mt/card-with-metadata {:dataset_query (mt/mbql-query products)})
       :model/Card          {card-id-2 :id}    {:dataset_query {:type     :query
                                                                :database (mt/id)
                                                                :query    {:source-table (str "card__" card-id-1)}}}
       :model/Dashboard     {dashboard-id :id} {}
       :model/DashboardCard _                  {:card_id      card-id-2
                                                :dashboard_id dashboard-id}]
      (letfn [(query-metadata []
                (-> (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id "/query_metadata"))
                    (api.test-util/select-query-metadata-keys-for-debugging)))]
        (api.test-util/before-and-after-deleted-card
         card-id-1
         #(testing "Before delete"
            (is (=?
                 {:cards      [{:id card-id-1}]
                  :fields     empty?
                  :dashboards empty?
                  :tables     [{:id (mt/id :products)}]
                  :databases  [{:id (mt/id) :engine string?}]}
                 (query-metadata))))
         ;; After delete, card-id-2 still exists on the dashboard but its source is gone.
         ;; The source table can't be resolved, but the database should still be present.
         #(testing "After delete"
            (is (=? {:cards      empty?
                     :fields     empty?
                     :dashboards empty?
                     :tables     empty?
                     :databases [{:id (mt/id) :engine string?}]}
                    (query-metadata)))))))))

(deftest dashboard-query-metadata-with-archived-table-test
  (testing "Don't throw an error if the dashboard uses an archived table (#68493)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp
        [:model/Table         {inactive-table-id :id} {:active false}
         :model/Table         {active-table-id :id}   {}
         :model/Field         _                       {:table_id active-table-id}
         :model/Card          {card-id-1 :id}         {:dataset_query (lib/query mp (lib.metadata/table mp inactive-table-id))}
         :model/Card          {card-id-2 :id}         {:dataset_query (lib/query mp (lib.metadata/table mp active-table-id))}
         :model/Dashboard     {dashboard-id :id}      {}
         :model/DashboardCard _                       {:card_id      card-id-1
                                                       :dashboard_id dashboard-id}
         :model/DashboardCard _                       {:card_id      card-id-2
                                                       :dashboard_id dashboard-id}]
        (is (=?
             {:cards      empty?
              :fields     empty?
              :dashboards empty?
              :tables     [{:id inactive-table-id :name string?}
                           {:id active-table-id :name string?}]
              :databases  [{:id (mt/id) :engine string?}]}
             (-> (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id "/query_metadata"))
                 (api.test-util/select-query-metadata-keys-for-debugging))))))))

(deftest dashboard-query-metadata-no-tables-test
  (testing "Don't throw an error if users doesn't have access to any tables #44043"
    (mt/with-temp [:model/Dashboard dash {}]
      (mt/with-dynamic-fn-redefs [mi/can-read? (fn [instance]
                                                 (and (not (t2/instance-of? :model/Table instance))
                                                      (:can_read (meta instance))))]
        (is (map? (mt/user-http-request :crowberto :get 200 (format "dashboard/%d/query_metadata" (:id dash)))))))))

(deftest dashboard-field-params-field-names-test
  (mt/with-temp
    [:model/Dashboard     dash      {:parameters [{:name "Category Name"
                                                   :slug "category_name"
                                                   :id   "_CATEGORY_NAME_"
                                                   :type "category"}]}
     :model/Card          card      {:name "Card attached to dashcard"
                                     :dataset_query {:database (mt/id)
                                                     :type     :query
                                                     :query    {:source-table (mt/id :categories)}}
                                     :type :model}
     :model/DashboardCard _         {:dashboard_id       (:id dash)
                                     :card_id            (:id card)
                                     :parameter_mappings [{:parameter_id "_CATEGORY_NAME_"
                                                           :target       [:dimension (mt/$ids *categories.name)]}]}]
    (is (=? {:param_fields {(keyword "_CATEGORY_NAME_")
                            [{:semantic_type "type/Name",
                              :table_id (mt/id :categories)
                              :name "NAME",
                              :has_field_values "list",
                              :fk_target_field_id nil,
                              :dimensions (),
                              :id (mt/id :categories :name)
                              :target nil,
                              :display_name "Name",
                              :name_field nil,
                              :base_type "type/Text"}]}}
            (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (:id dash)))))
    (is (=? {:values #(set/subset? #{["African"] ["BBQ"]} (set %1))}
            (mt/user-http-request :crowberto :get 200 (format "dashboard/%d/params/%s/values" (:id dash) "_CATEGORY_NAME_"))))))

(deftest ^:synchronized dashboard-query-metadata-cached-test
  (let [original-admp   (mt/original-fn #'lib.metadata.jvm/application-database-metadata-provider-factory)
        uncached-calls  (atom -1)
        expected        [{:name "Some dashboard"}
                         {:tables     [{}]
                          :databases  [{}]
                          :fields     []
                          :cards      [{:name "Card attached to dashcard"}]
                          :dashboards []}]]
    (mt/with-temp [:model/Dashboard     dash      {:name "Some dashboard"}
                   :model/Card          card      {:name "Card attached to dashcard"
                                                   :dataset_query {:database (mt/id)
                                                                   :type     :query
                                                                   :query    {:source-table (mt/id :categories)}}
                                                   :type :model}
                   :model/DashboardCard _         {:dashboard_id       (:id dash)
                                                   :card_id            (:id card)}]
      (testing "uncached request - get the baseline call count"
        (t2/with-call-count [call-count-fn]
          (is (=? expected
                  [(mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (:id dash)))
                   (mt/user-http-request :crowberto :get 200 (format "dashboard/%d/query_metadata" (:id dash)))]))
          (reset! uncached-calls (call-count-fn))))
      (testing "cached requests"
        (let [provider-counts (atom {})]
          (mt/with-dynamic-fn-redefs [lib.metadata.jvm/application-database-metadata-provider-factory
                                      (fn [database-id]
                                        (swap! provider-counts update database-id (fnil inc 0))
                                        (original-admp database-id))]
            (t2/with-call-count [call-count-fn]
              (let [load-id (str (random-uuid))]
                (is (=? expected
                        [(mt/user-http-request :crowberto :get 200 (format "dashboard/%d?dashboard_load_id=%s"
                                                                           (:id dash) load-id))
                         (mt/user-http-request :crowberto :get 200
                                               (format "dashboard/%d/query_metadata?dashboard_load_id=%s"
                                                       (:id dash) load-id))])))
              (testing "make fewer AppDB calls than uncached"
                (is (< (call-count-fn) @uncached-calls)))))
          (testing "constructs only 1 MetadataProvider in bulk mode"
            ;; It's needed to compute the query hashes, which is needed for the average duration mechanism.
            (is (= {(mt/id) 1} @provider-counts))))))))

(deftest ^:synchronized dashboard-table-prefetch-test
  (mt/with-temp
    [:model/Dashboard     d   {:name "D"}
     :model/Card          c1  {:name "C1"
                               :dataset_query {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table (mt/id :products)}}}
     :model/Card          c2  {:name "C2"
                               :dataset_query {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table (mt/id :orders)}}}
     :model/DashboardCard dc1 {:dashboard_id       (:id d)
                               :card_id            (:id c1)}
     :model/DashboardCard dc2 {:dashboard_id       (:id d)
                               :card_id            (:id c2)}]
    (let [uncached-calls-count (atom 0)
          cached-calls-count   (atom 0)
          select               (mt/original-fn #'t2/select)]
      ;; Get _uncached_ call count of t2/select count for :metadata/table
      (mt/with-dynamic-fn-redefs [t2/select (fn [& args]
                                              (when (= :metadata/table (first args))
                                                (swap! uncached-calls-count inc))
                                              (apply select args))]
        (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (:id d)))
        (mt/user-http-request :crowberto :get 200 (format "dashboard/%d/query_metadata" (:id d))))
      ;; Get _cached_ call count of t2/select count for :metadata/table
      (let [load-id (str (random-uuid))]
        (mt/with-dynamic-fn-redefs [t2/select (fn [& args]
                                                (when (= :metadata/table (first args))
                                                  (swap! cached-calls-count inc))
                                                (apply select args))]
          (mt/user-http-request :crowberto :get 200
                                (format "dashboard/%d?dashboard_load_id=%s" (:id d) load-id))
          (mt/user-http-request :crowberto :get 200
                                (format "dashboard/%d/query_metadata?dashboard_load_id=%s" (:id d) load-id))))
      (testing "Call count for :metadata/table is smaller with caching in place"
        (is (<= @cached-calls-count @uncached-calls-count)))
      ;; If we need more for _some reason_, this test should be updated accordingly.
      (testing "At most 1 db call should be executed for :metadata/tables"
        (is (<= @cached-calls-count 1)))
      (testing "dashboard card /query calls reuse metadata providers"
        (let [providers               (atom [])
              load-id                 (str (random-uuid))]
          (mt/with-dynamic-fn-redefs [lib.metadata.protocols/table (fn [mp table-id]
                                                                     (swap! providers conj mp)
                                                                     ((mt/original-fn #'lib.metadata.protocols/table) mp table-id))]
            (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query"
                                                       (:id d) (:id dc1) (:id c1))
                                  {"dashboard_load_id" load-id})
            (mt/user-http-request :rasta :post (format "dashboard/%d/dashcard/%s/card/%s/query"
                                                       (:id d) (:id dc2) (:id c2))
                                  {"dashboard_load_id" load-id}))
          (let [[p & tail :as seen] @providers]
            (is (>= (count seen) 2))
            (is (every? #(identical? p %) tail))))))))

(deftest querying-a-dashboard-dashcard-updates-last-viewed-at
  (mt/test-helpers-set-global-values!
    (mt/dataset test-data
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:last_viewed_at #t "2000-01-01"}
                     :model/Card {card-id :id} {:dataset_query (mt/native-query
                                                                {:query "SELECT COUNT(*) FROM \"ORDERS\""
                                                                 :template-tags {}})}
                     :model/DashboardCard {dashcard-id :id} {:card_id card-id
                                                             :dashboard_id dashboard-id}]
        (let [original-last-viewed-at (t2/select-one-fn :last_viewed_at :model/Dashboard :id dashboard-id)]
          (mt/with-temporary-setting-values [synchronous-batch-updates true]
            (mt/user-http-request :crowberto :post 202
                                  (format "dashboard/%s/dashcard/%s/card/%s/query" dashboard-id dashcard-id card-id)))
          (is (not= original-last-viewed-at (t2/select-one-fn :last_viewed_at :model/Dashboard :id dashboard-id))))))))

;; Exception during scheduled (grouper) update of UserParameterValue is thrown. It is not relevant in context
;; of tested functionality.
;; TODO: Address the exception!
(deftest dependent-dashcard-parameters-test
  (mt/with-temp [:model/Card {card-id :id} {:name "c1"
                                            :dataset_query (mt/mbql-query
                                                             orders
                                                             {:aggregation [[:count]]
                                                              :breakout
                                                              [!day.$created_at]})}
                 :model/Dashboard {dashboard-id :id} {:name "d1"
                                                      :parameters []}
                 :model/DashboardCard {dashcard-id :id} {:card_id card-id
                                                         :dashboard_id dashboard-id
                                                         :parameter_mappings []}]
    (t2/update! :model/Dashboard :id dashboard-id {:parameters [{:name "TIME Gr"
                                                                 :slug "tgr"
                                                                 :id "30d7efb0"
                                                                 :type :temporal-unit
                                                                 :sectionId "temporal-unit"}]})
    (t2/update! :model/DashboardCard :id dashcard-id {:parameter_mappings [{:parameter_id "30d7efb0"
                                                                            :card_id card-id
                                                                            :target [:dimension
                                                                                     (mt/$ids orders !day.$created_at)]}]})
    (testing "Baseline"
      (is (=? [["2016-04-01T00:00:00Z" 1]
               ["2016-05-01T00:00:00Z" 19]]
              (->> (mt/user-http-request
                    :crowberto :post 202
                    (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id)
                    {:parameters [{:id "30d7efb0"
                                   :type "temporal-unit"
                                   :value "month"
                                   :target
                                   [:dimension
                                    (mt/$ids orders !day.$created_at)]}]})
                   mt/rows
                   (take 2)))))
    (mt/user-http-request
     :crowberto :put 200
     (format "card/%d" card-id)
     {:dataset_query (mt/mbql-query
                       orders
                       {:aggregation [[:count]]
                        :breakout
                        [!year.$created_at]})})
    (testing "Mapping is adjusted to new target (#49202)"
      (is (= (mt/$ids orders !year.$created_at)
             (t2/select-one-fn #(get-in % [:parameter_mappings 0 :target 1])
                               :model/DashboardCard :id dashcard-id))))))

(deftest querying-a-dashboard-returns-moderated_status
  (mt/dataset test-data
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:last_viewed_at #t "2000-01-01"}
                   :model/ModerationReview _ {:moderated_item_id dashboard-id
                                              :moderated_item_type "dashboard"
                                              :moderator_id (mt/user->id :crowberto)
                                              :most_recent true
                                              :status "verified"}]
      (is (malli= [:sequential
                   [:map
                    [:most_recent [:= true]]
                    [:moderator_id [:= (mt/user->id :crowberto)]]]]
                  (:moderation_reviews (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id))))))))

(deftest dashboard-internal-cards-test
  ;; setup:
  ;; - a collection, with a dashboard in it, with two dashboard-internal cards in that dashboard:
  ;;   - one is archived, one is not
  ;; - another dashboard in the root collection
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}
                 :model/Dashboard {other-dash-id :id} {}
                 :model/Card {card-id :id} {:dashboard_id dash-id}
                 :model/Card {archived-card-id :id} {:dashboard_id dash-id}
                 :model/DashboardCard {_dashcard-id :id} {:card_id card-id
                                                          :dashboard_id dash-id}]
    (mt/user-http-request :crowberto :put 200 (str "card/" archived-card-id) {:archived true})
    (testing "Cannot add a dashboard internal card to another dashboard"
      (mt/user-http-request :crowberto :put 400 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id -1
                                          :size_x 1
                                          :size_y 1
                                          :row 0 :col 0
                                          :card_id card-id
                                          :dashboard_id other-dash-id}]}))
    (testing "Should archive all dashboard internal cards with their dashboard"
      (is (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                                {:archived true}))
      (is (t2/select-one-fn :archived :model/Card :id card-id))
      (testing "And un-archive them with their dashboard, too"
        (is (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                                  {:archived false}))
        (is (not (t2/select-one-fn :archived :model/Card :id card-id)))
        (testing "not the one that was already archived before, though!"
          (is (t2/select-one-fn :archived :model/Card :id archived-card-id)))))
    (testing "Should move dashboard internal cards to new collection along with their dashboard"
      (is (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                                {:collection_id nil}))
      (is (nil? (t2/select-one-fn :collection_id :model/Card :id card-id))))
    (testing "If the dashboard is deleted, its dashboard internal cards are too"
      (t2/delete! :model/Dashboard :id dash-id)
      (is (not (t2/exists? :model/Card :dashboard_id dash-id))))))

(deftest ^:parallel dashboard-internal-card-cannot-be-replaced-onto-another-dashboard-test
  ;; UXW-4731: the add-card guard only checked newly-created dashcards, so "Replace" (which keeps the
  ;; dashcard id and only swaps card_id -> lands in `to-update`) could smuggle a dashboard-internal card
  ;; from another dashboard onto this one.
  (mt/with-temp [:model/Dashboard     {source-dash-id :id} {}
                 :model/Card          {dq-card-id :id}     {:dashboard_id source-dash-id}
                 :model/DashboardCard  _                   {:card_id dq-card-id :dashboard_id source-dash-id}
                 :model/Dashboard     {other-dash-id :id}  {}
                 :model/Card          {regular-card-id :id} {}
                 :model/DashboardCard {dashcard-id :id}    {:card_id regular-card-id :dashboard_id other-dash-id}]
    (testing "Adding it as a new dashcard is rejected"
      (mt/user-http-request :crowberto :put 400 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id -1 :size_x 1 :size_y 1 :row 0 :col 0 :card_id dq-card-id}]}))
    (testing "Replacing an existing dashcard's card with it is also rejected"
      (mt/user-http-request :crowberto :put 400 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id dashcard-id :size_x 1 :size_y 1 :row 0 :col 0 :card_id dq-card-id}]}))
    (testing "Adding it as an extra series on an existing dashcard is also rejected"
      (mt/user-http-request :crowberto :put 400 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id dashcard-id :size_x 1 :size_y 1 :row 0 :col 0
                                          :card_id regular-card-id
                                          :series [{:id dq-card-id}]}]}))
    (testing "The foreign dashboard-internal card was not persisted onto the other dashboard"
      (is (not (t2/exists? :model/DashboardCard :dashboard_id other-dash-id :card_id dq-card-id)))
      (is (not (t2/exists? :model/DashboardCardSeries :card_id dq-card-id))))))

(deftest ^:parallel pre-existing-foreign-internal-card-does-not-block-dashboard-save-test
  ;; UXW-4870: dashboards that already reference a question internal to another dashboard (a state that can
  ;; pre-date the UXW-4731 guard) must remain savable. Only *newly introduced* foreign internal cards are
  ;; rejected; card ids already associated with the dashboard are grandfathered — including moving one to a
  ;; different dashcard (delete + re-add) in a single save.
  (mt/with-temp [:model/Dashboard     {source-dash-id :id}  {}
                 :model/Card          {dq-card-id :id}      {:dashboard_id source-dash-id}
                 :model/Dashboard     {other-dash-id :id}   {}
                 :model/Card          {normal-card-id :id}  {}
                 :model/DashboardCard {dashcard-id :id}     {:card_id dq-card-id :dashboard_id other-dash-id}]
    (testing "An unrelated edit (resize the dashcard, add a separate normal card) succeeds"
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id dashcard-id :size_x 4 :size_y 4 :row 0 :col 0 :card_id dq-card-id}
                                         {:id -1 :size_x 1 :size_y 1 :row 4 :col 0 :card_id normal-card-id}]})
      (is (= 4 (t2/select-one-fn :size_x :model/DashboardCard :id dashcard-id)))
      (is (t2/exists? :model/DashboardCard :dashboard_id other-dash-id :card_id normal-card-id)))
    (testing "Deleting the dashcard and re-adding its grandfathered card on a new dashcard in one save succeeds"
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" other-dash-id)
                            {:dashcards [{:id -1 :size_x 2 :size_y 2 :row 1 :col 1 :card_id dq-card-id}]})
      (is (not (t2/exists? :model/DashboardCard :id dashcard-id)))
      (is (t2/exists? :model/DashboardCard :dashboard_id other-dash-id :card_id dq-card-id)))))

(deftest dashboard-questions-are-archived-with-the-dashboard
  (testing "It gets archived with the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:archived "true"})
      (is (t2/select-one-fn :archived :model/Card :id card-id))))
  (testing "It gets unarchived with the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:archived "true"})
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:archived "false"})
      (is (not (t2/select-one-fn :archived :model/Card :id card-id)))))
  (testing "It gets archived with the dashboard if the dashboard is archived from a collection"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/Card {card-id :id} {:dashboard_id dash-id}]
      (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived "true"})
      (is (t2/select-one-fn :archived :model/Dashboard :id dash-id))
      (is (t2/select-one-fn :archived :model/Card :id card-id))))
  (testing "It gets unarchived with the dashboard if the dashboard is unarchived from a collection"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/Card {card-id :id} {:dashboard_id dash-id}]
      (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived true})
      (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived false})
      (is (not (t2/select-one-fn :archived :model/Dashboard :id dash-id)))
      (is (not (t2/select-one-fn :archived :model/Card :id card-id))))))

(deftest ^:parallel dashboard-questions-are-archived-when-unused-and-vice-versa
  (testing "The dashboard question is archived when it's removed from the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id dash-id}]
      (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id) {:dashcards []})
      (is (not (t2/exists? :model/DashboardCard :card_id card-id :dashboard_id dash-id)))
      (is (t2/select-one-fn :archived :model/Card :id card-id)))))

(deftest ^:parallel dashboard-questions-are-archived-when-unused-and-vice-versa-2
  (testing "The dashboard question is unarchived when it's re-added to the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}]
      (is (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id) {:dashcards [{:card_id card-id
                                                                                         :id -1
                                                                                         :size_x 10
                                                                                         :size_y 10
                                                                                         :col 0 :row 0}]}))
      (is (t2/exists? :model/DashboardCard :card_id card-id :dashboard_id dash-id))
      (is (not (t2/select-one-fn :archived :model/Card :id card-id))))))

(deftest ^:parallel dashboard-items-works
  (testing "Dashboard items is empty when the dashboard is a normal dashboard w/o DQs"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id dash-id}]
      (is (= {:total 0 :data [] :models [] :limit nil :offset nil}
             (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id "/items")))))))

(deftest ^:parallel dashboard-items-works-2
  (testing "Dashboard items is present when the dashboard has DQs"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id dash-id}]
      (is (= {:total 1
              :limit nil
              :offset nil
              :data [{:id card-id}]
              :models ["card"]}
             (update (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id "/items"))
                     :data
                     #(map (fn [card] (select-keys card [:id])) %)))))))

(deftest ^:parallel dashboard-items-works-3
  (testing "DQs don't appear twice even if they appear multiple times in the dashboard"
    (mt/with-temp [:model/Dashboard {dash-id :id} {}
                   :model/Card {card-id :id} {:dashboard_id dash-id}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id dash-id}
                   :model/DashboardCard _ {:card_id card-id :dashboard_id dash-id}]
      (is (= {:total 1
              :data [{:id card-id}]
              :limit nil
              :offset nil
              :models ["card"]}
             (update (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id "/items"))
                     :data
                     #(map (fn [card] (select-keys card [:id])) %)))))))

(deftest dashboard-items-is-the-same-as-collection-items
  (mt/with-model-cleanup [:model/Collection]
    (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card _ {:collection_id coll-id}
                     :model/Card {dq-id :id} {:dashboard_id dash-id}
                     :model/DashboardCard _ {:card_id dq-id :dashboard_id dash-id}]
        (is (= (set (keys (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id "/items"))))
               (set (keys (mt/user-http-request :rasta :get 200 (str "collection/" coll-id "/items"))))))
        (is (= (set (keys (first (:data (mt/user-http-request :rasta :get 200 (str "collection/" coll-id "/items"))))))
               (set (keys (first (:data (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id "/items"))))))))))))

(deftest dashboard-update-preserves-unchanged-parameter-cards-test
  (testing "PUT /api/dashboard/:id preserves parameter cards when parameters are unchanged"
    (mt/with-temp [:model/Card {source-card-id :id} {:database_id   (mt/id)
                                                     :table_id      (mt/id :categories)
                                                     :dataset_query (mt/mbql-query categories {:limit 5})}]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [{dashboard-id :id} (first (dashboard/create-dashboards!
                                         [{:name (mt/random-name)
                                           :creator_id (mt/user->id :rasta)
                                           :parameters [{:name                 "Category"
                                                         :slug                 "category"
                                                         :id                   "_CATEGORY_"
                                                         :type                 :category
                                                         :values_source_type   :card
                                                         :values_source_config {:card_id source-card-id}}]}]))]
          (with-dashboards-in-writeable-collection! [dashboard-id]
            (testing "Initial parameter cards are created"
              (is (= 1 (t2/count :model/ParameterCard :parameterized_object_type "dashboard"
                                 :parameterized_object_id dashboard-id))))
            (testing "Dashboard update with unchanged parameters preserves parameter cards"
              (let [original-param-cards (t2/select :model/ParameterCard
                                                    :parameterized_object_type "dashboard"
                                                    :parameterized_object_id dashboard-id)]
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:name "Updated Dashboard Name"
                                       :description "New description"})
                (let [updated-param-cards (t2/select :model/ParameterCard
                                                     :parameterized_object_type "dashboard"
                                                     :parameterized_object_id dashboard-id)]
                  (is (= (count original-param-cards) (count updated-param-cards)))
                  (is (= (set (map :id original-param-cards))
                         (set (map :id updated-param-cards)))))))))))))

(deftest dashboard-update-with-same-parameters-preserves-parameter-cards-test
  (testing "PUT /api/dashboard/:id preserves parameter cards when parameters list is identical"
    (mt/with-temp [:model/Card {source-card-id :id} {:database_id   (mt/id)
                                                     :table_id      (mt/id :categories)
                                                     :dataset_query (mt/mbql-query categories {:limit 5})}]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [{dashboard-id :id} (first (dashboard/create-dashboards!
                                         [{:name (mt/random-name)
                                           :creator_id (mt/user->id :rasta)
                                           :parameters [{:name                 "Category"
                                                         :slug                 "category"
                                                         :id                   "_CATEGORY_"
                                                         :type                 :category
                                                         :values_source_type   :card
                                                         :values_source_config {:card_id source-card-id}}
                                                        {:name                 "Static List"
                                                         :slug                 "static_list"
                                                         :id                   "_STATIC_"
                                                         :type                 :category
                                                         :values_source_type   :static-list
                                                         :values_source_config {:values ["A" "B" "C"]}}]}]))]
          (with-dashboards-in-writeable-collection! [dashboard-id]
            (move-cards-to-dashboard-collection! dashboard-id [source-card-id])
            (testing "Initial parameter cards are created for card-sourced parameters only"
              (is (= 1 (t2/count :model/ParameterCard :parameterized_object_type "dashboard"
                                 :parameterized_object_id dashboard-id))))
            (testing "Dashboard update with identical parameters preserves parameter cards"
              (let [original-param-cards (t2/select :model/ParameterCard
                                                    :parameterized_object_type "dashboard"
                                                    :parameterized_object_id dashboard-id)
                    original-parameters (:parameters (t2/select-one :model/Dashboard :id dashboard-id))]
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:parameters original-parameters
                                       :description "Updated description"})
                (let [updated-param-cards (t2/select :model/ParameterCard
                                                     :parameterized_object_type "dashboard"
                                                     :parameterized_object_id dashboard-id)]
                  (is (= (count original-param-cards) (count updated-param-cards)))
                  (is (= (set (map :id original-param-cards))
                         (set (map :id updated-param-cards)))))))))))))

(deftest dashboard-update-preserves-widget-shape-parameter-keys-test
  (testing "PUT /api/dashboard/:id round-trips the parameter keys that decide how the widget renders"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        (let [parameter {:name          "Title"
                         :display-name  "Title"
                         :slug          "title"
                         :id            "_TITLE_"
                         :type          "string/contains"
                         :sectionId     "string"
                         :isMultiSelect false
                         :options       {:case-sensitive false}
                         :value         ["Awesome"]}]
          (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                {:parameters [parameter]})
          (is (= [(-> parameter
                      (update :type keyword)
                      (assoc :sectionId "string"))]
                 (:parameters (t2/select-one :model/Dashboard :id dashboard-id)))))))))

(deftest dashboard-update-mixed-parameter-changes-test
  (testing "PUT /api/dashboard/:id correctly handles mix of unchanged and changed parameters"
    (mt/with-temp [:model/Card {source-card-id-1 :id} {:database_id   (mt/id)
                                                       :table_id      (mt/id :categories)
                                                       :dataset_query (mt/mbql-query categories {:limit 5})}
                   :model/Card {source-card-id-2 :id} {:database_id   (mt/id)
                                                       :table_id      (mt/id :venues)
                                                       :dataset_query (mt/mbql-query venues {:limit 5})}]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [{dashboard-id :id} (first (dashboard/create-dashboards!
                                         [{:name (mt/random-name)
                                           :creator_id (mt/user->id :rasta)
                                           :parameters [{:name                 "Category"
                                                         :slug                 "category"
                                                         :id                   "_CATEGORY_"
                                                         :type                 :category
                                                         :values_source_type   :card
                                                         :values_source_config {:card_id source-card-id-1}}
                                                        {:name                 "Venue"
                                                         :slug                 "venue"
                                                         :id                   "_VENUE_"
                                                         :type                 :category
                                                         :values_source_type   :card
                                                         :values_source_config {:card_id source-card-id-1}}]}]))]
          (with-dashboards-in-writeable-collection! [dashboard-id]
            (move-cards-to-dashboard-collection! dashboard-id [source-card-id-1 source-card-id-2])
            (testing "Initial parameter cards are created"
              (is (= 2 (t2/count :model/ParameterCard :parameterized_object_type "dashboard"
                                 :parameterized_object_id dashboard-id))))
            (testing "Update with one parameter unchanged, one parameter changed"
              (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                    {:parameters [{:name                 "Category"
                                                   :slug                 "category"
                                                   :id                   "_CATEGORY_"
                                                   :type                 "category"
                                                   :values_source_type   "card"
                                                   :values_source_config {:card_id source-card-id-1}}
                                                  {:name                 "Venue"
                                                   :slug                 "venue"
                                                   :id                   "_VENUE_"
                                                   :type                 "category"
                                                   :values_source_type   "card"
                                                   :values_source_config {:card_id source-card-id-2}}]})
              (let [param-cards (t2/select :model/ParameterCard
                                           :parameterized_object_type "dashboard"
                                           :parameterized_object_id dashboard-id)]
                (is (= 2 (count param-cards)))
                (is (= #{source-card-id-1 source-card-id-2}
                       (set (map :card_id param-cards))))))))))))

(deftest dashboard-update-no-parameters-field-preserves-parameter-cards-test
  (testing "PUT /api/dashboard/:id preserves parameter cards when parameters field is not included in update"
    (mt/with-temp [:model/Card {source-card-id :id} {:database_id   (mt/id)
                                                     :table_id      (mt/id :categories)
                                                     :dataset_query (mt/mbql-query categories {:limit 5})}]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [{dashboard-id :id} (first (dashboard/create-dashboards!
                                         [{:name (mt/random-name)
                                           :creator_id (mt/user->id :rasta)
                                           :parameters [{:name                 "Category"
                                                         :slug                 "category"
                                                         :id                   "_CATEGORY_"
                                                         :type                 :category
                                                         :values_source_type   :card
                                                         :values_source_config {:card_id source-card-id}}]}]))]
          (with-dashboards-in-writeable-collection! [dashboard-id]
            (testing "Initial parameter cards are created"
              (is (= 1 (t2/count :model/ParameterCard :parameterized_object_type "dashboard"
                                 :parameterized_object_id dashboard-id))))
            (testing "Dashboard update without parameters field preserves parameter cards"
              (let [original-param-cards (t2/select :model/ParameterCard
                                                    :parameterized_object_type "dashboard"
                                                    :parameterized_object_id dashboard-id)]
                ;; Update dashboard without including parameters field
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:name "Updated Name"
                                       :description "Updated description"
                                       :cache_ttl 3600})
                (let [updated-param-cards (t2/select :model/ParameterCard
                                                     :parameterized_object_type "dashboard"
                                                     :parameterized_object_id dashboard-id)]
                  (is (= (count original-param-cards) (count updated-param-cards)))
                  (is (= (set (map :id original-param-cards))
                         (set (map :id updated-param-cards)))))))))))))

(deftest ^:parallel previous-stage-test
  (testing "binding parameters to different stages is handled correctly"
    (let [mp     (mt/metadata-provider)
          ;; Two stages, both with aggregations
          base   (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                     (lib/expression "tax rate" (lib// (lib.metadata/field mp (mt/id :orders :tax))
                                                       (lib.metadata/field mp (mt/id :orders :subtotal))))
                     (lib/aggregate (lib/count))
                     (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :subtotal))))
                     (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :quantity))))
                     (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                     (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at))
                                     :month))
                     lib/append-stage)
          [category created-at _count subtotal quantity] (lib/filterable-columns base)
          ;; Second stage: filtering to those categoies and months where a category sold 100 total units;
          ;; *then* aggregating on the avg subtotal per category.
          query  (-> base
                     (lib/filter (lib/>= quantity 100))
                     (lib/aggregate (lib/avg subtotal))
                     (lib/breakout category))]
      (mt/with-temp [:model/Card          card      {:dataset_query query}
                     :model/Dashboard     dashboard {:parameters [{:name      "Category"
                                                                   :slug      "category"
                                                                   :id        "_CATEGORY_"
                                                                   :type      "string/="
                                                                   :sectionId "string"
                                                                   :default   ["Doohickey"]}
                                                                  {:name      "Max Tax"
                                                                   :slug      "max_tax"
                                                                   :id        "_MAX_TAX_"
                                                                   :type      "number/<="
                                                                   :sectionId "number"}
                                                                  {:name      "Quarter"
                                                                   :slug      "quarter"
                                                                   :id        "_CREATED_AT_"
                                                                   :type      "date/quarter-year"
                                                                   :sectionId "date"}]}
                     :model/DashboardCard _         {:dashboard_id (:id dashboard)
                                                     :card_id      (:id card)
                                                     :parameter_mappings
                                                     [;; Binding to something on stage 0.
                                                      {:parameter_id "_MAX_TAX_"
                                                       :card_id      (:id card)
                                                       :target       [:dimension
                                                                      [:field (mt/id :orders :tax) nil]
                                                                      {:stage-number 0}]}
                                                      ;; Binding explicitly to stage 1.
                                                      {:parameter_id "_CREATED_AT_"
                                                       :card_id      (:id card)
                                                       :target       [:dimension
                                                                      [:field (:name created-at) {:base-type :type/DateTime
                                                                                                  :inherited-temporal-unit :month}]
                                                                      {:stage-number 1}]}
                                                      ;; No stage number; binds implicitly to the last stage.
                                                      {:parameter_id "_CATEGORY_"
                                                       :card_id      (:id card)
                                                       :target       [:dimension
                                                                      [:field (:name category) {:base-type :type/Text}]]}]}]
        (is (=? {;; Explicit stage 0
                 "_MAX_TAX_"      [{:name      "TAX"
                                    :id        (mt/id :orders :tax)
                                    :base_type :type/Float}]
                 ;; Explicit stage 1
                 "_CREATED_AT_"   [{:name      (:name created-at)
                                    :base_type #(isa? % :type/DateTime)}]
                 ;; Implicit last stage
                 "_CATEGORY_"     [{:name      (:name category)
                                    :base_type :type/Text}]}
                (:param_fields (mt/with-test-user :crowberto
                                 (#'api.dashboard/get-dashboard (:id dashboard))))))))))

(deftest post-update-test
  (mt/with-temp [:model/Collection    {collection-id-1 :id} {}
                 :model/Collection    {collection-id-2 :id} {}
                 :model/Dashboard     {dashboard-id :id}    {:name "Lucky the Pigeon's Lucky Stuff", :collection_id collection-id-1}
                 :model/Card          {card-id :id}         {}
                 :model/Pulse         {pulse-id :id}        {:dashboard_id dashboard-id, :collection_id collection-id-1}
                 :model/DashboardCard {dashcard-id :id}     {:dashboard_id dashboard-id, :card_id card-id}
                 :model/PulseCard     _                     {:pulse_id pulse-id, :card_id card-id, :dashboard_card_id dashcard-id}]
    (testing "Pulse name and collection-id updates"
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                            {:name "Lucky's Close Shaves" :collection_id collection-id-2})
      (is (= "Lucky's Close Shaves"
             (t2/select-one-fn :name :model/Pulse :id pulse-id)))
      (is (= collection-id-2
             (t2/select-one-fn :collection_id :model/Pulse :id pulse-id))))))

(deftest post-update-card-sync-test
  (mt/with-temp [:model/Collection    {collection-id-1 :id} {}
                 :model/Dashboard     {dashboard-id :id}    {:name "Lucky the Pigeon's Lucky Stuff", :collection_id collection-id-1}
                 :model/Card          {card-id :id}         {}
                 :model/Card          {new-card-id :id}     {}
                 :model/Pulse         {pulse-id :id}        {:dashboard_id dashboard-id, :collection_id collection-id-1}
                 :model/DashboardCard {dashcard-id :id}     {:dashboard_id dashboard-id, :card_id card-id}
                 :model/PulseCard     _                     {:pulse_id pulse-id, :card_id card-id, :dashboard_card_id dashcard-id}]
    (testing "PulseCard syncing"
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                            {:dashcards [{:id 100
                                          :card_id new-card-id
                                          :row     0
                                          :col     0
                                          :size_x  4
                                          :size_y  4}]})
      (is (not (nil? (t2/select-one :model/PulseCard :card_id new-card-id)))))))

(deftest update-dashboard-embedding-type-to-nil-test
  (testing "PUT /api/dashboard/:id"
    (testing "Admin should be able to set embedding_type to nil to clear it"
      (mt/with-temporary-setting-values [enable-embedding-modular true]
        (mt/with-temp [:model/Dashboard dashboard {:enable_embedding true
                                                   :embedding_type "static-legacy"}]
          (with-dashboards-in-writeable-collection! [dashboard]
            (testing "Verify initial state has embedding_type set"
              (is (= "static-legacy"
                     (t2/select-one-fn :embedding_type :model/Dashboard :id (u/the-id dashboard)))))
            (testing "Setting embedding_type to nil should clear it"
              (let [response (mt/user-http-request :crowberto :put 200 (str "dashboard/" (u/the-id dashboard))
                                                   {:embedding_type nil})]
                (testing "Response should contain nil embedding_type"
                  (is (= nil (:embedding_type response))))
                (testing "Database should contain nil embedding_type"
                  (is (= nil
                         (t2/select-one-fn :embedding_type :model/Dashboard :id (u/the-id dashboard)))))))))))))

(def ^:private change-permission-cases
  "Who may change the collection, the embedding and the public sharing of a Dashboard, by the permissions the user has
  on the Dashboard's collection and on the collection it moves to, with the status each request answers."
  [{:user :crowberto, :source nil,        :target nil,        :move 200, :embed 200, :share 200, :unshare 204}
   {:user :rasta,     :source :readwrite, :target nil,        :move 403, :embed 403, :share 403, :unshare 403}
   {:user :rasta,     :source :readwrite, :target :readwrite, :move 200, :embed 403, :share 403, :unshare 403}
   {:user :rasta,     :source :read,      :target :readwrite, :move 403, :embed 403, :share 403, :unshare 403}
   {:user :rasta,     :source nil,        :target nil,        :move 403, :embed 403, :share 403, :unshare 403}])

(defn- grant-collection-permissions! [collection permission]
  (case permission
    :read      (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
    :readwrite (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
    nil))

(deftest change-collection-embedding-and-public-sharing-permissions-test
  (testing "Moving, embedding and sharing a Dashboard ask the user for the permissions of the change"
    (mt/with-temporary-setting-values [enable-public-sharing true
                                       enable-embedding-modular true]
      (doseq [{:keys [user source target], :as expected} change-permission-cases]
        (testing (pr-str (select-keys expected [:user :source :target]))
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-temp [:model/Collection source-collection {}
                           :model/Collection target-collection {}
                           :model/Dashboard dashboard-a {:collection_id (u/the-id source-collection)}
                           :model/Dashboard dashboard-b {:collection_id (u/the-id source-collection)}
                           :model/Dashboard dashboard-c {:collection_id (u/the-id source-collection)
                                                         :public_uuid   (str (random-uuid))}]
              (grant-collection-permissions! source-collection source)
              (grant-collection-permissions! target-collection target)
              (testing "move to another collection"
                (mt/user-http-request user :put (:move expected) (str "dashboard/" (u/the-id dashboard-a))
                                      {:collection_id (u/the-id target-collection)})
                (is (= (u/the-id (if (= 200 (:move expected)) target-collection source-collection))
                       (t2/select-one-fn :collection_id :model/Dashboard :id (u/the-id dashboard-a)))))
              (testing "turn on embedding"
                (mt/user-http-request user :put (:embed expected) (str "dashboard/" (u/the-id dashboard-b))
                                      {:enable_embedding true})
                (is (= (= 200 (:embed expected))
                       (t2/select-one-fn :enable_embedding :model/Dashboard :id (u/the-id dashboard-b)))))
              (testing "create the public link"
                (mt/user-http-request user :post (:share expected)
                                      (format "dashboard/%d/public_link" (u/the-id dashboard-b)))
                (is (= (= 200 (:share expected))
                       (some? (t2/select-one-fn :public_uuid :model/Dashboard :id (u/the-id dashboard-b))))))
              (testing "delete the public link"
                (mt/user-http-request user :delete (:unshare expected)
                                      (format "dashboard/%d/public_link" (u/the-id dashboard-c)))
                (is (= (not= 204 (:unshare expected))
                       (some? (t2/select-one-fn :public_uuid :model/Dashboard :id (u/the-id dashboard-c)))))))))))))

(deftest save-dashboard-test
  (let [response (mt/user-http-request :crowberto :post 200 "dashboard/save" {:auto_apply_filters true,
                                                                              :name               "Test Dashboard",
                                                                              :description        "A test dashboard to save"
                                                                              :creator_id         399381 ;; any passed creator_id is ignored
                                                                              })]
    (is (partial= {:name       "Test Dashboard"
                   :creator_id (mt/user->id :crowberto)} response))))

(defn- transient-dashboard-body [n & [extra-settings]]
  (let [mp (mt/metadata-provider)
        q  (dissoc (lib/query mp (lib.metadata/table mp (mt/id :venues))) :lib/metadata)]
    {:name      "Transient dashboard"
     :dashcards (vec (for [i (range n)]
                       {:row i :col 0 :size_x 4 :size_y 4
                        :card {:name                   (str "transient card " i)
                               :display                "line"
                               :dataset_query          q
                               :visualization_settings (if (= i 0) (or extra-settings {}) {})}}))}))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(deftest save-transient-dashboard-create-check-statements-do-not-grow-with-cards-test
  (mt/with-temp [:model/Collection {coll-id :id}      {}
                 :model/Timeline   {timeline-id :id}  {:collection_id coll-id}
                 :model/Card       {goal-card-id :id} {:collection_id coll-id :dataset_query (venues-count-query)}]
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
    (mt/with-test-user :rasta
      (let [check      #'dashboards.write/check-create-new-cards
            settings   {:timeline.selected_timeline_ids [timeline-id]
                        :graph.goal_value               {:id goal-card-id :type "card" :column "count"}}
            cards      (fn [n] (mapv #(assoc (:card %) :collection_id coll-id :visualization_settings settings)
                                     (:dashcards (transient-dashboard-body n))))
            statements (fn [n] (t2/with-call-count [call-count] (check (cards n)) (call-count)))]
        (statements 2)
        (is (= (statements 4) (statements 10)))))))

(deftest save-transient-dashboard-keeps-card-order-test
  (search.tu/with-index-disabled
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Card       {existing-id :id} {:name "existing card" :collection_id coll-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (mt/with-model-cleanup [:model/Card :model/Dashboard]
        (let [body      (update (transient-dashboard-body 3) :dashcards
                                (fn [[a b c]]
                                  [(assoc a :series [(assoc (:card b) :name "series card")])
                                   (assoc b :card {:id existing-id})
                                   c]))
              dashboard (mt/user-http-request :rasta :post 200 (str "dashboard/save/collection/" coll-id) body)
              dashcards (t2/hydrate (t2/select :model/DashboardCard :dashboard_id (:id dashboard) {:order-by [:row]}) :card)]
          (is (= ["transient card 0" "existing card" "transient card 2"]
                 (map (comp :name :card) dashcards)))
          (is (= [["series card"] nil nil]
                 (map (fn [{:keys [id]}]
                        (t2/select-fn-vec :name :model/Card
                                          :id [:in (or (seq (t2/select-fn-vec :card_id :model/DashboardCardSeries :dashboardcard_id id)) [-1])]))
                      dashcards))))))))

(deftest save-transient-dashboard-refuses-batch-with-one-forbidden-card-test
  (search.tu/with-index-disabled
    (mt/with-temp [:model/Collection {coll-id :id}          {}
                   :model/Collection {hidden-coll-id :id}   {}
                   :model/Timeline   {timeline-id :id}      {:collection_id hidden-coll-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (let [path   (str "dashboard/save/collection/" coll-id)
            before (t2/count :model/Card :collection_id coll-id)]
        (testing "a card that shows a timeline the user cannot read"
          (mt/user-http-request :rasta :post 403 path
                                (transient-dashboard-body 5 {:timeline.selected_timeline_ids [timeline-id]}))
          (is (= before (t2/count :model/Card :collection_id coll-id))))
        (testing "a Collection the user cannot write"
          (mt/user-http-request :rasta :post 403 (str "dashboard/save/collection/" hidden-coll-id) (transient-dashboard-body 5))
          (is (zero? (t2/count :model/Card :collection_id hidden-coll-id))))))))

(deftest save-transient-dashboard-refuses-batch-whose-last-query-cannot-run-test
  (testing "a transient dashboard whose last new card has a query the user cannot run saves nothing"
    (search.tu/with-index-disabled
      (mt/with-temp [:model/Collection {coll-id :id} {}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
          (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :query-builder)
          (let [body (update (transient-dashboard-body 4) :dashcards
                             (fn [dashcards]
                               (update dashcards 3 assoc-in [:card :dataset_query]
                                       (dissoc (lib/native-query (mt/metadata-provider) "SELECT 1") :lib/metadata))))]
            (mt/user-http-request :rasta :post 403 (str "dashboard/save/collection/" coll-id) body)
            (is (zero? (t2/count :model/Card :collection_id coll-id)))
            (is (zero? (t2/count :model/Dashboard :collection_id coll-id)))))))))

(defn- transient-dashboard-with-unknown-card-id
  "A transient dashboard named `dashboard-name` with one new Card named `dashboard-name` that has `settings` and
  `card-id`, an `:id` that no Card has. With `series?` that Card is the series Card of a dashcard whose own new Card is
  named `dashboard-name` followed by \" card\", else it is the dashcard's Card."
  [dashboard-name card-id settings series?]
  (let [body (-> (transient-dashboard-body 1)
                 (assoc :name dashboard-name)
                 (assoc-in [:dashcards 0 :card :name] (str dashboard-name " card")))
        card (assoc (get-in body [:dashcards 0 :card])
                    :id card-id :name dashboard-name :visualization_settings settings)]
    (if series?
      (assoc-in body [:dashcards 0 :series] [card])
      (assoc-in body [:dashcards 0 :card] card))))

(defn- transient-save-paths
  "The paths of both transient dashboard save endpoints, saving into `coll-id` where the path names a Collection."
  [coll-id]
  [(str "dashboard/save/collection/" coll-id) "dashboard/save"])

(defn- count-card-goal [card-id]
  {:id card-id :type "card" :column "count"})

(deftest save-transient-dashboard-checks-goals-of-new-card-with-unknown-id-test
  (search.tu/with-index-disabled
    (let [count-query (venues-count-query)]
      (mt/with-temp [:model/Collection {coll-id :id}        {}
                     :model/Collection {secret-coll-id :id} {}
                     :model/Card       {secret-id :id}      {:collection_id secret-coll-id :dataset_query count-query}
                     :model/Card       {readable-id :id}    {:collection_id coll-id :dataset_query count-query}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
        (perms/revoke-collection-permissions! (perms-group/all-users) secret-coll-id)
        (mt/with-model-cleanup [:model/Card :model/Dashboard]
          (doseq [path               (transient-save-paths coll-id)
                  [id-label card-id] [["made-up id" Integer/MAX_VALUE] ["string id" "unsaved"]]
                  [place series?]    [["card" false] ["series card" true]]]
            (testing (str path ", " place " with a " id-label)
              (testing "a goal reading a card the user cannot read is refused"
                (let [dashboard-name (str path " " place " " id-label " unreadable goal")]
                  (is (= "You don't have permissions to do that."
                         (mt/user-http-request :rasta :post 403 path
                                               (transient-dashboard-with-unknown-card-id
                                                dashboard-name card-id
                                                {:graph.goal_value (count-card-goal secret-id)} series?))))
                  (is (not (t2/exists? :model/Card :name [:like (str dashboard-name "%")])))
                  (is (not (t2/exists? :model/Dashboard :name dashboard-name)))))
              (testing "a goal reading a readable card saves"
                (let [dashboard-name (str path " " place " " id-label " readable goal")]
                  (mt/user-http-request :rasta :post 200 path
                                        (transient-dashboard-with-unknown-card-id
                                         dashboard-name card-id
                                         {:graph.goal_value (count-card-goal readable-id)} series?))
                  (is (=? {:graph.goal_value (count-card-goal readable-id)}
                          (t2/select-one-fn :visualization_settings :model/Card :name dashboard-name))))))))))))

(deftest save-transient-dashboard-checks-timelines-of-new-card-with-unknown-id-test
  (search.tu/with-index-disabled
    (mt/with-temp [:model/Collection {coll-id :id}        {}
                   :model/Collection {hidden-coll-id :id} {}
                   :model/Timeline   {timeline-id :id}    {:collection_id hidden-coll-id}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (perms/revoke-collection-permissions! (perms-group/all-users) hidden-coll-id)
      (mt/with-model-cleanup [:model/Card :model/Dashboard]
        (doseq [path            (transient-save-paths coll-id)
                [place series?] [["card" false] ["series card" true]]]
          (testing (str path " refuses a new " place " that shows a timeline the user cannot read")
            (let [dashboard-name (str path " " place " unreadable timeline")]
              (mt/user-http-request :rasta :post 403 path
                                    (transient-dashboard-with-unknown-card-id
                                     dashboard-name Integer/MAX_VALUE
                                     {:timeline.selected_timeline_ids [timeline-id]} series?))
              (is (not (t2/exists? :model/Card :name [:like (str dashboard-name "%")])))
              (is (not (t2/exists? :model/Dashboard :name dashboard-name))))))))))

(deftest save-transient-dashboard-refuses-existing-card-the-user-cannot-read-test
  (search.tu/with-index-disabled
    (mt/with-temp [:model/Collection {coll-id :id}        {}
                   :model/Collection {secret-coll-id :id} {}
                   :model/Card       {secret-id :id
                                      secret-name :name}  {:collection_id secret-coll-id
                                                           :name          "transient save unreadable existing card"}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (perms/revoke-collection-permissions! (perms-group/all-users) secret-coll-id)
      (mt/with-model-cleanup [:model/Card :model/Dashboard]
        (doseq [path (transient-save-paths coll-id)]
          (testing path
            (let [dashboard-name (str path " unreadable existing card")]
              (mt/user-http-request :rasta :post 403 path
                                    {:name      dashboard-name
                                     :dashcards [{:row 0 :col 0 :size_x 4 :size_y 4 :card {:id secret-id}}]})
              (is (= 1 (t2/count :model/Card :name secret-name)))
              (is (not (t2/exists? :model/Dashboard :name dashboard-name))))))))))

(deftest save-transient-dashboard-refuses-new-cards-before-the-dashboard-is-created-test
  (search.tu/with-index-disabled
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Collection {coll-id :id}        {}
                     :model/Collection {archived-id :id}    {}
                     :model/Collection {secret-coll-id :id} {}
                     :model/Card       {secret-id :id}      {:collection_id secret-coll-id
                                                             :dataset_query (venues-count-query)}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) archived-id)
        (perms/revoke-collection-permissions! (perms-group/all-users) secret-coll-id)
        (t2/update! :model/Collection :id archived-id {:archived true})
        (mt/with-model-cleanup [:model/Card :model/Dashboard :model/AuditLog]
          (let [failures (fn []
                           (t2/count :model/AuditLog :topic :create-permission-failure :user_id (mt/user->id :rasta)))
                body     (fn [dashboard-name]
                           (transient-dashboard-with-unknown-card-id
                            dashboard-name Integer/MAX_VALUE {:graph.goal_value (count-card-goal secret-id)} false))]
            (doseq [path (transient-save-paths coll-id)]
              (testing (str path " records the refused create in the audit log")
                (let [before (failures)]
                  (mt/user-http-request :rasta :post 403 path (body (str path " audited refusal")))
                  (is (= (inc before) (failures))))))
            (testing "a new card the user cannot create is refused before the archived Collection is checked"
              (mt/user-http-request :rasta :post 403 (str "dashboard/save/collection/" archived-id)
                                    (body "archived collection refusal"))
              (is (not (t2/exists? :model/Card :name [:like "archived collection refusal%"])))
              (is (not (t2/exists? :model/Dashboard :name "archived collection refusal"))))))))))

;;; +--------------------------------------------------------------------------------------------------+
;;; |       result_metadata persistence with parameters (QUE2-502)                                     |
;;; |       See also: metabase.queries-rest.api.card-test (card endpoint tests for native cards)       |
;;; +--------------------------------------------------------------------------------------------------+

(deftest parameterized-mbql-dashcard-does-not-persist-result-metadata-test
  ;; QUE2-502
  (testing "POST /api/dashboard/:id/dashcard/:id/card/:id/query — MBQL card with parameters should not update result_metadata"
    (mt/with-temp [:model/Card          {card-id :id}
                   {:dataset_query (mt/mbql-query orders
                                     {:aggregation [[:count] [:sum $total]]
                                      :breakout    [$product_id]})}
                   :model/Dashboard     {dashboard-id :id}
                   {:parameters [{:name "Product ID"
                                  :slug "product_id"
                                  :id   "_PRODUCT_ID_"
                                  :type :id}]}
                   :model/DashboardCard {dashcard-id :id}
                   {:card_id            card-id
                    :dashboard_id       dashboard-id
                    :parameter_mappings [{:parameter_id "_PRODUCT_ID_"
                                          :card_id      card-id
                                          :target       [:dimension (mt/$ids orders $product_id)]}]}]
      ;; Run without parameters to establish baseline metadata
      (let [url (dashboard-card-query-url dashboard-id card-id dashcard-id)]
        (mt/user-http-request :rasta :post 202 url)
        (let [baseline-metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)]
          (is (some? baseline-metadata)
              "Baseline metadata should be established by non-parameterized run")
          ;; Run with a parameter value — metadata should NOT be updated
          (mt/user-http-request :rasta :post 202 url
                                {:parameters [{:id "_PRODUCT_ID_" :value 1}]})
          (is (= baseline-metadata
                 (t2/select-one-fn :result_metadata :model/Card :id card-id))
              "result_metadata should not change when MBQL dashcard is run with parameters")
          ;; Run with a different parameter value — metadata should still not change
          (mt/user-http-request :rasta :post 202 url
                                {:parameters [{:id "_PRODUCT_ID_" :value 50}]})
          (is (= baseline-metadata
                 (t2/select-one-fn :result_metadata :model/Card :id card-id))
              "result_metadata should remain stable across different parameter values"))))))

(deftest parameterized-native-dashcard-does-not-persist-result-metadata-test
  ;; QUE2-502
  (testing "POST /api/dashboard/:id/dashcard/:id/card/:id/query — native card with non-default parameters should not update result_metadata"
    (let [native-query (mt/native-query
                        {:query         "SELECT COUNT(*) AS cnt FROM ORDERS WHERE PRODUCT_ID = {{product_id}}"
                         :template-tags {"product_id" {:id           "_PRODUCT_ID_TAG_"
                                                       :name         "product_id"
                                                       :display-name "Product ID"
                                                       :type         :number
                                                       :required     true
                                                       :default      "1"}}})]
      (mt/with-temp [:model/Card          {card-id :id}
                     {:dataset_query native-query}
                     :model/Dashboard     {dashboard-id :id}
                     {:parameters [{:name    "Product ID"
                                    :slug    "product_id"
                                    :id      "_DASH_PRODUCT_ID_"
                                    :type    :number
                                    :default "1"}]}
                     :model/DashboardCard {dashcard-id :id}
                     {:card_id            card-id
                      :dashboard_id       dashboard-id
                      :parameter_mappings [{:parameter_id "_DASH_PRODUCT_ID_"
                                            :card_id      card-id
                                            :target       [:variable [:template-tag "product_id"]]}]}]
        (let [url (dashboard-card-query-url dashboard-id card-id dashcard-id)]
          ;; Run without parameters to establish baseline metadata (uses template tag default)
          (mt/user-http-request :rasta :post 202 url)
          (let [baseline-metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)]
            (is (some? baseline-metadata)
                "Baseline metadata should be established by default-value run")
            ;; Run with a non-default parameter value — metadata should NOT be updated
            (mt/user-http-request :rasta :post 202 url
                                  {:parameters [{:id "_DASH_PRODUCT_ID_" :value "50"}]})
            (is (= baseline-metadata
                   (t2/select-one-fn :result_metadata :model/Card :id card-id))
                "result_metadata should not change when native dashcard is run with non-default parameter values")))))))

(deftest native-dashcard-with-default-parameters-persists-result-metadata-test
  ;; QUE2-502
  (testing "POST /api/dashboard/:id/dashcard/:id/card/:id/query — native card with default parameter values SHOULD update result_metadata"
    (let [native-query (mt/native-query
                        {:query         "SELECT COUNT(*) AS cnt FROM ORDERS WHERE PRODUCT_ID = {{product_id}}"
                         :template-tags {"product_id" {:id           "_PRODUCT_ID_TAG_"
                                                       :name         "product_id"
                                                       :display-name "Product ID"
                                                       :type         :number
                                                       :required     true
                                                       :default      "1"}}})]
      (mt/with-temp [:model/Card          {card-id :id}
                     {:dataset_query native-query}
                     :model/Dashboard     {dashboard-id :id}
                     {:parameters [{:name    "Product ID"
                                    :slug    "product_id"
                                    :id      "_DASH_PRODUCT_ID_"
                                    :type    :number
                                    :default "1"}]}
                     :model/DashboardCard {dashcard-id :id}
                     {:card_id            card-id
                      :dashboard_id       dashboard-id
                      :parameter_mappings [{:parameter_id "_DASH_PRODUCT_ID_"
                                            :card_id      card-id
                                            :target       [:variable [:template-tag "product_id"]]}]}]
        ;; Run with the default value passed explicitly (as the frontend does)
        (mt/user-http-request :rasta :post 202
                              (dashboard-card-query-url dashboard-id card-id dashcard-id)
                              {:parameters [{:id "_DASH_PRODUCT_ID_" :value "1"}]})
        (is (some? (t2/select-one-fn :result_metadata :model/Card :id card-id))
            "result_metadata should be persisted when native dashcard runs with default parameter values")))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    Additional parameter/permission coverage                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dashboard-chain-filter-search-missing-data-perms-test
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query"
    (testing "missing data perms should not affect search endpoint when users have collection access (#8472)"
      (mt/with-temp-copy-of-db
        (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :venues) :perms/create-queries :no)
            (is (= {:values [["African"]] :has_more_values false}
                   (mt/user-http-request :rasta :get 200
                                         (chain-filter-search-url (:id dashboard) (:category-name param-keys) "afr"))))))))))

(deftest add-card-parameter-mapping-fk-target-permissions-test
  (testing "PUT /api/dashboard/:id checks perms on the *joined* table for an FK-qualified dimension target"
    (let [mp (mt/metadata-provider)]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "_ID_" :type :id :name "ID" :slug "id"}]}
                       :model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
          (let [mapping [{:parameter_id "_ID_"
                          :target       [:dimension (implicit-fk-column-ref mp :orders (mt/id :products :id))]}]
                put!    (fn [status]
                          (mt/user-http-request :rasta :put status (format "dashboard/%d" dash-id)
                                                {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4
                                                              :parameter_mappings mapping}]
                                                 :tabs      []}))]
            (is (= "You must have data permissions to add a parameter referencing this Field." (put! 403)))
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :products) :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :products) :perms/create-queries :query-builder)
            (is (=? [{:parameter_mappings [{:parameter_id "_ID_"
                                            :target ["dimension" ["field" (mt/id :products :id)
                                                                  {:source-field (mt/id :orders :product_id)}]]}]}]
                    (:dashcards (put! 200))))))))))

(deftest required-parameter-without-default-test
  (testing "PUT /api/dashboard/:id currently accepts a :required parameter with no :default (FE-only enforced)"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        (is (=? {:parameters [{:required true}]}
                (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id)
                                      {:parameters [{:name "Month" :slug "month" :id "a" :type :date/month-year :required true}]})))))))

(deftest remove-one-parameter-mapping-across-multiple-dashcards-test
  (testing "PUT /api/dashboard/:id selectively removes one parameter_id's mappings from multiple dashcards while preserving another"
    (let [mp         (mt/metadata-provider)
          p1-target  [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :name))))]
          p2-target  [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :price))))]]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "p1" :type :string/= :name "P1" :slug "p1"}
                                                                  {:id "p2" :type :string/= :name "P2" :slug "p2"}]}
                     :model/Card c1 {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/Card c2 {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/DashboardCard {dc1 :id} {:dashboard_id dash-id :card_id (:id c1)
                                                     :parameter_mappings [{:parameter_id "p1" :card_id (:id c1) :target p1-target}
                                                                          {:parameter_id "p2" :card_id (:id c1) :target p2-target}]}
                     :model/DashboardCard {dc2 :id} {:dashboard_id dash-id :card_id (:id c2)
                                                     :parameter_mappings [{:parameter_id "p1" :card_id (:id c2) :target p1-target}
                                                                          {:parameter_id "p2" :card_id (:id c2) :target p2-target}]}]
        (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                              {:dashcards [(assoc (dashboard-card/retrieve-dashboard-card dc1) :id dc1
                                                  :parameter_mappings [{:parameter_id "p2" :card_id (:id c1) :target p2-target}])
                                           (assoc (dashboard-card/retrieve-dashboard-card dc2) :id dc2
                                                  :parameter_mappings [{:parameter_id "p2" :card_id (:id c2) :target p2-target}])]
                               :tabs []})
        (is (every? #(= 1 (count %)) (t2/select-fn-vec :parameter_mappings :model/DashboardCard :dashboard_id dash-id)))))))

(deftest param-values-no-field-ids-unreadable-card-test
  (testing "a field-ref-only param mapped to a card the user cannot read is a 403"
    (let [mp        (mt/metadata-provider)
          target    [:dimension [:field "SOURCE" {:base-type :type/Text}]]
          no-perms  #(format "You do not have permissions to view Card %d." %)
          all-users (perms-group/all-users)]
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection private-coll {:name "Private native card collection"}
                       :model/Card {native-id :id} (assoc (qp.test-util/card-with-source-metadata-for-query
                                                           (lib/native-query mp "select * from people"))
                                                          :collection_id (:id private-coll))
                       :model/Collection dash-coll {:name "Readable dashboard collection"}
                       :model/Dashboard {dashboard-id :id}
                       {:collection_id (:id dash-coll)
                        :parameters    [{:name "User Source" :slug "user_source" :id "_US_" :type :string/=}]}
                       :model/DashboardCard _ {:dashboard_id dashboard-id
                                               :card_id      native-id
                                               :parameter_mappings [{:card_id      native-id
                                                                     :parameter_id "_US_"
                                                                     :target       target}]}]
          (perms/grant-collection-read-permissions! all-users dash-coll)
          (let [values-url (str "dashboard/" dashboard-id "/params/_US_/values")]
            (testing "read on the dashboard does not grant read on the mapped card"
              (is (= (no-perms native-id)
                     (mt/user-http-request :rasta :get 403 values-url))))
            (testing "the values come back once the user can read the mapped card"
              (perms/grant-collection-read-permissions! all-users private-coll)
              (is (= {:values          [["Affiliate"] ["Facebook"] ["Google"] ["Organic"] ["Twitter"]]
                      :has_more_values false}
                     (mt/user-http-request :rasta :get 200 values-url))))))))))

(deftest param-search-no-field-ids-test
  (testing "GET .../params/:param-key/search/:query for field-ref-only (nested-native) params currently returns the same unfiltered set as /values"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {native-id :id} (qp.test-util/card-with-source-metadata-for-query
                                                  (lib/native-query mp "select * from people"))
                     :model/Card {final-id :id} {:dataset_query (lib/query mp (lib.metadata/card mp native-id))}
                     :model/Dashboard {dashboard-id :id}
                     {:parameters [{:name "User Source" :slug "user_source" :id "_US_" :type :string/=}]}
                     :model/DashboardCard _ {:dashboard_id dashboard-id :card_id final-id
                                             :parameter_mappings [{:card_id final-id :parameter_id "_US_"
                                                                   :target [:dimension [:field "SOURCE" {:base-type :type/Text}]]}]}]
        (is (= {:values [["Affiliate"] ["Facebook"] ["Google"] ["Organic"] ["Twitter"]] :has_more_values false}
               (mt/user-http-request :rasta :get 200
                                     (str "dashboard/" dashboard-id "/params/_US_/search/Goog"))))))))

(deftest add-card-parameter-mapping-nested-name-ref-permissions-test
  (testing "PUT /api/dashboard/:id with a mapping targeting a nested/native card's field-name ref is exempt from data-permission checks"
    (let [mp (mt/metadata-provider)]
      (mt/with-no-data-perms-for-all-users!
        (mt/with-temp [:model/Dashboard {dash-id :id} {}
                       :model/Card {native-id :id} {:dataset_query (lib/native-query mp "select * from people")}
                       :model/Card {final-id :id} {:dataset_query (lib/query mp (lib.metadata/card mp native-id))}]
          (is (=? {:dashcards [{:card_id final-id}]}
                  (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dash-id)
                                        {:dashcards [{:id -1 :card_id final-id :row 0 :col 0 :size_x 4 :size_y 4
                                                      :parameter_mappings [{:card_id final-id :parameter_id "abc"
                                                                            :target [:dimension [:field "SOURCE" {:base-type :type/Text}]]}]}]
                                         :tabs []}))))))))

(deftest number-static-list-mixed-shape-values-and-search-test
  (mt/with-temp [:model/Dashboard {id :id}
                 {:parameters [{:name "Number" :slug "number" :id "_NUM_" :type :number/=
                                :values_source_type "static-list"
                                :values_source_config {:values [["10" "Ten"] ["20" "Twenty"] "30"]}}]}]
    (testing "GET /api/dashboard/:id/params/:param-key/values handles a static-list source with mixed labeled/bare entries"
      (is (= {:values [["10" "Ten"] ["20" "Twenty"] ["30"]] :has_more_values false}
             (mt/user-http-request :rasta :get 200 (chain-filter-values-url id "_NUM_")))))
    (testing "GET /api/dashboard/:id/params/:param-key/search/:query matches both labeled and unlabeled static-list entries"
      (is (= {:values [["10" "Ten"] ["20" "Twenty"]] :has_more_values false}
             (mt/user-http-request :rasta :get 200 (chain-filter-search-url id "_NUM_" "t")))))))

(deftest numeric-card-source-values-and-search-test
  (testing "GET /api/dashboard/:id/params/:param-key/values and /search/:query for a numeric card-source parameter"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                     :model/Dashboard {id :id}
                     {:parameters [{:name "Number" :slug "number" :id "_NUM_" :type :number/<=
                                    :values_query_type "list"
                                    :values_source_type "card"
                                    :values_source_config
                                    {:card_id     source-id
                                     :value_field (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :orders :id))))}}]}]
        (let [values (:values (mt/user-http-request :rasta :get 200 (format "dashboard/%d/params/_NUM_/values" id)))]
          (is (seq values))
          (is (every? #(= 1 (count %)) values)))
        (let [values (:values (mt/user-http-request :rasta :get 200 (format "dashboard/%d/params/_NUM_/search/225" id)))]
          (is (seq values))
          (is (every? (fn [[v]] (str/includes? (str v) "225")) values)
              "every result actually matches the search query")
          (is (not-any? #{[5]} values)
              "an unrelated id that doesn't contain the search query is excluded"))))))

(deftest param-value-remapping-internal-remap-test
  (testing "GET /api/dashboard/:id/params/:param-key/remapping works for human-readable-values (internal) remaps"
    (chain-filter-test/with-human-readable-values-remapping!
      (with-chain-filter-fixtures [{:keys [dashboard]}]
        (is (= [40 "Japanese"]
               (mt/user-http-request :rasta :get 200
                                     (format "dashboard/%d/params/_CATEGORY_ID_/remapping?value=40" (:id dashboard)))))))))

(deftest card-source-param-with-label-field-values-endpoint-test
  (testing "GET /api/dashboard/:id/params/:key/values returns [value label] pairs for a card-source param with label_field"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card native-card (qp.test-util/card-with-source-metadata-for-query
                                              (lib/native-query mp "select id, name from venues limit 5"))
                     :model/Dashboard dashboard
                     {:parameters [{:id "abc" :name "abc" :slug "abc" :type "category"
                                    :values_source_type "card"
                                    :values_source_config {:card_id     (:id native-card)
                                                           :value_field [:field "ID" {:base-type :type/Integer}]
                                                           :label_field [:field "NAME" {:base-type :type/Text}]}}]}]
        (let [{:keys [values]} (mt/user-http-request :rasta :get 200
                                                     (format "dashboard/%d/params/abc/values" (:id dashboard)))]
          (is (seq values))
          (is (every? (fn [[value label]] (and (int? value) (string? label))) values)))))))

(deftest chain-filter-template-tags-search-test
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query works for a native template-tag dimension param"
    (with-chain-filter-fixtures [{:keys [dashboard]}]
      (mt/let-url [url (chain-filter-search-url dashboard "_name_" "am")]
        (is (= {:values [["American"] ["Latin American"] ["Ramen"]] :has_more_values false}
               (chain-filter-test/take-n-values 3 (mt/user-http-request :rasta :get 200 url))))))))

(deftest can-filter-on-multi-database-params-test
  (testing "GET /api/dashboard/:id/params/:param-key/values merges/dedupes results across databases (#68998)"
    (let [orig-db-id             (mt/id)
          orig-category-field-id (mt/id :products :category)
          mp-orig                (lib.metadata.jvm/application-database-metadata-provider orig-db-id)
          card-a-query           (lib/query mp-orig (lib.metadata/table mp-orig (mt/id :products)))
          card-a-target          [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp-orig orig-category-field-id)))]]
      (mt/with-temp-copy-of-db
        (let [other-db-id              (mt/id)
              other-category-field-id  (mt/id :products :category)
              mp-other                 (lib.metadata.jvm/application-database-metadata-provider other-db-id)
              card-b-query             (lib/query mp-other (lib.metadata/table mp-other (mt/id :products)))
              card-b-target            [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp-other other-category-field-id)))]]
          (mt/with-temp
            [:model/Dashboard dashboard {:parameters [{:name "Category" :slug "category" :id "_CAT_" :type "category"}]}
             :model/Card card-a {:database_id orig-db-id :dataset_query card-a-query}
             :model/Card card-b {:database_id other-db-id :dataset_query card-b-query}
             :model/DashboardCard _ {:dashboard_id (:id dashboard) :card_id (:id card-a)
                                     :parameter_mappings [{:parameter_id "_CAT_" :card_id (:id card-a) :target card-a-target}]}
             :model/DashboardCard _ {:dashboard_id (:id dashboard) :card_id (:id card-b)
                                     :parameter_mappings [{:parameter_id "_CAT_" :card_id (:id card-b) :target card-b-target}]}]
            (is (= #{"Doohickey" "Gadget" "Gizmo" "Widget"}
                   (into #{} (map first) (:values (mt/user-http-request :rasta :get 200
                                                                        (chain-filter-values-url (:id dashboard) "_CAT_"))))))))))))

(deftest ^:parallel legacy-location-city-parameter-search-test
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query works for the legacy location/city parameter type"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:parameters [{:name "City" :slug "city" :id "_CITY_" :type "location/city"}]}
                     :model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :people)))}
                     :model/DashboardCard {} {:dashboard_id dashboard-id :card_id card-id
                                              :parameter_mappings [{:parameter_id "_CITY_" :card_id card-id
                                                                    :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :people :city))))]}]}]
        (is (=? {:values [["Flagstaff"]]}
                (mt/user-http-request :rasta :get 200 (chain-filter-search-url dashboard-id "_CITY_" "Flag"))))))))

(deftest chain-filter-search-unions-values-across-multiple-mapped-fields-test
  (testing "GET /api/dashboard/:id/params/:param-key/search/:query unions results across every mapped field, even with disjoint value domains"
    (let [mp             (mt/metadata-provider)
          people-target  [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :people :name))))]
          products-target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :products :category))))]]
      (mt/with-temp [:model/Dashboard dashboard {:parameters [{:id "abc" :type :string/= :name "abc" :slug "abc"}]}
                     :model/Card people-card {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :people)))}
                     :model/Card products-card {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}
                     :model/DashboardCard _ {:dashboard_id (:id dashboard) :card_id (:id people-card)
                                             :parameter_mappings [{:parameter_id "abc" :card_id (:id people-card) :target people-target}]}
                     :model/DashboardCard _ {:dashboard_id (:id dashboard) :card_id (:id products-card)
                                             :parameter_mappings [{:parameter_id "abc" :card_id (:id products-card) :target products-target}]}]
        (let [{:keys [values]} (mt/user-http-request :rasta :get 200
                                                     (format "dashboard/%d/params/abc/search/Ga" (:id dashboard)))]
          (is (some #(= % ["Gadget"]) values)))))))

(deftest stale-parameter-mapping-target-is-silently-ignored-test
  (testing "a stale parameter_mappings target (from a query edit) is silently ignored, not erroring"
    (let [mp       (mt/metadata-provider)
          cat-tag  (-> (lib/native-query mp "select count(*) from products where {{cat}}")
                       (lib/with-template-tags {"cat" {:id "_CAT_TAG_" :name "cat" :display-name "Cat" :type :dimension
                                                       :field-id  (mt/id :products :category)
                                                       :widget-type :string/=}}))]
      (mt/with-temp [:model/Card card {:dataset_query cat-tag}
                     :model/Dashboard dashboard {:parameters [{:id "p" :type :string/= :name "p" :slug "p"}]}
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)
                                                    :parameter_mappings [{:parameter_id "p" :card_id (:id card)
                                                                          :target [:dimension [:template-tag "cat"]]}]}]
        (mt/user-http-request :rasta :put 200 (str "card/" (:id card))
                              {:dataset_query (lib/native-query mp "select 1")})
        (is (= [[1]] (mt/rows (mt/user-http-request :rasta :post 202
                                                    (format "dashboard/%d/dashcard/%d/card/%d/query" (:id dashboard) (:id dashcard) (:id card))
                                                    {:parameters [{:id "p" :type :string/= :value ["Gadget"]}]}))))))))

(deftest put-dashboard-does-not-clean-orphaned-parameter-mappings-test
  (testing "PUT /api/dashboard/:id removing a parameter does not prune dashcard parameter_mappings that reference it (#17933)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard dashboard {:parameters [{:id "p" :type :string/= :name "p" :slug "p"}]}
                     :model/Card card {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)
                                                    :parameter_mappings [{:parameter_id "p" :card_id (:id card)
                                                                          :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :orders :total))))]}]}]
        (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id dashboard)) {:parameters []})
        (is (seq (t2/select-one-fn :parameter_mappings :model/DashboardCard :id (:id dashcard)))
            "backend does not clean up dashcard parameter_mappings that reference a removed parameter_id")))))

(deftest values-endpoint-does-not-gate-by-operator-type-test
  (testing "GET /api/dashboard/:id/params/:param-key/values has no operator-type gating once the widget is a dropdown"
    (with-chain-filter-fixtures [{:keys [dashboard param-keys]}]
      (mt/user-http-request :rasta :put 200 (str "dashboard/" (:id dashboard))
                            {:parameters (mapv (fn [p]
                                                 (cond-> p
                                                   (= (:id p) (:category-name param-keys))
                                                   (assoc :type :string/starts-with, :values_query_type "list")))
                                               (:parameters dashboard))})
      (is (seq (:values (mt/user-http-request :rasta :get 200
                                              (chain-filter-values-url (:id dashboard) (:category-name param-keys)))))))))

(deftest temporal-unit-param-rejects-invalid-unit-in-allowlist-test
  (testing "PUT /api/dashboard/:id rejects a temporal_units allow-list containing a non-unit string"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (mt/user-http-request :crowberto :put 400 (str "dashboard/" dashboard-id)
                            {:parameters [{:id "p" :type :temporal-unit :name "p" :slug "p" :temporal_units ["not-a-real-unit"]}]}))))

(deftest temporal-unit-param-mapping-to-text-template-tag-not-rejected-test
  (testing "PUT /api/dashboard/:id accepts a temporal-unit param mapped onto a non-dimension (text) template tag"
    (let [mp       (mt/metadata-provider)
          native-q (-> (lib/native-query mp "select count(*) from products where category = {{cat}}")
                       (lib/with-template-tags {"cat" {:id "_CAT_TAG_" :name "cat" :display-name "Cat" :type :text}}))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query native-q}
                     :model/Dashboard {dashboard-id :id} {:parameters [{:id "p" :type :temporal-unit :name "p" :slug "p"}]}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id :card_id card-id}]
        (is (=? [{:parameter_id "p"}]
                (:parameter_mappings
                 (first (:dashcards
                         (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dashboard-id)
                                               {:dashcards [{:id dashcard-id :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4
                                                             :parameter_mappings [{:parameter_id "p" :card_id card-id
                                                                                   :target [:dimension [:template-tag "cat"]]}]}]
                                                :tabs []}))))))))))

(deftest dashboard-mixed-permission-dashcards-query-isolation-test
  (testing "GET /api/dashboard/:id redacts an unreadable dashcard; querying it 403s while a sibling dashcard still succeeds"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Collection {accessible-coll-id :id} {}
                       :model/Collection {restricted-coll-id :id} {}
                       :model/Card {ok-card-id :id} {:collection_id accessible-coll-id
                                                     :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/Card {bad-card-id :id} {:collection_id restricted-coll-id
                                                      :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/Dashboard {dashboard-id :id} {:collection_id accessible-coll-id}
                       :model/DashboardCard {ok-dc-id :id} {:dashboard_id dashboard-id :card_id ok-card-id}
                       :model/DashboardCard {bad-dc-id :id} {:dashboard_id dashboard-id :card_id bad-card-id}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) accessible-coll-id)
          (let [dashcards (:dashcards (mt/user-http-request :rasta :get 200 (str "dashboard/" dashboard-id)))
                bad-dc    (m/find-first #(= (:id %) bad-dc-id) dashcards)]
            (is (=? {:id bad-card-id} (:card bad-dc)))
            (is (not (contains? (:card bad-dc) :dataset_query))))
          (mt/user-http-request :rasta :post 202 (dashboard-card-query-url dashboard-id ok-card-id ok-dc-id))
          (mt/user-http-request :rasta :post 403 (dashboard-card-query-url dashboard-id bad-card-id bad-dc-id)))))))

(deftest update-dashboard-creates-revision-test
  (testing "PUT /api/dashboard/:id updating name/description creates a Revision row"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Test Dashboard"}]
      (with-dashboards-in-writeable-collection! [dashboard-id]
        (let [before (t2/count :model/Revision :model_id dashboard-id :model "Dashboard")]
          (mt/user-http-request :rasta :put 200 (str "dashboard/" dashboard-id) {:name "Updated Name"})
          (is (= (inc before) (t2/count :model/Revision :model_id dashboard-id :model "Dashboard"))))))))

(deftest archive-unarchive-round-trip-preserves-collection-id-test
  (testing "PUT /api/dashboard/:id archived true/false round trip preserves the real collection_id"
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Dashboard {dashboard-id :id} {:collection_id collection-id}]
      (is (=? {:archived true :archived_directly true}
              (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived true})))
      (is (= collection-id (t2/select-one-fn :collection_id :model/Dashboard :id dashboard-id)))
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived false})
      (is (=? {:archived false :collection_id collection-id}
              (t2/select-one :model/Dashboard :id dashboard-id))))))

;; Subscription setup and listing go through these helpers, so the round trip below outlives a move of Dashboard
;; subscriptions off Pulse: swap the helpers, keep the assertions.
(defn- create-dashboard-subscription!
  [dashboard-id card-id dashcard-id recipient-id]
  (mt/user-http-request :crowberto :post 200 "pulse"
                        {:name         "Subscription"
                         :dashboard_id dashboard-id
                         :cards        [{:id card-id :include_csv false :include_xls false :dashboard_card_id dashcard-id}]
                         :channels     [{:enabled       true
                                         :channel_type  "email"
                                         :schedule_type "daily"
                                         :schedule_hour 12
                                         :schedule_day  nil
                                         :recipients    [{:id recipient-id}]}]}))

(defn- dashboard-subscriptions
  "The Dashboard's subscriptions, each as its card ids and its channels' type, schedule and recipients."
  [dashboard-id]
  (for [subscription (mt/user-http-request :crowberto :get 200 "pulse" :dashboard_id dashboard-id)]
    {:cards    (map :id (:cards subscription))
     :channels (for [channel (:channels subscription)]
                 {:channel_type  (:channel_type channel)
                  :schedule_type (:schedule_type channel)
                  :schedule_hour (:schedule_hour channel)
                  :recipients    (map :id (:recipients channel))})}))

(deftest trash-and-restore-dashboard-keeps-subscriptions-test
  (testing "trashing then restoring a Dashboard brings its subscriptions back unchanged"
    (mt/with-fake-inbox
      (mt/with-temp [:model/Collection    {collection-id :id} {}
                     :model/Card          {card-id :id}       {:collection_id collection-id}
                     :model/Dashboard     {dashboard-id :id}  {:collection_id collection-id}
                     :model/DashboardCard {dashcard-id :id}   {:dashboard_id dashboard-id :card_id card-id}]
        (mt/with-model-cleanup [:model/Pulse]
          (let [recipient-id          (mt/user->id :rasta)
                {subscription-id :id} (create-dashboard-subscription! dashboard-id card-id dashcard-id recipient-id)
                before                (dashboard-subscriptions dashboard-id)]
            (is (=? [{:cards [card-id] :channels [{:recipients [recipient-id]}]}]
                    before))
            (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived true})
            (testing "a trashed Dashboard lists no subscriptions"
              (is (empty? (dashboard-subscriptions dashboard-id))))
            (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived false})
            (is (= before (dashboard-subscriptions dashboard-id)))
            (testing "permanently deleting the Dashboard deletes its subscriptions"
              (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id) {:archived true})
              (mt/user-http-request :crowberto :delete 204 (str "dashboard/" dashboard-id))
              (mt/user-http-request :crowberto :get 404 (str "pulse/" subscription-id)))))))))

(deftest copy-dashboard-permission-model-test
  (testing "POST /api/dashboard/:id/copy needs only read-on-source + create-on-destination"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {src-id :id} {}
                     :model/Dashboard {dash-id :id} {:collection_id src-id}
                     :model/Collection {dest-id :id} {}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) src-id)
        (testing "read-only on source + create on personal collection succeeds"
          (let [personal-id (u/the-id (collection/user->personal-collection (mt/user->id :rasta)))]
            (is (= personal-id
                   (:collection_id (mt/user-http-request :rasta :post 200 (str "dashboard/" dash-id "/copy")
                                                         {:collection_id personal-id}))))))
        (testing "no create perms on destination collection is rejected"
          (mt/user-http-request :rasta :post 403 (str "dashboard/" dash-id "/copy") {:collection_id dest-id}))))))

(deftest dq-not-archived-while-other-dashcard-remains-test
  (testing "PUT /api/dashboard/:id removing one of two dashcards for the same Dashboard Question does not archive it"
    (mt/with-temp [:model/Dashboard d {}
                   :model/Card dq {:dashboard_id (:id d)}
                   :model/DashboardCard _dc1 {:dashboard_id (:id d) :card_id (:id dq)}
                   :model/DashboardCard dc2 {:dashboard_id (:id d) :card_id (:id dq)}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id d)) {:dashcards [dc2] :tabs []})
      (is (false? (t2/select-one-fn :archived :model/Card :id (:id dq))))
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id d)) {:dashcards [] :tabs []})
      (is (true? (t2/select-one-fn :archived :model/Card :id (:id dq)))))))

(deftest dq-used-only-as-series-is-not-archived-test
  (testing "PUT /api/dashboard/:id keeps a Dashboard Question used only as a series of a dashcard unarchived (#84708)"
    (mt/with-temp [:model/Dashboard d {}
                   :model/Card dq-a {:dashboard_id (:id d)}
                   :model/Card dq-b {:dashboard_id (:id d)}
                   :model/DashboardCard dc-a {:dashboard_id (:id d) :card_id (:id dq-a)}
                   :model/DashboardCardSeries _ {:dashboardcard_id (:id dc-a) :card_id (:id dq-b) :position 0}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id d))
                            {:dashcards [(assoc dc-a :series [{:id (:id dq-b)}])] :tabs []})
      (is (t2/exists? :model/DashboardCardSeries :card_id (:id dq-b)))
      (is (false? (t2/select-one-fn :archived :model/Card :id (:id dq-b)))))))

(deftest removing-one-dq-does-not-affect-sibling-dq-test
  (testing "PUT /api/dashboard/:id removing one Dashboard Question's dashcard leaves an unrelated Dashboard Question untouched"
    (mt/with-temp [:model/Dashboard d {}
                   :model/Card dq-a {:dashboard_id (:id d)} :model/Card dq-b {:dashboard_id (:id d)}
                   :model/DashboardCard _dc-a {:dashboard_id (:id d) :card_id (:id dq-a)}
                   :model/DashboardCard dc-b {:dashboard_id (:id d) :card_id (:id dq-b)}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id d)) {:dashcards [dc-b] :tabs []})
      (is (true? (t2/select-one-fn :archived :model/Card :id (:id dq-a))))
      (is (false? (t2/select-one-fn :archived :model/Card :id (:id dq-b)))))))

(deftest create-dashboard-blank-name-test
  (testing "POST /api/dashboard with a whitespace-only name is rejected (#63176)"
    (is (contains? (:errors (mt/user-http-request :rasta :post 400 "dashboard" {:name " "}))
                   :name))))

(deftest move-dashcard-between-tabs-without-card-read-perms-test
  (testing "PUT /api/dashboard/:id moving a dashcard between tabs needs only dashboard write, not card read"
    (mt/with-temp [:model/Collection {no-access-id :id} {}
                   :model/Card {card-id :id} {:collection_id no-access-id}
                   :model/Dashboard {dash-id :id} {}
                   :model/DashboardTab {t1-id :id} {:dashboard_id dash-id :name "Tab 1" :position 0}
                   :model/DashboardTab {t2-id :id} {:dashboard_id dash-id :name "Tab 2" :position 1}
                   :model/DashboardCard {dc-id :id} {:dashboard_id dash-id :card_id card-id :dashboard_tab_id t1-id}]
      (with-dashboards-in-writeable-collection! [dash-id]
        (is (=? [{:dashboard_tab_id t2-id}]
                (:dashcards
                 (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id)
                                       {:tabs [{:id t1-id :name "Tab 1"} {:id t2-id :name "Tab 2"}]
                                        :dashcards [{:id dc-id :dashboard_tab_id t2-id :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]}))))))))

(deftest add-text-tag-parameter-mapping-test
  (testing "PUT /api/dashboard/:id creates a virtual dashcard with a :text-tag parameter mapping (#11927)"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "_a" :slug "a" :name "a" :type :string/contains}]}]
      (is (=? [{:parameter_mappings [{:target ["text-tag" "foo"]}]}]
              (:dashcards
               (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id)
                                     {:tabs [] :dashcards [{:id -1 :row 0 :col 0 :size_x 4 :size_y 4 :card_id nil
                                                            :visualization_settings {:virtual_card {:display "text"} :text "{{foo}}"}
                                                            :parameter_mappings [{:parameter_id "_a" :target [:text-tag "foo"]}]}]})))))))

(deftest update-text-tag-mapping-shared-across-dashcards-test
  (testing "PUT /api/dashboard/:id updates an existing :text-tag mapping shared by two virtual dashcards"
    (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "_a" :slug "a" :name "a" :type :string/contains}]}]
      (let [mk       (fn [id] {:id id :row 0 :col 0 :size_x 4 :size_y 4 :card_id nil
                               :visualization_settings {:virtual_card {:display "text"} :text "{{foo}}"}
                               :parameter_mappings [{:parameter_id "_a" :target [:text-tag "foo"]}]})
            resp     (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id) {:tabs [] :dashcards [(mk -1) (mk -2)]})
            updated  (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id)
                                           {:tabs [] :dashcards (mapv #(assoc % :parameter_mappings [{:parameter_id "_a" :target [:text-tag "bar"]}])
                                                                      (:dashcards resp))})]
        (is (every? #(= [{:parameter_id "_a" :target ["text-tag" "bar"]}] (:parameter_mappings %))
                    (:dashcards updated)))))))

(deftest update-cards-parameter-mapping-joined-field-test
  (testing "PUT /api/dashboard/:id persists parameter_mappings targeting a joined (source-field) column"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                     :model/DashboardCard {dc-id :id} {:dashboard_id dash-id :card_id card-id}]
        (let [target [:dimension (implicit-fk-column-ref mp :orders (mt/id :products :category))]]
          (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dash-id)
                                {:dashcards [{:id dc-id :card_id card-id :size_x 4 :size_y 4 :row 0 :col 0
                                              :parameter_mappings [{:parameter_id "abc" :card_id card-id :target target}]}]
                                 :tabs []})
          (is (=? [{:target target}]
                  (t2/select-one-fn :parameter_mappings :model/DashboardCard :id dc-id))))))))

(deftest update-card-id-preserves-mismatched-stale-parameter-mappings-test
  (testing "PUT /api/dashboard/:id changing a dashcard's card_id does not validate/prune stale parameter_mappings"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card {c1-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/Card {c2-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :checkins)))}
                     :model/DashboardCard {dc-id :id}
                     {:dashboard_id dash-id :card_id c1-id
                      :parameter_mappings [{:parameter_id "abc"
                                            :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :category_id))))]}]}]
        (let [stale [{:parameter_id "abc"
                      :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :category_id))))]}]]
          (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dash-id)
                                {:dashcards [{:id dc-id :card_id c2-id :parameter_mappings stale :row 0 :col 0 :size_x 4 :size_y 4}] :tabs []})
          (is (= stale (t2/select-one-fn :parameter_mappings :model/DashboardCard :id dc-id))))))))

(deftest duplicate-dashcard-same-card-and-mappings-test
  (testing "PUT /api/dashboard/:id allows two dashcards sharing card_id and identical parameter_mappings"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "cat" :name "Category" :type :string/= :slug "cat"}]}
                     :model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/DashboardCard {dc-id :id}
                     {:dashboard_id dash-id :card_id card-id
                      :parameter_mappings [{:parameter_id "cat" :card_id card-id
                                            :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :category_id))))]}]}]
        (let [orig (select-keys (t2/select-one :model/DashboardCard :id dc-id) [:id :card_id :row :col :size_x :size_y :parameter_mappings])
              resp (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dash-id)
                                         {:dashcards [orig (-> orig (dissoc :id) (assoc :id -1 :row 10))] :tabs []})]
          (is (= 2 (count (:dashcards resp)))))))))

(deftest duplicate-tab-with-mapped-dashcard-test
  (testing "PUT /api/dashboard/:id resolves a new tab (negative id) together with a new mapped dashcard in one request"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {:parameters [{:id "cat" :name "Category" :type :string/= :slug "cat"}]}
                     :model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                     :model/DashboardTab {tab-id :id} {:dashboard_id dash-id :name "Tab 1" :position 0}]
        (let [resp (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" dash-id)
                                         {:tabs [{:id tab-id :name "Tab 1"} {:id -1 :name "Tab 1 - Duplicate"}]
                                          :dashcards [{:id -1 :dashboard_tab_id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4
                                                       :parameter_mappings [{:parameter_id "cat" :card_id card-id
                                                                             :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref (lib.metadata/field mp (mt/id :venues :category_id))))]}]}]})]
          (is (seq (-> resp :dashcards first :parameter_mappings))))))))

(deftest visualizer-dashcard-series-and-settings-round-trip-test
  (testing "PUT /api/dashboard/:id persists a new DashboardCardSeries and visualizer columnValuesMapping blob together"
    (mt/with-temp [:model/Dashboard {d-id :id} {}
                   :model/Card {c1-id :id} {} :model/Card {c2-id :id} {}
                   :model/DashboardCard {dc-id :id} {:dashboard_id d-id :card_id c1-id}]
      (let [resp (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" d-id)
                                       {:dashcards [{:id dc-id :card_id c1-id :series [{:id c2-id}]
                                                     :visualization_settings {:visualization {:columnValuesMapping {:COLUMN_1 [{:sourceId (str "card:" c2-id)}]}
                                                                                              :settings {}}}
                                                     :row 0 :col 0 :size_x 4 :size_y 4}]
                                        :tabs []})]
        (is (=? [{:id c2-id}] (-> resp :dashcards first :series)))))))

(deftest visualizer-multi-source-entity-id-resolution-test
  (testing "PUT /api/dashboard/:id resolves >2 dataset columnValuesMapping entity ids on the subsequent GET"
    (mt/with-temp [:model/Dashboard {d-id :id} {}
                   :model/Card {a-id :id} {} :model/Card b {} :model/Card c {}]
      (let [resp (mt/user-http-request :crowberto :put 200 (format "dashboard/%d" d-id)
                                       {:dashcards [{:id -1 :card_id a-id :row 0 :col 0 :size_x 4 :size_y 4
                                                     :visualization_settings
                                                     {:visualization {:columnValuesMapping
                                                                      {:COLUMN_1 [{:sourceId (str "card:" (:entity_id b))}
                                                                                  {:sourceId (str "card:" (:entity_id c))}]}}}}]
                                        :tabs []})]
        (is (=? [{:sourceId (str "card:" (:id b))} {:sourceId (str "card:" (:id c))}]
                (get-in (first (:dashcards resp)) [:visualization_settings :visualization :columnValuesMapping :COLUMN_1])))))))

(deftest cant-archive-dashboard-without-collection-write-perms-test
  (testing "PUT /api/dashboard/:id {:archived true} requires collection write perms"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
        (mt/user-http-request :rasta :put 403 (str "dashboard/" dashboard-id) {:archived true})))))

(deftest restore-dashboard-trashed-with-collection-test
  (mt/with-temp [:model/Collection {collection-id :id} {}
                 :model/Dashboard {dashboard-id :id} {:collection_id collection-id}]
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
    (let [dashboard-url (str "dashboard/" dashboard-id)]
      (mt/user-http-request :rasta :put 200 (str "collection/" collection-id) {:archived true})
      (is (=? {:archived true :archived_directly false :can_restore false}
              (mt/user-http-request :rasta :get 200 dashboard-url)))
      (is (=? {:errors {:collection_id "archived Collection"}}
              (mt/user-http-request :rasta :put 400 dashboard-url {:archived false})))
      (is (true? (:archived (mt/user-http-request :rasta :get 200 dashboard-url)))))))

(deftest restore-dashboard-to-same-trashed-collection-test
  (mt/with-temp [:model/Collection {collection-id :id} {}
                 :model/Dashboard {dashboard-id :id} {:collection_id collection-id}]
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
    (let [dashboard-url (str "dashboard/" dashboard-id)]
      (mt/user-http-request :rasta :put 200 (str "collection/" collection-id) {:archived true})
      (is (=? {:errors {:collection_id "archived Collection"}}
              (mt/user-http-request :rasta :put 400 dashboard-url {:archived false :collection_id collection-id})))
      (is (true? (:archived (mt/user-http-request :rasta :get 200 dashboard-url)))))))

(deftest restore-dashboard-to-live-collection-test
  (mt/with-temp [:model/Collection {source-id :id} {}
                 :model/Collection {destination-id :id} {}
                 :model/Dashboard {dashboard-id :id} {:collection_id source-id}]
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) source-id)
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) destination-id)
    (let [dashboard-url (str "dashboard/" dashboard-id)]
      (mt/user-http-request :rasta :put 200 (str "collection/" source-id) {:archived true})
      (mt/user-http-request :rasta :put 200 dashboard-url {:archived false :collection_id destination-id})
      (is (=? {:archived false :collection_id destination-id}
              (mt/user-http-request :rasta :get 200 dashboard-url))))))

(deftest restore-dashboard-to-root-collection-test
  (mt/with-temp [:model/Collection {collection-id :id} {}
                 :model/Dashboard {dashboard-id :id} {:collection_id collection-id}]
    (let [dashboard-url (str "dashboard/" dashboard-id)]
      (mt/user-http-request :crowberto :put 200 (str "collection/" collection-id) {:archived true})
      (mt/user-http-request :crowberto :put 200 dashboard-url {:archived false :collection_id nil})
      (is (=? {:archived false :collection_id nil}
              (mt/user-http-request :crowberto :get 200 dashboard-url))))))

(deftest move-archived-dashboard-to-collection-unarchives-test
  (testing "PUT /api/dashboard/:id moving an archived dashboard into a regular collection unarchives it"
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Dashboard {dashboard-id :id} {:archived true}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                            {:collection_id collection-id :archived false})
      (is (=? {:archived false :collection_id collection-id}
              (t2/select-one :model/Dashboard :id dashboard-id))))))

(deftest restore-dashboard-and-save-dashcards-test
  (testing "PUT /api/dashboard/:id with `:archived false` and `:dashcards` restores the dashboard and saves the cards (BOT-2578)"
    (mt/with-temp [:model/Card      {card-id :id}      {}
                   :model/Dashboard {dashboard-id :id} {:archived true}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                            {:archived  false
                             :dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]
                             :tabs      []})
      (is (=? {:archived  false
               :dashcards [{:card_id card-id}]}
              (-> (t2/select-one :model/Dashboard :id dashboard-id)
                  (t2/hydrate :dashcards)))))))

(deftest save-dashcards-on-trashed-dashboard-without-restoring-test
  (testing "PUT /api/dashboard/:id with `:dashcards` on an archived dashboard still fails as archived"
    (mt/with-temp [:model/Card      {card-id :id}      {}
                   :model/Dashboard {dashboard-id :id} {:archived true}]
      (is (=? {:error_code "archived"}
              (mt/user-http-request :crowberto :put 404 (str "dashboard/" dashboard-id)
                                    {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]
                                     :tabs      []}))))))

(deftest two-temporal-unit-params-same-field-different-breakouts-test
  (testing "dashboard/public/embed persistence for two parameter_mappings on the same field, disambiguated by :temporal-unit (#46536, #46776)"
    (let [mp         (mt/metadata-provider)
          created-at (lib.metadata/field mp (mt/id :orders :created_at))
          year-ref   (lib.convert/->legacy-MBQL-ref (lib/ref (lib/with-temporal-bucket created-at :year)))
          month-ref  (lib.convert/->legacy-MBQL-ref (lib/ref (lib/with-temporal-bucket created-at :month)))
          query      (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket created-at :year))
                         (lib/breakout (lib/with-temporal-bucket created-at :month)))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}
                     :model/Dashboard {dashboard-id :id}
                     {:parameters [{:name "Unit1" :slug "unit1" :id "u1" :type :temporal-unit}
                                   {:name "Unit2" :slug "unit2" :id "u2" :type :temporal-unit}]}
                     :model/DashboardCard {dashcard-id :id}
                     {:card_id card-id :dashboard_id dashboard-id
                      :parameter_mappings [{:parameter_id "u1" :card_id card-id :target [:dimension year-ref]}
                                           {:parameter_id "u2" :card_id card-id :target [:dimension month-ref]}]}]
        (let [cols (->> (mt/user-http-request :crowberto :post 202
                                              (format "dashboard/%d/dashcard/%d/card/%d/query" dashboard-id dashcard-id card-id)
                                              {:parameters [{:id "u1" :type "temporal-unit" :value "quarter"}
                                                            {:id "u2" :type "temporal-unit" :value "week"}]})
                        :data :cols
                        (map :display_name))]
          (is (some #(= % "Created At: Quarter") cols))
          (is (some #(= % "Created At: Week") cols)))))))

(deftest fetch-dashboard-with-nested-source-card-in-restricted-collection-test
  (testing "GET /api/dashboard/:id does not require collection-read on a card's *nested* source reference"
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Collection {readable-coll :id} {}
                       :model/Collection {restricted-coll :id} {}
                       :model/Card {model-id :id} {:type :model :collection_id restricted-coll
                                                   :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                       :model/Card {metric-id :id} {:type :metric :collection_id readable-coll
                                                    :dataset_query (-> (lib/query mp (lib.metadata/card mp model-id))
                                                                       (lib/aggregate (lib/count)))}
                       :model/Dashboard {dash-id :id} {:collection_id readable-coll}
                       :model/DashboardCard _ {:dashboard_id dash-id :card_id metric-id}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) readable-coll)
          (is (=? {:dashcards [{:card {:id metric-id}}]}
                  (mt/user-http-request :rasta :get 200 (format "dashboard/%d" dash-id)))))))))

(deftest dashcard-includes-card-collection-authority-level-test
  (testing "GET /api/dashboard/:id dashcards carry collection_authority_level from their own card's collection"
    (mt/with-temp [:model/Collection {official-coll :id} {:authority_level "official"}
                   :model/Dashboard  {dashboard-id :id}  {}
                   :model/Card       {card-id :id}       {:collection_id official-coll}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
      (is (= ["official"]
             (map :collection_authority_level
                  (:dashcards (mt/user-http-request :crowberto :get 200 (str "dashboard/" dashboard-id)))))))))

(deftest dashboard-card-query-export-format-no-self-service-test
  (testing "metabase#20868: CSV export works for a GUI card with a dimension param and no create-queries perms"
    (mt/test-helpers-set-global-values!
      (mt/with-temp-copy-of-db
        (with-chain-filter-fixtures [{{dashboard-id :id} :dashboard {card-id :id} :card {dashcard-id :id} :dashcard}]
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
            (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
            (is (some? (mt/user-real-request :rasta :post 200
                                             (format "%s/csv" (dashboard-card-query-url dashboard-id card-id dashcard-id))
                                             {:request-options {:as :byte-array}}
                                             {:parameters [{:id "_PRICE_" :value 4}]})))))))))

(deftest non-admin-can-read-existing-public-dashboard-link-test
  (testing "GET /api/dashboard/:id exposes public_uuid to non-admin viewers for an already-shared dashboard"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Dashboard dashboard {:public_uuid (str (random-uuid))
                                                 :made_public_by_id (mt/user->id :crowberto)}]
        (with-dashboards-in-readable-collection! [dashboard]
          (is (= (str (:public_uuid dashboard))
                 (:public_uuid (mt/user-http-request :rasta :get 200 (str "dashboard/" (u/the-id dashboard)))))))))))

(deftest update-embedding-type-to-guest-embed-and-static-legacy-test
  (testing "PUT /api/dashboard/:id sets/echoes/persists embedding_type for guest-embed and static-legacy"
    (mt/with-temporary-setting-values [enable-embedding-modular true]
      (mt/with-temp [:model/Dashboard dashboard {}]
        (doseq [embedding-type ["guest-embed" "static-legacy"]]
          (let [resp (mt/user-http-request :crowberto :put 200 (str "dashboard/" (u/the-id dashboard))
                                           {:enable_embedding true :embedding_type embedding-type})]
            (is (=? {:enable_embedding true :embedding_type embedding-type} resp))
            (is (= embedding-type (t2/select-one-fn :embedding_type :model/Dashboard :id (u/the-id dashboard)))))))
      (testing "embedding_params persists alongside embedding_type guest-embed (EMB-1884)"
        (mt/with-temp [:model/Dashboard dashboard {}]
          (let [resp (mt/user-http-request :crowberto :put 200 (str "dashboard/" (u/the-id dashboard))
                                           {:enable_embedding true :embedding_type "guest-embed"
                                            :embedding_params {:downloads "enabled"}})]
            (is (=? {:embedding_type "guest-embed" :embedding_params {:downloads "enabled"}} resp))))))))

(deftest dashcard-action-execution-additional-types-test
  (testing "implicit actions correctly coerce/persist additional column types, including on MySQL"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (let [types [{:field-name "adate" :base-type :type/Date ::good "2020-02-02"}
                   {:field-name "adecimal" :base-type :type/Decimal ::good 3.14}
                   {:field-name "abigint" :base-type :type/BigInteger ::good 9000000000}]]
        (mt/with-temp-test-data
          [["types"
            (map #(dissoc % ::good) types)
            [[nil nil nil]]]]
          (mt/with-actions-enabled
            (mt/with-actions [{card-id :id} {:type :model :dataset_query (mt/mbql-query types)}
                              {:keys [action-id]} {:type :implicit :kind "row/create"}]
              (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                             :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                     :action_id action-id
                                                                     :card_id card-id}]
                (doseq [{:keys [field-name base-type] value ::good} types]
                  (testing (str "Attempting to implicitly insert " field-name)
                    (let [created-row (-> (mt/user-http-request :crowberto :post 200
                                                                (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)
                                                                {:parameters {field-name value}})
                                          :created-row
                                          (update-keys (comp keyword u/lower-case-en name)))
                          actual (get created-row (keyword field-name))]
                      (is (condp = base-type
                            ;; some drivers return the date with a (midnight) time component attached, so only
                            ;; compare the date portion
                            :type/Date (str/starts-with? (str actual) value)
                            ;; this DECIMAL column has no explicit scale, so per the SQL standard it's
                            ;; driver-dependent whether it's cast/rounded to a whole number (scale 0, e.g.
                            ;; MySQL) or persisted at full precision (e.g. Postgres NUMERIC) -- accept either
                            ;; driver-faithful outcome
                            :type/Decimal (or (== (Math/round (double value)) actual)
                                              (< (Math/abs (- (double value) (double actual))) 1e-6))
                            (== value actual))
                          (format "%s was persisted with the correct coerced value (expected %s, got %s)"
                                  field-name (pr-str value) (pr-str actual))))))))))))))

(deftest dashcard-query-action-optional-hidden-param-test
  (testing "a query action's optional/hidden template-tag parameter can be omitted, and is not a valid explicit destination"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions)
      (mt/with-actions-test-data-and-actions-enabled
        (let [mp (mt/metadata-provider)
              dataset-query (-> (lib/native-query mp "UPDATE categories SET name = {{name}} WHERE id = {{id}} [[AND name = {{old_name}}]]")
                                (lib/with-template-tags
                                  {"id"       {:name "id" :display-name "ID" :type :number :required true}
                                   "name"     {:name "name" :display-name "Name" :type :text :required true}
                                   "old_name" {:name "old_name" :display-name "Old Name" :type :text :required false}}))]
          (mt/with-actions [{:keys [action-id model-id]}
                            {:dataset_query dataset-query
                             :parameters [{:id "id" :slug "id" :type "number" :target [:variable [:template-tag "id"]]}
                                          {:id "name" :slug "name" :type "text" :target [:variable [:template-tag "name"]]}
                                          {:id "old_name" :slug "old_name" :type "text" :required false :target [:variable [:template-tag "old_name"]]}]
                             :visualization_settings {:fields {"old_name" {:id "old_name" :hidden true :required false}}}}]
            (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                           :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                   :action_id action-id
                                                                   :card_id model-id}]
              (let [execute-path (format "dashboard/%s/dashcard/%s/execute" dashboard-id dashcard-id)]
                (testing "runs successfully when the hidden/optional parameter is omitted"
                  (is (partial= {:rows-affected 1}
                                (mt/user-http-request :crowberto :post 200 execute-path
                                                      {:parameters {"id" 1 "name" "Store"}}))))
                (testing "explicitly supplying the hidden parameter is rejected as an unrecognized destination"
                  (is (=? {:message #"(?i).*No destination parameter found.*"}
                          (mt/user-http-request :crowberto :post 400 execute-path
                                                {:parameters {"id" 1 "name" "Store" "old_name" "Shop"}}))))))))))))

(deftest copy-dashboard-records-one-revision-and-one-audit-row-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Card {card-id :id} {:name "C1" :dataset_query (mt/mbql-query venues)}
                   :model/Dashboard {dashboard-id :id} {:name "Original"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id}]
      (mt/with-model-cleanup [:model/Dashboard :model/Card]
        (doseq [deep? [false true]]
          (testing (str (if deep? "deep" "shallow") " copy")
            (let [audit-before (or (t2/select-one-fn :id :model/AuditLog {:order-by [[:id :desc]]}) 0)
                  copy-id      (:id (mt/user-http-request :crowberto :post 200 (str "dashboard/" dashboard-id "/copy")
                                                          {:name (str "Copy " deep?) :is_deep_copy deep?}))
                  topics       (map :topic (t2/select :model/AuditLog :id [:> audit-before] {:order-by [[:id :asc]]}))]
              (is (=? [{:is_creation true :object {:cards [{}]}}]
                      (t2/select :model/Revision :model "Dashboard" :model_id copy-id)))
              (is (= 1 (count (filter #{:dashboard-create} topics))))
              (is (empty? (filter #{:dashboard-add-cards} topics))))))))))

(deftest replace-dashcards-statement-count-test
  (testing "PUT /api/dashboard/:id replacing its dashcards takes as many statements for many new dashcards as for few"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
      (mt/with-model-cleanup [:model/Card :model/DashboardCard]
        (let [replace! (fn [n]
                         (let [card-ids (mapv (fn [i]
                                                (t2/insert-returning-pk! :model/Card
                                                                         (merge (mt/with-temp-defaults :model/Card)
                                                                                {:name (str "replacing " i)})))
                                              (range n))]
                           (t2/with-call-count [call-count]
                             (mt/user-http-request :crowberto :put 200 (str "dashboard/" dashboard-id)
                                                   {:dashcards (map-indexed (fn [k card-id]
                                                                              {:id (- (inc k)) :card_id card-id :row k :col 0 :size_x 4 :size_y 4})
                                                                            card-ids)})
                             (call-count))))]
          (replace! 1)
          (is (= (replace! 2) (replace! 6))))))))
