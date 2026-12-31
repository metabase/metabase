(ns metabase.core.process-test-util
  "For tests that start Metabase in a process of its own and check it from outside."
  (:require
   [clj-http.client :as http]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [is]]
   [metabase.app-db.core :as mdb]
   [metabase.core.suspend-test-process :as process]
   [metabase.util :as u])
  (:import
   (java.io BufferedReader File)
   (java.net ConnectException)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util List)
   (java.util.concurrent LinkedBlockingQueue TimeUnit)
   (org.apache.commons.io FileUtils)))

(set! *warn-on-reflection* true)

(def boot-timeout-ms
  "How long a Metabase may take to start."
  (u/minutes->ms 8))

(defn do-with-private-dir
  "Call `f` with a new directory, as a string, that only this user can read, and delete it afterwards."
  [f]
  (let [dir (.toFile (Files/createTempDirectory "metabase-process-test" (into-array FileAttribute [])))]
    (try
      (f (str dir))
      (finally
        (FileUtils/deleteDirectory dir)))))

(defn- classpath []
  ;; without the dev sources, whose `user` namespace would load the developer's own environment over the test's
  (str/join File/pathSeparator
            (remove #(str/ends-with? % "dev/src")
                    (str/split (System/getProperty "java.class.path") (re-pattern File/pathSeparator)))))

(defn start-process!
  "Start a JVM from the JDK at `java-home` with `java-args`, and with `env` as its only settings of Metabase."
  ^Process [java-home java-args env]
  (let [builder (ProcessBuilder. ^List (cons (str (io/file java-home "bin" "java")) java-args))
        vars    (.environment builder)]
    ;; nothing this JVM was told about its own app DB or port applies to the process
    (doseq [^String k (vec (.keySet vars))
            :when (or (str/starts-with? k "MB_") (= k "JAVA_TOOL_OPTIONS"))]
      (.remove vars k))
    (.putAll vars env)
    (.start (.redirectErrorStream builder true))))

(defn metabase-args
  "The arguments that make a JVM run the `-main` of `main-ns`, with this JVM's classpath and the `extra-paths`."
  [main-ns & extra-paths]
  ["-Xmx2g" "-Dmb.run.mode=prod" "-Djava.awt.headless=true" "-Duser.timezone=UTC"
   "--add-opens" "java.base/java.nio=ALL-UNNAMED"
   "-cp" (str/join File/pathSeparator (cons (classpath) extra-paths))
   "clojure.main" "-m" (str main-ns)])

(defn metabase-env
  "The environment of a Metabase that has its plugins in `plugins-dir`, and can reach servers on this machine."
  [plugins-dir]
  {"MB_JETTY_JOIN"                 "false"
   "MB_JETTY_HOST"                 "localhost"
   "MB_LOAD_SAMPLE_CONTENT"        "false"
   "MB_ANON_TRACKING_ENABLED"      "false"
   "MB_CHECK_FOR_UPDATES"          "false"
   "MB_WAREHOUSE_ALLOWED_NETWORKS" "allow-all"
   "MB_PLUGINS_DIR"                (str plugins-dir)})

