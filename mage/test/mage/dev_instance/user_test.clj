(ns mage.dev-instance.user-test
  "Drives the `dev-instance` command with component files and a `config.edn` in a temporary user directory."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.backend :as backend]
   [mage.dev-instance.containment :as containment]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.frontend :as frontend]
   [mage.dev-instance.ports :as ports]
   [mage.dev-instance.user :as user]))

(set! *warn-on-reflection* true)

(defn- mage!
  "Runs the command with `args` and the user directory `user-dir`. Returns what it printed."
  [root user-dir components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args       (vec args)
                                 :root       (str root)
                                 :user-dir   (some-> user-dir str)
                                 :components components
                                 :env        {}
                                 :poll-ms    1})))

(defn- error-message!
  "The message of the error that the command stops with, or nil when it does not fail."
  [root user-dir components & args]
  (try
    (apply mage! root user-dir components args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- write-config! [user-dir config]
  (spit (str (fs/path user-dir "config.edn")) (pr-str config)))

(defn- write-file! [user-dir file-name & forms]
  (spit (str (fs/path user-dir file-name)) (str/join "\n" (map pr-str forms))))

(defn- journal
  "The lines that the components have written to the journal in the worktree `root`, in order."
  [root]
  (let [file (fs/path root "journal.txt")]
    (if (fs/exists? file) (fs/read-all-lines file) [])))

(defn- clear-journal! [root]
  (fs/delete-if-exists (fs/path root "journal.txt")))

(defn- journal-component
  "A component named `component-name` that writes each of its calls to the journal in the worktree."
  [component-name & {:as extra}]
  (let [write! (fn [settings step]
                 (spit (str (fs/path (:root settings) "journal.txt")) (str step " " component-name "\n") :append true))]
    (merge {:name      component-name
            :configure (fn [settings] (write! settings "configure") settings)
            :start     (fn [{:keys [settings]}] (write! settings "start") nil)
            :stop      (fn [{:keys [settings]}] (write! settings "stop") nil)
            :status    (constantly {:state :stopped})}
           extra)))

(defn- journal-file-forms
  "The forms of a component file whose component is named `component-name`, has the keys of `extra`, and writes
  each of its calls to the journal in the worktree. It counts as running while its marker file exists."
  [component-name extra]
  [(list 'ns (symbol (str "user-test." component-name)) '(:require [babashka.fs :as fs]))
   (list 'def 'component-name component-name)
   '(defn write! [settings step]
      (spit (str (fs/path (:root settings) "journal.txt")) (str step " " component-name "\n") :append true))
   '(defn marker [settings]
      (fs/path (:root settings) (str component-name ".running")))
   (merge '{:name      component-name
            :configure (fn [settings] (write! settings "configure") settings)
            :start     (fn [{:keys [settings]}]
                         (write! settings "start")
                         (spit (str (marker settings)) "")
                         nil)
            :stop      (fn [{:keys [settings down?]}]
                         (write! settings (if down? "down" "stop"))
                         (fs/delete-if-exists (marker settings)))
            :status    (fn [{:keys [settings]}]
                         {:state  (if (fs/exists? (marker settings)) :running :stopped)
                          :marker (str (fs/file-name (marker settings)))})}
          extra)])

(defn- write-journal-file! [user-dir component-name & {:as extra}]
  (apply write-file! user-dir (str component-name ".clj") (journal-file-forms component-name extra)))

(defn- saved [root file]
  (edn/read-string (slurp (str (fs/path root "local" "dev-instance" file)))))

