(ns metabase.lib.analysis-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [clojure.walk :as walk]
   [malli.error :as me]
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

(def ^:private habit-metadata-provider
  "A database with the features a Habit analysis needs."
  (meta/updated-metadata-provider update :features conj :window-functions))

(defn- orders-query []
  (lib/query habit-metadata-provider (lib.metadata/table habit-metadata-provider (meta/id :orders))))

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
  (let [mp habit-metadata-provider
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
               :product-analysis :habit
               :stages [{:lib/type :mbql.stage/mbql
                         :source-table (:id table)
                         :aggregation
                         [[:distinct {:name "__mb_periods"}
                           [:field {:effective-type :type/DateTimeWithLocalTZ
                                    :base-type :type/DateTimeWithLocalTZ
                                    :temporal-unit :day}
                            (:id (columns "Created At"))]]]
                         :breakout [[:field {:effective-type :type/Integer
                                             :base-type :type/Integer}
                                     (:id (columns "User ID"))]]}
                        {:lib/type :mbql.stage/mbql
                         :aggregation [[:count {:name "__mb_people"}]]
                         :breakout [[:field {:effective-type :type/Integer
                                             :base-type :type/Integer}
                                     "__mb_periods"]]}]}
              (analysis/->mbql analysis))))
    (testing "habit with percent"
      (let [analysis (assoc analysis :habit.values :percent)]
        (is (=? {:lib/type :mbql.stage/mbql
                 :aggregation [[:/ {:name "__mb_people"}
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
      (is (=? {:stages [{:expressions [[:= {:lib/expression-name "__mb_habit.active"} some? "Widget"]]
                         :filters     [[:expression {} "__mb_habit.active"]]}
                        {}]}
              (analysis/->mbql (assoc analysis :habit.active {:name "Bought a widget", :conditions (lib/filters widget)})))))
    (testing "the event's conditions can come in as stored, alongside keys the planner doesn't know"
      ;; Serialized, then a JSON round trip.
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            stored (mapv #(lib/prepare-for-serialization ::lib.schema.expression/boolean %) (lib/filters widget))
            state  (-> analysis
                       (dissoc :base-query)
                       (assoc :habit.active {:name nil, :conditions stored}
                              :habit.unknown {:value 1})
                       ->json
                       (assoc "base_query" base))]
        (is (=? {:stages [{:expressions [[:= {:lib/expression-name "__mb_habit.active"} some? "Widget"]]
                           :filters     [[:expression {} "__mb_habit.active"]]}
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
        periods-key  (column/column-unique-key (result-cols "__mb_periods"))
        drill        (fn [dimensions] (assoc analysis :drill {:type :actors, :dimensions dimensions}))]
    (testing "an actors drill lists the people active on that many periods, instead of counting them"
      (let [query (analysis/->mbql (drill [{:column periods-key, :value 6}]))]
        (is (=? {:product-analysis (symbol "nil #_\"key is not present.\"")
                 :stages [{:aggregation [[:distinct {:name "__mb_periods"} some?]]}
                          {:aggregation (symbol "nil #_\"key is not present.\"")
                           :breakout    (symbol "nil #_\"key is not present.\"")
                           :filters     [[:= {} [:field {} "__mb_periods"] 6]]}]}
                query))
        (testing "and includes the actor table's columns via the person FK, minus the FK's target"
          ;; USER_ID is an FK to PEOPLE.ID, so the drill projects the People row. PEOPLE.ID duplicates
          ;; USER_ID's value, so it's dropped.
          (is (= ["USER_ID" "__mb_periods"
                  "ADDRESS" "EMAIL" "PASSWORD" "NAME" "CITY" "LONGITUDE" "STATE"
                  "SOURCE" "BIRTH_DATE" "ZIP" "LATITUDE" "CREATED_AT"]
                 (map :name (lib/returned-columns query)))))))
    (testing "the drill can come in as JSON"
      ;; Serialized, then a JSON round trip.
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            state  (-> (drill [{:column periods-key, :value 6}])
                       (dissoc :base-query)
                       ->json
                       (assoc "base_query" base))]
        (is (=? {:stages [{} {:filters [[:= {} [:field {} "__mb_periods"] 6]]}]}
                (analysis/->mbql (lib.normalize/normalize ::analysis/analysis state))))))
    (testing "a drill whose column isn't one the actors have"
      ;; "__mb_people" only exists in the chart's final stage, not in the actors-query's.
      (let [people-key (column/column-unique-key (result-cols "__mb_people"))]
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
      (is (=? [:window {:lib/expression-name "__mb_breakout"}
               [:first-value {} [:field {} (:id (columns "DISCOUNT"))]]
               {:partition-by [[:field {} (:id (columns "USER_ID"))]]
                :order-by [[[:case {} [[[:is-null {} [:field {} (:id (columns "DISCOUNT"))]] 1]] 0] :asc]
                           [[:field {} (:id (columns "CREATED_AT"))] :asc]]
                :frame {:type :rows, :start :unbounded-preceding, :end :current-row}}]
              (-> stage0 :expressions first))))
    (testing "breakouts in stage 1"
      (is (=? [:field {} "__mb_breakout"]
              (-> stage1 :breakout second))))
    (testing "breakouts in stage 2, the group first: rows are ordered by their breakouts, and the chart orders its
              series by each group's first row, so the groups stay in order even when one has no row for a period"
      (is (=? [[:field {} "__mb_breakout"]
               [:field {} "__mb_periods"]]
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
        (is (=? [:field {:binning binning} "__mb_breakout"]
                (-> stage1 :breakout second))))
      (testing "the breakout in stage 2 carries the binning back"
        (is (=? [:field {:binning binning} "__mb_breakout"]
                (-> stage2 :breakout first)))))))

(deftest ^:parallel percent-of-group-test
  (let [analysis (assoc (make-analysis) :habit.values :percent)
        columns  (m/index-by :name (lib/returned-columns (:base-query analysis)))]
    (doseq [[description breakout options]
            [["a plain column"
              (lib/ref (columns "DISCOUNT"))
              {:temporal-unit (symbol "nil #_\"key is not present.\"")
               :binning       (symbol "nil #_\"key is not present.\"")}]
             ["a bucketed column"
              (lib/with-temporal-bucket (lib/ref (columns "CREATED_AT")) :month)
              {:temporal-unit :month}]
             ["a binned column"
              (lib/with-binning (lib/ref (columns "DISCOUNT")) {:strategy :num-bins, :num-bins 10})
              {:binning {:strategy :num-bins, :num-bins 10}}]]]
      (testing (str "broken out by " description ", a percent is of the group, partitioned by what the stage groups by")
        (let [[_stage0 _stage1 stage2] (:stages (analysis/->mbql (assoc analysis :breakout breakout)))]
          (is (=? {:aggregation [[:/ {:name "__mb_people"}
                                  [:count {}]
                                  [:window {}
                                   [:sum {} [:count {}]]
                                   {:partition-by [[:field options "__mb_breakout"]]}]]]
                   :breakout    [[:field options "__mb_breakout"]
                                 [:field {} "__mb_periods"]]}
                  stage2)))))))

(deftest ^:parallel extraction-breakout-test
  (testing "a breakout by an extraction, like the day of the week, is taken from the column once: it gives integers"
    (let [analysis (make-analysis)
          columns  (m/index-by :name (lib/returned-columns (:base-query analysis)))
          breakout (lib/with-temporal-bucket (lib/ref (columns "CREATED_AT")) :day-of-week)
          absent   (symbol "nil #_\"key is not present.\"")
          [_stage0 stage1 stage2] (:stages (analysis/->mbql (assoc analysis
                                                                   :breakout     breakout
                                                                   :habit.values :percent)))]
      (is (=? [:field {:temporal-unit :day-of-week} "__mb_breakout"]
              (-> stage1 :breakout second)))
      (is (=? {:aggregation [[:/ {} [:count {}] [:window {} some? {:partition-by [[:field {:temporal-unit absent}
                                                                                   "__mb_breakout"]]}]]]
               :breakout    [[:field {:temporal-unit absent} "__mb_breakout"]
                             [:field {} "__mb_periods"]]}
              stage2)))))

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
                        (m/find-first #(= "__mb_breakout" (:lib/original-name %))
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
      (is (=? {:expressions [[:= {:lib/expression-name "__mb_habit.active"} some? "Widget"]
                             [:window {:lib/expression-name "__mb_breakout"}
                              [:first-value {} [:field {} (:id (columns "DISCOUNT"))]]
                              {}]]
               :filters     [[:expression {} "__mb_habit.active"]]}
              stage0)))))

(def ^:private cohorts-metadata-provider
  "A database with the features a Cohorts analysis needs."
  (meta/updated-metadata-provider update :features into [:stage-ctes :row-generators :window-functions
                                                         :expressions/datetime
                                                         :date-arithmetics/expression-amount]))

(defn- cohorts-orders-query []
  (lib/query cohorts-metadata-provider (lib.metadata/table cohorts-metadata-provider (meta/id :orders))))

(defn- make-cohorts-analysis []
  (-> (make-analysis)
      (dissoc :habit.values)
      (assoc :kind                :cohorts
             :base-query          (cohorts-orders-query)
             :granularity         :week
             :cohorts.return-rule :exactly)))

(def ^:private lifecycle-features
  (set (analysis/required-features :lifecycle)))

(def ^:private lifecycle-metadata-provider
  "A database with the features a Lifecycle analysis needs."
  (meta/updated-metadata-provider update :features into lifecycle-features))

(defn- make-lifecycle-analysis []
  (-> (make-analysis)
      (select-keys [:columns.person :columns.timestamp])
      (assoc :kind        :lifecycle
             :base-query  (lib/query lifecycle-metadata-provider
                                     (lib.metadata/table lifecycle-metadata-provider (meta/id :orders)))
             :counting    :person
             :granularity :week)))

(def ^:private absent (symbol "nil #_\"key is not present.\""))

(deftest ^:parallel cohorts-test
  (let [query                                       (analysis/->mbql (make-cohorts-analysis))
        [{activity-uuid :lib/uuid, :as activity}]   (:ctes query)
        [offsets grid joined cells]                 (:stages query)
        members                                     [[:not-null {} [:field {} "USER_ID"]]
                                                     [:not-null {} [:field {} "__mb_cohort"]]]]
    (is (mr/validate ::lib.schema/query query))
    (testing "the query is marked as a Cohorts analysis"
      (is (= :cohorts (:product-analysis query))))
    (testing "a CTE counts each person's events in each period, with their cohort and the last period of all"
      (is (= ["activity"] (map :cte-name (:ctes query))))
      (is (=? {:query {:stages [{:source-table (meta/id :orders)
                                 :aggregation  [[:count {:name "__mb_events"}]]
                                 :breakout     [[:field {} (meta/id :orders :user-id)]
                                                [:field {:temporal-unit :week} (meta/id :orders :created-at)]]}
                                {:expressions [[:window {:lib/expression-name "__mb_cohort"}
                                                [:min {} [:field {} "CREATED_AT"]]
                                                {:partition-by [[:field {} "USER_ID"]]}]
                                               [:window {:lib/expression-name "__mb_last"}
                                                [:max {} [:field {} "CREATED_AT"]]
                                                {}]]}]}}
              activity)))
    (testing "the first stage is an offset per period from the first to the last one, so none is left out"
      (is (=? {:source-sequence {:column-name "__mb_offset"}
               :joins           [{:alias      "bounds"
                                  :strategy   :inner-join
                                  :stages     [{:source-cte  activity-uuid
                                                :aggregation [[:min {:name "__mb_first"} [:field {} "CREATED_AT"]]
                                                              [:max {:name "__mb_last"} [:field {} "CREATED_AT"]]]}]
                                  :conditions [[:<= {}
                                                [:field {} "__mb_offset"]
                                                [:datetime-diff {}
                                                 [:field {:join-alias "bounds"} "__mb_first"]
                                                 [:field {:join-alias "bounds"} "__mb_last"]
                                                 :week]]]}]}
              offsets)))
    (testing "the second stage is a row per cohort and offset it can be observed at, not per person"
      (is (=? {:joins       [{:alias      "cohorts"
                              :strategy   :inner-join
                              :ctes       absent
                              :stages     [{:source-cte  activity-uuid
                                            :filters     members
                                            :aggregation [[:min {:name "__mb_cohort"} [:field {} "__mb_cohort"]]
                                                          [:max {:name "__mb_last"} [:field {} "__mb_last"]]]
                                            :breakout    [[:field {} "USER_ID"]]}
                                           {:expressions [[:datetime-diff {:lib/expression-name "__mb_max_offset"}
                                                           [:field {} "__mb_cohort"] [:field {} "__mb_last"] :week]]}
                                           {:aggregation [[:count {:name "__mb_cohort_size"}]
                                                          [:max {:name "__mb_max_offset"} [:field {} "__mb_max_offset"]]]
                                            :breakout    [[:field {} "__mb_cohort"]]}]
                              :conditions [[:<= {}
                                            [:field {} "__mb_offset"]
                                            [:field {:join-alias "cohorts"} "__mb_max_offset"]]]}]
               :expressions [[:field {:lib/expression-name "__mb_cohort"} "__mb_cohort"]
                             [:field {:lib/expression-name "__mb_cohort_size"} "__mb_cohort_size"]]}
              grid)))
    (testing "the third stage adds to each cohort and offset how many came back at it, and their events"
      (is (=? {:joins       [{:alias      "returns"
                              :strategy   :left-join
                              :ctes       absent
                              :stages     [{:source-cte  activity-uuid
                                            :joins       absent
                                            :filters     members
                                            :expressions [[:datetime-diff {:lib/expression-name "__mb_offset"}
                                                           [:field {} "__mb_cohort"]
                                                           [:field {} "CREATED_AT"]
                                                           :week]]}
                                           {:aggregation [[:sum {:name "__mb_returners"} [:case {} some? 0]]
                                                          [:sum {:name "__mb_events"} [:field {} "__mb_events"]]]
                                            :breakout    [[:field {} "__mb_cohort"] [:field {} "__mb_offset"]]}]
                              :conditions [[:= {} [:field {} "__mb_cohort"] [:field {:join-alias "returns"} "__mb_cohort"]]
                                           [:= {} [:field {} "__mb_offset"] [:field {:join-alias "returns"} "__mb_offset"]]]}]
               :expressions [[:coalesce {:lib/expression-name "__mb_retained"}
                              [:field {:join-alias "returns"} "__mb_returners"] 0]
                             [:coalesce {:lib/expression-name "__mb_events"}
                              [:field {:join-alias "returns"} "__mb_events"] 0]
                             [:coalesce {:lib/expression-name "__mb_returners"}
                              [:field {:join-alias "returns"} "__mb_returners"] 0]]}
              joined)))
    (testing "the last stage counts the people of each cohort and offset, and those who came back, also as a share"
      (is (=? {:aggregation [[:max {:name "__mb_cohort_size"} [:field {} "__mb_cohort_size"]]
                             [:max {:name "__mb_retained"} [:field {} "__mb_retained"]]
                             [:/ {:name "__mb_avg_events"}
                              [:max {} [:field {} "__mb_events"]]
                              [:max {} [:field {} "__mb_returners"]]]
                             [:/ {:name "__mb_retention"}
                              [:max {} [:field {} "__mb_retained"]]
                              [:max {} [:field {} "__mb_cohort_size"]]]]
               :breakout    [[:field {:temporal-unit :week} "__mb_cohort"]
                             [:field {} "__mb_offset"]]}
              cells))
      (testing "with the newest cohort first, so a row limit leaves out the oldest cohorts"
        (is (=? {:order-by [[:desc {} [:field {:temporal-unit :week} "__mb_cohort"]]
                            [:asc {} [:field {} "__mb_offset"]]]}
                cells)))
      (testing "the curves keep the order of their breakouts, the oldest cohort first, which is the order of their lines"
        (doseq [x-axis [:since-start :date]]
          (is (=? {:order-by absent}
                  (-> (analysis/->mbql (assoc (make-cohorts-analysis)
                                              :cohorts.view   :curves
                                              :cohorts.lines  :each
                                              :cohorts.x-axis x-axis))
                      :stages
                      last)))))
      (is (= ["__mb_cohort" "__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
             (map :name (lib/returned-columns query)))))))

(defn- table-reads
  "How many times `query` reads a table when each of its CTEs is read wherever it is used, as ClickHouse does."
  [query]
  (let [cte-queries (into {} (map (juxt :lib/uuid :query)) (:ctes query))
        reads       (fn reads [x]
                      (cond
                        (map? x)        (+ (if (:source-table x) 1 0)
                                           (if-let [cte-uuid (:source-cte x)] (reads (cte-queries cte-uuid)) 0)
                                           (reduce + (map reads (vals (dissoc x :ctes :lib/metadata)))))
                        (sequential? x) (reduce + (map reads x))
                        :else           0))]
    (reads (dissoc query :ctes))))

(deftest ^:parallel cohorts-table-reads-test
  (doseq [return-rule [:exactly :or-later]]
    (testing (str "the cells read the events three times, also when CTEs are inlined (" return-rule ")")
      (is (= 3 (table-reads (analysis/->mbql (assoc (make-cohorts-analysis) :cohorts.return-rule return-rule))))))))

(deftest ^:parallel cohorts-date-range-end-test
  (let [created-at (meta/field-metadata :orders :created-at)
        plan       (fn [date-range & [show-empty-periods?]]
                     (let [query (analysis/->mbql (cond-> (assoc (make-cohorts-analysis) :date-range date-range)
                                                    show-empty-periods? (assoc :cohorts.show-empty-periods true)))]
                       {:valid?   (mr/validate ::lib.schema/query query)
                        :reads    (table-reads query)
                        :activity (-> query :ctes first :query :stages second :expressions)
                        :offsets  (first (:stages query))
                        :people   (-> query :stages second :joins first :stages)}))
        ;; The range's last moment.
        until      [:+ {} [:+ {} [:datetime {} "2024-03-31"] [:interval {} 1 :day]] [:interval {} -1 :second]]]
    (testing (str "a range with bounds observes the cohorts to its end or to the last event, whichever is earlier, "
                  "and reads the events once less than without bounds")
      (let [to-until [:datetime-diff {} [:field {} "__mb_cohort"] until :week]
            to-last  [:datetime-diff {} [:field {} "__mb_cohort"] [:field {} "__mb_last"] :week]]
        (is (=? {:valid?   true
                 :reads    2
                 :activity [[:window {:lib/expression-name "__mb_cohort"} some? some?]
                            [:window {:lib/expression-name "__mb_last"} some? {}]]
                 :offsets  {:source-sequence {:column-name "__mb_offset"}
                            :joins           absent
                            :filters         [[:<= {}
                                               [:field {} "__mb_offset"]
                                               [:+ {} [:datetime-diff {} [:datetime {} "2024-01-01"] until :week] 1]]]}
                 :people   [{:aggregation [[:min {:name "__mb_cohort"} some?] [:max {:name "__mb_last"} some?]]}
                            {:expressions [[:case {:lib/expression-name "__mb_max_offset"}
                                            [[[:< {} to-until to-last] to-until]]
                                            to-last]]}
                            some?]}
                (plan (lib/between created-at "2024-01-01" "2024-03-31")))))
      (testing "or, with the empty periods shown, to its end"
        (is (=? {:valid?   true
                 :reads    2
                 :activity [[:window {:lib/expression-name "__mb_cohort"} some? some?]]
                 :offsets  {:source-sequence {:column-name "__mb_offset"}
                            :joins           absent
                            :filters         [[:<= {}
                                               [:field {} "__mb_offset"]
                                               [:+ {} [:datetime-diff {} [:datetime {} "2024-01-01"] until :week] 1]]]}
                 :people   [{:aggregation [[:min {:name "__mb_cohort"} some?]]}
                            {:expressions [[:datetime-diff {:lib/expression-name "__mb_max_offset"}
                                            [:field {} "__mb_cohort"] until :week]]}
                            some?]}
                (plan (lib/between created-at "2024-01-01" "2024-03-31") true)))))
    (testing "a range open at its end observes them up to the last event, also with the empty periods shown"
      (doseq [show-empty-periods? [false true]]
        (is (=? {:valid?   true
                 :reads    3
                 :activity [some? [:window {:lib/expression-name "__mb_last"} some? {}]]
                 :offsets  {:joins [{:alias "bounds"}]}
                 :people   [{:aggregation [some? [:max {:name "__mb_last"} some?]]}
                            {:expressions [[:datetime-diff {:lib/expression-name "__mb_max_offset"}
                                            [:field {} "__mb_cohort"] [:field {} "__mb_last"] :week]]}
                            some?]}
                (plan (lib/> created-at "2024-01-01") show-empty-periods?)))))))

(deftest ^:parallel cohorts-unsupported-database-test
  (doseq [features (let [needed #{:stage-ctes :row-generators :window-functions :expressions/datetime
                                  :date-arithmetics/expression-amount}]
                     (cons #{} (map #(disj needed %) needed)))
          :let [mp       (meta/updated-metadata-provider assoc :features features)
                analysis (assoc (make-cohorts-analysis)
                                :base-query (lib/query mp (lib.metadata/table mp (meta/id :orders))))]]
    (testing (str "a database with only " features " refuses cohorts")
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"doesn't support this kind of analysis"
                            (analysis/->mbql analysis)))
      (is (=? {:status-code 400}
              (try (analysis/->mbql analysis) nil
                   (catch #?(:clj Exception :cljs js/Error) e (ex-data e))))))))

(deftest ^:parallel habit-unsupported-database-test
  (doseq [features (let [needed #{:nested-queries :expressions :window-functions}]
                     (cons #{} (map #(disj needed %) needed)))
          :let [mp       (meta/updated-metadata-provider assoc :features features)
                analysis (assoc (make-analysis)
                                :base-query (lib/query mp (lib.metadata/table mp (meta/id :orders))))]]
    (testing (str "a database with only " features " refuses habit")
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"doesn't support this kind of analysis"
                            (analysis/->mbql analysis)))
      (is (=? {:status-code 400, :missing-features seq}
              (try (analysis/->mbql analysis) nil
                   (catch #?(:clj Exception :cljs js/Error) e (ex-data e))))))))

(deftest ^:parallel cohorts-events-test
  (let [base      (cohorts-orders-query)
        is-widget (lib/= (filterable-column base "CATEGORY") "Widget")
        over-ten  (lib/> (filterable-column base "TOTAL") 10)
        analysis  (make-cohorts-analysis)
        stages    (fn [query]
                    (let [[counts windows] (-> query :ctes first :query :stages)]
                      {:activity counts
                       :cohort   (-> windows :expressions first)
                       :people   (-> query :stages second :joins first :stages first)}))]
    (testing "the start event picks who is in a cohort, and the return event picks what counts as coming back"
      (let [query (analysis/->mbql (assoc analysis
                                          :cohorts.start  {:name "Bought a widget", :conditions [is-widget]}
                                          :cohorts.return {:name nil, :conditions [over-ten]}))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? {:activity {:expressions [[:= {:lib/expression-name "__mb_cohorts.start"} some? "Widget"]
                                          [:> {:lib/expression-name "__mb_cohorts.return"} some? 10]]
                            :filters     absent
                            :aggregation [[:count-where {:name "__mb_starts"} [:expression {} "__mb_cohorts.start"]]
                                          [:count-where {:name "__mb_events"} [:expression {} "__mb_cohorts.return"]]]}
                 :cohort   [:window {:lib/expression-name "__mb_cohort"}
                            [:min {} [:case {} [[[:> {} [:field {} "__mb_starts"] 0] [:field {} "CREATED_AT"]]]]]
                            {:partition-by [[:field {} "USER_ID"]]}]
                 ;; Someone who never did the start event has no cohort.
                 :people   {:filters [some? [:not-null {} [:field {} "__mb_cohort"]]]}}
                (stages query)))))
    (testing "an event that isn't set is any event"
      (is (=? {:activity {:expressions [[:= {:lib/expression-name "__mb_cohorts.start"} some? "Widget"]]
                          :aggregation [[:count-where {:name "__mb_starts"} [:expression {} "__mb_cohorts.start"]]
                                        [:count {:name "__mb_events"}]]}}
              (stages (analysis/->mbql (assoc analysis
                                              :cohorts.start  {:conditions [is-widget]}
                                              :cohorts.return nil)))))
      (is (=? {:activity {:expressions [[:> {:lib/expression-name "__mb_cohorts.return"} some? 10]]
                          :aggregation [[:count-where {:name "__mb_events"} [:expression {} "__mb_cohorts.return"]]]}
               :cohort   [:window {:lib/expression-name "__mb_cohort"} [:min {} [:field {} "CREATED_AT"]] some?]}
              (stages (analysis/->mbql (assoc analysis :cohorts.return {:conditions [over-ten]}))))))
    (testing "the base query's filters apply to the activity, which everything else reads"
      (let [query (analysis/->mbql (assoc analysis :base-query (lib/filter base is-widget)))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? {:activity {:filters [[:= {} some? "Widget"]]}}
                (stages query)))))))

(deftest ^:parallel cohorts-return-rule-test
  (let [plan     (fn [analysis]
                   (let [query (analysis/->mbql analysis)]
                     {:activity (-> query :ctes first :query :stages second :expressions)
                      :people   (-> query :stages second :joins first :stages)
                      :returns  (-> query :stages (nth 2) :joins first :stages)
                      :cells    (-> query :stages (nth 2) :expressions)}))
        or-later {:activity [some?
                             [:window {:lib/expression-name "__mb_last_return"}
                              [:max {} [:case {} [[[:> {} [:field {} "__mb_events"] 0] [:field {} "CREATED_AT"]]]]]
                              {:partition-by [[:field {} "USER_ID"]]}]
                             some?]
                  :people   [{:aggregation [some? some? [:max {:name "__mb_last_return"} [:field {} "__mb_last_return"]]]}
                             {:expressions [[:datetime-diff {:lib/expression-name "__mb_max_offset"} some? some? :week]
                                            [:datetime-diff {:lib/expression-name "__mb_return_offset"}
                                             [:field {} "__mb_cohort"] [:field {} "__mb_last_return"] :week]]}
                             some?]
                  :returns  [{:expressions [some?
                                            [:case {:lib/expression-name "__mb_last_returned"}
                                             [[[:= {} [:field {} "CREATED_AT"] [:field {} "__mb_last_return"]] 1]]
                                             0]]}
                             {:aggregation [some? some?
                                            [:sum {:name "__mb_last_returners"} [:field {} "__mb_last_returned"]]]}]
                  :cells    [[:window {:lib/expression-name "__mb_retained"}
                              [:sum {} [:coalesce {} [:field {:join-alias "returns"} "__mb_last_returners"] 0]]
                              {:partition-by [[:field {} "__mb_cohort"]]
                               :order-by     [[[:field {} "__mb_offset"] :desc]]}]
                             some?
                             some?]}]
    (testing "\"or later\" counts the people whose last return is at the offset or later"
      (is (=? or-later
              (plan (assoc (make-cohorts-analysis) :cohorts.return-rule :or-later)))))
    (testing "\"exactly\" doesn't need the last return"
      (is (=? {:activity [some? [:window {:lib/expression-name "__mb_last"} some? {}]]
               :people   [{:aggregation [some? some?]}
                          {:expressions [[:datetime-diff {:lib/expression-name "__mb_max_offset"} some? some? :week]]}
                          some?]
               :returns  [{:expressions [some?]}
                          {:aggregation [some? some?]}]
               :cells    [[:coalesce {:lib/expression-name "__mb_retained"} some? 0] some? some?]}
              (plan (make-cohorts-analysis)))))
    (testing "the rule can come in as JSON, under its API name"
      (let [->json (fn [x] (walk/postwalk #(cond-> % (keyword? %) u/qualified-name) x))
            state  (-> (make-cohorts-analysis)
                       (dissoc :base-query :cohorts.return-rule)
                       ->json
                       (assoc "base_query" (cohorts-orders-query)
                              "cohorts.return_rule" "or-later"))]
        (is (=? or-later
                (plan (lib.normalize/normalize ::analysis/analysis state))))))
    (testing "an unknown rule"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"unsupported return rule"
                            (analysis/->mbql (assoc (make-cohorts-analysis) :cohorts.return-rule :never)))))))

(deftest ^:parallel cohorts-average-test
  (let [average (assoc (make-cohorts-analysis) :cohorts.view :curves, :cohorts.lines :average)
        query   (analysis/->mbql average)]
    (testing "the average of the curves pools the people of every cohort that can be observed at an offset"
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:aggregation [[:sum {:name "__mb_cohort_size"} [:field {} "__mb_cohort_size"]]
                             [:sum {:name "__mb_retained"} [:field {} "__mb_retained"]]
                             [:/ {:name "__mb_avg_events"}
                              [:sum {} [:field {} "__mb_events"]]
                              [:sum {} [:field {} "__mb_returners"]]]
                             [:/ {:name "__mb_retention"}
                              [:sum {} [:field {} "__mb_retained"]]
                              [:sum {} [:field {} "__mb_cohort_size"]]]]
               :breakout    [[:field {} "__mb_offset"]]}
              (last (:stages query))))
      (is (= ["__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
             (map :name (lib/returned-columns query)))))
    (testing "\"or later\" still counts a cohort's people up to their last return before they are pooled"
      (is (=? [[:window {:lib/expression-name "__mb_retained"} some? {:partition-by [[:field {} "__mb_cohort"]]}]
               [:coalesce {:lib/expression-name "__mb_events"} some? 0]
               [:coalesce {:lib/expression-name "__mb_returners"} some? 0]]
              (-> (analysis/->mbql (assoc average :cohorts.return-rule :or-later)) :stages (nth 2) :expressions))))
    (testing "only the curves have an average: the table keeps a row per cohort"
      (doseq [view [:table nil]]
        (is (= ["__mb_cohort" "__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
               (map :name (lib/returned-columns (analysis/->mbql (assoc average :cohorts.view view))))))))
    (testing "a drill from the average names only the offset, and lists the people of every cohort who came back at it"
      (let [offset (m/find-first (comp #{"__mb_offset"} :name) (lib/returned-columns query))
            drill  (analysis/->mbql (assoc average :drill {:type       :actors
                                                           :dimensions [{:column (column/column-unique-key offset)
                                                                         :value  2}]}))]
        (is (mr/validate ::lib.schema/query drill))
        (is (=? {:filters [[:= {} [:field {} "__mb_returned"] 1]
                           [:= {} [:field {} "__mb_offset"] 2]]}
                (last (:stages drill))))
        (is (= ["USER_ID" "__mb_cohort" "__mb_offset" "__mb_events"]
               (take 4 (map :name (lib/returned-columns drill)))))))))

(defn- join-named
  "The join with `join-alias` anywhere in `query`."
  [query join-alias]
  (m/find-first #(and (map? %) (= join-alias (:alias %))) (tree-seq coll? seq query)))

(deftest ^:parallel cohorts-breakout-test
  (let [base     (cohorts-orders-query)
        columns  (m/index-by :name (lib/returned-columns base))
        big      {:name "Big order", :conditions [(lib/> (columns "TOTAL") 100)]}
        analysis (assoc (make-cohorts-analysis) :breakout (lib/ref (columns "DISCOUNT")))
        query    (analysis/->mbql analysis)]
    (testing "a breakout gives a row per group and offset, with the group as the cohort"
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:aggregation [[:count {:name "__mb_cohort_size"}]
                             [:sum {:name "__mb_retained"} [:field {} "__mb_returned"]]
                             [:/ {:name "__mb_avg_events"}
                              [:sum {} [:field {} "__mb_events"]]
                              [:sum {} [:case {} [[[:> {} [:field {} "__mb_events"] 0] 1]] 0]]]
                             [:/ {:name "__mb_retention"} [:sum {} [:field {} "__mb_returned"]] [:count {}]]]
               :breakout    [[:field {} "__mb_cohort"] [:field {} "__mb_offset"]]}
              (last (:stages query))))
      (is (= ["__mb_cohort" "__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
             (map :name (lib/returned-columns query)))))
    (testing "a person's group is the value in the first of their start events that has one"
      (is (=? {:stages [{:expressions [[:> {:lib/expression-name "__mb_cohorts.start"} some? 100]
                                       [:window {:lib/expression-name "__mb_breakout"}
                                        [:first-value {} [:field {} (:id (columns "DISCOUNT"))]]
                                        {:partition-by [[:field {} (:id (columns "USER_ID"))]]
                                         :order-by     [[[:case {}
                                                          [[[:is-null {} [:field {} (:id (columns "DISCOUNT"))]] 1]]
                                                          0]
                                                         :asc]
                                                        [[:field {} (:id (columns "CREATED_AT"))] :asc]]
                                         :frame        {:type  :rows
                                                        :start :unbounded-preceding
                                                        :end   :current-row}}]]
                         :filters     [[:expression {} "__mb_cohorts.start"]]}
                        {:breakout [[:field {} "USER_ID"]
                                    [:field {} "__mb_breakout"]]}]}
              (join-named (analysis/->mbql (assoc analysis :cohorts.start big)) "groups"))))
    (testing "the people carry their group, which the people in a cell are listed by"
      (is (=? {:expressions [[:field {:lib/expression-name "__mb_group", :join-alias "groups"} "__mb_breakout"] some?]}
              (-> (join-named query "people") :stages last)))
      (is (=? [[:field {:lib/expression-name "__mb_cohort", :join-alias "people"} "__mb_group"] some? some?]
              (-> query :stages second :expressions))))
    (testing "a temporal bucket or a binning of the breakout is on the groups"
      (doseq [[description breakout on-groups on-cohort]
              [["A truncation is on the result's cohort too, which then has its unit."
                (lib/with-temporal-bucket (lib/ref (columns "CREATED_AT")) :month)
                {:temporal-unit :month}
                {:temporal-unit :month}]
               ["An extraction gives integers, which it can't be taken from again."
                (lib/with-temporal-bucket (lib/ref (columns "CREATED_AT")) :day-of-week)
                {:temporal-unit :day-of-week}
                {:temporal-unit absent}]
               ["A binning needs the field's fingerprint, which the result's cohort doesn't have."
                (lib/with-binning (lib/ref (columns "DISCOUNT")) {:strategy :num-bins, :num-bins 10})
                {:binning {:strategy :num-bins, :num-bins 10}}
                {:binning absent}]]
              :let [query (analysis/->mbql (assoc analysis :breakout breakout))]]
        (testing description
          (is (=? [[:field {} "USER_ID"] [:field on-groups "__mb_breakout"]]
                  (-> (join-named query "groups") :stages last :breakout)))
          (is (=? [[:field on-cohort "__mb_cohort"] [:field {} "__mb_offset"]]
                  (:breakout (last (:stages query))))))))
    (testing "the groups have no average: a breakout keeps a row per group whatever the lines are"
      (is (= ["__mb_cohort" "__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
             (map :name (lib/returned-columns
                         (analysis/->mbql (assoc analysis :cohorts.view :curves, :cohorts.lines :average)))))))
    (testing "a drill lists the people of the cell's group who came back at its offset"
      (let [result-cols (m/index-by :name (lib/returned-columns query))
            drill       (analysis/->mbql
                         (assoc analysis :drill {:type       :actors
                                                 :dimensions [{:column (column/column-unique-key (result-cols "__mb_cohort"))
                                                               :value  0.5}
                                                              {:column (column/column-unique-key (result-cols "__mb_offset"))
                                                               :value  2}]}))]
        (is (mr/validate ::lib.schema/query drill))
        (is (=? {:filters [[:= {} [:field {} "__mb_returned"] 1]
                           [:= {} [:field {} "__mb_cohort"] 0.5]
                           [:= {} [:field {} "__mb_offset"] 2]]}
                (last (:stages drill))))
        (is (= ["USER_ID" "__mb_cohort" "__mb_offset" "__mb_events"]
               (take 4 (map :name (lib/returned-columns drill)))))))))

(deftest ^:parallel cohorts-by-date-test
  (let [by-date (assoc (make-cohorts-analysis) :cohorts.view :curves, :cohorts.lines :each, :cohorts.x-axis :date)
        query   (analysis/->mbql by-date)
        columns (fn [analysis] (map :name (lib/returned-columns (analysis/->mbql analysis))))]
    (testing "the curves by date have a row per cohort and date, with the offset as a value"
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:aggregation [[:max {:name "__mb_offset"} [:field {} "__mb_offset"]]
                             [:max {:name "__mb_cohort_size"} some?]
                             [:max {:name "__mb_retained"} some?]
                             [:/ {:name "__mb_avg_events"} some? some?]
                             [:/ {:name "__mb_retention"} some? some?]]
               :breakout    [[:field {:temporal-unit :week} "__mb_cohort"]
                             [:field {:temporal-unit :week} "__mb_date"]]}
              (last (:stages query))))
      (is (= ["__mb_cohort" "__mb_date" "__mb_offset" "__mb_cohort_size" "__mb_retained" "__mb_avg_events" "__mb_retention"]
             (columns by-date))))
    (testing "the dates are the cohort's offsets, so a period nobody did anything in has its cells too"
      (is (=? [{:source-sequence some?}
               {:joins       [{:alias      "cohorts"
                               :strategy   :inner-join
                               :conditions [[:<= {}
                                             [:field {} "__mb_offset"]
                                             [:field {:join-alias "cohorts"} "__mb_max_offset"]]]}]
                :expressions [[:field {:lib/expression-name "__mb_cohort", :join-alias "cohorts"} "__mb_cohort"]
                              [:field {:lib/expression-name "__mb_cohort_size", :join-alias "cohorts"} "__mb_cohort_size"]
                              [:datetime-add {:lib/expression-name "__mb_date"}
                               [:field {:join-alias "cohorts"} "__mb_cohort"]
                               [:field {} "__mb_offset"]
                               :week]]}]
              (take 2 (:stages query)))))
    (testing "the \"or later\" rule has the same columns"
      (is (= (columns by-date)
             (columns (assoc by-date :cohorts.return-rule :or-later)))))
    (testing "only the curves of each cohort can run along the dates"
      (doseq [[description changes] {"the table"         {:cohorts.view :table}
                                     "the average"       {:cohorts.lines :average}
                                     "the periods since" {:cohorts.x-axis :since-start}
                                     "a breakout"        {:breakout (lib/ref (meta/field-metadata :orders :discount))}}]
        (testing description
          (is (not-any? #{"__mb_date"} (columns (merge by-date changes)))))))
    (testing "a drill names the cohort and the date, and lists the people who came back in that period"
      (let [result-cols (m/index-by :name (lib/returned-columns query))
            drill       (analysis/->mbql
                         (assoc by-date :drill {:type       :actors
                                                :dimensions [{:column (column/column-unique-key (result-cols "__mb_cohort"))
                                                              :value  "2026-01-05T00:00:00Z"}
                                                             {:column (column/column-unique-key (result-cols "__mb_date"))
                                                              :value  "2026-01-19T00:00:00Z"}]}))]
        (is (mr/validate ::lib.schema/query drill))
        (is (=? {:filters [[:= {} [:field {} "__mb_returned"] 1]
                           [:= {} [:field {} "__mb_cohort"] "2026-01-05T00:00:00Z"]
                           [:= {} [:field {} "__mb_date"] "2026-01-19T00:00:00Z"]]}
                (last (:stages drill))))
        (is (= ["USER_ID" "__mb_cohort" "__mb_offset" "__mb_events" "__mb_date"]
               (take 5 (map :name (lib/returned-columns drill)))))))))

(deftest ^:parallel cohorts-lines-and-x-axis-test
  (let [curves (assoc (make-cohorts-analysis) :cohorts.view :curves, :cohorts.lines :each, :cohorts.x-axis :date)]
    (testing "the curves of each cohort have their lines and their x-axis, by either return rule"
      (doseq [return-rule [:exactly :or-later]
              :let        [analysis (assoc curves :cohorts.return-rule return-rule)]]
        (is (= :each (analysis/cohorts-lines analysis)))
        (is (= :date (analysis/cohorts-x-axis analysis)))))
    (testing "the average has its lines, and no x-axis"
      (let [average (assoc curves :cohorts.lines :average)]
        (is (= :average (analysis/cohorts-lines average)))
        (is (nil? (analysis/cohorts-x-axis average)))))
    (testing "the table and a breakout have neither"
      (doseq [analysis [(assoc curves :cohorts.view :table)
                        (assoc curves :breakout (lib/ref (meta/field-metadata :orders :discount)))]]
        (is (nil? (analysis/cohorts-lines analysis)))
        (is (nil? (analysis/cohorts-x-axis analysis)))))))

(deftest ^:parallel cohorts-drill-test
  (let [analysis    (make-cohorts-analysis)
        result-cols (m/index-by :name (lib/returned-columns (analysis/->mbql analysis)))
        drill       (fn [dimensions] (assoc analysis :drill {:type :actors, :dimensions dimensions}))
        query       (analysis/->mbql (drill [{:column (column/column-unique-key (result-cols "__mb_cohort"))
                                              :value  "2026-01-05T00:00:00Z"}
                                             {:column (column/column-unique-key (result-cols "__mb_offset"))
                                              :value  2}]))]
    (testing "an actors drill lists the people of the cell's cohort who came back at its offset"
      (is (mr/validate ::lib.schema/query query))
      (is (=? {:product-analysis absent} query))
      (is (= ["activity"] (map :cte-name (:ctes query))))
      (is (=? {:aggregation absent
               :breakout    absent
               :filters     [[:= {} [:field {} "__mb_returned"] 1]
                             [:= {} [:field {} "__mb_cohort"] "2026-01-05T00:00:00Z"]
                             [:= {} [:field {} "__mb_offset"] 2]]}
              (last (:stages query))))
      (testing "with the person first, then what the planner knows about them, then their row in the people table"
        (is (= ["USER_ID" "__mb_cohort" "__mb_offset" "__mb_events"
                "ADDRESS" "EMAIL" "PASSWORD" "NAME" "CITY" "LONGITUDE" "STATE"
                "SOURCE" "BIRTH_DATE" "ZIP" "LATITUDE" "CREATED_AT"]
               (map :name (lib/returned-columns query))))))
    (testing "a drill whose column isn't one the actors have"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"names a column the analysis doesn't have"
                            (analysis/->mbql (drill [{:column (column/column-unique-key (result-cols "__mb_retained"))
                                                      :value  3}])))))))

(deftest ^:parallel date-range-filter-test
  (let [created-at (meta/field-metadata :orders :created-at)
        date-range (lib/time-interval created-at -30 :day)
        in-range   [:time-interval {} [:field {} (meta/id :orders :created-at)] -30 :day]]
    (testing "Habit reads only the events in the date range"
      (is (=? {:filters [in-range]}
              (first (:stages (analysis/->mbql (assoc (make-analysis) :date-range date-range)))))))
    (testing "Cohorts reads the events in the date range into the activity, which everything else reads"
      (let [query (analysis/->mbql (assoc (make-cohorts-analysis) :date-range date-range))]
        (is (mr/validate ::lib.schema/query query))
        (is (=? [{:cte-name "activity"
                  :query    {:stages [{:source-table (meta/id :orders), :filters [in-range]} some?]}}]
                (:ctes query)))))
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
    (testing "a relative range runs from its first unit to the start of the unit after its last"
      (testing "in the past, up to the unit before the current one"
        (is (=? {:start [:relative-datetime {} -30 :day], :end [:relative-datetime {} 0 :day]}
                (bounds (relative -30 :day)))))
      (testing "or up to the current one"
        (is (=? {:start [:relative-datetime {} -30 :day], :end [:relative-datetime {} 1 :day]}
                (bounds (relative -30 :day nil nil {:include-current true})))))
      (testing "in the future"
        (is (=? {:start [:relative-datetime {} 1 :week], :end [:relative-datetime {} 3 :week]}
                (bounds (relative 2 :week))))
        (is (=? {:start [:relative-datetime {} 0 :week], :end [:relative-datetime {} 3 :week]}
                (bounds (relative 2 :week nil nil {:include-current true})))))
      (testing "the current unit alone"
        (is (=? {:start [:relative-datetime {} 0 :month], :end [:relative-datetime {} 1 :month]}
                (bounds (relative 0 :month)))))
      (testing "moved by an offset, which moves both ends as the filter does"
        (is (=? {:start [:+ {} [:relative-datetime {} -3 :month] [:interval {} -1 :week]]
                 :end   [:+ {} [:relative-datetime {} 0 :month] [:interval {} -1 :week]]}
                (bounds (relative -3 :month -1 :week)))))
      (testing "written with :last or :next"
        (is (=? {:start [:relative-datetime {} -1 :week], :end [:relative-datetime {} 0 :week]}
                (bounds (lib/time-interval created-at :last :week))))
        (is (=? {:start [:relative-datetime {} 1 :month], :end [:relative-datetime {} 2 :month]}
                (bounds (lib/time-interval created-at :next :month)))))
      (testing "written as one unit of the column"
        (let [by-day (lib/with-temporal-bucket created-at :day)]
          (is (=? {:start [:relative-datetime {} -1 :day], :end [:relative-datetime {} 0 :day]}
                  (bounds (lib/= by-day (lib/relative-datetime -1 :day)))))
          (is (=? {:start [:relative-datetime {} 0 :day], :end [:relative-datetime {} 1 :day]}
                  (bounds (lib/= by-day (lib/relative-datetime :current))))))))
    (testing "a range between two dates runs from the first day to the start of the day after the last"
      (is (=? {:start "2024-01-01", :end [:+ {} [:datetime {} "2024-03-31"] [:interval {} 1 :day]]}
              (bounds (lib/between created-at "2024-01-01" "2024-03-31"))))
      (testing "and one day is a range of that day"
        (is (=? {:start "2024-01-01", :end [:+ {} [:datetime {} "2024-01-01"] [:interval {} 1 :day]]}
                (bounds (lib/= created-at "2024-01-01")))))
      (testing "by the minute when it has times"
        (is (=? {:start "2024-01-01T10:00:00"
                 :end [:+ {} [:datetime {} "2024-01-02T12:30:00"] [:interval {} 1 :minute]]}
                (bounds (lib/between created-at "2024-01-01T10:00:00" "2024-01-02T12:30:00"))))))
    (testing "a range has no bounds when it is open on a side, or isn't one span, or isn't about dates"
      (is (nil? (bounds (lib/> created-at "2024-01-01"))))
      (is (nil? (bounds (lib/< created-at "2024-01-01"))))
      (is (nil? (bounds (lib/exclude-date-filter-clause :!= created-at :day-of-week [6 7]))))
      (is (nil? (bounds (lib/> (meta/field-metadata :orders :total) 100)))))))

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
      (let [people  (lib/query habit-metadata-provider (lib.metadata/table habit-metadata-provider (meta/id :people)))
            columns (m/index-by :name (lib/returned-columns people))]
        (is (=? {:stages [{:filters [[:time-interval {} [:field {} (meta/id :people :created-at)] -30 :day]]}
                          {}]}
                (analysis/->mbql (assoc analysis
                                        :base-query        people
                                        :columns.person    (column/column-unique-key (columns "ID"))
                                        :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                                        :date-range        (lib/time-interval (columns "BIRTH_DATE") -30 :day)))))
        (testing "in Cohorts too, which also reads the range's bounds"
          (let [people  (lib/query cohorts-metadata-provider
                                   (lib.metadata/table cohorts-metadata-provider (meta/id :people)))
                columns (m/index-by :name (lib/returned-columns people))]
            (is (=? {:ctes   [{:query {:stages [{:filters [[:time-interval {}
                                                            [:field {} (meta/id :people :created-at)] -30 :day]]}
                                                some?]}}]
                     :stages [{:joins absent} some? some? some?]}
                    (analysis/->mbql (assoc (make-cohorts-analysis)
                                            :base-query        people
                                            :columns.person    (column/column-unique-key (columns "ID"))
                                            :columns.timestamp (column/column-unique-key (columns "CREATED_AT"))
                                            :date-range        (lib/time-interval (columns "BIRTH_DATE") -30 :day)))))))))))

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
      (is (=? {:status-code 400, :error {:date-range some?}}
              (validation-error! (dissoc analysis :date-range)))))
    (testing "a filter of the base query that equals the date range doesn't get in its way"
      (let [date-range (lib/time-interval created-at -30 :day)
            over-ten   (lib/> (filterable-column base-query "TOTAL") 10)
            since-2020 (lib/> created-at "2020-01-01")]
        (doseq [other-filter [over-ten since-2020]]
          (let [analysis (assoc analysis
                                :base-query (reduce lib/filter base-query [date-range other-filter])
                                :date-range date-range)]
            (is (nil? (validation-error! analysis)))
            (is (=? [:time-interval {} [:field {} (meta/id :orders :created-at)] -30 :day]
                    (:date-range (analysis/with-typed-date-range analysis))))))))))

(deftest ^:parallel role-columns-test
  (doseq [analysis        [(make-analysis) (make-cohorts-analysis) (make-lifecycle-analysis)]
          [role message] {:columns.timestamp #"Couldn't find the Event time column"
                          :columns.person    #"Couldn't find the Person column"}
          :let           [analysis (assoc analysis role "column-unique-key-v1$NOT_A_COLUMN")]]
    (testing (str "a " (:kind analysis) " analysis whose base query lacks " role)
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) message
                            (analysis/->mbql analysis)))
      (is (=? {:status-code 400}
              (try (analysis/->mbql analysis) nil
                   (catch #?(:clj Exception :cljs js/Error) e (ex-data e))))))))

(defn- complete
  "`analysis` with the settings it lacks, which the planner doesn't need."
  [analysis]
  (merge (analysis/defaults (:kind analysis))
         {:date-range (lib/time-interval (filterable-column (:base-query analysis) "CREATED_AT") -30 :day)}
         analysis))

(deftest ^:parallel defaults-test
  (doseq [{:keys [kind] :as analysis} (map complete [(make-analysis)
                                                     (make-lifecycle-analysis)
                                                     (make-cohorts-analysis)])]
    (testing (str "the defaults of " kind " only lack what depends on the event table")
      (is (nil? (mr/explain ::analysis/analysis
                            (merge (analysis/defaults kind)
                                   (select-keys analysis [:base-query :date-range
                                                          :columns.person :columns.timestamp]))))))))

(deftest ^:parallel default-date-range-test
  (let [base-query (orders-query)
        created-at (filterable-column base-query "CREATED_AT")]
    (doseq [[kind parts] {:habit     {:value -90, :unit :day}
                          :lifecycle {:value -13, :unit :week}
                          :cohorts   {:value -13, :unit :week}}]
      (testing kind
        (is (=? parts
                (lib/relative-date-filter-parts base-query -1 (analysis/default-date-range kind created-at))))))))

(deftest ^:parallel lifecycle-schema-test
  (let [normalize (fn [analysis] (lib.normalize/normalize ::analysis/analysis analysis))
        error     (fn [analysis] (me/humanize (mr/explain ::analysis/analysis (normalize analysis))))
        lifecycle (complete (make-lifecycle-analysis))]
    (testing "its settings are read from JS"
      (is (=? {:kind :lifecycle, :counting :session, :lifecycle.shown [:new :dormant]}
              (normalize {"kind" "lifecycle", "counting" "session", "lifecycle.shown" ["new" "dormant"]}))))
    (testing "it can count people, sessions and events"
      (doseq [counting ["person" "session" "event"]]
        (is (nil? (error (assoc lifecycle :counting counting)))))
      (is (=? {:counting [some?]} (error (assoc lifecycle :counting "company")))))
    (testing "it can show any of the states, or none"
      (is (nil? (error (assoc lifecycle :lifecycle.shown []))))
      (is (=? {:lifecycle.shown some?} (error (assoc lifecycle :lifecycle.shown ["asleep"])))))))

(deftest ^:parallel kind-test
  (let [normalize (fn [analysis] (lib.normalize/normalize ::analysis/analysis analysis))
        error     (fn [analysis] (me/humanize (mr/explain ::analysis/analysis (normalize analysis))))
        habit     (complete (make-analysis))
        cohorts   (complete (make-cohorts-analysis))]
    (testing "an analysis is read by its kind, sent as a string or a keyword"
      (doseq [analysis [habit cohorts]
              kind     [(:kind analysis) (name (:kind analysis))]]
        (is (=? {:kind (:kind analysis)} (normalize (assoc analysis :kind kind))))
        (is (nil? (error (assoc analysis :kind kind))))))
    (testing "an analysis is read by its kind when its keys are strings, as from JS"
      (is (=? {:kind :habit, :habit.values :percent, :granularity :week}
              (normalize {"kind" "habit", "habit.values" "percent", "granularity" "week"})))
      (is (=? {:kind :cohorts, :cohorts.return-rule :or-later, :granularity :month}
              (normalize {"kind" "cohorts", "cohorts.return_rule" "or-later", "granularity" "month"})))
      (is (=? {:cohorts.view :curves, :cohorts.lines :average, :cohorts.x-axis :date, :cohorts.values :count}
              (normalize {"kind"           "cohorts"
                          "cohorts.view"   "curves"
                          "cohorts.lines"  "average"
                          "cohorts.x_axis" "date"
                          "cohorts.values" "count"}))))
    (testing "an unknown or a missing kind is not an analysis"
      (is (= ["Invalid analysis :kind"] (error (assoc habit :kind "determination"))))
      (is (= ["Invalid analysis :kind"] (error (dissoc habit :kind)))))
    (testing "a kind requires its own settings"
      (is (=? {:habit.values ["missing required key"]} (error (dissoc habit :habit.values))))
      (is (=? {:cohorts.return-rule ["missing required key"]} (error (dissoc cohorts :cohorts.return-rule))))
      (doseq [setting [:cohorts.view :cohorts.lines :cohorts.x-axis :cohorts.values]]
        (is (=? {setting ["missing required key"]} (error (dissoc cohorts setting))))
        (is (=? {setting [some?]} (error (assoc cohorts setting "funnel"))))))
    (testing "a setting that no kind has is not accepted"
      (is (=? {:funnel.steps ["disallowed key"]} (error (assoc habit :funnel.steps [])))))
    (testing "a setting of another kind is not accepted"
      (is (=? {:habit.values ["disallowed key"]} (error (assoc cohorts :habit.values "count"))))
      (is (=? {:cohorts.return-rule ["disallowed key"]} (error (assoc habit :cohorts.return-rule "exactly"))))
      (testing "Cohorts can show the periods after the last event, and Habit can't"
        (doseq [show? [true false]]
          (is (nil? (error (assoc cohorts :cohorts.show-empty-periods show?)))))
        (is (=? {:cohorts.show-empty-periods [some?]} (error (assoc cohorts :cohorts.show-empty-periods "yes"))))
        (is (=? {:cohorts.show-empty-periods ["disallowed key"]}
                (error (assoc habit :cohorts.show-empty-periods true)))))
      (testing "nor a granularity that the kind doesn't have"
        (is (=? {:granularity [some?]} (error (assoc habit :granularity "month"))))
        (is (=? {:granularity [some?]} (error (assoc cohorts :granularity "year"))))))
    (testing "the settings every kind shares are accepted"
      (doseq [analysis [habit cohorts]]
        (is (nil? (error (assoc analysis
                                :display.settings {:graph.show_values true}
                                :display.colors   {"series" "accent3"}))))))
    (testing "a picked color is the name of a palette color"
      (doseq [color-name ["accent0" "accent7-dark" "accent-gray" "accent-gray-light"]]
        (is (nil? (error (assoc habit :display.colors {"series" color-name})))))
      (doseq [color-name ["#EF8C8C" "accent8" "core-brand"]]
        (is (=? {:display.colors some?} (error (assoc habit :display.colors {"series" color-name}))))))))

(deftest ^:parallel lifecycle-test
  (let [{:keys [base-query] :as analysis} (make-lifecycle-analysis)
        column      #(filterable-column base-query %)
        past-weeks  (lib/time-interval (column "CREATED_AT") -13 :week)
        big-order   {:name "Big order", :conditions [(lib/> (column "TOTAL") 100)]}
        ;; The test tables have no sessions, so an order's product stands in for one.
        session-key (column/column-unique-key (m/find-first #(= "PRODUCT_ID" (:name %))
                                                            (lib/returned-columns base-query)))]
    (doseq [[description settings] {"people"             {}
                                    "events"             {:counting :event}
                                    "sessions"           {:counting :session, :columns.session session-key}
                                    "in a date range"    {:date-range past-weeks}
                                    "of an active event" {:lifecycle.active big-order}
                                    "with a breakout"    {:breakout   (lib/ref (column "DISCOUNT"))
                                                          :date-range past-weeks}}
            granularity            [:day :week :month]
            :let                   [query (analysis/->mbql (merge analysis settings {:granularity granularity}))]]
      (testing (str description ", by " (name granularity))
        (is (mr/validate ::lib.schema/query query))
        (testing "is marked as an analysis, which has a row limit of its own"
          (is (= :lifecycle (:product-analysis query))))
        (testing "reads the events twice when CTEs are inlined, as ClickHouse does"
          (is (= 2 (table-reads query))))
        (testing "returns the columns the chart looks up by name, with the unit of the period"
          (is (=? (cond->> [{:name "__mb_period", :lib/temporal-unit granularity} {:name "__mb_state"} {:name "__mb_value"}]
                    (:breakout settings) (cons {:name "__mb_breakout"}))
                  (lib/returned-columns query))))))
    (testing "sessions can't be counted without a session column"
      (doseq [session-key [nil "column-unique-key-v1$NOT_A_COLUMN"]]
        (is (=? {:status-code 400}
                (try (analysis/->mbql (assoc analysis :counting :session, :columns.session session-key)) nil
                     (catch #?(:clj Exception :cljs js/Error) e (ex-data e)))))))))

(deftest ^:parallel custom-columns-test
  (doseq [{:keys [kind base-query] :as analysis} [(make-analysis) (make-cohorts-analysis) (make-lifecycle-analysis)]
          :let [columns  (m/index-by :name (lib/returned-columns base-query))
                custom   (-> base-query
                             (lib/expression "Who" (lib/+ (columns "USER_ID") 1))
                             (lib/expression "When" (lib/datetime-add (columns "CREATED_AT") 1 :day))
                             (lib/expression "Session" (lib/+ (columns "PRODUCT_ID") 1)))
                key-of   (into {} (map (juxt :name column/column-unique-key)) (lib/returned-columns custom))
                analysis (assoc analysis
                                :base-query        custom
                                :columns.person    (key-of "Who")
                                :columns.timestamp (key-of "When")
                                :columns.session   (key-of "Session"))]
          breakout [nil (lib/ref (columns "DISCOUNT"))]
          counting [:person :session]]
    (testing (str kind " takes custom columns " (if breakout "with" "without") " a breakout, counting " counting)
      (is (mr/validate ::lib.schema/query
                       (analysis/->mbql (cond-> (assoc analysis :counting counting)
                                          breakout (assoc :breakout breakout))))))))

(defn- added-names
  "The names of the columns that the stages of `query` define, without those that `base-query` has."
  [query base-query]
  (let [defined (fn [query]
                  (into #{}
                        (comp (filter map?)
                              (mapcat (juxt :lib/expression-name :name :column-name))
                              (remove nil?))
                        (tree-seq coll? seq (:stages query))))]
    (remove (defined base-query) (defined query))))

(defn- column-titles [query]
  (map :display-name (lib/returned-columns query)))

(deftest ^:parallel planner-columns-test
  (let [orders  (m/index-by :name (lib/returned-columns (orders-query)))
        event   {:name "Big order", :conditions [(lib/> (orders "TOTAL") 100)]}
        by-date {:cohorts.view :curves, :cohorts.lines :each, :cohorts.x-axis :date}]
    (doseq [[analysis chart-titles dimensions drill-titles]
            [[(assoc (make-analysis) :habit.active event)
              ["Days active" "People"]
              ["__mb_periods"]
              ["User ID" "Days active"]]
             [(assoc (make-cohorts-analysis) :cohorts.start event, :cohorts.return event)
              ["Cohort: Week" "Weeks since start" "Cohort size" "Retained people" "Events per returning person"
               "Retained"]
              ["__mb_cohort" "__mb_offset"]
              [some? "Cohort" "Weeks since start" "Return events"]]
             [(merge (make-cohorts-analysis) by-date {:cohorts.return-rule :or-later})
              ["Cohort: Week" "Date: Week" "Weeks since start" "Cohort size" "Retained people"
               "Events per returning person" "Retained"]
              ["__mb_cohort" "__mb_date"]
              [some? "Cohort" "Weeks since start" "Return events" "Date"]]
             [(assoc (make-lifecycle-analysis) :lifecycle.active event)
              ["Period: Week" "State" "People"]
              ["__mb_period" "__mb_state"]
              ["User ID" "Period: Week" "State"]]
             [(assoc (make-lifecycle-analysis) :counting :event)
              ["Period: Week" "State" "Events"]
              ["__mb_period" "__mb_state"]
              ["User ID" "Period: Week" "State" "Events"]]]
            [breakout breakout-title] [[nil nil]
                                       [(lib/ref (orders "DISCOUNT")) "Discount"]
                                       [(lib/with-temporal-bucket (lib/ref (orders "CREATED_AT")) :month)
                                        "Created At: Month"]
                                       [(lib/with-temporal-bucket (lib/ref (orders "CREATED_AT")) :day-of-week)
                                        "Created At: Day of week"]]
            ;; Broken out, a cohort is a group of the breakout, and there is no other column for it.
            :let [cohorts?  (= :cohorts (:kind analysis))
                  by-date?  (= :date (:cohorts.x-axis analysis))
                  broken-out (fn [titles add]
                               (cond
                                 (not breakout) titles
                                 cohorts?       (map #(if (#{"Cohort" "Cohort: Week"} %) breakout-title %) titles)
                                 :else          (add breakout-title titles)))
                  analysis  (cond-> analysis breakout (assoc :breakout breakout))]
            :when (not (and by-date? breakout))]
      (testing (str (:kind analysis) (when by-date? " by date") (when breakout-title (str " by " breakout-title)))
        (let [chart (analysis/->mbql analysis)
              cols  (m/index-by :name (lib/returned-columns chart))
              drill (analysis/->mbql
                     (assoc analysis :drill {:type       :actors
                                             :dimensions (for [column-name dimensions]
                                                           {:column (column/column-unique-key (cols column-name))
                                                            :value  1})}))]
          (testing "gives every column it adds a name users don't"
            (is (empty? (remove #(re-find #"^__mb_" %)
                                (mapcat #(added-names % (:base-query analysis)) [chart drill])))))
          (testing "titles them for people, in the chart"
            (is (= (broken-out chart-titles cons) (column-titles chart))))
          (testing "and in the drill"
            (is (=? (broken-out drill-titles (fn [title [person & more]] (list* person title more)))
                    (take (cond-> (count drill-titles) (and breakout (not cohorts?)) inc) (column-titles drill))))))))))

(deftest ^:parallel same-named-custom-column-test
  (doseq [analysis [(make-analysis) (make-cohorts-analysis) (make-lifecycle-analysis)]
          :let [columns (m/index-by :name (lib/returned-columns (:base-query analysis)))
                custom  (lib/expression (:base-query analysis) "CREATED_AT" (lib/+ (columns "USER_ID") 1))
                person  (last (lib/returned-columns custom))
                query   (analysis/->mbql (assoc analysis
                                                :base-query     custom
                                                :columns.person (column/column-unique-key person)
                                                :drill          {:type :actors, :dimensions []}))]]
    (testing (str "a " (name (:kind analysis)) " drill titles a custom person column with a table column's name as such")
      (is (mr/validate ::lib.schema/query query))
      ;; Cohorts joins the people in, and the title of a joined column starts with the name of its join.
      (is (contains? #{"CREATED_AT" "people → CREATED_AT"} (first (column-titles query)))))))

(deftest ^:parallel lifecycle-drill-test
  (let [{:keys [base-query] :as analysis} (make-lifecycle-analysis)
        analysis    (assoc analysis :breakout (lib/ref (filterable-column base-query "DISCOUNT")))
        result-key  (comp column/column-unique-key
                          (m/index-by :name (lib/returned-columns (analysis/->mbql analysis))))
        drill       (fn [dimensions] {:type :actors, :dimensions dimensions})
        cell        (drill [{:column (result-key "__mb_breakout"), :value 5}
                            {:column (result-key "__mb_period"), :value "2026-01-04T00:00:00Z"}
                            {:column (result-key "__mb_state"), :value "dormant"}])
        people-cols ["ADDRESS" "EMAIL" "PASSWORD" "NAME" "CITY" "LONGITUDE" "STATE"
                     "SOURCE" "BIRTH_DATE" "ZIP" "LATITUDE" "CREATED_AT"]]
    (testing (str "a drill returns the person first, then what the planner knows about them, "
                  "then their row in the people table")
      (let [query (analysis/->mbql (assoc analysis :drill cell))]
        (is (mr/validate ::lib.schema/query query))
        (is (= (into ["USER_ID" "__mb_breakout" "__mb_period" "__mb_state"] people-cols)
               (map :name (lib/returned-columns query))))
        (testing "and reads the events no more often than the chart"
          (is (= 2 (table-reads query))))))
    (testing "counting events, it also lists how many of them each person adds to the bar"
      (is (= (into ["USER_ID" "__mb_breakout" "__mb_period" "__mb_state" "__mb_events"] people-cols)
             (map :name (lib/returned-columns (analysis/->mbql (assoc analysis :counting :event, :drill cell)))))))
    (testing "a drill whose column isn't one the people have throws an exception"
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"names a column the analysis doesn't have"
                            (analysis/->mbql (assoc analysis :drill (drill [{:column (result-key "__mb_value"), :value 3}]))))))))

(deftest ^:parallel lifecycle-unsupported-database-test
  (doseq [features (cons #{} (map #(disj lifecycle-features %) lifecycle-features))
          :let [mp       (meta/updated-metadata-provider assoc :features features)
                analysis (assoc (make-lifecycle-analysis)
                                :base-query (lib/query mp (lib.metadata/table mp (meta/id :orders))))]]
    (testing (str "a database with only " features " refuses lifecycle")
      (is (=? {:status-code 400, :missing-features seq}
              (try (analysis/->mbql analysis) nil
                   (catch #?(:clj Exception :cljs js/Error) e (ex-data e))))))))
