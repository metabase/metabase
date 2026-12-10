(ns mage.bot.autobot-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.bot.autobot :as autobot]
   [mage.bot.env :as bot-env]
   [mage.dev-instance.core :as dev-instance]
   [mage.shell :as shell]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private parse-wt-name        #'autobot/parse-worktree-name)
(def ^:private launch-config-path   #'autobot/launch-config-path)
(def ^:private with-workmux-config! #'autobot/with-workmux-config!)

(deftest branch-to-session-name-test
  (testing "simple branch name"
    (is (= "stream-fingerprinting" (autobot/branch-to-session-name "stream-fingerprinting"))))
  (testing "replaces slashes with dashes"
    (is (= "feature-my-branch" (autobot/branch-to-session-name "feature/my-branch"))))
  (testing "lowercases"
    (is (= "mb-12345-fix" (autobot/branch-to-session-name "MB-12345-Fix"))))
  (testing "replaces special chars with hyphens"
    (is (= "foo-bar-baz" (autobot/branch-to-session-name "foo_bar.baz"))))
  (testing "deduplicates hyphens"
    (is (= "a-b" (autobot/branch-to-session-name "a--b"))))
  (testing "strips leading/trailing hyphens"
    (is (= "abc" (autobot/branch-to-session-name "-abc-"))))
  (testing "truncates to 40 chars"
    (let [long-branch (apply str (repeat 50 "a"))
          result (autobot/branch-to-session-name long-branch)]
      (is (<= (count result) 40)))))

(deftest parse-worktree-name-test
  (testing "extracts name from __worktrees/ path"
    (is (= "fixbot-mb-123" (parse-wt-name "fixbot-mb-123  /path/__worktrees/fixbot-mb-123"))))
  (testing "returns nil for (here) marker"
    (is (nil? (parse-wt-name "main  /path/to/repo (here)"))))
  (testing "extracts last component for non-worktree paths"
    (is (= "some-dir" (parse-wt-name "some-dir  /path/to/some-dir")))))

(deftest launch-config-path-test
  (testing "config goes under <root>/.bot/launch/<session>.yaml"
    (is (= "/some/root/.bot/launch/my-session.yaml"
           (launch-config-path "/some/root" "my-session")))))

(deftest with-workmux-config!-writes-and-cleans-up
  (let [dir         (str (fs/create-temp-dir))
        cfg-path    (str dir "/.bot/launch/test.yaml")
        cfg-content "agent: 'claude'\n"
        observed    (atom nil)]
    (try
      (testing "config file exists during invocation, gone afterward"
        (with-workmux-config! cfg-path cfg-content
          (fn []
            (reset! observed (slurp cfg-path))))
        (is (= cfg-content @observed))
        (is (not (.exists (java.io.File. cfg-path)))))
      (testing "config file is cleaned up even when f throws"
        (is (thrown? RuntimeException
                     (with-workmux-config! cfg-path cfg-content
                       (fn [] (throw (RuntimeException. "boom"))))))
        (is (not (.exists (java.io.File. cfg-path)))))
      (testing "parent directories are created on demand"
        (let [nested (str dir "/.bot/launch/deeper/dir/x.yaml")]
          (with-workmux-config! nested cfg-content (fn []))
          (is (not (.exists (java.io.File. nested))))))
      (finally
        (fs/delete-tree dir)))))

(def ^:private generate-workmux-config #'autobot/generate-workmux-config)

(defn- dev-instance-commands
  "The arguments of each `dev-instance` command in the workmux config `config` that the main checkout's mage
  runs for the session's worktree."
  [config]
  (for [[_ arguments] (re-seq #"(?m)^\s*-(?: command:)? bash -c 'MAIN=\$\(git rev-parse --git-common-dir\); MAIN=\$\{MAIN%/\.git\}; \"\$MAIN/bin/mage\" dev-instance --root \"\$PWD\" (.+)'$"
                              config)]
    (str/split arguments #" ")))

(deftest local-session-config-runs-the-dev-instance-test
  (let [config (generate-workmux-config {:bot-name "fixbot" :app-db "h2"})]
    (testing "the session starts the instance, shows its logs, and removes it with the worktree"
      (is (= [["up" "--edition" "ee" "--token" "all-features" "--app-db" "h2" "--with" "mise" "--with" "autobot"
               "--bot" "fixbot"]
              ["down"]
              ["logs" "backend" "--follow"]
              ["logs" "frontend" "--follow"]]
             (dev-instance-commands config))))
    (testing "no command runs the dev-instance task of the session's branch, which an older branch lacks"
      (is (not (re-find #"(?m)^\s*-.*\./bin/mage dev-instance" config))))
    (testing "no pane runs the backend or the frontend itself"
      (is (not (re-find #"clj -M|build-hot" config))))
    (testing "dev-instance accepts the command that starts the instance, and the bot tools then find their environment"
      (fs/with-temp-dir [root {}]
        (spit (str (fs/path root ".env")) "LINEAR_API_KEY=lin_api_from_dot_env\n")
        ;; The backend and the frontend are left out, so that the test starts no process.
        (with-out-str
          (dev-instance/dev-instance!
           {:args           (into (vec (first (dev-instance-commands config))) ["--no-backend" "--no-frontend"])
            :root           (str root)
            :repository-dir (str (fs/path u/project-root-directory "mage" "src" "mage" "dev_instance" "components"))
            :env            {"MBDEV_ALL_FEATURES_TOKEN" "token_of_the_caller"}}))
        (is (= {"DISABLE_BUILD_NOTIFICATIONS"   "1"
                "LINEAR_API_KEY"                "lin_api_from_dot_env"
                "MB_EDITION"                    "ee"
                "MB_PREMIUM_EMBEDDING_TOKEN"    "token_of_the_caller"
                "PLAYWRIGHT_DAEMON_SESSION_DIR" (str (fs/path root ".bot" "fixbot" "playwright" "sessions"))
                "PLAYWRIGHT_DAEMON_SOCKETS_DIR" (str (fs/path root ".bot" "fixbot" "playwright" "sockets"))}
               (bot-env/read-mise-local-toml (str root))))
        (is (fs/directory? (fs/path root ".bot" "autobot")))))))

(deftest session-config-takes-the-app-db-test
  (is (str/includes? (generate-workmux-config {:bot-name "qabot" :app-db "mysql"})
                     " --app-db mysql --with mise --with autobot --bot qabot'\n")))

(deftest session-dev-instance-runs-this-checkout's-task-test
  (let [commands (atom [])]
    (with-redefs [shell/sh* (fn [_opts & command]
                              (swap! commands conj (vec command))
                              {:exit 0 :out [] :err []})]
      (fs/with-temp-dir [worktree {}]
        (testing "the task of this checkout acts on the session's worktree, whose branch may lack the task"
          (with-out-str (#'autobot/dev-instance! (str worktree) "stop"))
          (is (= [[(str (fs/path u/project-root-directory "bin" "mage")) "dev-instance" "--root" (str worktree) "stop"]]
                 @commands)))
        (testing "nothing runs for a session whose worktree is gone"
          (reset! commands [])
          (#'autobot/dev-instance! (str (fs/path worktree "gone")) "down")
          (#'autobot/dev-instance! nil "down")
          (is (= [] @commands)))))))
