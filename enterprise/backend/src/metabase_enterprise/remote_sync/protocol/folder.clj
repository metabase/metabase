(ns metabase-enterprise.remote-sync.protocol.folder
  "A repository that is the folder on the disk of the server at the file URL in `git-sync-url`, read as it is at each
  call: the files under the top-level folders of an export that git would see, except hidden ones. It has no branches:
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
   (java.nio.file FileSystems Files LinkOption OpenOption Path Paths)
   (java.nio.file.attribute FileTime)
   (java.util Collection)
   (org.eclipse.jgit.lib Config FileMode ObjectReader Repository)
   (org.eclipse.jgit.storage.file FileRepositoryBuilder)
   (org.eclipse.jgit.treewalk FileTreeIterator FileTreeIterator$NoGitlinksStrategy TreeWalk WorkingTreeIterator
                              WorkingTreeOptions)
   (org.eclipse.jgit.treewalk.filter AndTreeFilter NotIgnoredFilter PathFilterGroup TreeFilter)
   (org.eclipse.jgit.util FS)))

(set! *warn-on-reflection* true)

(def ^:private ^"[Ljava.nio.file.LinkOption;" no-follow-link-option
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private ^"[Ljava.nio.file.OpenOption;" no-follow-file-option
  (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))

(defn- folder-path
  "The real path of the folder at the `file:///` URL `url`, or nil when `url` is no such URL or the folder doesn't
  exist."
  ^Path [url]
  (when (and (string? url) (str/starts-with? url "file:///"))
    (when-let [^Path path (try
                            (Paths/get (URI. url))
                            (catch URISyntaxException _ nil)
                            (catch IllegalArgumentException _ nil))]
      (when (Files/isDirectory path (make-array LinkOption 0))
        (.toRealPath path (make-array LinkOption 0))))))

(defn- not-hidden
  "The tree filter that leaves out each file and folder, `depth` folders or more below the top of the tree, whose name
  starts with a dot."
  [depth]
  (proxy [TreeFilter] []
    (include [^TreeWalk walk]
      (or (< (.getDepth walk) depth)
          (not (str/starts-with? (.getNameString walk) "."))))
    (shouldBeRecursive []
      false)
    (clone []
      this)))

