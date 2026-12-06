(ns metabase.plugins.impl
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.edn :as edn]
   [clojure.java.classpath :as classpath]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [environ.core :as env]
   [metabase.classloader.core :as classloader]
   [metabase.plugins.initialize :as plugins.init]
   [metabase.util.files :as u.files]
   [metabase.util.i18n :refer [trs]]
   [metabase.util.log :as log]
   [metabase.util.yaml :as yaml])
  (:import
   (java.io File)
   (java.nio.file Files FileSystems FileVisitOption Path Paths)))

(set! *warn-on-reflection* true)

(defn- plugins-dir-filename ^String []
  (or (env/env :mb-plugins-dir)
      (.getAbsolutePath (io/file "plugins"))))

(def ^:private plugins-dir*
  ;; Memoized so we don't log the error messages multiple times if the plugins directory doesn't change
  (memoize/memo
   (fn [filename]
     (try
       ;; attempt to create <current-dir>/plugins if it doesn't already exist. Check that the directory is readable.
       (let [path (u.files/get-path filename)]
         (u.files/create-dir-if-not-exists! path)
         (assert (Files/isWritable path)
                 (trs "Metabase does not have permissions to write to plugins directory {0}" filename))
         {:path  path, :temp false})
       ;; If we couldn't create the directory, or the directory is not writable, fall back to a temporary directory
       ;; rather than failing to launch entirely. Log instructions for what should be done to fix the problem.
       (catch Throwable e
         (log/warn
          (format "Metabase cannot use the plugins directory %s" filename)
          "\n"
          "Please make sure the directory exists and that Metabase has permission to write to it."
          "You can change the directory Metabase uses for modules by setting the environment variable MB_PLUGINS_DIR."
          "Falling back to a temporary directory for now."
          (str "Error: " (ex-message e)))
         ;; Check whether the fallback temporary directory is writable. If it's not, there's no way for us to
         ;; gracefully proceed here. Throw an Exception detailing the critical issues.
         (let [path (u.files/get-path (System/getProperty "java.io.tmpdir"))]
           (assert (Files/isWritable path)
                   (trs "Metabase cannot write to temporary directory. Please set MB_PLUGINS_DIR to a writable directory and restart Metabase."))
           {:path path, :temp true}))))))

(defn plugins-dir-info
  "Map with a :path key containing the `Path` to the Metabase plugins directory, and a :temp key indicating whether a
  temporary directory was used."
  ^Path []
  (plugins-dir* (plugins-dir-filename)))

