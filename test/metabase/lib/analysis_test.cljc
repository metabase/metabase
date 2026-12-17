(ns metabase.lib.analysis-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [clojure.walk :as walk]
   [medley.core :as m]
   [metabase.lib.analysis :as analysis]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.column :as column]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.test-metadata :as meta]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(defn- orders-query []
  (lib/query meta/metadata-provider (lib.metadata/table meta/metadata-provider
                                                        (meta/id :orders))))

(defn- make-analysis []
  (let [base (orders-query)
        columns (m/index-by :name (lib/returned-columns base))]
    {:kind :habit
     :base-query base
     :columns.person (column/column-unique-key (columns "USER_ID"))
     :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
     :habit.values :count
     :granularity :day}))

(deftest ^:parallel basic-habit-test
  (let [mp meta/metadata-provider
        table (lib.metadata/table mp (meta/id :orders))
        query (lib/query mp table)
        columns (zipmap (map :display-name (lib/returned-columns query))
                        (lib/returned-columns query))
        created-at-field (column/column-unique-key (columns "Created At"))
        user-id-field (column/column-unique-key (columns "User ID"))
        analysis {:kind :habit
                  :base-query query
                  :columns.person user-id-field
                  :columns.timestamp created-at-field
                  :habit.values :count ; or :percent
                  :granularity :day}]
    (testing "basic habit"
      (is (=? {:lib/type :mbql/query
               :stages [{:lib/type :mbql.stage/mbql
                         :source-table (:id table)
                         :aggregation
                         [[:distinct {:name "periods"}
                           [:field {:effective-type :type/DateTimeWithLocalTZ
                                    :base-type :type/DateTimeWithLocalTZ
                                    :temporal-unit :day}
                            (:id (columns "Created At"))]]]
                         :breakout [[:field {:effective-type :type/Integer
                                             :base-type :type/Integer}
                                     (:id (columns "User ID"))]]}
                        {:lib/type :mbql.stage/mbql
                         :aggregation [[:count {:name "people"}]]
                         :breakout [[:field {:effective-type :type/Integer
                                             :base-type :type/Integer}
                                     "periods"]]}]}
              (analysis/->mbql analysis))))
    (testing "habit with percent"
      (let [analysis (assoc analysis :habit.values :percent)]
        (is (=? {:lib/type :mbql.stage/mbql
                 :aggregation [[:/ {:name "people"}
                                [:count {}]
                                [:window {}
                                 [:sum {} [:count {}]]
                                 {:partition-by []}]]]}
                (-> (analysis/->mbql analysis)
                    :stages
                    second)))))))

(defn- filterable-column [query column-name]
  (m/find-first #(= column-name (:name %)) (lib/filterable-columns query)))

(deftest ^:parallel add-events-test
  (let [base       (orders-query)
        is-widget  (lib/= (filterable-column base "CATEGORY") "Widget")
        over-ten   (lib/> (filterable-column base "TOTAL") 10)]
    (testing "one condition becomes the expression, several are ANDed"
      (is (=? [[:= {:lib/expression-name "one"} [:field {:source-field (meta/id :orders :product-id)}
                                                 (meta/id :products :category)]
                "Widget"]
               [:and {:lib/expression-name "two"}
                [:= {} [:field {} (meta/id :products :category)] "Widget"]
                [:> {} [:field {} (meta/id :orders :total)] 10]]]
              (lib/expressions (analysis/add-events base {"one" [is-widget], "two" [is-widget over-ten]})))))
    (testing "an event can share a condition with the base query's filters"
      (let [widgets (lib/filter base is-widget)]
        (is (mr/validate ::lib.schema/query
                         (analysis/add-events widgets {"one" (lib/filters widgets)})))))
    (testing "an event with no conditions"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"at least one condition"
                            (analysis/add-events base {"one" []}))))))

