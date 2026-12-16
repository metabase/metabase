(ns mage.docs-cli
  "Copies the Metabase CLI's command reference out of its npm package into the docs.
  The metabase-cli repo generates the pages, and each CLI release ships them in its package's `dist/docs/`."
  (:require
   [babashka.fs :as fs]
   [mage.shell :as shell]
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

(defn copy!
  "Replace the docs in [[target-dir]], in the checkout at `dir`, with the reference in the npm package `package`.
  `sh`, a [[mage.shell/sh]]-compatible function, runs each command.
  Throws, and leaves the docs as they are, when the download fails or the package has no reference."
  [sh dir package]
  (fs/with-temp-dir [tmp {}]
    (let [docs   (fs/path tmp package-docs-dir)
          target (fs/path dir target-dir)]
      (sh {:dir dir} "npm" "pack" package "--silent" "--pack-destination" (str tmp))
      (sh {:dir dir} "tar" "-xzf" (str (first (fs/glob tmp "*.tgz"))) "-C" (str tmp))
      (when-not (fs/exists? (fs/path docs landing-page))
        (throw (ex-info (str package " has no " package-docs-dir "/" landing-page) {:package package})))
      (fs/delete-tree target)
      (fs/copy-tree docs target))))

(defn -main
  "Copy the reference into the checkout in the current directory."
  []
  (copy! shell/sh (str (fs/cwd)) (package-name (u/env package-env-var (constantly nil)))))
