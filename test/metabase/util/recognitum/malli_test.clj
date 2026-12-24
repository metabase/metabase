(ns metabase.util.recognitum.malli-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.recognitum.malli :as urec.malli]
   [recognitum.core :as rek]))

(def ^:private body-runs (atom 0))

(defprotocol ^:private Describe
  (describe [x]))

(urec.malli/defproven Job [name :- [:string {:min 1}]
                           take :- :int
                           ^:optional getaway :- :string
                           note]
  rek/checks
  (take [] "the take is not negative" (swap! body-runs inc) (<= 0 take))
  (note [] (string? note))
  (take-over-name [] (< (count name) take))
  Describe
  (describe [_] (str name ": " take)))

(defn- failure
  [entries]
  (try
    (map->Job entries)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:failed (ex-data e)))))

(deftest schema-field-test
  (testing "control: entries that fit every schema and check make a value"
    (is (rek/sealed? (map->Job {::name "Ocean" ::take 20 ::note "n"}))))
  (testing "a field's schema is its shape check; the failure data is the humanized explanation"
    (is (= {:data ["should be at least 1 character"]}
           (select-keys (get (failure {::name "" ::take 20 ::note "n"}) ::name) [:data])))))

(deftest untagged-field-test
  (testing "a field without a schema keeps its hand-written shape check"
    (is (= false
           (:data (get (failure {::name "Ocean" ::take 20 ::note 1}) ::note))))))

(deftest merged-shape-check-test
  (testing "a schema failure fails the shape check without running the hand-written body"
    (reset! body-runs 0)
    (is (= {:data ["should be an integer"]}
           (select-keys (get (failure {::name "Ocean" ::take "lots" ::note "n"}) ::take) [:data])))
    (is (= 0 @body-runs)))
  (testing "when the schema passes, the hand-written body decides"
    (reset! body-runs 0)
    (is (= false
           (:data (get (failure {::name "Ocean" ::take -1 ::note "n"}) ::take))))
    (is (= 1 @body-runs))))

(deftest optional-field-test
  (testing "an absent optional field passes its schema"
    (is (rek/sealed? (map->Job {::name "Ocean" ::take 20 ::note "n"}))))
  (testing "a present optional field must fit its schema"
    (is (contains? (failure {::name "Ocean" ::take 20 ::note "n" ::getaway 7}) ::getaway))))

(deftest blocked-check-test
  (testing "a check that reads a field whose schema fails is blocked, not run"
    (let [failed (failure {::name "" ::take 20 ::note "n"})]
      (is (contains? (get-in failed [::name :blocked]) ::take-over-name))
      (is (not (contains? failed ::take-over-name))))))

(deftest protocols-test
  (testing "protocols after the checks work as in rek/defproven"
    (is (= "Ocean: 20" (describe (map->Job {::name "Ocean" ::take 20 ::note "n"}))))))

(rek/defconcern ^:private legal
  "Checks of the law.")

(urec.malli/defproven Heist [take :- :int]
  rek/checks
  ^::legal (take [] (<= take 100)))

(deftest clause-metadata-test
  (testing "the shape check of a field with a schema keeps the concern that its clause carries"
    (is (= #{::take} (set (rek/checks-of ::legal Heist))))))

(deftest refusals-test
  (testing "`:-` with no schema after it is refused when the definition expands"
    (let [e (is (thrown? Exception (macroexpand '(metabase.util.recognitum.malli/defproven Bad [a :-]))))]
      (is (re-find #"`:-` after a needs a schema" (ex-message (ex-cause e)))))))
