(ns metabase-enterprise.remote-sync.protocol.folder
  "A repository that is a folder on the disk of the server, read as git would commit it: the files under the top-level
  folders of an export that its `.gitignore` files don't ignore. A fetch takes a snapshot of the folder into a git
  repository in a temporary directory, whose index keeps the size and modification time of each file, so that it reads
  only the files that changed since the last snapshot. A snapshot is a commit with no parent and a fixed author, date
  and message, so that the same files have the same version on every server. The repository has no branches: a read
  of any branch reads the folder, and nothing is written to it."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.util :as protocol.util]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log])
  (:import
   (java.net URI URISyntaxException)
   (java.nio.file Files LinkOption Path Paths)
   (java.util Date TimeZone)
   (org.eclipse.jgit.api AddCommand Git RmCommand Status StatusCommand)
   (org.eclipse.jgit.dircache DirCache)
   (org.eclipse.jgit.errors LockFailedException)
   (org.eclipse.jgit.lib CommitBuilder PersonIdent Repository)
   (org.eclipse.jgit.storage.file FileRepositoryBuilder)))

(set! *warn-on-reflection* true)

(def ^:private no-follow
  ^"[Ljava.nio.file.LinkOption;" (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- folder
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

(def ^:private snapshot-lock
  "The monitor that a snapshot holds, so that no two snapshots in this process write the index of one repository at
  once."
  (Object.))

(def ^:private author
  "The author and committer of every snapshot, with a fixed date."
  (PersonIdent. "Metabase" "folder@metabase.com" (Date. 0) (TimeZone/getTimeZone "UTC")))

(defn- open
  "The git repository, in a temporary directory of its own, whose work tree is the folder `root`, created when missing."
  ^Repository [^Path root]
  (let [dir  (io/file (System/getProperty "java.io.tmpdir") "metabase-folder-1"
                      (codecs/bytes->hex (buddy-hash/sha1 (str root))))
        repo (.build (doto (FileRepositoryBuilder.) (.setGitDir dir) (.setWorkTree (.toFile root))))]
    (when-not (.exists (io/file dir "config"))
      (.create repo false))
    repo))

(defn- status
  "What changed under the top-level folders of an export in the work tree of `repo` since its index last recorded it."
  ^Status [^Repository repo]
  (.call ^StatusCommand (reduce (fn [^StatusCommand command ^String path] (.addPath command path))
                                (.status (Git/wrap repo))
                                (sort serialization/legal-top-level-paths))))

(defn- unreadable-error
  "The error for the file or folder `path` of the folder, which the server can't read."
  [path]
  (ex-info (tru "The server can''t read {0} in the folder." (str path)) {:path (str path)}))

(defn- work-tree-path
  "The path of the file at `path` of the work tree of `repo`."
  ^Path [^Repository repo ^String path]
  (.toPath (io/file (.getWorkTree repo) path)))

(defn- check-readable
  "Throws unless the server can read each of the `changed` regular files of the work tree of `repo`, and knows that each
  of the `gone` ones doesn't exist, which it doesn't for a file in a folder that it can't read."
  [^Repository repo changed gone]
  (doseq [path changed]
    (let [file (work-tree-path repo path)]
      (when (and (Files/isRegularFile file no-follow) (not (Files/isReadable file)))
        (throw (unreadable-error path)))))
  (doseq [path gone]
    (when-not (Files/notExists (work-tree-path repo path) no-follow)
      (throw (unreadable-error path)))))

(defn- update-index!
  "Records in the index of `repo` the files of `status` that changed or appeared, and drops those that went away."
  [^Repository repo ^Status status]
  (let [git     (Git/wrap repo)
        changed (concat (.getModified status) (.getUntracked status))
        gone    (.getMissing status)]
    (check-readable repo changed gone)
    (when (seq changed)
      (.call ^AddCommand (reduce (fn [^AddCommand command ^String path] (.addFilepattern command path))
                                 (.add git)
                                 changed)))
    (when (seq gone)
      (.call ^RmCommand (reduce (fn [^RmCommand command ^String path] (.addFilepattern command path))
                                (.setCached (.rm git) true)
                                gone)))))

(defn- cause
  "The first exception of the cause chain of `e` that is an instance of `class`."
  [class ^Throwable e]
  (some #(when (instance? class %) %) (take-while some? (iterate #(.getCause ^Throwable %) e))))

(defn- update-index-once-unlocked!
  "Runs [[update-index!]], once more after removing the lock of the index of `repo` when the lock was held: no snapshot
  in this process holds it, as each holds [[snapshot-lock]], so another process or one that stopped part way left it."
  [^Repository repo ^Status status]
  (try
    (update-index! repo status)
    (catch Exception e
      (if (cause LockFailedException e)
        (do (log/warn "Removing the lock of the index of the snapshots of a folder")
            (io/delete-file (io/file (.getDirectory repo) "index.lock") true)
            (update-index! repo status))
        (throw e)))))

(defn- commit-index!
  "The version of the files that the index of `repo` records: the id of a commit of them with no parent and the
  [[author]]."
  [^Repository repo]
  (with-open [inserter (.newObjectInserter repo)]
    (let [commit (.insert inserter (doto (CommitBuilder.)
                                     (.setTreeId (.writeTree (DirCache/read repo) inserter))
                                     (.setAuthor author)
                                     (.setCommitter author)
                                     (.setMessage "Snapshot of the folder")))]
      (.flush inserter)
      (.name commit))))

(defn- snapshot!
  "Takes a snapshot of the work tree of `repo` into `repo`, reading only the files that changed since the last one,
  and returns its version."
  [^Repository repo]
  (locking snapshot-lock
    (let [status (status repo)]
      (when (some seq [(.getModified status) (.getUntracked status) (.getMissing status)])
        (update-index-once-unlocked! repo status)))
    (commit-index! repo)))

(defn- read-only
  "The error of a write to a folder."
  []
  (ex-info (tru "Git integration can read a folder but can''t write to it.") {}))

(defrecord FolderRepository [^Repository repo fetched]
  java.io.Closeable
  (close [_]
    (.close repo))

  protocol/Repository
  (has-version? [_ version]
    (protocol.util/has-version? repo version))

  (file-ids [_ version]
    (protocol.util/file-ids repo version))

  (read-blobs [_ ids]
    (protocol.util/read-blobs repo ids))

  (fetch! [_]
    (reset! fetched (snapshot! repo))
    nil)

  (branches [_]
    [])

  (default-branch [_]
    nil)

  (version [_ _branch]
    (or @fetched (reset! fetched (snapshot! repo))))

  (commit! [_ _branch _parent _changes _message]
    (throw (read-only)))

  (create-branch! [_ _branch _version]
    (throw (read-only))))

(defn- url-error
  "The error for the URL `url` when no folder on the server is at it."
  [url]
  (ex-info (cond
             (str/blank? url)                  (tru "Git integration isn''t set up.")
             (str/starts-with? url "file:///") (tru "There is no folder on the server at {0}." url)
             :else (tru "{0} doesn''t start with file:///. Use the file URL of a folder, such as file:///srv/metabase."
                        url))
           {:url url}))

(defn repository
  "The repository of the folder at the `file:///` URL `url`, which the caller must close. Throws when there is no
  folder at `url`."
  ^java.io.Closeable [url]
  (->FolderRepository (open (or (folder url) (throw (url-error url)))) (atom nil)))
