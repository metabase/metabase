(ns metabase-enterprise.remote-sync.protocol.folder
  "A repository that is the folder on the disk of the server at the file URL in `git-sync-url`, read as it is at each
  call: the files under the top-level folders of an export, except hidden ones and symbolic links. It has no branches:
  the version of any branch is the version of the files of the folder, and nothing is written to it. Like the index of
  git, it keeps the blob id of a file for up to an hour by the file's path and [[stat-attributes]], unless the file
  changed less than [[racy-ms]] ago."
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.global-system.system :as system]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)
   (java.nio.file FileSystems FileVisitOption Files LinkOption Path Paths)
   (java.nio.file.attribute FileTime)))

(set! *warn-on-reflection* true)

(def ^:private no-follow
  ^"[Ljava.nio.file.LinkOption;" (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- folder-path
  "The real path of the folder at the `file:///` URL `url`, or nil when `url` is no such URL or the folder doesn't
  exist."
  ^Path [url]
  (when (and (string? url) (str/starts-with? url "file:///"))
    (when-let [path (try
                      (Paths/get (URI. url))
                      (catch URISyntaxException _ nil)
                      (catch IllegalArgumentException _ nil))]
      (when (Files/isDirectory path (make-array LinkOption 0))
        (.toRealPath path (make-array LinkOption 0))))))

(defn- hidden-path?
  "Whether a name in `path`, relative to the folder, starts with a dot."
  [^Path path]
  (boolean (some #(str/starts-with? (str %) ".") path)))

(defn- folder-files
  "Each file under the folder `dir` of the folder `root`, except hidden ones and symbolic links, as `[path file]`,
  where `path` is relative to `root`."
  [^Path root ^Path dir]
  (with-open [paths (Files/walk dir (make-array FileVisitOption 0))]
    (into []
          (comp (filter #(Files/isRegularFile % no-follow))
                (keep (fn [^Path file]
                        (let [path (.relativize root file)]
                          (when-not (hidden-path? path)
                            [(str/join "/" path) file])))))
          (iterator-seq (.iterator paths)))))

(defn- files
  "The files under the top-level folders of an export in the folder `root`, by path relative to `root`."
  [^Path root]
  (into (sorted-map)
        (comp (map #(.resolve root ^String %))
              (filter #(Files/isDirectory % no-follow))
              (mapcat #(folder-files root %)))
        serialization/legal-top-level-paths))

(defn- read-file
  "The content of `file`, read as UTF-8."
  ^String [^Path file]
  (String. (Files/readAllBytes file) StandardCharsets/UTF_8))

(def ^:private ^String stat-attributes
  "The attributes that the blob id of a file is kept by, as the index of git keeps them: its size, its modification and
  change times, and its file key, which is its device and inode; Windows gives no change time and no file key."
  (if (contains? (.supportedFileAttributeViews (FileSystems/getDefault)) "unix")
    "unix:size,lastModifiedTime,ctime,fileKey"
    "basic:size,lastModifiedTime,fileKey"))

(def ^:private racy-ms
  "How long a file must stay unchanged before its blob id is kept: within that time of a change, the file can change
  again and keep the same [[stat-attributes]]."
  2000)

(defn- blob-id-cache
  "A function of a file and its [[stat-attributes]] that returns the file's blob id, kept for up to an hour by the two."
  []
  (memoize/ttl (fn [^Path file _stat] (serialization/blob-id (read-file file)))
               :ttl/threshold (u/hours->ms 1)))

(def ^:private kept-blob-ids
  "The handle of the global system's blob-id cache, made by [[blob-id-cache]]."
  (system/mutable-component-handle ::kept-blob-ids blob-id-cache))

(defn- blob-id
  "The blob id of `file`: the kept one while its [[stat-attributes]] don't change, unless its modification or change
  time is less than [[racy-ms]] ago."
  [^Path file]
  (let [stat    (Files/readAttributes file stat-attributes no-follow)
        changed (max (.toMillis ^FileTime (get stat "lastModifiedTime"))
                     (or (some-> ^FileTime (get stat "ctime") .toMillis) 0))]
    (if (< (u/now-epoch-ms) (+ changed racy-ms))
      (serialization/blob-id (read-file file))
      (@kept-blob-ids file stat))))

(defn- current-ids
  "The blob id of each file of the folder `root`, by path in path order."
  [^Path root]
  (into (sorted-map) (map (fn [[path file]] [path (blob-id file)])) (files root)))

(defn- version-of
  "The version of the files whose blob ids by path are `ids`."
  [ids]
  (serialization/blob-id (pr-str ids)))

(defn- changed-error
  "The error of a read of a version of the folder that its files no longer have."
  []
  (ex-info (tru "The folder changed while Metabase read it. Try again.") {}))

(defn- url-error
  "The error for the URL `url` when no folder on the server is at it."
  [url]
  (ex-info (cond
             (str/blank? url)                  (tru "Git integration isn''t set up.")
             (str/starts-with? url "file:///") (tru "There is no folder on the server at {0}." url)
             :else (tru "{0} doesn''t start with file:///. Use the file URL of a folder, such as file:///srv/metabase."
                        url))
           {:url url}))

(defn- read-only-error
  "The error of a write to a folder."
  []
  (ex-info (tru "Git integration can read a folder but can''t write to it.") {}))

(defn- saved-settings
  "The saved settings of the folder: its `:git-sync-url`."
  []
  {:git-sync-url (setting/get :git-sync-url)})

(defn- folder-root
  "The real path of the folder at the saved `git-sync-url`, or at the `:git-sync-url` of `settings`, settings not saved
  yet. Throws when there is no folder there."
  (^Path []
   (folder-root (saved-settings)))
  (^Path [settings]
   (let [url (:git-sync-url settings)]
     (or (folder-path url) (throw (url-error url))))))

(defrecord FolderRepository []
  java.io.Closeable
  (close [_]
    nil)

  protocol/Repository
  (has-version? [_ version]
    (= version (version-of (current-ids (folder-root)))))

  (file-ids [_ version]
    (let [ids (current-ids (folder-root))]
      (if (= version (version-of ids))
        ids
        (throw (changed-error)))))

  (read-blobs [_ ids]
    (if (empty? ids)
      {}
      (let [root  (folder-root)
            paths (into {} (map (fn [[path id]] [id path])) (current-ids root))]
        (into {}
              (comp (distinct)
                    (map (fn [id]
                           (let [content (when-let [^String path (get paths id)]
                                           (read-file (.resolve root path)))]
                             (if (and content (= id (serialization/blob-id content)))
                               [id content]
                               (do (memoize/memo-clear! @kept-blob-ids)
                                   (throw (changed-error))))))))
              ids))))

  (fetch! [_]
    nil)

  (branches [_]
    (folder-root)
    [])

  (default-branch [this]
    (protocol/default-branch this (saved-settings)))

  (default-branch [_ settings]
    (folder-root settings)
    nil)

  (version [_ _branch]
    (version-of (current-ids (folder-root))))

  (commit! [_ _branch _parent _changes _message]
    (throw (read-only-error)))

  (create-branch! [_ _branch _version]
    (throw (read-only-error)))

  (check-connection [this]
    (protocol/check-connection this (saved-settings)))

  (check-connection [_ settings]
    (folder-root settings)
    nil)

  (writable? [_]
    false)

  (keeps-history? [_]
    false))

(defn repository
  "The repository of the folder at the file URL in the saved `git-sync-url`. Creating the repository reads nothing;
  each call that reads the folder finds it then, and throws when there is no folder. The caller must close the
  repository."
  ^java.io.Closeable []
  (->FolderRepository))
