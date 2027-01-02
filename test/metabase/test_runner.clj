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
   [clojure.tools.namespace.file :as ns.file]
   [clojure.tools.namespace.find :as ns.find]
   [hooks.common.modules :as hooks.modules]
   [humane-are.core :as humane-are]
   [mb.hawk.core :as hawk]
   [mb.hawk.hooks]
   [mb.hawk.partition :as hawk.partition]
   [metabase.analytics.core :as analytics.core]
   [metabase.config.core :as config]
   [metabase.core.bootstrap]
   [metabase.driver.test-util :as driver.tu]
   [metabase.test-runner.assert-exprs]
   [metabase.test.data.env :as tx.env]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.initialize :as initialize]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.test.util.schema-registry :as test.schema-registry]
   [metabase.util :as u]
   [metabase.util.date-2]
   [metabase.util.i18n.impl]
   [metabase.util.log :as log]
   [methodical.core :as methodical]
   [pjstadig.humane-test-output :as humane-test-output]))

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

;;; Hawk loads a test namespace before it reads its tags. With `:only-tags`, most test namespaces have none of the
;;; tags, and loading them takes most of the time of "Finding tests". A test can have a tag only when its file contains
;;; the text of the tag, so we skip the load of the other files.

(defn- tag-text
  "The text of `tag` in a source file, e.g. `mb/driver-tests` for `:mb/driver-tests`."
  [tag]
  (subs (str tag) 1))

