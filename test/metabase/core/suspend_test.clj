(ns ^:mb/once metabase.core.suspend-test
  "Suspend and resume of a real Metabase, which runs in a process of its own since a suspend would stop what the test
   JVM shares. Everything is checked from outside that process."
  (:require
   [clj-http.client :as http]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.core.suspend-test-process :as process]
   [metabase.test.embedded-postgres.core :as embedded-postgres]
   [metabase.test.util :as tu]
   [metabase.util :as u])
  (:import
   (java.io BufferedReader File)
   (java.net ConnectException InetAddress ServerSocket)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util List)
   (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private boot-timeout-ms (u/minutes->ms 8))
(def ^:private command-timeout-ms (u/minutes->ms 2))

(defn- classpath []
  ;; without the dev sources, whose `user` namespace would load the developer's own environment over the test's
  (str/join File/pathSeparator
            (remove #(str/ends-with? % "dev/src")
                    (str/split (System/getProperty "java.class.path") (re-pattern File/pathSeparator)))))

(defn- start-process! ^Process [^File plugins-dir env]
  (let [command [(str (io/file (System/getProperty "java.home") "bin" "java"))
                 "-Xmx2g" "-Dmb.run.mode=prod" "-Djava.awt.headless=true" "-Duser.timezone=UTC"
                  "--add-opens" "java.base/java.nio=ALL-UNNAMED"
                  "-cp" (classpath)
                  "clojure.main" "-m" "metabase.core.suspend-test-process"]
        builder (ProcessBuilder. ^List command)
        vars    (.environment builder)]
    ;; nothing this JVM was told about its own app DB or port applies to the process
    (doseq [^String k (vec (.keySet vars))
            :when (or (str/starts-with? k "MB_") (= k "JAVA_TOOL_OPTIONS"))]
      (.remove vars k))
    (.putAll vars (merge {"MB_JETTY_JOIN"            "false"
                          "MB_JETTY_HOST"            "localhost"
                          "MB_LOAD_SAMPLE_CONTENT"   "false"
                          "MB_ANON_TRACKING_ENABLED" "false"
                          "MB_CHECK_FOR_UPDATES"     "false"
                          "MB_PLUGINS_DIR"           (str plugins-dir)}
                         env))
    (.start (.redirectErrorStream builder true))))

