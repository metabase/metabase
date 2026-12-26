(ns build.uberjar
  (:require
   [build.bundled-docs :as bundled-docs]
   [build.uber :as uber]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.build.api :as b]
   [clojure.tools.build.util.zip :as build.zip]
   [clojure.tools.namespace.dependency :as ns.deps]
   [clojure.tools.namespace.find :as ns.find]
   [clojure.tools.namespace.parse :as ns.parse]
   [metabuild-common.core :as u]
   [org.corfield.log4j2-conflict-handler :refer [log4j2-conflict-handler]])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util.jar Manifest)))

(set! *warn-on-reflection* true)

(def ^:private class-dir
  (u/filename u/project-root-directory "target" "classes"))

(def ^:private uberjar-dir
  "Canonical directory for all uberjar builds."
  (u/filename u/project-root-directory "target" "uberjar"))

(def ^:private artifact-name
  "The uberjar artifact name, customizable via the MB_JAR_FILENAME env var."
  (or (System/getenv "MB_JAR_FILENAME")
      "metabase.jar"))

(def uberjar-filename
  "Full path to the Metabase uberjar, including the artifact name."
  (u/filename uberjar-dir artifact-name))

(defn- do-with-duration-ms [thunk f]
  (let [timer      (u/start-timer)
        result     (thunk)
        elapsed-ms (u/since-ms timer)]
    (f elapsed-ms)
    result))

