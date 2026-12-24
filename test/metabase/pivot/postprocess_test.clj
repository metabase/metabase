(ns metabase.pivot.postprocess-test
  (:require
   [clojure.test :refer :all]
   [metabase.pivot.postprocess :as pivot.postprocess]))

(deftest ^:parallel build-top-headers-test
  (testing "builds top headers with single level hierarchy"
    (let [top-header-items [{:depth 0 :value "A" :span 2}
                            {:depth 0 :value "B" :span 1}]
          left-header-items [{:depth 0 :value "Row1" :span 1 :offset 0 :maxDepthBelow 0}]
          row-indexes [0]
          display-name-for-col (fn [idx] (condp = idx 0 "Row"))
          result (#'pivot.postprocess/build-top-headers top-header-items left-header-items row-indexes display-name-for-col)]
      (is (= [["Row" "A" "A" "B"]]
             result)))))

(deftest ^:parallel build-top-headers-test-2
  (testing "builds top headers with multi-level hierarchy"
    (let [top-header-items [{:depth 0 :value "A" :span 2}
                            {:depth 1 :value "X" :span 1}
                            {:depth 1 :value "Y" :span 1}
                            {:depth 0 :value "B" :span 1}
                            {:depth 1 :value "Z" :span 1}]
          left-header-items [{:depth 0 :value "Region" :span 2 :offset 0 :maxDepthBelow 1}
                             {:depth 1 :value "Country" :span 1 :offset 0 :maxDepthBelow 0}]
          row-indexes [0 1]
          display-name-for-col (fn [idx] (condp = idx 0 "Row1" 1 "Row2"))
          result (#'pivot.postprocess/build-top-headers top-header-items left-header-items row-indexes display-name-for-col)]
      (is (= [[nil nil "A" "A" "B"]
              ["Row1" "Row2" "X" "Y" "Z"]]
             result)))))

(deftest ^:parallel build-top-headers-test-3
  (testing "handles the case where the max depth of the left-header-items tree is less than the count of row-indexes (#58340)"
    (let [top-header-items [{:depth 0 :value "A" :span 2}
                            {:depth 1 :value "X" :span 1}
                            {:depth 1 :value "Y" :span 1}
                            {:depth 0 :value "B" :span 1}
                            {:depth 1 :value "Z" :span 1}]
          left-header-items [{:depth 0 :value "Region" :span 2 :offset 0 :maxDepthBelow 0}]
          row-indexes [0 1]
          display-name-for-col (fn [idx] (condp = idx 0 "Row1" 1 "Row2"))
          result (#'pivot.postprocess/build-top-headers top-header-items left-header-items row-indexes display-name-for-col)]
      ;; Number of left columns should match the depth of left-header-items, to account for cases where entire columns
      ;; are collapsed and thus are omitted from the export
      (is (= [[nil "A" "A" "B"]
              ["Row1" "X" "Y" "Z"]]
             result)))))

(deftest ^:parallel build-top-headers-test-4
  (testing "handles empty top header items without error"
    (let [top-header-items []
          left-header-items [{:depth 0 :value "Row1" :span 1 :offset 0 :maxDepthBelow 0}]
          row-indexes [0]
          display-name-for-col (fn [idx] (condp = idx 0 "Row"))
          result (#'pivot.postprocess/build-top-headers top-header-items left-header-items row-indexes display-name-for-col)]
      (is (= [["Row"]]
             result)))))

(deftest ^:parallel build-left-headers-test
  (testing "builds left headers with single level hierarchy"
    (let [left-header-items [{:depth 0 :value "A" :span 1 :offset 0}
                             {:depth 0 :value "B" :span 1 :offset 1}]
          result (#'pivot.postprocess/build-left-headers left-header-items)]
      (is (= [["A"]
              ["B"]]
             result))))
  (testing "builds left headers with multi-level hierarchy"
    (let [left-header-items [{:depth 0 :value "A" :span 2 :offset 0}
                             {:depth 1 :value "X" :span 1 :offset 0}
                             {:depth 1 :value "Y" :span 1 :offset 1}
                             {:depth 0 :value "B" :span 1 :offset 2}
                             {:depth 1 :value "Z" :span 1 :offset 2}]
          result (#'pivot.postprocess/build-left-headers left-header-items)]
      (is (= [["A" "X"]
              ["A" "Y"]
              ["B" "Z"]]
             result))))
  (testing "handles empty left header items without error"
    (let [left-header-items []
          result (#'pivot.postprocess/build-left-headers left-header-items)]
      (is (= []
             result)))))

(deftest ^:parallel build-full-pivot-test
  (testing "builds full pivot table correctly"
    (let [get-row-section (fn [col-idx row-idx]
                            (case [col-idx row-idx]
                              [0 0] [{:value "100"}]
                              [0 1] [{:value "200"}]
                              [1 0] [{:value "300"}]
                              [1 1] [{:value "400"}]
                              []))
          left-headers [["Row A"]
                        ["Row B"]]
          top-headers [["" "Col X" "Col Y"]]
          measure-count 1
          result (#'pivot.postprocess/build-full-pivot get-row-section left-headers top-headers measure-count)]
      (is (= [["" "Col X" "Col Y"]
              ["Row A" "100" "300"]
              ["Row B" "200" "400"]]
             result)))))

(deftest ^:parallel build-full-pivot-test-2
  (testing "handles multiple measures per column"
    (let [get-row-section (fn [col-idx row-idx]
                            (case [col-idx row-idx]
                              [0 0] [{:value "100"} {:value "101"}]
                              [0 1] [{:value "200"} {:value "201"}]
                              [1 0] [{:value "300"} {:value "301"}]
                              [1 1] [{:value "400"} {:value "401"}]
                              []))
          left-headers [["Row A"]
                        ["Row B"]]
          top-headers [["" "Col X" "Col X" "Col Y" "Col Y"]]
          measure-count 2
          result (#'pivot.postprocess/build-full-pivot get-row-section left-headers top-headers measure-count)]
      (is (= [["" "Col X" "Col X" "Col Y" "Col Y"]
              ["Row A" "100" "101" "300" "301"]
              ["Row B" "200" "201" "400" "401"]]
             result)))))

(deftest ^:parallel build-full-pivot-test-3
  (testing "handles empty left headers without error"
    (let [get-row-section (fn [col-idx row-idx]
                            (case [col-idx row-idx]
                              [0 0] [{:value "100"}]
                              []))
          left-headers []
          top-headers [["" "Col X"]]
          measure-count 1
          result (#'pivot.postprocess/build-full-pivot get-row-section left-headers top-headers measure-count)]
      (is (= [["" "Col X"]
              ["100"]]
             result)))))

(deftest ^:parallel build-full-pivot-test-4
  (testing "handles no values in row sections without error"
    (let [get-row-section (constantly [])
          left-headers [["Row A"]]
          top-headers [["" "Col X"]]
          measure-count 1
          result (#'pivot.postprocess/build-full-pivot get-row-section left-headers top-headers measure-count)]
      (is (= [["" "Col X"]
              ["Row A"]]
             result)))))

(deftest ^:parallel build-full-pivot-test-5
  (testing "handles zero measure-count with no error"
    (let [get-row-section (constantly [])
          left-headers []
          top-headers [["" "Col X"]]
          measure-count 0
          result (#'pivot.postprocess/build-full-pivot get-row-section left-headers top-headers measure-count)]
      (is (= [["" "Col X"]
              []]
             result)))))

(deftest ^:parallel pivot-output-preserves-exact-decimal-groups-test
  (let [cols [{:name "Account", :display_name "Account", :source :breakout, :base_type :type/Decimal}
              {:name "Channel", :display_name "Channel", :source :breakout, :base_type :type/Text}
              {:name "pivot-grouping", :display_name "pivot-grouping", :source :breakout, :base_type :type/Integer}
              {:name "Total", :display_name "Total", :source :aggregation, :base_type :type/Integer}]
        rows [[9007199254740993M "Online" 0 20]
              [9007199254740992M "Online" 0 10]
              [9007199254740993M "Store" 0 7]
              [9007199254740992M "Store" 0 5]
              [9007199254740993.00M nil 2 27]
              [9007199254740992.00M nil 2 15]
              [nil "Online" 1 30]
              [nil "Store" 1 12]
              [nil nil 3 42]]
        formatters {:row-formatters [identity], :col-formatters [identity], :val-formatters [identity]}
        output (fn [row-index col-index sort-order]
                 (pivot.postprocess/build-pivot-output
                  {:data {:cols cols, :rows rows}
                   :settings {:pivot_table.column_split {:rows [(:name (nth cols row-index))]
                                                         :columns [(:name (nth cols col-index))]
                                                         :values ["Total"]}
                              :column_settings {"[\"name\",\"Account\"]" {:pivot_table.column_sort_order sort-order}}}
                   :format-rows? false
                   :pivot-export-options {:pivot-rows [row-index], :pivot-cols [col-index], :pivot-measures [2]}}
                  formatters))
        normalize-row-labels (fn [grid]
                               (mapv (fn [[label & values]]
                                       (into [(if (number? label) (bigdec label) label)] values))
                                     grid))]
    (testing "Decimal account groups stay distinct and sort correctly on the row axis"
      (is (= [["Account" "Online" "Store" "Row totals"]
              [9007199254740992M 10 5 15]
              [9007199254740993M 20 7 27]
              ["Grand totals" 30 12 42]]
             (normalize-row-labels (output 0 1 "ascending"))))
      (is (= [["Account" "Online" "Store" "Row totals"]
              [9007199254740993M 20 7 27]
              [9007199254740992M 10 5 15]
              ["Grand totals" 30 12 42]]
             (normalize-row-labels (output 0 1 "descending")))))
    (testing "Distinct account groups and subtotals are also preserved when pivoted to columns"
      (let [[header & data] (output 1 0 "ascending")]
        (is (= [["Channel" 9007199254740992M 9007199254740993M "Row totals"]
                ["Online" 10 20 30]
                ["Store" 5 7 12]
                ["Grand totals" 15 27 42]]
               (into [(mapv (fn [label] (if (number? label) (bigdec label) label)) header)] data)))))))