(defn plugins-dir
  "Get a `Path` to the Metabase plugins directory, creating it if needed. If it cannot be created for one reason or
  another, or if we do not have write permissions for it, use a temporary directory instead.

  This is a wrapper around `plugins-dir-info` which also contains a :temp key indicating whether a temporary directory
  was used."
  []
  (:path (plugins-dir-info)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          loading/initializing plugins                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- add-to-classpath! [^Path jar-path]
  (classloader/add-url-to-classpath! (-> jar-path .toUri .toURL)))

(defn- slurp-plugin-manifest-from-archive
  "Find and read `metabase-plugin.yaml` from a JAR archive. Prefers `metabase/<driver>/metabase-plugin.yaml`
  over a legacy root-level manifest. Logs a warning if multiple manifests are found."
  ^String [^Path jar-path]
  (with-open [fs (FileSystems/newFileSystem jar-path (ClassLoader/getSystemClassLoader))]
    (let [all-matcher (.getPathMatcher fs "glob:**/metabase-plugin.yaml")
          root        (.getPath fs "/" (make-array String 0))]
      (with-open [stream (Files/walk root 3 (make-array FileVisitOption 0))]
        (let [all-manifests (-> stream
                                (.filter (reify java.util.function.Predicate
                                           (test [_ p] (.matches all-matcher ^Path p))))
                                (.collect (java.util.stream.Collectors/toList)))
              nested-matcher (.getPathMatcher fs "glob:/metabase/*/metabase-plugin.yaml")
              ^Path manifest (or (first (filter #(.matches nested-matcher ^Path %) all-manifests))
                                 (first all-manifests))]
          (when (> (count all-manifests) 1)
            (log/warnf "Found %d metabase-plugin.yaml files in %s: %s — using %s"
                       (count all-manifests)
                       (.getFileName jar-path)
                       (str/join ", " (map str all-manifests))
                       (str manifest)))
          (when manifest
            (String. (Files/readAllBytes manifest))))))))

(defn- plugin-info [^Path jar-path]
  (some-> (slurp-plugin-manifest-from-archive jar-path)
          yaml/parse-string
          plugins.init/normalize-manifest))

(defn- register-plugin-with-info!
  "Register a plugin using parsed info from its manifest. Returns truthy if registration was successful;
  falsey otherwise."
  [info]
  (plugins.init/register-plugin-with-info! info))

(defn- register-plugin!
  "Register a plugin JAR by its manifest, without adding it to the classpath or loading its code -- both
  wait until the plugin is loaded. A JAR with no manifest is a bare dependency (e.g. a JDBC driver): there
  is no code to defer, so it goes straight onto the classpath. A manifest whose name is in `reserved-names`
  (a bundled plugin's) is ignored, so a plugins-directory JAR cannot register under a bundled identity."
  [reserved-names ^Path jar-path]
  (if-let [info (plugin-info jar-path)]
    (let [plugin-name (get-in info [:info :name])]
      (if (contains? reserved-names plugin-name)
        (log/warnf "Ignoring plugins-directory plugin %s: name %s is reserved by a bundled plugin"
                   (.getFileName jar-path) (pr-str plugin-name))
        ;; Manifest plugin: pass the classpath add as a thunk so it runs at load time, not now.
        (register-plugin-with-info! (assoc info :add-to-classpath! #(add-to-classpath! jar-path)))))
    ;; Bare dependency JAR: nothing to load, so add it to the classpath immediately.
    (add-to-classpath! jar-path)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 load-plugins!                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- extra-plugins-dirs
  "Optional read-only plugin directories from `MB_EXTRA_PLUGINS_DIRS` (delimited by `File/pathSeparator`).
  Useful for sharing external driver plugin JARs across ephemeral sidecar instances."
  []
  (when-let [raw (env/env :mb-extra-plugins-dirs)]
    (->> (str/split raw (re-pattern (java.util.regex.Pattern/quote File/pathSeparator)))
         (remove str/blank?)
         (map u.files/get-path)
         (filter #(and (u.files/exists? %) (u.files/readable? %))))))

(defn- plugins-paths []
  (for [^Path dir  (distinct (cons (plugins-dir) (extra-plugins-dirs)))
        ^Path path (u.files/files-seq dir)
        :when      (and (u.files/regular-file? path)
                        (u.files/readable? path)
                        (str/ends-with? (.getFileName path) ".jar")
                        (or (not (str/ends-with? (.getFileName path) "spark-deps.jar"))
                            ;; if the JAR in question is the spark deps JAR we cannot load it because it's signed, and
                            ;; the Metabase JAR itself as well as plugins no longer are; Java will throw an Exception
                            ;; if different JARs with `metabase` packages have different signing keys. Go ahead and
                            ;; ignore it but let people know they can get rid of it.
                            (log/warn
                             "spark-deps.jar is no longer needed by Metabase 0.32.0+. You can delete it from the plugins directory.")))]
    path))

(defn- load-plugin-manifest! [path]
  (some-> (slurp (str path)) yaml/parse-string plugins.init/normalize-manifest plugins.init/register-plugin-with-info!))

(defn- indexed-bundled-manifest-paths
  "Read build-generated `metabase/plugins/bundled-manifests.edn` if present on the classpath,
  avoiding a full ZIP filesystem walk of the uberjar at startup."
  []
  (when-let [index-url (io/resource "metabase/plugins/bundled-manifests.edn")]
    (let [entries (edn/read-string (slurp index-url))]
      (when (sequential? entries)
        (keep io/resource entries)))))

(defn- bundled-manifest-paths
  "Paths (URLs/URIs when running from a jar, `Path`s in dev) for every `metabase-plugin.yaml` on the classpath.
  Bundled plugins -- drivers and non-drivers alike -- live at `metabase/<plugin-name>/metabase-plugin.yaml`."
  []
  (if (u.files/running-from-jar?)
    (or (indexed-bundled-manifest-paths)
        (u.files/find-in-current-jar "glob:/metabase/*/metabase-plugin.yaml"))
    (let [matcher (.getPathMatcher (java.nio.file.FileSystems/getDefault) "glob:**/metabase/*/metabase-plugin.yaml")]
      (for [^File f (classpath/system-classpath)
            :when (.isDirectory f)
            founds [(-> (.toURI f)
                        (Paths/get)
                        (Files/find 3
                                    (fn [path _attr] (.matches matcher path))
                                    (make-array FileVisitOption 0))
                        (.collect (java.util.stream.Collectors/toList)))]
            f founds]
        f))))

(defn- load-bundled-plugin-manifests!
  "Register plugin manifests bundled on the classpath.
  Bundled plugin code -- driver or not -- is compiled into the uberjar, so its classes are already on the
  classpath and these manifests carry no `add-to-classpath!`: their bytes never come from the writable plugins
  directory. Classes are flattened into the uberjar (rather than shipped as nested JARs under `modules/`) with
  manifests at `metabase/<plugin>/metabase-plugin.yaml`; in dev the same manifests are found via the resource
  directories on the classpath."
  [manifest-paths]
  (doseq [manifest-path manifest-paths]
    (log/infof "Loading bundled plugin manifest at %s" (str manifest-path))
    (load-plugin-manifest! manifest-path)))

(defn- has-manifest? ^Boolean [^Path path]
  (boolean (slurp-plugin-manifest-from-archive path)))

(defn- register-plugins! [reserved-names paths]
  (doseq [^Path path paths]
    (try
      (register-plugin! reserved-names path)
      (catch Throwable e
        (log/errorf e "Failed to register plugin %s" (.getFileName path))))))

(defn- bundled-plugin-names
  "Names of every bundled (classpath) plugin, whether or not its dependencies are yet satisfied. A bundled
  plugin with an unmet dependency (e.g. Oracle without its JDBC JAR) never registers, so reserving its name
  explicitly keeps a plugins-directory JAR from claiming that identity."
  [manifest-paths]
  (into #{}
        (keep #(get-in (some-> (slurp (str %)) yaml/parse-string) [:info :name]))
        manifest-paths))

(defn- load! []
  ;; The order here matters, and step 3 is a provenance boundary. `false` (no manifest) sorts before `true`,
  ;; so the destructuring splits plugins-directory JARs into bare dependencies and manifest plugins.
  (log/infof "Loading plugins in %s..." (str (plugins-dir)))
  ;; Reserved names come from the root-owned classpath, so they are not race-able. Pass them to *both*
  ;; batches: classification (has-manifest?) and registration read the writable JAR separately, so a JAR that
  ;; is a bare dependency when classified but a bundled-name manifest when registered must still be refused.
  (let [manifest-paths                        (vec (bundled-manifest-paths))
        reserved                              (bundled-plugin-names manifest-paths)
        {dep-jars false, user-manifests true} (group-by has-manifest? (plugins-paths))]
    ;; 1. Bare dependency JARs (e.g. the Oracle JDBC driver `ojdbc8.jar`) go on the classpath first, so a
    ;;    bundled manifest's `class:` dependency is satisfiable by the time it is registered.
    (register-plugins! reserved dep-jars)
    ;; 2. Bundled manifests next: root-owned code compiled into the uberjar.
    (load-bundled-plugin-manifests! manifest-paths)
    ;; 3. User-supplied manifest plugins last, never under a bundled plugin's name. A bundled plugin whose
    ;;    dependencies are unmet does not register, so reserving all bundled names explicitly -- rather than
    ;;    relying on registration order -- is what keeps a plugins-directory JAR off a bundled identity.
    (register-plugins! reserved user-manifests)))

(defonce ^:private loaded? (atom false))

(defn load-plugins!
  "Load Metabase plugins. Bundled drivers are compiled directly into the uberjar and their plugin manifests are
  discovered on the classpath at `metabase/<driver>/metabase-plugin.yaml`. User-supplied plugins are loaded from the
  plugins directory, which defaults to `./plugins`.

  When loading plugins, Metabase performs the following steps:

  *  Metabase creates the plugins directory if it does not already exist.
  *  Each JAR in the plugins directory that *does not* include a Metabase plugin manifest is added to the classpath.
  *  JARs with a Metabase plugin manifest are registered without adding them to the classpath. Their code is loaded
     only when the plugin is activated.
  *  Bundled driver plugin manifests are loaded from the classpath (not from disk).

  This function will only perform loading steps the first time it is called — it is safe to call this function more
  than once."
  []
  (when-not @loaded?
    (locking loaded?
      (when-not @loaded?
        (load!)
        (reset! loaded? true)))))
