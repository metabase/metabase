(ns mage.start-db
  (:require
   [babashka.http-client :as http]
   [cheshire.core :as json]
   [clojure.string :as str]
   [mage.color :as c]
   [mage.shell :as shell]
   [mage.util :as u]
   [table.core :as t]))

(set! *warn-on-reflection* true)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;l
;; Normalize between db types:

(defn- ->container-name [db version] (str "mb-" (name db) "-" (name version)))

(defn- ->deps-edn-alias [db version] (c/green ":db/" (name db) "-" (name version)))

(def db-info
  "The databases that `start-db` can start. `:ports` holds the host port of the oldest and of the latest
  version, and `:eol-url` the endoflife.date address that lists the database's versions, or nil when the site
  does not list it."
  {:postgres   {:ports {:oldest 5432  :latest 5433}  :eol-url "https://endoflife.date/api/postgres.json"}
   :mysql      {:ports {:oldest 3308  :latest 3309}  :eol-url "https://endoflife.date/api/mysql.json"}
   :mariadb    {:ports {:oldest 3306  :latest 3307}  :eol-url "https://endoflife.date/api/mariadb.json"}
   :mongo      {:ports {:oldest 27017 :latest 27018} :eol-url "https://endoflife.date/api/mongodb.json"}
   :sqlserver  {:ports {:oldest 1433 :latest 1434}   :eol-url "https://endoflife.date/api/mssqlserver.json"}
   :oracle     {:ports {:oldest 1521 :latest 1522}   :eol-url "https://endoflife.date/api/oracle-database.json"}
   ;; some databases aren't on endoflife.date
   :starburst  {:ports {:oldest 8084 :latest 8085}   :eol-url nil}
   :clickhouse {:ports {:oldest 8124 :latest 8123}   :eol-url nil}})

(defn all-versions [db-info] (-> db-info :eol-url http/get :body (json/parse-string true)))

(defn- supported?
  "Whether the version `entry` of endoflife.date is still supported. Its `:eol` is the date its support ends, or
  false when no end is announced, or true when support has ended."
  [{:keys [eol]}]
  (if (string? eol)
    (.isAfter (java.time.LocalDate/parse eol) (java.time.LocalDate/now))
    (false? eol)))

