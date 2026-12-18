(ns metabase.util.json-test
  (:require
   [clojure.test :refer [are deftest is testing]]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(deftest ^:parallel encode-bounded-test
  (let [value   {"a\"b" [12 34]}
        encoded (json/encode value)
        length  (count encoded)]
    (is (= encoded (json/encode-bounded value length)))
    (is (nil? (json/encode-bounded value (dec length))))
    (is (= (subs encoded 0 (dec length))
           (json/encode-bounded value (dec length) identity))))
  (testing "encoding stops before reading the rest of an oversized collection"
    (let [numbers (concat (range 10000) (lazy-seq (throw (AssertionError. "read past limit"))))]
      (is (nil? (json/encode-bounded numbers 100)))))
  (testing "other encoding errors propagate"
    (let [broken (lazy-seq (throw (ex-info "value unavailable" {})))]
      (is (thrown-with-msg? Exception #"value unavailable" (json/encode-bounded broken 100))))))

(deftest ^:parallel decode-does-not-retain-jackson-parser-test
  (let [result (json/decode "[1]")]
    (is (vector? result))
    (is (= [1] result))))

(deftest ^:parallel decode-document+kw-test
  (are [s expected] (= expected (json/decode-document+kw s))
    "{\"a\": [1]}"      {:a [1]}
    " {\"a\": 1} \n"    {:a 1}
    "{\"a\": \"x\ny\"}" {:a "x\ny"}
    ""                  nil)
  (are [s] (thrown? Exception (json/decode-document+kw s))
    "{\"a\": 1} and more"
    "{\"a\": 1}{\"b\": 2}"
    "[1] [2]"))

(deftest ^:parallel decode-document-test
  (are [s expected] (= expected (json/decode-document s))
    "{\"a/b\": [1], \"c\": {\"d\": null}}" {"a/b" [1] "c" {"d" nil}}
    " \"x\" \n"                       "x")
  (is (thrown? Exception (json/decode-document "{\"a\": 1} and more"))))
