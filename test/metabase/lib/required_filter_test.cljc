(ns metabase.lib.required-filter-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.lib.util :as lib.util]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(def ^:private segment-id 100)

(def ^:private thirty-days {:type "relative-date", :value -30, :unit "day"})

;;; The default segment filters on `created_at`, so it doubles as the "only filter is inside a segment" case.
(def ^:private base-provider
  (lib.tu/mock-metadata-provider
   (lib.tu/metadata-provider-with-mock-cards)
   {:segments [{:id         segment-id
                :name       "Since 2000"
                :table-id   (meta/id :orders)
                :definition (:query (lib.tu.macros/mbql-query orders
                                      {:filter [:> $created-at "2000-01-01"]}))}]}))

(defn- provider
  "`base-provider` with a required filter rule on `orders`. `table` is merged into the Table, `fields` into the Fields."
  ([] (provider {}))
  ([table] (provider table []))
  ([table fields]
   (lib.tu/merged-mock-metadata-provider
    base-provider
    {:tables [(merge {:id                       (meta/id :orders)
                      :required-filter-field-id (meta/id :orders :created-at)
                      :required-filter-default  thirty-days
                      :default-segment-id       segment-id}
                     table)]
     :fields fields})))

(defn- field [mp table-key field-key]
  (lib.metadata/field mp (meta/id table-key field-key)))

(defn- orders-query [mp]
  (lib/query mp (lib.metadata/table mp (meta/id :orders))))

(defn- self-join-query [mp]
  (-> (orders-query mp)
      (lib/join (-> (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                     [(lib/= (field mp :orders :id) (field mp :orders :id))])
                    (lib/with-join-alias "Orders 2")))))

