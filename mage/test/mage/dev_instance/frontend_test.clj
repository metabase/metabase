(ns mage.dev-instance.frontend-test
  "Drives the `dev-instance` command with the backend and frontend components, with small stand-in commands in
  place of the JVM and the bundler. The stand-ins run in the real containment."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.frontend :as frontend]
   [mage.dev-instance.ports :as ports])
  (:import
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(def ^:private bb
  "The Babashka that runs the tests, to run the stand-ins with."
  (or (some-> (.orElse (.command (.info (java.lang.ProcessHandle/current))) nil) str)
      (some-> (fs/which "bb") str)
      "bb"))

(def ^:private backend-stand-in
  "A backend whose command answers every request with status 200 on the backend's port."
  (backend/component
   {:argv (constantly [bb "-e" (str "(require '[org.httpkit.server :as server])"
                                    "(server/run-server (fn [_] {:status 200 :body \"ok\"})"
                                    "                   {:port (parse-long (System/getenv \"MB_JETTY_PORT\"))})"
                                    "@(promise)")])}))

(def ^:private frontend-stand-in
  "A frontend whose command says which mode it was started in, serves on the dev server's port in hot mode, and
  then writes the page."
  (frontend/component
   {:argv (fn [settings]
            [bb "-e" (str "(require '[org.httpkit.server :as server] '[babashka.fs :as fs])"
                          "(println \"mode\" " (pr-str (name (:frontend-mode settings))) ")"
                          "(println \"edition\" (System/getenv \"MB_EDITION\"))"
                          "(when-let [port (System/getenv \"MB_FRONTEND_DEV_PORT\")]"
                          "  (server/run-server (fn [_] {:status 200 :body \"js\"}) {:port (parse-long port)}))"
                          "(fs/create-dirs \"resources/frontend_client\")"
                          "(spit \"resources/frontend_client/index.html\" \"page\")"
                          "@(promise)")])}))

(def ^:private components [backend-stand-in frontend-stand-in])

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

(defn- status!
  "What `status --json` reports: `:processes`, and `:components` as a map of name to status."
  [root components]
  (-> (json/parse-string (mage! root components "status" "--json") true)
      (update :components #(into {} (map (juxt :name identity)) %))))

(defn- instance-dir [root]
  (fs/path root "local" "dev-instance"))

(defn- env-file [root]
  (slurp (str (fs/path (instance-dir root) "env.sh"))))

(defn- free-slot
  "A slot in which the backend's and the frontend's ports are free on this machine."
  []
  (or (first (filter (fn [slot]
                       (every? #(ports/free? (ports/port {:options {:slot slot}} %))
                               [:jetty :nrepl :frontend-dev]))
                     (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has free backend and frontend ports." {}))))

(defn- do-with-instance!
  "Calls `(f root)` with a new worktree root, and takes the instance of that root down afterwards."
  [components f]
  (fs/with-temp-dir [root {}]
    (try
      (f root)
      (finally
        (mage! root components "down")))))

(defn- setting
  "A component that sets the settings key `k` to the current value of the atom `value` in its configure step,
  when that value is not nil."
  [k value]
  {:name      "setting"
   :configure (fn [settings] (cond-> settings (some? @value) (assoc k @value)))
   :start     (constantly nil)
   :stop      (constantly nil)
   :status    (constantly {:state :stopped})})

(deftest hot-mode-is-the-default-test
  (let [slot (free-slot)
        port (+ 8080 slot)]
    (do-with-instance!
     components
     (fn [root]
       (let [dir (instance-dir root)]
         (testing "up starts the backend and the frontend, and --wait returns once both are ready"
           (let [out (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30")]
             (is (str/includes? out "backend: started"))
             (is (str/includes? out "frontend: started"))
             (is (str/includes? out "Every component is ready."))))
         (testing "status reports the mode and the dev server's port, and one process for each component"
           (let [{:keys [components processes]} (status! root components)]
             (is (= {:name "frontend" :state "running" :ready true :mode "hot" :port port
                     :log  (str (fs/path dir "frontend.log"))}
                    (get components "frontend")))
             (is (= "running" (:state (get components "backend"))))
             (is (= 2 (count processes)))))
         (testing "the instance's environment has the dev server's port, which the backend also reads"
           (is (str/includes? (env-file root) (str "export MB_FRONTEND_DEV_PORT='" port "'\n"))))
         (testing "the frontend has its own log file, and logs frontend prints it"
           (is (= "mode hot\nedition oss\n" (slurp (str (fs/path dir "frontend.log")))))
           (is (= "mode hot\nedition oss\n" (mage! root components "logs" "frontend"))))
         (testing "restart backend leaves the frontend running"
           (let [pids-of (fn []
                           (into {}
                                 (map (juxt #(if (str/includes? (:command %) "MB_JETTY_PORT") :backend :frontend)
                                            :pid))
                                 (:processes (status! root components))))
                 before  (pids-of)
                 out     (mage! root components "restart" "backend" "--wait" "--timeout" "30")
                 after   (pids-of)]
             (is (str/includes? out "backend: restarted"))
             (is (= (:frontend before) (:frontend after)))
             (is (not= (:backend before) (:backend after)))))
         (testing "stop leaves no process of the instance, and the dev server's port is free again"
           (mage! root components "stop")
           (is (= [] (:processes (status! root components))))
           (is (true? (ports/free? port)))))))))

(deftest disk-mode-by-option-test
  (let [slot (free-slot)]
    (do-with-instance!
     components
     (fn [root]
       (with-open [_dev-server-port (ServerSocket. (+ 8080 slot))]
         (testing "up --frontend-mode disk starts the build, and does not need the dev server's port"
           (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30" "--frontend-mode" "disk"))
         (testing "status reports the mode, and no port"
           (is (= {:name "frontend" :state "running" :ready true :mode "disk"}
                  (dissoc (get (:components (status! root components)) "frontend") :log))))
         (testing "the build was started in disk mode, with no dev server port in its environment"
           (is (= "mode disk\nedition oss\n" (mage! root components "logs" "frontend")))
           (is (not (str/includes? (env-file root) "MB_FRONTEND_DEV_PORT"))))
         (testing "the mode is saved, so a rerun without the option changes nothing"
           (let [out (mage! root components "up")]
             (is (str/includes? out "Options from the last run: --frontend-mode disk"))
             (is (str/includes? out "frontend: unchanged")))))))
    (testing "another mode is refused"
      (fs/with-temp-dir [root {}]
        (is (re-find #"--frontend-mode.*must be hot or disk"
                     (error-message! root components "up" "--frontend-mode" "warm")))))))

(deftest a-configure-step-sets-the-mode-test
  (let [mode       (atom :disk)
        components [(setting :frontend-mode mode) backend-stand-in frontend-stand-in]
        slot       (free-slot)]
    (do-with-instance!
     components
     (fn [root]
       (testing "a component that configures before the frontend chooses build-to-disk mode"
         (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30")
         (is (= "disk" (:mode (get (:components (status! root components)) "frontend"))))
         (is (= "mode disk\nedition oss\n" (mage! root components "logs" "frontend"))))
       (testing "its choice wins over the option"
         (is (str/includes? (mage! root components "up" "--frontend-mode" "hot") "frontend: unchanged")))
       (testing "when it no longer sets the mode, the option decides, and the frontend restarts in that mode"
         (reset! mode nil)
         (is (str/includes? (mage! root components "up" "--wait" "--timeout" "30") "frontend: restarted"))
         (is (= "hot" (:mode (get (:components (status! root components)) "frontend")))))
       (testing "a mode that does not exist fails the configure step"
         (reset! mode :warm)
         (is (re-find #"Could not configure frontend: the frontend mode is :warm, and must be :hot or :disk"
                      (error-message! root components "up"))))))))

(deftest no-frontend-and-no-backend-test
  (let [slot (free-slot)]
    (do-with-instance!
     components
     (fn [root]
       (testing "--no-frontend leaves the frontend out"
         (let [out (mage! root components "up" "--wait" "--slot" (str slot) "--timeout" "30" "--no-frontend")]
           (is (str/includes? out "backend: started"))
           (is (not (str/includes? out "frontend"))))
         (let [{:keys [components processes]} (status! root components)]
           (is (= "stopped" (:state (get components "frontend"))))
           (is (= "running" (:state (get components "backend"))))
           (is (= 1 (count processes)))))
       (mage! root components "stop")
       (testing "--no-backend leaves the backend out"
         (let [out (mage! root components "up" "--wait" "--timeout" "30" "--no-backend")]
           (is (str/includes? out "frontend: started"))
           (is (not (str/includes? out "backend"))))
         (let [{:keys [components processes]} (status! root components)]
           (is (= "running" (:state (get components "frontend"))))
           (is (= "stopped" (:state (get components "backend"))))
           (is (= 1 (count processes)))))
       (testing "the two options are for one run: the next up starts the backend too"
         (let [out (mage! root components "up" "--wait" "--timeout" "30")]
           (is (str/includes? out "backend: started"))
           (is (str/includes? out "frontend: unchanged"))))))))

(deftest each-component-restarts-on-the-variables-it-reads-test
  (let [extra-env  (atom nil)
        components [{:name      "setting"
                     :configure (fn [settings] (update settings :env merge @extra-env))
                     :start     (constantly nil)
                     :stop      (constantly nil)
                     :status    (constantly {:state :stopped})}
                    backend-stand-in
                    frontend-stand-in]]
    (do-with-instance!
     components
     (fn [root]
       (mage! root components "up" "--wait" "--slot" (str (free-slot)) "--timeout" "30")
       (testing "a variable that only the backend reads restarts only the backend"
         (swap! extra-env assoc "MB_SITE_NAME" "mine")
         (let [out (mage! root components "up" "--wait" "--timeout" "30")]
           (is (str/includes? out "backend: restarted"))
           (is (str/includes? out "frontend: unchanged"))))
       (testing "a variable that only the frontend reads restarts only the frontend"
         (swap! extra-env assoc "MB_FRONTEND_DEV_HOST" "0.0.0.0")
         (let [out (mage! root components "up" "--wait" "--timeout" "30")]
           (is (str/includes? out "backend: unchanged"))
           (is (str/includes? out "frontend: restarted"))))
       (testing "a variable that both read restarts both"
         (swap! extra-env assoc "MB_EDITION" "ee")
         (let [out (mage! root components "up" "--wait" "--timeout" "30")]
           (is (str/includes? out "backend: restarted"))
           (is (str/includes? out "frontend: restarted"))
           (is (= "mode hot\nedition ee\n" (mage! root components "logs" "frontend")))))
       (testing "a change of mode restarts the frontend, and the backend, which reads the dev server's port"
         (let [out (mage! root components "up" "--wait" "--timeout" "30" "--frontend-mode" "disk")]
           (is (str/includes? out "backend: restarted"))
           (is (str/includes? out "frontend: restarted"))))))))

(deftest readiness-test
  (testing "a page left by an earlier build does not make the frontend ready"
    (let [components [(frontend/component {:argv (constantly ["sleep" "300"])})]]
      (do-with-instance!
       components
       (fn [root]
         (fs/create-dirs (fs/path root "resources" "frontend_client"))
         (spit (str (fs/path root "resources" "frontend_client" "index.html")) "old page")
         (is (re-find #"Timed out after 0.5 seconds waiting for frontend to be ready"
                      (error-message! root components "up" "--wait" "--slot" (str (free-slot)) "--timeout" "0.5")))
         (is (false? (:ready (get (:components (status! root components)) "frontend"))))))))
  (testing "a frontend whose process exits fails the wait at once, and the message points at the log"
    (let [components [(frontend/component {:argv (constantly ["sh" "-c" "echo no bun; exit 127"])})]]
      (do-with-instance!
       components
       (fn [root]
         (is (re-find #"frontend failed its ready check: its process has exited\. The reason is in .*frontend\.log"
                      (error-message! root components "up" "--wait" "--slot" (str (free-slot)) "--timeout" "30")))
         (is (= "no bun\n" (mage! root components "logs" "frontend"))))))))