(defmulti ^:private fetch-oldest-supported-version
  {:arglists '([database db-info])}
  (fn [database db-info] database))

(defn- fetch-oldest-supported-version* [db-info filter-fn sort-fn version-key]
  (->> (all-versions db-info)
       (filter supported?)
       (filter filter-fn)
       (sort-by sort-fn)
       first
       version-key))

(defmethod fetch-oldest-supported-version :default
  [_database db-info]
  (fetch-oldest-supported-version*
   db-info
   (constantly true)
   (fn [{:keys [releaseDate]}] (java.time.LocalDate/parse releaseDate))
   :cycle))

(defmethod fetch-oldest-supported-version :oracle
  [_database db-info]
  (fetch-oldest-supported-version*
   db-info
   (fn [{:keys [cycle]}] (and cycle (> (Integer/parseInt cycle) 19)))
   (fn [{:keys [releaseDate]}] (java.time.LocalDate/parse releaseDate))
   :cycle))

(defmethod fetch-oldest-supported-version :sqlserver
  [_database db-info]
  (let [eol-version (fetch-oldest-supported-version*
                     db-info
                     (fn [{:keys [releaseLabel]}] (and releaseLabel (re-matches #"^\d{4} '__CODENAME__'$" releaseLabel)))
                     :releaseLabel
                     :releaseLabel)]
    (str/replace eol-version #" '__CODENAME__'" "-latest")))

(defmethod fetch-oldest-supported-version :clickhouse
  [_database _db-info]
  "23.3")

(defmulti ^:private fetch-latest-supported-version
  {:arglists '([database db-info])}
  (fn [database db-info] database))

(defmethod fetch-latest-supported-version :default
  [_database _db-info]
  "latest")

(defmethod fetch-latest-supported-version :sqlserver
  [_database _db-info]
  "2025-latest")

(defn- resolve-version [db-info database version]
  (if (= version :oldest)
    (fetch-oldest-supported-version database db-info)
    (fetch-latest-supported-version database db-info)))

(defn supported-versions
  "The supported versions of `database`, a key of [[db-info]], newest first, as tags of the database's Docker
  image. Asks endoflife.date. Empty for a database that the site does not list."
  [database]
  (let [info (get db-info database)]
    (when (:eol-url info)
      (->> (all-versions info)
           (filter supported?)
           (sort-by (fn [{:keys [releaseDate]}] (java.time.LocalDate/parse releaseDate)))
           reverse
           (map :cycle)))))

(defn supported-version
  "The version of `database`, a key of [[db-info]], that `version` stands for: `:oldest` is the oldest supported
  version, and `:latest` the newest supported one. Returns it as a tag of the database's Docker image. Asks
  endoflife.date, except for a database that the site does not list: for that one `:latest` is the tag
  \"latest\"."
  [database version]
  (let [info (or (get db-info database)
                 (throw (ex-info (str "No versions are known for " (name database) ".") {:database database})))]
    (if (and (= version :latest) (:eol-url info))
      (first (supported-versions database))
      (resolve-version info database version))))

;; Docker stuff:

(defn- kill-existing! [container-name]
  (println (c/red "killing existing container: ") container-name " ...")
  (shell/sh* {:quiet? true} "docker" "kill" container-name)
  (shell/sh* {:quiet? true} "docker" "rm" container-name))

(defmulti ^:private docker-cmd
  {:arglists '([db container-name resolved-version port])}
  (fn [db _container-name _resolved-version _port] db))

(defmethod docker-cmd :postgres
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":5432")
   ;; "--network" "psql-metabase-network"
   "-e" "POSTGRES_USER=metabase"
   "-e" "POSTGRES_DB=metabase"
   "-e" "POSTGRES_PASSWORD=password"
   "-e" "PGDATA=/var/lib/postgresql/data"
   ;; "-v" "${DATA_DIR}:/var/lib/postgresql/data:Z"
   "--name" container-name
   (str "postgres:" resolved-version)])

(defmethod docker-cmd :mysql
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":3306")
   "-e" "MYSQL_DATABASE=metabase_test"
   "-e" "MYSQL_ALLOW_EMPTY_PASSWORD=yes"
   "--name" container-name
   (str "mysql:" resolved-version)])

(defmethod docker-cmd :mariadb
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":3306")
   "-e" "MYSQL_DATABASE=metabase_test"
   "-e" "MYSQL_ALLOW_EMPTY_PASSWORD=yes"
   "--name" container-name
   (str "mariadb:" resolved-version)])

(defmethod docker-cmd :mongo
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-e" "MONGO_INITDB_ROOT_USERNAME=metabase"
   "-e" "MONGO_INITDB_ROOT_PASSWORD=metasample123"
   "-p" (str "127.0.0.1:" port ":27017")
   "--name" container-name
   (str "mongo:" resolved-version)])

(defmethod docker-cmd :clickhouse
  [_db container-name resolved-version port]
  ["docker" "compose"
   "-f" "modules/drivers/clickhouse/docker-compose.yml"
   "up" "-d"
   (if (= resolved-version "latest")
     "clickhouse"
     "clickhouse_older_version")]) ;; these are defined in modules/drivers/clickhouse/docker-compose.yml

(defmethod docker-cmd :sqlserver
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":1433")
   "-e" "ACCEPT_EULA=Y"
   "-e" "SA_PASSWORD=P@ssw0rd"
   "--name" container-name
   (str "mcr.microsoft.com/mssql/server:" resolved-version)])

