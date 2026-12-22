(ns metabase.filters.ask-ai.glossary-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.filters.ask-ai.glossary :as ask-ai.glossary]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]))

(defn- entry [term]
  {:term term, :definition (str "What " term " means.")})

(def ^:private category
  {:key       "c0"
   :column    (lib/ensure-uuid (meta/field-metadata :products :category))
   :kind      :string
   :name      "Product → Category"
   :table     "Products"
   :operators ["="]
   :values    ["Gadget" "Widget"]})

(defn- matching-terms [terms request]
  (map :term (ask-ai.glossary/matching-entries (mapv entry terms) request [category])))

(deftest ^:parallel matching-entries-test
  (doseq [[request terms expected]
          [["recent customers"       ["Churned" "Recent customers"]    ["Recent customers"]]
           ["RECENT customer"        ["Recent Customers"]              ["Recent Customers"]]
           ["budget widgets"         ["Budget product"]                ["Budget product"]]
           ["vip clients"            ["Client" "VIP client"]           ["VIP client" "Client"]]
           ["the best of the lot"    ["Cost of the goods"]             []]
           ["people who signed up"   ["Recent customers"]              []]
           ["pro-forma invoices"     ["Pro forma"]                     ["Pro forma"]]
           ["marges brutes élevées"  ["Marge élevée"]                  ["Marge élevée"]]
           ["?!"                     ["Recent customers"]              []]]]
    (testing request
      (is (= expected (matching-terms terms request))))))

(deftest ^:parallel matching-entries-column-words-test
  (testing "a term that is a known value or the name of a column is left out"
    (is (= [] (matching-terms ["Widget" "widgets" "Category" "Product category"] "widgets by product category"))))
  (testing "a longer term that contains a known value stays"
    (is (= ["Budget widget"] (matching-terms ["Budget widget"] "budget widgets")))))

(deftest ^:parallel matching-entries-size-test
  (testing "an entry that does not fit is left out whole, and the smaller ones after it stay"
    (let [big   {:term "Big churn", :definition (str/join (repeat 25000 "x"))}
          small {:term "Churn", :definition "A canceled subscription."}]
      (is (= [small] (ask-ai.glossary/matching-entries [big small] "big churn" [category])))))
  (testing "the entries that share the most words go first"
    (let [entries (mapv (fn [term] {:term term, :definition (str/join (repeat 9000 "x"))})
                        ["Churn A1" "Churn B1" "Churn rate"])]
      (is (= ["Churn rate" "Churn A1"]
             (map :term (ask-ai.glossary/matching-entries entries "churn rate" [category])))))))
