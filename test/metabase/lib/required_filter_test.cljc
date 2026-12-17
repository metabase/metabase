(ns metabase.lib.required-filter-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.string :as str]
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
  "Queries on `mp`, each with whether it violates the rule on `orders`."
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
      :violates? true}
     {:desc      "created_at only inside a segment"
      :query     (lib/filter (orders-query mp) (lib.metadata/segment mp segment-id))
      :violates? true}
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
      :violates? true}
     {:desc      "created_at only through an implicit join"
      :query     (lib/filter (orders-query mp)
                             [:> {:lib/uuid (str (random-uuid))}
                              [:field {:lib/uuid     (str (random-uuid))
                                       :base-type    :type/DateTimeWithLocalTZ
                                       :source-field (meta/id :orders :id)}
                               (meta/id :orders :created-at)]
                              "1900-01-01"])
      :violates? true}
     {:desc      "created_at by name"
      :query     (lib/filter (orders-query mp)
                             [:> {:lib/uuid (str (random-uuid))}
                              [:field {:lib/uuid  (str (random-uuid))
                                       :base-type :type/DateTimeWithLocalTZ}
                               "CREATED_AT"]
                              "1900-01-01"])
      :violates? false}
     {:desc      "created_at inside OR"
      :query     (lib/filter (orders-query mp)
                             (lib/or (lib/> created-at "1900-01-01") (lib/= quantity 1)))
      :violates? false}
     {:desc      "created_at inside NOT"
      :query     (lib/filter (orders-query mp) (lib/not (lib/> created-at "1900-01-01")))
      :violates? false}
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
  (let [mp (provider)
        e  (lib/required-filter-violation-error (lib/required-filter-violation (orders-query mp)))]
    (is (=? {:status-code 400
             :table-id    (meta/id :orders)
             :field-id    (meta/id :orders :created-at)
             :type        keyword?}
            (ex-data e)))
    (is (str/includes? (ex-message e) "Orders"))
    (is (str/includes? (ex-message e) "Created At"))))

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
    (testing "no default value: the segment is added, no filter, and the field needs a value"
      (let [mp     (provider {:required-filter-default nil})
            result (lib/apply-new-query-defaults (orders-query mp))]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:table {:id (meta/id :orders)}
                               :field {:id (meta/id :orders :created-at)}}}
                result))))
    (testing "a default on a field that is not temporal: the field needs a value"
      (let [mp (provider {:required-filter-field-id (meta/id :orders :quantity)})]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:field {:id (meta/id :orders :quantity)}}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "a default on a time field: the field needs a value"
      (let [mp (provider {} [{:id (meta/id :orders :created-at), :effective-type :type/Time}])]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:field {:id (meta/id :orders :created-at)}}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "nothing is added to a query that only joins orders in"
      (let [mp    (provider)
            query (-> (lib/query mp (lib.metadata/table mp (meta/id :products)))
                      (lib/join (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                                 [(lib/= (field mp :products :id)
                                                         (field mp :orders :product-id))])))]
        (is (= {:query query} (lib/apply-new-query-defaults query)))))))

(deftest ^:parallel apply-new-query-defaults-satisfies-the-rule-test
  (let [mp (provider)]
    (doseq [{:keys [desc query]} (cases mp)
            :when (= (meta/id :orders) (lib.util/source-table-id query))]
      (testing desc
        (let [once (lib/apply-new-query-defaults query)]
          (is (not (contains? once :needs-value)))
          (is (nil? (lib/required-filter-violation (:query once))))
          (testing "applying the defaults twice is the same as once"
            (is (= once (lib/apply-new-query-defaults (:query once))))))))))

(deftest ^:parallel required-filter-clause?-test
  (let [mp                      (provider)
        created-at              (field mp :orders :created-at)
        query                   (:query (lib/apply-new-query-defaults (orders-query mp)))
        [segment default-range] (lib/filters query 0)]
    (testing "the default filter is the required filter, the segment is not"
      (is (true? (lib/required-filter-clause? query 0 default-range)))
      (is (false? (lib/required-filter-clause? query 0 segment))))
    (testing "with two filters on the field, neither is the required filter"
      (let [query (lib/filter query (lib/> created-at "1900-01-01"))]
        (is (not-any? #(lib/required-filter-clause? query 0 %) (lib/filters query 0)))))
    (testing "a query that violates the rule has no required filter"
      (let [query (lib/filter (orders-query mp) (lib/= (field mp :orders :quantity) 1))]
        (is (false? (lib/required-filter-clause? query 0 (first (lib/filters query 0)))))))
    (testing "a filter in a later stage is not the required filter"
      (let [query (lib/append-stage query)
            col   (some #(when (= "CREATED_AT" (:name %)) %) (lib/filterable-columns query))
            query (lib/filter query (lib/> col "1900-01-01"))]
        (is (false? (lib/required-filter-clause? query 1 (first (lib/filters query 1)))))))
    (testing "the Table has no rule"
      (let [mp    (provider {:required-filter-field-id nil, :required-filter-default nil})
            query (lib/filter (orders-query mp) (lib/> created-at "1900-01-01"))]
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
    (testing "a timestamp with no offset is read as UTC"
      (is (true? (lib/pre-existing-for-table? table "2026-11-30T23:30:00" (meta/id :orders))))
      (is (false? (lib/pre-existing-for-table? table "2026-12-01T00:30:00" (meta/id :orders))))
      (is (true? (lib/pre-existing-for-table? (assoc table :required-filter-set-at "2026-12-01T00:00:00")
                                              "2026-11-30T23:30:00Z"
                                              (meta/id :orders)))))
    #?(:clj
       (testing "java.time values, a LocalDateTime read as UTC"
         (is (true? (lib/pre-existing-for-table? (assoc table :required-filter-set-at
                                                        (java.time.OffsetDateTime/parse "2026-12-01T00:00:00Z"))
                                                 (java.time.LocalDateTime/parse "2026-11-30T23:30:00")
                                                 (meta/id :orders))))
         (is (false? (lib/pre-existing-for-table? table
                                                  (java.time.LocalDateTime/parse "2026-12-01T00:30:00")
                                                  (meta/id :orders))))))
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