(deftest ^:parallel habit-active-test
  (let [base     (orders-query)
        columns  (m/index-by :name (lib/returned-columns base))
        widget   (lib/filter base (lib/= (filterable-column base "CATEGORY") "Widget"))
        analysis {:kind              :habit
                  :base-query        base
                  :columns.person    (column/column-unique-key (columns "USER_ID"))
                  :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                  :habit.values      :count
                  :granularity       :day}]
    (testing "the active event filters the events, and its name is ignored"
      (is (=? {:stages [{:expressions [[:= {:lib/expression-name "habit.active"} some? "Widget"]]
                         :filters     [[:expression {} "habit.active"]]}
                        {}]}
              (analysis/->mbql (assoc analysis :habit.active {:name "Bought a widget", :conditions (lib/filters widget)})))))
    (testing "the event's conditions can come in as stored, alongside keys the planner doesn't know"
      ;; Like `to-js-filter-clause`, then a JSON round trip.
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            stored (mapv #(lib/prepare-for-serialization ::lib.schema.expression/boolean %) (lib/filters widget))
            state  (-> analysis
                       (dissoc :base-query)
                       (assoc :habit.active {:name nil, :conditions stored}
                              :habit.unknown {:value 1})
                       ->json
                       (assoc "base_query" base))]
        (is (=? {:stages [{:expressions [[:= {:lib/expression-name "habit.active"} some? "Widget"]]
                           :filters     [[:expression {} "habit.active"]]}
                          {}]}
                (analysis/->mbql (lib.normalize/normalize ::analysis/analysis state))))))
    (testing "without an active event, every event counts"
      (is (=? {:stages [{:expressions (symbol "nil #_\"key is not present.\"")
                         :filters     (symbol "nil #_\"key is not present.\"")}
                        {}]}
              (analysis/->mbql (assoc analysis :habit.active nil)))))))

(deftest ^:parallel habit-drill-test
  (let [base         (orders-query)
        columns      (m/index-by :name (lib/returned-columns base))
        analysis     {:kind              :habit
                      :base-query        base
                      :columns.person    (column/column-unique-key (columns "USER_ID"))
                      :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                      :habit.values      :count
                      :granularity       :day}
        result-cols  (m/index-by :name (lib/returned-columns (analysis/->mbql analysis)))
        periods-key  (column/column-unique-key (result-cols "periods"))
        drill        (fn [dimensions] (assoc analysis :drill {:type :actors, :dimensions dimensions}))]
    (testing "an actors drill lists the people active on that many periods, instead of counting them"
      (let [query (analysis/->mbql (drill [{:column periods-key, :value 6}]))]
        (is (=? {:stages [{:aggregation [[:distinct {:name "periods"} some?]]}
                          {:aggregation (symbol "nil #_\"key is not present.\"")
                           :breakout    (symbol "nil #_\"key is not present.\"")
                           :filters     [[:= {} [:field {} "periods"] 6]]}]}
                query))
        (testing "and includes the actor table's columns via the person FK, minus the FK's target"
          ;; USER_ID is an FK to PEOPLE.ID, so the drill projects the People row. PEOPLE.ID duplicates
          ;; USER_ID's value, so it's dropped.
          (is (= ["USER_ID" "periods"
                  "ADDRESS" "EMAIL" "PASSWORD" "NAME" "CITY" "LONGITUDE" "STATE"
                  "SOURCE" "BIRTH_DATE" "ZIP" "LATITUDE" "CREATED_AT"]
                 (map :name (lib/returned-columns query)))))))
    (testing "the drill can come in as JSON"
      ;; Like `to-js-filter-clause`, then a JSON round trip.
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            state  (-> (drill [{:column periods-key, :value 6}])
                       (dissoc :base-query)
                       ->json
                       (assoc "base_query" base))]
        (is (=? {:stages [{} {:filters [[:= {} [:field {} "periods"] 6]]}]}
                (analysis/->mbql (lib.normalize/normalize ::analysis/analysis state))))))
    (testing "a drill whose column isn't one the actors have"
      ;; "people" only exists in the chart's final stage, not in the actors-query's.
      (let [people-key (column/column-unique-key (result-cols "people"))]
        (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"names a column the analysis doesn't have"
                              (analysis/->mbql (drill [{:column people-key, :value 6}]))))))
    (testing "an unknown drill type"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"unsupported drill type"
                            (analysis/->mbql (assoc analysis :drill {:type :unknown, :dimensions []})))))))

