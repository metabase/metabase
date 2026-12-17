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
   [metabase.util :as u]
   [metabase.util.date-2]
   [metabase.util.i18n.impl]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [methodical.core :as methodical]
   [pjstadig.humane-test-output :as humane-test-output])
  (:import
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files OpenOption StandardCopyOption)
   (java.nio.file.attribute FileAttribute)))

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

(defrecord ^:private BackendTestSelection [roots partition request recorded-decision])

(defmethod hawk/find-tests BackendTestSelection
  [{:keys [roots partition request recorded-decision]} options]
  (when recorded-decision
    (reset! recorded-decision nil))
  (let [plan (try
               ((requiring-resolve 'dev.backend-test-selection/verified-plan) request)
               (catch Exception e
                 {:fallback (ex-message e)}))
        root-list (if (string? roots) [roots] roots)
        _ (when-not (and (sequential? root-list) (seq root-list)
                         (every? #(and (string? %) (.exists (io/file %))) root-list))
            (throw (ex-info "Missing original backend test roots" {:roots roots})))
        original-opts (merge options partition {:only roots})
        original (vec (hawk.partition/partition-tests (hawk/find-tests roots original-opts) original-opts))
        _ (when-not (seq original)
            (throw (ex-info "Original backend test shard is empty" {:roots roots, :partition partition})))
        {:keys [affected fallback]} plan
        fallback (or fallback (when-not (map? affected) "Missing verified affected namespaces"))
        chosen (if fallback
                 original
                 (filterv #(contains? affected (ns-name (:ns (meta %)))) original))
        decision {:configuration (select-keys original-opts [:only :only-tags :exclude-tags :partition/total :partition/index])
                  :original (count original), :selected (count chosen)
                  :reason (or fallback (if (seq chosen) :affected-namespaces :verified-empty))}]
    (when recorded-decision
      (reset! recorded-decision decision))
    (when-not fallback
      (log/infof "Backend test selection evidence: %s" (pr-str (select-keys plan [:identity :changes :reasons]))))
    (log/infof "Backend test selection decision: %s" (pr-str decision))
    (when-let [file (:decision request)]
      (spit file (json/encode decision)))
    chosen))

(defn- selection-request [request]
  (if (true? request)
    (let [directory (System/getenv "BACKEND_SELECTION_DIR")]
      {:file (when directory (str (io/file directory "plan.edn")))
       :decision (when directory (str (io/file directory "decision.json")))
       :repository (System/getenv "GITHUB_REPOSITORY")
       :run-id (System/getenv "GITHUB_RUN_ID")
       :attempt (some-> (System/getenv "GITHUB_RUN_ATTEMPT") parse-long)
       :base (System/getenv "BACKEND_SELECTION_BASE")
       :tested (System/getenv "GITHUB_SHA")
       :digest (System/getenv "BACKEND_SELECTION_DIGEST")})
    request))

(defn parse-options
  "Merge `options` into the defaults and expand the Metabase-only options.

  The `:module` or `:modules` option selects the test directories of those modules.
  The `:skip-tests-file` option names a file of `ns/var` names, one per line, which hawk ignores."
  [options]
  (let [base (cond-> (merge (default-options) (dissoc options :backend-test-selection))
               (or (:modules options) (:module options))
               (-> (assoc :only (let [modules (cond-> #{}
                                                (:module options) (conj (:module options))
                                                (:modules options) (into (:modules options)))]
                                  (module-folders modules)))
                   (dissoc :modules))

               ;; CI resumes a run that stopped before the end without repeating tests that already passed.
               (:skip-tests-file options)
               (-> (update-in [:ignored :vars] (fnil into #{}) (read-skipped-tests (:skip-tests-file options)))
                   (dissoc :skip-tests-file)))]
    (if-let [request (and (not-any? options [:module :modules :skip-tests-file]) (:backend-test-selection options))]
      (let [partition (select-keys base [:partition/total :partition/index])]
        (-> base
            (dissoc :partition/total :partition/index)
            (assoc :only (->BackendTestSelection (:only base) partition (selection-request request) (atom nil)))))
      base)))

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

(methodical/defmethod mb.hawk.hooks/before-run ::initialize-selected-db
  "Initialize the root app DB before narrowed non-migration runs so the first selected namespace does not depend on an
  earlier omitted namespace's fixture."
  [options]
  (let [selection (:only options)
        decision  (when (instance? BackendTestSelection selection)
                    (some-> (:recorded-decision selection) deref))]
    (when (and (= :affected-namespaces (:reason decision))
               (pos? (long (:selected decision 0)))
               (not (some #{:mb/app-db-migrations-test} (get-in decision [:configuration :only-tags]))))
      (initialize/initialize-if-needed! :db))))

(defn find-and-run-tests-repl
  "Find and run tests from the REPL."
  [options]
  (initialize-all-fixtures)
  (hawk/find-and-run-tests-repl (parse-options options)))

(defrecord ^:private ShadowDiscoveryCapture [roots partition out-path])

(defn- write-shadow-discovery! [out-path configuration vars]
  (try
    (let [started-ns (System/nanoTime)
          ids        (mapv (fn [v]
                             (let [m (meta v)]
                               (str (ns-name (:ns m)) "/" (:name m))))
                           vars)
          target     (.toPath (io/file out-path))
          parent     (.getParent target)
          _          (when parent
                       (Files/createDirectories parent (make-array FileAttribute 0)))
          tmp        (Files/createTempFile (or parent (.toPath (io/file ".")))
                                           "shadow-discovery-"
                                           ".tmp"
                                           (make-array FileAttribute 0))
          header     (json/encode {:schema           1
                                   :configuration    configuration
                                   :discovered_count (count ids)
                                   :unique_count     (count (set ids))})
          content    (str header "\n" (str/join "\n" ids) (when (seq ids) "\n"))]
      (try
        (Files/writeString tmp content StandardCharsets/UTF_8 (make-array OpenOption 0))
        (try
          (Files/move tmp target (into-array CopyOption
                                             [StandardCopyOption/REPLACE_EXISTING
                                              StandardCopyOption/ATOMIC_MOVE]))
          (catch AtomicMoveNotSupportedException _
            (Files/move tmp target (into-array CopyOption
                                               [StandardCopyOption/REPLACE_EXISTING]))))
        (log/infof "Backend shadow discovery wrote %d ids in %dms"
                   (count ids)
                   (let [write-ms (quot (- (System/nanoTime) started-ns) 1000000)
                         timing   (.toPath (io/file (str out-path ".timing.json")))]
                     (try
                       (Files/writeString timing
                                          (json/encode {:discovery_write_ms write-ms})
                                          StandardCharsets/UTF_8
                                          (make-array OpenOption 0))
                       (catch Throwable _ nil))
                     write-ms))
        (catch Throwable t
          (Files/deleteIfExists tmp)
          (throw t))))
    (catch Throwable e
      (log/warn e "Backend shadow discovery capture failed; continuing without discovery manifest"))))

(defmethod hawk/find-tests ShadowDiscoveryCapture
  [{:keys [roots partition out-path]} options]
  (let [original-opts (merge options partition {:only roots})
        original      (vec (hawk.partition/partition-tests (hawk/find-tests roots original-opts) original-opts))]
    (write-shadow-discovery!
     out-path
     (select-keys original-opts [:only :only-tags :exclude-tags :partition/total :partition/index])
     original)
    original))

(defn- shadow-discovery-out []
  (System/getenv "BACKEND_SHADOW_DISCOVERY_OUT"))

(defn- attach-shadow-discovery [raw-options parsed-options out-path]
  (if (and (string? out-path)
           (not (str/blank? out-path))
           (not (instance? BackendTestSelection (:only parsed-options)))
           (not-any? raw-options [:module :modules :skip-tests-file]))
    (let [partition (select-keys parsed-options [:partition/total :partition/index])]
      (-> parsed-options
          (dissoc :partition/total :partition/index)
          (assoc :only (->ShadowDiscoveryCapture (:only parsed-options) partition out-path))))
    parsed-options))

(defn find-and-run-tests-cli
  "Entrypoint for `clojure -X:test`."
  [options]
  (initialize-all-fixtures)
  (let [parsed  (parse-options options)
        options (attach-shadow-discovery options parsed (shadow-discovery-out))]
    (when (instance? BackendTestSelection (:only options))
      (when-let [decision (get-in options [:only :request :decision])]
        (io/delete-file decision true)))
    (when (instance? ShadowDiscoveryCapture (:only options))
      (try
        (let [out-path (get-in options [:only :out-path])]
          (io/delete-file out-path true)
          (io/delete-file (str out-path ".timing.json") true))
        (catch Throwable e
          (log/warn e "Failed to delete stale backend shadow discovery file"))))
    (hawk/find-and-run-tests-cli options)))