(deftest a-user-component-takes-part-in-every-subcommand-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-journal-file! user-dir "route")
      (write-config! user-dir {:components ["route.clj"]})
      (testing "up configures and starts it"
        (is (str/includes? (mage! root user-dir [] "up") "route: started"))
        (is (= ["configure route" "start route"] (journal root))))
      (testing "status reports it, with the keys of its own status step"
        (is (re-find #"route\s+running\s+ready\s+marker=route.running" (mage! root user-dir [] "status")))
        (is (= [{:name "route" :state "running" :ready true :marker "route.running"}]
               (:components (json/parse-string (mage! root user-dir [] "status" "--json") true)))))
      (testing "a rerun of up leaves it alone"
        (is (str/includes? (mage! root user-dir [] "up") "route: unchanged")))
      (testing "restart stops and starts it"
        (clear-journal! root)
        (mage! root user-dir [] "restart" "route")
        (is (= ["configure route" "stop route" "start route"] (journal root))))
      (testing "stop stops it"
        (clear-journal! root)
        (mage! root user-dir [] "stop")
        (is (= ["stop route"] (journal root)))
        (is (re-find #"route\s+stopped" (mage! root user-dir [] "status"))))
      (testing "down tells it that the instance is being removed"
        (mage! root user-dir [] "up")
        (clear-journal! root)
        (mage! root user-dir [] "down")
        (is (= ["down route"] (journal root)))))))

(defn- free-slot
  "A slot in which the backend's ports are free on this machine."
  []
  (or (first (filter (fn [slot]
                       (every? #(ports/free? (ports/port {:options {:slot slot}} %)) [:jetty :nrepl]))
                     (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has free backend ports." {}))))

(deftest a-user-component-supplies-settings-that-built-in-components-use-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (let [received (atom {})
            record   (fn [component-name]
                       {:start  (fn [{:keys [settings]}] (swap! received assoc component-name settings) nil)
                        :stop   (constantly nil)
                        :status (constantly {:state :stopped})})]
        (write-file! user-dir "proxy.clj"
                     '(ns user-test.proxy (:require [mage.dev-instance.edition :as edition]))
                     '{:name      "proxy"
                       :before    ["backend" "frontend"]
                       :configure (fn [settings]
                                    (-> settings
                                        (assoc :frontend-mode :disk)
                                        (assoc-in [:env "MB_SITE_URL"] "https://dev.example.com")
                                        (edition/supply-token "a-secret-from-a-secret-store")))
                       :start     (constantly nil)
                       :stop      (constantly nil)
                       :status    (constantly {:state :stopped})})
        (write-config! user-dir {:components ["proxy.clj"]})
        (mage! root user-dir [(backend/component (record "backend")) (frontend/component (record "frontend"))]
               "up" "--edition" "ee" "--token" "all-features" "--slot" (str (free-slot)))
        (testing "the backend gets the public site URL and the token secret"
          (is (= "https://dev.example.com" (get-in @received ["backend" :env "MB_SITE_URL"])))
          (is (= "a-secret-from-a-secret-store"
                 (get-in @received ["backend" :secret-env "MB_PREMIUM_EMBEDDING_TOKEN"]))))
        (testing "the frontend runs in the mode the component chose, although the option says hot"
          (is (= :disk (get-in @received ["frontend" :frontend-mode])))
          (is (= "hot" (get-in @received ["frontend" :options :frontend-mode])))
          (is (nil? (get-in @received ["frontend" :ports "frontend"]))))))))

(deftest a-user-component-comes-after-or-before-a-built-in-one-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-journal-file! user-dir "early" :before ["backend"])
      (write-journal-file! user-dir "late" :after ["backend"])
      (write-config! user-dir {:components ["late.clj" "early.clj"]})
      (let [ready-calls (atom 0)
            components  [(journal-component "backend" :ready? (fn [_] (<= 3 (swap! ready-calls inc))))]]
        (testing "configure and start run in the declared order"
          (mage! root user-dir components "up")
          (is (= ["configure early" "configure backend" "configure late"
                  "start early" "start backend" "start late"]
                 (journal root))))
        (testing "the component that comes after the backend started only once the backend was ready"
          (is (= 3 @ready-calls)))
        (testing "stop runs in the reverse order"
          (clear-journal! root)
          (mage! root user-dir components "stop")
          (is (= ["stop late" "stop backend" "stop early"] (journal root))))))
    (testing "the backend waits for the ready check of a component that is declared to come before it"
      (fs/with-temp-dir [user-dir {}]
        (write-file! user-dir "slow.clj"
                     '(ns user-test.slow (:require [babashka.fs :as fs]))
                     '(def calls (atom 0))
                     '{:name   "slow"
                       :before ["backend"]
                       :start  (constantly nil)
                       :stop   (constantly nil)
                       :status (constantly {:state :stopped})
                       :ready? (fn [{:keys [settings]}]
                                 (spit (str (fs/path (:root settings) "journal.txt")) "ready? slow\n" :append true)
                                 (<= 2 (swap! calls inc)))})
        (write-config! user-dir {:components ["slow.clj"]})
        (clear-journal! root)
        (mage! root user-dir [(journal-component "backend" :configure nil)] "up")
        (is (= ["ready? slow" "ready? slow" "start backend"] (journal root)))))
    (testing "a name that no component has is an error"
      (fs/with-temp-dir [user-dir {}]
        (write-journal-file! user-dir "early" :before ["bakcend"])
        (write-config! user-dir {:components ["early.clj"]})
        (is (re-find #"Unknown component \"bakcend\" in the :before of early"
                     (error-message! root user-dir [(journal-component "backend")] "up")))))))

(deftest a-component-file-yields-several-components-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (let [file    (str (fs/path user-dir "proxy.clj"))
            backend [(journal-component "backend")]]
        (write-file! user-dir "proxy.clj"
                     '(ns user-test.proxy-pair (:require [babashka.fs :as fs]))
                     '(defn write! [settings line]
                        (spit (str (fs/path (:root settings) "journal.txt")) (str line "\n") :append true))
                     '[{:name      "proxy-settings"
                        :before    ["backend"]
                        :configure (fn [settings] (write! settings "configure proxy-settings") settings)}
                       {:name  "proxy-route"
                        :after ["backend"]
                        :start (fn [{:keys [settings]}] (write! settings "start proxy-route") nil)
                        :stop  (fn [{:keys [settings]}] (write! settings "stop proxy-route") nil)}])
        (write-config! user-dir {:components ["proxy.clj"]})
        (testing "each takes its own place in the order"
          (let [output (mage! root user-dir backend "up")]
            (is (= ["configure proxy-settings" "configure backend" "start backend" "start proxy-route"]
                   (journal root)))
            (is (str/includes? output "proxy-route: started"))
            (is (not (str/includes? output "proxy-settings")))))
        (testing "stop stops the one that comes after the backend first"
          (clear-journal! root)
          (mage! root user-dir backend "stop")
          (is (= ["stop proxy-route" "stop backend"] (journal root))))
        (testing "an element that is not a component is one error that names the file"
          (spit file "[{:name \"a\"} 7]")
          (is (= (str "The component file " file " does not yield a component: its last form must be a component map,"
                      " or a vector of component maps.")
                 (error-message! root user-dir [] "up"))))
        (testing "a step that is not a function is an error"
          (spit file "{:name \"a\" :start 7}")
          (is (= (str "The component file " file " does not yield a component: the :start of \"a\" must be a function.")
                 (error-message! root user-dir [] "up"))))
        (testing "two components of one file with the same name are an error"
          (spit file "[{:name \"a\"} {:name \"a\"}]")
          (is (str/includes? (error-message! root user-dir [] "up") "yields a component named \"a\"")))))))

