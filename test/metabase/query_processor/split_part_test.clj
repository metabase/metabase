(ns ^:mb/driver-tests metabase.query-processor.split-part-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]))

(defn- add-splits [query cases]
  (reduce (fn [q [i {:keys [text delimiter position]}]]
            (lib/expression q (str "split_" i) (lib/split-part text delimiter (lib/fresh-uuids position))))
          query
          (map-indexed vector cases)))

(defn- check-field-splits [delimiters positions index-expression]
  (let [mp     (mt/metadata-provider)
        fields (mapv #(lib.metadata/field mp (mt/id :people %)) [:name :zip :password :address])
        cases  (for [[field-index field] (map-indexed vector fields)
                     delimiter          delimiters
                     position           positions]
                 {:field-index field-index, :text field, :delimiter delimiter, :position position})
        query  (cond-> (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                           (lib/with-fields fields))
                 index-expression (lib/expression "idx" index-expression))
        result (-> query (add-splits cases) (lib/limit 100) qp/process-query)
        cols   (mt/cols result)
        rows   (mt/rows result)
        offset (+ (count fields) (if index-expression 1 0))]
    (is (seq rows))
    (doseq [[i {:keys [field-index delimiter position]}] (map-indexed vector cases)]
      (let [col (+ offset i)]
        (testing (str (:name (nth fields field-index)) ", delimiter " (pr-str delimiter) ", position " position)
          (is (= :type/Text (:base_type (nth cols col))))
          (doseq [row rows]
            (let [text     (nth row field-index)
                  index    (if index-expression (long (nth row (count fields))) position)
                  expected (get (str/split text (re-pattern delimiter)) (dec index) "")
                  actual   (nth row col)]
              (is (string? actual))
              (is (= expected actual) (pr-str text)))))))))

(deftest ^:parallel split-part-test
  (mt/test-drivers (mt/normal-drivers-with-feature :split-part)
    (check-field-splits [" " "-" "7"] [1 2 3] nil)))

(deftest ^:parallel split-part-test-expressions
  (mt/test-drivers (mt/normal-drivers-with-feature :split-part)
    (let [index (lib/+ 0 1)]
      (check-field-splits [" "] [index] index))))

(defn- check-literal-splits [cases]
  (let [mp     (mt/metadata-provider)
        result (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                   (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))])
                   (add-splits cases)
                   (lib/limit 1)
                   qp/process-query)
        cols   (mt/cols result)
        rows   (mt/rows result)]
    (is (= 1 (count rows)))
    (doseq [[i {:keys [expected msg text delimiter position]}] (map-indexed vector cases)]
      (testing (str msg " " (pr-str [text delimiter position]))
        (let [actual (nth (first rows) (inc i))]
          (is (= :type/Text (:base_type (nth cols (inc i)))))
          (is (string? actual))
          (is (= expected actual)))))))

(deftest ^:parallel split-part-test-examples
  (mt/test-drivers (mt/normal-drivers-with-feature :split-part)
    (check-literal-splits
     [{:text "ABC-123"   :delimiter "-"        :position 1 :expected "ABC"     :msg "Easy case."}
      {:text "ABC-123"   :delimiter "-"        :position 2 :expected "123"     :msg "Easy case."}
      {:text "ABC-123"   :delimiter "-"        :position 3 :expected ""        :msg "Position too high."}
      {:text "John Doe"  :delimiter " "        :position 1 :expected "John"    :msg "Single space delimiter."}
      {:text "/ABC/123/" :delimiter "/"        :position 1 :expected ""        :msg "Empty part when delimiter is first char."}
      {:text "/ABC/123/" :delimiter "/"        :position 2 :expected "ABC"     :msg "First part of path."}
      {:text "/ABC/123/" :delimiter "/"        :position 3 :expected "123"     :msg "Second part of path."}
      {:text "/ABC/123/" :delimiter "/"        :position 4 :expected ""        :msg "Empty part when delimiter is last char."}
      {:text "/ABC/123/" :delimiter "/"        :position 9 :expected ""        :msg "Empty part when position out of bounds."}
      {:text "ABC-123"   :delimiter ","        :position 1 :expected "ABC-123" :msg "Delimiter doesn't exist."}
      {:text "ABC-123"   :delimiter "ABC-123"  :position 1 :expected ""        :msg "Delimiter matches whole string."}
      {:text "ABC-123"   :delimiter "ABC-123"  :position 2 :expected ""        :msg "Delimiter matches whole string."}
      {:text "ABC-123"   :delimiter "ABC-1235" :position 1 :expected "ABC-123" :msg "Delimiter longer than whole string."}])))

(deftest ^:parallel split-part-test-corner-cases
  (mt/test-drivers (mt/normal-drivers-with-feature :split-part)
    (check-literal-splits
     [{:text "ABC-123-XYZ" :delimiter "-" :position (lib/- 0 1) :expected "" :msg "Negative position"}
      {:text "ABC-123-XYZ" :delimiter "-" :position (lib/- 0 0) :expected "" :msg "Zero position"}])))

(deftest ^:parallel split-part-test-illegal
  (mt/test-drivers (mt/normal-drivers-with-feature :split-part)
    (let [mp (mt/metadata-provider)
          examples [{:text "" :delimiter "" :position 1 :msg "Empty delimiter"}
                    {:text "" :delimiter (lib/concat "" "j") :position 1 :msg "expression delimiter"}
                    {:text "" :delimiter (lib.metadata/field mp (mt/id :people :id)) :position 1 :msg "field delimiter"}
                    {:text "John Doe" :delimiter " " :position 0 :msg "Zero position."}
                    {:text "John Doe" :delimiter " " :position -1 :msg "Negative position."}]]
      (doseq [{:keys [text delimiter position msg]} examples]
        (testing (str "split part: " msg)
          (is (thrown? Exception
                       (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                           (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))])
                           (lib/expression "SPLITPART" (lib/split-part text delimiter position))
                           (lib/limit 1)))
              msg))))))
