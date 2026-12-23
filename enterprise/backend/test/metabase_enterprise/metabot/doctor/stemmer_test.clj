(ns metabase-enterprise.metabot.doctor.stemmer-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.stemmer :as stemmer]))

(deftest ^:parallel porter-examples-test
  (testing "the examples of Porter's paper, step by step"
    (doseq [[word expected] [;; 1a
                             ["caresses" "caress"] ["ponies" "poni"] ["ties" "ti"] ["caress" "caress"] ["cats" "cat"]
                             ;; 1b
                             ["feed" "feed"] ["agreed" "agre"] ["plastered" "plaster"] ["bled" "bled"]
                             ["motoring" "motor"] ["sing" "sing"] ["conflated" "conflat"] ["troubled" "troubl"]
                             ["sized" "size"] ["hopping" "hop"] ["tanned" "tan"] ["falling" "fall"]
                             ["hissing" "hiss"] ["fizzed" "fizz"] ["failing" "fail"] ["filing" "file"]
                             ;; 1c
                             ["happy" "happi"] ["sky" "sky"]
                             ;; 2 to 5
                             ["relational" "relat"] ["generalization" "gener"] ["oscillators" "oscil"]
                             ["hopeful" "hope"] ["adoption" "adopt"] ["controlling" "control"] ["roll" "roll"]
                             ["rate" "rate"] ["cease" "ceas"]]]
      (is (= expected (stemmer/stem word)) word)))
  (testing "the two rules of Porter's reference code that differ from the paper"
    (is (= "possibl" (stemmer/stem "possibly")))
    (is (= "technolog" (stemmer/stem "technology"))))
  (testing "a word of two letters or fewer stays"
    (is (= "is" (stemmer/stem "is")))))

(deftest ^:parallel word-forms-test
  (testing "the forms of a word in the docs give one stem"
    (doseq [forms [["sync" "syncs" "syncing" "synced"]
                   ["connect" "connects" "connected" "connecting" "connection" "connections"]
                   ["cache" "cached" "caching"]
                   ["filter" "filters" "filtered" "filtering"]
                   ["schedule" "schedules" "scheduled"]
                   ["query" "queries"]
                   ["permission" "permissions"]
                   ["embed" "embeds" "embedding" "embedded"]]]
      (is (= 1 (count (set (map stemmer/stem forms)))) (pr-str forms)))))
