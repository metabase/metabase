(ns mage.dev-instance.mise-test
  "Drives the `dev-instance` command with the mise component and a component that supplies an environment,
  against a temporary worktree root. Reads `mise.local.toml` back with the reader that the bot tasks use."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.bot.env :as bot.env]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.mise :as mise]))

(set! *warn-on-reflection* true)

(def ^:private instance-env
  {"MB_JETTY_PORT"        "3042"
   "MB_DB_CONNECTION_URI" "jdbc:postgresql://localhost:15474/metabase?user=metabase&password=pass\"word\\"})

(defn- env-component
  "A component that starts nothing and makes the value of `env`, an atom, the instance's environment."
  [env]
  {:name      "env"
   :configure (fn [settings] (assoc settings :env @env))
   :start     (constantly nil)
   :stop      (constantly nil)
   :status    (constantly {:state :stopped})})

(defn- components [env]
  [(env-component env) mise/component])

(defn- mage!
  "Runs the command with `args`. Returns what it printed."
  [root components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args (vec args) :root (str root) :components components :poll-ms 1})))

(defn- mise-file [root]
  (str (fs/path root "mise.local.toml")))

(def ^:private existing-content
  (str "# My own settings.\n"
       "[tools]\n"
       "node = \"22\"\n"
       "\n"
       "[env]\n"
       "# Used by my editor.\n"
       "EDITOR_PORT = \"7888\"\n"
       "MB_SITE_NAME = 'mine'\n"
       "\n"
       "[settings]\n"
       "experimental = true\n"))

(deftest stop-and-down-remove-the-block-without-the-saved-files-test
  (doseq [subcommand ["stop" "down"]]
    (testing subcommand
      (fs/with-temp-dir [root {}]
        (let [file       (mise-file root)
              components [(assoc (env-component (atom instance-env))
                                 :configure (fn [settings]
                                              (assoc settings
                                                     :env        instance-env
                                                     :secret-env {"MB_STAND_IN_SECRET" "secret-token-value"})))
                          mise/component]]
          (spit file existing-content)
          (mage! root components "up" "--with" "mise")
          (is (str/includes? (slurp file) "secret-token-value"))
          (fs/delete-tree (fs/path root "local" "dev-instance"))
          (mage! root components subcommand)
          (is (= existing-content (slurp file))))))))

(deftest the-file-is-never-written-while-the-component-is-off-test
  (testing (str "a file that cannot be read or written does not stop any command, and is not changed: up, status"
                " and restart do not read it, and stop and down, which only look for the block, go on without it")
    (fs/with-temp-dir [root {}]
      (let [file       (mise-file root)
            components (components (atom instance-env))]
        (spit file existing-content)
        (fs/set-posix-file-permissions file "---------")
        (try
          (is (thrown? java.io.IOException (slurp file)) "the test can tell a read: this user cannot read the file")
          (doseq [args [["up"] ["status"] ["restart" "env"] ["stop"] ["up"] ["down"]]]
            (is (string? (apply mage! root components args)) (str/join " " args)))
          (finally
            (fs/set-posix-file-permissions file "rw-------")))
        (is (= existing-content (slurp file))))))
  (testing "no file is created"
    (fs/with-temp-dir [root {}]
      (let [components (components (atom instance-env))]
        (mage! root components "up")
        (is (not (fs/exists? (mise-file root))))
        (mage! root components "down")
        (is (not (fs/exists? (mise-file root))))))))

(deftest up-adds-the-environment-to-an-existing-file-and-down-removes-it-test
  (fs/with-temp-dir [root {}]
    (let [file       (mise-file root)
          components (components (atom instance-env))]
      (spit file existing-content)
      (let [output (mage! root components "up" "--with" "mise")]
        (testing "up prints no value of the environment"
          (is (not (str/includes? output "pass")))))
      (testing "the file has the instance's variables and the entries it had"
        (is (= (merge instance-env {"EDITOR_PORT" "7888" "MB_SITE_NAME" "mine"})
               (bot.env/read-mise-local-toml (str root)))))
      (testing "every line the file had is still there, in the same order"
        (is (= (str/split-lines existing-content)
               (filter (set (str/split-lines existing-content)) (str/split-lines (slurp file))))))
      (testing "the other tables did not get the instance's variables"
        (is (re-find #"(?s)\[tools\]\nnode = \"22\"\n\n\[env\]\n.*\n\[settings\]\nexperimental = true\n$"
                     (slurp file))))
      (testing "status shows the component and its file"
        (is (re-find #"mise\s+running  ready  file=.*mise\.local\.toml" (mage! root components "status"))))
      (testing "down leaves the file as it was"
        (mage! root components "down")
        (is (= existing-content (slurp file)))))))

(deftest up-creates-the-file-and-down-deletes-it-test
  (fs/with-temp-dir [root {}]
    (let [file       (mise-file root)
          components (components (atom instance-env))]
      (mage! root components "up" "--with" "mise")
      (is (= instance-env (bot.env/read-mise-local-toml (str root))))
      (testing "only the owner can read the new file, because the environment can hold a licence token"
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions file)))))
      (mage! root components "down")
      (is (not (fs/exists? file)))
      (testing "also after a rerun rewrote the block, and without the saved files"
        (mage! root components "up" "--with" "mise")
        (mage! root components "restart" "mise")
        (fs/delete-tree (fs/path root "local" "dev-instance"))
        (mage! root components "down")
        (is (not (fs/exists? file)))))))

(deftest down-keeps-a-file-that-the-component-did-not-create-test
  (doseq [content ["" "\n\n"]]
    (testing (str "a file that held " (pr-str content))
      (fs/with-temp-dir [root {}]
        (let [file       (mise-file root)
              components (components (atom instance-env))]
          (spit file content)
          (mage! root components "up" "--with" "mise")
          (is (= instance-env (bot.env/read-mise-local-toml (str root))))
          (mage! root components "down")
          (is (= content (slurp file))))))))

