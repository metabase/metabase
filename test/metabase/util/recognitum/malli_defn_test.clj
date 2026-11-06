(ns metabase.util.recognitum.malli-defn-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.recognitum.malli :as urec.malli]
   [recognitum.core :as rec]))

(rec/defproven Crate [label]
  rec/checks
  (label [] (string? label)))

(def ^:private crate (map->Crate {::label "a"}))

(urec.malli/defn ^:private ship!
  "Ships `crates` to `dock`."
  [crates :- [:sequential Crate]
   dock]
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

(deftest takes-an-instance-test
  (testing "control: a value of the type passes"
    (is (= "a" (ship-one! crate))))
  (testing "a plain map with the same entries is refused"
    (is (= [(str "metabase.util.recognitum.malli-defn-test/ship-one! takes a "
                 "metabase.util.recognitum.malli_defn_test.Crate, not a plain map")
            {:status-code 500 :type "metabase.util.recognitum.malli_defn_test.Crate"}]
           (refusal #(ship-one! (into {} crate))))))
  (testing "a draft is refused"
    (is (re-find #"not a draft" (first (refusal #(ship-one! (-> (rec/draft Crate) (assoc ::label "a"))))))))
  (testing "nil is refused"
    (is (re-find #"not nil" (first (refusal #(ship-one! nil)))))))

(deftest takes-a-sequence-test
  (testing "control: a sequence of values passes, and the other arguments are as given"
    (is (= 3 (ship! [crate crate] 1))))
  (testing "one plain map in the sequence is refused"
    (is (re-find #"ship! takes a .*Crate, not a plain map"
                 (first (refusal #(ship! [crate (into {} crate)] 1)))))))

(deftest refusals-test
  (testing "`:-` must name a type"
    (let [e (is (thrown? Exception (macroexpand '(metabase.util.recognitum.malli/defn f [x :- [:map]] x))))]
      (is (re-find #"`:-` takes a type" (ex-message (ex-cause e)))))))
