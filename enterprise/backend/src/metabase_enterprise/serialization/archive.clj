(ns metabase-enterprise.serialization.archive
  "Uploaded serialization archives: unpacked to a temporary directory, read, and deleted."
  (:require
   [clojure.java.io :as io]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.compress :as u.compress]
   [metabase.util.log :as log]
   [metabase.util.random :as u.random])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(def parent-dir "Dir for storing serialization API export-in-progress and archives."
  (let [f (io/file (System/getProperty "java.io.tmpdir") (str "serdesv2-" (u.random/random-name)))]
    (.mkdirs f)
    (.deleteOnExit f)
    (.getPath f)))

(defn- find-serialization-dir
  "Find an actual top-level dir with serialization data inside, instead of picking up various .DS_Store and similar
  things."
  ^File [^File parent]
  (let [check-dir (fn [^File f]
                    (and (.isDirectory f)
                         (some serialization/legal-top-level-paths (.list f))))]
    (if (check-dir parent)
      parent
      (->> (.listFiles parent)
           (u/seek check-dir)))))

(defn delete-dir!
  "Deletes the directory `dir` and everything in it, when it exists."
  [^File dir]
  (when (.exists dir)
    (run! io/delete-file (reverse (file-seq dir)))))

(def ^:private unpack-limits
  "The [[u.compress/untgz]] limits of an uploaded archive."
  {:max-entries            100000
   :max-uncompressed-bytes (* 1024 1024 1024)})

(defn unpack!
  "Unpacks the archive `file` into `dst` and returns the directory of serialization data in it, or throws a client
  error."
  ^File [file ^File dst]
  (let [cnt  (try (u.compress/untgz file dst unpack-limits)
                  (catch Exception e
                    (throw (ex-info (cond-> "Cannot unpack archive" (ex-message e) (str ": " (ex-message e)))
                                    {:status-code 422}
                                    e))))
        path (find-serialization-dir dst)]
    (when-not path
      (throw (ex-info "No source dir detected. Please make sure the serialization files are in the top level dir."
                      {:status-code 400
                       :dst         (.getPath dst)
                       :count       cnt
                       :files       (.listFiles dst)})))
    (log/infof "In total %s entries unpacked, source dir detected" cnt)
    path))

(defn client-error
  "`e` as a 422 when it is the read error or the schema error of an archive entity, else `e`."
  [e]
  (if (or (serialization/read-error? e) (serialization/schema-error? e))
    (ex-info (ex-message e) {:status-code 422} e)
    e))

(defn do-with-unpacked
  "What `f` returns for the directory of serialization data in the uploaded archive `file`, which it unpacks to
  a temporary directory that it deletes afterwards with the upload."
  [file f]
  (let [dst (io/file parent-dir (u.random/random-name))]
    (try
      (f (unpack! (:tempfile file) dst))
      (finally
        (delete-dir! dst)
        (io/delete-file (:tempfile file) true)))))
