(ns mage.docs-generate
  "Regenerates the docs that are built from source. See [[suites]]."
  (:refer-clojure :exclude [run!])
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [mage.shell :as shell]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private bb
  "`./bin/mage` installs `bin/bb` in its own checkout only, not in the `--dir` checkout."
  (str (fs/path u/project-root-directory "bin" "bb")))

;; .github/scripts/check-preresolve-aliases.sh reads the `clojure` alias out of this file.
;; CI runs this list from master on each target branch. A command that runs the target checkout's code must exist on
;; that branch; a command that runs this checkout's mage need not.
(def ^:private suites
  "Each suite and its command, in the order the bare `docs-generate` command runs them."
  [;; One JVM runs every Clojure generator, so Metabase's namespaces load once rather than once per document.
   ;; `:drivers` puts the driver modules on the classpath for the database feature support page.
   ["backend"         ["clojure" "-M:ee:drivers:doc" "all-documentation"]]
   ["usage-analytics" [bb "bin/generate-usage-analytics-docs.bb"]]
   ["embedding-sdk"   ["bun" "run" "embedding-sdk:docs:generate"]]
   ["embedding-eajs"  ["bun" "run" "embedding-eajs:docs:generate"]]
   ;; `--config` loads this checkout's mage.
   ["cli"             [bb "--config" (str (fs/path u/project-root-directory "bb.edn")) "-m" "mage.docs-cli"]]])

(def ^:private suite->command (into {} suites))

(def suite-names
  "Every suite name, in the order the bare `docs-generate` command runs them."
  (mapv first suites))

(defn- run-suite!
  "Run one suite and return its exit code.
  A command that cannot be started, or that `sh` times out, counts as a failure rather than aborting the run."
  [sh suite]
  (println "Generating" suite "docs")
  (let [exit (try
               (:exit (apply sh (suite->command suite)))
               (catch Exception e
                 (println "Could not generate" suite "docs --" (ex-message e))
                 1))]
    (when (zero? exit)
      (println "Generated" suite "docs"))
    exit))

(defn run-suites!
  "Run every suite in `names`, in order, with `sh`, a [[mage.shell/sh*]]-compatible function, and return the names of
  the suites that failed. A failing suite does not stop the others."
  [sh names]
  (let [failed (into [] (remove #(zero? (run-suite! sh %))) names)]
    (when (seq failed)
      (println "Failed:" (str/join ", " failed)))
    failed))

(defn- suites-to-run
  "`suite` alone, or every suite when `suite` is nil, without the suites in `skip`.
  Throws when `skip` names an unknown suite, so a typo doesn't generate docs the caller meant to leave out."
  [suite skip]
  (when-let [unknown (seq (remove suite->command skip))]
    (throw (ex-info (str "Unknown suite to skip: " (str/join ", " unknown)) {:babashka/exit 1})))
  (remove (set skip) (if suite [suite] suite-names)))

(defn run!
  "Generate the docs for `suite`, or for every suite when `suite` is nil, leaving out the suites in `skip`.
  The suites run in the checkout at `dir`, or in this checkout when `dir` is nil.
  Exits nonzero when any suite fails."
  [suite {:keys [dir skip]}]
  (let [sh (if dir
             (partial shell/sh* {:dir dir})
             shell/sh*)]
    (when (seq (run-suites! sh (suites-to-run suite skip)))
      (u/exit 1))))
