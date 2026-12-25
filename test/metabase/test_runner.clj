;; grandfathered two-segment ns; deps.edn aliases invoke metabase.test-runner/find-and-run-tests-cli
#_{:clj-kondo/ignore [:metabase/namespace-name]}
(ns metabase.test-runner
  "Metabase's test runner on top of Hawk: loads test support code, initializes fixtures and `before-run` hooks,
  parses Metabase-only options (`:module`/`:modules`, `:skip-tests-file`), and overrides Hawk's test discovery
  to skip unselected driver directories, match `:exclude-directories` and `.gitlibs/libs` on path boundaries,
  and pre-filter directory scans by `:only-tags` text."
  (:require
   [clojure.edn :as edn]
   [clojure.java.classpath :as classpath]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.tools.namespace.file :as ns.file]
   [clojure.tools.namespace.find :as ns.find]
   [clojure.tools.reader :as reader]
   [hooks.common.modules :as hooks.modules]
   [humane-are.core :as humane-are]
   [mb.hawk.core :as hawk]
   [mb.hawk.hooks]
   [metabase.analytics.core :as analytics.core]
   [metabase.config.core :as config]
   [metabase.core.bootstrap]
   [metabase.driver.test-util :as driver.tu]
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

;;; Ignore any classpath directories for drivers not in [[tx.env/test-drivers]] (i.e., not in `DRIVERS`).
;;; Filtering them directly in `(defmethod hawk/find-tests nil ...)` avoids generating per-driver
;;; `:exclude-directories` entries and printing an `Excluding directory` line for each excluded driver.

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

(defn text-has-only-tags?
  "Whether `text` contains each tag in `only-tags`."
  [text only-tags]
  (every? #(str/includes? text (tag-text %)) only-tags))

(defn may-have-only-tags?
  "Whether the text of `file` contains each tag in `only-tags`. When it does not, no test in `file` can have all of
  `only-tags`. A tag that a macro adds without its text in the file is not found."
  [file only-tags]
  (text-has-only-tags? (slurp file) only-tags))

(defn- normalized-path
  ^java.nio.file.Path [f]
  (-> ^java.io.File (io/file f) .toPath .toAbsolutePath .normalize))

(defn- gitlibs-path?
  [^java.nio.file.Path path]
  (boolean (some #{[".gitlibs" "libs"]}
                 (partition 2 1 (map str path)))))

(defn- excluded-paths
  [exclude-directories]
  (into [] (comp (remove nil?) (map normalized-path)) exclude-directories))

(defn- path-excluded?
  [^java.nio.file.Path path excluded]
  (boolean (some #(.startsWith path ^java.nio.file.Path %) excluded)))

(defn- excluded-file?
  [file excluded]
  (let [path (normalized-path file)]
    (or (gitlibs-path? path)
        (path-excluded? path excluded))))

(defn- include-namespace?
  [ns-symbol namespace-pattern]
  (or (nil? namespace-pattern)
      (boolean (re-matches (re-pattern namespace-pattern) (name ns-symbol)))))

(defn- file-namespace
  [file namespace-pattern]
  (let [[_ ns-symbol] (try (binding [reader/*read-eval* false]
                             (ns.file/read-file-ns-decl file))
                           (catch Exception e
                             (when-not (= :reader-exception (:type (ex-data e)))
                               (throw e))))]
    (when (and (symbol? ns-symbol)
               (include-namespace? ns-symbol namespace-pattern))
      ns-symbol)))

(defn- directory-file-namespaces
  [directory namespace-pattern excluded]
  (for [file  (ns.find/find-sources-in-dir directory)
        :when (not (excluded-file? file excluded))
        :let  [ns-symbol (file-namespace file namespace-pattern)]
        :when ns-symbol]
    [file ns-symbol]))

(defn- directory-source-namespaces
  [directories {:keys [namespace-pattern exclude-directories]}]
  (let [excluded (excluded-paths exclude-directories)]
    (for [directory directories
          :when     (not (excluded-file? directory excluded))
          entry     (directory-file-namespaces directory namespace-pattern excluded)]
      entry)))

(defn- filter-tagged-namespaces
  [files only-tags]
  (let [namespaces (for [[file ns-symbol] files
                         :when            (may-have-only-tags? file only-tags)]
                     ns-symbol)]
    (log/infof "Loading %d of %d test namespaces: the others do not contain the text of %s."
               (count namespaces) (count files) (pr-str only-tags))
    namespaces))

(defn- tagged-namespaces
  "The namespaces in `directories` that Hawk would load and whose files may have all of `:only-tags`."
  [directories {:keys [only-tags], :as options}]
  (filter-tagged-namespaces (directory-source-namespaces directories options) only-tags))

;; Match Hawk's stdout discovery lines so `bin/test-agent`'s `clean_output` strips them cleanly.
#_{:clj-kondo/ignore [:discouraged-var]}
(defn- print-discovery-line
  [& args]
  (apply println args))

(defn- find-tests-in-file
  [^java.io.File file options]
  (when-let [ns-symbol (file-namespace file nil)]
    (hawk/find-tests ns-symbol options)))

(defn- find-tests-in-directory
  [^java.io.File directory {:keys [only-tags namespace-pattern exclude-directories], :as options}]
  (let [path (normalized-path directory)]
    (when-not (gitlibs-path? path)
      (let [excluded (excluded-paths exclude-directories)]
        (if (path-excluded? path excluded)
          (print-discovery-line "Excluding directory" (pr-str (str directory)))
          (do
            (print-discovery-line "Looking for test namespaces in directory" (str directory))
            (let [files      (directory-file-namespaces directory namespace-pattern excluded)
                  namespaces (if (seq only-tags)
                               (filter-tagged-namespaces files only-tags)
                               (map second files))]
              (hawk/find-tests namespaces options))))))))

;; Explicit single files match stock Hawk's `.isFile` path: they skip `:only-tags` text pre-filtering,
;; `:exclude-directories`, `.gitlibs/libs`, and `:namespace-pattern`, so directly targeted macro-tagged
;; tests and files under `dev/test/` still run.
(defmethod hawk/find-tests java.io.File
  [^java.io.File file options]
  (cond
    (.isFile file)      (find-tests-in-file file options)
    (.isDirectory file) (find-tests-in-directory file options)))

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
  (initialize-all-fixtures)
  (hawk/find-and-run-tests-repl (parse-options options)))

(defn find-and-run-tests-cli
  "Entrypoint for `clojure -X:test`."
  [options]
  (initialize-all-fixtures)
  (hawk/find-and-run-tests-cli (parse-options options)))
