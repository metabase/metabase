(ns metabase.lib.drill-thru.fk-details-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing use-fixtures]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.drill-thru.test-util :as lib.drill-thru.tu]
   [metabase.lib.drill-thru.test-util.canned :as canned]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.metadata-providers.merged-mock :as merged-mock]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(use-fixtures :each lib.drill-thru.tu/with-native-card-id)

(deftest ^:parallel fk-details-availability-test
  (testing "FK details is available for cell clicks on non-NULL FKs"
    (canned/canned-test
     :drill-thru/fk-details
     (fn [test-case context {:keys [click column-type]}]
       (and (= click :cell)
            (= column-type :fk)
            (not (:native? test-case))
            (not= (:value context) :null))))))

(deftest ^:parallel returns-fk-details-test-1
  (lib.drill-thru.tu/test-returns-drill
   {:drill-type  :drill-thru/fk-details
    :click-type  :cell
    :query-type  :unaggregated
    :column-name "PRODUCT_ID"
    :expected    {:type      :drill-thru/fk-details
                  :object-id (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "PRODUCT_ID"])
                  :many-pks? false}}))

(deftest ^:parallel returns-fk-details-test-2
  (lib.drill-thru.tu/test-returns-drill
   {:drill-type  :drill-thru/fk-details
    :click-type  :cell
    :query-type  :unaggregated
    :column-name "USER_ID"
    :expected    {:type      :drill-thru/fk-details
                  :object-id (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "USER_ID"])
                  :many-pks? false}}))

(deftest ^:parallel do-not-return-fk-details-for-non-fk-column-test
  (testing "fk-details should not get returned for non-fk column (#34441)"
    (lib.drill-thru.tu/test-drill-not-returned
     {:click-type  :cell
      :query-type  :aggregated
      :column-name "max"
      :drill-type  :drill-thru/fk-details})))

(deftest ^:parallel apply-fk-details-test
  (testing "fk-details should create a correct query for fk target table (#34383)"
    (let [column-value (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "PRODUCT_ID"])]
      (lib.drill-thru.tu/test-drill-application
       {:click-type     :cell
        :query-type     :unaggregated
        :column-name    "PRODUCT_ID"
        :drill-type     :drill-thru/fk-details
        :expected       {:lib/type  :metabase.lib.drill-thru/drill-thru
                         :type      :drill-thru/fk-details
                         :column    {:name "PRODUCT_ID"}
                         :object-id column-value
                         :many-pks? false}
        :expected-query {:stages [{:source-table (meta/id :products)
                                   :filters      [[:= {}
                                                   [:field {} (meta/id :products :id)]
                                                   column-value]]}]}}))))

(deftest ^:parallel apply-fk-details-test-2
  (testing "fk-details should create a correct query for fk target table (#34383)"
    (let [column-value (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "USER_ID"])]
      (lib.drill-thru.tu/test-drill-application
       {:click-type     :cell
        :query-type     :unaggregated
        :column-name    "USER_ID"
        :drill-type     :drill-thru/fk-details
        :expected       {:lib/type  :metabase.lib.drill-thru/drill-thru
                         :type      :drill-thru/fk-details
                         :column    {:name "USER_ID"}
                         :object-id column-value
                         :many-pks? false}
        :expected-query {:stages [{:source-table (meta/id :people)
                                   :filters      [[:= {}
                                                   [:field {} (meta/id :people :id)]
                                                   column-value]]}]}}))))

(deftest ^:parallel apply-fk-details-required-filter-test
  (let [people-with    (fn [required-filter]
                         (lib.tu/merged-mock-metadata-provider
                          meta/metadata-provider
                          {:tables [(merge {:id (meta/id :people)} required-filter)]}))
        view-details   (fn [query]
                         (lib/drill-thru query -1 nil {:lib/type  :metabase.lib.drill-thru/drill-thru
                                                       :type      :drill-thru/fk-details
                                                       :column    (lib.metadata/field query (meta/id :orders :user-id))
                                                       :object-id 7
                                                       :many-pks? false}))
        drill-query    (fn [mp]
                         (view-details (lib/query mp (lib.metadata/table mp (meta/id :orders)))))
        id-filter      [:= {} [:field {} (meta/id :people :id)] 7]
        required-field {:required-filter-field-id (meta/id :people :created-at)}
        default-value  {:required-filter-default {:type "filter", :operator "time-interval", :args [-30 "day"]}}]
    (testing "the target table's required filter is added with its default value"
      (is (=? [id-filter
               [:time-interval {} [:field {} (meta/id :people :created-at)] -30 :day]]
              (lib/filters (drill-query (people-with (merge required-field default-value)))))))
    (testing "a required filter with no default value adds no filter"
      (is (=? [id-filter]
              (lib/filters (drill-query (people-with required-field))))))
    (testing "a target table with no required filter gets no extra filter"
      (is (=? [id-filter]
              (lib/filters (drill-query (people-with {}))))))
    (testing "a query that starts from the target table and has no filter on the required field gets no extra filter"
      (let [mp    (people-with (merge required-field default-value))
            query (-> (lib/query mp (lib.metadata/table mp (meta/id :people)))
                      (lib/join (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                                 [(lib/= (lib.metadata/field mp (meta/id :people :id))
                                                         (lib.metadata/field mp (meta/id :orders :user-id)))])))]
        (is (=? [id-filter]
                (lib/filters (view-details query))))))))

