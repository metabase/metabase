(ns metabase.lib.repair-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.util.malli.registry :as mr]))

(def ^:private dangling-uuid "00000000-0000-0000-0000-000000000000")

(defn- ordered-by-first-aggregation [query]
  (lib/order-by query (lib/aggregation-ref query 0)))

(defn- dangle [query path-to-stage]
  (assoc-in query (conj path-to-stage :order-by 0 2 2) dangling-uuid))

(deftest ^:parallel repoint-dangling-aggregation-refs-test
  (let [counted (ordered-by-first-aggregation (lib/aggregate (lib.tu/venues-query) (lib/count)))]
    (testing "a dangling ref is pointed at the only aggregation of its stage"
      (let [dangling (dangle counted [:stages 0])]
        (is (not (mr/validate ::lib.schema/query dangling)))
        (is (= counted (lib/repoint-dangling-aggregation-refs dangling)))))
    (testing "in the stage of a join too"
      (let [source (ordered-by-first-aggregation
                    (lib/aggregate (lib/query meta/metadata-provider (meta/table-metadata :categories)) (lib/count)))
            joined (lib/join (lib.tu/venues-query)
                             (lib/join-clause source [(lib/= (meta/field-metadata :venues :category-id)
                                                             (meta/field-metadata :categories :id))]))]
        (is (= joined
               (lib/repoint-dangling-aggregation-refs (dangle joined [:stages 0 :joins 0 :stages 0]))))))
    (testing "a query whose refs resolve is unchanged"
      (is (= counted (lib/repoint-dangling-aggregation-refs counted)))))
  (testing "with several aggregations the target is unknown, so the ref stays"
    (let [dangling    (-> (lib.tu/venues-query)
                          (lib/aggregate (lib/count))
                          (lib/aggregate (lib/sum (meta/field-metadata :venues :price)))
                          ordered-by-first-aggregation
                          (dangle [:stages 0]))
          first-uuid  (get-in dangling [:stages 0 :aggregation 0 1 :lib/uuid])
          shared-uuid (assoc-in dangling [:stages 0 :aggregation 1 1 :lib/uuid] first-uuid)]
      (is (= dangling (lib/repoint-dangling-aggregation-refs dangling)))
      (is (= shared-uuid (lib/repoint-dangling-aggregation-refs shared-uuid))
          "also when the aggregations share a uuid"))))