(deftest ^:parallel breakouts-test
  (let [analysis (make-analysis)
        columns (m/index-by :name (lib/returned-columns (:base-query analysis)))
        analysis (assoc analysis :breakout (lib/ref (columns "DISCOUNT")))
        [stage0 stage1 stage2] (:stages (analysis/->mbql analysis))]
    (testing "window in stage 0, with nulls ordered last"
      (is (=? [:window {:lib/expression-name "breakout"}
               [:first-value {} [:field {} (:id (columns "DISCOUNT"))]]
               {:partition-by [[:field {} (:id (columns "USER_ID"))]]
                :order-by [[[:is-null {} [:field {}
                                          (:id (columns "DISCOUNT"))]] :asc]
                           [[:field {} (:id (columns "CREATED_AT"))] :asc]]}]
              (-> stage0 :expressions first))))
    (testing "breakouts in stage 1"
      (is (=? [:field {} "breakout"]
              (-> stage1 :breakout second))))
    (testing "breakouts in stage 2, the group first: rows are ordered by their breakouts, and the chart orders its
              series by each group's first row, so the groups stay in order even when one has no row for a period"
      (is (=? [[:field {} "breakout"]
               [:field {} "periods"]]
              (:breakout stage2))))))

(deftest ^:parallel binned-breakout-test
  (testing "binning on the breakout is kept off first-value and re-applied at each stage that breaks out by it"
    (let [analysis (make-analysis)
          columns  (m/index-by :name (lib/returned-columns (:base-query analysis)))
          binning  {:strategy :num-bins, :num-bins 10}
          binned   (lib/with-binning (lib/ref (columns "DISCOUNT")) binning)
          analysis (assoc analysis :breakout binned)
          [stage0 stage1 stage2] (:stages (analysis/->mbql analysis))]
      (testing "the ref inside first-value carries no binning"
        (let [[_window _opts [_first-value _fv-opts [_field opts _id]] _spec]
              (-> stage0 :expressions first)]
          (is (not (contains? opts :binning)))))
      (testing "the breakout in stage 1 carries the binning back"
        (is (=? [:field {:binning binning} "breakout"]
                (-> stage1 :breakout second))))
      (testing "the breakout in stage 2 carries the binning back"
        (is (=? [:field {:binning binning} "breakout"]
                (-> stage2 :breakout first)))))))

(deftest ^:parallel breakout-column-inherits-fingerprint-test
  (testing "the breakout column carries the underlying field's fingerprint — it's drawn from first-value, whose result
            values are drawn from the field, so min/max still hold and the QP's binner can resolve bin bounds"
    (let [analysis    (make-analysis)
          columns     (m/index-by :name (lib/returned-columns (:base-query analysis)))
          discount    (columns "DISCOUNT")
          binning     {:strategy :num-bins, :num-bins 10}
          analysis    (assoc analysis :breakout (lib/with-binning (lib/ref discount) binning))
          mbql        (analysis/->mbql analysis)
          breakout-in (fn [stage-number]
                        (m/find-first #(= "breakout" (:lib/original-name %))
                                      (lib/returned-columns mbql stage-number)))]
      (testing "on the stage that defines the window expression"
        (is (= (:fingerprint discount)
               (:fingerprint (breakout-in 0)))))
      (testing "on the actors stage (via previous-stage resolution)"
        (is (= (:fingerprint discount)
               (:fingerprint (breakout-in 1))))))))

(deftest ^:parallel breakout-with-habit-active-test
  (testing "the breakout window is computed after the habit.active filter"
    (let [base     (orders-query)
          columns  (m/index-by :name (lib/returned-columns base))
          widget   (lib/filter base (lib/= (filterable-column base "CATEGORY") "Widget"))
          analysis {:kind              :habit
                    :base-query        base
                    :columns.person    (column/column-unique-key (columns "USER_ID"))
                    :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                    :habit.values      :count
                    :granularity       :day
                    :breakout          (lib/ref (columns "DISCOUNT"))
                    :habit.active      {:name "Bought a widget", :conditions (lib/filters widget)}}
          [stage0] (:stages (analysis/->mbql analysis))]
      (is (=? {:expressions [[:= {:lib/expression-name "habit.active"} some? "Widget"]
                             [:window {:lib/expression-name "breakout"}
                              [:first-value {} [:field {} (:id (columns "DISCOUNT"))]]
                              {}]]
               :filters     [[:expression {} "habit.active"]]}
              stage0)))))