(defn- cases
  "Queries on `mp`, each with whether it violates the rule on `orders`. `:own-filter?` says whether a filter refers to
  `created_at` of `orders` itself."
  [mp]
  (let [created-at (field mp :orders :created-at)
        quantity   (field mp :orders :quantity)]
    [{:desc      "no filter"
      :query     (orders-query mp)
      :violates? true}
     {:desc      "a filter on created_at"
      :query     (lib/filter (orders-query mp) (lib/> created-at "1900-01-01"))
      :violates? false}
     {:desc      "a filter on another column only"
      :query     (lib/filter (orders-query mp) (lib/= quantity 1))
      :violates? false}
     {:desc      "created_at only inside a segment"
      :query     (lib/filter (orders-query mp) (lib.metadata/segment mp segment-id))
      :violates? false}
     {:desc      "created_at only in a second stage after an aggregation"
      :query     (let [q (-> (orders-query mp)
                             (lib/aggregate (lib/count))
                             (lib/breakout created-at)
                             lib/append-stage)
                       col (some #(when (= "CREATED_AT" (:name %)) %) (lib/filterable-columns q))]
                   (lib/filter q (lib/> col "1900-01-01")))
      :violates? true}
     {:desc      "created_at only on a self-joined copy"
      :query     (lib/filter (self-join-query mp)
                             (lib/> (lib/with-join-alias created-at "Orders 2") "1900-01-01"))
      :violates? false
      :own-filter? false}
     {:desc      "created_at only through an implicit join"
      :query     (lib/filter (orders-query mp)
                             [:> {:lib/uuid (str (random-uuid))}
                              [:field {:lib/uuid     (str (random-uuid))
                                       :base-type    :type/DateTimeWithLocalTZ
                                       :source-field (meta/id :orders :id)}
                               (meta/id :orders :created-at)]
                              "1900-01-01"])
      :violates? false
      :own-filter? false}
     {:desc      "created_at by name"
      :query     (lib/filter (orders-query mp)
                             [:> {:lib/uuid (str (random-uuid))}
                              [:field {:lib/uuid  (str (random-uuid))
                                       :base-type :type/DateTimeWithLocalTZ}
                               "CREATED_AT"]
                              "1900-01-01"])
      :violates? false
      :own-filter? true}
     {:desc      "created_at inside OR"
      :query     (lib/filter (orders-query mp)
                             (lib/or (lib/> created-at "1900-01-01") (lib/= quantity 1)))
      :violates? false
      :own-filter? true}
     {:desc      "created_at inside NOT"
      :query     (lib/filter (orders-query mp) (lib/not (lib/> created-at "1900-01-01")))
      :violates? false
      :own-filter? true}
     {:desc      "a parameter on created_at and no filter"
      :query     (lib/with-parameters (orders-query mp)
                   [{:id     "date"
                     :type   :date/all-options
                     :target [:dimension [:field (meta/id :orders :created-at) nil]]
                     :value  "past30days"}])
      :violates? true}
     {:desc      "orders only joined into a query on products"
      :query     (-> (lib/query mp (lib.metadata/table mp (meta/id :products)))
                     (lib/join (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                                [(lib/= (field mp :products :id)
                                                        (field mp :orders :product-id))])))
      :violates? false}
     {:desc      "a query on a card on orders"
      :query     (lib/query mp (lib.metadata/card mp (:id (:orders (lib.tu/mock-cards)))))
      :violates? false}
     {:desc      "a native query"
      :query     (lib/native-query mp "SELECT * FROM ORDERS")
      :violates? false}]))

(deftest ^:parallel required-filter-violation-test
  (let [mp (provider)]
    (doseq [{:keys [desc query violates?]} (cases mp)]
      (testing desc
        (is (= (when violates?
                 {:table (lib.metadata/table mp (meta/id :orders))
                  :field (field mp :orders :created-at)})
               (lib/required-filter-violation query)))))))

(deftest ^:parallel rule-not-in-effect-test
  (doseq [[desc mp] [["the required field is inactive"
                      (provider {} [{:id (meta/id :orders :created-at), :active false}])]
                     ["the required field is sensitive"
                      (provider {} [{:id (meta/id :orders :created-at), :visibility-type :sensitive}])]
                     ["the required field is retired"
                      (provider {} [{:id (meta/id :orders :created-at), :visibility-type :retired}])]
                     ["the required field is not in the metadata"
                      (provider {:required-filter-field-id 999999})]
                     ["the Table has no rule"
                      (provider {:required-filter-field-id nil, :required-filter-default nil})]]]
    (testing desc
      (is (nil? (lib/required-filter-violation (orders-query mp))))
      (testing "apply-new-query-defaults adds the segment only"
        (let [result (lib/apply-new-query-defaults (orders-query mp))]
          (is (=? {:query {:stages [{:filters [[:segment {} segment-id]]}]}}
                  result))
          (is (not (contains? result :needs-value))))))))

(deftest ^:parallel required-filter-violation-error-test
  (let [e (lib/required-filter-violation-error (lib/required-filter-violation (orders-query (provider))))]
    (testing "the message names the Table and no field"
      (is (= "Queries on Orders need a filter." (ex-message e)))
      (is (=? {:status-code 400
               :table-id    (meta/id :orders)
               :field-id    (symbol "nil #_\"key is not present.\"")
               :type        keyword?}
              (ex-data e))))))

(deftest ^:parallel apply-new-query-defaults-test
  (let [created-at-ref [:field {} (meta/id :orders :created-at)]]
    (testing "a new query gets the default filter and the segment"
      (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                           [:time-interval {} created-at-ref -30 :day]]}]}}
              (lib/apply-new-query-defaults (orders-query (provider))))))
    (testing "no default segment: only the default filter is added"
      (is (=? {:query {:stages [{:filters [[:time-interval {} created-at-ref -30 :day]]}]}}
              (lib/apply-new-query-defaults (orders-query (provider {:default-segment-id nil}))))))
    (testing "a default segment that is not in the metadata: only the default filter is added"
      (is (=? {:query {:stages [{:filters [[:time-interval {} created-at-ref -30 :day]]}]}}
              (lib/apply-new-query-defaults (orders-query (provider {:default-segment-id 999999}))))))
    (testing "an offset passes through"
      (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                           [:relative-time-interval {} created-at-ref -3 :month -1 :year]]}]}}
              (lib/apply-new-query-defaults
               (orders-query (provider {:required-filter-default {:type         "relative-date"
                                                                  :value        -3
                                                                  :unit         "month"
                                                                  :offset_value -1
                                                                  :offset_unit  "year"}}))))))
    (testing "include_current passes through"
      (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                           [:time-interval {:include-current true} created-at-ref -30 :day]]}]}}
              (lib/apply-new-query-defaults
               (orders-query (provider {:required-filter-default (assoc thirty-days :include_current true)}))))))
    (testing "no default value: the segment is added, and it satisfies the rule"
      (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
               :needs-value (symbol "nil #_\"key is not present.\"")}
              (lib/apply-new-query-defaults (orders-query (provider {:required-filter-default nil}))))))
    (testing "no default value and no default segment: nothing is added, and the field needs a value"
      (let [query (orders-query (provider {:required-filter-default nil, :default-segment-id nil}))]
        (is (=? {:query       query
                 :needs-value {:table {:id (meta/id :orders)}
                               :field {:id (meta/id :orders :created-at)}}}
                (lib/apply-new-query-defaults query)))))
    (testing "a default on a field that is not temporal: the field needs a value"
      (let [query (orders-query (provider {:required-filter-field-id (meta/id :orders :quantity)
                                           :default-segment-id       nil}))]
        (is (=? {:query       query
                 :needs-value {:field {:id (meta/id :orders :quantity)}}}
                (lib/apply-new-query-defaults query)))))
    (testing "a default on a time field: the field needs a value"
      (let [query (orders-query (provider {:default-segment-id nil}
                                          [{:id (meta/id :orders :created-at), :effective-type :type/Time}]))]
        (is (=? {:query       query
                 :needs-value {:field {:id (meta/id :orders :created-at)}}}
                (lib/apply-new-query-defaults query)))))
    (testing "a query with a filter on another column gets both"
      (let [mp (provider)]
        (is (=? {:query {:stages [{:filters [[:= {} [:field {} (meta/id :orders :quantity)] 1]
                                             [:segment {} segment-id]
                                             [:time-interval {} created-at-ref -30 :day]]}]}}
                (lib/apply-new-query-defaults
                 (lib/filter (orders-query mp) (lib/= (field mp :orders :quantity) 1)))))))
    (testing "a query with a segment gets the default filter"
      (let [mp (provider)]
        (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                             [:time-interval {} created-at-ref -30 :day]]}]}}
                (lib/apply-new-query-defaults
                 (lib/filter (orders-query mp) (lib.metadata/segment mp segment-id)))))))
    (testing "a query with a filter on the required field gets the segment and no second filter on it"
      (let [mp (provider)]
        (is (=? {:query {:stages [{:filters [[:> {} created-at-ref "1900-01-01"]
                                             [:segment {} segment-id]]}]}}
                (lib/apply-new-query-defaults
                 (lib/filter (orders-query mp) (lib/> (field mp :orders :created-at) "1900-01-01")))))))
    (testing "a field that is not visible gets no default filter"
      (testing "and the segment satisfies the rule"
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value (symbol "nil #_\"key is not present.\"")}
                (lib/apply-new-query-defaults (orders-query (provider)) (constantly false)))))
      (testing "and with no segment the field needs a value"
        (let [query (orders-query (provider {:default-segment-id nil}))]
          (is (=? {:query query, :needs-value {:field {:id (meta/id :orders :created-at)}}}
                  (lib/apply-new-query-defaults query (constantly false)))))))
    (testing "nothing is added to a query that only joins orders in"
      (let [mp    (provider)
            query (-> (lib/query mp (lib.metadata/table mp (meta/id :products)))
                      (lib/join (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                                 [(lib/= (field mp :products :id)
                                                         (field mp :orders :product-id))])))]
        (is (= {:query query} (lib/apply-new-query-defaults query)))))))

