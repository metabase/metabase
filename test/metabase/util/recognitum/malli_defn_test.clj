(ns metabase.util.recognitum.malli-defn-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.recognitum.malli :as urec.malli]
   [recognitum.core :as rec]))

(rec/defproven Crate [label]
  rec/checks
  (label [] (string? label)))

(def ^:private crate (map->Crate {::label "a"}))

(urec.malli/defn ^:private ship! :- :int
  "Ships `crates` to `dock`."
  [crates :- [:sequential Crate]
   dock   :- :int]
  (+ dock (count crates)))

(urec.malli/defn ^:private ship-one!
  [c :- Crate]
  (::label c))

(defn- refusal
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      [(ex-message e) (select-keys (ex-data e) [:status-code :type])])))

(deftest takes-a-sealed-value-test
  (testing "control: a sealed value passes"
    (is (= "a" (ship-one! crate))))
  (testing "a plain map with the same entries is refused"
    (is (= [(str "metabase.util.recognitum.malli-defn-test/ship-one! takes a sealed "
                 "metabase.util.recognitum.malli_defn_test.Crate, not a plain map")
            {:status-code 500 :type "metabase.util.recognitum.malli_defn_test.Crate"}]
           (refusal #(ship-one! (into {} crate))))))
  (testing "a draft is refused"
    (is (re-find #"not a draft" (first (refusal #(ship-one! (-> (rec/draft Crate) (assoc ::label "a")))))))))

(deftest takes-a-sequence-test
  (testing "control: a sequence of sealed values passes, and the other arguments are as in mu/defn"
    (is (= 3 (ship! [crate crate] 1))))
  (testing "an argument without a recognitum schema is validated as in mu/defn"
    (is (re-find #"Invalid input" (first (refusal #(ship! [crate] "dock 7"))))))
  (testing "one plain map in the sequence is refused"
    (is (re-find #"ship! takes a sealed .*Crate, not a plain map"
                 (first (refusal #(ship! [crate (into {} crate)] 1)))))))

(rec/defproven Pallet [label]
  rec/checks
  (label [] (string? label)))

(urec.malli/defn ^:private load-pallet
  [p :- Pallet]
  (::label p))

(deftest redefinition-test
  (let [old (map->Pallet {::label "old"})]
    (binding [*ns* (the-ns 'metabase.util.recognitum.malli-defn-test)]
      (eval '(rec/defproven Pallet [label]
               rec/checks
               (label [] (string? label)))))
    (testing "a value of the type's current definition passes a gate compiled before the redefinition"
      (is (= "new" (load-pallet ((ns-resolve 'metabase.util.recognitum.malli-defn-test 'map->Pallet)
                                 {::label "new"})))))
    (testing "a value of the earlier definition is refused"
      (is (re-find #"earlier definition" (first (refusal #(load-pallet old))))))))