(defn- read-replies!
  "Deliver each reply the process prints to `on-reply`, and keep the end of its log in the atom `log`."
  [^Process process on-reply log]
  (future
    (with-open [^BufferedReader reader (io/reader (.getInputStream process))]
      (doseq [^String line (line-seq reader)]
        (if (str/starts-with? line process/reply-prefix)
          (on-reply (edn/read-string (subs line (count process/reply-prefix))))
          (swap! log #(vec (take-last 200 (conj % line)))))))
    (on-reply ::exited)))

(defn- do-with-metabase!
  "Start Metabase in its own process with the environment `env`, and call `f` with a function that runs one of the
   commands of [[process/-main]] in it and returns the reply. Kills the process afterwards."
  [env f]
  (let [dir     (.toFile (Files/createTempDirectory "suspend-test" (into-array FileAttribute [])))
        process (start-process! dir env)
        replies (LinkedBlockingQueue.)
        log     (atom [])
        reply   (fn [timeout-ms]
                  (let [reply (.poll replies timeout-ms TimeUnit/MILLISECONDS)]
                    (when (contains? #{nil ::exited} reply)
                      (throw (ex-info (str "Metabase gave no reply. The end of its log:\n" (str/join "\n" @log))
                                      {:reply reply})))
                    reply))]
    (try
      (read-replies! process #(.put replies %) log)
      (reply boot-timeout-ms)
      (let [writer (io/writer (.getOutputStream process))]
        (f (fn [& command]
             (.write writer (str (pr-str (vec command)) "\n"))
             (.flush writer)
             (reply command-timeout-ms))))
      (finally
        (.waitFor (.destroyForcibly process))
        (run! io/delete-file (reverse (file-seq dir)))))))

(defn- request
  [port method path & [{:keys [body session]}]]
  (:body (http/request (cond-> {:method method, :url (format "http://localhost:%d/api/%s" port path), :as :json}
                         body    (assoc :form-params body, :content-type :json)
                         session (assoc :headers {"X-Metabase-Session" session})))))

(def ^:private credentials {:username "suspend@metabase.test", :password "s3cret-suspend-pw"})

(defn- set-up-admin! [port]
  (request port :post "setup"
           {:body {:token (:setup-token (request port :get "session/properties"))
                   :user  {:email      (:username credentials)
                           :password   (:password credentials)
                           :first_name "Original"
                           :last_name  "Admin"}
                   :prefs {:site_name "Suspend test"}}}))

(defn- log-in
  "Log in to the Metabase on `port`, and return the first name it has for the user."
  [port]
  (let [session (:id (request port :post "session" {:body credentials}))]
    (:first_name (request port :get "user/current" {:session session}))))

(defn- listening? [port]
  (try
    (= {:status "ok"} (request port :get "health"))
    (catch ConnectException _
      false)))

(defn- connection-count
  "How many connections the Postgres `server` has to its database `db-name`."
  [server db-name]
  (:n (first (jdbc/query server ["SELECT count(*) AS n FROM pg_stat_activity WHERE datname = ?" db-name]))))

(defn- schedule-session-cleanup!
  "Make every session in the app DB `db` long expired, and make the job that records their ending due in two seconds."
  [db]
  (jdbc/execute! db ["UPDATE core_session SET created_at = now() - INTERVAL '10 years'"])
  (is (= [1] (jdbc/execute! db ["UPDATE qrtz_triggers SET next_fire_time = ? WHERE trigger_name = ?"
                                (u/wallclock-ms-in 2000)
                                "metabase.task.session-cleanup.trigger"]))))

(defn- unrecorded-session-count
  "How many expired sessions in the app DB `db` the job has yet to record the ending of."
  [db]
  (:n (first (jdbc/query db ["SELECT count(*) AS n FROM core_session
                              WHERE ended_at IS NULL AND created_at < now() - INTERVAL '1 year'"]))))

;; Each test boots a Metabase from source, which takes about a minute, and brings its own app DB.
;; So one CI job per edition runs them, and the ones for other app DBs do not.
(defn- run-here? []
  (= :h2 (mdb/db-type)))

(deftest ^:synchronized suspend-and-resume-on-another-app-db-test
  (when (run-here?)
    (embedded-postgres/with-system [system {::embedded-postgres/db-server {}}]
      (let [db-port (get-in system [::embedded-postgres/db-server ::embedded-postgres/port])
            db      #(hash-map :connection-uri (format "jdbc:postgresql://localhost:%d/%s?user=postgres" db-port %))
            server  (db "postgres")
            port-1  (tu/find-free-port)
            port-2  (tu/find-free-port)]
        (jdbc/execute! server ["CREATE DATABASE original"] {:transaction? false})
        (do-with-metabase!
         {"MB_JETTY_PORT" (str port-1)
          "MB_DB_TYPE"    "postgres"
          "MB_DB_HOST"    "localhost"
          "MB_DB_PORT"    (str db-port)
          "MB_DB_DBNAME"  "original"
          "MB_DB_USER"    "postgres"}
         (fn [command!]
           (set-up-admin! port-1)
           (is (= "Original" (log-in port-1)))
           (is (pos? (connection-count server "original")))
           (is (= :ok (command! :suspend)))
           (testing "a suspended Metabase has no listening port and no connection to its app DB"
             (is (= {:listening? false, :connections 0}
                    {:listening? (listening? port-1), :connections (connection-count server "original")})))
           (testing "nothing starts while it is suspended"
             (is (= {:error (str "The system is suspended, so a component cannot start until `resume!` is called: "
                                 ":metabase.task.impl/scheduler")
                     :cause nil}
                    (command! :start-scheduler))))
           (jdbc/execute! server ["CREATE DATABASE copy TEMPLATE original"] {:transaction? false})
           (jdbc/execute! (db "copy") ["UPDATE core_user SET first_name = 'Copied' WHERE email = ?"
                                       (:username credentials)])
           (testing "a resume on a port in use fails, and closes the app DB again"
             (with-open [_ (ServerSocket. port-2 1 (InetAddress/getByName "localhost"))]
               (is (=? {:error "Failed to resume component: :metabase.server.instance/server"}
                       (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "copy"}}))))
             (is (= 0 (connection-count server "copy"))))
           (testing "a resume on an app DB that cannot be reached fails, and leaves it suspended"
             (is (=? {:error "Failed to resume component: :metabase.app-db.connection/application-db"
                      :cause #".*\"missing\" does not exist.*"}
                     (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "missing"}})))
             (is (false? (listening? port-2))))
           (schedule-session-cleanup! (db "copy"))
           (is (pos? (unrecorded-session-count (db "copy"))))
           (is (= :ok (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "copy"}})))
           (testing "it resumes on the new port and the new app DB, and leaves the old ones alone"
             (is (= {:user "Copied", :old-port? false, :old-connections 0}
                    {:user            (log-in port-2)
                     :old-port?       (listening? port-1)
                     :old-connections (connection-count server "original")})))
           (testing "a scheduled job runs"
             (is (= 0 (u/poll {:thunk       #(unrecorded-session-count (db "copy"))
                               :done?       zero?
                               :timeout-ms  60000
                               :interval-ms 250}))))
           (testing "it can be suspended again"
             (is (= :ok (command! :suspend)))
             (is (= {:listening? false, :connections 0}
                    {:listening? (listening? port-2), :connections (connection-count server "copy")})))))))))

(deftest ^:synchronized suspend-and-resume-in-memory-app-db-test
  (when (run-here?)
    (testing "an in-memory app DB keeps its contents through a suspend and a resume"
      (let [port-1 (tu/find-free-port)
            port-2 (tu/find-free-port)]
        (do-with-metabase!
         {"MB_JETTY_PORT" (str port-1), "MB_DB_TYPE" "h2", "MB_DB_IN_MEMORY" "true"}
         (fn [command!]
           (set-up-admin! port-1)
           (is (= :ok (command! :suspend)))
           (is (false? (listening? port-1)))
           (is (= :ok (command! :resume {:web-server {:port port-2}})))
           (is (= "Original" (log-in port-2)))))))))