(deftest ^:parallel apply-new-query-defaults-satisfies-the-rule-test
  (let [mp (provider)]
    (doseq [{:keys [desc query own-filter?]} (cases mp)
            :when (= (meta/id :orders) (lib.util/source-table-id query))]
      (testing desc
        (let [once (lib/apply-new-query-defaults query)]
          (is (not (contains? once :needs-value)))
          (is (nil? (lib/required-filter-violation (:query once))))
          (when (some? own-filter?)
            (testing "the default filter is added unless a filter is on created_at of orders itself"
              (is (= (not own-filter?)
                     (boolean (some #(= :time-interval (first %)) (lib/filters (:query once) 0)))))))
          (testing "applying the defaults twice is the same as once"
            (is (= once (lib/apply-new-query-defaults (:query once))))))))))

(deftest ^:parallel apply-required-filter-default-test
  (let [created-at-ref [:field {} (meta/id :orders :created-at)]]
    (testing "adds the default filter and no segment"
      (let [result (lib/apply-required-filter-default (orders-query (provider)))]
        (is (=? {:query {:stages [{:filters [[:time-interval {} created-at-ref -30 :day]]}]}}
                result))
        (is (= 1 (count (lib/filters (:query result)))))))
    (testing "no default value: adds nothing, and the field needs a value"
      (let [query (orders-query (provider {:required-filter-default nil}))]
        (is (=? {:query       query
                 :needs-value {:table {:id (meta/id :orders)}
                               :field {:id (meta/id :orders :created-at)}}}
                (lib/apply-required-filter-default query)))))
    (testing "a field that is not visible: adds nothing, and the field needs a value"
      (let [query (orders-query (provider))]
        (is (=? {:query query, :needs-value {:field {:id (meta/id :orders :created-at)}}}
                (lib/apply-required-filter-default query (constantly false))))))
    (testing "a query with a filter on any column gets none"
      (let [mp (provider)]
        (doseq [filter-clause [(lib/> (field mp :orders :created-at) "1900-01-01")
                               (lib/= (field mp :orders :quantity) 1)]]
          (let [query (lib/filter (orders-query mp) filter-clause)]
            (is (= {:query query} (lib/apply-required-filter-default query)))))))))

(deftest ^:parallel required-filter-rule-test
  (let [created-at-ref [:field {} (meta/id :orders :created-at)]]
    (testing "the field, the filter of its default value and the segment"
      (is (=? {:field          {:id (meta/id :orders :created-at)}
               :default-filter [:time-interval {} created-at-ref -30 :day]
               :segment        {:id segment-id}}
              (lib/required-filter-rule (orders-query (provider))))))
    (testing "no default value that fits the field: no filter"
      (is (= #{:field :segment}
             (set (keys (lib/required-filter-rule (orders-query (provider {:required-filter-default nil}))))))))
    (testing "the rule is not in effect: the segment only"
      (is (= #{:segment}
             (set (keys (lib/required-filter-rule
                         (orders-query (provider {} [{:id              (meta/id :orders :created-at)
                                                      :visibility-type :sensitive}]))))))))
    (testing "the Table has no rule and no default segment"
      (is (nil? (lib/required-filter-rule
                 (orders-query (provider {:required-filter-field-id nil, :default-segment-id nil}))))))))

(deftest ^:parallel required-filter-clause?-test
  (let [mp       (provider)
        quantity (field mp :orders :quantity)
        query    (:query (lib/apply-new-query-defaults (orders-query mp)))
        segment  (lib.metadata/segment mp segment-id)]
    (testing "the only filter is the required filter, on any column or a segment"
      (doseq [[desc only-filter] [["a filter on the required field" (lib/> (field mp :orders :created-at) "1900-01-01")]
                                  ["a filter on another column" (lib/= quantity 1)]
                                  ["a segment" segment]]]
        (testing desc
          (let [query (lib/filter (orders-query mp) only-filter)]
            (is (true? (lib/required-filter-clause? query 0 (first (lib/filters query 0)))))))))
    (testing "with two filters, neither is the required filter"
      (let [filters (lib/filters query 0)]
        (is (= 2 (count filters)))
        (doseq [filter-clause filters]
          (is (false? (lib/required-filter-clause? query 0 filter-clause))))))
    (testing "a filter in a later stage is not the required filter"
      (let [query (lib/append-stage query)
            col   (some #(when (= "CREATED_AT" (:name %)) %) (lib/filterable-columns query))
            query (lib/filter query (lib/> col "1900-01-01"))]
        (is (false? (lib/required-filter-clause? query 1 (first (lib/filters query 1)))))))
    (testing "the Table has no rule"
      (let [mp    (provider {:required-filter-field-id nil, :required-filter-default nil})
            query (lib/filter (orders-query mp) (lib/> (field mp :orders :created-at) "1900-01-01"))]
        (is (false? (lib/required-filter-clause? query 0 (first (lib/filters query 0)))))))))

(deftest ^:parallel pre-existing-for-table?-test
  (let [table {:id (meta/id :orders), :required-filter-set-at "2026-12-01T00:00:00Z"}]
    (testing "created before the rule, and the stored query reads from the Table"
      (is (true? (lib/pre-existing-for-table? table "2026-11-30T23:30:00Z" (meta/id :orders)))))
    (testing "created at or after the rule"
      (is (false? (lib/pre-existing-for-table? table "2026-12-01T00:00:00Z" (meta/id :orders))))
      (is (false? (lib/pre-existing-for-table? table "2026-12-01T00:30:00Z" (meta/id :orders)))))
    (testing "timestamps with different offsets compare as instants"
      (is (true? (lib/pre-existing-for-table? table "2026-12-01T00:30:00+01:00" (meta/id :orders)))))
    ;; the JVM cases are in metabase.lib-be.required-filter-test, under a JVM zone other than UTC
    #?(:cljs
       (testing "a timestamp with no offset is read as UTC"
         (is (true? (lib/pre-existing-for-table? table "2026-11-30T23:30:00" (meta/id :orders))))
         (is (false? (lib/pre-existing-for-table? table "2026-12-01T00:30:00" (meta/id :orders))))))
    (testing "the stored query reads from another Table, or from no Table"
      (is (false? (lib/pre-existing-for-table? table "2026-11-30T23:30:00Z" (meta/id :products))))
      (is (false? (lib/pre-existing-for-table? table "2026-11-30T23:30:00Z" nil))))
    (testing "the Table has no rule, or the question no created-at"
      (is (false? (lib/pre-existing-for-table? (dissoc table :required-filter-set-at)
                                               "2026-11-30T23:30:00Z"
                                               (meta/id :orders))))
      (is (false? (lib/pre-existing-for-table? table nil (meta/id :orders)))))))

(deftest ^:parallel pre-existing-question?-test
  (let [mp       (provider {:required-filter-set-at "2026-12-11T10:00:00Z"})
        orders   (orders-query mp)
        products (lib/query mp (lib.metadata/table mp (meta/id :products)))]
    (testing "the edit and the stored query both start from the Table"
      (is (true? (lib/pre-existing-question? orders "2026-12-10T10:00:00Z" orders))))
    (testing "the stored query starts from another Table"
      (is (false? (lib/pre-existing-question? orders "2026-12-10T10:00:00Z" products))))
    (testing "the edit starts from a Table with no rule"
      (is (false? (lib/pre-existing-question? products "2026-12-10T10:00:00Z" products))))))
