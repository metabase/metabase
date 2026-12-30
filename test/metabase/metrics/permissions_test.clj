(ns metabase.metrics.permissions-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.metrics.permissions-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.permissions :as metrics.perms]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.metric :as permissions.metric]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

;;; ------------------------------------------------- Helpers -------------------------------------------------

(defn- metric-dimensions
  "Fetch a metric via the API and return just its dimensions."
  [user-kw metric-id]
  (:dimensions (mt/user-http-request user-kw :get 200 (str "metric/" metric-id))))

(defn- dimension-names
  "Extract the set of display_name (or name) values from a seq of wire-form (snake_case)
   dimensions, as served by the HTTP API."
  [dims]
  (into #{} (map #(or (:display_name %) (:name %))) dims))

(defn- internal-dimension-names
  "Extract the set of display-name (or name) values from a seq of internal (kebab-case)
   dimensions, as returned by `filter-dimensions-for-user` and friends."
  [dims]
  (into #{} (map #(or (:display-name %) (:name %))) dims))

(defn- dimension-group-names
  "Extract the set of group display_names from a seq of wire-form (snake_case) dimensions."
  [dims]
  (into #{} (map #(get-in % [:group :display_name])) dims))

;;; ------------------------------------------------- Field Visibility Tests -------------------------------------------------

(deftest hidden-fields-are-filtered-out-test
  (testing "Dimensions based on hidden/sensitive fields are excluded from GET /api/metric/:id"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      ;; First, fetch to establish dimensions
      (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric)))
      ;; Now hide a field
      (let [tax-field-id (mt/id :orders :tax)]
        (t2/update! :model/Field :id tax-field-id {:visibility_type :hidden})
        (try
          (let [dims (metric-dimensions :rasta (:id metric))]
            (testing "hidden field should not appear as a dimension"
              (is (not (contains? (dimension-names dims) "Tax")))))
          (finally
            (t2/update! :model/Field :id tax-field-id {:visibility_type :normal})))))))

(deftest sensitive-fields-are-filtered-out-test
  (testing "Dimensions based on sensitive fields are excluded from GET /api/metric/:id"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric)))
      (let [tax-field-id (mt/id :orders :tax)]
        (t2/update! :model/Field :id tax-field-id {:visibility_type :sensitive})
        (try
          (let [dims (metric-dimensions :rasta (:id metric))]
            (testing "sensitive field should not appear as a dimension"
              (is (not (contains? (dimension-names dims) "Tax")))))
          (finally
            (t2/update! :model/Field :id tax-field-id {:visibility_type :normal})))))))

(deftest normal-fields-are-included-test
  (testing "Dimensions based on normal-visibility fields are included"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      (let [dims (metric-dimensions :rasta (:id metric))]
        (testing "should have dimensions from the orders table"
          (is (seq dims))
          ;; The orders table has columns like Tax, Total, etc.
          (is (some #{"Tax"} (dimension-names dims))))))))

;;; ------------------------------------------------- Table Permission Tests -------------------------------------------------

(deftest table-permissions-filter-dimensions-test
  (testing "Dimensions from tables the user cannot access are excluded"
    ;; Orders metric has FK-joined dimensions: "Product" group and "User" group
    ;; Block access to People table and verify the "User" group disappears.
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      (metrics.tu/store-every-reachable-dimension! (:id metric))
      ;; Establish dimensions as superuser first (sync happens on first read)
      (let [all-dims    (metric-dimensions :crowberto (:id metric))
            all-groups  (dimension-group-names all-dims)]
        (testing "sanity: superuser sees FK-joined dimensions from connected tables"
          ;; FK-joined groups use singular table display names: "Product", "User"
          (is (contains? all-groups "User") "should see User (People) group")
          (is (contains? all-groups "Product") "should see Product group"))
        ;; Block rasta's access to the People table (keep Orders + Products accessible)
        (mt/with-no-data-perms-for-all-users!
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :products) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id :products) :perms/create-queries :query-builder)
          ;; People table is BLOCKED
          (let [filtered-dims   (metric-dimensions :rasta (:id metric))
                filtered-groups (dimension-group-names filtered-dims)]
            (testing "rasta should NOT see dimensions from the blocked People table"
              (is (not (contains? filtered-groups "User"))))
            (testing "rasta should still see dimensions from Orders and Products"
              (is (contains? filtered-groups "Orders"))
              (is (contains? filtered-groups "Product")))))))))

(defn- wire-source-field-id
  "The field id of the first source of a wire-form dimension."
  [dimension]
  (-> dimension :sources first :field-id))

(defn- addable-people-columns
  "The names of the PEOPLE columns that `user-kw` gets in the `addable` part of the metric's dimension list."
  [user-kw metric-id]
  (let [people-field-ids (t2/select-pks-set :model/Field :table_id (mt/id :people))]
    (into #{}
          (comp (mapcat :dimensions)
                (filter #(contains? people-field-ids (wire-source-field-id %)))
                (map :name))
          (:addable (mt/user-http-request user-kw :get 200 (str "metric/" metric-id "/dimension")
                                          :with-addable true)))))

(defn- orders-joining-products-count-query
  "An MBQL 5 query counting ORDERS, with an explicit join of PRODUCTS."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                   [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                           (lib.metadata/field mp (mt/id :products :id)))]))
        (lib/aggregate (lib/count)))))

