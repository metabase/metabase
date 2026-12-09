(ns metabase-enterprise.http-request.mask-test
  (:require
   [clojure.string :as str]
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

(deftest ^:parallel mask-keys-and-numbers-test
  (testing "a secret echoed as a map key or as a number is masked"
    (doseq [x [{"424242" "1"} {"a" {"x424242" "1"}} {"pin" 424242} {"pins" [424242]}]]
      (testing (pr-str x)
        (is (not (str/includes? (pr-str (mask/mask x ["424242"])) "424242"))))))
  (testing "a keyword key, which the upstream never names, and a number that only contains a secret are kept"
    (is (= {:status 200 :body {"***" "***" "id" 4242420}}
           (mask/mask {:status 200 :body {"424242" 424242 "id" 4242420}} ["424242" "status"])))))

(deftest ^:parallel mask-overlapping-secrets-test
  (is (= "***" (mask/mask "abcd" ["abc" "bcd"])))
  (is (= "x***y" (mask/mask "x*y" ["*"]))))

(deftest ^:parallel mask-does-not-remask-output-test
  (is (= "x***y" (mask/mask "x**y" ["**" "*"]))))
