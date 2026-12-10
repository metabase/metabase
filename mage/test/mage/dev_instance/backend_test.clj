(ns mage.dev-instance.backend-test
  "Drives the `dev-instance` command with the backend component, with a small stand-in command in place of the
  JVM. The stand-in runs in the real containment."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.containment :as containment]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.process :as process])
  (:import
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(def ^:private bb
  "The Babashka that runs the tests, to run the stand-in with."
  (or (some-> (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil) str)
      (some-> (fs/which "bb") str)
      "bb"))

(defn- stand-in
  "A backend component whose command is a Babashka process that runs `code`."
  [code]
  (backend/component {:argv (constantly [bb "-e" code])}))

(def ^:private health-server
  "A stand-in that says where its H2 file would be, creates it, and answers every request with status 200 on the
  port a backend would serve on."
  (stand-in
   (str "(require '[org.httpkit.server :as server] '[babashka.fs :as fs])"
        "(let [db (str (System/getenv \"MB_DB_FILE\") \".mv.db\")]"
        "  (fs/create-dirs (fs/parent db))"
        "  (spit db \"data\"))"
        "(server/run-server (fn [_] {:status 200 :body \"ok\"})"
        "                   {:port (parse-long (System/getenv \"MB_JETTY_PORT\"))})"
        "(spit \".nrepl-port\" (System/getenv \"NREPL_PORT\"))"
        "(println \"first line\")"
        "(println \"listening on\" (System/getenv \"MB_JETTY_PORT\"))"
        "@(promise)")))

(defn- mage!
  "Runs the command with `args`. Returns what it printed."
  [root components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args (vec args) :root (str root) :components components :poll-ms 50})))

