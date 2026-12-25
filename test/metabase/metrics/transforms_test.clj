(ns metabase.metrics.transforms-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.metrics.transforms :as metrics.transforms]))

(deftest ^:parallel normalize-target-ref-expression-test
  (testing "legacy expression refs keep their name (regression: the name was dropped, yielding [:expression {} nil])"
    (testing "2-element legacy ref"
      (let [[tag opts nm] (metrics.transforms/normalize-target-ref ["expression" "Category"])]
        (is (= :expression tag))
        (is (map? opts))
        (is (= "Category" nm))))
    (testing "3-element legacy ref with trailing nil options"
      (is (= "Category" (nth (metrics.transforms/normalize-target-ref ["expression" "Category" nil]) 2))))
    (testing "3-element legacy ref with options carries them into MBQL-5 opts position"
      (let [[tag opts nm] (metrics.transforms/normalize-target-ref ["expression" "Category" {:base-type "type/Text"}])]
        (is (= :expression tag))
        (is (= :type/Text (:base-type opts)))
        (is (= "Category" nm))))
    (testing "an already-MBQL-5 expression ref is left untouched"
      (is (= "Category"
             (nth (metrics.transforms/normalize-target-ref [:expression {:lib/uuid (str (random-uuid))} "Category"]) 2))))))

(deftest ^:parallel normalize-target-ref-field-test
  (testing "legacy field refs still relocate the id into MBQL-5 position (unchanged behavior)"
    (is (= 7 (nth (metrics.transforms/normalize-target-ref ["field" 7 nil]) 2)))
    (is (= 7 (nth (metrics.transforms/normalize-target-ref ["field" {} 7]) 2)))))

(deftest ^:parallel normalize-dimension-test
  (testing "the enum values of a dimension read from a file become keywords"
    (let [dimension {:id               (str (random-uuid))
                     :name             "category"
                     :display-name     "Category"
                     :effective-type   :type/Text
                     :semantic-type    :type/Category
                     :has-field-values :list
                     :status           :status/active
                     :sources          [{:type :field :field-id 1}]}]
      (is (= dimension
             (metrics.transforms/normalize-dimension
              (merge dimension {:effective-type   "type/Text"
                                :semantic-type    "type/Category"
                                :has-field-values "list"
                                :status           "status/active"
                                :sources          [{:type "field" :field-id 1}]})))))))

(deftest ^:parallel normalize-dimension-mapping-test
  (is (=? {:dimension-id "d1"
           :type         :table
           :table-id     5
           :target       [:field {:base-type :type/Text} 9]}
          (metrics.transforms/normalize-dimension-mapping
           {:dimension-id "d1"
            :type         "table"
            :table-id     5
            :target       ["field" {:base-type "type/Text"} 9]}))))
