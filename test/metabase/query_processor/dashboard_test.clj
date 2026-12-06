(ns metabase.query-processor.dashboard-test
  "There are more e2e tests in [[metabase.dashboards-rest.api-test]]."
  {:clj-kondo/config '{:linters {:discouraged-var {metabase.test/with-temp           {:level :off}
                                                   toucan2.tools.with-temp/with-temp {:level :off}}
                                 :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.dashboard-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.dashboards-rest.api-test :as api.dashboard-test]
   [metabase.driver.common :as driver.common]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.query-processor.card-test :as qp.card-test]
   [metabase.query-processor.dashboard :as qp.dashboard]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.users.models.user-parameter-value :as user-parameter-value]
   [toucan2.core :as t2]))

(defn- run-query-for-dashcard [dashboard-id card-id dashcard-id & options]
  ;; TODO -- we shouldn't do the perms checks if there is no current User context. It seems like API-level perms check
  ;; stuff doesn't belong in the Dashboard QP namespace
  (mt/as-admin
    (apply qp.dashboard/process-query-for-dashcard
           :dashboard (t2/select-one :model/Dashboard :id dashboard-id)
           :card      (t2/select-one :model/Card :id card-id)
           :dashcard  (t2/select-one :model/DashboardCard :id dashcard-id)
           :make-run     (constantly
                          (fn run [query info]
                            (qp/process-query (assoc query :info info))))
           options)))

(defn- resolve-params-for-query
  ([dashboard-id card-id dashcard-id params]
   (resolve-params-for-query dashboard-id card-id dashcard-id params true))
  ([dashboard-id card-id dashcard-id params save-last-used?]
   (#'qp.dashboard/resolve-params-for-query (t2/select-one :model/Dashboard :id dashboard-id)
                                            (t2/select-one :model/DashboardCard :id dashcard-id)
                                            card-id
                                            params
                                            save-last-used?)))

(defn- count-of-orders-by-created-at-query []
  (let [mp         (mt/metadata-provider)
        orders     (lib.metadata/table mp (mt/id :orders))
        created-at (lib.metadata/field mp (mt/id :orders :created_at))]
    (-> (lib/query mp orders)
        (lib/aggregate (lib/count))
        (lib/breakout (lib/with-temporal-bucket created-at :month)))))

(defn- set-default-metric-dimension! [metric-id display-name]
  (metrics/sync-dimensions! :metadata/metric [metric-id])
  (let [metric    (t2/select-one :model/Card :id metric-id)
        dimension (some #(when (= display-name (:display-name %)) %) (:dimensions metric))
        dimensions (mapv #(if (= (:id dimension) (:id %))
                            (assoc % :default true)
                            (dissoc % :default))
                         (:dimensions metric))]
    (is (some? dimension) (str "Missing metric dimension " display-name))
    (when dimension
      (t2/update! :model/Card :id metric-id {:dimensions dimensions}))))

(defn- default-metric-dimension [metric]
  (let [provider (lib-metric/metadata-provider)]
    (#'qp.dashboard/default-metric-dimension
     provider
     (lib/query provider (:dataset_query metric))
     metric)))

(deftest ^:parallel resolve-parameters-validation-test
  (api.dashboard-test/with-chain-filter-fixtures [{{dashboard-id :id} :dashboard
                                                   {card-id :id}      :card
                                                   {dashcard-id :id}  :dashcard}]
    (letfn [(resolve-params [params]
              (resolve-params-for-query dashboard-id card-id dashcard-id params))]
      (testing "Valid parameters"
        (is (= [{:type   :category
                 :id     "_PRICE_"
                 :value  4
                 :target [:dimension [:field (mt/id :venues :price) nil]]}]
               (resolve-params [{:id "_PRICE_", :value 4}]))))
      (testing "Should error if parameter doesn't exist"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Dashboard does not have a parameter with ID \"_THIS_PARAMETER_DOES_NOT_EXIST_\".*"
             (resolve-params [{:id "_THIS_PARAMETER_DOES_NOT_EXIST_", :value 3}]))))
      (testing "Should error if parameter is of a different type"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Invalid parameter value type :number/!= for parameter \"_PRICE_\".*"
             (resolve-params [{:id "_PRICE_", :value 4, :type :number/!=}])))))))