(defn may-have-only-tags?
  "Whether the text of `file` contains each tag in `only-tags`. When it does not, no test in `file` can have all of
  `only-tags`. A tag that a macro adds without its text in the file is not found."
  [file only-tags]
  (let [text (slurp file)]
    (every? #(str/includes? text (tag-text %)) only-tags)))

(defn- tagged-namespaces
  "The namespaces in `directories` that Hawk would load and whose files may have all of `:only-tags`."
  [directories {:keys [only-tags namespace-pattern exclude-directories]}]
  (let [files      (for [dir   directories
                         :when (not (some #(str/starts-with? (str dir) %) exclude-directories))
                         file  (ns.find/find-sources-in-dir dir)
                         :let  [[_ nom] (try (ns.file/read-file-ns-decl file)
                                             (catch Exception _ nil))]
                         :when (and (symbol? nom)
                                    (or (nil? namespace-pattern)
                                        (re-matches (re-pattern namespace-pattern) (name nom))))]
                     [file nom])
        namespaces (for [[file nom] files
                         :when      (may-have-only-tags? file only-tags)]
                     nom)]
    (log/infof "Loading %d of %d test namespaces: the others do not contain the text of %s."
               (count namespaces) (count files) (pr-str only-tags))
    namespaces))

;;; replace the default method that finds all tests on the classpath with one that ignores driver directories, and with
;;; `:only-tags`, the namespaces that cannot have the tags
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
    (hawk/find-tests (cond-> directories
                       (seq (:only-tags options)) (tagged-namespaces options))
                     options)))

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

(defn- default-options []
  {:namespace-pattern   #"^(?:(?:metabase.*)|(?:hooks\..*))" ; anything starting with `metabase*` (including `metabase-enterprise`) or `hooks.*`
   :exclude-directories excluded-directories
   :test-warn-time      60000
   :multithread?        :vars})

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

(def ^:private partition-weights-file "test_resources/ci/partition-weights.edn")

(defn- partition-weights []
  (try
    (when (.isFile (io/file partition-weights-file))
      (with-open [reader (java.io.PushbackReader. (io/reader partition-weights-file))]
        (let [opts    {:eof ::eof}
              weights (edn/read opts reader)]
          (when (and (= ::eof (edn/read opts reader))
                     (map? weights)
                     (seq weights)
                     (every? simple-symbol? (keys weights))
                     (every? pos-int? (vals weights)))
            weights))))
    (catch java.io.IOException _ nil)
    (catch RuntimeException _ nil)))

(defn- contiguous-partition-fits?
  "True when positive `weights-vec` can be split into at most `total` contiguous slices each summing to at most `cap`."
  [weights-vec total cap]
  (loop [i 0, shards 1, acc 0N]
    (if (= i (count weights-vec))
      true
      (let [w (weights-vec i)]
        (if (<= (+' acc w) cap)
          (recur (inc i) shards (+' acc w))
          (if (< shards total)
            (recur (inc i) (inc shards) (bigint w))
            false))))))

(defn- contiguous-weighted-slices
  "Partition `items` with matching positive integer `weights-vec` into `total` contiguous slices, minimizing the
  maximum slice weight while giving each slice at least one item whenever `(count items) >= total`."
  [items weights-vec total]
  (let [n (count items)]
    (if (<= n total)
      (into (mapv vector items) (repeat (- total n) []))
      (let [lo  (apply max weights-vec)
            hi  (reduce +' 0N weights-vec)
            cap (loop [l (bigint lo), h hi]
                  (if (< l h)
                    (let [mid (quot (+' l h) 2)]
                      (if (contiguous-partition-fits? weights-vec total mid)
                        (recur l mid)
                        (recur (inc mid) h)))
                    l))]
        (loop [i 0, shard-idx 0, acc 0N, cur [], out []]
          (if (= i n)
            (let [out (conj out cur)]
              (into out (repeat (- total (count out)) [])))
            (let [item        (items i)
                  w           (weights-vec i)
                  last-shard? (= shard-idx (dec total))
                  must-split? (and (not last-shard?)
                                   (seq cur)
                                   (or (> (+' acc w) cap)
                                       (= (- n i) (- total (inc shard-idx)))))]
              (if must-split?
                (recur (inc i) (inc shard-idx) (bigint w) [item] (conj out cur))
                (recur (inc i) shard-idx (+' acc w) (conj cur item) out)))))))))

(defn- weighted-ns-shard [tests weights total index]
  (let [test-namespace (comp ns-name :ns meta)
        times          (vec (sort (vals weights)))
        middle         (quot (count times) 2)
        median         (max 1 (if (odd? (count times))
                                (times middle)
                                (quot (+' (times (dec middle)) (times middle)) 2)))
        namespaces     (vec (sort-by str (into #{} (map test-namespace) tests)))
        ns-weights     (mapv #(get weights % median) namespaces)
        selected       (set (nth (contiguous-weighted-slices namespaces ns-weights total) index))]
    (filterv (comp selected test-namespace) tests)))

(defn- strided-ns-shard [tests total index]
  (let [test-namespace (comp ns-name :ns meta)
        namespaces     (sort-by str (into #{} (map test-namespace) tests))
        selected       (into #{} (keep-indexed (fn [i ns-sym] (when (= index (mod i total)) ns-sym))) namespaces)]
    (filterv (comp selected test-namespace) tests)))

(defn- strided-vars-shard [tests total index]
  (let [ordered (sort-by (fn [v]
                           (let [m (meta v)]
                             [(str (ns-name (:ns m)))
                              (if (:parallel m) 0 1)
                              (str (:name m))]))
                         tests)]
    (into [] (keep-indexed (fn [i v] (when (= index (mod i total)) v))) ordered)))

(defn- directory-target? [only]
  (or (string? only)
      (and (sequential? only) (seq only) (every? string? only))))

(defrecord ^:private PartitionedTests [strategy target total index skip-file])

(defmethod hawk/find-tests PartitionedTests
  [{:keys [strategy target total index skip-file]} options]
  (let [find-arg (if (and (seq (:only-tags options)) (directory-target? target))
                   (let [dirs (map io/file (if (string? target) [target] target))]
                     (tagged-namespaces dirs options))
                   target)
        tests    (vec (hawk/find-tests find-arg options))
        passed   (when skip-file (read-skipped-tests skip-file))
        pending  #(if passed (remove (comp passed str symbol) %) %)]
    (case strategy
      :weighted-ns
      (if-let [weights (partition-weights)]
        ;; Assign before removing passed tests so resuming never shifts shard ownership.
        (pending (weighted-ns-shard tests weights total index))
        (hawk.partition/partition-tests (pending tests) {:partition/total total :partition/index index}))

      :strided-ns
      (pending (strided-ns-shard tests total index))

      :strided-vars
      (pending (strided-vars-shard tests total index))

      (hawk.partition/partition-tests (pending tests) {:partition/total total :partition/index index}))))

(defn parse-options
  "Merge `options` into the defaults and expand the Metabase-only options.

  The `:module` or `:modules` option selects the test directories of those modules.
  The `:skip-tests-file` option names a file of `ns/var` names, one per line, which hawk ignores.
  The `:partition/strategy` option (`:weighted-ns`, `:strided-ns`, or `:strided-vars`) replaces Hawk's default
  count-based partitioning when `:partition/total` and `:partition/index` are set on directory targets."
  [{:keys [module modules only skip-tests-file]
    strategy :partition/strategy, total :partition/total, index :partition/index, :as options}]
  (let [base (dissoc (merge (default-options) options) :partition/strategy :skip-tests-file)]
    (cond
      (and (#{:weighted-ns :strided-ns :strided-vars} strategy)
           (directory-target? only)
           (not (or module modules))
           (pos-int? total) (> total 1)
           (nat-int? index) (< index total))
      (-> base
          (assoc :only (->PartitionedTests strategy only total index skip-tests-file))
          (dissoc :partition/total :partition/index))

      :else
      (cond-> base
        (or module modules)
        (-> (assoc :only (module-folders (cond-> (set modules) module (conj module))))
            (dissoc :modules))

        ;; CI resumes a run that stopped before the end this way, without repeating the tests that already passed.
        skip-tests-file
        (update-in [:ignored :vars] (fnil into #{}) (read-skipped-tests skip-tests-file))))))

(comment
  (parse-options {:modules '[sql-parsing]})
  (parse-options {:module 'sql-parsing}))

(defn find-tests
  "Find all tests, in case you wish to run them yourself."
  ([]
   (find-tests {}))
  ([options]
   (hawk/find-tests-with-options (parse-options options))))

;; runs once at runner startup before any tests execute, so the thread-safety naming rule is moot
#_{:clj-kondo/ignore [:metabase/test-helpers-use-non-thread-safe-functions]}
(defn- initialize-all-fixtures [runner]
  ;; not at the REPL, where loading a namespace again redefines its schemas
  (when (= runner :cli)
    (test.schema-registry/refuse-redefining!))
  (let [steps (initialize/all-components)]
    (analytics.core/setup!)
    (log/info "Initialized prometheus collector")
    (u/with-timer-ms [duration-ms]
      (doseq [init-step steps]
        (fixtures/initialize init-step))
      (log/info (str "Initialized " (count steps) " fixtures in " (duration-ms) "ms")))))

(methodical/defmethod mb.hawk.hooks/before-run ::proxy-dynamic-redef-targets
  "Proxy every var that `with-dynamic-fn-redefs` names before the first test, so a test that calls a captured value
  from its own replacement fails on its first run rather than on a later one."
  [_options]
  (let [{:keys [proxied skipped failed]} (dynamic-redefs/proxy-compiled-targets!)]
    (log/infof "with-dynamic-fn-redefs: proxied %d vars before the run; skipped %d it cannot proxy: %s"
               proxied (count skipped) (pr-str (sort-by str skipped)))
    (doseq [[a-var e] failed]
      (log/warnf e "with-dynamic-fn-redefs: could not proxy %s before the run" a-var))))

(methodical/defmethod mb.hawk.hooks/before-run ::report-timezone-parallel-tests
  "Make the tests tagged `^:mb/report-timezone-parallel` parallel, unless a test driver keeps the report time zone on
  pooled connections. These tests set the report time zone only with the thread-local `with-report-timezone-id!`."
  [_options]
  (let [parallel? (not-any? driver.tu/session-timezone-driver? (tx.env/test-drivers))
        test-vars (for [a-ns       (all-ns)
                        [_ a-var]  (ns-interns a-ns)
                        :when      (:mb/report-timezone-parallel (meta a-var))]
                    a-var)]
    (doseq [a-var test-vars]
      (alter-meta! a-var assoc :parallel parallel?))
    (log/infof "Tests tagged ^:mb/report-timezone-parallel: %d, parallel: %s" (count test-vars) parallel?)))

(defn find-and-run-tests-repl
  "Find and run tests from the REPL."
  [options]
  (initialize-all-fixtures :repl)
  (hawk/find-and-run-tests-repl (parse-options options)))

(defn find-and-run-tests-cli
  "Entrypoint for `clojure -X:test`."
  [options]
  (initialize-all-fixtures :cli)
  (hawk/find-and-run-tests-cli (parse-options options)))
