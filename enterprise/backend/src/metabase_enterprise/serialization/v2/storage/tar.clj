(ns metabase-enterprise.serialization.v2.storage.tar
  "Streaming tar.gz storage backend — writes entries directly to a TarArchiveOutputStream."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.serialization.v2.protocols :as protocols]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   [java.io OutputStream]
   [org.apache.commons.compress.archivers.tar TarArchiveEntry TarArchiveOutputStream]
   [org.apache.commons.compress.compressors.gzip GzipCompressorOutputStream GzipParameters]))

(set! *warn-on-reflection* true)

(defn- put-entry!
  "Write a single entry to a TarArchiveOutputStream."
  [^TarArchiveOutputStream tar-out ^String entry-path ^bytes content]
  (let [entry (doto (TarArchiveEntry. entry-path)
                (.setSize (alength content)))]
    (.putArchiveEntry tar-out entry)
    (.write tar-out content)
    (.closeArchiveEntry tar-out)))

(defn tar-writer
  "Create a streaming tar.gz storage backend writing to `output`."
  [^OutputStream output ^String dirname]
  (let [gzip (GzipCompressorOutputStream. output (doto (GzipParameters.)
                                                   (.setModificationTime (u/now-epoch-ms))))
        tar  (TarArchiveOutputStream. gzip 512 "UTF-8")]
    (.setLongFileMode tar TarArchiveOutputStream/LONGFILE_POSIX)
    (.setBigNumberMode tar TarArchiveOutputStream/BIGNUMBER_POSIX)
    (reify protocols/ExportWriter
      (store-entities! [_ batch]
        (doseq [[resolved entity] batch
                :let [path    (str dirname "/" (serialization/yaml-file-path resolved))
                      content (.getBytes ^String (serialization/entity-yaml entity) "UTF-8")]]
          (log/trace "Storing" {:path (serialization/log-str entity)})
          (put-entry! tar path content)
          (doseq [[segments ^String resource] (serialization/resource-files resolved entity)]
            (put-entry! tar (str dirname "/" (str/join "/" segments)) (.getBytes resource "UTF-8")))))

      (store-settings! [_ settings]
        (when (seq settings)
          (let [as-map  (into (sorted-map)
                              (for [{:keys [key value]} settings]
                                [(keyword key) value]))
                content (.getBytes ^String (serialization/yaml-content as-map) "UTF-8")]
            (put-entry! tar (str dirname "/settings.yaml") content))))

      (store-log! [_ content]
        (put-entry! tar (str dirname "/export.log") content))

      (finish! [_]
        (.finish tar)
        (.finish gzip)))))
