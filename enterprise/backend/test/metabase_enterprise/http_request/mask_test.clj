(ns metabase-enterprise.http-request.mask-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.mask :as mask]))

(deftest ^:parallel mask-forms-test
  (doseq [form ["ab+c/d" "ab%2Bc%2Fd" "ab+c\\/d"]]
    (is (= "token=*** end" (mask/mask (str "token=" form " end") ["ab+c/d"])) form))
  (testing "a space is masked in its url and form encodings"
    (is (= "*** ***" (mask/mask "a%20b a+b" ["a b"]))))
  (testing "a quote in JSON"
    (is (= "***" (mask/mask "a\\\"b" ["a\"b"]))))
  (testing "a value as a URL holds it, `+` as %2B and `~` as it is"
    (is (= "***" (mask/mask "a%2Bb~c" ["a+b~c"])))))

(deftest ^:parallel mask-walk-test
  (is (= {:a ["*** x" {:b "***"}] :n 1}
         (mask/mask {:a ["s3 x" {:b "s3"}] :n 1} ["s3"])))
  (testing "map keys too"
    (is (= {"***" {"x ***" 1}} (mask/mask {"s3" {"x s3" 1}} ["s3"]))))
  (testing "blank secrets are skipped"
    (is (= "abc" (mask/mask "abc" ["" "  " nil])))))

(deftest ^:parallel mask-overlapping-secrets-test
  (is (= "***" (mask/mask "abcd" ["abc" "bcd"])))
  (is (= "x***y" (mask/mask "x*y" ["*"]))))

(deftest ^:parallel mask-does-not-remask-output-test
  (is (= "x***y" (mask/mask "x**y" ["**" "*"]))))