(defn- option-component
  "A component with a saved option `--flavor`, whose declared default is plain, that keeps the options of its
  last start in `received`."
  [received]
  {:name    "backend"
   :options [[nil "--flavor FLAVOR" "A flavor" :default "plain" :validate [#{"plain" "sweet" "sour"} "must be a flavor"]]]
   :start   (fn [{:keys [settings]}] (reset! received (:options settings)) nil)
   :stop    (constantly nil)
   :status  (constantly {:state :stopped})})

(deftest default-options-test
  (fs/with-temp-dir [user-dir {}]
    (write-config! user-dir {:options ["--flavor" "sweet"]})
    (let [received   (atom nil)
          components [(option-component received)]]
      (fs/with-temp-dir [root {}]
        (testing "a default option applies when the flag is omitted and nothing is saved, and up says so"
          (let [output (mage! root user-dir components "up")]
            (is (= "sweet" (:flavor @received)))
            (is (str/includes? output (str "Options from " (fs/path user-dir "config.edn") ": --flavor sweet")))))
        (testing "a default option is not saved"
          (is (= {} (saved root "options.edn"))))
        (testing "a flag overrides it"
          (mage! root user-dir components "up" "--flavor" "sour")
          (is (= "sour" (:flavor @received))))
        (testing "a saved option overrides it"
          (let [output (mage! root user-dir components "up")]
            (is (= "sour" (:flavor @received)))
            (is (not (str/includes? output "config.edn")))))
        (testing "restart uses it"
          (mage! root user-dir components "down")
          (mage! root user-dir components "up")
          (reset! received nil)
          (mage! root user-dir components "restart" "backend")
          (is (= "sweet" (:flavor @received)))))
      (fs/with-temp-dir [root {}]
        (testing "without a user directory the declared default applies"
          (mage! root nil components "up")
          (is (= "plain" (:flavor @received)))))
      (fs/with-temp-dir [root {}]
        (testing "a value that the option refuses is an error that names config.edn"
          (write-config! user-dir {:options ["--flavor" "salty"]})
          (is (re-find #"config\.edn.*--flavor.*must be a flavor" (error-message! root user-dir components "up"))))
        (testing "an option that applies to one run cannot be a default"
          (write-config! user-dir {:options ["--wait"]})
          (is (re-find #"config\.edn.*--wait" (error-message! root user-dir components "up"))))
        (testing "a word that is not an option is an error"
          (write-config! user-dir {:options ["up"]})
          (is (re-find #"config\.edn.*\"up\"" (error-message! root user-dir components "up"))))
        (testing "--remove cannot be a default"
          (write-config! user-dir {:options ["--remove" "backend"]})
          (is (re-find #"config\.edn.*--remove" (error-message! root user-dir components "up"))))))))

(deftest default-with-values-combine-with-the-saved-ones-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-config! user-dir {:options ["--with" "route" "--with" "mysql:oldest"]})
      (let [received   (atom nil)
            off        (fn [component-name]
                         {:name component-name :default? false :start (constantly nil) :stop (constantly nil)})
            components [{:name      "backend"
                         :configure (fn [settings] (reset! received (:with (:options settings))) settings)}
                        (off "route") (off "mysql") (off "mongo")]
            up!        (fn [& args] (apply mage! root user-dir components "up" args))
            from-user  (str "Options from " (fs/path user-dir "config.edn") ":")]
        (testing "the default values apply, and up says so"
          (is (str/includes? (up!) (str from-user " --with route --with mysql:oldest\n")))
          (is (= ["route" "mysql:oldest"] @received))
          (is (= {} (saved root "options.edn"))))
        (testing "a --with adds to them"
          (is (str/includes? (up! "--with" "mongo") (str from-user " --with route --with mysql:oldest\n")))
          (is (= ["route" "mysql:oldest" "mongo"] @received))
          (is (= {:with ["mongo"]} (saved root "options.edn"))))
        (testing "a --with for the name of a default value replaces it"
          (let [output (up! "--with" "mysql:8.4")]
            (is (str/includes? output (str from-user " --with route\n")))
            (is (str/includes? output "Options from the last run: --with mongo\n")))
          (is (= ["route" "mysql:8.4" "mongo"] @received)))
        (testing "--remove takes a default value off this instance, on this run and the next"
          (up! "--remove" "route")
          (is (= ["mysql:8.4" "mongo"] @received))
          (let [output (up!)]
            (is (not (str/includes? output from-user)))
            (is (str/includes? output "Options from the last run: --remove route --with mongo --with mysql:8.4\n")))
          (is (= ["mysql:8.4" "mongo"] @received)))
        (testing "a --with brings it back"
          (up! "--with" "route")
          (is (= ["route" "mysql:8.4" "mongo"] @received)))
        (testing "--with none clears the default values too, for this instance"
          (up! "--with" "none")
          (is (nil? @received))
          (up!)
          (is (nil? @received)))
        (testing "restart combines them the same way"
          (up! "--with" "mongo")
          (reset! received nil)
          (mage! root user-dir components "restart" "mongo")
          (is (= ["mongo"] @received))
          (mage! root user-dir components "down")
          (up!)
          (reset! received nil)
          (mage! root user-dir components "restart" "route")
          (is (= ["route" "mysql:oldest"] @received)))))))

(deftest memory-limit-from-config-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-config! user-dir {:options ["--memory-limit" "8g"]})
      (let [components [{:name      "implementation"
                         :configure #(assoc-in % [:containment :implementation] :process-group)
                         :start     (constantly nil)
                         :stop      (constantly nil)
                         :status    (constantly {:state :stopped})}]]
        (testing "the limit in config.edn is the instance's memory limit"
          (is (str/includes? (mage! root user-dir components "up") "The memory limit of 8G applies only to the heap"))
          (is (= "8G" (get-in (saved root "settings.edn") [:containment :memory-limit]))))
        (testing "--memory-limit none removes it for this instance"
          (mage! root user-dir components "up" "--memory-limit" "none")
          (is (nil? (get-in (saved root "settings.edn") [:containment :memory-limit]))))))))

(deftest without-skips-a-user-component-for-one-run-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-journal-file! user-dir "route")
      (write-config! user-dir {:components ["route.clj"]})
      (mage! root user-dir [(journal-component "backend")] "up" "--without" "route")
      (is (= ["configure backend" "start backend"] (journal root)))
      (testing "the next run has it again"
        (clear-journal! root)
        (mage! root user-dir [(journal-component "backend")] "up")
        (is (= ["configure backend" "configure route" "start backend" "start route"] (journal root)))))))

(deftest a-user-component-adds-an-option-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (write-file! user-dir "route.clj"
                   '(ns user-test.option-route (:require [babashka.fs :as fs]))
                   '{:name    "route"
                     :options [[nil "--route-host HOST" "The host of the route" :default "dev.example.com"]]
                     :start   (fn [{:keys [settings]}]
                                (spit (str (fs/path (:root settings) "host.txt")) (get-in settings [:options :route-host]))
                                nil)
                     :stop    (constantly nil)
                     :status  (constantly {:state :stopped})})
      (write-config! user-dir {:components ["route.clj"]})
      (mage! root user-dir [] "up" "--route-host" "other.example.com")
      (is (= "other.example.com" (slurp (str (fs/path root "host.txt")))))
      (is (str/includes? (mage! root user-dir [] "--help") "--route-host HOST")))))

(deftest a-missing-user-directory-changes-nothing-test
  (let [run (fn [user-dir]
              (fs/with-temp-dir [root {}]
                (let [output (mage! root user-dir [(journal-component "backend")] "up")]
                  [output (journal root) (saved root "options.edn")])))]
    (fs/with-temp-dir [parent {}]
      (let [expected (run nil)]
        (testing "a directory that does not exist"
          (is (= expected (run (fs/path parent "absent"))))
          (is (not (fs/exists? (fs/path parent "absent")))))
        (testing "a directory without config.edn, whose component file is then not loaded"
          (spit (str (fs/path parent "broken.clj")) "(this is not a component")
          (is (= expected (run parent))))))))

(deftest bad-user-files-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [user-dir {}]
      (let [error!     (fn [& args] (apply error-message! root user-dir [(journal-component "backend")] args))
            file       (str (fs/path user-dir "route.clj"))
            config     (str (fs/path user-dir "config.edn"))
            only-file? (fn [message] (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote file)) message))))]
        (write-config! user-dir {:components ["route.clj"]})
        (testing "a listed file that does not exist"
          (is (= (str "The component file " file " does not exist.") (error! "up"))))
        (testing "a file that fails to load is one error that names the file"
          (spit file "(ns user-test.broken)\n(throw (ex-info \"no secret store\" {}))")
          (let [message (error! "up")]
            (is (str/starts-with? message (str "Could not load the component file " file ": ")))
            (is (str/includes? message "no secret store"))
            (is (only-file? message))))
        (testing "a file that cannot be read as Clojure"
          (spit file "(ns user-test.broken)\n{:name \"route\"")
          (is (str/starts-with? (error! "up") (str "Could not load the component file " file ": "))))
        (testing "nothing was started and nothing was written for the instance"
          (is (= [] (journal root)))
          (is (not (fs/exists? (fs/path root "local")))))
        (testing "a file whose last form is not a component map"
          (spit file "(ns user-test.broken)\n(def component {:name \"route\"})")
          (is (= (str "The component file " file " does not yield a component: its last form must be a component map,"
                      " or a vector of component maps.")
                 (error! "up"))))
        (testing "a component without a name"
          (spit file "{:start (constantly nil)}")
          (is (= (str "The component file " file " does not yield a component: each component map needs a :name that"
                      " is a string.")
                 (error! "up"))))
        (testing "a component with the name of another component"
          (write-journal-file! user-dir "backend")
          (write-config! user-dir {:components ["backend.clj"]})
          (is (= (str "The component file " (fs/path user-dir "backend.clj") " yields a component named \"backend\","
                      " and another component has that name.")
                 (error! "up"))))
        (testing "--help still prints the help, and says what did not load"
          (let [output (mage! root user-dir [(journal-component "backend")] "--help")]
            (is (str/includes? output "Subcommands:"))
            (is (str/includes? output (str "The component file " (fs/path user-dir "backend.clj") " yields")))))
        (testing "the same errors fail every subcommand"
          (write-config! user-dir {:components ["absent.clj"]})
          (doseq [subcommand ["stop" "down" "status"]]
            (is (str/includes? (error! subcommand) "absent.clj"))))
        (testing "a config.edn that is not EDN"
          (spit config "{:components [")
          (is (str/starts-with? (error! "up") (str "Could not read " config ": "))))
        (testing "a config.edn with an unknown key"
          (write-config! user-dir {:component ["route.clj"]})
          (is (re-find #"config\.edn has a key that dev-instance does not know: :component\." (error! "up"))))
        (testing "a config.edn whose components are not strings"
          (write-config! user-dir {:components ['route]})
          (is (re-find #"The :components of .*config\.edn must be a vector of strings" (error! "up"))))))))

(deftest stop-and-down-go-on-past-a-broken-user-file-test
  (let [careless {:name   "careless"
                  :start  (fn [{:keys [settings]}]
                            (containment/start! (:identity settings)
                                                {:argv     ["sleep" "300"]
                                                 :dir      (:root settings)
                                                 :log-file (str (fs/path (:dir settings) "careless.log"))}))
                  :stop   (constantly nil)
                  :status (constantly {:state :stopped})}
        built-in [(journal-component "backend") careless]]
    (doseq [subcommand        ["stop" "down"]
            [broken stopped]  [["a component file" ["stop other" "stop backend"]]
                               ["config.edn" ["stop backend"]]]]
      (testing (str subcommand " with a broken " broken)
        (fs/with-temp-dir [root {}]
          (fs/with-temp-dir [user-dir {}]
            (write-journal-file! user-dir "route" :after ["other"])
            (write-journal-file! user-dir "other")
            (write-config! user-dir {:components ["route.clj" "other.clj"] :options ["--edition" "ee"]})
            (mage! root user-dir built-in "up")
            (let [id      (:identity (json/parse-string (mage! root user-dir built-in "status" "--json") true))
                  file    (str (fs/path user-dir (if (= "config.edn" broken) "config.edn" "route.clj")))
                  _       (is (= 1 (count (containment/members id))))
                  _       (spit file "{:name")
                  _       (clear-journal! root)
                  message (try
                            (mage! root user-dir built-in subcommand)
                            nil
                            (catch clojure.lang.ExceptionInfo e
                              (ex-message e)))]
              (try
                (testing "the command fails, and says which file did not load"
                  (is (str/includes? (str message) file)))
                (testing "the components that loaded were stopped"
                  (is (= stopped (map #(str/replace % #"^down " "stop ") (journal root)))))
                (testing "the processes of the instance were killed"
                  (is (empty? (containment/members id))))
                (when (= "down" subcommand)
                  (testing "the instance directory was removed"
                    (is (not (fs/exists? (fs/path root "local" "dev-instance"))))))
                (finally
                  (containment/stop! id))))))))))

(deftest user-directory-test
  (testing "the default is under ~/.config"
    (is (= "/home/dev/.config/metabase-dev" (user/directory {} "/home/dev")))
    (is (= "/home/dev/.config/metabase-dev" (user/directory {"XDG_CONFIG_HOME" ""} "/home/dev"))))
  (testing "XDG_CONFIG_HOME replaces ~/.config"
    (is (= "/etc/xdg/metabase-dev" (user/directory {"XDG_CONFIG_HOME" "/etc/xdg"} "/home/dev"))))
  (testing "a relative XDG_CONFIG_HOME is ignored"
    (is (= "/home/dev/.config/metabase-dev" (user/directory {"XDG_CONFIG_HOME" "config"} "/home/dev")))))