(deftest ^:parallel fk-details-on-model-test
  (testing "FK details drill should work correctly for native query models (#35689)"
    (let [native-metadata   (fn [col]
                              (-> col
                                  (assoc :lib/source :source/native)
                                  (dissoc :id :table-id)))
          orders-id         (native-metadata (meta/field-metadata :orders :id))
          orders-user-id    (native-metadata (meta/field-metadata :orders :user-id))
          orders-product-id (native-metadata (meta/field-metadata :orders :product-id))
          query             (lib/native-query meta/metadata-provider
                                              "SELECT id, user_id, product_id FROM ORDERS LIMIT 10;"
                                              {:lib/type :metadata/results
                                               :columns  [orders-id orders-user-id orders-product-id]}
                                              nil)
          context           {:column     orders-user-id
                             :column-ref (lib/ref orders-user-id)
                             :value      1
                             :row        [{:column     orders-id
                                           :column-ref (lib/ref orders-id)
                                           :value      6}
                                          {:column     orders-user-id
                                           :column-ref (lib/ref orders-user-id)
                                           :value      1}
                                          {:column     orders-product-id
                                           :column-ref (lib/ref orders-product-id)
                                           :value      60}]}
          drills            (lib/available-drill-thrus query context)
          fk-details-drill  (m/find-first #(= (:type %) :drill-thru/fk-details)
                                          drills)]
      (testing "Drill should be returned"
        (is (=? {:lib/type  :metabase.lib.drill-thru/drill-thru
                 :type      :drill-thru/fk-details
                 :column    {:name "USER_ID"}
                 :object-id 1
                 :many-pks? false}
                fk-details-drill)))
      (when fk-details-drill
        (testing "Drill application"
          (testing "Should introduce another query stage"
            (is (=? {:stages [{:lib/type :mbql.stage/mbql,
                               :source-table (meta/id :people)
                               :filters [[:= {}
                                          [:field {} (meta/id :people :id)]
                                          1]]}]}
                    (lib/drill-thru query -1 nil fk-details-drill)))))))))

(deftest ^:parallel do-not-return-fk-details-for-nil-test
  (testing "do not return fk-details drills for nil cell values (#36133)"
    (let [query   (lib/query meta/metadata-provider (meta/table-metadata :orders))
          context {:column     (meta/field-metadata :orders :product-id)
                   :column-ref (lib/ref (meta/field-metadata :orders :product-id))
                   :value      :null
                   :row        [{:column     (meta/field-metadata :orders :product-id)
                                 :column-ref (lib/ref (meta/field-metadata :orders :product-id))
                                 :value      nil}]}]
      (is (not (m/find-first #(= (:type %) :drill-thru/fk-details)
                             (lib/available-drill-thrus query -1 context)))))))

