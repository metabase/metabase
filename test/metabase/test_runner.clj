;; grandfathered two-segment ns; deps.edn aliases invoke metabase.test-runner/find-and-run-tests-cli
#_{:clj-kondo/ignore [:metabase/namespace-name]}
(ns metabase.test-runner
  "The only purpose of this namespace is to make sure all of the other stuff below gets loaded."
  (:require
   [clojure.edn :as edn]
   [clojure.java.classpath :as classpath]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :as t]
   [hooks.common.modules :as hooks.modules]
   [humane-are.core :as humane-are]
   [mb.eftest.output-capture :as eftest.capture]
   [mb.eftest.report :as eftest.report]
   [mb.hawk.core :as hawk]
   [mb.hawk.hooks]
   [mb.hawk.parallel :as hawk.parallel]
   [mb.hawk.partition :as hawk.partition]
   [metabase.analytics.core :as analytics.core]
   [metabase.config.core :as config]
   [metabase.core.bootstrap]
   [metabase.test-runner.assert-exprs]
   [metabase.test.data.env :as tx.env]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.initialize :as initialize]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.date-2]
   [metabase.util.i18n.impl]
   [metabase.util.log :as log]
   [methodical.core :as methodical]
   [pjstadig.humane-test-output :as humane-test-output])
  (:import
   (java.util.concurrent Callable ExecutorService Executors Future)
   (java.util.concurrent.atomic AtomicBoolean AtomicInteger)))

(set! *warn-on-reflection* true)

;;; TODO -- consider whether we should just mode all of this stuff to [[user]] instead of doing it here

(comment
  metabase.core.bootstrap/keep-me
  ;; make sure stuff like `=?` and what not are loaded
  metabase.test-runner.assert-exprs/keep-me

  ;; these are necessary so data_readers.clj functions can function
  metabase.util.date-2/keep-me
  metabase.util.i18n.impl/keep-me)

;; Initialize Humane Test Output if it's not already initialized. Don't enable humane-test-output when running tests
;; from the CLI, it breaks diffs.
(when-not config/is-test?
  (humane-test-output/activate!))

;;; Same for https://github.com/camsaul/humane-are
(humane-are/install!)

