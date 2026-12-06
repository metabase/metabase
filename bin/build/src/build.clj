(ns build
  (:require
   [build.licenses :as license]
   [build.python :as build.python]
   [build.uberjar :as uberjar]
   [build.version-properties :as version-properties]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.build.api :as b]
   [environ.core :as env]
   [flatland.ordered.map :as ordered-map]
   [metabuild-common.core :as u]))

(set! *warn-on-reflection* true)

(defn- edition-from-env-var []
  (case (env/env :mb-edition)
    "oss" :oss
    "ee"  :ee
    nil   :oss))

(defn- profile-from-env-var []
  (case (env/env :mb-build-profile)
    "sidecar" :sidecar
    "full"    :full
    nil       :full))

(defn- drivers-mode-from-env-var []
  (case (env/env :mb-drivers-mode)
    "external" :external
    "all"      :all
    nil        :all))

(defn- build-frontend! [edition profile]
  {:pre [(#{:oss :ee} edition)]}
  (let [mb-edition (case edition
                     :ee "ee"
                     :oss "oss")]
    (u/step (format "Build frontend with MB_EDITION=%s (profile=%s)" mb-edition (name profile))
      (when-not (env/env :ci)
        (u/step "Run 'bun install' to download JavaScript dependencies"
          (u/sh {:dir u/project-root-directory} "bun" "install")))
      (u/step "Build frontend"
        (u/sh {:dir u/project-root-directory
               :env {"PATH"       (env/env :path)
                     "HOME"       (env/env :user-home)
                     "WEBPACK_BUNDLE"   "production"
                     "MB_EDITION" mb-edition
                     "EMIT_BUNDLE_STATS" (or (env/env :emit-bundle-stats) "false")
                     "INSTRUMENT_COVERAGE" (or (env/env :instrument-coverage) "false")}}
              "bun" "run" "build-release"))
      (when-not (= profile :sidecar)
        (u/step "Build static viz"
          (u/sh {:dir u/project-root-directory
                 :env {"PATH"       (env/env :path)
                       "HOME"       (env/env :user-home)
                       "WEBPACK_BUNDLE"   "production"
                       "MB_EDITION" mb-edition}}
                "bun" "run" "build-release:static-viz")))
      (u/announce "Frontend built successfully."))))

(defn- build-licenses!
  [edition]
  {:pre [(#{:oss :ee} edition)]}
  (when-not (= (env/env :skip-licenses) "true")
    (u/step "Generate backend license information from jar files"
      (let [basis                     (b/create-basis {:project (u/filename u/project-root-directory "deps.edn")})
            output-filename           (u/filename u/project-root-directory
                                                  "resources"
                                                  "license-backend-third-party.txt")
            {:keys [without-license]} (license/generate {:basis           basis
                                                         :backfill        (edn/read-string
                                                                           (slurp (io/resource "overrides.edn")))
                                                         :output-filename output-filename
                                                         :report?         false})]
        (when (seq without-license)
          (run! (comp (partial u/error "Missing License: %s") first)
                without-license))
        (u/announce "License information generated at %s" output-filename)))
    (u/step "Run `bun run generate-license-disclaimer`"
      (u/sh {:dir u/project-root-directory}
            "bun" "run" "generate-license-disclaimer"))))

(defn- build-uberjar!
  "Build the uberjar. If `basis` is passed, the sources were already compiled in the background (see
  [[start-background-compile!]]), so only package them."
  [edition basis opts]
  {:pre [(#{:oss :ee} edition)]}
  (u/delete-file-if-exists! uberjar/uberjar-filename)
  (u/step (format "Build uberjar with edition %s (profile=%s, drivers=%s)"
                  edition (name (:profile opts)) (name (:drivers-mode opts)))
    (if basis
      (uberjar/package! basis opts)
      (uberjar/uberjar (assoc opts :edition edition)))
    (u/assert-file-exists uberjar/uberjar-filename)
    (u/announce "Uberjar built successfully.")))

(defn- build-external-drivers! [edition]
  (let [plugins-out (u/filename u/project-root-directory "target" "uberjar" "plugins")
        aliases     (if (= edition :ee)
                      "-X:build:drivers:ee:build/drivers"
                      "-X:build:drivers:build/drivers")]
    (u/step (format "Build external driver plugin JARs into %s" plugins-out)
      (u/create-directory-unless-exists! plugins-out)
      (u/sh {:dir u/project-root-directory}
            "clojure" aliases
            ":edition" (pr-str edition)
            ":target-dir" (pr-str plugins-out)))))

(def ^:private all-steps
  "These build steps are run in order during the build process."
  (ordered-map/ordered-map
   :version          (fn [{:keys [edition version]}]
                       (version-properties/generate-version-properties-file! edition version))
   :translations     (fn [_]
                       (u/sh {:dir u/project-root-directory} "bin/i18n/build-translation-resources"))
   :frontend         (fn [{:keys [edition profile]}]
                       (build-frontend! edition profile))
   :licenses         (fn [{:keys [edition]}]
                       (build-licenses! edition))
   :external-drivers (fn [{:keys [edition]}]
                       (build-external-drivers! edition))
   :python           (fn [{:keys [edition]}]
                       (build.python/build-python-deps! edition))
   :uberjar          (fn [{:keys [edition basis profile drivers-mode]}]
                       (build-uberjar! edition basis {:profile profile, :drivers-mode drivers-mode}))))

(defn- github-actions? []
  (= (System/getenv "GITHUB_ACTIONS") "true"))

(defn- do-with-log-group
  "Run `thunk`, wrapping its output in a collapsible GitHub Actions log group named `title` when running on GitHub
  Actions. GitHub Actions doesn't support nested groups, so only use this for top-level build steps."
  [title thunk]
  (if-not (github-actions?)
    (thunk)
    ;; Workflow commands must start at the beginning of the line, so don't use `u/safe-println`, which indents.
    (do (locking println (println (str "::group::" title)))
        (try
          (thunk)
          (finally
            (locking println (println "::endgroup::")))))))

(defn- start-background-compile!
  "Start AOT-compiling `edition` on another thread, so it runs while the frontend builds. Its output is held back so
  it doesn't interleave with the output of the steps running meanwhile; [[await-background-compile!]] prints it.

  This process's output goes to an in-memory buffer. The compiler runs in a child JVM, so its output goes to files
  under `target/`; those survive if the job is killed before the output is printed."
  [edition opts]
  (let [buffer (java.io.StringWriter.)
        logs   (merge {:out-file (str u/project-root-directory "/target/compile.out.log")
                       :err-file (str u/project-root-directory "/target/compile.err.log")}
                      opts)]
    (io/make-parents (:out-file logs))
    {:buffer buffer
     :logs   logs
     :result (future
               (binding [*out* buffer]
                 (let [basis (uberjar/compile! edition logs)]
                   {:basis basis, :finished-at (System/nanoTime)})))}))

(defn- print-background-compile-output! [{:keys [buffer logs]}]
  (locking println
    (print (str buffer))
    (flush))
  (doseq [file  [(:out-file logs) (:err-file logs)]
          :when (.exists (io/file file))
          line  (str/split-lines (slurp file))]
    (u/safe-println line)))

(defn- await-background-compile!
  "Wait for the compile started by [[start-background-compile!]], print its output as one block, and return the basis
  to package. If the compile failed, print its output outside of a log group, so the error is visible, and rethrow."
  [{:keys [result] :as compile}]
  (let [waiting-since (System/nanoTime)
        outcome       (try
                        {:value @result}
                        (catch java.util.concurrent.ExecutionException e
                          {:error (or (.getCause e) e)}))
        ms            (fn [nanos] (long (/ nanos 1e6)))]
    (if-let [error (:error outcome)]
      (do (print-background-compile-output! compile)
          (throw error))
      (let [{:keys [basis finished-at]} (:value outcome)
            waited-ms                   (ms (- (System/nanoTime) waiting-since))]
        (do-with-log-group (if (pos? waited-ms)
                             (format "compile (ran in the background; uberjar waited %d ms for it)" waited-ms)
                             (format "compile (ran in the background; finished %d ms before uberjar needed it)"
                                     (ms (- waiting-since finished-at))))
                           #(print-background-compile-output! compile))
        basis))))

(defn- default-steps-for [profile drivers-mode]
  (case profile
    :sidecar (cond-> [:version :frontend :uberjar]
               (= drivers-mode :external) (conj :external-drivers))
    [:version :translations :frontend :licenses :python :uberjar]))

(defn build!
  "Programmatic entrypoint."
  ([]
   (build! nil))

  ([{:keys [version edition steps profile drivers-mode]
     :or   {edition      (edition-from-env-var)
            profile      (profile-from-env-var)
            drivers-mode (drivers-mode-from-env-var)}}]
   (let [profile      (u/parse-as-keyword profile)
         drivers-mode (u/parse-as-keyword drivers-mode)
         steps        (or steps (default-steps-for profile drivers-mode))
         version      (or version
                          (version-properties/current-snapshot-version edition))
         timer        (u/start-timer)
         ;; AOT compilation doesn't need the frontend, so it starts with the frontend step and `:uberjar` waits for it.
         ;; Not any earlier: `:translations` rewrites `resources/locales.clj`, which the compile reads while it looks for
         ;; namespaces, and a half-written file fails the build.
         ;; Not when interactive: a failing step prompts on stdin, and from the background thread that prompt would go
         ;; to the hidden buffer, so the build would hang waiting for an answer nobody can see. Set `INTERACTIVE=false`
         ;; to get the background compile locally.
         background-compile (when (and (not (u/interactive?))
                                       (every? (set (map u/parse-as-keyword steps)) [:frontend :uberjar]))
                              (delay (start-background-compile! edition {:profile profile, :drivers-mode drivers-mode})))]
     (u/step (format "Running build steps for %s version %s (profile=%s, drivers=%s): %s"
                     (case edition
                       :oss "Community (OSS) Edition"
                       :ee  "Enterprise Edition")
                     version
                     (name profile)
                     (name drivers-mode)
                     (str/join ", " (map name steps)))
       (doseq [step-name steps
               :let      [step-fn (or (get all-steps (u/parse-as-keyword step-name))
                                      (throw (ex-info (format "Invalid step: %s" step-name)
                                                      {:step        step-name
                                                       :valid-steps (keys all-steps)})))]]
         (let [step  (u/parse-as-keyword step-name)
               basis (case step
                       :frontend (do (some-> background-compile force) nil)
                       :uberjar  (some-> background-compile force await-background-compile!)
                       nil)]
           (do-with-log-group (name step-name)
                              #(step-fn {:version      version
                                         :edition      edition
                                         :profile      profile
                                         :drivers-mode drivers-mode
                                         :basis        basis})))
         (u/announce "Did %s in %d ms." step-name (u/since-ms timer)))
       (u/announce "All build steps finished.")))))

(defn build-cli
  "CLI entrypoint. This is just a slim wrapper around [[build!]] that exists with a nonzero status if an exception is
  thrown."
  [options]
  (u/exit-when-finished-nonzero-on-exception
    (build! options)))

(defn list-without-license
  "From the command line:

    clojure -X:build:build/list-without-license"
  [_options]
  (let [[classpath]               (u/sh {:dir    u/project-root-directory
                                         :quiet? true}
                                        "clojure" "-A:ee" "-Spath")
        classpath-entries         (license/jar-entries classpath)
        {:keys [without-license]} (license/process*
                                   {:classpath-entries classpath-entries
                                    :backfill          (edn/read-string
                                                        (slurp (io/resource "overrides.edn")))})]
    (if (seq without-license)
      (run! (comp (partial u/error "Missing License: %s") first)
            without-license)
      (u/announce "All dependencies have licenses"))
    (shutdown-agents)
    (System/exit (if (seq without-license) 1 0))))
