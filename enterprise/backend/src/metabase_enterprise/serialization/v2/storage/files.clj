(ns metabase-enterprise.serialization.v2.storage.files
  "Filesystem storage backend — writes YAML files to a directory tree."
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.serialization.dump :refer [spit-file! spit-yaml!]]
   [metabase-enterprise.serialization.v2.protocols :as protocols]
   [metabase.serialization.core :as serialization]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defn file-writer
  "Create a filesystem storage backend rooted at `root-dir`."
  [root-dir]
  (reify protocols/ExportWriter
    (store-entities! [_ batch]
      (doseq [[resolved entity] batch]
        (log/info "Storing" {:path (serialization/log-str entity)
                             :file (serialization/yaml-file-path resolved)})
        (doseq [[path content] (serialization/entity-files resolved entity)]
          (spit-file! (io/file root-dir path) content))))

    (store-settings! [_ settings]
      (when (seq settings)
        (let [as-map (into (sorted-map)
                           (for [{:keys [key value]} settings]
                             [(keyword key) value]))]
          (spit-yaml! (io/file root-dir "settings.yaml") as-map))))

    (store-log! [_ _content]
      nil)

    (finish! [_]
      nil)))