;;; Ignore any directories for drivers that are not in the [[tx.env/test-drivers]] (i.e., not in `DRIVERS`)
;;;
;;; I supposed we COULD do this by dynamically generating `:exclude-directories` but it ends up being a pretty big list
;;; since we have to include `src`, `test`, `resources`, `resources-ee`; with both relative and absolute versions (since
;;; `:drivers` adds the deps as `:local/root` deps they're added to the classpath as absolute paths) -- this is
;;; ultimately easier and less noisy.

(defn- all-drivers []
  (into #{:h2 :postgres :mysql}
        (for [^java.io.File file (.listFiles (io/file "modules/drivers"))
              :when              (.isDirectory file)]
          (keyword (.getName file)))))

(defn- excluded-drivers []
  (set/difference (all-drivers) (tx.env/test-drivers)))

;;; replace the default method that finds all tests on the classpath with one that ignores driver directories
(defmethod hawk/find-tests nil
  [_nil options]
  (let [excluded-driver-dirs (for [driver (excluded-drivers)]
                               (format "modules/drivers/%s" (name driver)))
        exclude-directory?   (fn [dir]
                               (let [dir (str dir)]
                                 (some (fn [excluded]
                                         (or (str/ends-with? dir excluded)
                                             (str/includes? dir (str excluded "/"))))
                                       excluded-driver-dirs)))
        directories          (for [^java.io.File file (classpath/system-classpath)
                                   :when              (and (.isDirectory file)
                                                           (not (exclude-directory? file)))]
                               file)]
    (hawk/find-tests directories options)))

(def ^:private excluded-directories
  [".clj-kondo/src"
   "classes"
   "dev"
   "enterprise/backend/src"
   "local"
   "resources"
   "resources-ee"
   "src"
   "target"
   "test_config"
   "test_resources"])

;; snowflake and bigquery tests are very unreliable; let's bypass an additional
;; potential source of unreliability by running tests without any parallelism.
(def ^:private non-parallel-drivers #{:snowflake :bigquery-cloud-sdk})

(defn- default-options []
  {:namespace-pattern   #"^(?:(?:metabase.*)|(?:hooks\..*))" ; anything starting with `metabase*` (including `metabase-enterprise`) or `hooks.*`
   :exclude-directories excluded-directories
   :test-warn-time      60000
   :multithread?        (if (empty? (set/intersection (tx.env/test-drivers)
                                                      non-parallel-drivers))
                          :vars
                          false)})

(defn module-folders
  [modules]
  (let [config (-> (slurp ".clj-kondo/config/modules/config.edn") edn/read-string :metabase/modules)]
    (for [m modules
          :let [ns-prefix (hooks.modules/module-ns-prefix config m)]]
      (str (when (str/starts-with? ns-prefix "metabase-enterprise.") "enterprise/backend/")
           "test/"
           (-> ns-prefix (str/replace "." "/") (str/replace "-" "_"))))))

(defn- read-skipped-tests
  "Read the `ns/var` names in `file`, one per line, ignoring blank lines."
  [file]
  (into #{}
        (comp (map str/trim) (remove str/blank?))
        (str/split-lines (slurp file))))

(defn- env-thread-count []
  (when-let [s (some-> (System/getenv "MB_TEST_THREADS") str/trim not-empty)]
    (let [n (Long/parseLong s)]
      (assert (pos? n) (format "Invalid MB_TEST_THREADS=%s - must be a positive integer" s))
      n)))

(defn parse-options
  "Merge `options` into the defaults and expand the Metabase-only options.

  The `:module` or `:modules` option selects the test directories of those modules.
  The `:skip-tests-file` option names a file of `ns/var` names, one per line, which hawk ignores."
  [options]
  (let [base         (merge (default-options) options)
        thread-count (env-thread-count)]
    (cond-> base
      (and (not (:thread-count base)) thread-count)
      (assoc :thread-count thread-count)

      (or (:modules options) (:module options))
      (-> (assoc :only (let [modules (cond-> #{}
                                       (:module options) (conj (:module options))
                                       (:modules options) (into (:modules options)))]
                         (module-folders modules)))
          (dissoc :modules))

      ;; CI resumes a run that stopped before the end this way, without repeating the tests that already passed.
      (:skip-tests-file options)
      (-> (update-in [:ignored :vars] (fnil into #{}) (read-skipped-tests (:skip-tests-file options)))
          (dissoc :skip-tests-file)))))

(comment
  (parse-options {:modules '[sql-parsing]})
  (parse-options {:module 'sql-parsing}))

(defn- test-var-namespace
  [x]
  (cond
    (var? x)                         (some-> x meta :ns ns-name str)
    (instance? clojure.lang.Named x) (namespace x)
    :else                            nil))

(defn- validate-partition-options
  [tests {num-partitions :partition/total, partition-index :partition/index}]
  (assert (and num-partitions partition-index)
          ":partition/total and :partition/index must be set together")
  (assert (pos-int? num-partitions)
          "Invalid :partition/total - must be a positive integer")
  (assert (<= num-partitions (count tests))
          "Invalid :partition/total - cannot have more partitions than number of tests")
  (assert (int? partition-index)
          "Invalid :partition/index - must be an integer")
  (assert (<= 0 partition-index (dec num-partitions))
          (format "Invalid :partition/index - must be between 0 and %d" (dec num-partitions))))

(defn partition-tests-weighted-contiguous
  "Split `test-vars` contiguously in sorted namespace order into `num-partitions` partitions using
  per-namespace millisecond `weights` (falling back to `(* (count ns-vars) 50)` for unmeasured
  namespaces). Returns a vector of maps `{:namespaces [...], :vars [...], :weight-ms long}`."
  [num-partitions weights test-vars]
  (let [ns-entries   (->> test-vars
                          (group-by test-var-namespace)
                          (sort-by key)
                          (mapv (fn [[ns-str ns-vars]]
                                  (let [ns-vars   (vec ns-vars)
                                        weight-ms (long (max 0 (or (get weights ns-str)
                                                                   (* (count ns-vars) 50))))]
                                    {:ns        ns-str
                                     :vars      ns-vars
                                     :weight-ms weight-ms}))))
        total-weight (long (reduce + 0 (map :weight-ms ns-entries)))
        target       (if (pos? total-weight) (/ (double total-weight) num-partitions) 0.0)
        n            (count ns-entries)
        empty-parts  (vec (repeat num-partitions {:namespaces [], :vars [], :weight-ms 0}))]
    (loop [i        0
           part-idx 0
           cum      0.0
           parts    empty-parts]
      (if (= i n)
        parts
        (let [{:keys [ns vars weight-ms]} (nth ns-entries i)
              rem-entries (- n i)
              part-idx    (long
                           (loop [p part-idx]
                             (let [rem-parts (- num-partitions p)]
                               (if (and (< p (dec num-partitions))
                                        (pos? (count (:namespaces (nth parts p))))
                                        (or (= rem-entries (dec rem-parts))
                                            (if (pos? total-weight)
                                              (>= (+ cum (/ (double weight-ms) 2.0))
                                                  (* target (inc p)))
                                              (>= i (/ (* n (inc p)) (double num-partitions))))))
                                 (recur (inc p))
                                 p))))]
          (recur (inc i)
                 part-idx
                 (+ cum (double weight-ms))
                 (-> parts
                     (update-in [part-idx :namespaces] conj ns)
                     (update-in [part-idx :vars] into vars)
                     (update-in [part-idx :weight-ms] + weight-ms))))))))

(defn- weighted-partition-tests
  [orig-partition-tests tests {:partition/keys [total index weights-file], :as options}]
  (if (and weights-file (or total index))
    (do
      (validate-partition-options tests options)
      (let [weights                             (edn/read-string (slurp (str weights-file)))
            parts                               (partition-tests-weighted-contiguous total weights tests)
            {:keys [namespaces vars weight-ms]} (nth parts index)
            msg                                 (format "Weighted partition %d/%d: %d namespaces, %d tests, est %.1fs"
                                                        (inc index)
                                                        total
                                                        (count namespaces)
                                                        (count vars)
                                                        (/ (double weight-ms) 1000.0))]
        (.println System/out msg)
        (log/info msg)
        vars))
    (orig-partition-tests tests options)))

(defn- cross-ns-parallel-enabled? []
  (= "true" (System/getenv "MB_TEST_CROSS_NS_PARALLEL")))

(defn- synchronize [f]
  (let [lock (Object.)]
    (fn [x]
      (locking lock (f x)))))

(defn- synchronized? [test-var]
  (not (hawk.parallel/parallel? test-var)))

(defn- known-slow? [v]
  (or (-> v meta :eftest/slow true?)
      (-> v meta :ns meta :eftest/slow true?)))

(defn- failed-test? []
  (or (not= :pass (get @eftest.report/*context* :state :pass))
      (pos? (:error @t/*report-counters* 0))
      (pos? (:fail @t/*report-counters* 0))))

(defn- fixture-exception [throwable]
  {:type    :error
   :message "Uncaught exception during fixture initialization."
   :actual  throwable})

(defn- bound-callback ^Callable [f]
  (let [bindings (get-thread-bindings)]
    (reify Callable
      (call [_]
        (with-bindings* bindings f)))))

(defn- parallel-safe-ns? [ns-obj]
  (every? #(::fixtures/parallel-safe-once? (meta %))
          (::t/once-fixtures (meta ns-obj))))

(defn- wrap-test-with-timer [test-fn test-ns test-warn-time]
  (fn [v]
    (let [start-time (System/nanoTime)
          result     (test-fn v)
          end-time   (System/nanoTime)
          duration   (/ (- end-time start-time) 1e6)]
      (when (and (not (known-slow? v))
                 (number? test-warn-time)
                 (<= test-warn-time duration))
        (binding [t/*testing-vars*             (conj t/*testing-vars* v)
                  eftest.report/*testing-path* [test-ns v]]
          (t/report {:type     :long-test
                     :duration duration
                     :var      v})))
      result)))

(defn- make-test-var-fn
  [test-ns report {:keys [fail-fast? capture-output? test-warn-time]
                   :or   {capture-output? true}}]
  (let [each-fixtures (-> test-ns meta ::t/each-fixtures t/join-fixtures)]
    (-> (fn [v]
          (when-not (and fail-fast? (failed-test?))
            (binding [t/report                     report
                      eftest.report/*testing-path* [test-ns ::t/each-fixtures]
                      hawk.parallel/*parallel?*    (hawk.parallel/parallel? v)]
              (try
                (each-fixtures
                 (if capture-output?
                   #(binding [t/report                     report
                              eftest.report/*testing-path* [test-ns v]]
                      (eftest.capture/with-test-buffer
                        (t/test-var v)))
                   #(binding [t/report                     report
                              eftest.report/*testing-path* [test-ns v]]
                      (t/test-var v))))
                (catch Throwable t
                  (t/do-report (fixture-exception t)))))))
        (wrap-test-with-timer test-ns test-warn-time))))

(defn- init-parallel-safe-once-fixtures
  [ns-obj report]
  (if-let [once-fixtures (seq (::t/once-fixtures (meta ns-obj)))]
    (binding [t/report                     report
              eftest.report/*testing-path* [ns-obj ::t/once-fixtures]]
      (try
        ((t/join-fixtures once-fixtures) (fn []))
        true
        (catch Throwable t
          (t/do-report {:type :begin-test-ns, :ns ns-obj})
          (t/do-report (fixture-exception t))
          (t/do-report {:type :end-test-ns, :ns ns-obj})
          false)))
    true))

(defn- run-eligible-namespaces
  [eligible-entries report {:keys [executor thread-count], :as opts}]
  (let [owned-executor        (when-not executor
                                (Executors/newFixedThreadPool
                                 (int (or thread-count (+ 2 (.availableProcessors (Runtime/getRuntime)))))))
        ^ExecutorService pool (or executor owned-executor)
        counters              (ref t/*initial-report-counters*)
        states                (mapv (fn [[ns-obj ns-vars]]
                                      (let [ns-obj        (the-ns ns-obj)
                                            parallel-vars (vec (remove synchronized? ns-vars))
                                            serial-vars   (vec (filter synchronized? ns-vars))
                                            ns-lock       (Object.)
                                            begun?        (AtomicBoolean. false)
                                            ended?        (AtomicBoolean. false)
                                            remaining     (AtomicInteger. (count parallel-vars))]
                                        {:ns-obj          ns-obj
                                         :parallel-vars   parallel-vars
                                         :serial-vars     serial-vars
                                         :test-var-fn     (make-test-var-fn ns-obj report opts)
                                         :begun?          begun?
                                         :remaining       remaining
                                         :ensure-ns-begun (fn []
                                                            (when-not (.get begun?)
                                                              (locking ns-lock
                                                                (when-not (.get begun?)
                                                                  (t/do-report {:type :begin-test-ns, :ns ns-obj})
                                                                  (.set begun? true)))))
                                         :ensure-ns-ended (fn []
                                                            (when (.compareAndSet ended? false true)
                                                              (t/do-report {:type :end-test-ns, :ns ns-obj})))}))
                                    eligible-entries)]
    (try
      (binding [t/*report-counters* counters
                t/report            report]
        ;; Pre-run parallel-safe :once fixtures for Phase 1 namespaces before spawning workers.
        (let [states       (mapv (fn [{:keys [ns-obj parallel-vars], :as state}]
                                   (if (seq parallel-vars)
                                     (let [ok? (init-parallel-safe-once-fixtures ns-obj report)]
                                       (assoc state :once-initialized? ok?, :init-failed? (not ok?)))
                                     state))
                                 states)
              phase1-tasks (for [{:keys [parallel-vars serial-vars test-var-fn
                                         ^AtomicBoolean begun? ^AtomicInteger remaining
                                         ensure-ns-begun ensure-ns-ended init-failed?]} states
                                 :when (not init-failed?)
                                 v     parallel-vars]
                             (fn []
                               (try
                                 (ensure-ns-begun)
                                 (test-var-fn v)
                                 (finally
                                   (when (and (zero? (.decrementAndGet remaining))
                                              (empty? serial-vars)
                                              (.get begun?))
                                     (ensure-ns-ended))))))]
          (try
            ;; Phase 1: run all ^:parallel vars across eligible namespaces in one shared pool.
            (when (seq phase1-tasks)
              (let [futures   (mapv #(.submit pool (bound-callback %)) phase1-tasks)
                    first-err (volatile! nil)]
                (doseq [^Future f futures]
                  (try
                    (.get f)
                    (catch Throwable t
                      (when-not @first-err
                        (vreset! first-err t)))))
                (when-let [^Throwable t @first-err]
                  (throw t))))
            ;; Phase 2: run synchronized vars of eligible namespaces serially in sorted order.
            (doseq [{:keys [ns-obj serial-vars test-var-fn once-initialized? init-failed?
                            ensure-ns-begun ensure-ns-ended]} states
                    :when (and (seq serial-vars) (not init-failed?))]
              (ensure-ns-begun)
              (if once-initialized?
                (doseq [v serial-vars]
                  (test-var-fn v))
                (let [once-fixtures (-> ns-obj meta ::t/once-fixtures t/join-fixtures)]
                  (binding [eftest.report/*testing-path* [ns-obj ::t/once-fixtures]]
                    (try
                      (once-fixtures (fn []
                                       (doseq [v serial-vars]
                                         (test-var-fn v))))
                      (catch Throwable t
                        (t/do-report (fixture-exception t)))))))
              (ensure-ns-ended))
            (finally
              (doseq [{:keys [^AtomicBoolean begun? ensure-ns-ended]} states]
                (when (.get begun?)
                  (ensure-ns-ended)))))))
      @counters
      (finally
        (when owned-executor
          (.shutdownNow ^ExecutorService owned-executor))))))

(defn- cross-ns-test-all
  [orig-test-all vars {:keys [capture-output? multithread?]
                       :or   {capture-output? true}
                       :as   opts}]
  (if-not (= :vars multithread?)
    (orig-test-all vars opts)
    (let [by-ns               (->> (group-by (comp :ns meta) vars)
                                   (sort-by (comp str key)))
          eligible-entries    (filterv (comp parallel-safe-ns? key) by-ns)
          custom-once-entries (filterv (comp (complement parallel-safe-ns?) key) by-ns)
          parallel-count      (reduce + 0 (map (fn [[_ vs]] (count (remove synchronized? vs))) eligible-entries))
          serial-count        (reduce + 0 (map (fn [[_ vs]] (count (filter synchronized? vs))) eligible-entries))
          _                   (let [msg (format "Cross-ns parallel runner: %d eligible namespaces (%d parallel vars, %d serial vars), %d custom :once namespaces"
                                                (count eligible-entries)
                                                parallel-count
                                                serial-count
                                                (count custom-once-entries))]
                                (.println System/out msg)
                                (log/info msg))
          report              (synchronize t/report)
          eligible-counters   (if (seq eligible-entries)
                                (if capture-output?
                                  (eftest.capture/with-capture
                                    (run-eligible-namespaces eligible-entries report opts))
                                  (run-eligible-namespaces eligible-entries report opts))
                                t/*initial-report-counters*)
          custom-once-vars    (mapcat val custom-once-entries)
          custom-counters     (if (seq custom-once-vars)
                                (orig-test-all custom-once-vars opts)
                                t/*initial-report-counters*)]
      (merge-with + eligible-counters custom-counters))))

(defn- assoc-cross-ns-redef
  [redefs]
  (let [test-all-var  (requiring-resolve 'mb.eftest.runner/test-all)
        orig-test-all @test-all-var
        active?       (AtomicBoolean. false)]
    (assoc redefs test-all-var
           (fn [vars opts]
             (if (.compareAndSet active? false true)
               (try
                 (cross-ns-test-all orig-test-all vars opts)
                 (finally
                   (.set active? false)))
               (orig-test-all vars opts))))))

;; runs once at runner startup before any tests execute, so the thread-safety naming rule is moot
#_{:clj-kondo/ignore [:metabase/test-helpers-use-non-thread-safe-functions]}
(defn- with-runner-setup
  [init? options f]
  (when init?
    (let [steps (initialize/all-components)]
      (analytics.core/setup!)
      (log/info "Initialized prometheus collector")
      (u/with-timer-ms [duration-ms]
        (doseq [init-step steps]
          (fixtures/initialize init-step))
        (log/info (str "Initialized " (count steps) " fixtures in " (duration-ms) "ms")))))
  (let [redefs (cond-> {}
                 (:partition/weights-file options)
                 (assoc #'hawk.partition/partition-tests
                        (partial weighted-partition-tests hawk.partition/partition-tests))

                 (and (cross-ns-parallel-enabled?)
                      (= :vars (:multithread? options)))
                 (assoc-cross-ns-redef))]
    (if (seq redefs)
      (with-redefs-fn redefs f)
      (f))))

(defn find-tests
  "Find all tests, in case you wish to run them yourself."
  ([]
   (find-tests {}))
  ([options]
   (let [options (parse-options options)]
     (with-runner-setup false options
       #(hawk/find-tests-with-options options)))))

(methodical/defmethod mb.hawk.hooks/before-run ::proxy-dynamic-redef-targets
  "Proxy every var that `with-dynamic-fn-redefs` names before the first test, so a test that calls a captured value
  from its own replacement fails on its first run rather than on a later one."
  [_options]
  (let [{:keys [proxied skipped failed]} (dynamic-redefs/proxy-compiled-targets!)]
    (log/infof "with-dynamic-fn-redefs: proxied %d vars before the run; skipped %d it cannot proxy: %s"
               proxied (count skipped) (pr-str (sort-by str skipped)))
    (doseq [[a-var e] failed]
      (log/warnf e "with-dynamic-fn-redefs: could not proxy %s before the run" a-var))))

(defn find-and-run-tests-repl
  "Find and run tests from the REPL."
  [options]
  (let [options (parse-options options)]
    (with-runner-setup true options
      #(hawk/find-and-run-tests-repl options))))

(defn find-and-run-tests-cli
  "Entrypoint for `clojure -X:test`."
  [options]
  (let [options (parse-options options)]
    (with-runner-setup true options
      #(hawk/find-and-run-tests-cli options))))
