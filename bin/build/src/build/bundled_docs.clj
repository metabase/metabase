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

(defn jar-files
  "`[path file]` for each Markdown file of `docs/`, with `path` under [[jar-dir]], for the `:extra-files` of the
  uberjar. Empty for any edition other than `:ee`, because only the EE doctor reads the docs."
  [edition]
  (when (= :ee edition)
    (let [root  (.toPath (io/file source-dir))
          files (for [path (u/find-files source-dir #(str/ends-with? % ".md"))
                      :let [file (io/file path)]]
                  [(str jar-dir "/" (str/replace (str (.relativize root (.toPath file))) \\ \/))
                   file])]
      (u/announce "Adding %d doc pages to the uberjar" (count files))
      files)))
