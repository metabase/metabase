(ns mage.dev-instance.containers-test
  "Drives the `dev-instance` command with the container components. A function that keeps containers in an atom
  stands in for the `docker` command, so these tests need neither a Docker daemon nor the network."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.bot.env :as bot.env]
   [mage.dev-instance.core :as dev-instance]
   [mage.dev-instance.ports :as ports]))

(set! *warn-on-reflection* true)

(defn- new-world
  "What the components reach outside the task: `:containers` by name, the `docker` `:calls` in order, whether the
  Docker daemon answers (`:docker` is `:up`, `:down` or `:missing`), how many more connection checks fail
  (`:refusals`), the version `:lookups`, and the `:events` whose order a test checks."
  []
  (atom {:containers {} :calls [] :docker :up :refusals 0 :lookups [] :events [] :backend-running? false
         :local-images #{} :missing-images #{}}))

(defn- arg-values
  "The values that follow each `flag` in `args`."
  [args flag]
  (keep (fn [[a b]] (when (= flag a) b)) (partition 2 1 args)))

(defn- fake-docker
  "A `docker` that runs the commands the container components use, against the containers of `world`."
  [world]
  (fn [args _opts]
    (swap! world update :calls conj (vec args))
    (let [container (last args)
          exists?   (contains? (:containers @world) container)
          missing   {:exit 1 :out "" :err (str "Error response from daemon: No such container: " container)}
          ok        {:exit 0 :out "" :err ""}]
      (case (:docker @world)
        :missing {:exit 127 :out "" :err "docker did not run: Cannot run program \"docker\""}
        :down    {:exit 1 :out "" :err (str "failed to connect to the docker API at unix:///var/run/docker.sock;"
                                            " check if the path is correct and if the daemon is running: dial unix"
                                            " /var/run/docker.sock: connect: no such file or directory")}
        (case (first args)
          "container" (if exists?
                        (let [{:keys [running? labels]} (get-in @world [:containers container])]
                          (assoc ok :out (json/generate-string [{:State  {:Running running?}
                                                                 :Config {:Labels labels}}])))
                        missing)
          "run"       (let [container (first (arg-values args "--name"))]
                        (if (contains? (:containers @world) container)
                          {:exit 125 :out "" :err (str "Conflict. The container name " container " is in use.")}
                          (do (swap! world #(-> %
                                                (update :local-images conj (last args))
                                                (assoc-in [:containers container]
                                                          {:running? true
                                                           :image    (last args)
                                                           :labels   (into {}
                                                                           (map (fn [label] (str/split label #"=" 2)))
                                                                           (arg-values args "--label"))})))
                              ok)))
          "image"     (if (contains? (:local-images @world) (last args))
                        ok
                        {:exit 1 :out "" :err (str "Error response from daemon: No such image: " (last args))})
          "manifest"  (if (contains? (:missing-images @world) (last args))
                        {:exit 1 :out "" :err (str "no such manifest: docker.io/library/" (last args))}
                        ok)
          "start"     (if exists? (do (swap! world assoc-in [:containers container :running?] true) ok) missing)
          "stop"      (if exists? (do (swap! world assoc-in [:containers container :running?] false) ok) missing)
          "rm"        (if exists? (do (swap! world update :containers dissoc container) ok) missing)
          "logs"      (if exists? (assoc ok :out "database system is ready\n") missing))))))

(defn- components
  "The components of a real instance, with the outside replaced by `world`: the containers are in `world`, and
  the backend keeps its configure step and its place in the order, with its process replaced by a flag."
  [world]
  (let [opts {:docker               (fake-docker world)
              :supported-version    (fn [database version]
                                      (swap! world update :lookups conj [database version])
                                      (or (get-in {:mysql    {:oldest "8.4" :latest "9.7"}
                                                   :mongo    {:latest "9.0"}
                                                   :postgres {:latest "19"}}
                                                  [database version])
                                          (throw (ex-info "the lookup failed" {}))))
              :supported-versions   (fn [database]
                                      (get {:mysql ["9.7" "9.6" "8.4"] :mongo ["9.0"] :postgres ["19" "18"]} database))
              :accepts-connections? (fn [engine _ports]
                                      (swap! world update :events conj [:check engine])
                                      (neg? (:refusals (swap! world update :refusals dec))))}]
    (mapv (fn [component]
            (cond-> component
              (= "backend" (:name component))
              (merge {:start  (fn [_]
                                (swap! world #(-> %
                                                  (update :events conj [:start "backend"])
                                                  (assoc :backend-running? true)))
                                nil)
                      :stop   (fn [_] (swap! world assoc :backend-running? false))
                      :status (fn [_] {:state (if (:backend-running? @world) :running :stopped)})
                      :ready? (constantly true)})))
          (dev-instance/components opts))))

(defn- mage!
  "Runs the command with `args`. Returns what it printed."
  [root world & args]
  (with-out-str
    (dev-instance/dev-instance! {:args (vec args) :root (str root) :components (components world) :poll-ms 1})))

(defn- error-message!
  "The message of the error that the command stops with, or nil when it does not fail."
  [root world & args]
  (try
    (apply mage! root world args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- status! [root world]
  (json/parse-string (mage! root world "status" "--json") true))

(defn- component-status! [root world component-name]
  (first (filter #(= component-name (:name %)) (:components (status! root world)))))

(defn- free-slots
  "Slots in which every port of an instance is free on this machine. The engine checks the ports before `up`."
  []
  (or (seq (filter (fn [slot]
                     (every? #(ports/free? (+ % slot)) (vals ports/port-bases)))
                   (shuffle (range ports/slot-count))))
      (throw (ex-info "No slot has all its ports free." {}))))

(defn- calls
  "The `docker` calls of `world` whose subcommand is one of `subcommands`."
  [world & subcommands]
  (filter (comp (set subcommands) first) (:calls @world)))

(defn- clear! [world]
  (swap! world assoc :calls [] :lookups [] :events []))

(defn- by-component
  "The value of `k` for each container of `world`, keyed by the name of the container's component. The key is nil
  for a container without the instance's labels."
  [world k]
  (into {}
        (map (fn [[_ container]] [(get-in container [:labels "metabase.dev-instance.component"]) (get container k)]))
        (:containers @world)))

(defn- images [world]
  (by-component world :image))

(deftest app-db-test
  (fs/with-temp-dir [root {}]
    (let [world     (new-world)
          slot      (first (free-slots))
          port      (+ 15432 slot)
          identity  (:identity (status! root world))
          container (str "mbdevinstance-" identity "-app-db")]
      (swap! world assoc :refusals 2)
      (clear! world)
      (is (str/includes? (mage! root world "up" "--app-db" "postgres:17" "--slot" (str slot)) "app-db: started"))
      (testing "the container is created with the instance's name and labels, on a loopback port"
        (is (= [["run" "-d" "--name" container
                 "--label" (str "metabase.dev-instance.identity=" identity)
                 "--label" "metabase.dev-instance.component=app-db"
                 "--label" "metabase.dev-instance.engine=postgres"
                 "--label" "metabase.dev-instance.version=17"
                 "--label" "metabase.dev-instance.requested=17"
                 "--label" (str "metabase.dev-instance.ports={:port " port "}")
                 "-p" (str "127.0.0.1:" port ":5432")
                 "-e" "POSTGRES_DB=metabase"
                 "-e" "POSTGRES_PASSWORD=password"
                 "-e" "POSTGRES_USER=metabase"
                 "postgres:17"]]
               (calls world "run"))))
      (testing "a given version needs no lookup"
        (is (= [] (:lookups @world))))
      (testing "the backend starts only after the database accepts connections"
        (is (= [[:check "postgres"] [:check "postgres"] [:check "postgres"] [:start "backend"]]
               (:events @world))))
      (testing "the backend's environment names the database in the container, and no H2 file"
        (let [env (slurp (str (fs/path root "local" "dev-instance" "env.sh")))]
          (is (str/includes? env "export MB_DB_TYPE='postgres'\n"))
          (is (str/includes? env (str "export MB_DB_CONNECTION_URI='jdbc:postgresql://localhost:" port
                                      "/metabase?user=metabase&password=password'\n")))
          (is (not (str/includes? env "MB_DB_FILE")))))
      (testing "status shows the container, its version and its port"
        (is (= {:name "app-db" :state "running" :ready true :container container :engine "postgres" :version "17"
                :port port}
               (component-status! root world "app-db")))
        (is (re-find (re-pattern (str "app-db +running +ready .*engine=postgres +version=17 +port=" port))
                     (mage! root world "status"))))
      (testing "logs prints the container's output"
        (clear! world)
        (is (= "database system is ready\n" (mage! root world "logs" "app-db" "--tail" "5")))
        (is (= [["logs" "--tail" "5" container]] (calls world "logs"))))
      (testing "a rerun with the same options leaves the container alone"
        (clear! world)
        (is (str/includes? (mage! root world "up") "app-db: unchanged"))
        (is (empty? (calls world "run" "start" "stop" "rm"))))
      (testing "with the app database back on H2, the container stops and the backend gets an H2 file"
        (clear! world)
        (mage! root world "up" "--app-db" "h2")
        (is (= [["stop" container]] (calls world "run" "start" "stop" "rm")))
        (is (str/includes? (slurp (str (fs/path root "local" "dev-instance" "env.sh"))) "export MB_DB_TYPE='h2'\n")))
      (testing "restart app-db on H2 says that there is no container, and names --app-db"
        (is (= (str "The instance uses H2 as its application database, so it has no app-db container to restart."
                    " To run the application database in a container, run up --app-db postgres.")
               (error-message! root world "restart" "app-db"))))
      (mage! root world "down"))))

(deftest the-mise-block-names-the-app-database-and-the-edition-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (first (free-slots))]
      (mage! root world "up" "--app-db" "postgres:17" "--edition" "ee" "--with" "mise" "--slot" (str slot))
      (is (= {"MB_DB_TYPE"           "postgres"
              "MB_DB_CONNECTION_URI" (str "jdbc:postgresql://localhost:" (+ 15432 slot)
                                          "/metabase?user=metabase&password=password")
              "MB_EDITION"           "ee"
              "MB_JETTY_PORT"        (str (+ 3000 slot))}
             (select-keys (bot.env/read-mise-local-toml (str root))
                          ["MB_DB_TYPE" "MB_DB_CONNECTION_URI" "MB_DB_FILE" "MB_EDITION" "MB_JETTY_PORT"])))
      (mage! root world "down")
      (is (not (fs/exists? (fs/path root "mise.local.toml")))))))

(deftest versions-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (str (first (free-slots)))]
      (testing "oldest is looked up, and so is latest, which is the default"
        (mage! root world "up" "--with" "mysql:oldest" "--with" "mongo" "--slot" slot)
        (is (= [[:mongo :latest] [:mysql :oldest]] (sort (:lookups @world))))
        (is (= {"mysql" "mysql:8.4" "mongo" "mongo:9.0"} (images world)))
        (is (= "8.4" (:version (component-status! root world "mysql")))))
      (testing "a rerun uses the versions saved with the containers, without a lookup"
        (clear! world)
        (is (str/includes? (mage! root world "up") "mysql: unchanged"))
        (mage! root world "stop")
        (mage! root world "up" "--with" "mysql" "--with" "mongo:latest")
        (is (= [] (:lookups @world)))
        (is (= ["start" "start"] (map first (calls world "run" "start" "rm"))))
        (is (= {"mysql" "mysql:8.4" "mongo" "mongo:9.0"} (images world))))
      (testing "a version change on an existing instance is refused, and nothing is touched"
        (clear! world)
        (let [message (error-message! root world "up" "--with" "mysql:9.7" "--with" "mongo")]
          (is (str/includes? message "mysql has a mysql 8.4 container, and this run asks for mysql:9.7"))
          (is (str/includes? message "run ./bin/mage dev-instance down first")))
        (is (empty? (calls world "run" "start" "stop" "rm")))
        (is (= "8.4" (:version (component-status! root world "mysql")))))
      (testing "an engine's saved version also holds against the resolved name of another version"
        (is (str/includes? (error-message! root world "up" "--with" "mysql:latest" "--with" "mongo")
                           "dev-instance down")))
      (let [other-slot (first (remove #{(parse-long slot)} (free-slots)))]
        (testing "other ports for an existing container are refused too"
          (is (re-find #"mongo has a mongo 9.0 container on port \d+, and this run moves it to port \d+.*dev-instance down"
                       (error-message! root world "up" "--slot" (str other-slot)))))
        (testing "after down, the run that was refused creates the containers"
          (mage! root world "down")
          (clear! world)
          (mage! root world "up" "--with" "mysql:9.7" "--with" "mongo" "--slot" (str other-slot))
          (is (= ["run" "run"] (map first (calls world "run" "start" "rm"))))
          (is (= {"mysql" "mysql:9.7" "mongo" "mongo:9.0"} (images world)))
          (is (= (+ 13306 other-slot) (:port (component-status! root world "mysql"))))))
      (mage! root world "down"))))

(deftest a-looked-up-version-has-an-image-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (str (first (free-slots)))]
      (testing "latest is the newest supported version that has an image, and up says when that is not the newest"
        (swap! world assoc :missing-images #{"mysql:9.7"})
        (let [output (mage! root world "up" "--with" "mysql" "--with" "mongo:latest" "--slot" slot)]
          (is (str/includes? output "mysql: the image mysql:9.7 does not exist, so latest is 9.6"))
          (is (not (str/includes? output "mongo: the image"))))
        (is (= {"mysql" "mysql:9.6" "mongo" "mongo:9.0"} (images world))))
      (testing "the version found is the one saved with the container"
        (swap! world assoc :missing-images #{})
        (mage! root world "up")
        (is (= "9.6" (:version (component-status! root world "mysql")))))
      (mage! root world "down")
      (testing "up fails, and creates nothing, when no supported version has an image"
        (swap! world assoc :missing-images #{"mysql:9.7" "mysql:9.6" "mysql:8.4"} :local-images #{})
        (is (re-find #"Could not configure mysql: .*mysql:9\.7 does not exist.*Give a version, as in mysql:<version>"
                     (error-message! root world "up" "--with" "mysql" "--slot" slot)))
        (is (re-find #"Could not configure mysql: .*mysql:8\.4 does not exist.*Give a version, as in mysql:<version>"
                     (error-message! root world "up" "--with" "mysql:oldest" "--slot" slot)))
        (is (empty? (:containers @world)))))))

(deftest up-says-when-docker-pulls-an-image-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (str (first (free-slots)))]
      (testing "an image that is not on this machine"
        (is (str/includes? (mage! root world "up" "--app-db" "postgres:17" "--slot" slot)
                           "app-db: pulling the image postgres:17\n")))
      (mage! root world "down")
      (testing "an image that is on this machine"
        (is (not (str/includes? (mage! root world "up" "--app-db" "postgres:17" "--slot" slot) "pulling"))))
      (mage! root world "down"))))

(deftest a-later-with-keeps-the-saved-services-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (str (first (free-slots)))]
      (mage! root world "up" "--with" "mysql:oldest" "--slot" slot)
      (clear! world)
      (testing "the saved service stays as it is, and the new one starts"
        (let [output (mage! root world "up" "--with" "mongo")]
          (is (str/includes? output "mysql: unchanged"))
          (is (str/includes? output "mongo: started")))
        (is (= ["run"] (map first (calls world "run" "start" "stop" "rm"))))
        (is (= {"mysql" "mysql:8.4" "mongo" "mongo:9.0"} (images world))))
      (testing "another version for a saved service is still refused"
        (is (str/includes? (error-message! root world "up" "--with" "mysql:9.7")
                           "mysql has a mysql 8.4 container, and this run asks for mysql:9.7")))
      (testing "--remove stops the service's container and keeps it"
        (mage! root world "up" "--remove" "mysql")
        (is (= {"mysql" false "mongo" true} (by-component world :running?))))
      (mage! root world "down"))))

(deftest one-engine-as-app-database-and-warehouse-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)
          slot  (first (free-slots))]
      (mage! root world "up" "--app-db" "postgres" "--with" "postgres:16" "--slot" (str slot))
      (is (= {"app-db" "postgres:19" "postgres" "postgres:16"} (images world)))
      (is (= (+ 15432 slot) (:port (component-status! root world "app-db"))))
      (is (= (+ 25432 slot) (:port (component-status! root world "postgres"))))
      (mage! root world "down"))))

