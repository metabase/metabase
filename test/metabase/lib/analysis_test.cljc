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
                (analysis/->mbql (lib.normalize/normalize ::analysis/analysis-state state))))))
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
                (analysis/->mbql (lib.normalize/normalize ::analysis/analysis-state state))))))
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

(defn- make-cohorts-analysis []
  (-> (make-analysis)
      (dissoc :habit.values)
      (assoc :kind                :cohorts
             :granularity         :week
             :cohorts.return-rule :exactly)))

(def ^:private absent (symbol "nil #_\"key is not present.\""))

(deftest ^:parallel cohorts-test
  (let [query (analysis/->mbql (make-cohorts-analysis))
        [periods actors cells] (:stages query)]
    (is (mr/validate ::lib.schema/query query))
    (testing "the first stage lists the periods, so a database without hash joins starts from the few of them"
      (is (=? {:source-table (meta/id :orders)
               :aggregation  absent
               :breakout     [[:field {:temporal-unit :week} (meta/id :orders :created-at)]]}
              periods)))
    (testing "the second stage joins each person's cohort to the periods from it on, and their returns in each"
      (is (=? {:joins       [{:alias      "starts"
                              :strategy   :inner-join
                              :stages     [{:filters     [[:not-null {} some?]]
                                            :aggregation [[:min {:name "cohort"} some?]]}]
                              :conditions [[:>= {} [:field {} "CREATED_AT"] [:field {:join-alias "starts"} "cohort"]]]}
                             {:alias    "returns"
                              :strategy :left-join
                              :stages   [{:aggregation [[:count {:name "events"}]]}]}]
               :expressions [[:field {:lib/expression-name "cohort"} "cohort"]
                             [:datetime-diff {:lib/expression-name "offset"} some? some? :week]
                             [:coalesce {:lib/expression-name "events"} some? 0]
                             [:case {:lib/expression-name "returned"} [[[:not-null {} some?] 1]] 0]]}
              actors)))
    (testing "the last stage counts the people of each cohort and offset, and those who came back"
      (is (=? {:aggregation [[:count {:name "cohort_size"}]
                             [:sum {:name "retained"} [:field {} "returned"]]
                             [:/ {:name "avg_events"} some? some?]]
               :breakout    [[:field {:temporal-unit :week} "cohort"]
                             [:field {} "offset"]]}
              cells))
      (is (= ["cohort" "offset" "cohort_size" "retained" "avg_events"]
             (map :name (lib/returned-columns query)))))))

(deftest ^:parallel cohorts-events-test
  (let [base      (orders-query)
        is-widget (lib/= (filterable-column base "CATEGORY") "Widget")
        over-ten  (lib/> (filterable-column base "TOTAL") 10)
        analysis  (make-cohorts-analysis)
        stages    (fn [query]
                    (let [[periods {[starts returns] :joins}] (:stages query)]
                      {:periods periods
                       :starts  (first (:stages starts))
                       :returns (first (:stages returns))}))]
    (testing "the start event picks who is in a cohort, and the return event picks what counts as coming back"
      (let [query (analysis/->mbql (assoc analysis
                                          :cohorts.start  {:name "Bought a widget", :conditions [is-widget]}
                                          :cohorts.return {:name nil, :conditions [over-ten]}))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? {:starts  {:expressions [[:= {:lib/expression-name "cohorts.start"} some? "Widget"]]
                           :filters     [[:expression {} "cohorts.start"] [:not-null {} some?]]}
                 :returns {:expressions [[:> {:lib/expression-name "cohorts.return"} some? 10]]
                           :filters     [[:expression {} "cohorts.return"]]}
                 :periods {:expressions absent, :filters absent}}
                (stages query)))))
    (testing "an event that isn't set is any event"
      (is (=? {:starts  {:filters [[:expression {} "cohorts.start"] [:not-null {} some?]]}
               :returns {:filters absent}}
              (stages (analysis/->mbql (assoc analysis
                                              :cohorts.start  {:conditions [is-widget]}
                                              :cohorts.return nil))))))
    (testing "the base query's filters apply to starts, returns and periods"
      (let [query (analysis/->mbql (assoc analysis :base-query (lib/filter base is-widget)))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? {:starts  {:filters [[:= {} some? "Widget"] [:not-null {} some?]]}
                 :returns {:filters [[:= {} some? "Widget"]]}
                 :periods {:filters [[:= {} some? "Widget"]]}}
                (stages query)))))))

