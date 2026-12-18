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

(def ^:private app-db-options
  {:only "test"
   :namespace-pattern #"metabase\.util\.(cond|queue|retry|yaml)-test"
   :exclude-tags [:synchronized]
   :ignored {:vars #{"metabase.util.cond-test/else-expands-to-its-body-test"}}})

(def ^:private profile-key "be-tests-mysql-9-ee")

(def ^:private profile
  {profile-key
   {:namespaces '#{metabase.util.cond-test metabase.util.queue-test metabase.util.retry-test}
    :weights    '{metabase.util.cond-test 10 metabase.util.queue-test 10 metabase.util.retry-test 2}}})

(defn- app-db-parts [options]
  (mapv (fn [index]
          (mapv symbol (test-runner/find-tests (assoc options :partition/total 3 :partition/index index))))
        (range 3)))

(deftest app-db-weighted-partition-test
  (let [file (doto (java.io.File/createTempFile "app-db-weights" ".edn") .deleteOnExit)
        candidate (assoc app-db-options :app-db/partition-profile profile-key)
        selected (map symbol (test-runner/find-tests app-db-options))]
    (spit file (pr-str profile))
    (with-redefs [test-runner/partition-weights-file file]
      (let [parts (app-db-parts candidate)]
        (testing "Whole namespaces are assigned by weight and name, with the group median for new namespaces"
          (is (= [#{"metabase.util.cond-test" "metabase.util.retry-test"}
                  #{"metabase.util.queue-test"}
                  #{"metabase.util.yaml-test"}]
                 (mapv (fn [part] (into #{} (map namespace) part)) parts)))
          (is (= parts (app-db-parts candidate))))
        (testing "The parts conserve exactly the filtered Hawk test IDs"
          (is (not-any? #{'metabase.util.cond-test/else-expands-to-its-body-test
                          'metabase.util.queue-test/same-deadline-take-batch-is-fifo-test}
                        selected))
          (is (= (frequencies selected) (frequencies (mapcat identity parts)))))
        (testing "An explicit selection runs as requested instead of using the profile"
          (let [test-id 'metabase.util.queue-test/take-batch-test]
            (is (= [test-id] (mapv symbol (test-runner/find-tests (assoc candidate :only [test-id])))))))
        (testing "A recovery that skips a whole namespace does not change ownership of the other tests"
          (let [passed 'metabase.util.cond-test/cond-test
                skip-file (doto (java.io.File/createTempFile "app-db-passed" ".txt") .deleteOnExit)]
            (spit skip-file (str passed "\n"))
            (is (= (update parts 0 #(filterv (complement #{passed}) %))
                   (app-db-parts (assoc candidate :skip-tests-file (str skip-file)))))))))))

(deftest app-db-weighted-partition-fallback-test
  (let [file (doto (java.io.File/createTempFile "app-db-weights" ".edn") .deleteOnExit)
        control (app-db-parts app-db-options)
        candidate (assoc app-db-options :app-db/partition-profile profile-key)]
    (doseq [contents ["" "{" (pr-str (update-in profile [profile-key :weights] dissoc 'metabase.util.cond-test))
                      (pr-str (assoc-in profile [profile-key :weights 'metabase.util.cond-test] 0))
                      (pr-str {"be-tests-mysql-8-ee" (get profile profile-key)})]]
      (spit file contents)
      (testing (str "Use the original split for an unusable profile: " contents)
        (with-redefs [test-runner/partition-weights-file file]
          (is (= control (app-db-parts candidate))))))
    (.delete file)
    (testing "No profile file uses the original split"
      (with-redefs [test-runner/partition-weights-file file]
        (is (= control (app-db-parts candidate)))))))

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
