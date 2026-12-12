(ns metabase-enterprise.http-request.path-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.path :as path]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel parse-path-test
  (testing "the three forms"
    (is (= ["error" "messages" 0 "text"] (path/parse-path "error.messages[0].text")))
    (is (= ["error" "detail.text"] (path/parse-path "error['detail.text']")))
    (is (= ["a"] (path/parse-path "a")))
    (is (= [0 "a"] (path/parse-path "[0].a")))
    (is (= ["it's"] (path/parse-path "['it\\'s']"))))
  (testing "everything else is not a path"
    (doseq [s ["a..b" "a.0" "" nil "a." ".a" "a[x]" "a[0]b" "a['b" "a b[" "a.[0]" 5]]
      (is (nil? (path/parse-path s)) (pr-str s))))
  (testing "the Malli schema"
    (is (mr/validate ::path/path "a.b"))
    (is (not (mr/validate ::path/path "a..b")))))
