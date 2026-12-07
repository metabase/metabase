(ns metabase-enterprise.transforms-inspector.lens.join-analysis-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.lens.join-analysis :as join-analysis]))

(set! *warn-on-reflection* true)

(comment join-analysis/keep-me)

;;; -------------------------------------------------- Native (HoneySQL) tests --------------------------------------------------

(deftest build-native-join-step-hsql-single-condition-test
  (testing "single-condition left join uses COUNT(CASE WHEN condition THEN 1 END)"
    (let [joins [{:strategy       :left-join
                  :join-table     :products
                  :join-condition [:= :orders.product_id :products.id]}]]
      (is (= {:select   [[[:count :*]] [[:count [:case [:= :orders.product_id :products.id] [:inline 1]]]]]
              :from     [:orders]
              :join-by  [:left-join [:products [:= :orders.product_id :products.id]]]}
             (#'join-analysis/build-native-join-step-hsql :orders joins))))))

(deftest build-native-join-step-hsql-multi-condition-test
  (testing "multi-condition left join uses the full AND condition in CASE WHEN"
    (let [condition [:and [:= :t1.id :t2.id] [:= :t1.foo :t2.foo]]
          joins     [{:strategy       :left-join
                      :join-table     :t2
                      :join-condition condition}]]
      (is (= {:select   [[[:count :*]] [[:count [:case condition [:inline 1]]]]]
              :from     [:t1]
              :join-by  [:left-join [:t2 condition]]}
             (#'join-analysis/build-native-join-step-hsql :t1 joins))))))

(deftest build-native-join-step-hsql-right-join-test
  (testing "right join also uses CASE WHEN condition"
    (let [joins [{:strategy       :right-join
                  :join-table     :products
                  :join-condition [:= :orders.product_id :products.id]}]]
      (is (= {:select   [[[:count :*]] [[:count [:case [:= :orders.product_id :products.id] [:inline 1]]]]]
              :from     [:orders]
              :join-by  [:right-join [:products [:= :orders.product_id :products.id]]]}
             (#'join-analysis/build-native-join-step-hsql :orders joins))))))