(deftest ^:parallel cohorts-return-rule-test
  (let [second-stage (fn [analysis] (second (:stages (analysis/->mbql analysis))))
        or-later     {:joins       [{:alias "starts"}
                                    {:alias "returns"}
                                    {:alias    "last_returns"
                                     :strategy :left-join
                                     :stages   [{:aggregation [[:max {:name "last_return"} some?]]}]}]
                      :expressions [some? some? some?
                                    [:case {:lib/expression-name "returned"}
                                     [[[:>= {}
                                        [:field {:join-alias "last_returns"} "last_return"]
                                        [:field {} "CREATED_AT"]]
                                       1]]
                                     0]]}]
    (testing "\"or later\" compares the period with the person's last return"
      (is (=? or-later
              (second-stage (assoc (make-cohorts-analysis) :cohorts.return-rule :or-later)))))
    (testing "the last return is of the return event"
      (let [base     (orders-query)
            over-ten (lib/> (filterable-column base "TOTAL") 10)]
        (is (=? {:joins [{} {} {:alias "last_returns", :stages [{:filters [[:expression {} "cohorts.return"]]}]}]}
                (second-stage (assoc (make-cohorts-analysis)
                                     :cohorts.return-rule :or-later
                                     :cohorts.return      {:conditions [over-ten]}))))))
    (testing "the rule can come in as JSON, under its API name"
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            state  (-> (make-cohorts-analysis)
                       (dissoc :base-query :cohorts.return-rule)
                       ->json
                       (assoc "base_query" (orders-query)
                              "cohorts.return_rule" "or-later"))]
        (is (=? or-later
                (second-stage (lib.normalize/normalize ::analysis/analysis-state state))))))
    (testing "an unknown rule"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"unsupported return rule"
                            (analysis/->mbql (assoc (make-cohorts-analysis) :cohorts.return-rule :never)))))))

(deftest ^:parallel cohorts-returns-cte-test
  (let [mp       (meta/updated-metadata-provider update :features conj :stage-ctes)
        base     (lib/query mp (lib.metadata/table mp (meta/id :orders)))
        analysis (assoc (make-cohorts-analysis) :base-query base)
        or-later (analysis/->mbql (assoc analysis :cohorts.return-rule :or-later))]
    (testing "where the database has CTEs, \"or later\" reads the last returns from the returns, not from the events"
      (is (mr/validate ::lib.schema/query or-later))
      (let [[{cte-uuid :lib/uuid, :as cte}] (:ctes or-later)]
        (is (=? {:cte-name "returns"
                 :query    {:stages [{:source-table (meta/id :orders)
                                      :aggregation  [[:count {:name "events"}]]}]}}
                cte))
        (is (=? [{:alias "starts"}
                 {:alias  "returns"
                  :ctes   absent
                  :stages [{:source-cte cte-uuid, :aggregation absent}]}
                 {:alias  "last_returns"
                  :ctes   absent
                  :stages [{:source-cte  cte-uuid
                            :aggregation [[:max {:name "last_return"} [:field {} "CREATED_AT"]]]
                            :breakout    [[:field {} "USER_ID"]]}]}]
                (:joins (second (:stages or-later)))))))
    (testing "\"exactly\" reads the returns once, so it needs no CTE"
      (is (nil? (:ctes (analysis/->mbql analysis)))))
    (testing "the drill keeps the CTE"
      (let [result-cols (m/index-by :name (lib/returned-columns or-later))
            drill       {:type       :actors
                         :dimensions [{:column (column/column-unique-key (result-cols "cohort"))
                                       :value  "2026-01-05T00:00:00Z"}
                                      {:column (column/column-unique-key (result-cols "offset"))
                                       :value  2}]}
            query       (analysis/->mbql (assoc analysis :cohorts.return-rule :or-later, :drill drill))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? [{:cte-name "returns"}] (:ctes query)))))))

(deftest ^:parallel cohorts-drill-test
  (let [analysis    (make-cohorts-analysis)
        result-cols (m/index-by :name (lib/returned-columns (analysis/->mbql analysis)))
        drill       (fn [dimensions] (assoc analysis :drill {:type :actors, :dimensions dimensions}))
        query       (analysis/->mbql (drill [{:column (column/column-unique-key (result-cols "cohort"))
                                              :value  "2026-01-05T00:00:00Z"}
                                             {:column (column/column-unique-key (result-cols "offset"))
                                              :value  2}]))]
    (testing "an actors drill lists the people of the cell's cohort who came back at its offset"
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:aggregation absent
               :breakout    absent
               :filters     [[:= {} [:field {} "returned"] 1]
                             [:= {} [:field {} "cohort"] "2026-01-05T00:00:00Z"]
                             [:= {} [:field {} "offset"] 2]]}
              (last (:stages query))))
      (testing "with the period, what the planner knows about them in it, and their row in the people table"
        (is (= ["CREATED_AT" "cohort" "offset" "events" "USER_ID"
                "ADDRESS" "EMAIL" "PASSWORD" "NAME" "CITY" "LONGITUDE" "STATE"
                "SOURCE" "BIRTH_DATE" "ZIP" "LATITUDE" "CREATED_AT_2"]
               (map :name (lib/returned-columns query))))))
    (testing "a drill whose column isn't one the actors have"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"names a column the analysis doesn't have"
                            (analysis/->mbql (drill [{:column (column/column-unique-key (result-cols "retained"))
                                                      :value  3}])))))))

