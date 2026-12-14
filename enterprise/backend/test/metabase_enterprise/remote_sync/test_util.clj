(ns metabase-enterprise.remote-sync.test-util
  "Local git repositories and remote sync settings for remote sync tests."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase.test :as mt])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (org.eclipse.jgit.api Git)))

(set! *warn-on-reflection* true)

(defmacro with-repository-settings
  "Runs `body` with the `:remote-sync` feature, `git-sync-url` set to `url` and no `git-sync-token`, so that
  [[git/repository]] reaches `url`; `git-sync-branch` keeps its value."
  [[url] & body]
  `(mt/with-additional-premium-features #{:remote-sync}
     (mt/with-temporary-setting-values [~'git-sync-url   ~url
                                        ~'git-sync-token nil]
       ~@body)))

(defn do-with-repository!
  "Calls `f` with the `file://` URL of a new bare repository whose `main` branch has one commit."
  [f]
  (let [dir ^File (.toFile (Files/createTempDirectory "remote-sync-test" (make-array FileAttribute 0)))
        url (str "file://" (.getAbsolutePath dir))]
    (.close ^Git (.call (doto (Git/init) (.setBare true) (.setDirectory dir) (.setInitialBranch "main"))))
    (try
      (with-repository-settings [url]
        (with-open [repo (git/repository)]
          (protocol/commit! repo "main" nil {"README.md" "# Remote sync test\n"} "Initial commit")))
      (f url)
      (finally
        (run! #(io/delete-file % true) (reverse (file-seq dir)))))))

(defmacro with-repository
  "Runs `body` with `url-binding` bound to the `file://` URL of a new bare repository (see [[do-with-repository!]])."
  [[url-binding] & body]
  `(do-with-repository! (fn [~url-binding] ~@body)))

(defn repository!
  "The repository of the saved settings, fetched, which the caller must close."
  ^java.io.Closeable []
  (doto (git/repository) protocol/fetch!))

(defn tip!
  "The version at the tip of `branch` of the repository of `url`."
  [url branch]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (protocol/version repo branch))))

(defn read-file!
  "The content of the file at `path` at the tip of `branch` of the repository of `url`."
  [url branch path]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (when-let [id (get (protocol/file-ids repo (protocol/version repo branch)) path)]
        (get (protocol/read-blobs repo [id]) id)))))

(defn files!
  "The paths of the files at the tip of `branch` of the repository of `url`."
  [url branch]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (set (keys (protocol/file-ids repo (protocol/version repo branch)))))))

(defn entity-path!
  "The path of the YAML file of `entity` at the tip of `branch` of the repository of `url`, or nil."
  [url branch entity]
  (some #(when (str/includes? (read-file! url branch %) (str "entity_id: " (:entity_id entity))) %)
        (files! url branch)))

(defn commit!
  "Commits `changes`, a map from path to content (nil to delete), on top of the tip of `branch` of the repository of
  `url`, as another instance would, returning the new version."
  [url branch changes]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (protocol/commit! repo branch (protocol/version repo branch) changes "Changed elsewhere"))))

(defmacro with-tasks-on-this-thread
  "Runs `body` with [[metabase-enterprise.remote-sync.tasks/start!]] replaced by
  [[metabase-enterprise.remote-sync.tasks/run-now!]], so a sync task runs on the thread that starts it and finishes
  before the request that started it returns."
  [& body]
  `(mt/with-dynamic-fn-redefs [tasks/start! tasks/run-now!]
     ~@body))

(defmacro with-remote-sync
  "Runs `body` with remote sync on, syncing with `main` of the repository of `url` in `sync-type` mode, with sync
  tasks running on the thread that starts them (see [[with-tasks-on-this-thread]])."
  [[url sync-type] & body]
  `(mt/with-additional-premium-features #{:remote-sync}
     (mt/with-temporary-setting-values [~'git-sync-url    ~url
                                        ~'git-sync-branch "main"
                                        ~'git-sync-type   ~sync-type]
       (with-tasks-on-this-thread ~@body))))

(defn wait-for-task!
  "Waits until the RemoteSyncTask with `task-id` ends, returning it as the API shows it to requests with
  `request-options`, those of [[metabase.test/user-http-request]]."
  ([task-id]
   (wait-for-task! task-id {:request-options {}}))
  ([task-id request-options]
   (loop [attempts 300]
     (let [task (mt/user-http-request :crowberto :get 200 "ee/remote-sync/current-task" request-options)]
       (cond
         (or (not= task-id (:id task)) (not= "running" (:status task))) task
         (pos? attempts) (do (Thread/sleep 100) (recur (dec attempts)))
         :else (throw (ex-info "The remote sync task did not end" {:task task})))))))

(defn push!
  "Pushes the synced content to `main` of the repository of `url`, since `base-version`."
  ([url base-version]
   (push! url base-version {}))
  ([url base-version opts]
   (with-repository-settings [url]
     (with-open [repo (repository!)]
       (sync/push! repo "main" base-version (merge {:message "Push"} opts))))))

(defn pull!
  "Pulls `main` of the repository of `url` into the app DB, since `base-version`."
  ([url base-version]
   (pull! url base-version {}))
  ([url base-version opts]
   (with-repository-settings [url]
     (with-open [repo (repository!)]
       (sync/pull! repo "main" base-version opts)))))

(defn state!
  "What a push or pull of `main` of the repository of `url` compares, since `base-version`, as [[sync/state]] gives it."
  [url base-version]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (sync/state repo "main" base-version))))

(defn local-changes!
  "The `{:key :status :doc}` of each change to the synced content of the app DB since the tree of `version` of the
  repository of `url`, leaving out the entities whose files that tree skips, as the API does."
  [url version]
  (with-repository-settings [url]
    (with-open [repo (repository!)]
      (let [ours    (content/local-documents)
            base    (content/tree-documents repo version ours)
            skipped (content/skipped-keys base)]
        (sync/local-changes repo (apply dissoc (:documents base) skipped) (apply dissoc ours skipped))))))