(defn- read-replies!
  "Put each reply the process prints on `replies`, and keep the end of its log in the atom `log`."
  [^Process process ^LinkedBlockingQueue replies log]
  (future
    (with-open [^BufferedReader reader (io/reader (.getInputStream process))]
      (doseq [^String line (line-seq reader)]
        (if (str/starts-with? line process/reply-prefix)
          (.put replies (edn/read-string (subs line (count process/reply-prefix))))
          (swap! log #(vec (take-last 200 (conj % line)))))))
    (.put replies ::exited)))

(defn talk-to!
  "Read what `process` prints from now on. Returns a map of:

  - `:reply`, a function that waits for the next reply that the process prints, for up to `timeout-ms`, and throws with
    the end of its log if there is none
  - `:send!`, a function that writes a line to its standard input
  - `:log`, an atom of the last lines it printed that are not replies
  - `:finished`, a future that ends once all of its output has been read"
  [^Process process]
  (let [replies  (LinkedBlockingQueue.)
        log      (atom [])
        finished (read-replies! process replies log)
        writer   (io/writer (.getOutputStream process))]
    {:log      log
     :finished finished
     :send!    (fn [line]
                 (.write writer (str line "\n"))
                 (.flush writer))
     :reply    (fn [timeout-ms]
                 (let [reply (.poll replies timeout-ms TimeUnit/MILLISECONDS)]
                   (when (contains? #{nil ::exited} reply)
                     (throw (ex-info (str "Metabase gave no reply. The end of its log:\n" (str/join "\n" @log))
                                     {:reply reply})))
                   reply))}))

(defn request
  "The body of the response to an API request to the Metabase on `port`.
  Throws if no response comes within `timeout-ms`, which is 60 seconds by default."
  [port method path & [{:keys [body session timeout-ms], :or {timeout-ms 60000}}]]
  (:body (http/request (cond-> {:method             method
                                :url                (format "http://localhost:%d/api/%s" port path)
                                :as                 :json
                                :connection-timeout timeout-ms
                                :socket-timeout     timeout-ms}
                         body    (assoc :form-params body, :content-type :json)
                         session (assoc :headers {"X-Metabase-Session" session})))))

(def credentials
  "What [[set-up-admin!]] creates the first user with."
  {:username "suspend@metabase.test", :password "s3cret-suspend-pw"})

(defn set-up-admin!
  "Create the first user of the Metabase on `port`."
  [port]
  (request port :post "setup"
           {:body {:token (:setup-token (request port :get "session/properties"))
                   :user  {:email      (:username credentials)
                           :password   (:password credentials)
                           :first_name "Original"
                           :last_name  "Admin"}
                   :prefs {:site_name "Suspend test"}}}))

(defn log-in-session
  "Log in to the Metabase on `port`, and return the session key."
  [port]
  (:id (request port :post "session" {:body credentials})))

(defn log-in
  "Log in to the Metabase on `port`, and return the first name it has for the user."
  [port]
  (:first_name (request port :get "user/current" {:session (log-in-session port)})))

(defn listening?
  "Whether a healthy Metabase answers on `port`. Throws if something listens there but gives no healthy answer."
  [port]
  (try
    (= {:status "ok"} (request port :get "health" {:timeout-ms 5000}))
    (catch ConnectException _
      false)))

(defn connection-count
  "How many clients are connected to the database `db-name` of the Postgres `server`."
  [server db-name]
  (:n (first (jdbc/query server ["SELECT count(*) AS n FROM pg_stat_activity
                                   WHERE datname = ? AND backend_type = 'client backend'" db-name]))))

(defn add-warehouse!
  "Add the Postgres database `db-name` on `db-port` as a warehouse, and return its id."
  [port session db-port db-name]
  (:id (request port :post "database"
                {:session session
                 :body    {:name    db-name
                           :engine  "postgres"
                           :details {:host "localhost", :port db-port, :dbname db-name, :user "postgres"}}})))

(defn- native-query [database-id sql]
  {:database database-id, :type "native", :native {:query sql}})

(defn query-warehouse
  "The rows that `sql` returns from the warehouse with `database-id`."
  [port session database-id sql]
  (get-in (request port :post "dataset" {:session session, :body (native-query database-id sql)}) [:data :rows]))

(defn create-card!
  "Create a native card on the warehouse with `database-id`, and return its id."
  [port session database-id card-name]
  (:id (request port :post "card"
                {:session session
                 :body    {:name                   card-name
                           :display                "table"
                           :visualization_settings {}
                           :dataset_query          (native-query database-id "SELECT 1")}})))

(defn search-names
  "The names of what a search for `text` finds."
  [port session text]
  (set (map :name (:data (request port :get (str "search?q=" text) {:session session})))))

(def crac-java-home
  "The JDK with CRaC that CRAC_JAVA_HOME names, or nil."
  (not-empty (System/getenv "CRAC_JAVA_HOME")))

(defn check-if-process-tests-run
  "Whether PROCESS_TESTS is `true`, which asks for the tests that start Metabase processes.
  Each boots one from source, which takes more time and memory than an ordinary CI job has, so only the job for CRaC
  sets it. Fails the test if the tests' app DB is not H2, since each test brings its own and one run of them is enough."
  []
  (when (= "true" (System/getenv "PROCESS_TESTS"))
    (is (= :h2 (mdb/db-type)))))
