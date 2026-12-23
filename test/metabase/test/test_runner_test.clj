(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.linters.eastwood :as eastwood]
   [metabase.test-runner :as test-runner]))

(set! *warn-on-reflection* true)

(deftest ^:parallel skip-tests-file-test
  (testing "names in :skip-tests-file join the ignored vars, and the option itself is not passed on"
    (let [file (doto (java.io.File/createTempFile "skip-tests" ".txt") .deleteOnExit)]
      (spit file "metabase.a-test/alpha-test\n\n  metabase.b-test/beta->gamma-test  \n")
      (is (=? {:ignored         {:vars #{"metabase.a-test/alpha-test"
                                         "metabase.b-test/beta->gamma-test"
                                         "metabase.c-test/kept-test"}}
               :skip-tests-file (symbol "nil #_\"key is not present.\"")}
              (test-runner/parse-options {:ignored         {:vars #{"metabase.c-test/kept-test"}}
                                          :skip-tests-file (str file)}))))))

(def ^:private sample-options
  {:only "test"
   :namespace-pattern #"metabase\.util\.(cond|queue|retry|yaml)-test"
   :exclude-tags [:synchronized]
   :ignored {:vars #{"metabase.util.cond-test/else-expands-to-its-body-test"}}})

(def ^:private sample-weights
  '{metabase.util.cond-test 10
    metabase.util.queue-test 10
    metabase.util.retry-test 2})

(defn- partitioned-parts [options total]
  (mapv (fn [index]
          (mapv symbol (test-runner/find-tests (assoc options :partition/total total :partition/index index))))
        (range total)))

(deftest partition-strategies-test
  (let [file     (doto (java.io.File/createTempFile "partition-weights" ".edn") .deleteOnExit)
        selected (map symbol (test-runner/find-tests sample-options))]
    (spit file (pr-str sample-weights))
    (with-redefs [test-runner/partition-weights-file file]
      (testing ":weighted-ns balances contiguous sorted namespaces by weight with median fallback for new namespaces"
        (let [candidate (assoc sample-options :partition/strategy :weighted-ns)
              parts     (partitioned-parts candidate 3)]
          (is (= [#{"metabase.util.cond-test"}
                  #{"metabase.util.queue-test" "metabase.util.retry-test"}
                  #{"metabase.util.yaml-test"}]
                 (mapv #(into #{} (map namespace) %) parts)))
          (is (= parts (partitioned-parts candidate 3)))
          (is (= (frequencies selected) (frequencies (mapcat identity parts))))
          (testing "contiguous-weighted-slices handles edge cases without dropping or duplicating items"
            (is (= [[[:a] [:b] []]]
                   [(#'test-runner/contiguous-weighted-slices [:a :b] [5 5] 3)]))
            (is (= [[:a] [:b :c] [:d]]
                   (#'test-runner/contiguous-weighted-slices [:a :b :c :d] [100 1 1 1] 3)))
            (is (= [[:a :b] [:c :d] [:e]]
                   (#'test-runner/contiguous-weighted-slices [:a :b :c :d :e] [1 1 1 1 1] 3))))
          (testing "explicit test var selection bypasses strategy even when partition options are present"
            (let [test-id 'metabase.util.queue-test/take-batch-test
                  parsed  (test-runner/parse-options (assoc candidate
                                                            :only [test-id]
                                                            :partition/total 3
                                                            :partition/index 0))]
              (is (= [test-id] (:only parsed)))
              (is (= [test-id] (mapv symbol (test-runner/find-tests (assoc candidate :only [test-id])))))))
          (testing "skip-tests-file removes passed tests without shifting ownership"
            (let [passed    'metabase.util.cond-test/cond-test
                  skip-file (doto (java.io.File/createTempFile "skip-passed" ".txt") .deleteOnExit)]
              (spit skip-file (str passed "\n"))
              (is (= (update parts 0 #(filterv (complement #{passed}) %))
                     (partitioned-parts (assoc candidate :skip-tests-file (str skip-file)) 3)))))))
      (testing ":strided-ns alternates sorted namespaces across shards and conserves all tests"
        (let [parts (partitioned-parts (assoc sample-options :partition/strategy :strided-ns) 2)]
          (is (= [#{"metabase.util.cond-test" "metabase.util.retry-test"}
                  #{"metabase.util.queue-test" "metabase.util.yaml-test"}]
                 (mapv #(into #{} (map namespace) %) parts)))
          (is (= (frequencies selected) (frequencies (mapcat identity parts))))))
      (testing ":strided-vars splits tests within namespaces and conserves all tests"
        (let [parts (partitioned-parts (assoc sample-options :partition/strategy :strided-vars) 3)]
          (is (= (frequencies selected) (frequencies (mapcat identity parts))))
          (is (<= (- (apply max (map count parts)) (apply min (map count parts))) 1))))
      (testing ":only-tags with :strided-vars narrows via tagged-namespaces and conserves exact tagged tests"
        (let [tagged-opts {:only "test"
                           :namespace-pattern #"metabase\.util\.(cond|queue|retry|yaml)-test"
                           :only-tags [:synchronized]}
              expected    (map symbol (test-runner/find-tests tagged-opts))
              parts       (partitioned-parts (assoc tagged-opts :partition/strategy :strided-vars) 2)]
          (is (seq expected))
          (is (= (frequencies expected) (frequencies (mapcat identity parts)))))))))

(deftest ^:parallel eastwood-partition-namespaces-test
  (let [paths ["test/metabase/linters"]
        p0    (:namespaces (#'eastwood/partition-namespaces paths {:partition/total 2 :partition/index 0}))
        p1    (:namespaces (#'eastwood/partition-namespaces paths {:partition/total 2 :partition/index 1}))
        full  (distinct (concat p0 p1))]
    (is (seq full))
    (is (empty? (set/intersection (set p0) (set p1))))
    (is (<= (Math/abs (- (count p0) (count p1))) 1))
    (is (not (contains? (#'eastwood/partition-namespaces paths {:partition/total 2 :partition/index 0}) :partition/total)))))

(deftest weighted-ns-fallback-test
  (let [file      (doto (java.io.File/createTempFile "bad-weights" ".edn") .deleteOnExit)
        control   (partitioned-parts sample-options 3)
        candidate (assoc sample-options :partition/strategy :weighted-ns)]
    (doseq [contents ["" "{" (pr-str '{metabase.util.cond-test 0}) (pr-str {"not-a-symbol" 10})]]
      (spit file contents)
      (with-redefs [test-runner/partition-weights-file file]
        (is (= control (partitioned-parts candidate 3)))))
    (.delete file)
    (with-redefs [test-runner/partition-weights-file file]
      (is (= control (partitioned-parts candidate 3))))))

(def ^:private ci-only-tags
  "The tags that CI jobs give to `:only-tags`."
  [:mb/app-db-migrations-test :mb/driver-tests :mb/transforms-python-test :mb/upload-tests])

(deftest ^:parallel may-have-only-tags?-test
  (let [file (doto (java.io.File/createTempFile "tagged" ".clj") .deleteOnExit)]
    (spit file "(ns a-test)\n\n(deftest ^:mb/driver-tests b-test)\n")
    (is (test-runner/may-have-only-tags? file [:mb/driver-tests]))
    (is (not (test-runner/may-have-only-tags? file [:mb/driver-tests :mb/transforms-python-test :mb/upload-tests])))))

(deftest ^:parallel loaded-tagged-tests-have-tag-text-test
  (testing "The runner skips the files without the text of a tag. Each loaded test with a CI tag must have that text in its file."
    (doseq [the-ns (all-ns)
            :let   [ns-tags (set (keys (meta the-ns)))]
            [_ v]  (ns-interns the-ns)
            :when  (:test (meta v))
            :let   [tags (filter (into ns-tags (keys (meta v))) ci-only-tags)]
            :when  (seq tags)
            :let   [file (some-> (:file (meta v)) io/resource)]
            :when  file]
      (testing (str v)
        (is (test-runner/may-have-only-tags? file tags))))))
