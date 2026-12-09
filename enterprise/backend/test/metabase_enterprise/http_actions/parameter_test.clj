(ns metabase-enterprise.http-actions.parameter-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.test-util :refer [request-discount thrown]]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(def ^:private discount-parameters
  "The parameters of [[request-discount]]: a required integer and a required number up to 50, a string, an enum with a
  default and a hidden string with one."
  (:parameters (:http_action (request-discount))))

(defn- request-values [parameters sent & [path-slugs]]
  (parameter/request-values parameters sent (set path-slugs)))

(deftest request-values-test
  (let [ok {"deal_id" 5 "discount_pct" 10}]
    (testing "defaults fill in what the caller leaves out, a null counts as none, and a sent value replaces a default"
      (is (= {"deal_id" 5 "discount_pct" 10 "priority" "normal" "source" "metabase"}
             (request-values discount-parameters ok)
             (request-values discount-parameters (assoc ok "priority" nil))))
      (is (= "high" (get (request-values discount-parameters (assoc ok "priority" "high")) "priority"))))
    (testing "typed values"
      (is (= {"flag" false "day" "2026-12-02" "at" "2026-12-02T10:15:00Z" "n" 1.5}
             (request-values [{:slug "flag" :type "boolean"} {:slug "day" :type "date"}
                              {:slug "at" :type "datetime"} {:slug "n" :type "number" :min 1}]
                             {"flag" false "day" "2026-12-02" "at" "2026-12-02T10:15:00Z" "n" 1.5}))))
    (testing "a string without max_length takes 65536 characters"
      (is (= {"reason" (str/join (repeat 65536 "x"))}
             (request-values [{:slug "reason" :type "string"}] {"reason" (str/join (repeat 65536 "x"))}))))))

(deftest invalid-values-test
  (let [ok   {"deal_id" 5 "discount_pct" 10}
        path [{:slug "note" :type "string" :required true}]]
    (doseq [[desc parameters sent path-slugs errors]
            [["a value over its max" discount-parameters (assoc ok "discount_pct" 60) nil {"discount_pct" string?}]
             ["a value of the wrong type" discount-parameters {"deal_id" "5" "discount_pct" 10 "reason" 7 "priority" "urgent"} nil
              {"deal_id" string? "reason" string? "priority" string?}]
             ["a missing required value" discount-parameters {"discount_pct" 10} nil {"deal_id" string?}]
             ["an unknown key" discount-parameters (assoc ok "coupon" "X") nil {"coupon" string?}]
             ["a hidden parameter the caller sends" discount-parameters (assoc ok "source" "evil") nil {"source" string?}]
             ["a hidden parameter the caller sends as null" discount-parameters (assoc ok "source" nil) nil {"source" string?}]
             ["typed values"
              [{:slug "flag" :type "boolean"} {:slug "day" :type "date"} {:slug "at" :type "datetime"}
               {:slug "n" :type "number" :min 1}]
              {"flag" "yes" "day" "12/02/2026" "at" "noon" "n" 0} nil
              {"flag" string? "day" string? "at" string? "n" string?}]
             ["a string over 65536 characters" [{:slug "reason" :type "string"}] {"reason" (str/join (repeat 65537 "x"))} nil
              {"reason" string?}]
             ["an empty string in the URL's path" path {"note" ""} #{"note"}
              {"note" "This value can't be empty, as it goes in the URL's path."}]]]
      (testing desc
        (is (=? {:status-code 400 :error-code "invalid-parameters" :errors errors}
                (thrown #(request-values parameters sent path-slugs))))))))

(deftest misconfigured-hidden-values-test
  (testing "a hidden parameter that its own definition breaks is not configured, naming the parameter"
    (doseq [parameter [{:slug "source" :type "string" :hidden true :default "metabase" :max_length 3}
                       {:slug "source" :type "string" :hidden true :required true}]]
      (is (=? {:status-code 400 :error-code "not-configured" :message #".*source.*"}
              (thrown #(request-values [parameter] {})))))))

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