(deftest stop-and-down-test
  (fs/with-temp-dir [root {}]
    (let [world    (new-world)
          slot     (str (first (free-slots)))
          identity (:identity (status! root world))
          others   {(str "mbdevinstance-" identity "-2-app-db") {:running? true :image "postgres:17" :labels {}}
                    (str "mb-" identity "-postgres-app")        {:running? true :image "postgres:17" :labels {}}}
          own      (fn [] (apply dissoc (:containers @world) (keys others)))]
      (swap! world update :containers merge others)
      (mage! root world "up" "--app-db" "mariadb:11.8" "--with" "maildev" "--slot" slot)
      (is (= {"app-db" "mariadb:11.8" "maildev" "maildev/maildev:2.2.1"} (dissoc (images world) nil)))
      (testing "stop stops the containers and keeps them"
        (mage! root world "stop")
        (is (= [false false] (map :running? (vals (own)))))
        (is (= "stopped" (:state (component-status! root world "app-db"))))
        (is (= "11.8" (:version (component-status! root world "app-db")))))
      (testing "up starts the kept containers again"
        (clear! world)
        (mage! root world "up")
        (is (= [true true] (map :running? (vals (own)))))
        (is (empty? (calls world "run" "rm"))))
      (testing "--with none drops the saved services and stops their containers"
        (mage! root world "up" "--with" "none")
        (is (= {"app-db" true "maildev" false} (dissoc (by-component world :running?) nil)))
        (is (= [] (:with (edn/read-string (slurp (str (fs/path root "local" "dev-instance" "options.edn"))))))))
      (testing "stop and down find the containers by name when local/dev-instance/ is gone"
        (fs/delete-tree (fs/path root "local"))
        (mage! root world "stop")
        (is (= [false false] (map :running? (vals (own)))))
        (clear! world)
        (mage! root world "down")
        (is (empty? (own)))
        (is (= #{"rm -f -v"} (set (map #(str/join " " (butlast %)) (calls world "rm"))))))
      (testing "containers of other instances are untouched"
        (is (= others (:containers @world)))))))

(deftest without-docker-test
  (doseq [docker [:down :missing]]
    (testing (str "with Docker " (name docker))
      (fs/with-temp-dir [root {}]
        (let [world (new-world)
              slot  (str (first (free-slots)))]
          (swap! world assoc :docker docker)
          (testing "an instance on H2 starts, reports, stops and goes away"
            (is (str/includes? (mage! root world "up" "--slot" slot) "backend: started"))
            (is (= "stopped" (:state (component-status! root world "app-db"))))
            (is (str/includes? (mage! root world "stop") "backend: stopped"))
            (mage! root world "up")
            (mage! root world "down")
            (is (not (fs/exists? (fs/path root "local" "dev-instance")))))
          (testing "an app database in a container is refused before anything starts"
            (swap! world assoc :events [])
            (is (str/includes? (error-message! root world "up" "--app-db" "postgres:17" "--slot" slot)
                               "Could not configure app-db: Docker is not available"))
            (is (= [] (:events @world))))
          (testing "down fails, and keeps the saved files, when a container of the instance cannot be removed"
            (swap! world assoc :docker :up)
            (mage! root world "up" "--app-db" "postgres:17" "--slot" slot)
            (swap! world assoc :docker docker)
            (is (re-find #"Could not stop app-db: Docker is not available.*The container \S+-app-db may still exist"
                         (error-message! root world "down")))
            (is (fs/exists? (fs/path root "local" "dev-instance" "options.edn")))
            (swap! world assoc :docker :up)
            (mage! root world "down")
            (is (empty? (:containers @world)))))))))

(deftest option-values-test
  (fs/with-temp-dir [root {}]
    (let [world (new-world)]
      (is (str/includes? (error-message! root world "up" "--app-db" "mongo") "must be h2, or one of postgres"))
      (is (str/includes? (error-message! root world "up" "--with" "oracle:21") "Unknown component \"oracle\""))
      (is (str/includes? (error-message! root world "up" "--with" "ldap:oldest") "ldap has no \"oldest\" version"))
      (is (str/includes? (error-message! root world "up" "--with" "mariadb:oldest")
                         "Could not look up the oldest supported version of mariadb: the lookup failed")))))
