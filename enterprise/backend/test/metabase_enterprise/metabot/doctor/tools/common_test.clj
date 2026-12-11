(ns metabase-enterprise.metabot.doctor.tools.common-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.test :as mt]))

(deftest ^:parallel error-text-test
  (testing "a multi-line error becomes one line"
    (is (= "ERROR: relation \"x\" does not exist Hint: check it Position: 15"
           (doctor.common/error-text "ERROR: relation \"x\" does not exist\n  Hint: check it\r\n  Position: 15\n"))))
  (testing "an error over the cap is shortened and ends with ..."
    (let [out (doctor.common/error-text (apply str (repeat 600 "e")))]
      (is (= 500 (count out)))
      (is (str/ends-with? out "e..."))))
  (testing "an error at the cap is not changed"
    (let [error (apply str (repeat 500 "e"))]
      (is (= error (doctor.common/error-text error)))))
  (testing "a shorter cap can be given"
    (is (= "eeeeeee..." (doctor.common/error-text (apply str (repeat 20 "e")) 10)))))

(deftest error-text-redacts-the-whole-error-first-test
  (testing "the redaction gets the error as it is, before the lines are joined and the text is cut"
    (let [error (str "connect failed\n" (apply str (repeat 600 "e")) "\npassword=split")
          seen  (atom nil)]
      (mt/with-dynamic-fn-redefs [redact/redact (fn [s] (reset! seen s) (str s))]
        (doctor.common/error-text error))
      (is (= error @seen)))))
