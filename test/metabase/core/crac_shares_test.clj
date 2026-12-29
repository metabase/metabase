(ns metabase.core.crac-shares-test
  "Tests how .github/crac divides the tests of a CI job between copies of one JVM."
  (:require
   [clojure.test :refer :all]))

(set! *warn-on-reflection* true)

;; not on the classpath, because its other namespaces load only on a JDK with CRaC
(load-file ".github/crac/src/metabase_crac/shares.clj")

(def ^:private shares (resolve 'metabase-crac.shares/shares))

(defn- tests-of
  "Test vars of a namespace called `ns-name`, which need not exist."
  [ns-name & var-names]
  (let [test-ns (create-ns ns-name)]
    (for [var-name var-names]
      (with-meta [ns-name var-name] {:ns test-ns}))))

(defn- namespaces-by-copy [shares]
  (for [{:keys [tests]} shares]
    (into [] (comp (map first) (distinct)) tests)))

(deftest ^:parallel longest-namespaces-first-test
  (testing "the longest namespaces go out first, each to the copy with the least time so far"
    (let [tests  (mapcat #(tests-of % 'x) '[a b c d e])
          result (shares tests 2 '{a 1, b 5, c 9, d 3, e 4})]
      (is (= '[[c d] [b e a]] (namespaces-by-copy result)))
      (is (= [12 10] (map :seconds result))))))

(deftest ^:parallel whole-namespaces-test
  (testing "tests of one namespace stay together, in their order"
    (is (= '[[[a z] [a y] [a x]] [[b x]]]
           (map :tests (shares (concat (tests-of 'a 'z 'y) (tests-of 'b 'x) (tests-of 'a 'x))
                               2 '{a 2, b 1}))))))

(deftest ^:parallel unrecorded-namespaces-test
  (testing "a namespace with no recorded time counts as the median of those of the job that have one"
    (is (= [8 7] (map :seconds (shares (mapcat #(tests-of % 'x) '[a b c new-1])
                                       2 '{a 8, b 3, c 1, deleted 1000}))))))

(deftest ^:parallel every-test-runs-once-test
  (let [tests (mapcat #(tests-of % 'x 'y) '[a b c d e f g])]
    (doseq [[what recorded] {"complete"                '{a 1, b 2, c 3, d 4, e 5, f 6, g 7}
                             "without some namespaces" '{a 1, g 7}
                             "with deleted namespaces" '{a 1, deleted 100, renamed 3}
                             "with zeros"              '{a 0, b 0, c 0, d 0, e 0, f 0, g 0}
                             "empty"                   {}
                             "missing"                 nil}
            copy-count      [1 2 3 7]]
      (testing (str copy-count " copies, and recorded times that are " what)
        (let [result (shares tests copy-count recorded)]
          (is (= copy-count (count result)))
          (is (every? (comp seq :tests) result))
          (is (= (frequencies tests)
                 (frequencies (mapcat :tests result)))))))))

(deftest ^:parallel recorded-seconds-test
  (testing "the committed file gives a time to each namespace it names"
    (let [recorded ((resolve 'metabase-crac.shares/recorded-seconds) ".github/crac/test-seconds.edn")]
      (is (contains? recorded 'metabase.app-db.setup-test))
      (is (every? symbol? (keys recorded)))
      (is (every? #(and (number? %) (not (neg? %))) (vals recorded)))))
  (testing "a missing file has no times"
    (is (= {} ((resolve 'metabase-crac.shares/recorded-seconds) "no/such/file.edn")))))
