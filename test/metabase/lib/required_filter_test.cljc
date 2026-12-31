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
(def ^:private other-segment-id 101)

(def ^:private thirty-days
  {:type "filter", :operator "time-interval", :args [-30 "day"]})

;;; The default segment filters on `created_at`, so it doubles as the "only filter is inside a segment" case.
(def ^:private base-provider
  (lib.tu/mock-metadata-provider
   (lib.tu/metadata-provider-with-mock-cards)
   {:segments [{:id         segment-id
                :name       "Since 2000"
                :table-id   (meta/id :orders)
                :definition (:query (lib.tu.macros/mbql-query orders
                                      {:filter [:> $created-at "2000-01-01"]}))}
               {:id         other-segment-id
                :name       "Big orders"
                :table-id   (meta/id :orders)
                :definition (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                (lib/filter (lib/> (meta/field-metadata :orders :quantity) 4)))}]}))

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
  (let [violation (lib/required-filter-violation (orders-query (provider)))]
    (testing "a visible field is named"
      (let [e (lib/required-filter-violation-error violation true)]
        (is (=? {:status-code 400
                 :table-id    (meta/id :orders)
                 :field-id    (meta/id :orders :created-at)
                 :type        keyword?}
                (ex-data e)))
        (is (str/includes? (ex-message e) "Orders"))
        (is (str/includes? (ex-message e) "Created At"))))
    (testing "a field the user cannot see is left out"
      (let [e (lib/required-filter-violation-error violation false)]
        (is (= "Queries on Orders need a filter on a column you cannot access." (ex-message e)))
        (is (=? {:status-code 400, :table-id (meta/id :orders)} (ex-data e)))
        (is (not (contains? (ex-data e) :field-id)))))))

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
               (orders-query (provider {:required-filter-default {:type     "filter"
                                                                  :operator "relative-time-interval"
                                                                  :args     [-3 "month" -1 "year"]}}))))))
    (testing "include-current passes through"
      (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                           [:time-interval {:include-current true} created-at-ref -30 :day]]}]}}
              (lib/apply-new-query-defaults
               (orders-query (provider {:required-filter-default (assoc thirty-days :options {:include-current true})}))))))
    (testing "no default value: the segment is added, no filter, and the field needs a value"
      (let [mp     (provider {:required-filter-default nil})
            result (lib/apply-new-query-defaults (orders-query mp))]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:table {:id (meta/id :orders)}
                               :field {:id (meta/id :orders :created-at)}}}
                result))))
    (testing "a relative-date default on a field that is not temporal: the field needs a value"
      (let [mp (provider {:required-filter-field-id (meta/id :orders :quantity)})]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:field {:id (meta/id :orders :quantity)}}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "a relative-date default on a time field: the field needs a value"
      (let [mp (provider {} [{:id (meta/id :orders :created-at), :effective-type :type/Time}])]
        (is (=? {:query       {:stages [{:filters [[:segment {} segment-id]]}]}
                 :needs-value {:field {:id (meta/id :orders :created-at)}}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "a numeric filter default on a numeric field applies cleanly"
      (let [qty-id (meta/id :orders :quantity)
            mp     (provider {:required-filter-field-id qty-id
                              :required-filter-default  {:type "filter", :operator ">", :args [10]}})]
        (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                             [:> {} [:field {} qty-id] 10]]}]}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "a multi-value string filter default normalizes = to :in and != to :not-in"
      (let [cat-id (meta/id :products :category)
            mp-in  (lib.tu/merged-mock-metadata-provider
                    base-provider
                    {:tables [{:id                       (meta/id :products)
                               :required-filter-field-id cat-id
                               :required-filter-default  {:type     "filter"
                                                          :operator "="
                                                          :args     ["Widget" "Gizmo"]}}]})
            mp-not (lib.tu/merged-mock-metadata-provider
                    base-provider
                    {:tables [{:id                       (meta/id :products)
                               :required-filter-field-id cat-id
                               :required-filter-default  {:type     "filter"
                                                          :operator "!="
                                                          :args     ["Widget" "Gizmo"]}}]})]
        (is (=? {:query {:stages [{:filters [[:in {} [:field {} cat-id] "Widget" "Gizmo"]]}]}}
                (lib/apply-new-query-defaults (lib/query mp-in (lib.metadata/table mp-in (meta/id :products))))))
        (is (=? {:query {:stages [{:filters [[:not-in {} [:field {} cat-id] "Widget" "Gizmo"]]}]}}
                (lib/apply-new-query-defaults (lib/query mp-not (lib.metadata/table mp-not (meta/id :products))))))))
    (testing "a string contains filter default with case-sensitive option applies cleanly"
      (let [cat-id (meta/id :products :category)
            mp     (lib.tu/merged-mock-metadata-provider
                    base-provider
                    {:tables [{:id                       (meta/id :products)
                               :required-filter-field-id cat-id
                               :required-filter-default  {:type     "filter"
                                                          :operator "contains"
                                                          :args     ["Widget"]
                                                          :options  {:case-sensitive false}}}]})]
        (is (=? {:query {:stages [{:filters [[:contains {:case-sensitive false} [:field {} cat-id] "Widget"]]}]}}
                (lib/apply-new-query-defaults (lib/query mp (lib.metadata/table mp (meta/id :products))))))))
    (testing "a boolean filter default on a boolean field applies cleanly"
      (let [qty-id (meta/id :orders :quantity)
            mp     (provider {:required-filter-field-id qty-id
                              :required-filter-default  {:type "filter", :operator "=", :args [true]}}
                             [{:id qty-id, :base-type :type/Boolean, :effective-type :type/Boolean}])]
        (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                             [:= {} [:field {} qty-id] true]]}]}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "an is-null / not-null default on any field applies cleanly"
      (let [qty-id (meta/id :orders :quantity)
            mp     (provider {:required-filter-field-id qty-id
                              :required-filter-default  {:type "filter", :operator "not-null", :args []}})]
        (is (=? {:query {:stages [{:filters [[:segment {} segment-id]
                                             [:not-null {} [:field {} qty-id]]]}]}}
                (lib/apply-new-query-defaults (orders-query mp))))))
    (testing "a query that already has the default segment on stage 0 does not get a duplicate segment"
      (let [mp (provider)]
        (doseq [[desc query expected-filters]
                [["plain segment ref"
                  (lib/filter (orders-query mp) (lib.metadata/segment mp segment-id))
                  [[:segment {} segment-id]
                   [:time-interval {} created-at-ref -30 :day]]]
                 ["segment ref with options"
                  (lib/filter (orders-query mp)
                              [:segment {:lib/uuid (str (random-uuid)), :display-name "Since 2000"} segment-id])
                  [[:segment {} segment-id]
                   [:time-interval {} created-at-ref -30 :day]]]
                 ["segment ref inside top-level :and"
                  (lib/filter (orders-query mp)
                              (lib/and (lib.metadata/segment mp segment-id)
                                       (lib/> (field mp :orders :total) 10)))
                  [[:and {}
                    [:segment {} segment-id]
                    [:> {} [:field {} (meta/id :orders :total)] 10]]
                   [:time-interval {} created-at-ref -30 :day]]]]]
          (testing desc
            (let [result  (lib/apply-new-query-defaults query)
                  filters (lib/filters (:query result) 0)]
              (is (=? expected-filters filters)))))))
    (testing "a default segment nested under :or or :not still gets the default segment added"
      (let [mp (provider)]
        (doseq [[desc clause]
                [[":or" (lib/or (lib.metadata/segment mp segment-id)
                                (lib/> (field mp :orders :total) 10))]
                 [":not" (lib/not (lib.metadata/segment mp segment-id))]]]
          (testing desc
            (let [query   (lib/filter (orders-query mp) clause)
                  result  (lib/apply-new-query-defaults query)
                  filters (lib/filters (:query result) 0)]
              (is (=? [clause
                       [:segment {} segment-id]
                       [:time-interval {} created-at-ref -30 :day]]
                      filters)))))))
    (testing "a query that already has a different segment on stage 0 still gets the default segment alongside it"
      (let [mp      (provider)
            query   (lib/filter (orders-query mp) (lib.metadata/segment mp other-segment-id))
            result  (lib/apply-new-query-defaults query)
            filters (lib/filters (:query result) 0)]
        (is (=? [[:segment {} other-segment-id]
                 [:segment {} segment-id]
                 [:time-interval {} created-at-ref -30 :day]]
                filters))))
    (testing "nothing is added to a query that only joins orders in"
      (let [mp    (provider)
            query (-> (lib/query mp (lib.metadata/table mp (meta/id :products)))
                      (lib/join (lib/join-clause (lib.metadata/table mp (meta/id :orders))
                                                 [(lib/= (field mp :products :id)
                                                         (field mp :orders :product-id))])))]
        (is (= {:query query} (lib/apply-new-query-defaults query)))))))

