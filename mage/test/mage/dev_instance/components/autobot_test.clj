(ns mage.dev-instance.components.autobot-test
  "Drives the `dev-instance` command with the autobot component, loaded from the repository's component
  directory, against a temporary worktree root."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.bot.env :as bot.env]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.mise :as mise]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private repository-dir
  (str (fs/path u/project-root-directory "mage" "src" "mage" "dev_instance" "components")))

(defn- mage!
  "Runs the command with `args`, with no built-in component other than `components`. Returns what it printed."
  [root components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args           (vec args)
                                 :root           (str root)
                                 :repository-dir repository-dir
                                 :components     components
                                 :env            {}
                                 :poll-ms        1})))

(defn- instance-file [root file]
  (slurp (str (fs/path root "local" "dev-instance" file))))

(def ^:private bot-directories
  [".bot/autobot"
   ".bot/cibot"
   ".bot/fixbot/playwright/sessions"
   ".bot/fixbot/playwright/sockets"
   ".bot/qabot"
   ".bot/reprobot"
   ".bot/uxbot/screenshots"])

(deftest the-component-is-off-by-default-test
  (fs/with-temp-dir [root {}]
    (mage! root [] "up")
    (is (not (fs/exists? (fs/path root ".bot"))))
    (is (not (str/includes? (instance-file root "env.sh") "PLAYWRIGHT")))))

(deftest bot-directories-test
  (fs/with-temp-dir [root {}]
    (testing "up creates the directories of every bot, and the status file that the status pane shows"
      (mage! root [] "up" "--with" "autobot" "--bot" "qabot")
      (doseq [directory bot-directories]
        (is (fs/directory? (fs/path root directory)) directory))
      (is (= "Starting up" (slurp (str (fs/path root ".bot" "autobot" "llm-status.txt"))))))
    (testing "a rerun keeps what a bot has written to the status file"
      (spit (str (fs/path root ".bot" "autobot" "llm-status.txt")) "Reproducing")
      (mage! root [] "restart" "autobot")
      (is (= "Reproducing" (slurp (str (fs/path root ".bot" "autobot" "llm-status.txt"))))))
    (testing "stop and down leave the bots' files in place"
      (mage! root [] "stop")
      (mage! root [] "down")
      (is (= "Reproducing" (slurp (str (fs/path root ".bot" "autobot" "llm-status.txt"))))))))

(deftest playwright-paths-test
  (fs/with-temp-dir [root {}]
    (mage! root [] "up" "--with" "autobot" "--bot" "qabot")
    (let [sessions (str (fs/path root ".bot" "qabot" "playwright" "sessions"))
          sockets  (str (fs/path root ".bot" "qabot" "playwright" "sockets"))
          env-file (instance-file root "env.sh")]
      (testing "the instance's environment names the Playwright directories of the session's bot"
        (is (str/includes? env-file (str "export PLAYWRIGHT_DAEMON_SESSION_DIR='" sessions "'\n")))
        (is (str/includes? env-file (str "export PLAYWRIGHT_DAEMON_SOCKETS_DIR='" sockets "'\n"))))
      (testing "and the directories exist"
        (is (fs/directory? sessions))
        (is (fs/directory? sockets)))
      (testing "the frontend build sends no desktop notifications"
        (is (str/includes? env-file "export DISABLE_BUILD_NOTIFICATIONS='1'\n"))))))

(deftest bot-name-test
  (fs/with-temp-dir [root {}]
    (testing "a bot name that is not a plain name is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--bot"
                            (mage! root [] "up" "--with" "autobot" "--bot" "../elsewhere"))))))

(deftest linear-key-test
  (fs/with-temp-dir [root {}]
    (spit (str (fs/path root ".env")) "LINEAR_API_KEY=lin_api_from_dot_env\n")
    (mage! root [] "up" "--with" "autobot")
    (testing "the Linear key of the worktree's .env is in the instance's environment"
      (is (str/includes? (instance-file root "env.sh") "export LINEAR_API_KEY='lin_api_from_dot_env'\n")))
    (testing "as a secret: the saved settings do not hold it"
      (is (not (str/includes? (instance-file root "settings.edn") "lin_api_from_dot_env"))))))

(deftest licence-token-test
  (fs/with-temp-dir [root {}]
    (spit (str (fs/path root ".env")) "MB_PREMIUM_EMBEDDING_TOKEN=token_from_dot_env\n")
    (testing "the token that a bot user keeps in MB_PREMIUM_EMBEDDING_TOKEN is the instance's licence token"
      (mage! root [] "up" "--with" "autobot" "--edition" "ee" "--token" "all-features")
      (is (str/includes? (instance-file root "env.sh") "export MB_PREMIUM_EMBEDDING_TOKEN='token_from_dot_env'\n")))
    (testing "an instance that needs no token gets none"
      (mage! root [] "up" "--token" "none")
      (is (not (str/includes? (instance-file root "env.sh") "MB_PREMIUM_EMBEDDING_TOKEN"))))))

(deftest the-bot-tools-read-the-environment-test
  (testing "with the mise component on, the reader that the bot tools use finds what the component supplies"
    (fs/with-temp-dir [root {}]
      (spit (str (fs/path root ".env")) "LINEAR_API_KEY=lin_api_from_dot_env\n")
      (mage! root [mise/component] "up" "--with" "mise" "--with" "autobot" "--bot" "fixbot")
      (is (= {"DISABLE_BUILD_NOTIFICATIONS"   "1"
              "LINEAR_API_KEY"                "lin_api_from_dot_env"
              "MB_EDITION"                    "oss"
              "PLAYWRIGHT_DAEMON_SESSION_DIR" (str (fs/path root ".bot" "fixbot" "playwright" "sessions"))
              "PLAYWRIGHT_DAEMON_SOCKETS_DIR" (str (fs/path root ".bot" "fixbot" "playwright" "sockets"))}
             (bot.env/read-mise-local-toml (str root))))
      (testing "and a rerun, which reads the worktree's files again, changes nothing"
        (is (str/includes? (mage! root [mise/component] "up") "mise: unchanged"))
        (is (str/includes? (mage! root [mise/component] "up") "autobot: unchanged")))
      (testing "until stop"
        (mage! root [mise/component] "stop")
        (is (nil? (bot.env/read-mise-local-toml (str root))))))))
