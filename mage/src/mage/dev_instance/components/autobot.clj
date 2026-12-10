(ns mage.dev-instance.components.autobot
  "The autobot component of a dev instance: what an autobot session needs beyond the instance itself. It is off
  unless `--with autobot` is given, and `--bot NAME` names the bot that the session runs."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [mage.bot.env :as bot-env]
   [mage.dev-instance.edition :as edition]))

(set! *warn-on-reflection* true)

(def ^:private bot-directories
  [[".bot" "autobot"]
   [".bot" "cibot"]
   [".bot" "fixbot" "playwright" "sessions"]
   [".bot" "fixbot" "playwright" "sockets"]
   [".bot" "qabot"]
   [".bot" "reprobot"]
   [".bot" "uxbot" "screenshots"]])

(defn- bot-name [settings]
  (get-in settings [:options :bot]))

(defn- playwright-directory [settings kind]
  (str (fs/path (:root settings) ".bot" (bot-name settings) "playwright" kind)))

(defn- status-file [settings]
  (str (fs/path (:root settings) ".bot" "autobot" "llm-status.txt")))

(defn- find-variable
  "The value of the environment variable `variable` in the worktree's `.env`, else in its `.lein-env`, else in
  the environment of this process. Nil when none has a value that is not blank."
  [settings variable]
  (let [root (:root settings)]
    (first (remove str/blank? [(get (bot-env/read-dot-env root) variable)
                               (get (bot-env/read-lein-env root) variable)
                               (System/getenv variable)]))))

(defn- configure [settings]
  (let [linear-key (find-variable settings "LINEAR_API_KEY")
        token      (when (edition/token-kind settings)
                     (find-variable settings "MB_PREMIUM_EMBEDDING_TOKEN"))]
    (cond-> (update settings :env merge
                    {"DISABLE_BUILD_NOTIFICATIONS"   "1"
                     "PLAYWRIGHT_DAEMON_SESSION_DIR" (playwright-directory settings "sessions")
                     "PLAYWRIGHT_DAEMON_SOCKETS_DIR" (playwright-directory settings "sockets")})
      linear-key (assoc-in [:secret-env "LINEAR_API_KEY"] linear-key)
      token      (edition/supply-token token))))

(defn- start! [{:keys [settings]}]
  (doseq [directory (concat (map #(apply fs/path (:root settings) %) bot-directories)
                            [(playwright-directory settings "sessions")
                             (playwright-directory settings "sockets")])]
    (fs/create-dirs directory))
  (when-not (fs/exists? (status-file settings))
    (spit (status-file settings) "Starting up"))
  nil)

{:name       "autobot"
 :options    [[nil "--bot NAME" "up: with the autobot component, the bot that the session runs. Saved"
               :default "autobot"
               :validate [#(re-matches #"[A-Za-z0-9_-]+" %) "must be made of letters, digits, '_' and '-'"]]]
 :configure  configure
 ;; No stop step: the bots' files outlive the instance, so that a stopped session keeps its results.
 :start      start!
 :restart-on bot-name}