(deftest ^:parallel date-range-test
  (let [created-at (meta/field-metadata :orders :created-at)
        date-range (lib/time-interval created-at -30 :day)
        in-range   [:time-interval {} [:field {} (meta/id :orders :created-at)] -30 :day]]
    (testing "Habit reads only the events in the date range"
      (is (=? {:filters [in-range]}
              (first (:stages (analysis/->mbql (assoc (make-analysis) :date-range date-range)))))))
    (testing "Cohorts reads its periods, starts and returns from the events in the date range"
      (let [query            (analysis/->mbql (assoc (make-cohorts-analysis) :date-range date-range))
            [periods actors] (:stages query)]
        (is (mr/validate ::lib.schema/query query))
        (is (=? {:filters [in-range]} periods))
        (is (=? [{:alias "starts", :stages [{:filters [in-range [:not-null {} some?]]}]}
                 {:alias "returns", :stages [{:filters [in-range]}]}]
                (:joins actors)))))
    (testing "the date range comes after the base query's own filters"
      (let [is-widget (lib/= (meta/field-metadata :orders :product-id) 1)
            analysis  (-> (make-analysis)
                          (update :base-query lib/filter is-widget)
                          (assoc :date-range date-range))]
        (is (=? {:filters [[:= {} some? 1] in-range]}
                (first (:stages (analysis/->mbql analysis)))))))
    (testing "an analysis with no date range reads every event"
      (is (=? {:filters absent}
              (first (:stages (analysis/->mbql (make-analysis)))))))))

(deftest ^:parallel date-range-bounds-test
  (let [query      (orders-query)
        created-at (meta/field-metadata :orders :created-at)
        relative   (fn [value unit & [offset-value offset-unit options]]
                     (lib/relative-date-filter-clause created-at value unit offset-value offset-unit options))
        bounds     (fn [date-range] (analysis/date-range-bounds query date-range))]
    (testing "a relative range runs from its first unit to its last"
      (testing "in the past, up to the unit before the current one"
        (is (=? {:start [:relative-datetime {} -30 :day], :end [:relative-datetime {} -1 :day], :unit :day}
                (bounds (relative -30 :day)))))
      (testing "or up to the current one"
        (is (=? {:start [:relative-datetime {} -30 :day], :end [:relative-datetime {} 0 :day], :unit :day}
                (bounds (relative -30 :day nil nil {:include-current true})))))
      (testing "in the future"
        (is (=? {:start [:relative-datetime {} 1 :week], :end [:relative-datetime {} 2 :week], :unit :week}
                (bounds (relative 2 :week))))
        (is (=? {:start [:relative-datetime {} 0 :week], :end [:relative-datetime {} 2 :week], :unit :week}
                (bounds (relative 2 :week nil nil {:include-current true})))))
      (testing "the current unit alone"
        (is (=? {:start [:relative-datetime {} 0 :month], :end [:relative-datetime {} 0 :month], :unit :month}
                (bounds (relative 0 :month)))))
      (testing "moved by an offset"
        (is (=? {:start [:+ {} [:relative-datetime {} -3 :month] [:interval {} -1 :year]]
                 :end   [:+ {} [:relative-datetime {} -1 :month] [:interval {} -1 :year]]
                 :unit  :month}
                (bounds (relative -3 :month -1 :year))))))
    (testing "a range between two dates runs from the first day to the last"
      (is (= {:start "2024-01-01", :end "2024-03-31", :unit :day}
             (bounds (lib/between created-at "2024-01-01" "2024-03-31"))))
      (testing "and one day is a range of that day"
        (is (= {:start "2024-01-01", :end "2024-01-01", :unit :day}
               (bounds (lib/= created-at "2024-01-01")))))
      (testing "by the minute when it has times"
        (is (= {:start "2024-01-01T10:00:00", :end "2024-01-02T12:30:00", :unit :minute}
               (bounds (lib/between created-at "2024-01-01T10:00:00" "2024-01-02T12:30:00"))))))
    (testing "a range has no bounds when it is open on a side, or isn't one span, or isn't about dates"
      (is (nil? (bounds (lib/> created-at "2024-01-01"))))
      (is (nil? (bounds (lib/< created-at "2024-01-01"))))
      (is (nil? (bounds (lib/exclude-date-filter-clause :!= created-at :day-of-week [6 7]))))
      (is (nil? (bounds (lib/> (meta/field-metadata :orders :total) 100)))))))
