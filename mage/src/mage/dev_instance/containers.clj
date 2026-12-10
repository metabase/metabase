(ns mage.dev-instance.containers
  "The container components of a dev instance: the app database, and the services that `--with` turns on.

  Each component has at most one Docker container, named from the instance identity and the component's name.
  The container's labels record its engine, its version and its host ports, so `stop`, `down` and `status` find
  and describe it without the instance's saved files. Host ports bind to the loopback address only. A
  container's data is in the container and its anonymous volumes: `stop` keeps both, and `down` removes both."
  (:require
   [babashka.http-client :as http]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [mage.dev-instance.ports :as ports]
   [mage.start-db :as start-db]
   [medley.core :as m])
  (:import
   (java.net InetSocketAddress Socket)))

(set! *warn-on-reflection* true)

(def ^:private engines
  "What can run in a container. `:ports` maps the label of each port to the port inside the container and the
  kind of host port, a key of `ports/port-bases`. `:default-version` is the image tag that `latest` stands for,
  for an image whose versions `mage.start-db` does not know."
  {"postgres"   {:image "postgres"
                 :ports {:port [5432 :postgres]}
                 :env   {"POSTGRES_USER" "metabase" "POSTGRES_DB" "metabase" "POSTGRES_PASSWORD" "password"}}
   "mysql"      {:image "mysql"
                 :ports {:port [3306 :mysql]}
                 :env   {"MYSQL_DATABASE" "metabase_test" "MYSQL_ALLOW_EMPTY_PASSWORD" "yes"}}
   "mariadb"    {:image "mariadb"
                 :ports {:port [3306 :mariadb]}
                 :env   {"MYSQL_DATABASE" "metabase_test" "MYSQL_ALLOW_EMPTY_PASSWORD" "yes"}}
   "mongo"      {:image "mongo"
                 :ports {:port [27017 :mongo]}
                 :env   {"MONGO_INITDB_ROOT_USERNAME" "metabase" "MONGO_INITDB_ROOT_PASSWORD" "metasample123"}}
   "clickhouse" {:image "clickhouse/clickhouse-server"
                 :ports {:http-port [8123 :clickhouse-http] :native-port [9000 :clickhouse-native]}
                 :env   {"CLICKHOUSE_USER" "metabase" "CLICKHOUSE_PASSWORD" "metasample123"}}
   "ldap"       {:image           "bitnamilegacy/openldap"
                 :default-version "2.6.4"
                 :ports           {:port [1389 :ldap]}
                 :env             {"LDAP_ADMIN_USERNAME" "admin" "LDAP_ADMIN_PASSWORD" "adminpassword"}}
   "maildev"    {:image           "maildev/maildev"
                 :default-version "2.2.1"
                 :ports           {:smtp-port [1025 :maildev-smtp] :ui-port [1080 :maildev-ui]}
                 :env             {}}})

(def ^:private app-db-engines ["postgres" "mysql" "mariadb"])

(def ^:private app-db-name "app-db")

(def ^:private label-prefix "metabase.dev-instance.")

;;; Docker

(defn- run-docker
  "Runs `docker` with the arguments `args` and returns a map with its `:exit` status, and its output as `:out`
  and `:err`. With `:inherit?`, the output goes to this process's output instead. When `docker` is not
  installed, the status is 127."
  [args {:keys [inherit?]}]
  (try
    (if inherit?
      {:exit (:exit @(p/process (into ["docker"] args) {:inherit true})) :out "" :err ""}
      (select-keys (p/sh (into ["docker"] args)) [:exit :out :err]))
    (catch java.io.IOException e
      {:exit 127 :out "" :err (str "docker did not run: " (ex-message e))})))

(defn- first-line [s]
  (first (str/split-lines (str/trim (str s)))))

(defn- docker!
  "Runs `docker` with `args` through the runner `docker`. Throws with Docker's message when it fails."
  [docker args]
  (let [{:keys [exit err] :as result} (docker args nil)]
    (when-not (zero? exit)
      (throw (ex-info (str "`docker " (str/join " " (take 2 args)) "` failed: " (first-line err)) {})))
    result))

