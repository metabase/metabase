(ns metabase-enterprise.remote-sync.protocol.util
  "What the git and folder repositories share: once this namespace is loaded, JGit reads no user or system git
  configuration, such as `~/.gitconfig`."
  (:require
   [clojure.java.io :as io])
  (:import
   (org.eclipse.jgit.storage.file FileBasedConfig)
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