(defn- tree-files
  "The regular files under the top-level folders of an export in the folder `root`, by path relative to `root`, that
  `iterator` finds in its working tree, where `root` is under the folders named `prefix`: without the files and folders
  that git ignores, `.git` folders and symbolic links, and, unlike git, without hidden files."
  [^Path root ^WorkingTreeIterator iterator prefix]
  (let [^ObjectReader no-reader nil
        base                    (str/join (map #(str % "/") prefix))]
    (with-open [walk (TreeWalk. no-reader)]
      (.addTree walk iterator)
      (.setRecursive walk true)
      (.setFilter walk (AndTreeFilter/create ^"[Lorg.eclipse.jgit.treewalk.filter.TreeFilter;"
                        (into-array TreeFilter [(PathFilterGroup/createFromStrings
                                                 ^Collection (map #(str base %) serialization/legal-top-level-paths))
                                                (not-hidden (count prefix))
                                                (NotIgnoredFilter. 0)])))
      (loop [files (sorted-map)]
        (if (.next walk)
          (recur (cond-> files
                   (= FileMode/TYPE_FILE (bit-and (.getRawMode walk 0) FileMode/TYPE_MASK))
                   (assoc (subs (.getPathString walk) (count base))
                          (.resolve root (subs (.getPathString walk) (count base))))))
          files)))))

(defn- files
  "The regular files under the top-level folders of an export in the folder `root`, by path relative to `root`, as git
  sees them in the working tree of the git repository that holds `root`, or in `root` alone when none does (see
  [[tree-files]]). A folder that is a git working tree of its own under `root` is read as a plain folder."
  [^Path root]
  (let [builder (.findGitDir (FileRepositoryBuilder.) (.toFile root))]
    (if (.getGitDir builder)
      (with-open [^Repository repo (.build builder)]
        (let [top (.toRealPath (.toPath (.getWorkTree repo)) (make-array LinkOption 0))]
          (tree-files root
                      (FileTreeIterator. repo FileTreeIterator$NoGitlinksStrategy/INSTANCE)
                      (if (= top root) [] (map str (.relativize top root))))))
      (tree-files root
                  (FileTreeIterator. (.toFile root) FS/DETECTED (.get (Config.) WorkingTreeOptions/KEY)
                                     FileTreeIterator$NoGitlinksStrategy/INSTANCE)
                  []))))

(defn- read-bytes
  "The content of `file`, which isn't read through a symbolic link."
  ^bytes [^Path file]
  (with-open [in (Files/newInputStream file no-follow-file-option)]
    (.readAllBytes in)))

(defn- content-id
  "The blob id of `file` of `size` bytes, read as a stream, and not through a symbolic link."
  [^Path file size]
  (with-open [in (Files/newInputStream file no-follow-file-option)]
    (serialization/blob-id in size)))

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
  (memoize/ttl (fn [^Path file stat] (content-id file (get stat "size")))
               :ttl/threshold (u/hours->ms 1)))

(def ^:private kept-blob-ids
  "The handle of the global system's blob-id cache, made by [[blob-id-cache]]."
  (system/mutable-component-handle ::kept-blob-ids blob-id-cache))

(defn- blob-id
  "The blob id of `file`: the kept one while its [[stat-attributes]] don't change, unless its modification or change
  time is less than [[racy-ms]] ago."
  [^Path file]
  (let [stat    (Files/readAttributes file stat-attributes no-follow-link-option)
        changed (max (.toMillis ^FileTime (get stat "lastModifiedTime"))
                     (or (some-> ^FileTime (get stat "ctime") .toMillis) 0))]
    (if (< (u/now-epoch-ms) (+ changed racy-ms))
      (content-id file (get stat "size"))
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
  "The real path of the folder at the `:git-sync-url` of `settings`. Throws when there is no folder there."
  ^Path [settings]
  (let [url (:git-sync-url settings)]
    (or (folder-path url) (throw (url-error url)))))

(defrecord FolderRepository [settings root]
  java.io.Closeable
  (close [_]
    nil)

  protocol/Repository
  (has-version? [_ version]
    (= version (version-of (current-ids @root))))

  (file-ids [_ version]
    (let [ids (current-ids @root)]
      (if (= version (version-of ids))
        ids
        (throw (changed-error)))))

  (read-blobs [_ ids]
    (if (empty? ids)
      {}
      (let [^Path dir @root
            paths     (into {} (map (fn [[path id]] [id path])) (current-ids dir))]
        (into {}
              (comp (distinct)
                    (map (fn [id]
                           (let [content (when-let [^String path (get paths id)]
                                           (read-bytes (.resolve dir path)))]
                             (if (and content (= id (serialization/blob-id content)))
                               [id (String. ^bytes content StandardCharsets/UTF_8)]
                               (do (memoize/memo-clear! @kept-blob-ids)
                                   (throw (changed-error))))))))
              ids))))

  (fetch! [_]
    nil)

  (branches [_]
    @root
    [])

  (default-branch [this]
    (protocol/default-branch this settings))

  (default-branch [_ settings]
    (folder-root settings)
    nil)

  (version [_ _branch]
    (version-of (current-ids @root)))

  (commit! [_ _branch _parent _changes _message]
    (throw (read-only-error)))

  (create-branch! [_ _branch _version]
    (throw (read-only-error)))

  (check-connection [this]
    (protocol/check-connection this settings))

  (check-connection [_ settings]
    (folder-root settings)
    nil)

  (writable? [_]
    false)

  (keeps-history? [_]
    false))

(defn repository
  "The repository of the folder at the file URL in the `git-sync-url` saved when it is created. Creating the repository
  reads nothing on the disk; the first call that reads the folder finds it, and every call throws when there is no
  folder. The caller must close the repository."
  ^java.io.Closeable []
  (let [settings (saved-settings)]
    (->FolderRepository settings (delay (folder-root settings)))))
