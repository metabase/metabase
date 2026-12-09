(ns metabase-enterprise.remote-sync.protocol.file-system
  "A repository that is a folder on the disk of the server. It has no branches: a read of any branch reads the folder.
  The folder has only the version it is read as, and nothing is written to it."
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
  "Whether a name in `path`, relative to the folder, starts with a dot."
  [^Path path]
  (boolean (some #(str/starts-with? (str %) ".") path)))

(defn- folder-files
  "The content, read as UTF-8, of each file under the folder `dir` of the folder `root` but hidden ones and symbolic
  links, by path relative to `root`."
  [^Path root ^Path dir]
  (with-open [paths (Files/walk dir (make-array FileVisitOption 0))]
    (into []
          (comp (filter #(Files/isRegularFile % no-follow))
                (remove #(hidden? (.relativize root %)))
                (map (fn [^Path path]
                       [(str/join "/" (.relativize root path))
                        (String. (Files/readAllBytes path) StandardCharsets/UTF_8)])))
          (iterator-seq (.iterator paths)))))

(defn- read-tree
  "The tree of the files under the top-level folders of an export in the folder `root`: by path relative to `root`,
  the `:ids` that git gives their content read as UTF-8, that content by id in `:blobs`, and the `:version` that only
  `:ids` decides."
  [^Path root]
  (let [files (into (sorted-map)
                    (comp (map #(.resolve root ^String %))
                          (filter #(Files/isDirectory % no-follow))
                          (mapcat #(folder-files root %)))
                    serialization/legal-top-level-paths)
        ids   (into (sorted-map) (map (fn [[path content]] [path (serialization/blob-id content)])) files)]
    {:ids     ids
     :blobs   (into {} (map (fn [[path content]] [(ids path) content])) files)
     :version (serialization/blob-id (pr-str ids))}))

(defn- tree
  "The tree of the folder of `repo`, as `repo` first read it since its last fetch."
  [{:keys [root state]}]
  (or @state (reset! state (read-tree root))))

(defn- version-tree
  "The tree of `version` when `repo` read it since its last fetch."
  [{:keys [state]} version]
  (when (= version (:version @state))
    @state))

(defn- read-only
  "The error of a write to a folder."
  []
  (ex-info (tru "Git integration can read a folder but can''t write to it.") {}))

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
    (select-keys (:blobs @state) ids))

  (fetch! [_]
    (reset! state nil)
    nil)

  (branches [_]
    [])

  (default-branch [_]
    nil)

  (version [this _branch]
    (:version (tree this)))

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
  "The repository of the folder at the `file:///` URL `url`. Throws when there is no folder at `url`."
  ^java.io.Closeable [url]
  (->FileSystemRepository (or (folder url) (throw (url-error url))) (atom nil)))
