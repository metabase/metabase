(ns mage.cli-test
  (:require
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing]]
   [mage.cli :as cli]
   [mage.cli.arg-schema :as arg-schema]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private samples
  [[] ["a"] ["a" "b"] ["a" "b" "c"] ["check"] ["bash"] ["install" "zsh"] ["nope" "zsh"] ["backend"] ["postgres" "latest"]
   ["file.clj" "12"] ["file.clj" "x"] [""]])

(deftest arguments-match-agrees-with-malli-test
  (testing "arguments that skip Malli are ones Malli accepts and leaves alone"
    (doseq [[task {:keys [arg-schema]}] (:tasks (edn/read-string (slurp (str u/project-root-directory "/bb.edn"))))
            :when                       arg-schema
            arguments                   samples
            :when                       (#'cli/arguments-match? arg-schema arguments)]
      (is (= {:value arguments} (arg-schema/coerce arg-schema arguments))
          (str task " " (pr-str arguments))))))

(deftest arguments-match-test
  (testing "string-only schemas don't need Malli"
    (is (true? (#'cli/arguments-match? [:sequential [:string {:name "file"}]] ["a" "b"])))
    (is (true? (#'cli/arguments-match? [:or [:tuple] [:tuple [:enum {:name "x"} "a" "b"]]] ["b"]))))
  (testing "anything else is left to Malli"
    (doseq [[schema arguments] [[[:tuple [:string {:min 3}]] ["a"]]
                                [[:sequential {:min 1} [:string]] []]
                                [[:tuple [:int]] ["1"]]
                                [[:tuple [:enum :a]] ["a"]]
                                [[:tuple [:enum "a"]] ["z"]]
                                [[:? [:string]] ["a"]]]]
      (is (false? (#'cli/arguments-match? schema arguments))
          (pr-str schema)))))
