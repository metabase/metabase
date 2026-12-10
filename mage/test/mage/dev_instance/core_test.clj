(ns mage.dev-instance.core-test
  "Drives the `dev-instance` command with test components against a temporary worktree root."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.test-util :as tu]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn- new-world
  []
  (atom {:events [] :running #{}}))

(defn- events [world]
  (:events @world))

(defn- clear-events! [world]
  (swap! world assoc :events []))

(defn- component
  [world component-name & {:as extra}]
  (let [event! (fn [& event] (swap! world update :events conj (vec event)))]
    (merge {:name      component-name
            :configure (fn [settings]
                         (event! :configure component-name)
                         settings)
            :start     (fn [_]
                         (event! :start component-name)
                         (swap! world update :running conj component-name)
                         nil)
            :stop      (fn [_]
                         (event! :stop component-name)
                         (swap! world update :running disj component-name)
                         nil)
            :status    (fn [_]
                         {:state (if (contains? (:running @world) component-name) :running :stopped)})}
           extra)))

(defn- mage! [root components & args]
  (apply tu/mage! {:root root :components components} args))

(defn- error-message! [& args]
  (tu/error-message #(apply mage! args)))

(deftest up-configures-everything-then-starts-in-dependency-order-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)]
      (mage! root [(component world "frontend" :after ["backend"])
                   (component world "backend" :after ["app-db"])
                   (component world "app-db")]
             "up")
      (is (= [[:configure "app-db"] [:configure "backend"] [:configure "frontend"]
              [:start "app-db"] [:start "backend"] [:start "frontend"]]
             (events world))))))

(deftest configure-extends-the-shared-settings-test
  (fs/with-temp-dir [root {}]
    (let [world    (new-world)
          received (atom nil)]
      (mage! root [(component world "backend"
                              :after ["app-db"]
                              :start (fn [{:keys [settings]}] (reset! received settings) nil))
                   (component world "app-db"
                              :configure (fn [settings] (assoc settings :app-db/port 5432)))]
             "up")
      (testing "a start step sees what an earlier configure step added"
        (is (= 5432 (:app-db/port @received))))
      (testing "the engine supplies the worktree root, the instance directory, and the instance identity"
        (is (= (str root) (:root @received)))
        (is (= (str (tu/instance-dir root)) (:dir @received)))
        (is (str/starts-with? (:identity @received) (str (fs/file-name root) "-")))))))

(deftest a-component-with-no-start-stop-or-status-only-configures-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          received   (atom nil)
          components [{:name      "site-url"
                       :before    ["backend"]
                       :configure (fn [settings] (assoc settings :site-url "https://dev.example.com"))}
                      (component world "backend"
                                 :configure nil
                                 :start (fn [{:keys [settings]}] (reset! received settings) nil))]]
      (testing "up runs its configure step before the components it comes before, and prints no line for it"
        (let [output (mage! root components "up" "--wait")]
          (is (= "https://dev.example.com" (:site-url @received)))
          (is (str/includes? output "backend: started"))
          (is (not (str/includes? output "site-url")))))
      (testing "status does not list it"
        (is (not (str/includes? (mage! root components "status") "site-url")))
        (is (= ["backend"]
               (map :name (:components (json/parse-string (mage! root components "status" "--json") true))))))
      (testing "it has no saved state"
        (is (not (contains? (edn/read-string (slurp (str (fs/path (tu/instance-dir root) "state.edn")))) "site-url"))))
      (testing "restart refuses it"
        (is (= "site-url only configures the instance, so it cannot be restarted."
               (error-message! root components "restart" "site-url"))))
      (testing "stop and down print no line for it"
        (is (not (str/includes? (mage! root components "stop") "site-url")))
        (is (not (str/includes? (mage! root components "down") "site-url")))))))