(deftest unknown-parameters-are-not-stored-test
  (testing "request parameters the dashboard does not have never reach the last-used-parameter store (their ids are
            unbounded, and `user_parameter_value.parameter_id` is varchar(36); one rejected row would discard the whole
            batch of every user's saved parameters)"
    (api.dashboard-test/with-chain-filter-fixtures [{{dashboard-id :id} :dashboard
                                                     {card-id :id}      :card
                                                     {dashcard-id :id}  :dashcard}]
      (let [stored (atom [])]
        (mt/with-dynamic-fn-redefs [user-parameter-value/store! (fn [_user-id _dashboard-id params] (swap! stored into params))]
          (mt/with-current-user (mt/user->id :rasta)
            (testing "an unknown id is rejected without being stored"
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Dashboard does not have a parameter with ID"
                   (resolve-params-for-query dashboard-id card-id dashcard-id
                                             [{:id "_PRICE_", :value 4}
                                              {:id (apply str (repeat 40 "z")), :value 3}])))
              (is (empty? (filter #(= (apply str (repeat 40 "z")) (:id %)) @stored))))
            (testing "known ids are still stored"
              (reset! stored [])
              (resolve-params-for-query dashboard-id card-id dashcard-id [{:id "_PRICE_", :value 4}])
              (is (= ["_PRICE_"] (map :id @stored))))))))))

(deftest save-last-used-parameters-opt-out-test
  (testing "parameters resolved with saving off still resolve, and aren't stored as the user's last-used values"
    (api.dashboard-test/with-chain-filter-fixtures [{{dashboard-id :id} :dashboard
                                                     {card-id :id}      :card
                                                     {dashcard-id :id}  :dashcard}]
      (let [stored  (atom [])
            resolve #(resolve-params-for-query dashboard-id card-id dashcard-id [{:id "_PRICE_", :value 4}] %)]
        (mt/with-dynamic-fn-redefs [user-parameter-value/store! (fn [_user-id _dashboard-id params]
                                                                  (swap! stored into params))]
          (mt/with-current-user (mt/user->id :rasta)
            (is (= (resolve true) (resolve false)))
            (testing "only the resolution with saving on stored its value"
              (is (= ["_PRICE_"] (map :id @stored))))))))))

(deftest ^:parallel resolve-parameters-validation-test-2
  (testing "Resolves new operator type arguments without error (#25031)"
    (mt/dataset test-data
      (let [query (mt/native-query {:query         "select COUNT(*) from \"ORDERS\" where true [[AND quantity={{qty_locked}}]]"
                                    :template-tags {"qty_locked"
                                                    {:id           "_query_id_"
                                                     :name         "qty_locked"
                                                     :display-name "quantity locked"
                                                     :type         :number
                                                     :default      nil}}})]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}
                       :model/Dashboard {dashboard-id :id} {:parameters [{:name "param"
                                                                          :slug "param"
                                                                          :id   "_dash_id_"
                                                                          :type :number/=}]}
                       :model/DashboardCard {dashcard-id :id} {:parameter_mappings [{:parameter_id "_dash_id_"
                                                                                     :card_id card-id
                                                                                     :target [:variable [:template-tag "qty_locked"]]}]
                                                               :card_id card-id
                                                               :visualization_settings {}
                                                               :dashboard_id dashboard-id}]
          (let [params [{:id "_dash_id_" :value 4}]]
            (is (= [{:id "_dash_id_"
                     :type :number/=
                     :value [4]
                     :target [:variable [:template-tag "qty_locked"]]}]
                   (resolve-params-for-query dashboard-id card-id dashcard-id params)))
            ;; test the full query with two different values to ensure it is actually used
            (is (= [[2391]]
                   (mt/rows
                    (run-query-for-dashcard dashboard-id card-id dashcard-id
                                            {:parameters params}))))
            (is (= [[2738]]
                   (mt/rows
                    (run-query-for-dashcard dashboard-id card-id dashcard-id
                                            {:parameters (assoc-in params [0 :value] 3)}))))))))))

(deftest card-and-dashcard-id-validation-test
  (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:parameters []}
                 :model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                 :model/Card          {card-id-2 :id} {:dataset_query (mt/mbql-query venues)}
                 :model/Card          {card-id-3 :id} {:dataset_query (mt/mbql-query venues)}
                 :model/DashboardCard {dashcard-id-1 :id} {:card_id card-id-1 :dashboard_id dashboard-id}
                 :model/DashboardCard {dashcard-id-2 :id} {:card_id card-id-2 :dashboard_id dashboard-id}
                 :model/DashboardCard {dashcard-id-3 :id} {:card_id card-id-3 :dashboard_id dashboard-id}
                 :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id-3 :card_id card-id-3}]
    (testing "Sanity check that a valid combination card, dashcard and dashboard IDs executes successfully"
      (is (= 100 (count (mt/rows (run-query-for-dashcard dashboard-id card-id-1 dashcard-id-1))))))
    (testing "A 404 error should be thrown if the card-id is not valid for the dashboard"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Not found"
                            (run-query-for-dashcard dashboard-id (* card-id-1 2) dashcard-id-1))))
    (testing "A 404 error should be thrown if the dashcard-id is not valid for the dashboard"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Not found"
                            (run-query-for-dashcard dashboard-id card-id-1 (* dashcard-id-1 2)))))
    (testing "A 404 error should be thrown if the dashcard-id is not valid for the card"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Not found"
                            (run-query-for-dashcard dashboard-id card-id-1 dashcard-id-2))))
    (testing "Sanity check that a card-id in a dashboard card series executes successfully"
      (is (= 100 (count (mt/rows (run-query-for-dashcard dashboard-id card-id-3 dashcard-id-3))))))
    (testing "A 404 error should be thrown if the card-id is not valid for the dashcard series"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Not found"
                            (run-query-for-dashcard dashboard-id card-id-2 dashcard-id-3))))))