(deftest addable-dimensions-exclude-tables-without-view-data-test
  (testing "The addable columns of GET /api/metric/:id/dimension leave out tables the user cannot view"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (metrics.tu/count-metric-query :orders)}]
      (testing "control: with PEOPLE unrestricted, its columns, reached through ORDERS.USER_ID, can be added"
        (is (contains? (addable-people-columns :rasta (:id metric)) "EMAIL")))
      (mt/with-no-data-perms-for-all-users!
        (doseq [table [:orders :products]]
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/view-data :unrestricted)
          (data-perms/set-table-permission! (perms-group/all-users) (mt/id table)
                                            :perms/create-queries :query-builder))
        (testing "with PEOPLE blocked, none of its columns are addable"
          (is (= #{} (addable-people-columns :rasta (:id metric)))))
        (testing "an admin still gets them"
          (is (contains? (addable-people-columns :crowberto (:id metric)) "EMAIL")))))))

(deftest default-dimensions-exclude-joined-table-without-view-data-test
  (testing "A metric that stores no dimensions leaves out, for the user, the columns of an explicitly joined table
            they cannot view"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (orders-joining-products-count-query)}]
      (let [products-field-ids (t2/select-pks-set :model/Field :table_id (mt/id :products))
            products-dims      (fn [user-kw]
                                 (filterv #(contains? products-field-ids (wire-source-field-id %))
                                          (metric-dimensions user-kw (:id metric))))]
        (testing "control: rasta with every table unrestricted sees the PRODUCTS columns"
          (is (seq (products-dims :rasta))))
        (mt/with-no-data-perms-for-all-users!
          (doseq [table [:orders :people]]
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id table)
                                              :perms/create-queries :query-builder))
          (testing "with PRODUCTS blocked, rasta sees none of its columns"
            (is (= [] (products-dims :rasta))))
          (testing "the list is still not stored"
            (is (=? {:dimensions_for_downgrade nil} (metrics.tu/stored-dimension-list (:id metric))))))))))

(defn- with-people-blocked!
  "Call `thunk` with All Users holding view-data and query-builder on ORDERS and PRODUCTS, and no view-data on PEOPLE."
  [thunk]
  (mt/with-no-data-perms-for-all-users!
    (doseq [table [:orders :products]]
      (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/view-data :unrestricted)
      (data-perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/create-queries :query-builder))
    (thunk)))