`preserve-filters-for-other-fks-forming-multi-column-pk-test
(deftest ^:parallel preserve-filters-for-other-fks-forming-multi-column-pk-test
  (testing "with multiple FKs forming a multi-column PK on another table"
    (let [provider (merged-mock/merged-mock-metadata-provider
                    meta/metadata-provider
                    {:fields [;; Make Checkins.VENUE_ID + Checkins.USER_ID into a two-part primary key.
                              ;; Turn Checkins.ID into a basic numeric field.
                              {:id                 (meta/id :checkins :id)
                               :semantic-type      :type/Quantity}
                              {:id                 (meta/id :checkins :venue-id)
                               :semantic-type      :type/PK
                               :fk-target-field-id nil}
                              {:id                 (meta/id :checkins :user-id)
                               :semantic-type      :type/PK
                               :fk-target-field-id nil}
                              ;; Then turn Orders.USER_ID and Orders.PRODUCT_ID into FKs pointing at Checkins.
                              {:id                 (meta/id :orders :user-id)
                               :semantic-type      :type/FK
                               :fk-target-field-id (meta/id :checkins :user-id)}
                              {:id                 (meta/id :orders :product-id)
                               :semantic-type      :type/FK
                               :fk-target-field-id (meta/id :checkins :venue-id)}]})
          ;; Then we can treat them as a two-part FK aimed at a two-part PK.
          query          (-> (lib/query provider (meta/table-metadata :orders))
                             ;; This filter should get removed when filtering by the FK.
                             (lib/filter (lib/= (meta/field-metadata :orders :quantity) 1)))
          venue-id       (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "PRODUCT_ID"])
          user-id        (get-in lib.drill-thru.tu/test-queries ["ORDERS" :unaggregated :row "USER_ID"])
          exp-user-id    [:field {} (lib.drill-thru.tu/field-key= "USER_ID"  (meta/id :checkins :user-id))]
          exp-venue-id   [:field {} (lib.drill-thru.tu/field-key= "VENUE_ID" (meta/id :checkins :venue-id))]]
      (testing "work as normal with no related filter"
        (lib.drill-thru.tu/test-drill-application
         {:column-name    "PRODUCT_ID"
          :click-type     :cell
          :query-type     :unaggregated
          :custom-query   query
          :drill-type     :drill-thru/fk-details
          :expected       {:type            :drill-thru/fk-details
                           :column          {:name "PRODUCT_ID"}
                           :object-id       venue-id
                           ;; TODO: This field actually refers to the source table, not the target one. Is that right?
                           ;; Tech Debt Issue: #39409
                           :many-pks?       false}
          :expected-query {:stages [{:filters [[:= {} exp-venue-id venue-id]]}]}}))
      (testing "preserve any existing filter for another PK on the same table"
        (testing "existing USER_ID, new \"VENUE_ID\" (really PRODUCT_ID)"
          (letfn [(filtered-user [query]
                    (lib/filter query (lib/= (lib.metadata/field query (meta/id :orders :user-id)) user-id)))]
            (lib.drill-thru.tu/test-drill-application
             {:column-name    "PRODUCT_ID"
              :click-type     :cell
              :query-type     :unaggregated
              :custom-query   (filtered-user query)
              :custom-native  (-> query lib.drill-thru.tu/->native-wrapped filtered-user)
              :drill-type     :drill-thru/fk-details
              :expected       {:type      :drill-thru/fk-details
                               :column    {:name "PRODUCT_ID"}
                               :object-id venue-id
                               :many-pks? false}
              :expected-query
              {:stages [{:filters [[:= {} exp-user-id  user-id]
                                   [:= {} exp-venue-id venue-id]]}]}})))
        (testing "existing \"VENUE_ID\" (really PRODUCT_ID), new USER_ID"
          (letfn [(filtered-venue [query]
                    (lib/filter query (lib/= (lib.metadata/field query (meta/id :orders :product-id))
                                             venue-id)))]
            (lib.drill-thru.tu/test-drill-application
             {:column-name    "USER_ID"
              :click-type     :cell
              :query-type     :unaggregated
              :custom-query   (filtered-venue query)
              :custom-native  (-> query lib.drill-thru.tu/->native-wrapped filtered-venue)
              :drill-type     :drill-thru/fk-details
              :expected       {:type      :drill-thru/fk-details
                               :column    {:name "USER_ID"}
                               :object-id user-id
                               :many-pks? false}
              :expected-query
              {:stages [{:filters [[:= {} exp-venue-id venue-id]
                                   [:= {} exp-user-id  user-id]]}]}})))))))

(deftest ^:parallel fk-details-with-compound-or-filter-test
  (testing "fk-details drill applies when the query has an OR filter (#85717)"
    (let [query     (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                        (lib/filter (lib/or (lib/> (meta/field-metadata :orders :total) 100)
                                            (lib/> (meta/field-metadata :orders :tax) 2))))
          column    (meta/field-metadata :orders :product-id)
          context   {:column     column
                     :column-ref (lib/ref column)
                     :value      1
                     :row        [{:column column :column-ref (lib/ref column) :value 1}]}
          drill     (m/find-first #(= (:type %) :drill-thru/fk-details)
                                  (lib/available-drill-thrus query -1 context))]
      (is (some? drill))
      (is (=? {:stages [{:source-table (meta/id :products)
                         :filters      [[:= {} [:field {} (meta/id :products :id)] 1]]}]}
              (lib/drill-thru query -1 nil drill))))))

(deftest ^:parallel do-not-return-fk-details-without-fk-target-test
  (testing "fk-details queries the FK's target table, so it is not returned for a :type/FK column with no target"
    (let [no-target (merged-mock/merged-mock-metadata-provider
                     meta/metadata-provider
                     {:fields [{:id (meta/id :orders :user-id), :fk-target-field-id nil}]})
          drills    (fn [provider]
                      (let [query  (lib/query provider (meta/table-metadata :orders))
                            column (m/find-first #(= (:name %) "USER_ID") (lib/returned-columns query))]
                        (is (=? {:semantic-type :type/FK} column))
                        (into #{}
                              (map :type)
                              (lib/available-drill-thrus query -1 {:column     column
                                                                   :column-ref (lib/ref column)
                                                                   :value      1}))))]
      (is (contains? (drills meta/metadata-provider) :drill-thru/fk-details))
      (is (not (contains? (drills no-target) :drill-thru/fk-details))))))