(deftest dashboard-metric-uses-default-curated-dimension-test
  (testing "A dashboard metric uses its active curated default dimension (UXW-4769)"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {metric-id :id} {:name                   "Orders metric"
                                                  :type                   :metric
                                                  :display                :line
                                                  :database_id            (mt/id)
                                                  :table_id               (mt/id :orders)
                                                  :dataset_query          (count-of-orders-by-created-at-query)
                                                  :visualization_settings {:graph.dimensions ["CREATED_AT"]}}
                     :model/Dashboard {dashboard-id :id} {:parameters []}
                     :model/DashboardCard {dashcard-id :id} {:card_id                metric-id
                                                             :dashboard_id           dashboard-id
                                                             :visualization_settings {:card.title "Dashboard metric"}}]
        (testing "without a curated default, the saved breakout is unchanged"
          (let [result (run-query-for-dashcard dashboard-id metric-id dashcard-id)]
            (is (= "CREATED_AT" (-> result mt/cols first :name)))))
        (let [stored-metadata (t2/select-one-fn :result_metadata :model/Card :id metric-id)]
          (set-default-metric-dimension! metric-id "Product ID")
          (let [metric     (t2/select-one :model/Card :id metric-id)
                dimensions (mapv #(cond-> %
                                    (:default %) (dissoc :sources))
                                 (:dimensions metric))]
            (t2/update! :model/Card :id metric-id {:dimensions dimensions}))
          (testing "missing dimension sources are derived from the mapping"
            (let [metric    (t2/select-one :model/Card :id metric-id)
                  dimension (mt/as-admin (default-metric-dimension metric))]
              (is (= [{:type :field, :field-id (mt/id :orders :product_id)}]
                     (:sources dimension)))))
          (let [result (run-query-for-dashcard dashboard-id metric-id dashcard-id)]
            (is (= "PRODUCT_ID" (-> result mt/cols first :name)))
            (is (= 200 (count (mt/rows result)))))
          (testing "the rewritten query does not replace the metric's saved result metadata"
            (is (= stored-metadata
                   (t2/select-one-fn :result_metadata :model/Card :id metric-id))))
          (let [metric     (t2/select-one :model/Card :id metric-id)
                dimensions (mapv #(cond-> %
                                    (:default %)
                                    (assoc :sources [{:type :field, :field-id (mt/id :orders :tax)}]))
                                 (:dimensions metric))]
            (t2/update! :model/Card :id metric-id {:dimensions dimensions}))
          (testing "a curated default hidden from the current user is ignored"
            (mt/with-temp-vals-in-db :model/Field (mt/id :orders :product_id) {:visibility_type :sensitive}
              (mt/with-test-user :rasta
                (let [metric (t2/select-one :model/Card :id metric-id)]
                  (is (nil? (default-metric-dimension metric)))))))
          (testing "a curated default that is no longer projectable is ignored"
            (let [metric     (t2/select-one :model/Card :id metric-id)
                  default-id (some (fn [dimension]
                                     (when (:default dimension)
                                       (:id dimension)))
                                   (:dimensions metric))
                  mappings   (mapv #(cond-> %
                                      (= (:dimension-id %) default-id)
                                      (assoc-in [:target 1 :source-field] (mt/id :orders :tax)))
                                   (:dimension_mappings metric))]
              (mt/with-temp-vals-in-db :model/Card metric-id {:dimension_mappings mappings}
                (let [metric (t2/select-one :model/Card :id metric-id)]
                  (is (nil? (mt/as-admin (default-metric-dimension metric))))))))
          (testing "a curated default with a missing mapped field is ignored"
            (let [metric     (t2/select-one :model/Card :id metric-id)
                  default-id (some (fn [dimension]
                                     (when (:default dimension)
                                       (:id dimension)))
                                   (:dimensions metric))
                  mappings   (mapv #(cond-> %
                                      (= (:dimension-id %) default-id)
                                      (assoc :target [:field {} Integer/MAX_VALUE]))
                                   (:dimension_mappings metric))]
              (mt/with-temp-vals-in-db :model/Card metric-id {:dimension_mappings mappings}
                (let [metric (t2/select-one :model/Card :id metric-id)]
                  (is (nil? (mt/as-admin (default-metric-dimension metric))))))))
          (let [metric     (t2/select-one :model/Card :id metric-id)
                dimensions (mapv #(cond-> %
                                    (:default %) (assoc :status :status/orphaned))
                                 (:dimensions metric))]
            (t2/update! :model/Card :id metric-id {:dimensions dimensions}))
          (testing "an orphaned curated default falls back to the saved breakout"
            (let [result (run-query-for-dashcard dashboard-id metric-id dashcard-id)]
              (is (= "CREATED_AT" (-> result mt/cols first :name))))))))))

(deftest native-dashboard-metric-keeps-saved-query-test
  (testing "A native dashboard metric keeps its saved query because it cannot be reprojected (UXW-4769)"
    (let [dimension-id (str (random-uuid))]
      (mt/with-temp [:model/Card {metric-id :id}
                     {:name               "Native metric"
                      :type               :metric
                      :database_id        (mt/id)
                      :dataset_query      (mt/native-query {:query "SELECT COUNT(*) AS count FROM ORDERS"})
                      :dimensions         [{:id             dimension-id
                                            :display-name   "Count"
                                            :effective-type :type/Integer
                                            :status         :status/active
                                            :default        true}]
                      :dimension_mappings [{:type         :table
                                            :dimension-id dimension-id
                                            :target       [:field {:base-type :type/Integer
                                                                   :lib/uuid  (str (random-uuid))}
                                                           "count"]}]}]
        (let [original (t2/select-one :model/Card :id metric-id)
              card     (mt/as-admin
                         (qp.dashboard/card-with-default-metric-dimension original))]
          (is (= (:dataset_query original) (:dataset_query card))))))))

(deftest default-value-precedence-test-field-filters
  (testing "If both Dashboard and Card have default values for a Field filter parameter, Card defaults should take precedence\n"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card {card-id :id, :as card}
         {:dataset_query {:database (mt/id)
                          :type     :native
                          :native   {:query (str "SELECT distinct category "
                                                 "FROM products "
                                                 "WHERE {{filter}} "
                                                 "ORDER BY category ASC")
                                     :template-tags
                                     {"filter"
                                      {:id           "xyz456"
                                       :name         "filter"
                                       :display-name "Filter"
                                       :type         :dimension
                                       :field-id     (mt/id :products :category)
                                       :widget-type  :category
                                       :default      ["Gizmo" "Gadget"]
                                       :required     false}}}}}
         :model/Dashboard {dashboard-id :id} {:parameters [{:name    "category"
                                                            :slug    "category"
                                                            :id      "abc123"
                                                            :type    "string/="
                                                            :default ["Widget"]}]}
         :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                 :card_id            card-id
                                                 :parameter_mappings [{:parameter_id "abc123"
                                                                       :card_id      card-id
                                                                       :target       [:dimension [:template-tag "filter"]]}]}]
        (testing "Sanity check: running Card query should use Card defaults"
          (is (= [["Gadget"] ["Gizmo"]]
                 (mt/rows (qp.card-test/run-query-for-card card)))))
        (testing "No value specified: should prefer Card defaults"
          (is (= [["Gadget"] ["Gizmo"]]
                 (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id)))))
        (testing "Specifying a value should override both defaults."
          (is (= [["Doohickey"]]
                 (mt/rows (run-query-for-dashcard
                           dashboard-id card-id dashcard-id
                           :parameters [{:id    "abc123"
                                         :value ["Doohickey"]}])))))
        (testing "Specifying a nil value should override both defaults and not apply the filter."
          (is (= [["Doohickey"] ["Gadget"] ["Gizmo"] ["Widget"]]
                 (mt/rows (run-query-for-dashcard
                           dashboard-id card-id dashcard-id
                           :parameters [{:id    "abc123"
                                         :value nil}])))))))))