(defmethod docker-cmd :oracle
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":1521")
   "-e" "ORACLE_PASSWORD=password"
   ;; second PDB for the database routing tests (MB_ORACLE_TEST_SERVICE_NAME_ROUTING)
   "-e" "ORACLE_DATABASE=MBROUTE"
   "--name" container-name
   (if (= resolved-version "latest")
     "gvenzl/oracle-free:latest"
     (str "gvenzl/oracle-xe:" resolved-version))])

(defmethod docker-cmd :starburst
  [_db container-name resolved-version port]
  ["docker" "run" "-d"
   "-p" (str "127.0.0.1:" port ":8080")
   "-e" "CATALOG_MANAGEMENT=dynamic"
   "--name" container-name
   (str "trinodb/trino:" resolved-version)])

;; Client command stuff:

(defmulti ^:private client-cmd
  {:arglists '([db port])}
  (fn [db _port] db))

(defmethod client-cmd :default [_ _] nil)

(defmethod client-cmd :mysql [_ port]
  (format "mysql --host 127.0.0.1 --port %s --user root --password=\"\" metabase_test" port))

(defmethod client-cmd :mariadb [_ port]
  (client-cmd :mysql port))

(defmethod client-cmd :postgres [_ port]
  (format "PGPASSWORD=password psql --user metabase --host localhost --port %s -d metabase" port))

(defmethod client-cmd :mongo [_ port]
  (format "mongosh --host localhost --port %s -u metabase -p metasample123 --authenticationDatabase admin" port))

(defmethod client-cmd :sqlserver [_ port]
  (format "sqlcmd -S 127.0.0.1,%s -U SA -P 'P@ssw0rd' -C" port))

;; Oracle service names differ between the Free and XE images, so it's more complicated

(defn- app-db? [db]
  (contains? #{:postgres :mysql :mariadb} db))

(defn- start-db!
  [database version resolved-version port]
  (let [container-name (->container-name database version)
        _ (kill-existing! container-name)
        _ (println (c/green "docker runing:") container-name "...")
        cmd (docker-cmd database container-name resolved-version port)]
    (println "Running:" (c/magenta (str/join " " cmd)))
    (apply shell/sh cmd)
    (println (c/cyan (format "Started %s %s on port %s\n" (name database) (name version) port)))
    (println)
    (when (app-db? database)
      (let [deps-edn-alias (->deps-edn-alias database version)]
        (printf "Use the %s alias in deps.edn to use this DB:\n" deps-edn-alias)
        (println (str "  clj -M:dev:ee:ee-dev" deps-edn-alias))
        (u/debug (str "  clj -M:dev:ee:ee-dev" deps-edn-alias " -e '(dev) (start!)'"))))
    (when-let [client-command (client-cmd database port)]
      (println "\nUse this command to connect: (once the server has started)")
      (println client-command))))

(defn- usage
  [_task]
  (let [tbl (for [[db info] db-info
                  [stamp port] (:ports info)]
              {:start-db-cmd (str "./bin/mage start-db " (name db) " " (name stamp))
               :port port})]
    (str "\nAvailable DBs:\n"
         (with-out-str (t/table tbl {:style :github-markdown}))
         (str/join "\n"
                   ["Note that we scrape https://endoflife.date/api to determine oldest supported versions,"
                    "So this script always has the correct oldest version. 🎉"]))))

;; TODOs:
;; - [ ] Swap out the db name

(defn start-db
  "Starts a db type + version in docker."
  ([db-info db version]
   (start-db db-info db version nil))
  ([db-info db version opts]
   (when (and (= db :clickhouse) (:port opts))
     (throw (ex-info (c/red "--port is not supported for clickhouse. Ports are configured in modules/drivers/clickhouse/docker-compose.yml") {:babashka/exit 1})))
   (let [default-port     (get-in db-info [:ports version])
         port             (or (:port opts) default-port)
         resolved-version (resolve-version db-info db version)]
     (start-db! db version resolved-version port))))
