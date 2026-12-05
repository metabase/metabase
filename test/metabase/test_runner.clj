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

;;; Hawk loads every namespace it finds before it checks `:only-tags`, so a shard that runs one tag would load the
;;; whole test tree. A file whose source never names a tag cannot carry it, so skip loading the namespaces in it.

(defonce ^:private hawk-find-tests-in-file (get-method hawk/find-tests java.io.File))

(defonce ^:private hawk-find-tests-for-symbol (get-method hawk/find-tests clojure.lang.Symbol))

(defn- namespaces-missing-tags
  [dir only-tags]
  (let [tags (map str only-tags)]
    (into #{}
          (keep (fn [^java.io.File file]
                  (let [source (slurp file)]
                    (when-not (every? #(str/includes? source %) tags)
                      (second (ns.file/read-file-ns-decl file))))))
          (ns.find/find-sources-in-dir dir))))

(defmethod hawk/find-tests java.io.File
  [^java.io.File file {:keys [only-tags], :as options}]
  (hawk-find-tests-in-file file (cond-> options
                                  (and (seq only-tags) (.isDirectory file))
                                  (update ::namespaces-missing-tags
                                          (fnil into #{})
                                          (namespaces-missing-tags file only-tags)))))

(defmethod hawk/find-tests clojure.lang.Symbol
  [symb options]
  (when-not (contains? (::namespaces-missing-tags options) symb)
    (hawk-find-tests-for-symbol symb options)))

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

(defn parse-options
  "Merge `options` into the defaults and expand the Metabase-only options.

  The `:module` or `:modules` option selects the test directories of those modules.
  The `:skip-tests-file` option names a file of `ns/var` names, one per line, which hawk ignores."
  [options]
  (let [base (merge (default-options) options)]
    (cond-> base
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

(defn find-tests
  "Find all tests, in case you wish to run them yourself."
  ([]
   (find-tests {}))
  ([options]
   (hawk/find-tests-with-options (parse-options options))))

;; runs once at runner startup before any tests execute, so the thread-safety naming rule is moot
#_{:clj-kondo/ignore [:metabase/test-helpers-use-non-thread-safe-functions]}
(defn- initialize-all-fixtures []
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

(defn find-and-run-tests-repl
  "Find and run tests from the REPL."
  [options]
  (initialize-all-fixtures)
  (hawk/find-and-run-tests-repl (parse-options options)))

(defn find-and-run-tests-cli
  "Entrypoint for `clojure -X:test`."
  [options]
  (initialize-all-fixtures)
  (hawk/find-and-run-tests-cli (parse-options options)))