(deftest ^:parallel execute-card-with-filter-stage-test
  (testing "GET /api/card/:id/query with parameters with default values"
    (mt/with-temp
      [:model/Card {card-id :id} {:database_id   (mt/id)
                                  :table_id      (mt/id :venues)
                                  :dataset_query (mt/mbql-query venues
                                                   {:aggregation [:count]
                                                    :breakout    [$category_id
                                                                  $price]})}
       :model/Dashboard {dashboard-id :id} {:parameters
                                            [{:slug      "venue_id"
                                              :id        "_VENUE_ID_"
                                              :name      "venue_id"
                                              :type      "id"}
                                             {:slug      "count"
                                              :id        "_COUNT_"
                                              :name      "count"
                                              :type      "number/>="}]}
       :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                               :card_id            card-id
                                               :parameter_mappings [{:parameter_id "_VENUE_ID_"
                                                                     :card_id      card-id
                                                                     :target       [:dimension
                                                                                    [:field (mt/id :venues :id) {:base-type "type/BigInteger"}]
                                                                                    {:stage-number 0}]}
                                                                    {:parameter_id "_COUNT_"
                                                                     :card_id      card-id
                                                                     :target       [:dimension
                                                                                    [:field "count" {:base-type "type/Integer"}]
                                                                                    {:stage-number 1}]}]}]
      (are [count-filter rows] (= rows
                                  (mt/formatted-rows [str int int]
                                                     (run-query-for-dashcard
                                                      dashboard-id card-id dashcard-id
                                                      :parameters [{:id    "_VENUE_ID_"
                                                                    :target [:dimension
                                                                             [:field "venue_id" {:base-type "type/BigInteger"}]
                                                                             {:stage-number 0}]
                                                                    :type  "id"
                                                                    :value 2}
                                                                   {:id    "_COUNT_"
                                                                    :target [:dimension
                                                                             [:field "count" {:base-type "type/Integer"}]
                                                                             {:stage-number 1}]
                                                                    :type  "number/>="
                                                                    :value count-filter}])))
        1 [["11" 2 1]]
        2 []))))

(deftest default-value-precedence-test-raw-values
  (testing "If both Dashboard and Card have default values for a raw value parameter, Card defaults should take precedence\n"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card {card-id :id, :as card}
         {:dataset_query {:database (mt/id)
                          :type     :native
                          :native   {:query "SELECT {{filter}}"
                                     :template-tags
                                     {"filter"
                                      {:id           "f0774ef5-a14a-e181-f557-2d4bb1fc94ae"
                                       :name         "filter"
                                       :display-name "Filter"
                                       :type         "text"
                                       :required     true
                                       :default      "Foo"}}}}}
         :model/Dashboard {dashboard-id :id} {:parameters [{:name    "Text"
                                                            :slug    "text"
                                                            :id      "5791ff38"
                                                            :type    "string/="
                                                            :default "Bar"}]}
         :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                 :card_id            card-id
                                                 :parameter_mappings [{:parameter_id "5791ff38"
                                                                       :card_id      card-id
                                                                       :target       [:variable [:template-tag "filter"]]}]}]
        (testing "Sanity check: running Card query should use Card defaults"
          (is (= [["Foo"]]
                 (mt/rows (qp.card-test/run-query-for-card card)))))
        (testing "No value specified: should prefer Card defaults"
          (is (= [["Foo"]]
                 (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id)))))
        (testing "Specifying a value should override both defaults."
          (is (= [["Something Else"]]
                 (mt/rows (run-query-for-dashcard
                           dashboard-id card-id dashcard-id
                           :parameters [{:id    "5791ff38"
                                         :value ["Something Else"]}])))))
        (testing "Providing a nil value should use the default value"
          (is (= [["Foo"]]
                 (mt/rows (run-query-for-dashcard
                           dashboard-id card-id dashcard-id
                           :parameters [{:id    "5791ff38"
                                         :value nil}])))))))))

