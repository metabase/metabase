(ns metabase-enterprise.http-actions.parameter-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest computed-parameters-test
  (mt/with-premium-features #{:data-apps}
    (testing "parameters map their types, an enum takes its values from a static list, and a hidden one is left out"
      (is (= [{:id "deal_id" :slug "deal_id" :name "Deal ID" :type :number/=
               :target [:variable [:template-tag "deal_id"]] :required true}
              {:id "pct" :slug "pct" :name "Pct" :type :number/= :target [:variable [:template-tag "pct"]]
               :required false}
              {:id "reason" :slug "reason" :name "Reason" :type :string/= :target [:variable [:template-tag "reason"]]
               :required false}
              {:id "priority" :slug "priority" :name "Priority" :type :string/=
               :target [:variable [:template-tag "priority"]] :required false
               :values_source_type :static-list :values_source_config {:values ["low" "high"]}}
              {:id "flag" :slug "flag" :name "Flag" :type :boolean/= :target [:variable [:template-tag "flag"]]
               :required false}
              {:id "day" :slug "day" :name "Day" :type :date/single :target [:variable [:template-tag "day"]]
               :required false}
              {:id "at" :slug "at" :name "When" :type :date/single :target [:variable [:template-tag "at"]]
               :required true}]
             (parameter/computed-parameters
              {:parameters [{:slug "deal_id" :type "integer" :required true}
                            {:slug "pct" :type "number"}
                            {:slug "reason" :type "string"}
                            {:slug "priority" :type "enum" :values ["low" "high"]}
                            {:slug "flag" :type "boolean"}
                            {:slug "day" :type "date"}
                            {:slug "fixed" :type "string" :hidden true :default "x"}
                            {:slug "at" :type "datetime" :name "When" :required true}]}))))))
