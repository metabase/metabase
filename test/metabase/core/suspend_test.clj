(ns ^:mb/once metabase.core.suspend-test
  "Suspend and resume of a real Metabase, which runs in a process of its own since a suspend would stop what the test
   JVM shares. Everything is checked from outside that process.

   These tests run only if PROCESS_TESTS is `true`, as in the CI job for CRaC, and pass without assertions otherwise.
   Any JDK that runs Metabase will do:

     PROCESS_TESTS=true ./bin/test-agent :only '[metabase.core.suspend-test]'"
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.core.process-test-util :as ptu]
   [metabase.test.embedded-postgres.core :as embedded-postgres]
   [metabase.test.util :as tu]
   [metabase.util :as u])
  (:import
   (java.io File)
   (java.net InetAddress ServerSocket)
   (java.nio.file Files)))

(set! *warn-on-reflection* true)

(def ^:private command-timeout-ms (u/minutes->ms 2))

(defn- do-with-metabase!
  "Start Metabase in its own process with the environment `env`, and call `f` with a function that runs one of the
   commands of [[metabase.core.suspend-test-process/-main]] in it and returns the reply. Kills the process afterwards."
  [env f]
  (ptu/do-with-private-dir
   (fn [plugins-dir]
     (let [process (ptu/start-process! (System/getProperty "java.home")
                                       (ptu/metabase-args 'metabase.core.suspend-test-process)
                                       (merge (ptu/metabase-env plugins-dir) env))]
       (try
         (let [{:keys [reply send!]} (ptu/talk-to! process)]
           (reply ptu/boot-timeout-ms)
           (f (fn [& command]
                (send! (pr-str (vec command)))
                (reply command-timeout-ms))))
         (finally
           (.waitFor (.destroyForcibly process))))))))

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

(defn- recent-view-count
  "How many recent views of the card with `card-id` the app DB `db` has."
  [db card-id]
  (:n (first (jdbc/query db ["SELECT count(*) AS n FROM recent_views WHERE model = 'card' AND model_id = ?" card-id]))))

(defn- with-locked-table!
  "Call `thunk` while another connection to `db` holds a lock on `table` that every reader waits for, which it releases
  after `lock-ms`. Returns what `thunk` returns."
  [db table lock-ms thunk]
  (let [locked  (promise)
        holding (future
                  (jdbc/with-db-transaction [conn db]
                    (jdbc/execute! conn [(format "LOCK TABLE %s IN ACCESS EXCLUSIVE MODE" table)])
                    (deliver locked true)
                    (Thread/sleep (long lock-ms))))]
    (is (true? (deref locked 10000 false)))
    (u/prog1 (thunk)
      @holding)))

(defn- fingerprinted-fields
  "The names of the fields of the warehouse with `warehouse-id` that a sync has fingerprinted, in the app DB `db`."
  [db warehouse-id]
  (into #{} (map :name) (jdbc/query db ["SELECT f.name FROM metabase_field f JOIN metabase_table t ON t.id = f.table_id
                                         WHERE t.db_id = ? AND f.fingerprint IS NOT NULL" warehouse-id])))

(deftest ^:synchronized suspend-and-resume-on-another-app-db-test
  (when (ptu/check-if-process-tests-run)
    (embedded-postgres/with-system [system {::embedded-postgres/db-server {}}]
      (let [db-port (get-in system [::embedded-postgres/db-server ::embedded-postgres/port])
            db      #(hash-map :connection-uri (format "jdbc:postgresql://localhost:%d/%s?user=postgres" db-port %))
            server  (db "postgres")
            port-1  (tu/find-free-port)
            port-2  (tu/find-free-port)]
        (jdbc/execute! server ["CREATE DATABASE original"] {:transaction? false})
        (jdbc/execute! server ["CREATE DATABASE warehouse"] {:transaction? false})
        (jdbc/execute! server ["CREATE DATABASE slow"] {:transaction? false})
        (jdbc/execute! (db "slow") ["CREATE TABLE venue AS SELECT 'Lemon' AS name"])
        (do-with-metabase!
         {"MB_JETTY_PORT" (str port-1)
          "MB_DB_TYPE"    "postgres"
          "MB_DB_HOST"    "localhost"
          "MB_DB_PORT"    (str db-port)
          "MB_DB_DBNAME"  "original"
          "MB_DB_USER"    "postgres"}
         (fn [command!]
           (ptu/set-up-admin! port-1)
           (is (= "Original" (ptu/log-in port-1)))
           (is (pos? (ptu/connection-count server "original")))
           (let [session      (ptu/log-in-session port-1)
                 warehouse-id (ptu/add-warehouse! port-1 session db-port "warehouse")
                 _            (is (= [[1]] (ptu/query-warehouse port-1 session warehouse-id "SELECT 1")))
                 _            (is (pos? (ptu/connection-count server "warehouse")))
                 card-id      (ptu/create-card! port-1 session warehouse-id "Marmalade")]
             ;; no wait before the suspend: the view and the search update are still in memory
             (ptu/request port-1 :post (format "card/%d/query" card-id) {:session session})
             (is (= :ok (command! :suspend)))
             (testing "a suspend closes the warehouse connections, and saves the work that was still in memory"
               (is (= {:connections 0, :views 1}
                      {:connections (ptu/connection-count server "warehouse")
                       :views       (recent-view-count (db "original") card-id)}))))
           (testing "a suspended Metabase has no listening port and no connection to its app DB"
             (is (= {:listening? false, :connections 0}
                    {:listening? (ptu/listening? port-1), :connections (ptu/connection-count server "original")})))
           (testing "nothing starts while it is suspended"
             (is (= {:error (str "The system is suspended, so a component cannot start until `resume!` is called: "
                                 ":metabase.task.impl/scheduler")
                     :cause nil}
                    (command! :start-scheduler))))
           (jdbc/execute! server ["CREATE DATABASE copy TEMPLATE original"] {:transaction? false})
           (jdbc/execute! (db "copy") ["UPDATE core_user SET first_name = 'Copied' WHERE email = ?"
                                       (:username ptu/credentials)])
           (testing "a resume on a port in use fails, and closes the app DB again"
             (with-open [_ (ServerSocket. port-2 1 (InetAddress/getByName "localhost"))]
               (is (=? {:error "Failed to resume component: :metabase.server.instance/server"}
                       (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "copy"}}))))
             (is (= 0 (ptu/connection-count server "copy"))))
           (testing "a resume on an app DB that cannot be reached fails, and leaves it suspended"
             (is (=? {:error "Failed to resume component: :metabase.app-db.connection/application-db"
                      :cause #".*\"missing\" does not exist.*"}
                     (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "missing"}})))
             (is (false? (ptu/listening? port-2))))
           (schedule-session-cleanup! (db "copy"))
           (is (pos? (unrecorded-session-count (db "copy"))))
           (is (= :ok (command! :resume {:web-server {:port port-2}, :app-db {:mb-db-dbname "copy"}})))
           (testing "it resumes on the new port and the new app DB, and leaves the old ones alone"
             (is (= {:user "Copied", :old-port? false, :old-connections 0}
                    {:user            (ptu/log-in port-2)
                     :old-port?       (ptu/listening? port-1)
                     :old-connections (ptu/connection-count server "original")})))
           (testing "a warehouse query works, and search finds what was saved just before the suspend"
             (let [session      (ptu/log-in-session port-2)
                   warehouse-id (:id (m/find-first #(= "warehouse" (:name %))
                                                   (:data (ptu/request port-2 :get "database" {:session session}))))]
               (is (= [[2]] (ptu/query-warehouse port-2 session warehouse-id "SELECT 2")))
               (is (contains? (u/poll {:thunk       #(ptu/search-names port-2 session "Marmalade")
                                       :done?       #(contains? % "Marmalade")
                                       :timeout-ms  30000
                                       :interval-ms 250})
                              "Marmalade"))))
           (testing "a scheduled job runs"
             (is (= 0 (u/poll {:thunk       #(unrecorded-session-count (db "copy"))
                               :done?       zero?
                               :timeout-ms  60000
                               :interval-ms 250}))))
           (testing "it can be suspended again, and finishes the first sync of a warehouse added just before"
             (let [warehouse-id (with-locked-table!
                                  (db "slow") "venue" 3000
                                  #(u/prog1 (ptu/add-warehouse! port-2 (ptu/log-in-session port-2) db-port "slow")
                                     (is (= :ok (command! :suspend)))))]
               (is (= #{"name"} (fingerprinted-fields (db "copy") warehouse-id))))
             (is (= {:listening? false, :connections 0}
                    {:listening? (ptu/listening? port-2), :connections (ptu/connection-count server "copy")})))))))))

(deftest ^:synchronized suspend-and-resume-in-memory-app-db-test
  (when (ptu/check-if-process-tests-run)
    (testing "an in-memory app DB keeps its contents through a suspend and a resume"
      (let [port-1 (tu/find-free-port)
            port-2 (tu/find-free-port)]
        (do-with-metabase!
         {"MB_JETTY_PORT" (str port-1), "MB_DB_TYPE" "h2", "MB_DB_IN_MEMORY" "true"}
         (fn [command!]
           (ptu/set-up-admin! port-1)
           (is (= :ok (command! :suspend)))
           (is (false? (ptu/listening? port-1)))
           (is (= :ok (command! :resume {:web-server {:port port-2}})))
           (is (= "Original" (ptu/log-in port-2)))))))))

(defn- open-files
  "The paths of the files the process with `pid` has open."
  [pid]
  (keep #(try
           (str (Files/readSymbolicLink (.toPath ^File %)))
           ;; closed since it was listed
           (catch java.io.IOException _ nil))
        (.listFiles (io/file (format "/proc/%d/fd" pid)))))

(defn- listening-sockets
  "The sockets on which the process with `pid` accepts TCP connections, as `/proc` names them."
  [pid]
  (let [listening (into #{}
                        (comp (mapcat #(rest (str/split-lines (:out (sh/sh "cat" (format "/proc/%d/net/%s" pid %))))))
                              (map #(str/split (str/trim %) #"\s+"))
                              ;; the state column, where 0A is LISTEN
                              (filter #(= "0A" (nth % 3)))
                              (map #(format "socket:[%s]" (nth % 9))))
                        ["tcp" "tcp6"])]
    (filter listening (open-files pid))))

(deftest ^:synchronized suspend-and-resume-app-db-in-a-file-test
  (when (and (ptu/check-if-process-tests-run) (.exists (io/file "/proc/self/fd")))
    (testing "a suspend closes the file of an H2 app DB and every listening port, and a resume opens them again"
      (ptu/do-with-private-dir
       (fn [dir]
         (let [port     (tu/find-free-port)
               file     (str (io/file dir "app.db"))
               db-files (fn [pid] (filter #(str/starts-with? % file) (open-files pid)))]
           (do-with-metabase!
            {"MB_JETTY_PORT"             (str port)
             "MB_PROMETHEUS_SERVER_PORT" (str (tu/find-free-port))
             "MB_DB_TYPE"                "h2"
             "MB_DB_FILE"                file}
            (fn [command!]
              (let [pid (:pid (command! :pid))]
                (ptu/set-up-admin! port)
                (is (seq (db-files pid)))
                (is (= 2 (count (listening-sockets pid))))
                (is (= :ok (command! :suspend)))
                (is (empty? (db-files pid)))
                (is (empty? (listening-sockets pid)))
                (is (= :ok (command! :resume)))
                (is (= 2 (count (listening-sockets pid))))
                (is (= "Original" (ptu/log-in port))))))))))))