(deftest do-not-apply-unconnected-filters-for-same-card-test
  (testing (str "If the same Card is added to a Dashboard multiple times but with different filters, only apply the "
                "filters for the DashCard we're running a query for (#19494)")
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card      {card-id :id}      {:dataset_query (mt/mbql-query products {:aggregation [[:count]]})}
         :model/Dashboard {dashboard-id :id} {:parameters [{:name "Category (DashCard 1)"
                                                            :slug "category_1"
                                                            :id   "CATEGORY_1"
                                                            :type "string/="}
                                                           {:name    "Category (DashCard 2)"
                                                            :slug    "category_2"
                                                            :id      "CATEGORY_2"
                                                            :type    "string/="}]}
         :model/DashboardCard {dashcard-1-id :id} {:card_id            card-id
                                                   :dashboard_id       dashboard-id
                                                   :parameter_mappings [{:parameter_id "CATEGORY_1"
                                                                         :card_id      card-id
                                                                         :target       [:dimension (mt/$ids $products.category)]}]}
         :model/DashboardCard {dashcard-2-id :id} {:card_id            card-id
                                                   :dashboard_id       dashboard-id
                                                   :parameter_mappings [{:parameter_id "CATEGORY_2"
                                                                         :card_id      card-id
                                                                         :target       [:dimension (mt/$ids $products.category)]}]}]
        (testing "DashCard 1 (Category = Doohickey)"
          (is (= [[42]]
                 (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-1-id
                                                  :parameters [{:id    "CATEGORY_1"
                                                                :value ["Doohickey"]}]))))
          (testing "DashCard 2 should ignore DashCard 1 params"
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-2-id
                                                    :parameters [{:id    "CATEGORY_1"
                                                                  :value ["Doohickey"]}]))))))
        (testing "DashCard 2 (Category = Gadget)"
          (is (= [[53]]
                 (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-2-id
                                                  :parameters [{:id    "CATEGORY_2"
                                                                :value ["Gadget"]}]))))
          (testing "DashCard 1 should ignore DashCard 2 params"
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-1-id
                                                    :parameters [{:id    "CATEGORY_2"
                                                                  :value ["Gadget"]}]))))))))))

(deftest field-filters-should-work-if-no-value-is-specified-test
  (testing "Field Filters should not apply if no value is specified (metabase#20493)"
    (mt/dataset test-data
      (let [query (mt/native-query {:query         "SELECT COUNT(*) FROM \"PRODUCTS\" WHERE {{cat}}"
                                    :template-tags {"cat" {:id           "__cat__"
                                                           :name         "cat"
                                                           :display-name "Cat"
                                                           :type         :dimension
                                                           :field-id     (mt/id :products :category)
                                                           :widget-type  :string/=
                                                           :default      nil}}})]
        (mt/with-native-query-testing-context query
          (is (= [[200]]
                 (mt/rows (qp/process-query query)))))
        (mt/with-temp [:model/Card          {card-id :id} {:dataset_query query}
                       :model/Dashboard     {dashboard-id :id} {:parameters [{:name      "Text"
                                                                              :slug      "text"
                                                                              :id        "_TEXT_"
                                                                              :type      "string/="
                                                                              :sectionId "string"
                                                                              :default   ["Doohickey"]}]}
                       :model/DashboardCard {dashcard-id :id} {:parameter_mappings     [{:parameter_id "_TEXT_"
                                                                                         :card_id      card-id
                                                                                         :target       [:dimension [:template-tag "cat"]]}]
                                                               :card_id                card-id
                                                               :visualization_settings {}
                                                               :dashboard_id           dashboard-id}]
          (testing "if the parameter is not specified"
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id)))))
          (testing "if the parameter value is specified but has a nil value"
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id
                                                    :parameters [{:name    "Text"
                                                                  :slug    "text"
                                                                  :id      "_TEXT_"
                                                                  :type    "string/="
                                                                  :value   nil
                                                                  :default ["Doohickey"]}]))))))
        (testing "if the dashboard doesn't have a parameter mapped to the card parameter"
          (mt/with-temp [:model/Card          {card-id :id} {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {:parameters []}
                         :model/DashboardCard {dashcard-id :id} {:parameter_mappings     []
                                                                 :card_id                card-id
                                                                 :visualization_settings {}
                                                                 :dashboard_id           dashboard-id}]
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id))))))))))

(deftest field-filters-with-default-if-no-value-is-specified-test
  (testing "Field Filters work differently if a default on the card parameter is specified"
    (mt/dataset test-data
      (let [query (mt/native-query {:query         "SELECT COUNT(*) FROM \"PRODUCTS\" WHERE {{cat}}"
                                    :template-tags {"cat" {:id           "__cat__"
                                                           :name         "cat"
                                                           :display-name "Cat"
                                                           :type         :dimension
                                                           :field-id     (mt/id :products :category)
                                                           :widget-type  :string/=
                                                           :default      ["Gizmo"]}}})]
        (mt/with-native-query-testing-context query
          (is (= [[51]]
                 (mt/rows (qp/process-query query)))))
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
          (testing "should apply the default if the parameter is not specified"
            (is (= [[51]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id)))))
          (testing "shouldn't apply the default if the parameter value is specified but with a nil value"
            (is (= [[200]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id
                                                    :parameters [{:name    "Text"
                                                                  :slug    "text"
                                                                  :id      "_text_"
                                                                  :type    "string/="
                                                                  :value   nil
                                                                  :default ["Doohickey"]}]))))))
        (testing "should apply the default if the dashboard parameter is not mapped to the card parameter"
          (mt/with-temp [:model/Card          {card-id :id} {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {:parameters []}
                         :model/DashboardCard {dashcard-id :id} {:parameter_mappings     []
                                                                 :card_id                card-id
                                                                 :visualization_settings {}
                                                                 :dashboard_id           dashboard-id}]
            (is (= [[51]]
                   (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id))))))))))