(deftest up-adds-an-env-table-to-a-file-without-one-test
  (fs/with-temp-dir [root {}]
    (let [file       (mise-file root)
          content    "[tools]\nnode = \"22\"\n"
          components (components (atom instance-env))]
      (spit file content)
      (mage! root components "up" "--with" "mise")
      (is (= instance-env (bot.env/read-mise-local-toml (str root))))
      (is (str/starts-with? (slurp file) content))
      (mage! root components "down")
      (is (= content (slurp file))))))

(deftest the-file-follows-the-instance-test
  (fs/with-temp-dir [root {}]
    (let [file       (mise-file root)
          env        (atom instance-env)
          components (components env)
          variables  #(bot.env/read-mise-local-toml (str root))]
      (spit file existing-content)
      (mage! root components "up" "--with" "mise")
      (testing "a rerun with a changed environment replaces what the component wrote"
        (reset! env {"MB_JETTY_PORT" "3043"})
        (is (str/includes? (mage! root components "up") "mise: restarted"))
        (is (= {"MB_JETTY_PORT" "3043" "EDITOR_PORT" "7888" "MB_SITE_NAME" "mine"} (variables))))
      (testing "a rerun with the same environment leaves the file alone"
        (let [before (slurp file)]
          (is (str/includes? (mage! root components "up") "mise: unchanged"))
          (is (= before (slurp file)))))
      (testing "stop removes what the component wrote, and the next up writes it again"
        (mage! root components "stop")
        (is (= existing-content (slurp file)))
        (mage! root components "up")
        (is (= "3043" (get (variables) "MB_JETTY_PORT"))))
      (testing "stop removes it when the saved state is lost"
        (fs/delete (fs/path root "local" "dev-instance" "state.edn"))
        (mage! root components "stop")
        (is (= existing-content (slurp file))))
      (testing "up --without mise removes it"
        (mage! root components "up")
        (is (= "3043" (get (variables) "MB_JETTY_PORT")))
        (mage! root components "up" "--without" "mise")
        (is (= existing-content (slurp file)))))))

(deftest up-refuses-a-file-that-already-sets-an-instance-variable-test
  (fs/with-temp-dir [root {}]
    (let [file       (mise-file root)
          content    "[env]\nMB_JETTY_PORT = \"3000\"\n\"MB_DB_CONNECTION_URI\" = \"jdbc:h2:mine\"\n"
          components (components (atom instance-env))]
      (spit file content)
      (let [message (try
                      (mage! root components "up" "--with" "mise")
                      nil
                      (catch clojure.lang.ExceptionInfo e
                        (ex-message e)))]
        (is (re-find #"Could not start mise: .*mise\.local\.toml already sets MB_DB_CONNECTION_URI, MB_JETTY_PORT in \[env\]"
                     (str message)))
        (testing "the message says why the task does not remove the lines itself"
          (is (str/includes? (str message) "outside the block that dev-instance writes")))
        (testing "the message has no value"
          (is (not (re-find #"3000|3042|jdbc" (str message))))))
      (is (= content (slurp file)))
      (mage! root components "down")
      (is (= content (slurp file))))))

(deftest mise-gives-each-value-unchanged-test
  (if-not (fs/which "mise")
    (println "SKIPPED: mise is not installed, so what mise makes of the block was not tested in"
             (str (ns-name *ns*)))
    (fs/with-temp-dir [root {}]
      (let [env        {"MB_PLAIN"     "jdbc:postgresql://localhost:15474/metabase?user=metabase&password=pass\"word\\"
                        "MB_VARIABLE"  "a {{ cwd }} b {{undefined}}"
                        "MB_STATEMENT" "a {% if x %} b"
                        "MB_COMMENT"   "a {# b #} c"
                        "MB_END"       "{{ a }} {% endraw %} {{ b }} {%- endraw -%} endraw"}
            components (components (atom env))]
        (mage! root components "up" "--with" "mise")
        (let [{:keys [exit out err]} (p/sh {:dir       (str root)
                                            :extra-env {"MISE_TRUSTED_CONFIG_PATHS" (str root)}}
                                           "mise" "env" "--json")]
          (is (zero? exit) err)
          (is (= env (select-keys (json/parse-string out) (keys env)))))
        (mage! root components "down")))))

(deftest the-file-holds-a-token-only-when-the-instance-environment-does-test
  (fs/with-temp-dir [root {}]
    (let [secret-env (atom nil)
          components [(assoc (env-component (atom instance-env))
                             :configure (fn [settings]
                                          (assoc settings :env instance-env :secret-env @secret-env)))
                      mise/component]]
      (mage! root components "up" "--with" "mise")
      (testing "the file has the variables of the instance's environment, and no other"
        (is (= (set (keys instance-env)) (set (keys (bot.env/read-mise-local-toml (str root)))))))
      (testing "a secret variable of the instance's environment, as a licence token is, is written, and is not printed or saved elsewhere"
        (reset! secret-env {"MB_STAND_IN_SECRET" "secret-token-value"})
        (let [output (str (mage! root components "up") (mage! root components "status"))]
          (is (str/includes? output "mise: restarted"))
          (is (= "secret-token-value" (get (bot.env/read-mise-local-toml (str root)) "MB_STAND_IN_SECRET")))
          (is (not (str/includes? output "secret-token-value")))
          (doseq [file ["state.edn" "settings.edn" "options.edn"]]
            (is (not (str/includes? (slurp (str (fs/path root "local" "dev-instance" file))) "secret-token-value"))
                file))))
      (mage! root components "down"))))
