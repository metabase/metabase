(ns metabase-enterprise.remote-sync.protocol.git
  "The repository of the git remote at the `git-sync-url` of the remote sync settings, reached with their
  `git-sync-token`, and cloned bare into a temporary directory with JGit."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [flatland.ordered.map :as ordered-map]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log])
  (:import
   (java.io File)
   (java.net URI URISyntaxException)
   (org.eclipse.jgit.api Git TransportCommand)
   (org.eclipse.jgit.dircache DirCache DirCacheEditor DirCacheEditor$DeletePath DirCacheEditor$PathEdit DirCacheEntry)
   (org.eclipse.jgit.lib CommitBuilder Constants FileMode ObjectId PersonIdent Ref RefUpdate RefUpdate$Result Repository)
   (org.eclipse.jgit.revwalk RevWalk)
   (org.eclipse.jgit.storage.file FileBasedConfig)
   (org.eclipse.jgit.transport PushResult RefSpec RemoteRefUpdate RemoteRefUpdate$Status
                               UsernamePasswordCredentialsProvider)
   (org.eclipse.jgit.treewalk TreeWalk)
   (org.eclipse.jgit.util FS SystemReader SystemReader$Delegate)))

(set! *warn-on-reflection* true)

(defn- isolated-system-reader
  "The JGit system reader that reads no user or system git configuration, such as `~/.gitconfig`."
  []
  (let [base (SystemReader/getInstance)
        none (fn [^FS fs] (proxy [FileBasedConfig] [(io/file "_no_config_") fs] (load [] nil) (save [] nil)))]
    (proxy [SystemReader$Delegate] [base]
      (getenv [variable]
        (if (= "GIT_CONFIG_NOSYSTEM" variable) "true" (.getenv base variable)))
      (openUserConfig [_config fs]
        (none fs))
      (openSystemConfig [_config fs]
        (none fs)))))

(SystemReader/setInstance (isolated-system-reader))

(defn- saved-settings
  "The saved settings of the remote: its `:git-sync-url`, `:git-sync-token` and `:git-sync-branch`."
  []
  {:git-sync-url    (setting/get :git-sync-url)
   :git-sync-token  (setting/get :git-sync-token)
   :git-sync-branch (setting/get :git-sync-branch)})

(defn- check-url
  "Throws unless `url` is an HTTP or HTTPS URL, a `file://` URL or a local path."
  [url]
  (when-not (or (u/url? url)
                (contains? #{nil "file"} (try (.getScheme (URI. url))
                                              (catch URISyntaxException _ ::invalid))))
    (throw (ex-info (tru "Use an HTTP or HTTPS repository URL, such as https://github.com/your-org/your-repo.git.")
                    {}))))

(defn- credentials
  "The credentials of `token` for the host of `url`, or nil without a token."
  [^String url ^String token]
  (when token
    (UsernamePasswordCredentialsProvider. (if (= "bitbucket.org" (.getHost (URI. url))) "x-token-auth" "x-access-token")
                                          token)))