(defn- error-message!
  "The message of the error that the command stops with, or nil when it does not fail."
  [root components & args]
  (try
    (apply mage! root components args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- status! [root components]
  (json/parse-string (mage! root components "status" "--json") true))

(defn- instance-dir [root]
  (fs/path root "local" "dev-instance"))

(defn- free-slot
  "A slot in which the backend's ports are free on this machine."
  []
  (or (first (filter (fn [slot]
                       (every? #(ports/free? (ports/port {:options {:slot slot}} %)) [:jetty :nrepl]))
                     (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has free backend ports." {}))))

(defn- do-with-instance!
  "Calls `(f root)` with a new worktree root, and takes the instance of that root down afterwards."
  [components f]
  (fs/with-temp-dir [root {}]
    (try
      (f root)
      (finally
        (mage! root components "down")))))

(deftest identity-test
  (fs/with-temp-dir [parent {}]
    (let [identity-of (fn [root]
                        (fs/create-dirs root)
                        (:identity (json/parse-string (mage! root [] "status" "--json") true)))
          odd         (identity-of (fs/path parent "one" "my tree (1) é"))
          same-name   (identity-of (fs/path parent "two" "my tree (1) é"))]
      (testing "the identity is the directory name, with unsafe characters replaced, and 8 hex characters"
        (is (re-matches #"my_tree__1___-[0-9a-f]{8}" odd)))
      (testing "the containment accepts the identity of a directory with spaces and other characters"
        (is (empty? (containment/members odd))))
      (testing "two worktrees with the same directory name have different identities"
        (is (not= odd same-name))))))

(deftest up-wait-status-logs-stop-down-test
  (let [components [health-server]
        slot       (free-slot)
        jetty      (+ 3000 slot)]
    (do-with-instance!
     components
     (fn [root]
       (let [dir     (instance-dir root)
             h2-file (fs/path dir "h2" "metabase.mv.db")]
         (testing "up --wait returns once the backend answers its health check"
           (let [out (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30")]
             (is (str/includes? out "backend: started"))
             (is (str/includes? out "Every component is ready."))))
         (testing "status --json reports the ports, the readiness, and every process of the instance"
           (let [{:keys [components processes]} (status! root components)
                 backend                        (first components)]
             (is (= {:name "backend" :state "running" :ready true :port jetty :nrepl-port (+ 50605 slot)}
                    (select-keys backend [:name :state :ready :port :nrepl-port])))
             (is (= (str (fs/path dir "backend.log")) (:log backend)))
             (is (= 1 (count processes)))
             (is (pos-int? (:pid (first processes))))
             (is (str/includes? (:command (first processes)) "org.httpkit.server"))))
         (testing "status prints the same for a person"
           (let [out (mage! root components "status")]
             (is (re-find (re-pattern (str "backend +running +ready .*port=" jetty)) out))
             (is (re-find #"Processes of the instance:\n  \d+  .*org\.httpkit\.server" out))))
         (testing "the backend's output is in a log file under local/dev-instance/, and logs prints it"
           (is (= "first line\nlistening on " (subs (slurp (str (fs/path dir "backend.log"))) 0 24)))
           (is (= (str "first line\nlistening on " jetty "\n") (mage! root components "logs" "backend")))
           (is (= (str "listening on " jetty "\n") (mage! root components "logs" "backend" "--tail" "1"))))
         (testing "the environment file can be sourced, and gives the instance's environment"
           (is (= (str jetty " h2 " (fs/path dir "h2" "metabase") "\n")
                  (:out (p/sh "sh" "-c" (str ". '" (fs/path dir "env.sh") "' && "
                                             "echo $MB_JETTY_PORT $MB_DB_TYPE $MB_DB_FILE"))))))
         (testing "a rerun of up with the same options leaves the backend alone"
           (let [pid (:pid (first (:processes (status! root components))))]
             (is (str/includes? (mage! root components "up") "backend: unchanged"))
             (is (= [pid] (map :pid (:processes (status! root components)))))))
         (testing "the slot is saved, so the rerun did not need it"
           (is (= jetty (:port (first (:components (status! root components)))))))
         (testing "stop kills every process of the instance, and keeps the H2 file and the saved options"
           (mage! root components "stop")
           (let [{:keys [components processes]} (status! root components)]
             (is (= [] processes))
             (is (= "stopped" (:state (first components)))))
           (is (true? (ports/free? jetty)))
           (is (not (fs/exists? (fs/path root ".nrepl-port")))
               "the file in which the backend left its nREPL port is gone")
           (is (fs/exists? h2-file))
           (is (fs/exists? (fs/path dir "options.edn"))))
         (testing "down removes the H2 file with the rest of the instance directory"
           (mage! root components "down")
           (is (not (fs/exists? dir)))))))))

(deftest stop-and-status-work-without-the-saved-files-test
  (let [components [health-server]]
    (do-with-instance!
     components
     (fn [root]
       (mage! root components "up" "--wait" "--slot" (str (free-slot)) "--timeout" "30")
       (fs/delete-tree (instance-dir root))
       (testing "status finds the processes of the instance through its containment"
         (let [{:keys [components processes]} (status! root components)]
           (is (= "running" (:state (first components))))
           (is (= 1 (count processes)))))
       (testing "stop kills them"
         (mage! root components "stop")
         (is (= [] (:processes (status! root components)))))))))

(deftest stop-kills-processes-that-no-component-stops-test
  (let [;; A component that starts a process in the instance's containment and never stops it.
        careless   {:name   "careless"
                    :start  (fn [{:keys [settings]}]
                              (containment/start! (:identity settings)
                                                  {:argv     ["sleep" "300"]
                                                   :dir      (:root settings)
                                                   :log-file (str (fs/path (:dir settings) "careless.log"))}))
                    :stop   (constantly nil)
                    :status (constantly {:state :stopped})}
        components [careless]]
    (do-with-instance!
     components
     (fn [root]
       (mage! root components "up")
       (is (= ["sleep 300"] (map :command (:processes (status! root components)))))
       (mage! root components "stop")
       (is (= [] (:processes (status! root components))))))))

(deftest port-clash-test
  (let [components [health-server]
        slot       (free-slot)]
    (do-with-instance!
     components
     (fn [root]
       (with-open [_jetty (ServerSocket. (+ 3000 slot))
                   _nrepl (ServerSocket. (+ 50605 slot))]
         (let [message (error-message! root components "up" "--slot" (str slot))]
           (testing "up reports every port in use in one message"
             (is (re-find (re-pattern (str "These ports are already in use: " (+ 3000 slot) " \\(backend jetty\\), "
                                           (+ 50605 slot) " \\(backend nrepl\\)"))
                          message)))
           (testing "and has started nothing and saved nothing"
             (is (= [] (:processes (status! root components))))
             (is (not (fs/exists? (fs/path (instance-dir root) "options.edn")))))))
       (testing "a running backend's own ports do not count as a clash on a rerun"
         (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30")
         (is (str/includes? (mage! root components "up") "backend: unchanged")))))))

(deftest slot-option-test
  (fs/with-temp-dir [root {}]
    (testing "a slot outside the range is refused"
      (is (re-find #"--slot.*must be a whole number from 0 to 99"
                   (error-message! root [health-server] "up" "--slot" "100")))
      (is (re-find #"--slot" (error-message! root [health-server] "up" "--slot" "x"))))))

(deftest a-backend-that-exits-fails-the-wait-test
  (let [components [(stand-in "(println \"cannot start: boom\") (System/exit 3)")]]
    (do-with-instance!
     components
     (fn [root]
       (let [message (error-message! root components "up" "--wait" "--slot" (str (free-slot)) "--timeout" "30")]
         (testing "up --wait fails at once, and points at the log"
           (is (re-find #"backend failed its ready check: its process has exited\. The reason is in .*backend\.log"
                        message)))
         (testing "logs backend shows why"
           (is (= "cannot start: boom\n" (mage! root components "logs" "backend")))))))))

(deftest logs-errors-test
  (fs/with-temp-dir [root {}]
    (testing "logs needs the name of a component"
      (is (re-find #"logs takes one component name.*backend" (error-message! root [health-server] "logs")))
      (is (re-find #"Unknown component \"backed\" in logs"
                   (error-message! root [health-server] "logs" "backed"))))
    (testing "logs says so when the component has never started"
      (is (re-find #"backend has no log file" (error-message! root [health-server] "logs" "backend"))))))

(deftest the-containment-tag-is-not-in-the-environment-file-test
  (let [;; This component makes the instance use the containment that marks its processes with a variable.
        tagging    {:name      "tagging"
                    :configure (fn [settings] (assoc settings :containment {:implementation :process-group}))
                    :start     (constantly nil)
                    :stop      (constantly nil)
                    :status    (constantly {:state :stopped})}
        components [tagging
                    (backend/component {:argv (constantly ["sh" "-c" "env; exec sleep 300"])})]]
    (do-with-instance!
     components
     (fn [root]
       (mage! root components "up" "--slot" (str (free-slot)))
       (let [identity    (:identity (status! root components))
             log         (fs/path (instance-dir root) "backend.log")
             process-env (do (loop [tries 100]
                               (when (and (pos? tries) (not (str/includes? (slurp (str log)) "MB_JETTY_PORT=")))
                                 (Thread/sleep 50)
                                 (recur (dec tries))))
                             (set (str/split-lines (slurp (str log)))))
             env-file    (slurp (str (fs/path (instance-dir root) "env.sh")))]
         (testing "the process has the tag and the instance's environment"
           (is (contains? process-env (str "MB_DEV_INSTANCE_CONTAINMENT=" identity)))
           (is (contains? process-env "MB_DEV_INSTANCE_CONTAINMENT_GROUP=backend"))
           (is (contains? process-env "MB_DB_TYPE=h2")))
         (testing "the environment file has the instance's environment and not the tag"
           (is (str/includes? env-file "export MB_DB_TYPE='h2'\n"))
           (is (not (str/includes? env-file "CONTAINMENT"))))
         (testing "only the owner can read the environment file"
           (is (= "rw-------" (str (fs/posix->str (fs/posix-file-permissions
                                                   (fs/path (instance-dir root) "env.sh")))))))
         (testing "stop finds the tagged process"
           (mage! root components "stop")
           (is (= [] (:processes (status! root components))))))))))

(deftest the-backend-listens-on-loopback-unless-a-component-says-otherwise-test
  (let [sleeping (backend/component {:argv (constantly ["sleep" "300"])})
        proxy    {:name      "proxy"
                  :before    ["backend"]
                  :configure (fn [settings] (assoc-in settings [:env "MB_JETTY_HOST"] "0.0.0.0"))
                  :start     (constantly nil)
                  :stop      (constantly nil)
                  :status    (constantly {:state :stopped})}
        host-of  (fn [components]
                   (do-with-instance!
                    components
                    (fn [root]
                      (mage! root components "up" "--slot" (str (free-slot)))
                      (get-in (edn/read-string (slurp (str (fs/path (instance-dir root) "settings.edn"))))
                              [:env "MB_JETTY_HOST"]))))]
    (testing "by default"
      (is (= "127.0.0.1" (host-of [sleeping]))))
    (testing "a value that an earlier configure step set wins"
      (is (= "0.0.0.0" (host-of [proxy sleeping]))))))

(deftest instance-variable-test
  (testing "a process of the instance does not inherit the variables that configure a Metabase instance"
    (doseq [variable ["MB_DB_TYPE" "MB_DB_CONNECTION_URI" "MB_JETTY_PORT" "MB_PREMIUM_EMBEDDING_TOKEN" "MB_EDITION"
                      "MB_SITE_URL" "NREPL_PORT" "METASTORE_DEV_SERVER_URL"]]
      (is (true? (process/instance-variable? variable)) variable)))
  (testing "it inherits the rest"
    (doseq [variable ["PATH" "HOME" "JAVA_TOOL_OPTIONS" "MBDEV_ALL_FEATURES_TOKEN" "AMB_X"]]
      (is (false? (process/instance-variable? variable)) variable))))