(defn- dimension-ids-with-orphaned
  "Those of `dimension-ids` that `user-kw` gets for the metric with `metric-id`, with `include-orphaned`, from
  GET /api/metric/:id (`:metric`) and GET /api/metric/:id/dimension (`:dimension`)."
  [user-kw metric-id dimension-ids]
  (let [ids-in (fn [dimensions] (into #{} (comp (map :id) (filter dimension-ids)) dimensions))]
    {:metric    (ids-in (:dimensions (mt/user-http-request user-kw :get 200 (str "metric/" metric-id)
                                                           :include-orphaned true)))
     :dimension (ids-in (:added (mt/user-http-request user-kw :get 200 (str "metric/" metric-id "/dimension")
                                                      :include-orphaned true)))}))

(defn- dimension-statuses
  "The `:status` of each dimension that `user-kw` gets from GET /api/metric/:id with `include-orphaned`, by id."
  [user-kw metric-id]
  (into {}
        (map (juxt :id :status))
        (:dimensions (mt/user-http-request user-kw :get 200 (str "metric/" metric-id) :include-orphaned true))))

(defn- check-orphaned-dimensions-left-out!
  "Check that, for the metric with `metric-id`, a user without view-data on PEOPLE gets the dimension with `total-id`
  and neither the dimension with `tax-id` (on ORDERS.TAX) nor the one with `email-id` (on PEOPLE.EMAIL) once those two
  Fields are sensitive, even when asking for orphaned dimensions."
  [metric-id {:keys [total-id tax-id email-id]}]
  (testing "control: with every Field normal, the user gets TAX and not EMAIL"
    (with-people-blocked!
      #(is (= {:metric #{total-id tax-id} :dimension #{total-id tax-id}}
              (dimension-ids-with-orphaned :rasta metric-id #{total-id tax-id email-id})))))
  (mt/with-temp-vals-in-db :model/Field (mt/id :orders :tax) {:visibility_type :sensitive}
    (mt/with-temp-vals-in-db :model/Field (mt/id :people :email) {:visibility_type :sensitive}
      (testing "premise: an admin gets the TAX and EMAIL dimensions as orphaned"
        (is (=? {tax-id "status/orphaned" email-id "status/orphaned"}
                (dimension-statuses :crowberto metric-id))))
      (testing "with TAX and EMAIL sensitive, the user gets neither, as an orphaned dimension or otherwise"
        (with-people-blocked!
          #(is (= {:metric #{total-id} :dimension #{total-id}}
                  (dimension-ids-with-orphaned :rasta metric-id #{total-id tax-id email-id}))))))))

(deftest orphaned-curated-dimension-on-column-user-cannot-see-is-left-out-test
  (testing "GET /api/metric/:id and GET /api/metric/:id/dimension with include-orphaned leave out a curated dimension
            on a sensitive column, or on a column of a table the user cannot view"
    (let [total-id (str (random-uuid))
          tax-id   (str (random-uuid))
          email-id (str (random-uuid))]
      (mt/with-temp [:model/Card {metric-id :id} {:name          "Orders Count"
                                                  :type          :metric
                                                  :dataset_query (metrics.tu/count-metric-query :orders)}]
        (metrics.tu/store-curated-dimensions!
         metric-id
         [{:id total-id :name "TOTAL" :column "TOTAL"}
          {:id tax-id :name "TAX" :column "TAX" :description "sales tax charged"}
          {:id email-id :name "EMAIL" :column "EMAIL" :fk "USER_ID" :description "customer contact address"}])
        (check-orphaned-dimensions-left-out! metric-id {:total-id total-id :tax-id tax-id :email-id email-id})))))

(deftest orphaned-dimension-of-converted-list-on-column-user-cannot-see-is-left-out-test
  (testing "GET /api/metric/:id and GET /api/metric/:id/dimension with include-orphaned leave out a dimension of a
            list converted from the earlier format on a sensitive column, or on a column of a table the user cannot
            view"
    (mt/with-temp [:model/Card {metric-id :id} {:name          "Orders Count"
                                                :type          :metric
                                                :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [dimensions (:dimensions (metrics.tu/store-every-reachable-dimension! metric-id))
            id-of      (fn [field-id]
                         (:id (m/find-first #(= field-id (wire-source-field-id %)) dimensions)))]
        (check-orphaned-dimensions-left-out! metric-id {:total-id (id-of (mt/id :orders :total))
                                                        :tax-id   (id-of (mt/id :orders :tax))
                                                        :email-id (id-of (mt/id :people :email))})))))

(deftest superuser-sees-all-dimensions-test
  (testing "Superuser bypasses all permission filtering"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      (metrics.tu/store-every-reachable-dimension! (:id metric))
      (mt/with-no-data-perms-for-all-users!
        ;; Even with all perms revoked for all-users group, crowberto (superuser) sees everything
        (let [dims   (metric-dimensions :crowberto (:id metric))
              groups (dimension-group-names dims)]
          (testing "crowberto should see all dimensions including FK-joined tables"
            (is (seq dims))
            (is (contains? groups "Product"))
            (is (contains? groups "User"))))))))

(deftest dimension-mappings-filtered-in-lockstep-test
  (testing "dimension_mappings are filtered in lockstep with dimensions"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      ;; Establish dimensions
      (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric)))
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
        (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
        (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
              dim-ids  (into #{} (map :id) (:dimensions response))
              mapping-dim-ids (into #{} (map :dimension_id) (:dimension_mappings response))]
          (testing "every mapping references an existing dimension"
            (is (every? #(contains? dim-ids %) mapping-dim-ids)))
          (testing "every dimension has a mapping"
            (is (every? #(contains? mapping-dim-ids %) dim-ids))))))))

(deftest dimension-value-endpoint-rejects-filtered-dimension-test
  (testing "Dimension value endpoint returns 400 for a dimension the user can't access"
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      (metrics.tu/store-every-reachable-dimension! (:id metric))
      ;; Establish dimensions as superuser
      (let [all-response (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric)))
            ;; Find a dimension from the Product group (FK-joined from Products table)
            product-dim (->> (:dimensions all-response)
                             (filter #(= "Product" (get-in % [:group :display_name])))
                             first)]
        (when product-dim
          ;; Block access to Products table for rasta
          (mt/with-no-data-perms-for-all-users!
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/view-data :unrestricted)
            (data-perms/set-table-permission! (perms-group/all-users) (mt/id :orders) :perms/create-queries :query-builder)
            (testing "rasta should get 400 when requesting values for a filtered-out dimension"
              (mt/user-http-request :rasta :get 400
                                    (str "metric/" (:id metric)
                                         "/dimension/" (:id product-dim) "/values")))))))))

(deftest no-dimensions-passthrough-test
  (testing "Metric with no dimensions returns cleanly (no NPE)"
    (mt/with-temp [:model/Card metric {:name          "Empty Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}]
      ;; Don't trigger sync — dimensions should be nil/empty
      (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
        (is (contains? response :dimensions))))))

(deftest unresolvable-dimension-kept-test
  (testing "Dimensions without a resolvable field ID are conservatively kept"
    (let [fake-metric {:dimensions         [{:id "resolvable" :display-name "Tax"
                                             :sources [{:field-id (mt/id :orders :tax)}]}
                                            {:id "unresolvable" :display-name "Mystery"
                                             :sources []}]
                       :dimension_mappings [{:dimension-id "resolvable"
                                             :target [:field {} (mt/id :orders :tax)]}
                                            {:dimension-id "unresolvable"
                                             :target [:some-other-ref {}]}]}
          result      (mt/with-test-user :rasta
                        (metrics.perms/filter-dimensions-for-user fake-metric))]
      (testing "unresolvable dimension is preserved"
        (is (= #{"Tax" "Mystery"}
               (internal-dimension-names (:dimensions result)))))
      (testing "both mappings are preserved"
        (is (= #{"resolvable" "unresolvable"}
               (into #{} (map :dimension-id) (:dimension_mappings result))))))))

;;; ------------------------------------------------- Batch Variant -------------------------------------------------

(deftest filter-dimensions-for-user-batch-preserves-order-and-filters-per-metric-test
  (testing "batch returns one result per input metric, in order, filtered independently"
    (let [m1 {:dimensions         [{:id "tax" :display-name "Tax"
                                    :sources [{:field-id (mt/id :orders :tax)}]}]
              :dimension_mappings [{:dimension-id "tax" :target [:field {} (mt/id :orders :tax)]}]}
          m2 {:dimensions         [{:id "mystery" :display-name "Mystery" :sources []}]
              :dimension_mappings [{:dimension-id "mystery" :target [:some-other-ref {}]}]}
          batched (mt/with-test-user :rasta
                    (metrics.perms/filter-dimensions-for-user-batch [m1 m2]))]
      (is (= 2 (count batched)))
      (testing "resolvable, accessible field is kept on the first metric"
        (is (= ["tax"] (mapv :id (:dimensions (first batched))))))
      (testing "unresolvable field is conservatively kept on the second metric"
        (is (= ["mystery"] (mapv :id (:dimensions (second batched))))))
      (testing "batch matches mapping the single-metric fn over each"
        (is (= (mt/with-test-user :rasta
                 (mapv metrics.perms/filter-dimensions-for-user [m1 m2]))
               batched))))))

(deftest filter-dimensions-for-user-batch-memoizes-table-access-test
  (testing "table access is checked once per (db,table) across the whole batch, not per dimension"
    (let [fid-tax   (mt/id :orders :tax)
          fid-total (mt/id :orders :total)
          mk        (fn [] {:dimensions         [{:id "d-tax" :sources [{:field-id fid-tax}]}
                                                 {:id "d-total" :sources [{:field-id fid-total}]}]
                            :dimension_mappings [{:dimension-id "d-tax" :target [:field {} fid-tax]}
                                                 {:dimension-id "d-total" :target [:field {} fid-total]}]})
          calls     (atom 0)]
      ;; Two metrics × two dimensions all live on the Orders table, and their Tables are answered together, so the
      ;; access check must fire exactly once.
      (mt/with-test-user :rasta
        (let [table-permissions-for-user (mt/original-fn #'perms/table-permissions-for-user)]
          (mt/with-dynamic-fn-redefs [perms/table-permissions-for-user (fn [& args]
                                                                         (swap! calls inc)
                                                                         (apply table-permissions-for-user args))]
            (metrics.perms/filter-dimensions-for-user-batch [(mk) (mk)]))))
      (is (= 1 @calls)))))

(deftest dimension-mapping-source-field-permissions-test
  (testing "A dimension mapping requires access to its FK source field"
    (let [mapping {:target [:field {:source-field (mt/id :orders :user_id)}
                            (mt/id :people :state)]}]
      (mt/with-test-user :rasta
        (is (true? (permissions.metric/can-use-dimension-mapping? (mt/metadata-provider) (mt/id) mapping))))
      (mt/with-temp-vals-in-db :model/Field (mt/id :orders :user_id) {:visibility_type :sensitive}
        (mt/with-test-user :rasta
          (is (false? (permissions.metric/can-use-dimension-mapping? (mt/metadata-provider) (mt/id) mapping)))))
      (mt/with-temp-vals-in-db :model/Field (mt/id :people :state) {:visibility_type :hidden}
        (mt/with-test-user :rasta
          (is (false? (permissions.metric/can-use-dimension-mapping? (mt/metadata-provider) (mt/id) mapping))))))))

(deftest invalid-dimension-mapping-targets-test
  (testing "Unresolved and malformed field targets fail closed"
    (let [field-id (mt/id :orders :user_id)]
      (doseq [target [[:field {} "USER_ID"]
                      [:field {:source-field field-id} "USER_ID"]
                      [:field {} Integer/MAX_VALUE]
                      [:field {} field-id :extra]
                      [:field {}]
                      [:field [] field-id]]]
        (is (false? (permissions.metric/can-use-dimension-mapping?
                     (mt/metadata-provider)
                     (mt/id)
                     {:target target})))))))

(deftest dimension-mapping-permission-uses-metadata-provider-cache-test
  (testing "Permission checks reuse cached field metadata"
    (let [provider        (mt/metadata-provider)
          source-field-id (mt/id :orders :user_id)
          target-field-id (mt/id :people :state)
          mapping         {:target [:field {:source-field source-field-id} target-field-id]}]
      (lib.metadata/field provider source-field-id)
      (lib.metadata/field provider target-field-id)
      (mt/with-test-user :crowberto
        (t2/with-call-count [call-count]
          (is (true? (permissions.metric/can-use-dimension-mapping? provider (mt/id) mapping)))
          (is (zero? (call-count))))))))