(defmacro ^:private with-duration-ms [[duration-ms-binding] & body]
  (let [[butlast-forms last-form] ((juxt butlast last) body)]
    `(do-with-duration-ms
      (fn [] ~@butlast-forms)
      (fn [~duration-ms-binding]
        ~last-form))))

(defn- create-basis [edition]
  {:pre [(#{:ee :oss} edition)]}
  (b/create-basis {:project "deps.edn",
                   :aliases #{edition :drivers}}))

(defn- all-paths [basis]
  (concat (:paths basis)
          (get-in basis [:argmap :extra-paths])))

(defn- delete! [path]
  (u/step (format "Delete %s" path)
    (b/delete {:path path})))

(defn- clean! []
  (u/step "Clean"
    (delete! class-dir)
    (delete! uberjar-filename)))

(defn- dependencies-graph
  "Return a `clojure.tools.namespace` dependency graph of namespaces in `ns-decls`."
  [ns-decls]
  ;; Build adjacency maps directly in O(V + E). Calling `ns.deps/depend` per edge runs a full transitive cycle check
  ;; on every insertion (O(E^2)), taking ~80-125s on CI. Multi-node cycles are checked once after `ns.deps/topo-sort`.
  (let [[dependencies dependents]
        (reduce (fn [acc ns-decl]
                  (let [ns-symbol (ns.parse/name-from-ns-decl ns-decl)]
                    (reduce (fn [[deps rdeps] dep]
                              (when (= ns-symbol dep)
                                (throw (ex-info (str "Circular dependency on " (pr-str ns-symbol))
                                                {:reason     ::ns.deps/circular-dependency
                                                 :node       ns-symbol
                                                 :dependency dep})))
                              [(update deps ns-symbol (fnil conj #{}) dep)
                               (update rdeps dep (fnil conj #{}) ns-symbol)])
                            acc
                            (ns.parse/deps-from-ns-decl ns-decl))))
                [{} {}]
                ns-decls)]
    (ns.deps/->MapDependencyGraph dependencies dependents)))

(defn- topo-sorted-namespaces [ns-decls]
  (let [ns-symbols (into #{} (map ns.parse/name-from-ns-decl) ns-decls)
        graph      (dependencies-graph ns-decls)
        topo       (ns.deps/topo-sort graph)]
    (when-let [cyclic (seq (remove (set topo) (ns.deps/nodes graph)))]
      (throw (ex-info (str "Circular dependency involving: " (str/join ", " (sort cyclic)))
                      {:reason ::ns.deps/circular-dependency
                       :nodes  (set cyclic)})))
    (let [sorted  (filter ns-symbols topo)
          orphans (remove (set sorted) ns-symbols)]
      (concat orphans sorted))))

(def ^:private drivers-excluded-from-aot
  "Drivers whose JDBC dependencies are not bundled due to licensing restrictions (users must supply the JDBC driver JAR
  themselves). These drivers are included as source on the classpath and compiled lazily at runtime when their JDBC
  driver is present in the plugins directory."
  #{"oracle" "vertica"})

(defn- all-drivers []
  (->> (.listFiles (io/file (u/filename u/project-root-directory "modules" "drivers")))
       (filter (fn [^File d]
                 (and
                  (.isDirectory d)
                  (not (.isHidden d))
                  (.exists (io/file d "deps.edn"))
                  (not (contains? drivers-excluded-from-aot (.getName d))))))
       (map (comp symbol #(str "metabase.driver." %) #(.getName ^File %)))))

(defn- metabase-namespaces-in-topo-order [basis]
  (let [ns-decls   (into []
                         (comp (map io/file)
                               (mapcat ns.find/find-ns-decls-in-dir))
                         (all-paths basis))
        ns-symbols (into #{} (map ns.parse/name-from-ns-decl) ns-decls)
        all        (concat (topo-sorted-namespaces ns-decls) (all-drivers))]
    (assert (contains? (set all) 'metabase.core.bootstrap))
    (when (contains? ns-symbols 'metabase-enterprise.core.dummy-namespace)
      (assert (contains? (set all) 'metabase-enterprise.core.dummy-namespace)))
    all))

(defn- compile-clj-direct!
  "AOT-compile `ns-compile` directly into `target-class-dir` in a child JVM."
  [{:keys [basis ns-compile out-file err-file], target-class-dir :class-dir}]
  ;; Writing straight to `target-class-dir` skips `b/compile-clj`'s temp-dir copy and delete of ~100k `.class` files.
  ;; ParallelGC outperforms G1GC on this batch AOT workload.
  (let [^File class-dir-file (doto (b/resolve-path target-class-dir) .mkdirs)
        class-dir-path       (.getCanonicalPath class-dir-file)
        ^File work-dir       (.toFile (Files/createTempDirectory "compile-metabase-" (make-array FileAttribute 0)))
        ^File nses-file      (io/file work-dir "nses.edn")
        ^File script-file    (io/file work-dir "compile.clj")]
    (try
      (spit nses-file (pr-str (vec ns-compile)))
      (spit script-file
            (format (str "(require '[clojure.edn :as edn])\n"
                         "(binding [*compile-path* %s]\n"
                         "  (doseq [ns-sym (edn/read-string (slurp %s))]\n"
                         "    (compile ns-sym)))\n"
                         "(System/exit 0)\n")
                    (pr-str class-dir-path)
                    (pr-str (.getCanonicalPath nses-file))))
      (let [cmd            (b/java-command {:basis     basis
                                            :cp        [class-dir-path]
                                            :java-opts ["-XX:+UseParallelGC"]
                                            :main      'clojure.main
                                            :main-args [(.getCanonicalPath script-file)]})
            {:keys [exit]} (b/process (cond-> cmd
                                        out-file (assoc :out :write, :out-file out-file)
                                        err-file (assoc :err :write, :err-file err-file)))]
        (when-not (zero? exit)
          (throw (ex-info (format "Clojure compilation failed with exit code %d" exit)
                          {:exit exit, :class-dir class-dir-path}))))
      (finally
        (b/delete {:path (.getPath work-dir)})))))

(defn- compile-sources!
  "AOT-compile the sources in `basis`. The compiler runs in a child JVM; pass `:out-file` and `:err-file` to write its
  output to those files instead of inheriting this process's stdout and stderr."
  [basis {:keys [out-file err-file]}]
  (u/step "Compile Clojure source files"
    (let [paths    (all-paths basis)
          _        (u/announce "Compiling Clojure files in %s" (pr-str paths))
          ns-decls (u/step "Determine compilation order for Metabase files"
                     (metabase-namespaces-in-topo-order basis))]
      (with-duration-ms [duration-ms]
        (compile-clj-direct! {:basis      basis
                              :class-dir  class-dir
                              :ns-compile ns-decls
                              :out-file   out-file
                              :err-file   err-file})
        (u/announce "Finished compilation in %.1f seconds." (/ duration-ms 1000.0))))))

(def ^:private resource-ignore-patterns
  "Files to ignore when copying resources from source directories (`src` and `enterprise/backend/src`) and resource
  directories (`resources`)."
  [#"\.clj[c|s]?$"
   #""
   ;; ignore .~undo-tree~ or other nonsense files created by editors. I was considering using
   ;;
   ;;    git ls-files --ignored --exclude-from=.gitignore --others
   ;;
   ;; to find ALL the files to ignore here but then we run into problems accidentally ignoring build artifacts like
   ;; translation files. This should be good enough for now -- we don't really NEED to do this stuff since we build in a
   ;; clean Docker env, so it's more of a nice to have to keep the clutter in our JARs down when building locally.
   #"\~$"
   #"^\.?#"
   #"\.rej$"
   ;; Driver classes are now flattened directly into the uberjar via the :drivers alias — the old nested
   ;; driver JARs in resources/modules/ must not be included or we'd ship everything twice.
   #"^modules/"
   ;; The shipped generator can write a spec here when run from a checkout.
   #"^openapi/openapi\.json$"
   ;; The frontend build compiles each locale catalogue into a hashed script under app/dist, so these
   ;; sources are build inputs only. They are ~27 MB and nothing reads them at runtime.
   #"^frontend_client/app/locales/"])

(defn- copy-resources! [basis]
  (u/step "Copy resources"
    ;; put module config file on classpath for log team attribution
    (b/copy-file {:src ".clj-kondo/config/modules/config.edn"
                  :target "resources/metabase/config/modules.edn"})
    (doseq [path (all-paths basis)]
      (u/step (format "Copy resources from %s" path)
        (b/copy-dir {:target-dir class-dir
                     :src-dirs   [path]
                     :ignores    resource-ignore-patterns})))))

(def ^:private dependency-ignore-patterns
  "Files to ignore when copying resources from our dependencies."
  [#".*metabase.*\.clj[c|s]?$"
   ;; ignore module-info files inside META-INF because we don't have a modular JAR and they can break tools like `jar
   ;; tf` -- see Slacc thread
   ;; https://metaboat.slack.com/archives/C5XHN8GLW/p1731633690703149?thread_ts=1731504670.951389&cid=C5XHN8GLW
   #".*module-info\.class"
   #"^LICENSE$"
   #".*LICENSE.jol.txt"
   #"META-INF/license/LICENSE.jol.txt"
   #"META-INF/license.*"
   #"META-INF/LICENSE.*"])

(defn- prefer-lib
  "Returns a conflict handler fn that ensures `preferred` lib's classes always win.
   The returned fn writes when the incoming class is from `preferred`, skips otherwise."
  [preferred]
  (fn prefer-lib' [{:keys [lib path in]}]
    (when (= lib preferred)
      {:write {path {:stream in}}})))

;; hive-jdbc bundles javax.activation classes with package-private visibility on LogSupport.
;; When these overwrite jakarta.activation's public versions, javax.mail (postal) fails with
;; IllegalAccessError.
(def ^:private activation-conflict-handler
  (let [from-com-sun-activation (prefer-lib 'com.sun.activation/jakarta.activation)]
    {"com/sun/activation/.*" from-com-sun-activation
     "javax/activation/.*"   from-com-sun-activation}))

;; vertica-jdbc bundles unshaded gson 2.8.9. When these overwrite the pinned 2.12.1,
;; BigQuery crashes with NoSuchMethodError on JsonWriter.value(float). See #73736.
(def ^:private gson-conflict-handler
  {"com/google/gson/.*" (prefer-lib 'com.google.code.gson/gson)})

;; avatica (Hive transitive dep) bundles the entire SLF4J API unshaded.
(def ^:private slf4j-conflict-handler
  {"org/slf4j/.*" (prefer-lib 'org.slf4j/slf4j-api)})

(def conflict-handlers
  "Merged conflict handlers for the uberjar build. Handles Log4j2 plugin merging,
   jakarta.activation class visibility, gson version pinning, and SLF4J API."
  (merge log4j2-conflict-handler
         activation-conflict-handler
         gson-conflict-handler
         slf4j-conflict-handler))

(def ^:private manifest-entries
  {"Manifest-Version" "1.0"
   "Multi-Release"    "true"
   "Created-By"       "Metabase build.clj"
   "Build-Jdk-Spec"   (System/getProperty "java.specification.version")
   "Main-Class"       "metabase.core.bootstrap"
   ;; Needed for Apache Arrow, which is used by the Snowflake driver.
   ;; When we update that driver, check if this is still needed.
   ;; (https://github.com/apache/arrow-java/pull/1334)
   ;;
   ;; This is equivalent to --add-opens java.base/java.nio=ALL-UNNAMED
   ;; The caveat being it only works when the jar is launched directly
   ;; like `java -jar metabase.jar`
   "Add-Opens"        "java.base/java.nio"})

(defn- manifest ^Manifest []
  (doto (Manifest.)
    (build.zip/fill-manifest! manifest-entries)))

(defn- non-aot-driver-sources
  "`[path file]` for the source files of drivers excluded from AOT. These drivers can't be AOT-compiled (their ns forms
  reference JDBC classes not bundled due to licensing), so they ship as source and are compiled lazily at runtime. The
  uberjar's exclusions strip every Metabase `.clj` file, so these go in on their own."
  []
  (into []
        (comp (map #(io/file (u/filename u/project-root-directory "modules" "drivers" % "src")))
              (filter #(.isDirectory ^File %))
              (mapcat #(u/relative-files % (constantly true))))
        drivers-excluded-from-aot))

(defn- create-uberjar! [edition basis]
  (u/step "Create uberjar"
    (with-duration-ms [duration-ms]
      (uber/uber {:class-dir         class-dir
                  :uber-file         uberjar-filename
                  :conflict-handlers conflict-handlers
                  :basis             basis
                  :exclude           dependency-ignore-patterns
                  :manifest          (manifest)
                  :extra-files       (concat (non-aot-driver-sources)
                                             (bundled-docs/jar-files edition))})
      (u/announce "Created uberjar in %.1f seconds." (/ duration-ms 1000.0)))))

(defn compile!
  "Clean the build output and AOT-compile the Clojure sources for `edition`. Returns the basis to pass to
  [[package!]]. Doesn't need the frontend build, so it can run while the frontend builds. See [[compile-sources!]]
  for `options`."
  ([edition]
   (compile! edition nil))
  ([edition options]
   (clean!)
   (doto (create-basis edition)
     (compile-sources! options))))

(defn package!
  "Package the output of [[compile!]] for `edition` and the resources, including the built frontend, into the uberjar.
  The EE uberjar also gets the docs of `docs/` ([[bundled-docs/jar-files]])."
  [edition basis]
  (with-duration-ms [duration-ms]
    (copy-resources! basis)
    (create-uberjar! edition basis)
    (u/announce "Built %s in %.1f seconds." uberjar-filename (/ duration-ms 1000.0))))

(defn uberjar
  "Build just the uberjar (no i18n, FE, or anything else). You can run this from the CLI like:

    clojure -X:build:build/uberjar
    clojure -X:build:build/uberjar :edition :ee"
  [{:keys [edition], :or {edition :oss}}]
  (u/step (format "Build %s uberjar" edition)
    (package! edition (compile! edition))))

(defn detect-class-conflicts
  "Run [[uber/uber]] against `basis` (no AOT, no resources) and return a seq of
   `{:path ... :lib ...}` for every `.class` file conflict not already handled
   by our conflict handlers."
  [basis]
  (let [conflicts (atom [])]
    (clean!)
    (uber/uber {:class-dir         class-dir
                :uber-file         uberjar-filename
                :conflict-handlers (merge conflict-handlers
                                          {:default (fn [{:keys [lib path]}]
                                                      (when (str/ends-with? path ".class")
                                                        (swap! conflicts conj {:path path :lib lib}))
                                                      nil)})
                :basis             basis
                :exclude           dependency-ignore-patterns
                :manifest          (manifest)})
    @conflicts))

(defn audit-conflicts
  "Build a bare uberjar (no AOT, no resources) and report all class file conflicts.
   Useful for detecting vendored/unshaded dependencies in fat JARs.

     clojure -X:build:build/uberjar build.uberjar/audit-conflicts
     clojure -X:build:build/uberjar build.uberjar/audit-conflicts :edition :ee"
  [{:keys [edition], :or {edition :ee}}]
  (u/step (format "Audit %s uberjar class file conflicts" edition)
    (let [basis     (create-basis edition)
          conflicts (detect-class-conflicts basis)]
      (when (seq conflicts)
        (u/announce "=== %d class file conflicts detected ===" (count conflicts))
        (let [report-file "target/conflict-report.txt"]
          (spit report-file
                (str/join "\n"
                          (for [[path libs] (->> conflicts
                                                 (group-by :path)
                                                 (sort-by key))]
                            (format "%s — %s" path (str/join ", " (map :lib libs))))))
          (u/announce "Conflict report written to %s" report-file))))))
