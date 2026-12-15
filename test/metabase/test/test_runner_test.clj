(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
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

(def ^:private ci-only-tags
  "The tags that CI jobs give to `:only-tags`."
  [:mb/driver-tests :mb/transforms-python-test :mb/upload-tests])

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
