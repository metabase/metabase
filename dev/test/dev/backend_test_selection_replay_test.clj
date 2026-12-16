(ns dev.backend-test-selection-replay-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.xml :as xml]
   [dev.backend-test-selection :as selection]
   [metabase.config.core :as config]
   [metabase.test-runner :as test-runner]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util.json :as json])
  (:import
   (java.nio.file Files)
   (java.security MessageDigest)
   (java.util HexFormat)))

(set! *warn-on-reflection* true)

(def ^:private java-excludes
  [:mb/driver-tests :mb/old-migrations-test])

(def ^:private app-db-excludes
  (conj java-excludes :mb/transforms-python-test))

(defn- partitions [roots total excludes]
  (mapv (fn [index]
          {:only roots, :exclude-tags excludes, :partition/total total, :partition/index index})
        (range total)))

(def ^:private configurations
  (merge {:java-enterprise {:only "enterprise/backend/test", :exclude-tags java-excludes}
          :db-enterprise   {:only "enterprise/backend/test", :exclude-tags app-db-excludes}
          :db-migrations   {:only "test", :exclude-tags app-db-excludes, :only-tags [:mb/app-db-migrations-test]}}
         (zipmap [:java-ee-1 :java-ee-2] (partitions ["test" ".clj-kondo/test"] 2 java-excludes))
         (zipmap [:java-oss-1 :java-oss-2] (partitions ["test" ".clj-kondo/test"] 2 java-excludes))
         (zipmap [:db-2 :db-3 :db-4] (partitions "test" 3 (conj app-db-excludes :mb/app-db-migrations-test)))))

(def ^:private expected-consumers
  '{:card #{metabase-enterprise.advanced-permissions.query-processor.middleware.permissions-test
            metabase-enterprise.sandbox.api.card-test
            metabase-enterprise.sandbox.api.dashboard-test
            metabase.api.trash-test
            metabase.collections-rest.api-test
            metabase.dashboards-rest.api-drivers-test
            metabase.dashboards-rest.api-test
            metabase.embedding-rest.api.embed-goals-test
            metabase.embedding-rest.api.embed-test
            metabase.embedding-rest.api.goal-values-parity-test
            metabase.embedding-rest.api.preview-embed-test
            metabase.parameters.dashboard-test
            metabase.parameters.params-test
            metabase.public-sharing-rest.api-test
            metabase.pulse.api.pulse-test
            metabase.queries-rest.api.card-test
            metabase.query-processor.dashboard-test
            metabase.query-processor.streaming-test
            metabase.test.test-runner-test
            metabase.view-log.events.view-log-test}
    :serialization #{metabase-enterprise.custom-viz-plugin.serialization-test
                     metabase-enterprise.data-apps.serialization-test
                     metabase-enterprise.data-testing.action-serialization-test
                     metabase-enterprise.data-testing.fixture-serialization-test
                     metabase-enterprise.data-testing.import-names-test
                     metabase-enterprise.dependencies.events-test
                     metabase-enterprise.dependencies.task.dependency-test
                     metabase-enterprise.serialization.cmd-test
                     metabase-enterprise.serialization.test-util
                     metabase-enterprise.serialization.v2.dependency-validation-test
                     metabase-enterprise.serialization.v2.e2e-test
                     metabase-enterprise.serialization.v2.extract-test
                     metabase-enterprise.serialization.v2.ingest-test
                     metabase-enterprise.serialization.v2.load-test
                     metabase-enterprise.serialization.v2.metric-dimensions-test
                     metabase-enterprise.serialization.v2.osi-ai-context-test
                     metabase-enterprise.serialization.v2.storage-test}
    :driver #{metabase-enterprise.transforms.merge-test}})

