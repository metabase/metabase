(ns metabase-enterprise.remote-sync.protocol.file-system
  "The repository of folders on the disk of the server: no branch is the folder of its `file:///` URL, and a branch is
  the `file:///` URL of any other folder. A folder has only the version it is read as: nothing is kept of earlier ones,
  and nothing is written to it, so it serves read-only instances, whose pulls take the folder as it is."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]])
  (:import
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)
   (java.nio.file FileVisitOption Files LinkOption Path Paths)))

(set! *warn-on-reflection* true)

(def ^:private no-follow
  ^"[Ljava.nio.file.LinkOption;" (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- folder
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

(defn- hidden?
  "Whether `path`, relative to the folder, is in or is a file or directory whose name starts with a dot."
  [^Path path]
  (boolean (some #(str/starts-with? (str %) ".") path)))

(defn- read-tree
  "The tree of the folder `root`, all of its files but hidden ones and links: their git blob `:ids` by path relative to
  `root`, their content by id in `:blobs`, and the `:version` that only the ids decide."
  [^Path root]
  (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
    (let [files (into (sorted-map)
                      (comp (filter #(Files/isRegularFile % no-follow))
                            (remove #(hidden? (.relativize root %)))
                            (map (fn [^Path path]
                                   [(str/join "/" (.relativize root path))
                                    (String. (Files/readAllBytes path) StandardCharsets/UTF_8)])))
                      (iterator-seq (.iterator paths)))
          ids   (into (sorted-map) (map (fn [[path content]] [path (serialization/blob-id content)])) files)]
      {:ids     ids
       :blobs   (into {} (map (fn [[path content]] [(ids path) content])) files)
       :version (serialization/blob-id (pr-str ids))})))

(defn- branch-tree
  "The tree of `branch` that `repo` read since its last fetch, reading it now when it did not: the folder at `branch`, a
  `file:///` URL, or the folder of `repo` when `branch` is blank; nil when there is no such folder."
  [{:keys [root state]} branch]
  (let [branch (when-not (str/blank? branch) branch)]
    (or (get @state branch)
        (when-let [path (if branch (folder branch) root)]
          (get (swap! state assoc branch (read-tree path)) branch)))))

(defn- version-tree
  "The tree of `version` among those `repo` read since its last fetch."
  [{:keys [state]} version]
  (some #(when (= version (:version %)) %) (vals @state)))

(defn- read-only
  "The error of a write to a folder."
  []
  (ex-info (tru "Remote sync only pulls from a folder.") {}))

(defrecord FileSystemRepository [^Path root state]
  java.io.Closeable
  (close [_]
    nil)

  protocol/Repository
  (has-version? [this version]
    (some? (version-tree this version)))

  (file-ids [this version]
    (:ids (version-tree this version)))

  (read-blobs [_ ids]
    (select-keys (into {} (map :blobs) (vals @state)) ids))

  (fetch! [_]
    (reset! state {})
    nil)

  (branches [_]
    [])

  (default-branch [_]
    nil)

  (version [this branch]
    (:version (branch-tree this branch)))

  (commit! [_ _branch _parent _changes _message]
    (throw (read-only)))

  (create-branch! [_ _branch _version]
    (throw (read-only))))

(defn repository
  "The repository of the folder at the `file:///` URL `url`, which no branch names, and of the folders at the
  `file:///` URLs that the branches are."
  ^java.io.Closeable [url]
  (->FileSystemRepository
   (or (folder url)
       (throw (ex-info (tru "There is no folder at {0}. Use the file URL of a folder on the server, such as file:///srv/metabase."
                            url)
                       {})))
   (atom {})))