(deftest start-stop-and-status-are-each-optional-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          event (fn [k] (fn [_] (swap! world update :events conj [k "route"]) nil))]
      (testing "a component with only a start step counts as running from its start until stop"
        (let [components [{:name "route" :start (event :start)}]]
          (is (str/includes? (mage! root components "up") "route: started"))
          (is (re-find #"route\s+running\s+ready" (mage! root components "status")))
          (is (str/includes? (mage! root components "up") "route: unchanged"))
          (is (= [[:start "route"]] (events world)))
          (is (str/includes? (mage! root components "stop") "route: stopped"))
          (is (re-find #"route\s+stopped" (mage! root components "status")))))
      (testing "a component with only a stop step is stopped by stop"
        (clear-events! world)
        (let [components [{:name "route" :stop (event :stop)}]]
          (is (str/includes? (mage! root components "up") "route: started"))
          (mage! root components "stop")
          (is (= [[:stop "route"]] (events world)))))
      (testing "a component with only a status step reports through it"
        (let [components [{:name "route" :status (constantly {:state :running :port 7})}]]
          (is (re-find #"route\s+running\s+ready\s+port=7" (mage! root components "status"))))))))

(defn- ready-after
  [world component-name n]
  (let [calls (atom 0)]
    (fn [_]
      (swap! world update :events conj [:ready? component-name])
      (<= n (swap! calls inc)))))

(deftest start-waits-for-the-ready-check-of-earlier-components-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)]
      (mage! root [(component world "backend" :configure nil :ready? (ready-after world "backend" 3))
                   (component world "frontend" :configure nil :after ["backend"] :ready? (constantly false))]
             "up")
      (testing "the frontend starts only once the backend's ready check passes"
        (is (= [[:start "backend"]
                [:ready? "backend"] [:ready? "backend"] [:ready? "backend"]
                [:start "frontend"]]
               (events world))))
      (testing "up without --wait returned although the frontend is never ready"
        (is (= #{"backend" "frontend"} (:running @world)))))))

(deftest up-wait-test
  (fs/with-temp-dir [root {}]
    (testing "up --wait returns when every component is ready"
      (let [world (new-world)
            out   (mage! root [(component world "backend" :configure nil :ready? (ready-after world "backend" 2))]
                         "up" "--wait")]
        (is (= [[:start "backend"] [:ready? "backend"] [:ready? "backend"]] (events world)))
        (is (str/includes? out "Every component is ready."))))
    (testing "up --wait fails on a timeout, and the message names the component"
      (let [world (new-world)]
        (is (re-find #"Timed out after 0.05 seconds waiting for backend to be ready"
                     (error-message! root [(component world "backend" :ready? (constantly false))]
                                     "up" "--wait" "--timeout" "0.05")))))
    (testing "a ready check that throws fails the wait at once with its message"
      (let [world (new-world)]
        (is (re-find #"backend failed its ready check: exited with status 1"
                     (error-message! root [(component world "backend"
                                                      :ready? (fn [_] (throw (ex-info "exited with status 1" {}))))]
                                     "up" "--wait")))))))

(deftest bad-component-graph-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)]
      (testing "a dependency cycle is one error, before anything is configured or started"
        (is (re-find #"Dependency cycle.*backend, frontend"
                     (error-message! root [(component world "backend" :after ["frontend"])
                                           (component world "frontend" :after ["backend"])
                                           (component world "app-db")]
                                     "up")))
        (is (= [] (events world))))
      (testing "an unknown component name is one error, before anything is configured or started"
        (is (re-find #"Unknown component \"databse\" in the :after of backend"
                     (error-message! root [(component world "backend" :after ["databse"])] "up")))
        (is (re-find #"Unknown component \"nope\" in --without"
                     (error-message! root [(component world "backend")] "up" "--without" "nope")))
        (is (= [] (events world)))))))

(defn- edition-component
  [world]
  (component world "backend"
             :options [[nil "--edition EDITION" "oss or ee" :default "oss"]]
             :configure (fn [settings] (assoc settings :edition (:edition (:options settings))))
             :restart-on :edition
             :start (fn [{:keys [settings]}]
                      (swap! world update :events conj [:start "backend" (:edition settings)])
                      (swap! world update :running conj "backend")
                      nil)))

(deftest saved-options-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(edition-component world)]]
      (testing "an option that is not given and not saved has the default its component declares"
        (mage! root components "up")
        (is (= [[:start "backend" "oss"]] (events world))))
      (testing "an option given to up is saved under local/dev-instance/"
        (mage! root components "up" "--edition" "ee")
        (is (= {:edition "ee"} (edn/read-string (slurp (str (fs/path (tu/instance-dir root) "options.edn")))))))
      (clear-events! world)
      (swap! world assoc :running #{})
      (testing "an option omitted on a rerun comes from the saved ones, and the task says which"
        (let [out (mage! root components "up")]
          (is (= [[:start "backend" "ee"]] (events world)))
          (is (str/includes? out "Options from the last run: --edition ee"))))
      (testing "an option given on a rerun replaces the saved one, and the task does not report it as saved"
        (let [out (mage! root components "up" "--edition" "oss")]
          (is (= "oss" (last (last (events world)))))
          (is (not (str/includes? out "Options from the last run"))))))))

(deftest rerun-restarts-only-changed-components-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(edition-component world)
                      (component world "frontend" :configure nil :after ["backend"] :restart-on :frontend/mode)]]
      (mage! root components "up")
      (clear-events! world)
      (testing "a rerun with the same options restarts nothing"
        (let [out (mage! root components "up")]
          (is (= [] (events world)))
          (is (str/includes? out "backend: unchanged"))))
      (testing "a rerun with a changed option restarts the component whose settings changed, and only that one"
        (let [out (mage! root components "up" "--edition" "ee")]
          (is (= [[:stop "backend"] [:start "backend" "ee"]] (events world)))
          (is (str/includes? out "backend: restarted"))
          (is (str/includes? out "frontend: unchanged"))))
      (clear-events! world)
      (testing "a component that is no longer running is started again"
        (swap! world update :running disj "frontend")
        (mage! root components "up")
        (is (= [[:start "frontend"]] (events world)))))))

(deftest with-and-without-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(component world "backend" :configure nil)
                      (component world "frontend" :configure nil :after ["backend"])
                      (component world "mise" :configure nil :default? false)]]
      (testing "a component with :default? false does not run unless --with names it"
        (mage! root components "up")
        (is (= #{"backend" "frontend"} (:running @world))))
      (testing "--without skips a component, stops it when it is running, and ignores :after edges to it"
        (mage! root components "up" "--without" "backend")
        (is (= #{"frontend"} (:running @world))))
      (testing "--without holds for one run"
        (mage! root components "up")
        (is (= #{"backend" "frontend"} (:running @world))))
      (testing "--with turns a component on, and is saved"
        (mage! root components "up" "--with" "mise")
        (mage! root components "up")
        (is (= #{"backend" "frontend" "mise"} (:running @world)))))))

(deftest with-adds-to-the-saved-list-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          received   (atom nil)
          off        #(component world % :configure nil :default? false :restart-on (constantly nil))
          components [(component world "backend"
                                 :restart-on (constantly nil)
                                 :configure  (fn [settings] (reset! received (:with (:options settings))) settings))
                      (off "mysql") (off "mongo") (off "mise")]
          saved      #(:with (edn/read-string (slurp (str (fs/path (tu/instance-dir root) "options.edn")))))
          error!     (fn [& args] (apply error-message! root components args))]
      (mage! root components "up" "--with" "mysql:oldest")
      (testing "a later --with adds to the saved values, and leaves the components of the saved ones alone"
        (clear-events! world)
        (let [out (mage! root components "up" "--with" "mongo")]
          (is (= ["mysql:oldest" "mongo"] (saved) @received))
          (is (= [[:start "mongo"]] (remove (comp #{:configure} first) (events world))))
          (is (str/includes? out "mysql: unchanged"))
          (testing "and up names the saved values that still apply"
            (is (str/includes? out "Options from the last run: --with mysql:oldest\n")))))
      (testing "a --with for a saved name replaces that value, in its place"
        (mage! root components "up" "--with" "mysql:8.4")
        (is (= ["mysql:8.4" "mongo"] (saved) @received)))
      (testing "--remove takes one name off the saved values and stops its component"
        (let [out (mage! root components "up" "--remove" "mysql")]
          (is (= ["mongo"] (saved) @received))
          (is (= #{"backend" "mongo"} (:running @world)))
          (is (str/includes? out "mysql: stopped"))
          (is (str/includes? out "Options from the last run: --with mongo\n")))
        (testing "and holds on the next run"
          (mage! root components "up")
          (is (= ["mongo"] (saved) @received))))
      (testing "--remove of a name that is not saved is an error that lists the saved names"
        (is (= "--remove mysql: mysql is not among the saved --with values, which are: mongo."
               (error! "up" "--remove" "mysql")))
        (is (str/includes? (error! "up" "--remove" "nope") "Unknown component \"nope\" in --remove")))
      (testing "one run cannot name a component twice"
        (is (= "--with names mysql twice: mysql:8.4, mysql:9. Give one value for each component."
               (error! "up" "--with" "mysql:8.4" "--with" "mysql:9")))
        (is (= "--with and --remove both name mongo." (error! "up" "--with" "mongo:7" "--remove" "mongo")))
        (is (= ["mongo"] (saved))))
      (testing "--with none with another --with clears the saved values and then adds that one"
        (mage! root components "up" "--with" "mise" "--with" "none")
        (is (= ["mise"] (saved) @received))
        (is (= #{"backend" "mise"} (:running @world))))
      (testing "--with none alone clears the saved values, and up prints no empty list of saved options"
        (mage! root components "up" "--with" "none")
        (is (= [] (saved)))
        (is (nil? @received))
        (is (= #{"backend"} (:running @world)))
        (is (not (str/includes? (mage! root components "up") "Options from the last run")))
        (is (= "--remove mise: mise is not among the saved --with values. There are none."
               (error! "up" "--remove" "mise"))))
      (testing "restart uses the saved values"
        (mage! root components "up" "--with" "mise" "--with" "mongo")
        (reset! received nil)
        (mage! root components "restart" "backend")
        (is (= ["mise" "mongo"] @received))))))

(defn- three-components [world]
  [(component world "app-db" :configure nil)
   (component world "backend" :configure nil :after ["app-db"])
   (component world "frontend" :configure nil :after ["backend"])])

(deftest stop-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components (three-components world)]
      (mage! root components "up" "--timeout" "7")
      (clear-events! world)
      (mage! root components "stop")
      (testing "stop runs in the reverse of the start order"
        (is (= [[:stop "frontend"] [:stop "backend"] [:stop "app-db"]] (events world))))
      (testing "stop keeps the saved options, and does not save the options of one run"
        (is (= {} (edn/read-string (slurp (str (fs/path (tu/instance-dir root) "options.edn")))))))
      (testing "stop succeeds, and still stops every component, when local/dev-instance/ is missing"
        (fs/delete-tree (tu/instance-dir root))
        (clear-events! world)
        (mage! root components "stop")
        (is (= [[:stop "frontend"] [:stop "backend"] [:stop "app-db"]] (events world))))
      (testing "stop succeeds when the saved files are damaged"
        (mage! root components "up")
        (doseq [file ["options.edn" "settings.edn" "state.edn"]]
          (spit (str (fs/path (tu/instance-dir root) file)) "{:cut-off"))
        (binding [*err* (java.io.StringWriter.)]
          (mage! root components "stop"))
        (is (= #{} (:running @world)))))))

(deftest stop-goes-on-after-a-failure-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components (assoc-in (three-components world) [1 :stop] (fn [_] (throw (ex-info "no such unit" {}))))]
      (mage! root components "up")
      (testing "a component that fails to stop does not keep the others running, and the error names it"
        (is (re-find #"Could not stop backend: no such unit" (error-message! root components "stop")))
        (is (= #{"backend"} (:running @world)))))))

(deftest down-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          stop-args  (atom [])
          components [(component world "app-db"
                                 :configure nil
                                 :stop (fn [ctx]
                                         (swap! stop-args conj (:down? ctx))
                                         (swap! world update :running disj "app-db")))]]
      (mage! root components "up")
      (mage! root components "stop")
      (mage! root components "up")
      (mage! root components "down")
      (testing "the stop step can tell down from stop"
        (is (= [false true] @stop-args)))
      (testing "down stops the components and removes local/dev-instance/"
        (is (= #{} (:running @world)))
        (is (not (fs/exists? (tu/instance-dir root)))))
      (testing "down succeeds when local/dev-instance/ is already missing"
        (mage! root components "down")
        (is (= [false true true] @stop-args))))))

(deftest component-state-test
  (fs/with-temp-dir [root {}]
    (let [world    (new-world)
          received (atom nil)]
      (mage! root [(component world "backend"
                              :configure nil
                              :start (fn [_]
                                       (swap! world update :running conj "backend")
                                       {:pid 4242})
                              :stop (fn [{:keys [state]}] (reset! received state)))]
             "up")
      (testing "what start returns is the component's state in a later run"
        (mage! root [(component world "backend" :stop (fn [{:keys [state]}] (reset! received state)))] "stop")
        (is (= {:pid 4242} @received))))))

(deftest status-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(component world "app-db" :configure nil)
                      (component world "backend"
                                 :configure (fn [settings] (assoc settings :backend/port 3007))
                                 :after ["app-db"]
                                 :status (fn [{:keys [settings]}]
                                           {:state (if (contains? (:running @world) "backend") :running :stopped)
                                            :port  (:backend/port settings)})
                                 :ready? (constantly false))
                      (component world "mise" :configure nil :default? false)]]
      (mage! root components "up")
      (testing "status --json reports every component with its state, readiness, and what its status step adds"
        (let [status (json/parse-string (mage! root components "status" "--json") true)]
          (is (str/starts-with? (:identity status) (str (fs/file-name root) "-")))
          (is (= [{:name "app-db" :state "running" :ready true}
                  {:name "backend" :state "running" :ready false :port 3007}
                  {:name "mise" :state "stopped" :ready false}]
                 (:components status)))))
      (testing "status prints the same as text, one component to a line"
        (is (= ["app-db    running  ready"
                "backend   running  not ready  port=3007"
                "mise      stopped"
                "No process of the instance is running."]
               (str/split-lines (mage! root components "status")))))
      (testing "a component whose status step throws is reported as unknown, with the others"
        (let [components (assoc-in components [0 :status] (fn [_] (throw (ex-info "the socket is gone" {}))))]
          (is (= [{:name "app-db" :state "unknown" :ready false :error "the socket is gone"}
                  {:name "backend" :state "running" :ready false :port 3007}
                  {:name "mise" :state "stopped" :ready false}]
                 (:components (json/parse-string (mage! root components "status" "--json") true))))
          (is (= "app-db    unknown  error=the socket is gone"
                 (first (str/split-lines (mage! root components "status")))))
          (testing "and up fails with a message that names the component"
            (is (= "Could not read the status of app-db: the socket is gone"
                   (error-message! root components "up"))))))
      (testing "status works when local/dev-instance/ is missing"
        (fs/delete-tree (tu/instance-dir root))
        (is (= ["running" "running" "stopped"]
               (map :state (:components (json/parse-string (mage! root components "status" "--json") true)))))))))

(deftest restart-advice-for-a-component-that-is-off-turns-it-on-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(component world "app-db"
                                 :configure nil
                                 :options [[nil "--app-db ENGINE" "h2 or postgres"]]
                                 :on? (fn [options] (not (contains? #{nil "h2"} (:app-db options))))
                                 :off-message "The instance uses H2. Run up --app-db postgres.")
                      (component world "cache"
                                 :configure nil
                                 :options [[nil "--cache KIND" "none or redis"]]
                                 :on? (fn [options] (= "redis" (:cache options))))
                      (component world "mise" :configure nil :default? false)]
          follow!    (fn [advice]
                       (let [pairs (re-seq #"(--[\w-]+) ([\w:-]+)" advice)]
                         (apply mage! root components "up" (mapcat rest pairs))))]
      (mage! root components "up")
      (is (= #{} (:running @world)))
      (testing "the advice for a component off by default turns it on"
        (follow! (error-message! root components "restart" "mise"))
        (is (contains? (:running @world) "mise")))
      (testing "the advice for a component that its options turn on is the component's own, and turns it on"
        (let [advice (error-message! root components "restart" "app-db")]
          (is (= "The instance uses H2. Run up --app-db postgres." advice))
          (follow! advice)
          (is (contains? (:running @world) "app-db"))))
      (testing "without advice of its own, such a component is not said to need --with"
        (is (= "cache is off under the instance's saved options, so it cannot be restarted."
               (error-message! root components "restart" "cache")))))))

(deftest restart-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(edition-component world)
                      (component world "frontend" :configure nil :after ["backend"])]]
      (mage! root components "up" "--edition" "ee")
      (clear-events! world)
      (testing "restart restarts one component, from the saved options"
        (mage! root components "restart" "backend")
        (is (= [[:stop "backend"] [:start "backend" "ee"]] (events world))))
      (testing "restart needs the name of a known component"
        (is (re-find #"Unknown component \"backnd\"" (error-message! root components "restart" "backnd")))
        (is (re-find #"restart takes one component name" (error-message! root components "restart"))))
      (testing "restart does not take options that up saves"
        (is (re-find #"restart uses the saved options"
                     (error-message! root components "restart" "backend" "--edition" "oss")))))))

(defn- web
  [world & labels]
  (component world "web"
             :configure (fn [settings]
                          (swap! world update :events conj [:configure "web"])
                          (assoc settings :web-ports (mapv #(ports/port settings "web" %) labels)))
             :start     (fn [{:keys [settings]}]
                          (swap! world update :events conj [:start "web" (:web-ports settings)])
                          (swap! world update :running conj "web")
                          nil)))

(defn- up-with-ports!
  [root components start & args]
  (apply tu/mage! {:root root :components components :port-opts {:random-start (constantly start)
                                                                 :free?        (constantly true)}}
         "up" args))

(defn- started-ports [world]
  (last (last (filter (comp #{:start} first) (events world)))))

(deftest ports-are-chosen-and-kept-until-down-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(web world :http :admin)]]
      (testing "each label gets a port of its own, from the start of the search"
        (up-with-ports! root components 20000)
        (is (= [20000 20001] (started-ports world))))
      (testing "a rerun, and an up after stop, keep the ports"
        (up-with-ports! root components 25000)
        (mage! root components "stop")
        (up-with-ports! root components 25000)
        (is (= [20000 20001] (started-ports world))))
      (testing "a component that is off for a run has its port again in the next"
        (up-with-ports! root components 25000 "--without" "web")
        (up-with-ports! root components 25000)
        (is (= [20000 20001] (started-ports world))))
      (testing "after down, the ports are chosen anew"
        (mage! root components "down")
        (up-with-ports! root components 25000)
        (is (= [25000 25001] (started-ports world)))))))

(deftest a-saved-port-that-is-taken-is-a-clash-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          components [(web world :http)]]
      (up-with-ports! root components 20000)
      (mage! root components "stop")
      (clear-events! world)
      (let [message (tu/error-message #(tu/mage! {:root       root
                                                  :components components
                                                  :port-opts  {:random-start (constantly 25000)
                                                               :free?        (constantly false)}}
                                                 "up"))]
        (testing "up reports the saved port, and starts nothing"
          (is (re-find #"This port is already in use: 20000 \(web http\)" message))
          (is (not-any? (comp #{:start} first) (events world))))
        (testing "the instance keeps the port"
          (up-with-ports! root components 25000)
          (is (= [20000] (started-ports world))))))))

(deftest a-component-pins-ports-test
  (fs/with-temp-dir [root {}]
    (let [world      (new-world)
          pin        (fn [pinned]
                       {:name  "fixed"
                        :ports (fn [settings]
                                 (swap! world update :events conj [:ports "fixed" (:identity settings)])
                                 pinned)})
          components [(web world :http :admin) (pin {"web" {:http 3007}})]]
      (testing "the :ports function runs before any configure step, with the settings"
        (up-with-ports! root components 20000)
        (is (= [:ports :configure :start] (map first (events world))))
        (is (str/starts-with? (last (first (events world))) (str (fs/file-name root) "-"))))
      (testing "the pinned port is the one the component gets, and the other is chosen"
        (is (= [3007 20000] (started-ports world))))
      (testing "status shows where each port came from"
        (is (re-find #"(?m)^Ports:\n  20000  web admin  assigned\n  3007   web http   pinned by fixed$"
                     (mage! root components "status")))
        (is (= [{:component "web" :label "admin" :port 20000 :source "assigned"}
                {:component "web" :label "http" :port 3007 :source "pinned" :pinned-by "fixed"}]
               (:ports (json/parse-string (mage! root components "status" "--json") true)))))
      (testing "a pin wins over the saved port"
        (up-with-ports! root [(web world :http :admin) (pin {"web" {:http 3007 :admin 3008}})] 20000)
        (is (= [3007 3008] (started-ports world))))
      (testing "without the pinning component, its pins do not apply"
        (clear-events! world)
        (up-with-ports! root components 20000 "--without" "fixed")
        (is (not-any? (comp #{:ports} first) (events world))))
      (testing "a faulty pin is an error before anything is configured or started"
        (mage! root components "down")
        (clear-events! world)
        (doseq [[pinned message]
                {{"wbe" {:http 3007}}             #"fixed pins a port of \"wbe\", which is not a component"
                 {"web" {:http 3007 :admin 3007}} #"The port 3007 is pinned for two uses"
                 {"web" [3007]}                   #"The :ports of fixed must return a map"}]
          (clear-events! world)
          (is (re-find message (tu/error-message #(up-with-ports! root [(web world :http :admin) (pin pinned)] 20000))))
          (is (= [:ports] (map first (events world))))))
      (testing "a :ports function that returns nil pins nothing"
        (up-with-ports! root [(web world :http) (pin nil)] 20000)
        (is (= [20000] (started-ports world)))
        (mage! root components "down"))
      (testing "a pin whose label the component never asks for is an error before anything starts"
        (clear-events! world)
        (is (re-find #"fixed pins the port :htp of web, and web has no port with that label"
                     (tu/error-message
                      #(up-with-ports! root [(web world :http :admin) (pin {"web" {:htp 3007}})] 20000))))
        (is (not-any? (comp #{:start} first) (events world)))
        (is (not (fs/exists? (fs/path (tu/instance-dir root) "settings.edn")))))
      (testing "a :ports function that throws is an error that names the component"
        (is (= "Could not read the pinned ports of fixed: no table"
               (tu/error-message
                #(up-with-ports! root
                                 [(web world :http) {:name  "fixed"
                                                     :ports (fn [_] (throw (ex-info "no table" {})))}]
                                 20000)))))
      (testing "a configure step that asks for a port of a component that does not exist is an error"
        (is (= "Could not configure web: web asks for a port of \"wbe\", which is not a component."
               (tu/error-message
                #(up-with-ports! root
                                 [(component world "web" :configure (fn [settings]
                                                                      (ports/port settings "wbe" :http)
                                                                      settings))]
                                 20000)))))
      (testing "a configure step that does not return the settings it was given is an error"
        (is (= "A configure step did not return the settings that it was given."
               (tu/error-message
                #(up-with-ports! root [(component world "web" :configure (constantly {}))] 20000))))))))

(deftest component-maps-are-checked-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)]
      (testing "a key that is not a key of a component map is an error that names the component and the key"
        (is (re-find #"A built-in component is faulty: \"web\" has the key :strat, which is not a key of a component"
                     (error-message! root [(component world "web" :strat identity)] "up"))))
      (testing "a value of the wrong type is an error that names the component and the key"
        (doseq [[k value expected] [[:after "backend" "a vector of component names"]
                                    [:default? "no" "true or false"]
                                    [:ports {"web" {:http 3007}} "a function"]
                                    [:off-message 7 "a string"]
                                    [:options ["--x"] "a vector of clojure.tools.cli option specs"]]]
          (is (= (str "A built-in component is faulty: the " k " of \"web\" must be " expected ".")
                 (error-message! root [(component world "web" k value)] "up")))))
      (testing "nothing was configured"
        (is (= [] (events world))))
      (testing "the built-in components pass"
        (is (not (str/includes? (mage! root (dev-instance/built-in-components) "--help") "faulty")))))))

(deftest unknown-subcommand-test
  (fs/with-temp-dir [root {}]
    (is (re-find #"Unknown subcommand \"start\"" (error-message! root [] "start")))
    (is (re-find #"No subcommand given" (error-message! root [])))
    (is (re-find #"Unknown option: \"--nope\"" (error-message! root [] "up" "--nope")))))

(deftest root-option-test
  (testing "without --root, the instance is that of the worktree that holds the task"
    (is (= [u/project-root-directory ["up" "--wait"]]
           (#'dev-instance/root-and-args ["up" "--wait"])))
    (is (= [u/project-root-directory []]
           (#'dev-instance/root-and-args []))))
  (fs/with-temp-dir [parent {}]
    (let [root (fs/create-dirs (fs/path parent "session"))
          link (fs/create-sym-link (fs/path parent "link") root)]
      (testing "a leading --root names the worktree, by the path that the worktree's own task would use"
        (doseq [given [root link (fs/path link ".")]]
          (is (= [(str (fs/canonicalize root)) ["status" "--json"]]
                 (#'dev-instance/root-and-args ["--root" (str given) "status" "--json"]))
              (str given))))
      (testing "a --root that is not a directory is an error"
        (doseq [args [["--root"] ["--root" (str (fs/path parent "missing")) "up"]]]
          (is (re-find #"--root needs the path of a worktree"
                       (str (tu/error-message #(#'dev-instance/root-and-args args))))
              (pr-str args)))))))
