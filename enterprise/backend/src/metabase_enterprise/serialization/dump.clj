(ns metabase-enterprise.serialization.dump
  "Serialize entities into a directory structure of YAMLs."
  (:require
   [clojure.java.io :as io]
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(defn spit-file!
  "Writes the string `content` to filename and creates parent directories if necessary."
  [filename content]
  (io/make-parents filename)
  (try
    (spit filename content)
    (catch Exception e
      (if-not (.canWrite (.getParentFile (io/file filename)))
        (throw (ex-info (format "Destination path is not writeable: %s" filename) {:filename filename}))
        (throw e)))))

(defn spit-yaml!
  "Writes obj to filename and creates parent directories if necessary.

  Writes (even nested) yaml keys in a deterministic fashion."
  [filename obj]
  (spit-file! filename (serialization/yaml-content obj)))