(deftest ^:parallel valid-required-filter-default-matrix-test
  (let [field-for (fn [effective-type]
                    {:lib/type       :metadata/column
                     :id             42
                     :name           "COL"
                     :base-type      effective-type
                     :effective-type effective-type})]
    (doseq [[desc effective-type default expected-op]
            [["date time-interval" :type/Date {:type "filter" :operator "time-interval" :args [-7 "day"]} :time-interval]
             ["date specific =" :type/Date {:type "filter" :operator "=" :args ["2026-12-21"]} :=]
             ["date between" :type/Date {:type "filter" :operator "between" :args ["2026-01-01" "2026-12-31"]} :between]
             ["datetime specific iso" :type/DateTime {:type "filter" :operator ">" :args ["2026-12-21T10:30:00"]} :>]
             ["datetime date-only literal" :type/DateTime {:type "filter" :operator "=" :args ["2026-12-21"]} :=]
             ["time >" :type/Time {:type "filter" :operator ">" :args ["09:00:00"]} :>]
             ["time between" :type/Time {:type "filter" :operator "between" :args ["09:00" "17:00"]} :between]
             ["time is-null" :type/Time {:type "filter" :operator "is-null" :args []} :is-null]
             ["boolean = false" :type/Boolean {:type "filter" :operator "=" :args [false]} :=]
             ["boolean is-null" :type/Boolean {:type "filter" :operator "is-null" :args []} :is-null]
             ["number between" :type/Float {:type "filter" :operator "between" :args [1.5 9.5]} :between]
             ["number multi-value = normalizes to :in" :type/Integer {:type "filter" :operator "=" :args [1 2]} :in]
             ["text contains" :type/Text {:type "filter" :operator "contains" :args ["abc"]} :contains]
             ["text-like =" :type/TextLike {:type "filter" :operator "=" :args ["OPEN"]} :=]
             ["text-like is-empty" :type/TextLike {:type "filter" :operator "is-empty" :args []} :is-empty]
             ["unknown type not-null" :type/UUID {:type "filter" :operator "not-null" :args []} :not-null]]]
      (testing (str "accepts " desc)
        (is (true? (lib/valid-required-filter-default-for-type? effective-type default)))
        (is (= expected-op (first (lib/required-filter-default-clause (field-for effective-type) default))))))
    (doseq [[desc effective-type default]
            [["date with garbage literal" :type/Date {:type "filter" :operator "=" :args ["garbage"]}]
             ["date with time literal" :type/Date {:type "filter" :operator ">" :args ["09:00"]}]
             ["date with datetime literal" :type/Date {:type "filter" :operator "=" :args ["2026-12-21T10:30:00"]}]
             ["date with >=" :type/Date {:type "filter" :operator ">=" :args ["2026-12-21"]}]
             ["date with !=" :type/Date {:type "filter" :operator "!=" :args ["2026-12-21"]}]
             ["time with date literal" :type/Time {:type "filter" :operator ">" :args ["2026-12-21"]}]
             ["time with =" :type/Time {:type "filter" :operator "=" :args ["09:00"]}]
             ["time with >=" :type/Time {:type "filter" :operator ">=" :args ["09:00"]}]
             ["boolean with !=" :type/Boolean {:type "filter" :operator "!=" :args [true]}]
             ["boolean with two args" :type/Boolean {:type "filter" :operator "=" :args [true false]}]
             ["text-like with contains" :type/TextLike {:type "filter" :operator "contains" :args ["OPEN"]}]
             ["text-like with starts-with" :type/TextLike {:type "filter" :operator "starts-with" :args ["O"]}]
             ["number with string arg" :type/Integer {:type "filter" :operator ">" :args ["10"]}]
             ["legacy relative-date shape" :type/DateTime {:type "relative-date" :value -30 :unit "day"}]]]
      (testing (str "rejects " desc)
        (is (false? (lib/valid-required-filter-default-for-type? effective-type default)))
        (is (nil? (lib/required-filter-default-clause (field-for effective-type) default)))))
    (testing "datetime defaults with time literals bucket the field by :minute, while date-only literals do not"
      (let [datetime-col    (field-for :type/DateTime)
            with-time       (lib/required-filter-default-clause
                             datetime-col {:type "filter" :operator ">" :args ["2026-12-21T10:30:00"]})
            between-time    (lib/required-filter-default-clause
                             datetime-col {:type "filter" :operator "between" :args ["2026-12-21T10:30:00" "2026-12-22T12:00:00"]})
            date-only       (lib/required-filter-default-clause
                             datetime-col {:type "filter" :operator "=" :args ["2026-12-21"]})]
        (is (=? [:> {} [:field {:temporal-unit :minute} 42] "2026-12-21T10:30:00"]
                with-time))
        (is (=? [:between {} [:field {:temporal-unit :minute} 42] "2026-12-21T10:30:00" "2026-12-22T12:00:00"]
                between-time))
        (is (nil? (:temporal-unit (second (nth date-only 2)))))))))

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
    (testing "a query with a filter on the required field gets no second one"
      (let [mp    (provider)
            query (lib/filter (orders-query mp) (lib/> (field mp :orders :created-at) "1900-01-01"))]
        (is (= {:query query} (lib/apply-required-filter-default query)))))))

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
    (testing "the required field is a field of another Table: the segment only"
      (is (= #{:segment}
             (set (keys (lib/required-filter-rule
                         (orders-query (provider {:required-filter-field-id (meta/id :people :created-at)}))))))))
    (testing "the Table has no rule and no default segment"
      (is (nil? (lib/required-filter-rule
                 (orders-query (provider {:required-filter-field-id nil, :default-segment-id nil}))))))))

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
