(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [mb.hawk.core :as hawk]
   [mb.hawk.hooks :as hawk.hooks]
   [metabase.test-runner :as test-runner]
   [metabase.test.initialize :as initialize]
   [metabase.util.json :as json]))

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

(deftest shadow-discovery-capture-test
  (let [var-id      (fn [v] (let [m (meta v)] (str (ns-name (:ns m)) "/" (:name m))))
        tmp-dir     (.toFile (java.nio.file.Files/createTempDirectory
                              "shadow-discovery-test"
                              (make-array java.nio.file.attribute.FileAttribute 0)))
        run-cli     (fn [opts out-path]
                      (let [captured-opts (atom nil)
                            initialized   (atom [])]
                        (with-redefs-fn {#'test-runner/initialize-all-fixtures (constantly nil)
                                         #'test-runner/shadow-discovery-out    (constantly out-path)
                                         #'initialize/initialize-if-needed!    (fn [& steps]
                                                                                 (swap! initialized conj (vec steps)))
                                         #'hawk/find-and-run-tests-cli         (fn [cli-opts]
                                                                                 (reset! captured-opts cli-opts)
                                                                                 (let [found (vec (hawk/find-tests-with-options cli-opts))]
                                                                                   (hawk.hooks/before-run cli-opts)
                                                                                   found))}
                          (fn []
                            {:found         (test-runner/find-and-run-tests-cli opts)
                             :cli-opts      @captured-opts
                             :initialized   @initialized}))))]
    (try
      (testing "ordered ID parity across unpartitioned, partitioned, and tagged configs without double partitioning"
        (doseq [[label opts] [["unpartitioned" {:only "test/metabase/util/json_test.clj"}]
                              ["partition 0/2" {:only "test/metabase/util" :partition/total 2 :partition/index 0}]
                              ["partition 1/2" {:only "test/metabase/util" :partition/total 2 :partition/index 1}]
                              ["partition 0/3" {:only "test/metabase/util" :partition/total 3 :partition/index 0}]
                              ["partition 1/3" {:only "test/metabase/util" :partition/total 3 :partition/index 1}]
                              ["partition 2/3" {:only "test/metabase/util" :partition/total 3 :partition/index 2}]
                              ["exclude-tags"  {:only "test/metabase/util/json_test.clj" :exclude-tags [:mb/driver-tests]}]
                              ["only-tags"     {:only "test/metabase/app_db/schema_migrations_test.clj"
                                                :only-tags [:mb/app-db-migrations-test]}]]]
          (testing label
            (let [out-file (io/file tmp-dir (str (str/replace label #"[^a-zA-Z0-9]" "_") ".txt"))
                  expected (mapv var-id (hawk/find-tests-with-options (test-runner/parse-options opts)))
                  {:keys [found cli-opts initialized]} (run-cli opts (.getPath out-file))
                  actual   (mapv var-id found)
                  lines    (str/split-lines (slurp out-file))
                  header   (json/decode (first lines))
                  timing   (json/decode (slurp (str (.getPath out-file) ".timing.json")))
                  manifest (vec (rest lines))]
              (is (seq expected))
              (is (= expected actual))
              (is (= expected manifest))
              (is (= (count expected) (get header "discovered_count")))
              (is (= (count (set expected)) (get header "unique_count")))
              (is (nat-int? (get timing "discovery_write_ms")))
              (is (not (contains? cli-opts :partition/total)))
              (is (not (contains? cli-opts :partition/index)))
              (is (= [] initialized))))))
      (testing "nested parse-options and find-tests never overwrite an outer shadow discovery manifest"
        (let [out-file (io/file tmp-dir "outer-manifest.txt")
              sentinel "{\"schema\":1,\"discovered_count\":1}\nmetabase.sentinel/keep-me\n"]
          (spit out-file sentinel)
          (with-redefs-fn {#'test-runner/shadow-discovery-out (constantly (.getPath out-file))}
            (fn []
              (let [found (vec (test-runner/find-tests {:only "test/metabase/util/json_test.clj"}))]
                (is (seq found))
                (is (= sentinel (slurp out-file))))))))
      (testing "stale manifest is cleared before CLI discovery and unwritable paths fail open"
        (let [blocker  (io/file tmp-dir "file-not-dir")
              _        (spit blocker "not a directory")
              bad-path (.getPath (io/file blocker "child" "discovered.txt"))
              expected (mapv var-id (hawk/find-tests-with-options
                                     (test-runner/parse-options {:only "test/metabase/util/json_test.clj"})))
              {:keys [found initialized]} (run-cli {:only "test/metabase/util/json_test.clj"} bad-path)]
          (is (= expected (mapv var-id found)))
          (is (= [] initialized))))
      (testing "stale manifest is deleted before discovery even if discovery throws"
        (let [stale-file (io/file tmp-dir "stale.txt")]
          (spit stale-file "stale-content\n")
          (is (thrown? Exception
                       (with-redefs-fn {#'test-runner/initialize-all-fixtures (constantly nil)
                                        #'test-runner/shadow-discovery-out    (constantly (.getPath stale-file))
                                        #'hawk/find-and-run-tests-cli         (fn [_] (throw (ex-info "boom" {})))}
                         (fn []
                           (test-runner/find-and-run-tests-cli {:only "test/metabase/util/json_test.clj"})))))
          (is (not (.exists stale-file)))))
      (testing "shadow capture does not activate for :module, :modules, :skip-tests-file, or :backend-test-selection"
        (let [skip-file (doto (io/file tmp-dir "skip.txt") (spit ""))]
          (doseq [[label opts] [["module" {:module 'util}]
                                ["modules" {:modules '[util]}]
                                ["skip-tests-file" {:only "test/metabase/util/json_test.clj"
                                                    :skip-tests-file (.getPath skip-file)}]
                                ["backend-test-selection" {:only "test/metabase/util/json_test.clj"
                                                           :backend-test-selection {}}]]]
            (testing label
              (let [out-file      (io/file tmp-dir (str "inactive-" label ".txt"))
                    captured-opts (atom nil)]
                (with-redefs-fn {#'test-runner/initialize-all-fixtures (constantly nil)
                                 #'test-runner/shadow-discovery-out    (constantly (.getPath out-file))
                                 #'hawk/find-and-run-tests-cli         (fn [cli-opts]
                                                                         (reset! captured-opts cli-opts)
                                                                         nil)}
                  (fn []
                    (test-runner/find-and-run-tests-cli opts)))
                (is (not (.exists out-file)))
                (is (not (str/includes? (pr-str (:only @captured-opts)) "ShadowDiscoveryCapture"))))))))
      (finally
        (doseq [f (reverse (file-seq tmp-dir))]
          (.delete f))))))
