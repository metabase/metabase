(ns metabase-enterprise.remote-sync.protocol.util
  "Reads of the objects of a JGit repository, which the git and the folder repositories share. Loading it stops JGit
  from reading the user and system git configuration, such as `~/.gitconfig`."
  (:require
   [clojure.java.io :as io]
   [flatland.ordered.map :as ordered-map]
   [metabase.serialization.core :as serialization])
  (:import
   (org.eclipse.jgit.lib ObjectId Repository)
   (org.eclipse.jgit.revwalk RevWalk)
   (org.eclipse.jgit.storage.file FileBasedConfig)
   (org.eclipse.jgit.treewalk TreeWalk)
   (org.eclipse.jgit.treewalk.filter PathFilterGroup)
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

(defn object-id
  "The id of the commit `version` of `repo`, or nil when `repo` lacks it."
  ^ObjectId [^Repository repo ^String version]
  (when-let [id (.resolve repo version)]
    (when (.has (.getObjectDatabase repo) id)
      id)))

(defn has-version?
  "Whether `repo` has the commit `version`."
  [^Repository repo version]
  (some? (object-id repo version)))

(defn file-ids
  "The blob id of each file of the commit `version` of `repo` under the top-level folders of an export, by path in tree
  order."
  [^Repository repo version]
  (with-open [walk      (RevWalk. repo)
              tree-walk (TreeWalk. repo)]
    (.addTree tree-walk (.getTree (.parseCommit walk (object-id repo version))))
    (.setFilter tree-walk (PathFilterGroup/createFromStrings ^java.util.Collection serialization/legal-top-level-paths))
    (.setRecursive tree-walk true)
    (loop [ids (ordered-map/ordered-map)]
      (if (.next tree-walk)
        (recur (assoc ids (.getPathString tree-walk) (.name (.getObjectId tree-walk 0))))
        ids))))

(defn read-blobs
  "The content, read as UTF-8, of the blob that each of `ids` names in `repo`, by id."
  [^Repository repo ids]
  (with-open [reader (.newObjectReader repo)]
    (into {}
          (map (fn [^String id]
                 [id (String. (.getBytes (.open reader (ObjectId/fromString id))) "UTF-8")]))
          (distinct ids))))