(deftest ignore-default-values-in-request-parameters-test
  (testing "Parameters passed in from the request with only default values (but no actual values) should get ignored (#20516)"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {card-id :id} {:name          "Orders"
                                                :dataset_query (mt/mbql-query products
                                                                 {:fields   [$id $title $category]
                                                                  :order-by [[:asc $id]]
                                                                  :limit    2})}
                     :model/Dashboard {dashboard-id :id} {:name       "20516 Dashboard"
                                                          :parameters [{:name    "Category"
                                                                        :slug    "category"
                                                                        :id      "_CATEGORY_"
                                                                        :type    "category"
                                                                        :default ["Doohickey"]}]}
                     :model/DashboardCard {dashcard-id :id} {:parameter_mappings [{:parameter_id "_CATEGORY_"
                                                                                   :card_id      card-id
                                                                                   :target       [:dimension [:field (mt/id :products :category) nil]]}]
                                                             :card_id            card-id
                                                             :dashboard_id       dashboard-id}]
        (testing "No parameters -- ignore Dashboard default (#20493, #20503)"
          ;; [[metabase.query-processor.middleware.large-int-id]] middleware is converting the IDs to strings I guess
          (is (= [[1 "Rustic Paper Wallet" "Gizmo"]
                  [2 "Small Marble Shoes" "Doohickey"]]
                 (mt/rows
                  (run-query-for-dashcard dashboard-id card-id dashcard-id)))))
        (testing "Request parameters with :default -- ignore these as well (#20516)"
          (is (= [[1 "Rustic Paper Wallet" "Gizmo"]
                  [2 "Small Marble Shoes" "Doohickey"]]
                 (mt/rows
                  (run-query-for-dashcard dashboard-id card-id dashcard-id
                                          :parameters [{:name    "Category"
                                                        :slug    "category"
                                                        :id      "_CATEGORY_"
                                                        :type    "category"
                                                        :default ["Gizmo"]}])))))
        (testing "Request parameters with :default and nil value"
          (is (= [[1 "Rustic Paper Wallet" "Gizmo"]
                  [2 "Small Marble Shoes" "Doohickey"]]
                 (mt/rows
                  (run-query-for-dashcard dashboard-id card-id dashcard-id
                                          :parameters [{:name    "Category"
                                                        :slug    "category"
                                                        :id      "_CATEGORY_"
                                                        :type    "category"
                                                        :value   nil
                                                        :default ["Gizmo"]}])))))))))

(deftest running-a-query-for-dashcard-sets-last-viewed-at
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
            (run-query-for-dashcard dashboard-id card-id dashcard-id)
            (is (not= original-last-viewed-at (t2/select-one-fn :last_viewed_at :model/Dashboard :id dashboard-id)))))))))

