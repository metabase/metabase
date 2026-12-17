(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [mb.hawk.core :as hawk]
   [mb.hawk.hooks :as hawk.hooks]
   [metabase.test-runner :as test-runner]
   [metabase.test.initialize :as initialize]))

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

(deftest selected-db-initialization-hook-test
  (testing "narrowed nonempty non-migration selection initializes :db in before-run"
    (let [verified-plan (requiring-resolve 'dev.backend-test-selection/verified-plan)
          run-case      (fn [opts plan]
                          (let [initialized (atom [])
                                parsed      (test-runner/parse-options opts)
                                record!     (fn [& steps] (swap! initialized conj (vec steps)))
                                redefs      (cond-> {#'initialize/initialize-if-needed! record!}
                                              plan (assoc verified-plan (constantly plan)))]
                            (with-redefs-fn redefs
                              (fn []
                                (let [found           (vec (hawk/find-tests-with-options parsed))
                                      after-discovery @initialized]
                                  (hawk.hooks/before-run parsed)
                                  {:found           found
                                   :after-discovery after-discovery
                                   :after-hook      @initialized})))))]
      (testing "narrowed nonempty non-migration run initializes :db only in before-run, not during discovery"
        (let [result (run-case {:only                   "test/metabase/util/json_test.clj"
                                :backend-test-selection {}}
                               {:affected {'metabase.util.json-test {}}})]
          (is (seq (:found result)))
          (is (= [] (:after-discovery result)))
          (is (= [[:db]] (:after-hook result)))))
      (testing "ordinary non-selected run does not trigger selected :db initialization"
        (let [result (run-case {:only "test/metabase/util/json_test.clj"} nil)]
          (is (seq (:found result)))
          (is (= [] (:after-hook result)))))
      (testing "fallback run does not trigger selected :db initialization"
        (let [result (run-case {:only                   "test/metabase/util/json_test.clj"
                                :backend-test-selection {}}
                               {:fallback "Changed global registrations"})]
          (is (seq (:found result)))
          (is (= [] (:after-hook result)))))
      (testing "verified-empty run does not trigger selected :db initialization"
        (let [result (run-case {:only                   "test/metabase/util/json_test.clj"
                                :backend-test-selection {}}
                               {:affected {'metabase.unrelated-test {}}})]
          (is (empty? (:found result)))
          (is (= [] (:after-hook result)))))
      (testing "migration-only shard does not trigger selected :db initialization"
        (let [result (run-case {:only                   "test/metabase/app_db/schema_migrations_test.clj"
                                :only-tags              [:mb/app-db-migrations-test]
                                :backend-test-selection {}}
                               {:affected {'metabase.app-db.schema-migrations-test {}}})]
          (is (seq (:found result)))
          (is (= [] (:after-hook result))))))))
