(ns mage.dev-instance.edition-test
  "Drives the `dev-instance` command with the options that decide what the backend runs: the edition, the licence
  token, and the config file."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.edition :as edition]
   [mage.dev-instance.ports :as ports])
  (:import
   (java.io StringReader)
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(def ^:private secret "the-licence-token-0123456789")

(defn- mage!
  "Runs the command with `args`, with `env` as the environment of the caller. Returns what it printed."
  [root components env & args]
  (with-out-str
    (dev-instance/dev-instance! {:args (vec args) :root (str root) :components components :env env :poll-ms 20})))

(defn- error-message!
  "The message of the error that the command stops with, or nil when it does not fail."
  [root components env & args]
  (try
    (apply mage! root components env args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- instance-dir [root]
  (fs/path root "local" "dev-instance"))

(defn- saved [root file]
  (edn/read-string (slurp (str (fs/path (instance-dir root) file)))))

(defn- recorder
  "A component named `component-name` that starts nothing and keeps the settings of its last start in `received`."
  [component-name received]
  {:name   component-name
   :start  (fn [{:keys [settings]}] (reset! received settings) nil)
   :stop   (constantly nil)
   :status (constantly {:state :stopped})})

(defn- recording-backend
  "The backend component, except that it starts nothing and keeps the settings of its last start in `received`.
  It listens on no port, so it claims none: `up` must not fail because another program on this machine holds a
  port of the temporary worktree's slot."
  [received]
  (update (backend/component (dissoc (recorder "backend" received) :name))
          :configure (fn [configure] #(update (configure %) :ports dissoc "backend"))))

(defn- backend-argv [root]
  (get-in (saved root "state.edn") ["backend" :restart-on :argv]))

(deftest edition-test
  (fs/with-temp-dir [root {}]
    (let [received   (atom nil)
          components [(recording-backend received)]]
      (testing "the default is OSS"
        (mage! root components {} "up")
        (is (= "oss" (:edition @received)))
        (is (= "oss" (get-in @received [:env "MB_EDITION"])))
        (is (= "-M:dev:dev-start:drivers:drivers-dev" (second (backend-argv root)))))
      (testing "--edition ee starts the backend with the EE aliases"
        (mage! root components {} "up" "--edition" "ee")
        (is (= "ee" (:edition @received)))
        (is (= "ee" (get-in @received [:env "MB_EDITION"])))
        (is (= "-M:dev:dev-start:drivers:drivers-dev:ee:ee-dev" (second (backend-argv root)))))
      (testing "the edition is saved, and a rerun says that it reuses it"
        (reset! received nil)
        (is (str/includes? (mage! root components {} "up") "Options from the last run: --edition ee"))
        (is (= "ee" (:edition @received))))
      (testing "a component other than the backend reads the edition when the backend is off"
        (let [other (atom nil)]
          (mage! root (conj components (recorder "other" other)) {} "up" "--without" "backend")
          (is (= "ee" (:edition @other)))
          (is (= "ee" (get-in @other [:env "MB_EDITION"])))))
      (testing "an unknown edition is refused"
        (is (re-find #"--edition.*must be oss or ee" (error-message! root components {} "up" "--edition" "pro")))))))

(deftest the-recording-backend-needs-no-free-port-test
  (fs/with-temp-dir [root {}]
    (let [received   (atom nil)
          components [(recording-backend received)]]
      (mage! root components {} "up")
      (let [port (parse-long (get-in @received [:env "MB_JETTY_PORT"]))]
        ;; When the bind fails, another program holds the port, which is the same condition.
        (with-open [_holder (try (ServerSocket. (int port)) (catch java.io.IOException _ (StringReader. "")))]
          (is (nil? (error-message! root components {} "up"))))))))

(deftest token-from-the-environment-test
  (fs/with-temp-dir [root {}]
    (let [received   (atom nil)
          components [(recording-backend received)]
          env        {"MBDEV_PRO_CLOUD_TOKEN" secret}]
      (testing "EE with a token kind takes the secret from the variable of that kind"
        (mage! root components env "up" "--edition" "ee" "--token" "pro-cloud")
        (is (= {"MB_PREMIUM_EMBEDDING_TOKEN" secret} (:secret-env @received))))
      (testing "the secret is not among the ordinary variables"
        (is (not (str/includes? (pr-str (:env @received)) secret))))
      (testing "each kind has its variable"
        (is (= {"all-features"    "MBDEV_ALL_FEATURES_TOKEN"
                "starter-cloud"   "MBDEV_STARTER_CLOUD_TOKEN"
                "pro-cloud"       "MBDEV_PRO_CLOUD_TOKEN"
                "pro-self-hosted" "MBDEV_PRO_SELF_HOSTED_TOKEN"}
               edition/token-variables)))
      (testing "--token none runs EE without a token"
        (mage! root components env "up" "--token" "none")
        (is (= "ee" (:edition @received)))
        (is (empty? (:secret-env @received))))
      (testing "OSS does not get the token, and does not need its variable"
        (mage! root components {} "up" "--edition" "oss" "--token" "pro-cloud")
        (is (empty? (:secret-env @received))))
      (testing "an unknown kind is refused"
        (is (re-find #"--token.*must be one of none, all-features, starter-cloud, pro-cloud, pro-self-hosted"
                     (error-message! root components env "up" "--token" "gold")))))))

(deftest missing-token-test
  (fs/with-temp-dir [root {}]
    (let [received   (atom nil)
          components [(recording-backend received)]
          message    #"--token all-features needs the licence token in the environment variable MBDEV_ALL_FEATURES_TOKEN"]
      (testing "EE with a token kind whose variable is unset fails, and names the variable"
        (is (re-find message (error-message! root components {} "up" "--edition" "ee" "--token" "all-features")))
        (is (re-find message (error-message! root components {"MBDEV_ALL_FEATURES_TOKEN" "  "}
                                             "up" "--edition" "ee" "--token" "all-features"))))
      (testing "and nothing has started, and nothing is saved"
        (is (nil? @received))
        (is (not (fs/exists? (fs/path (instance-dir root) "options.edn")))))
      (testing "a rerun from the saved options runs the same check"
        (mage! root components {"MBDEV_ALL_FEATURES_TOKEN" secret} "up" "--edition" "ee" "--token" "all-features")
        (reset! received nil)
        (is (re-find message (error-message! root components {} "up")))
        (is (nil? @received)))
      (testing "and so does restart"
        (is (re-find message (error-message! root components {} "restart" "backend")))
        (is (nil? @received))))))

(deftest a-component-supplies-the-token-test
  (let [supplier {:name      "token-lookup"
                  :configure (fn [settings]
                               (cond-> settings
                                 (edition/token-kind settings)
                                 (edition/supply-token (str "looked-up-" (edition/token-kind settings)))))
                  :start     (constantly nil)
                  :stop      (constantly nil)
                  :status    (constantly {:state :stopped})}]
    (doseq [[position order] {"before the backend" [0 1] "after the backend" [1 0]}]
      (testing (str "a component listed " position ", whose configure step supplies the secret")
        (fs/with-temp-dir [root {}]
          (let [received   (atom nil)
                components (mapv [supplier (recording-backend received)] order)]
            (testing "no variable is needed, and the backend gets the supplied secret"
              (mage! root components {} "up" "--edition" "ee" "--token" "pro-cloud")
              (is (= {"MB_PREMIUM_EMBEDDING_TOKEN" "looked-up-pro-cloud"} (:secret-env @received))))
            (testing "the supplied secret wins over the variable"
              (mage! root components {"MBDEV_PRO_CLOUD_TOKEN" secret} "up")
              (is (= {"MB_PREMIUM_EMBEDDING_TOKEN" "looked-up-pro-cloud"} (:secret-env @received))))
            (testing "with --token none the component is told that no token is wanted"
              (mage! root components {} "up" "--token" "none")
              (is (empty? (:secret-env @received))))))))
    (testing "a secret supplied when no token is wanted is not passed on"
      (fs/with-temp-dir [root {}]
        (let [received (atom nil)
              eager    (assoc supplier :configure #(edition/supply-token % "unwanted"))]
          (mage! root [eager (recording-backend received)] {} "up" "--edition" "ee" "--token" "none")
          (is (empty? (:secret-env @received)))
          (mage! root [eager (recording-backend received)] {} "up" "--edition" "oss" "--token" "pro-cloud")
          (is (empty? (:secret-env @received))))))))

(defn- free-slot []
  (or (first (filter (fn [slot]
                       (every? #(ports/free? (ports/port {:options {:slot slot}} %)) [:jetty :nrepl]))
                     (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has free backend ports." {}))))

(defn- wait-for-log [file text]
  (loop [tries 200]
    (let [content (if (fs/exists? file) (slurp (str file)) "")]
      (if (or (zero? tries) (str/includes? content text))
        content
        (do (Thread/sleep 50)
            (recur (dec tries)))))))

(deftest the-secret-reaches-the-process-and-nothing-else-test
  (fs/with-temp-dir [root {}]
    (let [;; A backend that prints its environment in place of the JVM, in the real containment.
          printing   (backend/component {:argv (constantly ["sh" "-c" "env; exec sleep 300"])})
          ;; A component that fails to start with the secret in its message, as a careless component could.
          failing    {:name     "failing"
                      :default? false
                      :start    (fn [{:keys [settings]}]
                                  (throw (ex-info (str "exit 1: " (pr-str (:secret-env settings))) {})))
                      :stop     (constantly nil)
                      :status   (constantly {:state :stopped})}
          components [printing failing]
          env        {"MBDEV_ALL_FEATURES_TOKEN" secret}
          dir        (instance-dir root)
          output     (atom "")
          run!       (fn [env & args] (swap! output str (apply mage! root components env args)))]
      (try
        (run! env "up" "--edition" "ee" "--token" "all-features" "--slot" (str (free-slot)))
        (testing "the process has the secret in its environment"
          (is (str/includes? (wait-for-log (fs/path dir "backend.log") "MB_PREMIUM_EMBEDDING_TOKEN=")
                             (str "MB_PREMIUM_EMBEDDING_TOKEN=" secret "\n"))))
        (testing "the environment file has it, and only the owner can read that file"
          (is (str/includes? (slurp (str (fs/path dir "env.sh")))
                             (str "export MB_PREMIUM_EMBEDDING_TOKEN='" secret "'\n")))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions (fs/path dir "env.sh"))))))
        (testing "no other file of the instance has it"
          (doseq [file ["options.edn" "settings.edn" "state.edn"]]
            (is (not (str/includes? (slurp (str (fs/path dir file))) secret)) file)))
        (testing "a rerun with the same secret leaves the backend alone, and a new secret restarts it"
          (run! env "up")
          (is (str/includes? @output "backend: unchanged"))
          (run! {"MBDEV_ALL_FEATURES_TOKEN" (str secret "-rotated")} "up")
          (is (str/includes? @output "backend: restarted"))
          (run! env "up"))
        (testing "an error message that would hold the secret has it replaced"
          (let [message (error-message! root components env "up" "--with" "failing")]
            (is (str/includes? message "Could not start failing: exit 1: "))
            (is (str/includes? message "<secret>"))
            (is (not (str/includes? message secret)))))
        (testing "nothing that up, restart, status and stop print has it"
          (run! env "restart" "backend")
          (run! {} "status")
          (run! {} "status" "--json")
          (run! {} "stop")
          (is (str/includes? @output "backend: restarted"))
          (is (not (str/includes? @output secret))))
        (finally
          (mage! root components {} "down"))))))

(deftest config-file-test
  (fs/with-temp-dir [root {}]
    (let [received   (atom nil)
          components [(recording-backend received)]
          file       (fs/path root "seed" "config.yml")
          variable   #(get-in @received [:env "MB_CONFIG_FILE_PATH"])]
      (fs/create-dirs (fs/parent file))
      (spit (str file) "version: 1\n")
      (testing "without the option the backend gets no config file"
        (mage! root components {} "up")
        (is (nil? (variable))))
      (testing "--config-file gives the backend the path of the file"
        (mage! root components {} "up" "--config-file" (str file))
        (is (= (str (fs/canonicalize file)) (variable))))
      (testing "a relative path is relative to the worktree"
        (mage! root components {} "up" "--config-file" "seed/config.yml")
        (is (= (str (fs/canonicalize file)) (variable))))
      (testing "the option is saved"
        (reset! received nil)
        (is (str/includes? (mage! root components {} "up") "Options from the last run: --config-file seed/config.yml"))
        (is (= (str (fs/canonicalize file)) (variable))))
      (testing "none on a rerun stops preseeding, and that is saved too"
        (mage! root components {} "up" "--config-file" "none")
        (is (nil? (variable)))
        (mage! root components {} "up")
        (is (nil? (variable))))
      (testing "a path that does not exist, or is a directory, is refused before anything starts"
        (reset! received nil)
        (is (re-find #"--config-file: no file at .*seed/missing\.yml"
                     (error-message! root components {} "up" "--config-file" "seed/missing.yml")))
        (is (re-find #"--config-file: no file at .*seed" (error-message! root components {} "up" "--config-file" "seed")))
        (is (nil? @received)))
      (testing "a saved path whose file has gone is refused on a rerun"
        (mage! root components {} "up" "--config-file" (str file))
        (fs/delete file)
        (is (re-find #"--config-file: no file at " (error-message! root components {} "up")))))))
