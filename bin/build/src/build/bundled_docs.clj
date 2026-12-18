(ns build.bundled-docs
  "The Metabase docs that go into the EE uberjar, for the doctor's `search_docs` and `read_doc` tools. The bundle holds
  the docs of the commit that the jar is built from."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabuild-common.core :as u]))

(set! *warn-on-reflection* true)

(def ^:private source-dir (u/filename u/project-root-directory "docs"))

(def ^:private jar-dir
  "The folder of the docs in the uberjar. The doctor reads it as the resource `bundled-docs`."
  "bundled-docs")

(defn- doc-file?
  "True for a Markdown file of the docs, by its path from the docs root. The `node_modules` folders that a script of
  the docs leaves (`bin/embedding-sdk/type-check-embedding-sdk-docs-snippets.sh`) are not docs."
  [path]
  (and (str/ends-with? path ".md")
       (not (re-find #"(^|/)node_modules/" path))))

(defn jar-files
  "`[path file]` for each Markdown file of `docs/`, with `path` under [[jar-dir]], for the `:extra-files` of the
  uberjar. Empty for any edition other than `:ee`."
  [edition]
  (when (= :ee edition)
    (let [files (for [[path file] (u/relative-files (io/file source-dir) doc-file?)]
                  [(str jar-dir "/" path) file])]
      (u/announce "Adding %d doc pages to the uberjar" (count files))
      files)))