(deftest ^:parallel date-range-test
  (let [{:keys [base-query] :as analysis} (make-analysis)
        created-at (filterable-column base-query "CREATED_AT")
        created-at-ref [:field {} (meta/id :orders :created-at)]
        first-filters  (fn [date-range]
                         (-> (analysis/->mbql (assoc analysis :date-range date-range)) :stages first :filters))]
    (testing "the date range keeps the events in it"
      (is (=? [[:time-interval {} created-at-ref -30 :day]]
              (first-filters (lib/time-interval created-at -30 :day))))
      (is (=? [[:between {} created-at-ref "2024-01-01" "2024-01-31"]]
              (first-filters (lib/between created-at "2024-01-01" "2024-01-31")))))
    (testing "the date range keeps its options, offsets, temporal unit and values as they are"
      (is (=? [[:time-interval {:include-current true} created-at-ref :current :month]]
              (first-filters (lib/update-options (lib/time-interval created-at :current :month)
                                                 assoc :include-current true))))
      (is (=? [[:relative-time-interval {} created-at-ref -30 :day -1 :year]]
              (first-filters (lib/relative-time-interval created-at -30 :day -1 :year))))
      (is (=? [[:> {} [:field {:temporal-unit :month} (meta/id :orders :created-at)] "2024-01-01"]]
              (first-filters (lib/> (lib/with-temporal-bucket created-at :month) "2024-01-01"))))
      (is (=? [[:between {} [:field {:temporal-unit :minute} (meta/id :orders :created-at)]
                "2024-01-01T10:30:00" "2024-01-31T12:00:00"]]
              (first-filters (lib/between (lib/with-temporal-bucket created-at :minute)
                                          "2024-01-01T10:30:00" "2024-01-31T12:00:00")))))
    (testing "a date range whose field ref has no types, as an API client may write it"
      (is (=? [[:time-interval {} created-at-ref -30 :day]]
              (first-filters (lib.normalize/normalize ::lib.schema.expression/boolean
                                                      ["time-interval" {} ["field" {} (meta/id :orders :created-at)]
                                                       -30 "day"])))))
    (testing "the date range is on the event time column, whichever column it names"
      (let [people  (lib/query meta/metadata-provider (lib.metadata/table meta/metadata-provider (meta/id :people)))
            columns (m/index-by :name (lib/returned-columns people))]
        (is (=? {:stages [{:filters [[:time-interval {} [:field {} (meta/id :people :created-at)] -30 :day]]}
                          {}]}
                (analysis/->mbql (assoc analysis
                                        :base-query        people
                                        :columns.person    (column/column-unique-key (columns "ID"))
                                        :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                                        :date-range        (lib/time-interval (columns "BIRTH_DATE") -30 :day)))))))))

(defn- validation-error!
  "The data of the error [[analysis/validate!]] throws for `analysis`, or nil when it's valid."
  [analysis]
  (try
    (analysis/validate! analysis)
    nil
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) e
      (ex-data e))))

(deftest ^:synchronized validate-date-range-test
  (let [{:keys [base-query] :as analysis} (assoc (make-analysis) :counting :person)
        created-at (filterable-column base-query "CREATED_AT")
        error      #(validation-error! (assoc analysis :date-range %))]
    (testing "a date range that a date picker reads is valid"
      (doseq [date-range [(lib/time-interval created-at -30 :day)
                          (lib/time-interval created-at :current :month)
                          (lib/relative-time-interval created-at -30 :day -1 :year)
                          (lib/between created-at "2024-01-01" "2024-01-31")
                          (lib/< created-at "2024-01-01")
                          (lib.normalize/normalize ::lib.schema.expression/boolean
                                                   ["time-interval" {} ["field" {} (meta/id :orders :created-at)]
                                                    -30 "day"])]]
        (is (nil? (error date-range)))))
    (testing "any other condition isn't a date range"
      (doseq [date-range [(lib/exclude-date-filter-clause :!= created-at :day-of-week [1 7])
                          (lib/= (lib/with-temporal-bucket created-at :day) (lib/relative-datetime :current))
                          (lib/is-null created-at)
                          (lib/> (filterable-column base-query "TOTAL") 100)
                          (lib.normalize/normalize ::lib.schema.expression/boolean
                                                   ["time-interval" {} ["expression" {"base-type" "type/DateTime"} "nope"]
                                                    -30 "day"])]]
        (is (=? {:status-code 400} (error date-range)))))
    (testing "an analysis without a date range isn't valid"
      (is (=? {:error {:date-range some?}} (validation-error! (dissoc analysis :date-range)))))))