(defn- remote-error-message
  "The message for people of the error `e` of a call to the remote."
  [e]
  (let [causes  (take-while some? (iterate ex-cause e))
        message (str/join " " (keep ex-message causes))]
    (cond
      (some #(instance? java.net.UnknownHostException %) causes)
      (tru "Couldn''t reach the repository host. Check the repository URL.")

      (re-find #"(?i)not authorized|authentication|auth fail" message)
      (tru "The repository refused the access token. Check the token.")

      (re-find #"(?i)not found|not a git repository|does not appear to be" message)
      (tru "Couldn''t find the repository. Check the repository URL.")

      :else
      (tru "Couldn''t connect to the repository. Check the repository URL and access token."))))

(defn- call-remote
  "Calls `command`, which talks to the remote of `settings`, within the git timeout."
  [^TransportCommand command settings]
  (try
    (.call (doto command
             (.setTimeout (int (setting/get :git-sync-timeout-seconds)))
             (.setCredentialsProvider (credentials (:git-sync-url settings) (:git-sync-token settings)))))
    (catch Exception e
      (log/warnf "Git %s failed: %s" (.getSimpleName (class command)) (ex-message e))
      (throw (ex-info (remote-error-message e) {} e)))))

(defn- branch-ref
  "The full name of the ref of `branch`."
  [branch]
  (str "refs/heads/" branch))

(defn- check-branch-name
  "Throws unless `branch` can name a new branch: `git check-ref-format --branch` accepts it, git does not read it as
  HEAD, a commit or another ref, it has no invisible characters, and it is at most 250 bytes, so it fits a file name
  with `.lock` appended."
  [^String branch]
  (when-let [message (cond
                       (or (not (Repository/isValidRefName (branch-ref branch)))
                           (some #(str/ends-with? % ".lock") (str/split branch #"/"))
                           (str/starts-with? branch "-")
                           (= "HEAD" branch))
                       (tru "{0} isn''t a valid branch name in git." branch)

                       (or (= "@" branch) (re-matches #"(?i)[0-9a-f]{40}|[0-9a-f]{64}" branch))
                       (tru "Git reads {0} as a commit rather than a branch. Choose another name." branch)

                       (re-find #"(?i)^(?:origin|refs|heads|remotes|tags)/" branch)
                       (tru "Git reads {0} as another branch or tag. Choose another name." branch)

                       (re-find #"[\p{Cc}\p{Cf}\p{Z}]" branch)
                       (tru "Branch names can''t have invisible characters like zero-width spaces or direction marks.")

                       (> (count (.getBytes branch "UTF-8")) 250)
                       (tru "Branch names can be at most 250 bytes long."))]
    (throw (ex-info message {:branch branch}))))

(defn- clone!
  "Clones the remote of `settings` bare into `dir`."
  ^Git [^File dir settings]
  (let [url (:git-sync-url settings)]
    (log/info "Cloning repository" {:url url})
    (io/make-parents dir)
    (call-remote (-> (Git/cloneRepository) (.setDirectory dir) (.setURI url) (.setBare true)) settings)))

(defn- open-clone
  "The repository cloned into `dir`, or nil when `dir` isn't a clone with an `origin` remote, as when a clone stopped
  part way."
  ^Git [^File dir]
  (try
    (let [git (Git/open dir)]
      (if (str/blank? (.getString (.getConfig (.getRepository git)) "remote" "origin" "url"))
        (do (.close git) nil)
        git))
    (catch Exception e
      (log/warnf "Couldn't open the clone in %s: %s" dir (ex-message e))
      nil)))

(defn- open
  "The repository of the remote of `settings`, cloned into a directory of its own, cloned again when that directory
  isn't a clone with an `origin` remote."
  ^Git [settings]
  (let [url (:git-sync-url settings)
        dir (io/file (System/getProperty "java.io.tmpdir") "metabase-git-2"
                     (codecs/bytes->hex (buddy-hash/sha1 (str url ":" (:git-sync-token settings)))))]
    (or (when (.exists dir)
          (or (open-clone dir)
              (do (log/warn "Cloning the repository again, since its clone is damaged" {:url url})
                  (run! io/delete-file (reverse (file-seq dir)))
                  nil)))
        (clone! dir settings))))

(defn- object-id
  "The id of the commit `version`, or nil when the repository lacks it."
  ^ObjectId [^Repository repo ^String version]
  (when-let [id (.resolve repo version)]
    (when (.has (.getObjectDatabase repo) id)
      id)))

(defn- update-ref!
  "Points `branch` at `new-id`, provided it points at `old-id`, the zero id for a branch that does not exist yet, and
  throws otherwise."
  [^Repository repo branch ^ObjectId old-id ^ObjectId new-id]
  (let [result (.update (doto ^RefUpdate (.updateRef repo (branch-ref branch))
                          (.setExpectedOldObjectId old-id)
                          (.setNewObjectId new-id)))]
    (when-not (#{RefUpdate$Result/NEW RefUpdate$Result/FAST_FORWARD} result)
      (throw (ex-info (tru "The branch {0} changed while syncing. Try again." branch) {:branch branch :result (str result)})))))

(defn- push!
  "Pushes `branch` to the remote of `settings`, throwing when the remote refuses it."
  [^Git git branch settings]
  (let [spec    (str (branch-ref branch) ":" (branch-ref branch))
        results (call-remote (.setRefSpecs (.push git) ^"[Lorg.eclipse.jgit.transport.RefSpec;" (into-array RefSpec [(RefSpec. spec)])) settings)
        refused (for [^PushResult result results
                      ^RemoteRefUpdate update (.getRemoteUpdates result)
                      :when (not (#{RemoteRefUpdate$Status/OK RemoteRefUpdate$Status/UP_TO_DATE} (.getStatus update)))]
                  (.getStatus update))]
    (when (seq refused)
      (throw (ex-info (if (some #{RemoteRefUpdate$Status/REJECTED_NONFASTFORWARD} refused)
                        (tru "The branch {0} changed on the remote while pushing. Push again." branch)
                        (tru "The repository refused the push to {0}. Check that the access token can write to it." branch))
                      {:statuses refused})))))

(defn- conflicting-branch
  "A branch of `repo` that git can't store beside a new branch `branch`, comparing names ignoring case: the same name,
  or a name that continues the other with a `/`."
  [^Repository repo branch]
  (let [new-name (u/lower-case-en branch)]
    (some (fn [^Ref ref]
            (let [existing (subs (.getName ref) (count (branch-ref "")))
                  lower    (u/lower-case-en existing)]
              (when (or (= lower new-name)
                        (str/starts-with? lower (str new-name "/"))
                        (str/starts-with? new-name (str lower "/")))
                existing)))
          (.getRefsByPrefix (.getRefDatabase repo) ^String (branch-ref "")))))

(defn- remote-branches
  "The sorted names of the branches of the remote of `settings`, which `git` is a clone of."
  [^Git git settings]
  (->> (call-remote (.lsRemote git) settings)
       (map #(.getName ^Ref %))
       (filter #(str/starts-with? % "refs/heads/"))
       (map #(subs % (count "refs/heads/")))
       sort))

(defrecord GitRepository [settings git]
  java.io.Closeable
  (close [_]
    (when-let [^Git clone (when (realized? git) (u/ignore-exceptions @git))]
      (.close clone)))

  protocol/Repository
  (has-version? [_ version]
    (some? (object-id (.getRepository ^Git @git) version)))

  (file-ids [_ version]
    (let [repo (.getRepository ^Git @git)]
      (with-open [walk      (RevWalk. repo)
                  tree-walk (TreeWalk. repo)]
        (.addTree tree-walk (.getTree (.parseCommit walk (object-id repo version))))
        (.setRecursive tree-walk true)
        (loop [ids (ordered-map/ordered-map)]
          (if (.next tree-walk)
            (recur (assoc ids (.getPathString tree-walk) (.name (.getObjectId tree-walk 0))))
            ids)))))

  (read-blobs [_ ids]
    (with-open [reader (.newObjectReader (.getRepository ^Git @git))]
      (into {}
            (map (fn [^String id]
                   [id (String. (.getCachedBytes (.open reader (ObjectId/fromString id)) Integer/MAX_VALUE)
                                "UTF-8")]))
            (distinct ids))))

  (fetch! [_]
    (call-remote (-> (.fetch ^Git @git) (.setRemoveDeletedRefs true) (.setRefSpecs ^"[Lorg.eclipse.jgit.transport.RefSpec;" (into-array RefSpec [(RefSpec. "+refs/heads/*:refs/heads/*")])))
                 settings)
    nil)

  (branches [_]
    (remote-branches @git settings))

  (default-branch [this]
    (protocol/default-branch this settings))

  (default-branch [_ settings]
    (check-url (:git-sync-url settings))
    (let [head (with-open [clone (open settings)]
                 (first (filter #(= "HEAD" (.getName ^Ref %)) (call-remote (.lsRemote clone) settings))))]
      (or (some-> ^Ref head .getTarget .getName (str/replace-first "refs/heads/" ""))
          (throw (ex-info (tru "The repository has no default branch. Set the branch to sync.") {})))))

  (version [_ branch]
    (some-> (object-id (.getRepository ^Git @git) (branch-ref branch)) .name))

  (commit! [_ branch parent changes message]
    (let [repo (.getRepository ^Git @git)]
      (with-open [inserter (.newObjectInserter repo)
                  reader   (.newObjectReader repo)
                  walk     (RevWalk. repo)]
        (let [parent-id (some->> parent (object-id repo))
              index     (DirCache/newInCore)
              builder   (.builder index)
              _         (when parent-id
                          (.addTree builder (byte-array 0) DirCacheEntry/STAGE_0 reader (.getTree (.parseCommit walk parent-id))))
              _         (.finish builder)
              ^DirCacheEditor editor (.editor index)]
          (doseq [[^String path ^String content] changes]
            (if (some? content)
              (let [blob (.insert inserter Constants/OBJ_BLOB (.getBytes content "UTF-8"))]
                (.add editor (proxy [DirCacheEditor$PathEdit] [path]
                               (apply [^DirCacheEntry entry]
                                 (.setFileMode entry FileMode/REGULAR_FILE)
                                 (.setObjectId entry blob)))))
              (.add editor (DirCacheEditor$DeletePath. path))))
          (.finish editor)
          (let [author    (PersonIdent. "Metabase Library" "library@metabase.com")
                commit-id (.insert inserter (cond-> (doto (CommitBuilder.)
                                                      (.setTreeId (.writeTree index inserter))
                                                      (.setAuthor author)
                                                      (.setCommitter author)
                                                      (.setMessage ^String message))
                                              parent-id (doto (.setParentId parent-id))))]
            (.flush inserter)
            (update-ref! repo branch (or parent-id (ObjectId/zeroId)) commit-id)
            (push! @git branch settings)
            (.name commit-id))))))

  (create-branch! [_ branch version]
    (check-branch-name branch)
    (let [repo (.getRepository ^Git @git)]
      (when (.exactRef repo (branch-ref branch))
        (throw (ex-info (tru "The branch {0} already exists. Choose another name." branch) {:branch branch})))
      (when-let [existing (conflicting-branch repo branch)]
        (throw (ex-info (tru "The branch {0} conflicts with the existing branch {1}. Choose another name."
                             branch existing)
                        {:branch branch})))
      (update-ref! repo branch (ObjectId/zeroId) (object-id repo version)))
    (push! @git branch settings)
    nil)

  (check-connection [this]
    (protocol/check-connection this settings))

  (check-connection [_ {url :git-sync-url branch :git-sync-branch :as settings}]
    (check-url url)
    (let [branches (with-open [clone (open settings)]
                     (remote-branches clone settings))]
      (when (and (not (str/blank? branch)) (not (some #{branch} branches)))
        (throw (ex-info (tru "The repository has no branch {0}." branch) {:branch branch})))))

  (writable? [_]
    true)

  (keeps-history? [_]
    true))

(defn repository
  "The repository of the remote at the `git-sync-url` saved when it is created, reached with the `git-sync-token` saved
  then. Creating the repository reaches nothing; the first call that needs the remote reaches it. The caller must close
  the repository."
  ^java.io.Closeable []
  (let [settings (saved-settings)]
    (->GitRepository settings (delay (open settings)))))