(deftest exclude-day-of-week-dashboard-parameter-test
  (testing "Exclude day-of-week filter via dashboard parameter should not embed date literals in SQL (#68479)"
    ;; Repro scenario from the issue:
    ;; 1. Create a question on a table with a timestamp column
    ;; 2. Add the question to a dashboard with a Date filter parameter
    ;; 3. Set the filter to "Exclude Monday"
    ;; 4. The dashboard query should produce the same results as running the question
    ;;    directly with an equivalent day-of-week filter.
    ;;
    ;; The underlying bug: the dashboard parameter path converts "exclude-days-Mon" into
    ;; a date string value (e.g. "2026-02-23", a Monday) instead of a numeric day-of-week
    ;; constant (e.g. 1). This causes the generated SQL to extract day-of-week from a date
    ;; literal (on Postgres: extract(dow from CAST('2026-02-23' AS timestamp))) instead of
    ;; comparing directly with a number (<> 1).
    ;; This breaks on databases that can't handle the CAST (e.g. Cube.js).
    (let [mp         (mt/metadata-provider)
          orders     (lib.metadata/table mp (mt/id :orders))
          created-at (lib.metadata/field mp (mt/id :orders :created_at))
          base-query (-> (lib/query mp orders)
                         (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query base-query}
                     :model/Dashboard {dashboard-id :id} {:parameters [{:id   "date_param"
                                                                        :name "Date"
                                                                        :slug "date"
                                                                        :type "date/all-options"}]}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                             :card_id            card-id
                                                             :parameter_mappings [{:parameter_id "date_param"
                                                                                   :card_id      card-id
                                                                                   :target       [:dimension
                                                                                                  [:field (:id created-at) nil]]}]}]
        (let [dashboard-result (run-query-for-dashcard
                                dashboard-id card-id dashcard-id
                                :parameters [{:id    "date_param"
                                              :value "exclude-days-Mon"}])
              dashboard-sql    (-> dashboard-result :data :native_form :query)
              ;; Monday = index 0 in driver.common/days-of-week [:monday :tuesday ... :sunday]
              ;; start-of-week->int returns 0-based index in that same vector (default :sunday = 6)
              ;; Metabase day-of-week convention: 1 = start-of-week day, 7 = day before start-of-week
              monday-dow       (inc (mod (- (driver.common/start-of-week->int)) 7))
              direct-result    (qp/process-query
                                (-> base-query
                                    (lib/filter (lib/!= (lib/with-temporal-bucket created-at :day-of-week) monday-dow))))]
          (testing "Both queries return the same count"
            (is (= (mt/rows direct-result)
                   (mt/rows dashboard-result))))
          (testing "Dashboard SQL should not contain a date/timestamp literal in the WHERE clause"
            ;; The dashboard parameter path currently embeds a date literal like
            ;; '2026-02-23 00:00:00' and extracts day-of-week from it, rather than
            ;; comparing with a numeric constant directly.
            (is (not (re-find #"'\d{4}-\d{2}-\d{2}" dashboard-sql)))))))))

(deftest ignore-parameter-mapping-to-native-model-test
  (testing "param mapped to a native model is ignored, but applied to a sibling MBQL card (#44288)"
    (mt/dataset test-data
      (let [mp         (mt/metadata-provider)
            cat-target [:dimension (lib.convert/->legacy-MBQL-ref
                                    (lib/ref (lib.metadata/field mp (mt/id :products :category))))]]
        (mt/with-temp
          [:model/Card {mbql-card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}
           :model/Card {native-model-id :id} {:type          :model
                                              :dataset_query (lib/native-query mp "SELECT * FROM PRODUCTS")}
           :model/Dashboard {dashboard-id :id} {:parameters [{:name "Category"
                                                              :slug "category"
                                                              :id   "_CAT_"
                                                              :type "string/="}]}
           :model/DashboardCard {mbql-dashcard-id :id}
           {:dashboard_id       dashboard-id
            :card_id            mbql-card-id
            :parameter_mappings [{:parameter_id "_CAT_"
                                  :card_id      mbql-card-id
                                  :target       cat-target}]}
           :model/DashboardCard {native-dashcard-id :id}
           {:dashboard_id       dashboard-id
            :card_id            native-model-id
            :parameter_mappings [{:parameter_id "_CAT_"
                                  :card_id      native-model-id
                                  :target       cat-target}]}]
          (testing "MBQL card applies the mapping: strictly fewer rows with the param than without"
            (let [with-param (count (mt/rows (run-query-for-dashcard dashboard-id mbql-card-id mbql-dashcard-id
                                                                     :parameters [{:id "_CAT_" :value ["Gadget"]}])))
                  without    (count (mt/rows (run-query-for-dashcard dashboard-id mbql-card-id mbql-dashcard-id)))]
              (is (pos? with-param))
              (is (< with-param without))))
          (testing "native model ignores the mapping: same rows with and without the param, and no error"
            (let [with-param (count (mt/rows (run-query-for-dashcard dashboard-id native-model-id native-dashcard-id
                                                                     :parameters [{:id "_CAT_" :value ["Gadget"]}])))
                  without    (count (mt/rows (run-query-for-dashcard dashboard-id native-model-id native-dashcard-id)))]
              (is (pos? without))
              (is (= without with-param)))))))))

(deftest missing-param-column-does-not-crash-test
  (testing "param mapped to a column missing from a model source card does not crash the dashcard (#32573)"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card {model-id :id} (assoc (qp.test-util/card-with-source-metadata-for-query
                                            (-> (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))
                                                (lib/with-fields [(lib/ref (lib.metadata/field (mt/metadata-provider) (mt/id :orders :tax)))])))
                                           :type :model)
         :model/Card {question-id :id} {:dataset_query (lib/query (mt/metadata-provider)
                                                                  (lib.metadata/card (mt/metadata-provider) model-id))}
         :model/Dashboard {dashboard-id :id} {:parameters [{:name "ID"
                                                            :slug "id"
                                                            :id   "_ID_"
                                                            :type "id"}]}
         :model/DashboardCard {dashcard-id :id}
         {:dashboard_id       dashboard-id
          :card_id            question-id
          ;; Intentionally a name-based ref to a column ("ID") that the model does NOT expose (only TAX);
          ;; this is the whole point of #32573, so it cannot be derived from the source card's metadata.
          :parameter_mappings [{:parameter_id "_ID_"
                                :card_id      question-id
                                :target       [:dimension [:field "ID" {:base-type :type/BigInteger}]]}]}]
        (testing "parameter resolution does not throw (dashboard stays loadable)"
          (is (=? [{:id "_ID_", :target [:dimension [:field "ID" {:base-type :type/BigInteger}]]}]
                  (resolve-params-for-query dashboard-id question-id dashcard-id
                                            [{:id "_ID_" :value 1}]))))
        (testing "the broken dashcard surfaces a contained query-execution error, not a catastrophic crash"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Error executing query"
               (run-query-for-dashcard dashboard-id question-id dashcard-id
                                       :parameters [{:id "_ID_" :value 1}]))))))))

(deftest dashboard-param-on-custom-column-in-later-stage-test
  (testing "a dashboard param with {:stage-number 1} on a custom column filters the later stage (#48258)"
    (mt/dataset test-data
      (let [mp     (mt/metadata-provider)
            query  (let [q0  (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                 (lib/aggregate (lib/count))
                                 (lib/breakout (lib.metadata/field mp (mt/id :products :category))))
                         q1  (lib/append-stage q0)
                         cnt (first (filter #(= (:name %) "count") (lib/visible-columns q1)))
                         q2  (lib/expression q1 "5xCount" (lib/* 5 cnt))]
                     (lib/with-fields q2 [(lib/expression-ref q2 "5xCount")]))
            cc-ref (lib.convert/->legacy-MBQL-ref (lib/expression-ref query "5xCount"))]
        (mt/with-temp
          [:model/Card {card-id :id}
           {:dataset_query query}
           :model/Dashboard {dashboard-id :id}
           {:parameters [{:slug "cc" :id "_CC_" :name "cc" :type "number/>="}]}
           :model/DashboardCard {dashcard-id :id}
           {:dashboard_id       dashboard-id
            :card_id            card-id
            :parameter_mappings [{:parameter_id "_CC_"
                                  :card_id      card-id
                                  :target       [:dimension cc-ref {:stage-number 1}]}]}]
          (testing "no filter: one row per category"
            (is (= 4 (count (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id))))))
          (testing "filter on the stage-1 custom column narrows rows"
            (is (= 2 (count (mt/rows (run-query-for-dashcard dashboard-id card-id dashcard-id
                                                             :parameters [{:id "_CC_" :value 260}])))))))))))

(deftest temporal-unit-param-regroups-breakout-below-custom-column-stage-test
  (testing "a temporal-unit param with {:stage-number 0} regroups the breakout under a later custom column stage (#87087)"
    (mt/dataset test-data
      (let [mp         (mt/metadata-provider)
            created-at (lib.metadata/field mp (mt/id :orders :created_at))
            query      (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) q
                         (lib/aggregate q (lib/count))
                         (lib/aggregate q (lib/sum (lib.metadata/field mp (mt/id :orders :total))))
                         (lib/breakout q (lib/with-temporal-bucket created-at :month))
                         (lib/append-stage q)
                         (let [column (fn [column-name]
                                        (first (filter #(= column-name (:name %)) (lib/visible-columns q))))]
                           (lib/expression q "Average Total" (lib// (column "sum") (column "count")))))
            breakout   (lib/breakout-column query 0 (first (lib/breakouts query 0)))
            target     [:dimension (lib/->legacy-MBQL-ref (lib/ref breakout)) {:stage-number 0}]]
        (mt/with-temp
          [:model/Card {card-id :id}
           {:dataset_query query}
           :model/Dashboard {dashboard-id :id}
           {:parameters [{:id "_UNIT_" :name "Unit" :slug "unit" :type :temporal-unit}]}
           :model/DashboardCard {dashcard-id :id}
           {:dashboard_id       dashboard-id
            :card_id            card-id
            :parameter_mappings [{:parameter_id "_UNIT_"
                                  :card_id      card-id
                                  :target       target}]}]
          (let [by-month (run-query-for-dashcard dashboard-id card-id dashcard-id)
                by-year  (run-query-for-dashcard dashboard-id card-id dashcard-id
                                                 :parameters [{:id "_UNIT_" :value "year"}])
                total    (fn [result] (reduce + (map second (mt/rows result))))]
            (is (= :month (:unit (first (mt/cols by-month)))))
            (is (= :year (:unit (first (mt/cols by-year)))))
            (is (< (count (mt/rows by-year)) (count (mt/rows by-month))))
            (is (= (total by-month) (total by-year)))))))))

(deftest dashcard-id-param-on-nested-card-test
  (testing "an id param mapped to a field on an MBQL nested-card source filters the outer query to one row (#17213, #17212)"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card {base-id :id} {:dataset_query (lib/query (mt/metadata-provider)
                                                              (lib.metadata/table (mt/metadata-provider) (mt/id :products)))}
         :model/Card {nested-id :id} {:dataset_query (lib/query (mt/metadata-provider)
                                                                (lib.metadata/card (mt/metadata-provider) base-id))}
         :model/Dashboard {dashboard-id :id} {:parameters [{:id "_ID_" :name "ID" :slug "id" :type "id"}]}
         :model/DashboardCard {dashcard-id :id}
         {:dashboard_id       dashboard-id
          :card_id            nested-id
          :parameter_mappings [{:parameter_id "_ID_"
                                :card_id      nested-id
                                :target       [:dimension (lib.convert/->legacy-MBQL-ref
                                                           (lib/ref (lib.metadata/field (mt/metadata-provider) (mt/id :products :id))))]}]}]
        (is (= 1
               (count (mt/rows (run-query-for-dashcard dashboard-id nested-id dashcard-id
                                                       :parameters [{:id "_ID_" :value 3}])))))))))

(deftest model-fk-dashboard-filters-without-database-fk-test
  (testing "dashboard filters through FKs set in a model's metadata work when the database Field is not an FK (#82791)"
    (let [mp        (mt/metadata-provider)
          model-fks {"PRODUCT_ID" [(mt/id :orders :product_id) (mt/id :products :id)]
                     "USER_ID"    [(mt/id :orders :user_id) (mt/id :people :id)]}]
      (doseq [[model-kind model-query] {"native" (lib/native-query mp "SELECT * FROM ORDERS")
                                        "MBQL"   (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
        (testing model-kind
          (mt/with-temp [:model/Card {model-id :id} {:type            :model
                                                     :dataset_query   model-query
                                                     :result_metadata (mapv (fn [{col-name :name, :as col}]
                                                                              (if-let [[id fk-target-id] (model-fks col-name)]
                                                                                (assoc col :id id :semantic_type :type/FK :fk_target_field_id fk-target-id)
                                                                                col))
                                                                            (-> (qp/process-query model-query) :data :results_metadata :columns))}]
            (let [question (-> (lib/query mp (lib.metadata/card mp model-id))
                               (lib/aggregate (lib/count)))
                  target   (fn [table-key field-key fk-field-key]
                             (let [column (m/find-first #(and (= (:id %) (mt/id table-key field-key))
                                                              (= (:fk-field-id %) (mt/id :orders fk-field-key)))
                                                        (lib/filterable-columns question))]
                               [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref column)) {:stage-number 0}]))]
              (mt/with-temp [:model/Card {question-id :id} {:dataset_query question}
                             :model/Dashboard {dashboard-id :id} {:parameters [{:id "_STATE_", :name "State", :slug "state", :type "string/="}
                                                                               {:id "_CATEGORY_", :name "Category", :slug "category", :type "string/="}]}
                             :model/DashboardCard {dashcard-id :id} {:dashboard_id       dashboard-id
                                                                     :card_id            question-id
                                                                     :parameter_mappings [{:parameter_id "_STATE_"
                                                                                           :card_id      question-id
                                                                                           :target       (target :people :state :user_id)}
                                                                                          {:parameter_id "_CATEGORY_"
                                                                                           :card_id      question-id
                                                                                           :target       (target :products :category :product_id)}]}]
                (let [state            {:id "_STATE_", :value ["TX"]}
                      category         {:id "_CATEGORY_", :value ["Gizmo"]}
                      filter-sets      {"State" [state], "Category" [category], "State and Category" [state category]}
                      run              #(mt/rows (run-query-for-dashcard dashboard-id question-id dashcard-id :parameters %))
                      with-database-fk (update-vals filter-sets run)]
                  (mt/with-temp-vals-in-db :model/Field (mt/id :orders :product_id) {:semantic_type nil, :fk_target_field_id nil}
                    (doseq [[filter-set parameters] filter-sets]
                      (testing filter-set
                        (is (= (with-database-fk filter-set)
                               (run parameters)))))))))))))))