(deftest selected-discovery-preserves-original-shard-ownership-test
  (let [accepted-plan (try
                        (requiring-resolve 'dev.backend-test-selection/verified-plan)
                        (catch java.io.FileNotFoundException _ nil))
        options [{:only ["test/metabase/util/json_test.clj" ".clj-kondo/test/hooks/clojure/core/require_test.clj"]
                  :partition/total 2
                  :partition/index 0
                  :exclude-tags [:mb/driver-tests]}
                 {:only ["test/metabase/util/json_test.clj" ".clj-kondo/test/hooks/clojure/core/require_test.clj"]
                  :partition/total 2
                  :partition/index 1
                  :exclude-tags [:mb/driver-tests]}
                 {:only "test/metabase/app_db/schema_migrations_test.clj"
                  :only-tags [:mb/app-db-migrations-test]
                  :exclude-tags [:mb/driver-tests :mb/old-migrations-test]}]
        options (cond-> options
                  config/ee-available?
                  (conj {:only "enterprise/backend/test/metabase_enterprise/serialization/v2/metric_dimensions_test.clj"
                         :exclude-tags [:mb/driver-tests :mb/transforms-python-test]}))
        affected '#{metabase.util.json-test}]
    (doseq [opts options]
      (testing (pr-str opts)
        (let [original (vec (test-runner/find-tests opts))
              expected (filterv #(contains? affected (ns-name (:ns (meta %)))) original)
              run (fn [] (vec (test-runner/find-tests (assoc opts :backend-test-selection {}))))]
          (is (seq original))
          (is (= expected
                 (if accepted-plan
                   (do
                     (dynamic-redefs/patch-vars! [accepted-plan])
                     (binding [dynamic-redefs/*local-redefs*
                               (dynamic-redefs/local-redefs {accepted-plan (constantly {:affected (zipmap affected [{}])})})]
                       (run)))
                   (run)))))))))

(deftest original-shard-manifest-test
  (let [output        (System/getenv "BACKEND_REPLAY_OUTPUT")
        configuration (some-> (System/getenv "BACKEND_REPLAY_CONFIGURATION") keyword)
        selection?    (= "true" (System/getenv "BACKEND_REPLAY_SELECT"))
        options       (configurations configuration)]
    (when (or output configuration)
      (is (some? output) "Set BACKEND_REPLAY_OUTPUT to the manifest path")
      (is (some? options) "Set BACKEND_REPLAY_CONFIGURATION to a shard")
      (when (and output options)
        (is (= (not (contains? #{:java-oss-1 :java-oss-2} configuration)) config/ee-available?)
            "Run the manifest in the shard's edition")
        (let [ids (mapv symbol (test-runner/find-tests (cond-> options selection? (assoc :backend-test-selection true))))]
          (when-not selection?
            (is (seq ids)))
          (is (= (count ids) (count (distinct ids))))
          (spit output (pr-str {:configuration configuration, :options options, :ids ids})))))))

(def ^:private historical-replays
  {:card {:run-id "49523892952", :base "13a5ef8d597eaab69fcc8e6466050704c786ae44", :tested "29cc01a886cb665b4daee73ae2414c2b14543cbc"}
   :serialization {:run-id "49480215653", :base "a45c91e23c95a3f9d83b2450953d05998fadc42d", :tested "aff37966aacdcb2858d4b7d003bdf61764ff4ef2"}
   :snapshot {:run-id "46920484176", :base "a3744af42c289fa4b4db14c9d40f39f280b59246", :tested "352e1c25803f6bca61d42256a8f352565a35aeac"}
   :driver {:run-id "49325820623", :base "28e830a7a278fcd8467f3c0c3996385be3d597cc", :tested "0f109c2e91a1a11abe39af825e03775fd5642230"}})

(defn- replay-request [scenario]
  (assoc (historical-replays scenario) :repository "metabase/metabase", :attempt 1))

(deftest recorded-snapshot-gate-test
  (is (= {:fallback "Snapshot-sensitive change: test/metabase/app_db/snapshot_test.clj"}
         (selection/selection-plan (replay-request :snapshot)))))

(deftest recorded-graph-results-test
  (when (= "true" (System/getenv "BACKEND_REPLAY_HISTORICAL"))
    (doseq [scenario [:card :serialization :driver]
            :let [request (replay-request scenario)
                  start (System/nanoTime)
                  result (selection/selection-plan request)
                  expected (expected-consumers scenario)]]
      (testing (pr-str request)
        (println "Historical graph" scenario "took" (quot (- (System/nanoTime) start) 1000000) "ms"
                 (pr-str (or (:fallback result) (:affected result))))
        (is (nil? (:fallback result)) (:fallback result))
        (is (= expected (set (keys (:affected result)))))
        (when (= scenario :card)
          (is (= {:via 'metabase.dashboards-rest.api-test, :line 7}
                 (select-keys (get-in result [:affected 'metabase-enterprise.sandbox.api.dashboard-test]) [:via :line])))
          (is (= {:via 'metabase.queries-rest.api.card-test, :line 41}
                 (select-keys (get-in result [:affected 'metabase.dashboards-rest.api-test]) [:via :line]))))))))

(deftest pinned-graph-test
  (let [pinned "c40f3c8d5b912b9de8def47446434b89ac3d56ae"
        head (sh/sh "git" "rev-parse" "HEAD")]
    (is (= [0 pinned] [(:exit head) (str/trim (:out head))]))
    (doseq [[scenario path] [[:card "test/metabase/queries_rest/api/card_test.clj"]
                             [:serialization "enterprise/backend/test/metabase_enterprise/serialization/test_util.clj"]]]
      (testing (name scenario)
        (let [result (selection/replay-edit pinned path "\n;; Local replay change.\n")]
          (is (nil? (:fallback result)) (:fallback result))
          (is (= (expected-consumers scenario) (set (keys (:affected result))))))))))

(defn- junit-case-ids [directory]
  (into #{}
        (comp (filter #(str/ends-with? (str %) ".xml"))
              (mapcat #(tree-seq map? :content (xml/parse %)))
              (filter #(= :testcase (:tag %)))
              (map #(symbol (get-in % [:attrs :classname]) (get-in % [:attrs :name]))))
        (file-seq directory)))

(defn- with-recorded-checkout [request thunk]
  (let [git (dynamic-redefs/original-fn #'sh/sh)]
    ;; Replay the recorded trees without replacing the current checkout.
    (dynamic-redefs/with-dynamic-fn-redefs [sh/sh (fn [& command]
                                                    (case (vec (take 2 command))
                                                      ["git" "rev-parse"] {:exit 0, :out (:tested request)}
                                                      ["git" "--no-optional-locks"] {:exit 0, :out ""}
                                                      (apply git command)))]
      (thunk))))

(defn- file-digest [file]
  (.formatHex (HexFormat/of)
              (.digest (MessageDigest/getInstance "SHA-256") (Files/readAllBytes (.toPath (io/file file))))))

(defn prepare-cli-plan!
  "Produce a plan from a recorded edit for an isolated CLI run."
  ([output] (prepare-cli-plan! output :driver))
  ([output scenario]
   (.mkdirs (io/file output))
   (let [request (replay-request scenario)
         file (io/file output (if (= scenario :card) "card-plan.edn" "plan.edn"))]
     (with-recorded-checkout request #(selection/write-plan! (assoc request :file (str file)))))))

(defn run-cli-fixture!
  "Run one isolated Hawk CLI fixture. Start each fixture in a separate process."
  [output scenario]
  (let [junit (io/file output (name scenario) "junit")
        decision (io/file output (name scenario) "decision.json")
        file (io/file output (name scenario) "plan.edn")
        blocking? (= scenario :blocking)
        roots (case scenario
                :discovery-error (str (io/file output "missing"))
                :blocking "enterprise/backend/test/metabase_enterprise/sandbox/api/dashboard_test.clj"
                "test/metabase/util/json_test.clj")]
    (.mkdirs junit)
    (spit (io/file junit "stale.xml") "stale xml")
    (spit (io/file junit "mb_hawk_summary.json") "stale summary")
    (spit decision "stale decision")
    (when-not (#{:missing :interrupted} scenario)
      (let [original (slurp (io/file output (if blocking? "card-plan.edn" "plan.edn")))]
        (spit file (case scenario
                     :truncated (subs original 0 (quot (count original) 2))
                     :incomplete (pr-str (update-in (edn/read-string original) [:coverage :tested] dissoc
                                                    "test/metabase/util/json_test.clj"))
                     :extra (str original " {}")
                     original))))
    (let [request (cond-> (assoc (replay-request (if blocking? :card :driver)) :file (str file), :decision (str decision))
                    (.exists file) (assoc :digest (file-digest file))
                    (= scenario :stale) (assoc :run-id "1")
                    (= scenario :digest-mismatch) (assoc :digest (apply str (repeat 64 "0"))))]
      (when (= scenario :interrupted)
        (alter-meta! (first (test-runner/find-tests {:only roots})) assoc :test #(System/exit 143)))
      (when blocking?
        (alter-meta! (requiring-resolve 'metabase-enterprise.sandbox.api.dashboard-test/chain-filter-sandboxed-field-values-test)
                     assoc :test #(is (= :expected :forced-failure))))
      (with-redefs-fn {(requiring-resolve 'mb.hawk.junit.write/*output-dir*) (str junit)}
        #(with-recorded-checkout
           request
           (fn []
             (test-runner/find-and-run-tests-cli
              {:only roots, :mode :cli/ci, :backend-test-selection request})))))))

(deftest cli-selection-summary-test
  (when-let [output (System/getenv "BACKEND_REPLAY_CLI_OUTPUT")]
    (let [junit #(io/file output % "junit")
          summary #(io/file (junit %) "mb_hawk_summary.json")
          exit #(parse-long (str/trim (slurp (io/file output % "exit"))))
          decision #(json/decode+kw (slurp (io/file output % "decision.json")))
          console #(slurp (io/file output % "run.log"))]
      (testing "A verified empty intersection writes a fresh completion summary"
        (is (zero? (exit "empty")))
        (is (= {:test 0, :pass 0, :fail 0, :error 0} (json/decode+kw (slurp (summary "empty")))))
        (is (= "verified-empty" (:reason (decision "empty"))))
        (is (re-find #"Backend test selection evidence: .*:identity .*:base .*:tested .*:changes .*:reasons "
                     (console "empty")))
        (is (re-find #"Backend test selection decision: .*:original [1-9]\d*, :selected 0, :reason :verified-empty"
                     (console "empty")))
        (is (not (.exists (io/file (junit "empty") "stale.xml"))))
        (is (empty? (junit-case-ids (junit "empty")))))
      (let [expected (into #{} (map symbol) (test-runner/find-tests {:only "test/metabase/util/json_test.clj"}))]
        (is (seq expected))
        (doseq [[scenario reason] [["missing" #"Missing selection plan file"]
                                   ["stale" #"identity does not match"]
                                   ["truncated" #"EOF"]
                                   ["incomplete" #"inventory is incomplete"]
                                   ["digest-mismatch" #"digest does not match"]
                                   ["extra" #"Extra forms"]]]
          (testing scenario
            (is (zero? (exit scenario)))
            (is (re-find reason (:reason (decision scenario))))
            (when (= scenario "stale")
              (is (some (fn [line]
                          (and (str/includes? line "Backend test selection decision: ")
                               (str/includes? line (str ":original " (count expected) ", :selected " (count expected)))
                               (re-find reason line)))
                        (str/split-lines (console scenario)))))
            (is (= expected (junit-case-ids (junit scenario))))
            (is (= (count expected) (:test (json/decode+kw (slurp (summary scenario))))))
            (is (not (.exists (io/file (junit scenario) "stale.xml")))))))
      (doseq [scenario ["discovery-error" "interrupted"]]
        (testing scenario
          (is (pos? (exit scenario)))
          (is (not (.exists ^java.io.File (summary scenario)))))))))

(deftest replay-intersection-test
  (let [control   (System/getenv "BACKEND_REPLAY_CONTROL")
        candidate (System/getenv "BACKEND_REPLAY_CANDIDATE")
        scenario  (some-> (System/getenv "BACKEND_REPLAY_SCENARIO") keyword)
        affected  (expected-consumers scenario)
        fallback? (= scenario :fallback)]
    (when (or control candidate scenario)
      (is (and control candidate) "Set BACKEND_REPLAY_CONTROL and BACKEND_REPLAY_CANDIDATE to manifest paths")
      (is (or fallback? affected) "Set BACKEND_REPLAY_SCENARIO to card, serialization, driver or fallback")
      (when (and control candidate (or fallback? affected))
        (let [{:keys [configuration options ids]} (edn/read-string (slurp control))
              expected (if fallback?
                         ids
                         (filterv #(contains? affected (symbol (namespace %))) ids))]
          (is (seq ids) "The original shard must contain tests")
          (is (= {:configuration configuration, :options options, :ids expected}
                 (edn/read-string (slurp candidate)))))))))
