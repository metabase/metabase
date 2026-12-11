(ns mage.docs-generate
  "Regenerates the docs that are built from source. See [[suites]]."
  (:refer-clojure :exclude [run!])
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [mage.docs-cli :as docs-cli]
   [mage.shell :as shell]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private bb
  "`./bin/mage` installs `bin/bb` in its own checkout only, not in the `--dir` checkout."
  (str (fs/path u/project-root-directory "bin" "bb")))

;; .github/scripts/check-preresolve-aliases.sh reads the `clojure` alias out of this file.
;; CI runs this list from master on each target branch, so every target branch needs each command.
(def ^:private suites
  "Each suite and its command, in the order the bare `docs-generate` command runs them.
  A command is a vector of arguments, or a function that takes `sh` and returns an exit code."
  [;; One JVM runs every Clojure generator, so Metabase's namespaces load once rather than once per document.
   ;; `:drivers` puts the driver modules on the classpath for the database feature support page.
   ["backend"         ["clojure" "-M:ee:drivers:doc" "all-documentation"]]
   ["usage-analytics" [bb "bin/generate-usage-analytics-docs.bb"]]
   ["embedding-sdk"   ["bun" "run" "embedding-sdk:docs:generate"]]
   ["embedding-eajs"  ["bun" "run" "embedding-eajs:docs:generate"]]
   ;; A function in mage, so a target branch needs no change to get the CLI docs.
   ["cli"             #'docs-cli/copy!]])

(def ^:private suite->command (into {} suites))

(def suite-names
  "Every suite name, in the order the bare `docs-generate` command runs them."
  (mapv first suites))

(defn- run-suite!
  "Run one suite with its command from `commands` and return its exit code.
  A command that cannot be started, or that `sh` times out, counts as a failure rather than aborting the run."
  [sh commands suite]
  (println "Generating" suite "docs")
  (let [command (commands suite)
        exit    (try
                  (if (vector? command)
                    (:exit (apply sh command))
                    (command sh))
                  (catch Exception e
                    (println "Could not generate" suite "docs --" (ex-message e))
                    1))]
    (when (zero? exit)
      (println "Generated" suite "docs"))
    exit))

(defn run-suites!
  "Run every suite in `names`, in order, with `sh`, a [[mage.shell/sh*]]-compatible function, and return the names of
  the suites that failed. A failing suite does not stop the others.
  `commands` maps each suite to its command, and defaults to the commands in [[suites]]."
  ([sh names]
   (run-suites! sh suite->command names))
  ([sh commands names]
   (let [failed (into [] (remove #(zero? (run-suite! sh commands %))) names)]
     (when (seq failed)
       (println "Failed:" (str/join ", " failed)))
     failed)))

(defn run!
  "Generate the docs for `suite`, or for every suite when `suite` is nil.
  The suites run in the checkout at `dir`, or in this checkout when `dir` is nil.
  Exits nonzero when any suite fails."
  [suite {:keys [dir]}]
  (let [sh (if dir
             (partial shell/sh* {:dir dir})
             shell/sh*)]
    (when (seq (run-suites! sh (if suite [suite] suite-names)))
      (u/exit 1))))
