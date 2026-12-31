(ns metabase.query-processor.compilation-laziness-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

;; need more fields than seq chunking size
(defrecord ^:private NoLazinessDatasetDefinition [num-fields])

(defn- no-laziness-dataset-definition-field-names [num-fields]
  (for [i (range num-fields)]
    (format "field_%04d" i)))

(defmethod mt/get-dataset-definition NoLazinessDatasetDefinition
  [{:keys [num-fields]}]
  (mt/dataset-definition
   (format "no-laziness-%d" num-fields)
   [["lots-of-fields"
     (concat
      [{:field-name "a", :base-type :type/Integer}
       {:field-name "b", :base-type :type/Integer}]
      (for [field (no-laziness-dataset-definition-field-names num-fields)]
        {:field-name (name field), :base-type :type/Integer}))
     ;; one row
     [(range (+ num-fields 2))]]]))

(defn- no-laziness-dataset-definition [num-fields]
  (->NoLazinessDatasetDefinition num-fields))

;; Make sure no part of query compilation is lazy as that won't play well with dynamic bindings.
(deftest ^:parallel no-lazyness-test
  (mt/dataset (no-laziness-dataset-definition 300)
    (let [mp        (mt/metadata-provider)
          table-id  (mt/id :lots-of-fields)
          a-id      (mt/id :lots-of-fields :a)
          b-id      (mt/id :lots-of-fields :b)
          field-ids (t2/select-pks-vec :model/Field
                                       :table_id table-id
                                       :id       [:not-in #{a-id b-id}]
                                       {:order-by [[:name :asc]]})
          base      (-> (lib/query mp (lib.metadata/table mp table-id))
                        (lib/expression "c" (lib/+ (lib.metadata/field mp a-id)
                                                   (lib.metadata/field mp b-id))))
          expr-col  (m/find-first #(= :source/expressions (:lib/source %)) (lib/visible-columns base))
          counted   (fn [num-fields]
                      (let [fields (into [expr-col]
                                         (map #(lib.metadata/field mp %))
                                         (take num-fields field-ids))
                            ;; Don't warm the metadata provider used by the counted query.
                            query  (lib/query (mt/metadata-provider) (lib/with-fields base fields))]
                        (t2/with-call-count [call-count-fn]
                          (mt/with-native-query-testing-context query
                            (is (= 1
                                   (-> (qp/process-query query) mt/rows ffirst))))
                          (call-count-fn))))]
      (counted 1)
      (testing "# of app DB calls should not grow with the number of Fields"
        (is (= (min (counted 10) (counted 10))
               (min (counted 300) (counted 300))))))))