(defn- container-name [settings component-name]
  (str "mbdevinstance-" (:identity settings) "-" component-name))

(defn- inspect
  "What Docker knows of the container named `container`: a map with `:running?`, and the instance's labels as
  `:engine`, `:version`, `:requested` and `:ports`. Nil when there is no such container. Throws, with
  `::unavailable` in the data, when Docker cannot be asked."
  [docker container]
  (let [{:keys [exit out err]} (docker ["container" "inspect" container] nil)]
    (cond
      (zero? exit)
      (let [found  (first (json/parse-string out))
            label  #(get-in found ["Config" "Labels" (str label-prefix %)])]
        {:running?  (boolean (get-in found ["State" "Running"]))
         :engine    (label "engine")
         :version   (label "version")
         :requested (label "requested")
         :ports     (some-> (label "ports") edn/read-string)})

      (re-find #"(?i)no such (container|object)" (str err))
      nil

      :else
      (throw (ex-info (str "Docker is not available: " (first-line err)) {::unavailable true})))))

(defn- inspect-if-available
  "Like [[inspect]], and nil when Docker cannot be asked."
  [docker container]
  (try
    (inspect docker container)
    (catch clojure.lang.ExceptionInfo e
      (when-not (::unavailable (ex-data e))
        (throw e)))))

(defn- run-args
  "The arguments of the `docker run` that creates the container `wanted` describes."
  [settings component-name {:keys [container engine version requested image ports]}]
  (let [spec (engines engine)]
    (-> ["run" "-d" "--name" container]
        (into (mapcat (fn [[label value]] ["--label" (str label-prefix label "=" value)]))
              [["identity" (:identity settings)]
               ["component" component-name]
               ["engine" engine]
               ["version" version]
               ["requested" requested]
               ["ports" (pr-str (into (sorted-map) ports))]])
        (into (mapcat (fn [[label host-port]]
                        ["-p" (str "127.0.0.1:" host-port ":" (first (get-in spec [:ports label])))]))
              (sort ports))
        (into (mapcat (fn [[variable value]] ["-e" (str variable "=" value)]))
              (sort (:env spec)))
        (conj image))))

;;; Versions

(defn- image-of [engine version]
  (str (:image (engines engine)) ":" version))

(defn- image-exists?
  "False when Docker says that no registry has `image`. True when the image is on this machine or in a
  registry, and also when Docker cannot tell, so that only a known absence counts."
  [docker image]
  (or (zero? (:exit (docker ["image" "inspect" image] nil)))
      (not (re-find #"(?i)no such manifest|manifest unknown" (str (:err (docker ["manifest" "inspect" image] nil)))))))

(defn- supported
  "Calls `look-up`, which asks `mage.start-db` about the supported versions of `engine`. Throws, with a message
  for the user, when it fails or finds nothing."
  [engine word look-up]
  (or (try
        (look-up)
        (catch Exception e
          (throw (ex-info (str "Could not look up the " word " supported version of " engine ": "
                               (ex-message e) ". Give a version instead, as in " engine ":<version>.")
                          {}
                          e))))
      (throw (ex-info (str "Found no supported version of " engine ". Give a version, as in " engine
                           ":<version>.")
                      {}))))

(defn- look-up-version
  "The image tag that `word`, \"oldest\" or \"latest\", stands for with `engine`: a supported version whose
  image exists. The newest supported version can be one that has no image yet, and then \"latest\" is the
  newest one that has, which this function prints for the component named `component-name`."
  [{:keys [docker supported-version supported-versions]} component-name engine word]
  (let [{:keys [default-version]} (engines engine)
        exists?                   #(image-exists? docker (image-of engine %))
        no-image                  #(throw (ex-info (str "The " word " supported version of " engine " is " %
                                                        ", and the image " (image-of engine %) " does not exist."
                                                        " Give a version, as in " engine ":<version>.")
                                                   {}))]
    (cond
      (and default-version (= "latest" word))
      default-version

      default-version
      (throw (ex-info (str engine " has no \"oldest\" version. Give a tag of its image, as in " engine ":"
                           default-version ".")
                      {}))

      :else
      (let [version (supported engine word #(supported-version (keyword engine) (keyword word)))]
        (cond
          (exists? version)
          version

          (= "latest" word)
          (let [older (or (m/find-first exists? (remove #{version} (supported-versions (keyword engine))))
                          (no-image version))]
            (println (str component-name ": the image " (image-of engine version) " does not exist, so latest is "
                          older))
            older)

          :else
          (no-image version))))))

(defn- split-value
  "The engine and the version of an option value such as \"postgres:17\". The version is nil when none is given."
  [value]
  (str/split value #":" 2))

;;; Ready check

(defn- bytes-of ^bytes [& unsigned]
  (byte-array (map unchecked-byte unsigned)))

(def ^:private first-messages
  "For each engine that is checked over a socket: the bytes that make its server answer, or nil for a server
  that speaks first."
  {"postgres" (bytes-of 0 0 0 8 4 0xd2 0x16 0x2f)                 ; SSLRequest
   "mysql"    nil
   "mariadb"  nil
   "mongo"    (apply bytes-of (concat [52 0 0 0, 1 0 0 0, 0 0 0 0, 0xdd 7 0 0, 0 0 0 0, 0] ; OP_MSG {hello 1, $db "admin"}
                                      [31 0 0 0, 0x10] (.getBytes "hello") [0, 1 0 0 0]
                                      [0x02] (.getBytes "$db") [0, 6 0 0 0] (.getBytes "admin") [0, 0]))
   "ldap"     (bytes-of 0x30 0x0c 2 1 1 0x60 7 2 1 3 4 0 0x80 0)}) ; anonymous bind

(defn- answers?
  "Whether the server on the loopback port `port` sends anything, after it is sent `first-message` if that is
  not nil. A port that Docker publishes accepts a connection before the server in the container listens, so a
  successful connection alone says nothing."
  [port ^bytes first-message]
  (try
    (with-open [socket (Socket.)]
      (.connect socket (InetSocketAddress. "127.0.0.1" (int port)) 2000)
      (.setSoTimeout socket 2000)
      (when first-message
        (doto (.getOutputStream socket)
          (.write first-message)
          (.flush)))
      (not= -1 (.read (.getInputStream socket))))
    (catch java.io.IOException _
      false)))

(defn- answers-http? [port path]
  (try
    ;; maildev closes a connection that asks to upgrade to HTTP/2, which is the client's default.
    (= 200 (:status (http/get (str "http://127.0.0.1:" port path)
                              {:throw false :timeout 2000 :version :http1.1})))
    (catch Exception _
      false)))

(defn- accepts-connections?
  "Whether the server of `engine` whose host ports are `ports` accepts connections from this machine."
  [engine ports]
  (case engine
    "clickhouse" (answers-http? (:http-port ports) "/ping")
    "maildev"    (answers-http? (:ui-port ports) "/healthz")
    (answers? (:port ports) (first-messages engine))))

;;; Components

(defn- describe [{:keys [engine version]}]
  (str engine " " version))

(defn- same-version?
  "Whether the version the user asked for, `requested`, which is nil when none was given, is the one that the
  container `existing` runs."
  [existing requested]
  (contains? (set [nil (:requested existing) (:version existing)]) requested))

(defn- difference
  "How the container `existing` differs from the engine, version and host ports that this run asks for, as the
  end of a sentence about the container. Nil when it does not differ."
  [existing engine requested host-ports]
  (let [ports-text (fn [ports]
                     (str/join ", " (map (fn [[label port]] (str (name label) " " port)) (sort ports))))]
    (cond
      (not= engine (:engine existing))    (str ", and this run asks for " engine)
      (not (same-version? existing requested)) (str ", and this run asks for " engine ":" requested)
      (not= host-ports (:ports existing)) (str " on " (ports-text (:ports existing)) ", and this run moves it to "
                                               (ports-text host-ports)))))

(defn- settle-version
  "The `:requested` and `:version` of the container of `engine`: those of the container `existing` when it runs
  that engine and the user asked for no other version, and otherwise the version the user asked for, with
  \"oldest\" and \"latest\" looked up. Without `requested`, a new container gets the latest."
  [opts component-name existing engine requested]
  (if (and (= engine (:engine existing)) (same-version? existing requested))
    (select-keys existing [:version :requested])
    (let [requested (or requested "latest")]
      {:requested requested
       :version   (if (#{"oldest" "latest"} requested)
                    (look-up-version opts component-name engine requested)
                    requested)})))

(defn- settle
  "What the container of the component named `component-name` must be, given the engine and the version the
  user asked for (`requested` is nil when no version was given) and the container that exists. An existing
  container keeps its version. One that differs in engine, version or host ports from what this run asks for is
  refused."
  [{:keys [docker] :as opts} settings component-name engine requested host-ports]
  (let [container (container-name settings component-name)
        existing  (inspect docker container)
        differs   (when existing (difference existing engine requested host-ports))
        wanted    (merge {:container container :engine engine :ports host-ports}
                         (settle-version opts component-name existing engine requested))]
    (when differs
      (throw (ex-info (str component-name " has a " (describe existing) " container" differs
                           ". up does not change a container that exists. To change it, run ./bin/mage"
                           " dev-instance down first, which removes the instance's containers and data.")
                      {})))
    (assoc wanted :image (image-of engine (:version wanted)))))

(defn- configure
  "Returns `settings` with the container of the component named `component-name` described under `:containers`,
  and its host ports claimed."
  [opts settings component-name engine requested host-ports]
  (-> settings
      (assoc-in [:containers component-name] (settle opts settings component-name engine requested host-ports))
      (ports/claim component-name host-ports)))

(defn- container-component
  "The parts that every container component shares. `spec` adds `:name`, `:configure`, and the keys that decide
  when the component is on."
  [{:keys [docker accepts-connections?]} {component-name :name :as spec}]
  (merge
   {:restart-on (fn [settings]
                  (get-in settings [:containers component-name]))
    :start      (fn [{:keys [settings]}]
                  (let [{:keys [container image] :as wanted} (get-in settings [:containers component-name])
                        existing                       (inspect docker container)
                        create!                        (fn []
                                                         (when-not (zero? (:exit (docker ["image" "inspect" image]
                                                                                         nil)))
                                                           (println (str component-name ": pulling the image "
                                                                         image)))
                                                         (docker! docker (run-args settings component-name wanted)))]
                    (cond
                      (nil? existing)       (create!)
                      (:running? existing)  nil
                      :else                 (docker! docker ["start" container]))
                    {:container container}))
    :stop       (fn [{:keys [settings state down?]}]
                  (let [container (container-name settings component-name)
                        existing  (try
                                    (inspect docker container)
                                    (catch clojure.lang.ExceptionInfo e
                                      ;; Without Docker and without a record of a container there is nothing
                                      ;; to stop, as for an instance whose app database is H2.
                                      (when (or state (get-in settings [:containers component-name]))
                                        (throw (ex-info (str (ex-message e) ". The container " container
                                                             " may still exist.")
                                                        {})))))]
                    (cond
                      (nil? existing)      nil
                      down?                (docker! docker ["rm" "-f" "-v" container])
                      (:running? existing) (docker! docker ["stop" container]))
                    nil))
    :status     (fn [{:keys [settings]}]
                  (let [container (container-name settings component-name)
                        existing  (inspect-if-available docker container)]
                    (if-not existing
                      {:state :stopped}
                      (merge {:state     (if (:running? existing) :running :stopped)
                              :container container
                              :engine    (:engine existing)
                              :version   (:version existing)}
                             (:ports existing)))))
    :ready?     (fn [{:keys [settings]}]
                  (let [container (container-name settings component-name)
                        existing  (inspect docker container)]
                    (when-not (:running? existing)
                      (throw (ex-info (str "its container " container " is not running. `logs " component-name
                                           "` prints the container's output")
                                      {})))
                    (boolean (accepts-connections? (:engine existing) (:ports existing)))))
    :logs       (fn [{:keys [settings]} {:keys [line-count follow?]}]
                  (let [container (container-name settings component-name)]
                    (when-not (inspect docker container)
                      (throw (ex-info (str component-name " has no container. It is created when "
                                           component-name " starts.")
                                      {})))
                    (let [{:keys [out err]} (docker (cond-> ["logs" "--tail" (str line-count)]
                                                      follow? (conj "-f")
                                                      true    (conj container))
                                                    {:inherit? true})]
                      (run! print (remove str/blank? [out err]))
                      (flush))))}
   spec))

(defn- host-ports
  "The host port of each port of `engine`. With `kind`, the engine's one port is of that kind instead."
  ([settings engine] (host-ports settings engine nil))
  ([settings engine kind]
   (into {}
         (map (fn [[label [_ engine-kind]]]
                [label (ports/port settings (or kind engine-kind))]))
         (get-in engines [engine :ports]))))

(defn- default-opts [opts]
  (merge {:docker               run-docker
          :supported-version    start-db/supported-version
          :supported-versions   start-db/supported-versions
          :accepts-connections? accepts-connections?}
         opts))

(defn- app-db-env [engine port]
  (if (= "postgres" engine)
    {"MB_DB_TYPE"           "postgres"
     "MB_DB_CONNECTION_URI" (str "jdbc:postgresql://localhost:" port "/metabase?user=metabase&password=password")}
    {"MB_DB_TYPE"           "mysql"
     "MB_DB_CONNECTION_URI" (str "jdbc:mysql://localhost:" port "/metabase_test?user=root&password="
                                 "&allowPublicKeyRetrieval=true&useSSL=false")}))

(defn app-db
  "The app database component. It is on when `--app-db` names an engine other than h2. It runs that engine in
  a container, and sets the variables that make a backend use it. A backend that comes after this component
  starts once the database accepts connections.

  `opts` replaces what the component reaches outside with; tests pass these. `:docker` is a function of the
  arguments of a `docker` command and an options map that returns `:exit`, `:out` and `:err`.
  `:supported-version` replaces `mage.start-db/supported-version`, and `:supported-versions`
  `mage.start-db/supported-versions`.
  `:accepts-connections?` is a function of an engine and its host ports."
  ([] (app-db nil))
  ([opts]
   (let [opts (default-opts opts)]
     (container-component
      opts
      {:name      app-db-name
       :options   [[nil "--app-db ENGINE[:VERSION]"
                    (str "up: the app database: h2, or " (str/join ", " app-db-engines) " in a container."
                         " VERSION is a tag of the engine's image, or oldest, or latest. Default: h2. Saved")
                    :validate [#(re-matches (re-pattern (str "h2|(" (str/join "|" app-db-engines) ")(:[\\w.-]+)?")) %)
                               (str "must be h2, or one of " (str/join ", " app-db-engines)
                                    ", with an optional version, as in postgres:17")]]]
       :on?       (fn [options]
                    (not (contains? #{nil "h2"} (:app-db options))))
       :off-message (str "The instance uses H2 as its application database, so it has no app-db container to"
                         " restart. To run the application database in a container, run up --app-db postgres.")
       :configure (fn [settings]
                    (let [[engine requested] (split-value (get-in settings [:options :app-db]))
                          claimed            (host-ports settings engine :app-db)]
                      (-> (configure opts settings app-db-name engine requested claimed)
                          (update :env merge (app-db-env engine (:port claimed))))))}))))

(defn services
  "The components that `--with` turns on: one for each of postgres, mysql, mariadb, mongo, clickhouse, ldap
  and maildev, off by default. `--with mysql:oldest` gives the version; without one, an existing container keeps
  its version and a new one gets the latest. `opts` is as for [[app-db]]."
  ([] (services nil))
  ([opts]
   (let [opts (default-opts opts)]
     (for [engine (sort (keys engines))]
       (container-component
        opts
        {:name      engine
         :default?  false
         :configure (fn [settings]
                      (let [requested (some (fn [value]
                                              (let [[component-name version] (split-value value)]
                                                (when (= engine component-name)
                                                  version)))
                                            (get-in settings [:options :with]))]
                        (configure opts settings engine engine requested (host-ports settings engine))))})))))
