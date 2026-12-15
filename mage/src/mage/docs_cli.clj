(ns mage.docs-cli
  "Copies the Metabase CLI's command reference out of its npm package into the docs.
  The metabase-cli repo generates the pages, and each CLI release ships them in its package's `dist/docs/`."
  (:require
   [babashka.fs :as fs]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private package-env-var
  "The env var that names the package to copy the reference from, as `npm pack` takes it."
  "CLI_DOCS_PACKAGE")

(def ^:private default-package "@metabase/cli@latest")

(def target-dir
  "Where the reference goes, from the root of the checkout."
  "docs/cli")

;; `npm pack` puts a package's files under `package/` in its tarball.
(def ^:private package-docs-dir "package/dist/docs")

;; A package without this page has no reference the site can serve, so its layout or name is not what this expects.
(def ^:private landing-page "start.md")

(defn- package-name
  "The package to copy from: `value`, the env var's, or [[default-package]] when that is unset or blank."
  [value]
  (or (not-empty value) default-package))

(defn- run-each!
  "Run each command with `sh` until one fails, and return the exit code of the last one run."
  [sh commands]
  (reduce (fn [_ command]
            (let [exit (:exit (apply sh command))]
              (if (zero? exit) 0 (reduced exit))))
          0
          commands))

(defn- unpack!
  "Download `package` into `tmp` and unpack it there. Returns the exit code."
  [sh package tmp]
  (let [exit (:exit (sh "npm" "pack" package "--silent" "--pack-destination" tmp))
        tarball (first (fs/glob tmp "*.tgz"))]
    (cond
      (pos? exit) exit
      (nil? tarball) (do (println "npm pack wrote no tarball for" package) 1)
      :else (:exit (sh "tar" "-xzf" (str tarball) "-C" tmp)))))

(defn copy!
  "Replace the docs in [[target-dir]] with the reference in the CLI's npm package, and return the exit code.
  `sh`, a [[mage.shell/sh*]]-compatible function, runs each command in the checkout to change.
  A package with no reference fails and leaves the docs as they are."
  [sh]
  (fs/with-temp-dir [tmp-path {}]
    (let [package (package-name (u/env package-env-var (constantly nil)))
          tmp     (str tmp-path)
          docs    (str (fs/path tmp package-docs-dir))
          exit    (unpack! sh package tmp)]
      (cond
        (pos? exit)
        exit

        (not (fs/exists? (fs/path docs landing-page)))
        (do (println "Error:" package "has no" (str package-docs-dir "/" landing-page) "-- leaving" target-dir "as it is")
            1)

        :else
        (run-each! sh [["rm" "-rf" target-dir]
                       ["mkdir" "-p" (str (fs/parent target-dir))]
                       ["cp" "-R" docs target-dir]])))))
